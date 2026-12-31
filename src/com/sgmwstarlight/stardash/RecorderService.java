package com.sgmwstarlight.stardash;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.content.res.Configuration;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

/** Owns the recorder, vehicle signals, info bar and floating views for the life of the process. */
public final class RecorderService extends Service {
    static final String ACTION_START = "com.sgmwstarlight.stardash.START";
    static final String ACTION_STOP = "com.sgmwstarlight.stardash.STOP";
    static final String ACTION_KEEPALIVE = "com.sgmwstarlight.stardash.KEEPALIVE";
    static final String ACTION_PREVIEW = "com.sgmwstarlight.stardash.PREVIEW";
    /** Debug: start a parking event as if motion had been seen (to test what reacts to events). */
    static final String ACTION_TEST_EVENT = "com.sgmwstarlight.stardash.TEST_EVENT";
    /** Debug: send an instrument cluster backlight request (value 1..11). */
    static final String ACTION_IC_BACKLIGHT = "com.sgmwstarlight.stardash.IC_BACKLIGHT";
    /** Debug: plays the side-rear warning sound on one side, to check the left and right speakers. */
    static final String ACTION_BSD_SOUND = "com.sgmwstarlight.stardash.BSD_SOUND";
    /** Debug: checks the root shell used for formatting the USB stick (read-only commands). */
    static final String ACTION_ROOT_TEST = "com.sgmwstarlight.stardash.ROOT_TEST";
    /** Debug: forces one AdbGuard startup pass and logs the local adbd state. */
    static final String ACTION_ADB_CHECK = "com.sgmwstarlight.stardash.ADB_CHECK";
    /** Debug: runs the engineering-UI tap flow once, without rebooting the car. */
    static final String ACTION_ADB_TAP = "com.sgmwstarlight.stardash.ADB_TAP";
    /** Debug / manual recovery: redeploys the capture hook (injector + camera wake-up). */
    static final String ACTION_CAPTURE_FULL = "com.sgmwstarlight.stardash.CAPTURE_FULL";
    /** Debug: turn RTMP push on/off and optionally set the URL, without touching the UI. */
    static final String ACTION_RTMP = "com.sgmwstarlight.stardash.RTMP";
    static volatile RecorderService instance;

    Config config;
    VehicleState vehicle;
    InfoBar bar;
    Recorder recorder;
    MirrorController mirror;
    private final DvrStatusBar statusIcon = new DvrStatusBar();
    private final Handler main = new Handler(Looper.getMainLooper());
    private StatusIconOverlay overlayIcon;
    private RecordStatusOverlay statusOverlay;
    private LanVideoServer lan;
    private int lanPort;
    private final WallpaperMode wallpaper = new WallpaperMode();
    private ForegroundApp foreground;
    private int tickCount;
    private HandlerThread barThread;
    private Handler barHandler;
    private Notification.Builder notification;
    private String lastNotice = "";

