package com.sgmwstarlight.stardash;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the head unit's own adbd listening on 127.0.0.1:5557 after boot.
 *
 * <p>Everything privileged in StarDash - the Frida capture hook ({@link CaptureSupervisor}),
 * {@link Permissions#autoGrant}, USB formatting, and the low-rate vehicle-signal fallback - goes
 * through {@link RootShell}, which speaks to that local adbd. If ADB debugging is switched off, or a
 * reboot leaves adbd down, an ordinary app has no root channel left to repair it: the untrusted_app
 * SELinux domain cannot write {@code service.adb.tcp.port}, nor start/stop adbd.
 *
 * <p>The way out is {@code WRITE_SECURE_SETTINGS}. AOSP marks it
 * {@code signature|privileged|development}, so while adb is healthy it can be pre-granted with
 * {@code pm grant}. Afterwards {@link Settings.Global#ADB_ENABLED} is writable from the app, and
 * system_server's AdbService observer restarts adbd on a 0->1 edge; adbd then picks up the
 * persistent TCP port property and starts listening again. No system partition is touched.
 *
 * <p>On this head unit the factory "wireless ADB" switch is the persistent property
 * {@code persist.internet.adb_enable}: without it adbd only registers a USB transport on boot and
 * never listens on TCP. {@link #prepare} sets that property (plus the TCP port) while adb is healthy,
 * which gives adbd a root TCP listener for the first ~24 s of every boot. That alone is not enough:
 * the factory engineering-mode app sets {@code sys.wifiadb.enable=false} and stops adbd on
 * BOOT_COMPLETED, and the vendor init rc then pins the TCP port to 0. An early-window detached
 * keeper (0.1.5-0.1.8) was tried and reverted: adbd cleans up its own descendants on every
 * restart, so a root helper launched from an adbd shell session cannot survive. Runtime recovery
 * through ADB_ENABLED is only a fallback and cannot replace the factory switch.
 *
 * <p>Since 0.2.3 the missing factory switch is written by the vendor's own "remote upgrade"
 * engineering page, tapped through {@link AdbTapService} (an accessibility service). That service
 * is appended to the secure accessibility setting while adb is healthy; on boot, if the port stays
 * down after the ADB_ENABLED toggle, the UI tap flow is requested once. No system partition is
 * touched and no screen is taken outside the first minutes after boot.
 *
 * <p>Hard limit of the platform security model: if adb was never up on this install (so the
 * pre-grant never happened and the accessibility service was never enabled), an app cannot enable
 * adb by itself. One external enable is required.
 */
final class AdbGuard {
    static final int PORT = 5557;
    private static final String TAG = "StarDash";
    private static final String PKG = "com.sgmwstarlight.stardash";
    private static final String SECURE = Manifest.permission.WRITE_SECURE_SETTINGS;
    private static final long MIN_INTERVAL_MS = 20_000;
    /** After the engineering-page tap the vendor rc restarts adbd; give it a few seconds to settle
     *  before deploying the capture hook, otherwise the root shell races the restart. */
    private static final long CAPTURE_DELAY_MS = 6_000;
    private static final long CAPTURE_STABLE_DEADLINE_MS = 45_000;

    private static final AtomicBoolean busy = new AtomicBoolean();
    private static volatile long lastCheckMs, nextRecoverMs;
    private static volatile int recoverFails;
    private static volatile boolean captureRetried;
    private static volatile String lastResult = "未检查";

    private AdbGuard() {
    }

    /** Short text shown on the settings page. */
    static String status() {
        return lastResult;
    }

    /**
     * @param full startup pass: also pre-grants the recovery permission and checks the persistent
     *             TCP port property. Periodic passes only probe the port and recover when needed.
     */
    static void ensure(final Context c, final boolean full) {
        long now = System.currentTimeMillis();
        if (!full && now - lastCheckMs < MIN_INTERVAL_MS) return;
        if (!busy.compareAndSet(false, true)) return;
        lastCheckMs = now;
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                check(app, full);
            } finally {
                busy.set(false);
            }
        }, "AdbGuard").start();
    }

    /** Synchronous startup pass, for callers already on a background thread. */
    static void ensureBlocking(Context c) {
        if (!busy.compareAndSet(false, true)) return;
        lastCheckMs = System.currentTimeMillis();
        try {
            check(c.getApplicationContext(), true);
        } finally {
            busy.set(false);
        }
    }

    private static void check(Context c, boolean full) {
        if (!new Config(c).adbGuard()) {
            lastResult = "已关闭";
            return;
        }
        if (portOpen()) {
            if (full) prepare(c);
            lastResult = "本机 ADB 正常（127.0.0.1:" + PORT + "）";
            return;
        }
        recover(c);
    }

    /** Called only while adb is healthy: pre-seeds the persistent properties. Only persist.*
     *  properties are written here; adbd is not restarted. */
    private static void prepare(Context c) {
        AdbTapService.ensureEnabled(c);
        if (c.checkSelfPermission(SECURE) != PackageManager.PERMISSION_GRANTED) {
            RootShell.Result r = RootShell.run("pm grant " + PKG + " " + SECURE, 15);
            Log.i(TAG, "adb guard: pre-grant WRITE_SECURE_SETTINGS -> "
                    + (r.ok() ? "ok" : "rc=" + r.code + " " + r.out.replace('\n', ' ')));
        }
        RootShell.Result cur = RootShell.run(
                "getprop persist.internet.adb_enable; getprop persist.adb.tcp.port", 10);
        String[] v = cur.ok() ? cur.out.trim().split("\\s+") : new String[0];
        StringBuilder fix = new StringBuilder();
        if (v.length < 1 || !"1".equals(v[0])) fix.append("setprop persist.internet.adb_enable 1; ");
        if (v.length < 2 || !String.valueOf(PORT).equals(v[1]))
            fix.append("setprop persist.adb.tcp.port ").append(PORT).append("; ");
        if (fix.length() > 0) {
            RootShell.Result set = RootShell.run(fix.toString(), 10);
            Log.i(TAG, "adb guard: persist wireless ADB props -> " + fix
                    + " (was " + cur.out.trim().replace('\n', ' ') + ", rc=" + set.code + ")");
        }
    }

    /** Port closed: toggle the global ADB switch so system_server restarts adbd. */
    private static void recover(Context c) {
        // Toggling ADB_ENABLED restarts adbd on this ROM; back off after failures instead of
        // restarting adbd every minute while the factory wireless-ADB switch is off.
        if (System.currentTimeMillis() < nextRecoverMs) {
            lastResult = "本机 ADB 未启动，等待下次重试";
            return;
        }
        int enabled = -1;
        try {
            enabled = Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
        } catch (Throwable ignored) {
        }
        boolean secure = c.checkSelfPermission(SECURE) == PackageManager.PERMISSION_GRANTED;
        Log.w(TAG, "adb guard: local adbd not listening, adb_enabled=" + enabled + ", secure=" + secure);
        if (!secure) {
            lastResult = "本机 ADB 未启动，且缺少恢复权限（需在 ADB 开启时启动过一次）";
            backoff();
            return;
        }
        // A change of value is what triggers AdbService's observer; 1 -> 0 -> 1 always gives an edge.
        if (enabled != 0) {
            if (!put(c, 0)) {
                lastResult = "写入 ADB 开关失败";
                backoff();
                return;
            }
            sleep(300);
        }
        if (!put(c, 1)) {
            lastResult = "写入 ADB 开关失败";
            backoff();
            return;
        }
        for (int i = 0; i < 25 && !portOpen(); i++) sleep(400);
        if (!portOpen()) {
            lastResult = "已请求开启 ADB，端口仍未监听";
            Log.w(TAG, "adb guard: " + lastResult);
            // The vendor init rc pins the TCP port to 0 until sys.wifiadb.enable=true is written.
            // Only the factory engineering UI (a priv-app) can write that property; ask our
            // accessibility service to tap it once instead of touching the system partition.
            if (AdbTapService.requestEnable(c)) lastResult = "本机 ADB 未启动，正在通过工程模式开启";
            backoff();
            return;
        }
        recoverFails = 0;
        nextRecoverMs = 0;
        lastResult = "已自动恢复本机 ADB（127.0.0.1:" + PORT + "）";
        Log.i(TAG, "adb guard: " + lastResult);
        // adbd can restart as shell on this ROM; CaptureSupervisor needs it back at root.
        RootShell.Result id = RootShell.run("id -u", 10);
        if (!"0".equals(id.out.trim())) RootShell.runRoot("id -u", 10);
    }

    /**
     * Waits for the port after the engineering-UI tap flow, then redeploys the capture hook once.
     * Deliberately does NOT run a full {@code check}: flipping ADB_ENABLED while the vendor rc is
     * restarting adbd would restart it again.
     */
    static void refreshStatus(Context c) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            // The vendor rc needs up to ~20 s to restart adbd after the engineering-page tap. A
            // single early check used to see a closed port and give up for the whole boot, leaving
            // the capture hook never deployed (adb up, recording down).
            boolean up = false;
            for (int i = 0; i < 30; i++) {
                if (portOpen()) { up = true; break; }
                sleep(2000);
            }
            lastCheckMs = System.currentTimeMillis();
            recoverFails = 0;
            nextRecoverMs = 0;
            lastResult = up ? "本机 ADB 正常（127.0.0.1:" + PORT + "）" : "已通过工程模式开启 WIFI ADB，等待端口";
            if (!up || captureRetried) return;
            // Startup's full deployment ran while adbd was down and failed; periodic checks are
            // quick-only (injector relaunch, no camera wake-up). Wait until the port and root shell
            // are both stable for a few seconds before requesting the full redeploy, so injection
            // does not race adbd/camera service startup.
            captureRetried = true;
            long stableSince = 0;
            long deadline = System.currentTimeMillis() + CAPTURE_STABLE_DEADLINE_MS;
            while (System.currentTimeMillis() < deadline) {
                if (portOpen() && rootReady()) {
                    if (stableSince == 0) stableSince = System.currentTimeMillis();
                    if (System.currentTimeMillis() - stableSince >= CAPTURE_DELAY_MS) break;
                } else {
                    stableSince = 0;
                }
                sleep(1000);
            }
            Log.i(TAG, "adb guard: adb stable for " + (stableSince == 0 ? 0
                    : System.currentTimeMillis() - stableSince) + "ms, redeploying capture hook");
            CaptureSupervisor.ensure(app, true);
            Log.i(TAG, "adb guard: capture hook redeploy requested after adb recovery");
        }, "AdbRecovery").start();
    }

    private static boolean rootReady() {
        try {
            RootShell.Result r = RootShell.runRoot("id -u", 10);
            return r.ok() && "0".equals(r.out.trim());
        } catch (Throwable t) {
            return false;
        }
    }

    private static void backoff() {
        recoverFails++;
        nextRecoverMs = System.currentTimeMillis() + Math.min(300_000L, 60_000L * recoverFails);
    }

    private static boolean portOpen() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 700);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean put(Context c, int value) {
        try {
            return Settings.Global.putInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, value);
        } catch (Throwable t) {
            Log.w(TAG, "adb guard: put adb_enabled=" + value + " failed: " + t);
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
