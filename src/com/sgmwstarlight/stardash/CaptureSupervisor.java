package com.sgmwstarlight.stardash;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * Owns StarDash's private AVM capture pipeline on the 2023 Wuling Starlight (MT8666 / Android 9).
 *
 * <p>The head unit's 4 fisheye cameras are exposed through {@code avm3d_service} at system priority;
 * standard Camera2 cannot open them. StarDash therefore injects its own Frida hook
 * ({@code stardash_capture.js}) into {@code avm3d_service} via the head unit's local adbd root shell
 * ({@link RootShell}), and consumes the resulting memfd ring through {@link AvmSource}. There is no
 * dependency on any third-party sentry/bridge app or protocol.
 *
 * <p>Both the hook script and the injector binary are bundled in assets and unpacked once into the
 * app's private files directory, then copied to {@code /data/local/tmp} (0777 world-accessible on
 * this ROM) so the root injector can execute them. The injector is restarted if it dies.
 */
final class CaptureSupervisor {
    private static final String TAG = "StarDash";
    private static final String TMP_SCRIPT = "/data/local/tmp/stardash_capture.js";
    private static final String TMP_INJECT = "/data/local/tmp/stardash_inject";
    private static final String TMP_LOG = "/data/local/tmp/stardash_inject.log";
    private static final String TMP_LAUNCHER = "/data/local/tmp/stardash_capture.sh";
    /** Written by the hook once the client handshake is stable, removed on disconnect / injector start. */
    private static final String TMP_READY = "/data/local/tmp/stardash_capture_ready";

    private static final AtomicBoolean busy = new AtomicBoolean();
    /** A full redeploy requested while a pass is running; consumed by that pass instead of dropped. */
    private static final AtomicBoolean fullPending = new AtomicBoolean();
    private static volatile boolean assetsReady;
    private static volatile long lastInjectMs, lastFullMs;
    /** Two full redeploys in quick succession would kill the injector that just built a connection. */
    private static final long FULL_COOLDOWN_MS = 30_000;
    /** Cold-boot handshake normally lands 4-5 s after the injector relaunch; waiting 12 s only
     *  delayed the camera wake-up on every boot. */
    private static final long FRAME_WAIT_MS = 4000;
    private static final long CAMERA_WAIT_MS = 5000;
    /** Class is first used a few seconds after the app process starts (cold-boot grace window). */
    private static volatile long processStartMs = SystemClock.elapsedRealtime();
    private static volatile String lastResult = "not started";

    private CaptureSupervisor() {
    }

    /** Unpacks bundled assets into the app's private directory. Called on a background thread. */
    private static synchronized boolean prepareAssets(Context c) {
        if (assetsReady) return true;
        File dir = new File(c.getFilesDir(), "capture");
        if (!dir.exists() && !dir.mkdirs()) return false;
        File script = new File(dir, "stardash_capture.js");
        File inject = new File(dir, "stardash_inject");
        File launcher = new File(dir, "stardash_capture.sh");
        try {
            // Always refresh: the bundled hook script changes with the APK, and a stale copy in
            // filesDir would silently keep the old camera/speed behaviour after an update.
            copyRaw(c, "stardash_capture.js", script);
            if (!inject.exists() || inject.length() < 10_000_000) {
                copyGzip(c, "frida-inject.gz", inject);
                if (!inject.setExecutable(true)) return false;
            }
            String sh = "#!/system/bin/sh\n"
                    + "P=$(pidof avm3d_service | awk '{print $1}')\n"
                    + "[ -n \"$P\" ] || exit 2\n"
                    + "for q in /proc/[0-9]*; do\n"
                    + "  [ \"$(readlink $q/exe 2>/dev/null)\" = \"" + TMP_INJECT + "\" ] && exit 0\n"
                    + "done\n"
                    + "setsid nohup " + TMP_INJECT + " -p \"$P\" -s " + TMP_SCRIPT
                    + " > " + TMP_LOG + " 2>&1 < /dev/null &\n"
                    + "exit 0\n";
            writeText(launcher, sh);
            assetsReady = script.length() > 10000 && inject.length() > 10_000_000;
            return assetsReady;
        } catch (Exception e) {
            Log.w(TAG, "capture assets unpack failed: " + e);
            return false;
        }
    }