    static void start(Context c, String action) {
        Intent i = new Intent(c, RecorderService.class);
        if (action != null) i.setAction(action);
        c.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Ui.apply(this); // palette follows the system day/night mode
        instance = this;
        config = new Config(this);
        vehicle = new VehicleState();
        vehicle.start(this);
        restoreCluster(); // in case sentry mode ended without restoring (app killed)
        bar = new InfoBar(this);
        recorder = new Recorder(config, vehicle, bar);
        mirror = new MirrorController(this, config, vehicle, recorder);

        Intent open = new Intent(this, MainActivity.class);
        notification = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("行车记录")
                .setContentText("正在启动…")
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        startForeground(1, notification.build());

        overlayIcon = new StatusIconOverlay(this);
        statusOverlay = new RecordStatusOverlay(this, config);
        wallpaper.start(this);
        foreground = new ForegroundApp(this);
        statusIcon.start(this, () -> {
            Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });

        barThread = new HandlerThread("InfoBar");
        barThread.start();
        barHandler = new Handler(barThread.getLooper());
        barHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    bar.draw(vehicle, modeLabel());
                } catch (RuntimeException e) {
                    Log.w("StarDash", "bar draw failed", e);
                }
                updateNotification();
                int iconState = statusIconState();
                statusIcon.update(iconState);
                StatusIconOverlay.State overlayState = iconState == DvrStatusBar.CLOSED ? StatusIconOverlay.State.HIDDEN
                        : iconState == DvrStatusBar.EMERGENCY ? StatusIconOverlay.State.EVENT
                        : iconState == DvrStatusBar.ABNORMAL ? StatusIconOverlay.State.ERROR
                        : StatusIconOverlay.State.RECORDING;
                boolean checkFront = (tickCount++ % 4) == 0; // about once a second
                if (checkFront) UsbStorage.refresh(RecorderService.this);
                if ((tickCount % 5) == 0) CaptureSupervisor.ensure(RecorderService.this, false);
                if ((tickCount % 240) == 0) AdbGuard.ensure(RecorderService.this, false); // ~60 s
                if ((tickCount % 4) == 0) { // ~1 s: picks up settings changes
                    recorder.refreshRtmp();
                    refreshLan();
                }
                boolean usbIcon = UsbStorage.iconShown;
                boolean chipOn = config.statusOverlay();
                String chipText = overlayText();
                int chipColor = overlayColor();
                main.post(() -> {
                    // Fixed spot left of the usual six icons; SystemUI's USB icon pushes the group one slot left.
                    // (Reading the status bar to follow every icon was tried and dropped: too slow to follow
                    // changes, and it cost CPU.)
                    overlayIcon.setSlot(StatusIconOverlay.DEFAULT_SLOT + (usbIcon ? 1 : 0));
                    if (checkFront) {
                        boolean home = "com.sgmw.launcher".equals(foreground.poll());
                        int mode = wallpaper.mode();
                        overlayIcon.setTint(home && (mode == 0 || mode == 1) ? mode : -1);
                    }
                    overlayIcon.show(overlayState);
                    statusOverlay.update(chipOn, chipText, chipColor);
                });
                barHandler.postDelayed(this, 250);
            }
        });

        new Thread(() -> {
            // Keep our accessibility service enabled across reboots; appending it does not touch
            // the factory voice service and needs no root channel.
            AdbTapService.ensureEnabled(this);
            // Must run before anything that needs RootShell: if adbd is down, recover it first,
            // otherwise the capture hook, auto-grant and signal fallback would all fail on boot.
            AdbGuard.ensureBlocking(this);
            CaptureSupervisor.ensure(this, true); // own frida hook + injector, no third-party bridge
            // Permissions missing (e.g. installed without the README's grant step): fix them through
            // the head unit's own adb before the first file is opened.
            Permissions.autoGrant(this);
            Storage.recoverAll();
            recorder.setRecording(config.prefs().getBoolean("recordingOn", config.autoStart()));
            recorder.start();
        }, "Startup").start();
        mirror.start();
        scheduleKeepAlive();
    }

    String modeLabel() {
        if (!recorder.recordingWanted()) return null;
        switch (recorder.mode) {
            case PARKING:
                return "停车缩时 ×" + Math.round(25f / Math.max(1, config.timelapseFps()));
            case EVENT:
                return "停车事件";
            default:
                return null;
        }
    }

    /** Maps recorder state onto the factory DVR icon: recording, event (lock icon), fault, closed, starting. */
    private int statusIconState() {
        if (!recorder.recordingWanted()) return DvrStatusBar.CLOSED;
        if (!recorder.sourceOk || !recorder.lastError.isEmpty()) return DvrStatusBar.ABNORMAL;
        if (!recorder.encoding) return DvrStatusBar.INIT;
        if (recorder.mode == Recorder.Mode.EVENT) return DvrStatusBar.EMERGENCY;
        return DvrStatusBar.RECORDING;
    }

    void setRecording(boolean on) {
        config.prefs().edit().putBoolean("recordingOn", on).apply();
        recorder.setRecording(on);
    }

    /** Short text and dot colour for the draggable status chip. */
    private String overlayText() {
        if (!recorder.recordingWanted()) return "已暂停";
        if (!recorder.sourceOk) return "等待画面";
        if (!recorder.encoding) return "启动中";
        if (!recorder.lastError.isEmpty()) return "录制异常";
        if (recorder.mode == Recorder.Mode.EVENT) return "事件录制";
        if (recorder.mode == Recorder.Mode.PARKING) return "停车监控";
        return "录制中";
    }

    private int overlayColor() {
        if (!recorder.recordingWanted()) return Ui.SUB;
        if (!recorder.sourceOk || !recorder.encoding) return Ui.AMBER;
        if (!recorder.lastError.isEmpty() || recorder.mode != Recorder.Mode.PARKING) return Ui.RED;
        return Ui.GREEN;
    }

    /** Applies the settings-page switch immediately instead of waiting for the next poll. */
    void refreshStatusOverlay() {
        if (statusOverlay == null) return;
        main.post(() -> statusOverlay.update(config.statusOverlay(), overlayText(), overlayColor()));
    }

    /** Applies the RTMP switch / URL immediately (also used by the adb debug action). */
    void refreshRtmp() {
        if (recorder != null) recorder.refreshRtmp();
    }

    /** Actual listening port of the LAN server, or 0 when it is not running. */
    synchronized int lanPortRunning() {
        return lan != null && lan.isRunning() ? lanPort : 0;
    }

    /** Idempotent start/stop of the LAN playback server, matching the settings switch. */
    synchronized void refreshLan() {
        boolean want = config.lanEnabled();
        int port = config.lanPort();
        if (!want || port != lanPort) {
            if (lan != null) {
                lan.stop();
                lan = null;
            }
            lanPort = 0;
        }
        if (want && lan == null) {
            LanVideoServer s = new LanVideoServer(port);
            s.start();
            lan = s;
            lanPort = port;
        }
    }

    private void updateNotification() {
        String text;
        if (!recorder.recordingWanted()) text = "已暂停录制";
        else if (!recorder.sourceOk) text = "等待 360 画面…";
        else if (recorder.mode == Recorder.Mode.DRIVE) text = "行车录制中";
        else if (recorder.mode == Recorder.Mode.PARKING) text = "停车监控中";
        else text = "停车事件录制中";
        if (!text.equals(lastNotice)) {
            lastNotice = text;
            notification.setContentText(text);
            startForeground(1, notification.build());
        }
    }

    private void scheduleKeepAlive() {
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        Intent i = new Intent(this, BootReceiver.class).setAction(ACTION_KEEPALIVE);
        PendingIntent pi = PendingIntent.getBroadcast(this, 1, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        am.setRepeating(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 300_000, 300_000, pi);
    }

    /** Cluster backlight level (status value 3..11) saved by sentry mode, restored when it ends. */
    private static final String IC_SAVED = "sentryIcLevel";

    /** Sentry: turns the instrument cluster down to its lowest level (it cannot be switched off). */
    void dimCluster() {
        int cur = vehicle.readInt(VehicleState.IC_BACKLIGHT_STATUS);
        if (cur < 3 || cur > 11) {
            Log.i("StarDash", "cluster backlight " + cur + ", already lowest or unknown");
            return;
        }
        config.prefs().edit().putInt(IC_SAVED, cur).commit();
        String err = vehicle.setInt(VehicleState.IC_BACKLIGHT_REQUEST, 2);
        Log.i("StarDash", "cluster backlight " + cur + " -> 2" + (err == null ? "" : " failed: " + err));
    }

    /** Puts back the level saved by {@link #dimCluster()}, if any. */
    void restoreCluster() {
        int saved = config.prefs().getInt(IC_SAVED, -1);
        if (saved < 3 || saved > 11) return;
        String err = vehicle.setInt(VehicleState.IC_BACKLIGHT_REQUEST, saved);
        if (err == null) config.prefs().edit().remove(IC_SAVED).commit();
        Log.i("StarDash", "cluster backlight restored to " + saved + (err == null ? "" : " failed: " + err));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) setRecording(true);
        else if (ACTION_STOP.equals(action)) setRecording(false);
        else if (ACTION_PREVIEW.equals(action) && intent != null) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.PREVIEW --es side LEFT --ei seconds 20
            String side = intent.getStringExtra("side");
            int seconds = intent.getIntExtra("seconds", 5);
            try {
                mirror.preview(MirrorController.Side.valueOf(side == null ? "LEFT" : side), seconds * 1000L);
            } catch (IllegalArgumentException ignored) {
            }
        } else if (ACTION_TEST_EVENT.equals(action)) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.TEST_EVENT   (parking monitoring must be running)
            recorder.forceEvent = true;
        } else if (ACTION_BSD_SOUND.equals(action) && intent != null) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.BSD_SOUND --es side LEFT --ei seconds 3
            String side = intent.getStringExtra("side");
            int seconds = intent.getIntExtra("seconds", 3);
            mirror.blindSpot.testSound("RIGHT".equals(side) ? MirrorController.Side.RIGHT : MirrorController.Side.LEFT,
                    seconds * 1000L);
        } else if (ACTION_RTMP.equals(action) && intent != null) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.RTMP --ez on true --es url rtmp://192.0.2.1:1935/live/stardash
            if (intent.hasExtra("url")) config.put("rtmpUrl", intent.getStringExtra("url"));
            if (intent.hasExtra("on")) config.put("rtmpEnabled", intent.getBooleanExtra("on", false));
            refreshRtmp();
            Log.i("StarDash", "rtmp action -> " + config.rtmpEnabled() + " " + config.rtmpUrl());
        } else if (ACTION_ROOT_TEST.equals(action)) {
            new Thread(() -> {
                RootShell.Result r = RootShell.run("id -u; sm list-volumes public; ls /system/bin/newfs_msdos", 20);
                Log.i("StarDash", "root test " + r.code + ": " + r.out.replace("\n", " | "));
            }).start();
        } else if (ACTION_ADB_CHECK.equals(action)) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.ADB_CHECK
            new Thread(() -> {
                AdbGuard.ensureBlocking(this);
                Log.i("StarDash", "adb check -> " + AdbGuard.status());
            }).start();
        } else if (ACTION_ADB_TAP.equals(action)) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.ADB_TAP
            AdbTapService.ensureEnabled(this);
            Log.i("StarDash", "adb tap action -> " + AdbTapService.forceOnce());
        } else if (ACTION_CAPTURE_FULL.equals(action)) {
            // adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.CAPTURE_FULL
            Log.i("StarDash", "capture full action -> " + CaptureSupervisor.ensure(this, true));
        } else if (ACTION_IC_BACKLIGHT.equals(action) && intent != null) {
            // Debug, cluster backlight only: adb shell am startservice -n com.sgmwstarlight.stardash/.RecorderService
            //     -a com.sgmwstarlight.stardash.IC_BACKLIGHT --ei value 1   (1 = dimming closed, 2..11 = level 1..10)
            int v = intent.getIntExtra("value", -1);
            if (v >= 1 && v <= 11) {
                String err = vehicle.setInt(VehicleState.IC_BACKLIGHT_REQUEST, v);
                Log.i("StarDash", "IC backlight request " + v + (err == null ? " sent" : " failed: " + err)
                        + ", status now " + vehicle.readInt(VehicleState.IC_BACKLIGHT_STATUS));
            }
        }
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshTheme();
    }

    /** Re-applies the palette to the service-owned views after a day/night or settings change. */
    void refreshTheme() {
        Ui.apply(this);
        // Day/night switch: reload so the icon matches the other status bar icons.
        if (overlayIcon != null) overlayIcon.refresh();
        if (statusOverlay != null) statusOverlay.applyTheme();
    }

    @Override
    public void onDestroy() {
        statusIcon.update(DvrStatusBar.CLOSED);
        main.post(() -> {
            overlayIcon.remove();
            if (statusOverlay != null) statusOverlay.remove();
        });
        if (lan != null) {
            lan.stop();
            lan = null;
        }
        mirror.stop();
        recorder.stop();
        vehicle.stop();
        barThread.quitSafely();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
