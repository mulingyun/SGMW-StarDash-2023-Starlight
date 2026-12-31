package com.sgmwstarlight.stardash;

import android.car.Car;
import android.car.hardware.CarPropertyValue;
import android.car.hardware.property.CarPropertyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live vehicle signals from the head unit's VHAL (2023 Wuling Starlight, MT8666 / Android 9).
 *
 * <p>Core properties readable through CarPropertyManager: {@link #SPEED} (vendor CAR_SPEED,
 * Q6 fixed-point km/h), {@link #GEAR}, {@link #STEER}, {@link #ACCEL} and {@link #EPB}. The AOSP
 * PERF_VEHICLE_SPEED (0x11600207) is declared but never reported on this head unit.
 * Turn signals, lights, doors and cluster backlight are gated behind
 * {@code android.car.permission.CAR_VENDOR_EXTENSION} (signature|privileged), so a third-party
 * app cannot register them. The head-unit system apps do subscribe to them, and
 * {@code dumpsys car_service} prints each property's last VHAL event ("**All Events") at shell
 * privilege. A low-rate fallback reader over the head unit's own adb (RootShell) parses that
 * section to recover turn/light/door/backlight state without touching the system partition.
 *
 * <p>An event-driven logcat stream ({@code RootShell.stream}) covers every tracked property: the
 * system apps log each CarPropertyValue at Info level, so a filtered tail gives ~100 ms latency
 * for the signature-gated turn/light/door signals as well as the vendor speed, without raising
 * the 1.5 s dump rate. The dump fallback stays as a low-rate backstop.
 *
 * <p>Only ever written: the instrument cluster backlight level, which sentry mode lowers and
 * then restores. That property is likewise signature-gated here, so dimCluster() is a no-op.
 */
final class VehicleState {
    // 23-model VHAL property IDs, in decimal. Float properties carry the 0x00600000 group bits,
    // which is what start() uses to pick getFloatProperty vs getIntProperty.
    // 0x11600207 PERF_VEHICLE_SPEED is declared but NEVER reported by this head unit's VHAL
    // (no All Events entry, only the initial read with mTimestamp=0). The real speed is the
    // vendor int32 property below, reported ~40 times a second while driving.
    static final int SPEED = 557862937;      // 0x21405019 CAR_SPEED, int32
    /** Q6 fixed point: the setting app logs "当前车速 currentSpeed=<raw/64> km/h"; 1423 paired
     *  samples gave raw/currentSpeed = 64.000 exactly. The instrument cluster reads ~4% higher
     *  (GB 15082 allows the indicated speed to exceed the real one), so this is the car's own scale. */
    static final float SPEED_SCALE = 1f / 64f;
    static final int GEAR = 557862945;       // 0x21405021 CURRENT_GEAR: P10 D12 N13 R14 (readable)
    static final int STEER = 559960361;      // 0x21605129 STEERING_WHEEL_ANGLE, float degrees (readable)
    static final int BRAKE = 561008929;      // 0x21705121 BRAKE_PEDAL_POSITION
    static final int ACCEL = 557863202;      // 0x21405122 ACCELERATION_PEDAL_POSITION (readable)
    // No BRAKE_LIGHT_ACTIVE equivalent exists on this head unit, so autoHold() stays false.
    static final int BRAKE_LIGHT = -1;
    // TURN_SIGNAL_STATE (0x21405157) is a single int property: 0=off, 1=left, 2=right
    // (confirmed by SGMWInnerAvm TurnSignalStateObserver logs). Both slots point at it.
    static final int LEFT_TURN = 557863255;  // 0x21405157 TURN_SIGNAL_STATE = 1
    static final int RIGHT_TURN = 557863255; // 0x21405157 TURN_SIGNAL_STATE = 2
    static final int POSITION = 594563205;   // 0x23705085 POSITION_LIGHTS, zone 1, bytes[0]
    static final int EPB = 287310850;        // 0x11200402 PARKING_BRAKE_ON, boolean (readable)
    static final int LOW_BEAM = 561008772;   // 0x21705084 LOW_BEAM_LIGHTS, bytes[0]
    static final int HIGH_BEAM = 561008775;  // 0x21705087 HIGH_BEAM_LIGHTS, bytes[0]
    // Doors on this head unit are zoned properties. DOOR_TOUCH_SWITCH (0x26705090) was calibrated
    // on-car: zone 0x1 = left front, zone 0x4 = right front, bytes[0] = 1 when open.
    static final int DRV_UNLOCKED = 371198722, PAS_UNLOCKED = 371198722;
    static final int RL_UNLOCKED = 644894864, RR_UNLOCKED = 644894864;
    static final int DRV_AJAR = 644894864, PAS_AJAR = 644894864;
    static final int RL_AJAR = 644894865, RR_AJAR = 644894865; // 0x26705091 DOOR_LOCK_SWITCH
    static final int PAS_SEATED = 561008977; // 0x21705151 SEAT_BELT_STATE
    static final int CRUISE_STATE = 557863238;     // 0x21405146 ADAS_ACC_RUNNING_STATE
    static final int CRUISE_SET_SPEED = 557863240; // 0x21405148 ADAS_ACC_SPEED_SET

    static final int[] IDS = {SPEED, GEAR, STEER, BRAKE, ACCEL, BRAKE_LIGHT, EPB, LEFT_TURN, RIGHT_TURN,
            POSITION, LOW_BEAM, HIGH_BEAM, DRV_UNLOCKED, PAS_UNLOCKED, RL_UNLOCKED, RR_UNLOCKED,
            DRV_AJAR, PAS_AJAR, RL_AJAR, RR_AJAR, PAS_SEATED, CRUISE_STATE, CRUISE_SET_SPEED};
    static final String[] NAMES = {"车速", "档位", "方向盘角度", "刹车踏板", "油门开度", "刹车灯", "电子手刹",
            "左转向灯", "右转向灯", "示廓灯", "近光灯", "远光灯", "主驾门解锁", "副驾门解锁", "左后门解锁", "右后门解锁",
            "主驾门打开", "副驾门打开", "左后门打开", "右后门打开", "副驾座椅有人", "定速巡航状态", "巡航设定速度"};
    // Brake lights can stay on about 1 s after the pedal is released without AutoHold.
    private static final long AVH_DEBOUNCE_MS = 1500;
    private long avhCandidateSinceMs = -1;
    private static final long TURN_LATCH_MS = 1200; // the lamp signal blinks; hold it on between blinks

    private static final int DOOR_TOUCH_SWITCH = 644894864; // 0x26705090
    private static final int IC_BACKLIGHT_PROP = 561008693; // 0x21705035
    private static final long FALLBACK_POLL_MS = 1500;
    private static final Pattern EVENT = Pattern.compile(
            "lastEvent:Property:(0x[0-9a-fA-F]+),timestamp:(\\d+),zone:(0x[0-9a-fA-F]+),"
                    + "floatValues: \\[([^\\]]*)\\],int32Values: \\[([^\\]]*)\\],int64Values: \\[([^\\]]*)\\],"
                    + "bytes: \\[([^\\]]*)\\],string: (.*)");

    private final SparseArray<Object> values = new SparseArray<>();
    private final SparseArray<Boolean> ok = new SparseArray<>();
    private final SparseArray<Long> liveAt = new SparseArray<>();
    private final HashMap<String, Object> zoned = new HashMap<>();
    private volatile long leftSeenMs = -100000, rightSeenMs = -100000;
    private final SparseArray<Long> pedalLogAt = new SparseArray<>();
    private volatile int version;
    private volatile boolean stopped;
    private Thread fallbackThread;
    private Thread logcatThread;
    private Car car;
    private CarPropertyManager props;

    // Created lazily: android.car does not exist on ordinary phones, and resolving this interface
    // while constructing VehicleState would kill the process before any try/catch can help.
    private CarPropertyManager.CarPropertyEventListener callback;

    private boolean initCallback() {
        try {
            callback = new CarPropertyManager.CarPropertyEventListener() {
                @Override
                public void onChangeEvent(CarPropertyValue value) {
                    int id = value.getPropertyId();
                    Object v = value.getValue();
                    synchronized (values) {
                        values.put(id, v);
                        liveAt.put(id, SystemClock.elapsedRealtime());
                        if (id == BRAKE || id == ACCEL) logPedal("live", id, v);
                    }
                    if (id == LEFT_TURN) {
                        int turn = asInt(v);
                        if (turn == 1) leftSeenMs = SystemClock.elapsedRealtime();
                        if (turn == 2) rightSeenMs = SystemClock.elapsedRealtime();
                    }
                    version++;
                }

                @Override
                public void onErrorEvent(int propId, int zone) {
                }
            };
            return true;
        } catch (Throwable t) {
            Log.w("StarDash", "car property callback unsupported", t);
            return false;
        }
    }

    /** Android 9 car API: createCar(Context, ServiceConnection) + connect(), then the manager
     *  is only valid from onServiceConnected. Wait briefly so Recorder sees a ready manager. */
    void start(Context context) {
        if (!initCallback()) return;
        final CountDownLatch connected = new CountDownLatch(1);
        try {
            car = Car.createCar(context, new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    try {
                        props = (CarPropertyManager) car.getCarManager(Car.PROPERTY_SERVICE);
                        registerAll();
                    } catch (Throwable t) {
                        Log.w("StarDash", "car manager unavailable", t);
                    }
                    connected.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    props = null;
                }
            });
            car.connect();
            connected.await(2, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w("StarDash", "car service unavailable", t);
        }
    }

    private void registerAll() {
        if (props == null) return;
        for (int id : IDS) {
            boolean continuous = id == SPEED || id == STEER || id == ACCEL;
            boolean registered;
            try {
                registered = props.registerListener(callback, id, continuous ? 10f : 0f);
            } catch (Throwable t) {
                registered = false;
                Log.w("StarDash", "register failed 0x" + Integer.toHexString(id) + " " + t);
            }
            // IDS contains duplicate ids (LEFT_TURN == RIGHT_TURN) and this ROM can return true
            // from registerListener while denying the initial read with a SecurityException.
            // Keep the conservative result: once a registration failed, never let a later true
            // mask it, otherwise the dump fallback below is never started and the signal is lost.
            if (!Boolean.FALSE.equals(ok.get(id))) ok.put(id, registered);
            // On-change properties are not pushed until they change on this head unit, so read them once now.
            if (registered) {
                try {
                    Object v;
                    try {
                        // Generic getter handles BYTES properties (BRAKE) where getIntProperty throws.
                        v = props.getClass().getMethod("getProperty", int.class, int.class)
                                .invoke(props, id, 0);
                    } catch (NoSuchMethodException e) {
                        v = (id & 0x00ff0000) == 0x00600000 ? (Object) props.getFloatProperty(id, 0)
                                : (Object) props.getIntProperty(id, 0);
                    }
                    // Android 9 getProperty(int,int) returns a CarPropertyValue, not the raw value.
                    if (v instanceof CarPropertyValue) v = ((CarPropertyValue) v).getValue();
                    if (v != null) {
                        synchronized (values) {
                            if (values.get(id) == null) {
                                values.put(id, v);
                                liveAt.put(id, SystemClock.elapsedRealtime());
                                if (id == BRAKE || id == ACCEL) logPedal("init", id, v);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w("StarDash", "initial read failed 0x" + Integer.toHexString(id) + " " + t);
                }
            }
        }
        // Signature-gated properties are unavailable through CarPropertyManager on the 23 model.
        // Recover them from car_service's last-event cache via the head unit's local adb.
        if (!Boolean.TRUE.equals(ok.get(LEFT_TURN)) || !Boolean.TRUE.equals(ok.get(POSITION))
                || !Boolean.TRUE.equals(ok.get(LOW_BEAM)) || !Boolean.TRUE.equals(ok.get(DRV_AJAR))) {
            startFallbackPoll();
        }
        // The dump cache keeps only each property's LAST event, which is 0 as soon as the stalk
        // returns. Blink-fast signals need the event-driven logcat channel instead.
        startLogcatEvents();
    }

    /** Polls the car_service last-event dump at low rate; never writes to the head unit. */
    private void startFallbackPoll() {
        if (fallbackThread != null) return;
        fallbackThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopped) {
                    try {
                        RootShell.Result r = RootShell.run(
                                "dumpsys car_service | awk '/All Events/{f=1;next} f&&/^event count:/{print}'", 10);
                        if (r.code == 0) parseDump(r.out);
                    } catch (Throwable ignored) {
                    }
                    for (int waited = 0; waited < FALLBACK_POLL_MS && !stopped; waited += 250) {
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
            }
        }, "StarDash-signal-fallback");
        fallbackThread.setDaemon(true);
        fallbackThread.start();
    }

    /**
     * Event-driven signal channel. The head unit's AVM service (com.desaysv.inneravmservice) is
     * allowed to subscribe to the signature-gated properties and logs every VHAL value it receives
     * as "I/CarPropertyManager ... from hal msg is :CarPropertyValue{mPropertyId=0x..., mValue=...}",
     * plus a "[SGMWInnerAvm]TurnSignalStateObserver ... onChanged <State>" line for turn signals.
     * Reading that filtered logcat stream through the local root shell gives ~100 ms latency without
     * changing the 1.5 s dump fallback, writing properties, or touching the system partition.
     */
    private void startLogcatEvents() {
        if (logcatThread != null) return;
        final String cmd = "logcat -v time -b main -T 1 -s CarPropertyManager:I "
                + "'[SGMWInnerAvm]TurnSignalStateObserver:I'";
        logcatThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopped) {
                    RootShell.stream(cmd, 5, new RootShell.LineSink() {
                        @Override
                        public boolean onLine(String line) {
                            onLogcatLine(line);
                            return !stopped;
                        }
                    });
                    // Reconnect after adbd restarts / stream idle timeout; keeps the channel alive
                    // without a busy loop.
                    for (int i = 0; i < 10 && !stopped; i++) {
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
            }
        }, "StarDash-logs");
        logcatThread.setDaemon(true);
        logcatThread.start();
    }

    /** Cheap filter first: the stream carries ~40 high-frequency lines per second. */
    private void onLogcatLine(String line) {
        int p = line.indexOf("mPropertyId=0x");
        if (p >= 0) {
            int id = hexId(line, p + 14);
            int v = line.indexOf("mValue=", p);
            if (id != 0 && isTracked(id) && v >= 0) {
                String raw = line.substring(v + 7);
                int end = 0;
                while (end < raw.length() && (Character.isDigit(raw.charAt(end))
                        || raw.charAt(end) == '-' || raw.charAt(end) == '.')) end++;
                if (end > 0) {
                    // BYTES / int[] values print as "[B@..." / "[Ljava.lang.Integer;@..." and
                    // never reach here; those stay on the direct callback and dump fallback.
                    String num = raw.substring(0, end);
                    try {
                        onProperty(id, num.indexOf('.') >= 0 ? (Object) Float.valueOf(num)
                                : (Object) Integer.valueOf(num));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return;
        }
        int t = line.indexOf("TurnSignalStateObserver");
        if (t < 0) return;
        String s = line.substring(t);
        if (!s.contains("onChanged")) return;
        if (s.contains("Left")) setTurn(1);
        else if (s.contains("Right")) setTurn(2);
        else if (s.contains("NoActivation")) setTurn(0);
    }

    private static int hexId(String s, int start) {
        int end = start;
        while (end < s.length()) {
            char c = s.charAt(end);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) end++;
            else break;
        }
        if (end == start) return 0;
        try {
            return (int) Long.parseLong(s.substring(start, end), 16);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isTracked(int id) {
        for (int x : IDS) if (x == id) return true;
        return false;
    }

    /** Writes a scalar VHAL value seen on the event-driven channel. */
    private void onProperty(int id, Object v) {
        if (id == LEFT_TURN) {
            setTurn(asInt(v));
            return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (values) {
            if (!sameValue(values.get(id), v)) version++;
            values.put(id, v);
            liveAt.put(id, now);
            zoned.put(id + ":0", v);
        }
    }

    /** Single writer for the turn state, shared by the direct callback, dump fallback and logcat. */
    private void setTurn(int state) {
        long now = SystemClock.elapsedRealtime();
        synchronized (values) {
            if (state == 1) leftSeenMs = now;
            else if (state == 2) rightSeenMs = now;
            else {
                leftSeenMs = -100000;
                rightSeenMs = -100000;
            }
            values.put(LEFT_TURN, state);
            liveAt.put(LEFT_TURN, now);
        }
        version++;
    }

    private void parseDump(String dump) {
        Matcher m = EVENT.matcher(dump);
        boolean changed = false;
        while (m.find()) {
            int id;
            try {
                id = (int) Long.parseLong(m.group(1).substring(2), 16);
            } catch (NumberFormatException e) {
                continue;
            }
            int zone;
            try {
                zone = (int) Long.parseLong(m.group(4).substring(2), 16);
            } catch (NumberFormatException e) {
                zone = 0;
            }
            Object v = firstValue(m.group(5), m.group(6), m.group(8), m.group(9));
            if (v == null) continue;
            synchronized (values) {
                zoned.put(id + ":" + zone, v);
                // The event-driven logcat channel owns tracked state while it is fresh. The dump
                // cache holds only each property's LAST event, so backfilling from it would erase
                // a newer value within the next 1.5 s poll. Zoned data above is still recorded.
                boolean freshLive = isTracked(id)
                        && SystemClock.elapsedRealtime() - liveAt.get(id, -100000L) < 2500L;
                // Backfill a registered property when its direct channel has gone stale (e.g.
                // on-change BYTES properties that never push until the pedal moves). Keep the
                // faster direct value while it is fresh, and never let zoned events clobber it.
                long lastLive = liveAt.get(id, -100000L);
                boolean stale = SystemClock.elapsedRealtime() - lastLive >= 2500L;
                if (!freshLive && (!Boolean.TRUE.equals(ok.get(id)) || (zone == 0 && stale))) {
                    Object old = values.get(id);
                    if (!sameValue(old, v)) {
                        values.put(id, v);
                        changed = true;
                        if (id == BRAKE || id == ACCEL) logPedal("dump", id, v);
                    }
                }
                if (!freshLive && id == LEFT_TURN) {
                    int turn = asInt(v);
                    if (turn == 1) leftSeenMs = SystemClock.elapsedRealtime();
                    else if (turn == 2) rightSeenMs = SystemClock.elapsedRealtime();
                    else {
                        leftSeenMs = -100000;
                        rightSeenMs = -100000;
                    }
                }
            }
        }
        if (changed) version++;
    }

    private static Object firstValue(String floats, String ints, String bytes, String str) {
        String s = firstToken(ints);
        if (s != null) return Integer.valueOf(s);
        s = firstToken(floats);
        if (s != null) return Float.valueOf(s);
        byte[] b = parseBytes(bytes);
        if (b != null) return b;
        return str.trim().isEmpty() ? null : str.trim();
    }

    private static String firstToken(String csv) {
        int comma = csv.indexOf(',');
        String s = (comma < 0 ? csv : csv.substring(0, comma)).trim();
        return s.isEmpty() ? null : s;
    }

    /** car_service prints byte[] values as signed decimal (e.g. [0] or [-122, 59, 1]). */
    private static byte[] parseBytes(String csv) {
        String trimmed = csv.trim();
        if (trimmed.isEmpty()) return null;
        String[] parts = trimmed.split(",");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String t = parts[i].trim();
            try {
                out[i] = (byte) Integer.parseInt(t);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static boolean sameValue(Object a, Object b) {
        if (a == b) return true;
        if (a instanceof byte[] && b instanceof byte[]) return Arrays.equals((byte[]) a, (byte[]) b);
        return a != null && a.equals(b);
    }

    /** Throttled per-property raw pedal log so the byte/int scale can be calibrated on-car. */
    private void logPedal(String source, int id, Object v) {
        long now = SystemClock.elapsedRealtime();
        if (now - pedalLogAt.get(id, -100000L) < 400) return;
        pedalLogAt.put(id, now);
        String raw = v instanceof byte[] ? Arrays.toString((byte[]) v) : String.valueOf(v);
        Log.i("StarDash", "pedal " + source + " 0x" + Integer.toHexString(id) + "=" + raw);
    }

    /** 23-model INSTRUMENT_SCREEN_BACKLIGHT (0x21705035), read/write in one property.
     *  Reading is recovered through the dump fallback (3 = lights on, 6 = lights off);
     *  writing is signature-gated, so dimCluster()/restoreCluster() remain no-ops. */
    static final int IC_BACKLIGHT_REQUEST = 561008693, IC_BACKLIGHT_STATUS = 561008693;

    /** Writes an int property; returns null on success or the error text. */
    String setInt(int id, int value) {
        if (props == null) return "car service unavailable";
        try {
            props.setIntProperty(id, 0, value);
            return null;
        } catch (Throwable t) {
            return t.toString();
        }
    }

    int readInt(int id) {
        try {
            if (props != null) return props.getIntProperty(id, 0);
        } catch (Throwable ignored) {
        }
        Object v = zoned.get(id + ":0");
        return v == null ? -1 : asInt(v);
    }

    void stop() {
        stopped = true;
        try {
            if (props != null) props.unregisterListener(callback);
            if (car != null) car.disconnect();
        } catch (Throwable ignored) {
        }
    }

    int version() {
        return version;
    }

    boolean available(int id) {
        Boolean b = ok.get(id);
        return b != null && b;
    }

    Object raw(int id) {
        synchronized (values) {
            return values.get(id);
        }
    }

    boolean known(int id) {
        return raw(id) != null;
    }

    /** km/h; the VHAL property is Q6 fixed point (1/64 km/h per count). */
    float speed() { return asFloat(raw(SPEED)) * SPEED_SCALE; }
    int gear() { Object v = raw(GEAR); return v == null ? -1 : asInt(v); }
    float steer() { return asFloat(raw(STEER)); }
    boolean brake() { return asInt(raw(BRAKE)) > 0; }
    float accel() { return asFloat(raw(ACCEL)); }
    /** AutoHold holding the car: in D or R, standing still, pedal released, brake lights on, for 1.5 s. */
    synchronized boolean autoHold() {
        int g = gear();
        boolean candidate = (g == 12 || g == 14) && known(SPEED) && speed() < 0.5f && !brake()
                && asInt(raw(BRAKE_LIGHT)) == 1;
        long now = SystemClock.elapsedRealtime();
        if (!candidate) {
            avhCandidateSinceMs = -1;
            return false;
        }
        if (avhCandidateSinceMs < 0) avhCandidateSinceMs = now;
        return now - avhCandidateSinceMs >= AVH_DEBOUNCE_MS;
    }
    /** A door switch signal (see DRV_UNLOCKED etc.); false while unknown. */
    boolean on(int id) { return asInt(raw(id)) == 1; }
    boolean positionLight() { return asInt(raw(POSITION)) == 1; }
    boolean epbApplied() { return asInt(raw(EPB)) == 2; }
    boolean lowBeam() { return asInt(raw(LOW_BEAM)) == 1; }
    boolean highBeam() { return asInt(raw(HIGH_BEAM)) == 1; }
    /** Calibrated DOOR_TOUCH_SWITCH zone: 1 = left front, 4 = right front, 0x10/0x40 = rears. */
    boolean doorAjar(int zone) {
        synchronized (values) {
            return asInt(zoned.get(DOOR_TOUCH_SWITCH + ":" + zone)) == 1;
        }
    }
    /** ADAS_ACC_RUNNING_STATE (0x21405146); unavailable until the vendor permission is granted. */
    boolean cruiseActive() { return known(CRUISE_STATE) && asInt(raw(CRUISE_STATE)) != 0; }
    int cruiseSetSpeed() { return known(CRUISE_SET_SPEED) ? asInt(raw(CRUISE_SET_SPEED)) : -1; }

    boolean leftTurn() {
        return asInt(raw(LEFT_TURN)) == 1 || SystemClock.elapsedRealtime() - leftSeenMs < TURN_LATCH_MS;
    }

    boolean rightTurn() {
        return asInt(raw(RIGHT_TURN)) == 2 || SystemClock.elapsedRealtime() - rightSeenMs < TURN_LATCH_MS;
    }

    static String gearName(int g) {
        switch (g) {
            case 10: return "P";
            case 12: return "D";
            case 13: return "N";
            case 14: return "R";
            default: return "-";
        }
    }

    static int asInt(Object v) {
        if (v instanceof Integer) return (Integer) v;
        if (v instanceof Float) return Math.round((Float) v);
        if (v instanceof Boolean) return ((Boolean) v) ? 1 : 0;
        if (v instanceof Long) return (int) (long) (Long) v;
        if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            return b.length > 0 ? b[0] & 0xff : 0;
        }
        return 0;
    }

    static float asFloat(Object v) {
        if (v instanceof Float) return (Float) v;
        if (v instanceof Integer) return (Integer) v;
        if (v instanceof Double) return (float) (double) (Double) v;
        if (v instanceof byte[]) return asInt(v);
        return 0f;
    }
}