    private static void copyRaw(Context c, String asset, File dst) throws Exception {
        try (InputStream in = c.getAssets().open(asset); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void copyGzip(Context c, String asset, File dst) throws Exception {
        try (InputStream in = new GZIPInputStream(c.getAssets().open(asset));
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void writeText(File dst, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    /**
     * Ensures the hook is installed and running. Cheap when {@code quick} is true (single shell check);
     * {@code full} also deploys bundled assets and (re)starts the injector if needed.
     *
     * <p>Quick checks are frequent (about once per 1.25 s). While adbd is restarting they can keep the
     * busy flag almost continuously set, so a full redeploy used to be dropped every time. Full
     * requests are now queued: the running pass consumes them as soon as it finishes.
     *
     * @return false only when a quick check could not start; full requests always return true
     *         (started immediately or queued).
     */
    static boolean ensure(final Context c, final boolean full) {
        if (full) fullPending.set(true);
        if (!busy.compareAndSet(false, true)) return full;
        new Thread(() -> {
            try {
                boolean isFull = fullPending.getAndSet(false) && fullAllowed();
                run(c, isFull);
                while (fullPending.getAndSet(false)) {
                    if (fullAllowed()) run(c, true);
                }
            } finally {
                busy.set(false);
            }
        }, "CaptureSupervisor").start();
        return true;
    }

    private static boolean fullAllowed() {
        return System.currentTimeMillis() - lastFullMs >= FULL_COOLDOWN_MS;
    }

    private static void run(Context c, boolean full) {
        long t0 = System.currentTimeMillis();
        try {
            // A full redeploy is queued; let it take the busy slot instead of starting another
            // quick pass that only delays the injector by a few seconds.
            if (!full && fullPending.get()) return;
            if (full && !prepareAssets(c)) {
                lastResult = "assets unpack failed";
                Log.w(TAG, "capture: " + lastResult);
                return;
            }
            File dir = new File(c.getFilesDir(), "capture");
            String shell;
            if (full) {
                String script = RootShell.q(new File(dir, "stardash_capture.js").getAbsolutePath());
                String inject = RootShell.q(new File(dir, "stardash_inject").getAbsolutePath());
                String launcher = RootShell.q(new File(dir, "stardash_capture.sh").getAbsolutePath());
                shell = "cp " + script + " " + TMP_SCRIPT + "; chmod 644 " + TMP_SCRIPT + "; "
                        + "[ -x " + TMP_INJECT + " ] || cp " + inject + " " + TMP_INJECT + "; chmod 755 " + TMP_INJECT + "; "
                        + "cp " + launcher + " " + TMP_LAUNCHER + "; chmod 755 " + TMP_LAUNCHER + "; "
                        // The launcher skips injection while an old injector is alive; without this
                        // restart a refreshed hook script would never be loaded into avm3d_service.
                        + "kill $(pidof stardash_inject) 2>/dev/null; sleep 1; "
                        // Killing the injector leaves its ready marker behind; a stale marker makes
                        // waitForFrames() return immediately and skip activateCamera(), so the fresh
                        // hook never sees a frame or opens its socket. Clear it before relaunch.
                        + "rm -f " + TMP_READY + "; "
                        // Launch detached inside the same root shell: a plain `sh launcher` forks a
                        // child that the adbd session tears down, which used to cost a second
                        // setsid round trip (~6 s) on every boot.
                        + "setsid sh " + TMP_LAUNCHER + " 2>&1";
            } else {
                shell = "sh " + TMP_LAUNCHER + " 2>&1";
            }
            RootShell.Result r = RootShell.runRoot(shell, 45);
            lastResult = r.code == 0 ? "ok" : "rc=" + r.code + " " + r.out;
            if (r.code != 0) {
                Log.w(TAG, "capture supervisor: " + lastResult);
                return;
            }
            if (!full) return;
            lastInjectMs = System.currentTimeMillis();
            lastFullMs = lastInjectMs;
            Log.i(TAG, "capture supervisor started (+" + (lastInjectMs - t0) + "ms): "
                    + r.out.replace('\n', ' '));
            // The launcher was already started detached by the root shell above; just let it fork.
            sleep(400);
            boolean alive = injectorAlive();
            Log.i(TAG, "capture supervisor: injector " + (alive ? "relaunched" : "not alive after launch")
                    + " (+" + (System.currentTimeMillis() - t0) + "ms)");
            // AImageReader hooks install at load, but no frames arrive until the system AVM UI wakes the
            // cameras once. Do that ourselves only while parked (never disturb the driver), then bring
            // StarDash back to the foreground; the hook keeps streaming in background_bridge mode.
            long tw = System.currentTimeMillis();
            boolean frames = waitForFrames(FRAME_WAIT_MS);
            Log.i(TAG, "capture supervisor: frame wait " + (System.currentTimeMillis() - tw)
                    + "ms frames=" + frames);
            if (!frames) activateCamera();
            Log.i(TAG, "capture supervisor: full pass done (+" + (System.currentTimeMillis() - t0) + "ms)");
        } catch (Throwable t) {
            lastResult = t.toString();
            Log.w(TAG, "capture supervisor failed: " + t);
        }
    }

    private static boolean injectorAlive() {
        try {
            RootShell.Result r = RootShell.run("pidof stardash_inject", 10);
            return r.code == 0 && !r.out.trim().isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True only when the hook has actually delivered stable frames to its client. The socket file
     *  itself can survive a dead injector, so checking its existence used to skip camera activation. */
    private static boolean waitForFrames(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        File ready = new File(TMP_READY);
        while (System.currentTimeMillis() < end) {
            if (ready.exists()) return true;
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return ready.exists();
    }

    /** Wakes the system 360 UI once, only while the car is stationary, so the driver is never
     *  disturbed. After that one activation the hook keeps the cameras alive at any speed; see
     *  ALWAYS_KEEP_CAMERA in stardash_capture.js. */
    private static void activateCamera() {
        if (!stationary()) {
            Log.i(TAG, "capture supervisor: skip camera activation (car moving)");
            return;
        }
        String start = "am start -n com.desaysv.inneravmservice/.InnerAvmActivity >/dev/null 2>&1";
        if (!RootShell.runRoot(start, 15).ok()) return;
        boolean frames = waitForFrames(CAMERA_WAIT_MS);
        // Always take the screen back, even when the activation produced no frame: leaving the
        // factory 360 UI in front of the driver would be worse than a failed capture attempt.
        RootShell.runRoot("am start -n com.sgmwstarlight.stardash/.MainActivity >/dev/null 2>&1", 15);
        if (frames) {
            lastResult = "camera activated";
            Log.i(TAG, "capture supervisor: camera activated, StarDash foregrounded");
        } else {
            Log.w(TAG, "capture supervisor: camera activation did not produce a frame");
        }
    }

    /** True when the car is not moving. Reads VHAL directly instead of the dumpsys "All Events"
     *  cache: right after boot that cache has no gear/speed entries yet, which used to block the
     *  one activation that opens the cameras. */
    private static boolean stationary() {
        RecorderService svc = RecorderService.instance;
        if (svc == null || svc.vehicle == null) return false;
        VehicleState v = svc.vehicle;
        if (v.gear() == 10) return true; // P gear
        if (v.known(VehicleState.SPEED)) return v.speed() < 1f;
        // VHAL has not reported speed yet. On a cold boot the car cannot be moving, so allow one
        // activation; limited to the first minute so a broken signal cannot do this while driving.
        return SystemClock.elapsedRealtime() - processStartMs < 60_000;
    }

    static String status() {
        return lastResult;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
