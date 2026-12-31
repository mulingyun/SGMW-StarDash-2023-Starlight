package com.sgmwstarlight.stardash;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Restores the factory wireless-ADB switch through the "remote upgrade" engineering UI.
 *
 * <p>Why a UI tap is needed: on this head unit the engineering-mode app writes
 * {@code sys.wifiadb.enable=false} and stops adbd on BOOT_COMPLETED, and the vendor init rc then
 * pins {@code service.adb.tcp.port} to 0. Only a privileged app can write {@code sys.wifiadb.enable}
 * (SELinux {@code system_prop}); an ordinary app cannot, even with WRITE_SECURE_SETTINGS. The
 * "remote upgrade" app ({@code com.carota.sgmw}) is a priv-app whose hidden engineering page has a
 * "开启WIFI adb" button that does exactly that write. Tapping it makes the vendor init rc set port
 * 5557 and restart adbd, which is what the whole capture chain needs.
 *
 * <p>The service is enabled once with {@link #ensureEnabled(Context)} while adb is healthy (or at
 * boot through WRITE_SECURE_SETTINGS), and is bound by the system on every subsequent boot. It is
 * appended to {@code enabled_accessibility_services} with ':' so the factory voice service stays on.
 * No system partition is touched, no su/root helper is used, and no screen is taken outside the
 * first minutes after boot.
 *
 * <p>Entry gesture (from the CarOTA dex): tapping the hidden left/right bottom corners increments
 * two counters; when both reach 4 within 3000 ms, {@code EngineeringActivity} (not exported) opens.
 * The owner reports "five simultaneous taps"; we do up to five two-finger taps but stop as soon as
 * the engineering page appears, so an extra tap can never land on an engineering-page button.
 */
public final class AdbTapService extends AccessibilityService {
    private static final String TAG = "StarDash";
    private static final String PKG = "com.sgmwstarlight.stardash";
    private static final String CAROTA = "com.carota.sgmw";
    private static final String MAIN_ACTIVITY = CAROTA + ".ui.MainActivity";
    private static final String ID_LEFT = CAROTA + ":id/btn_engineer_left";
    private static final String ID_RIGHT = CAROTA + ":id/btn_engineer_right";
    private static final String ID_WIFI_ADB = CAROTA + ":id/btn_engineer_wifi_adb";
    /** 1920x1080 head unit fallbacks if view ids are unavailable. */
    private static final int[] POS_LEFT = {200, 879};
    private static final int[] POS_RIGHT = {1820, 879};
    private static final int[] POS_WIFI_ADB = {590, 221};
    /** Only during the first minutes after boot: never steal the screen while driving. */
    private static final long BOOT_WINDOW_MS = 300_000;
    private static final long RETRY_COOLDOWN_MS = 300_000;

    private static volatile AdbTapService instance;
    private static volatile boolean pending, running;
    private static volatile long nextAllowedMs;
    private static volatile String lastResult = "未启用";

    /** Short text shown on the settings page. */
    static String status() { return lastResult; }

    /**
     * Appends our service to the secure accessibility setting (colon-separated) without removing
     * existing services, and turns the accessibility master switch on. Needs the pre-granted
     * WRITE_SECURE_SETTINGS permission; safe to call repeatedly.
     */
    static boolean ensureEnabled(Context c) {
        if (c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            lastResult = "未启用（缺少 WRITE_SECURE_SETTINGS）";
            return false;
        }
        try {
            String flat = PKG + "/" + AdbTapService.class.getName();
            String cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null || !cur.contains(flat)) {
                String next = (cur == null || cur.trim().isEmpty()) ? flat : cur + ":" + flat;
                if (!Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)) {
                    lastResult = "启用失败（写入设置被拒）";
                    return false;
                }
                Log.i(TAG, "adb tap: appended accessibility service, kept " + cur);
            }
            Settings.Secure.putInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            if (instance == null) lastResult = "已启用，等待系统绑定";
            else lastResult = "已启用";
            return true;
        } catch (Throwable t) {
            lastResult = "启用失败：" + t;
            Log.w(TAG, "adb tap: enable failed: " + t);
            return false;
        }
    }

    /** Called by AdbGuard when the local adbd port is still down after the ADB_ENABLED toggle. */
    static boolean requestEnable(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (running || now < nextAllowedMs) return false;
        if (now > BOOT_WINDOW_MS) {
            lastResult = "未执行（非开机阶段，避免占用前台）";
            return false;
        }
        AdbTapService svc = instance;
        if (svc == null) {
            // System has not bound us yet (or the setting was just written). Retry on bind.
            pending = true;
            ensureEnabled(c);
            return true;
        }
        return svc.startFlow();
    }

    /** Debug entry, so the flow can be tried without rebooting the car. */
    static boolean forceOnce() {
        AdbTapService svc = instance;
        if (svc == null || running) return false;
        nextAllowedMs = 0;
        return svc.startFlow();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        lastResult = "已启用";
        Log.i(TAG, "adb tap: accessibility service bound");
        if (pending) {
            pending = false;
            startFlow();
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Polling state machine; events are only used to satisfy the service contract.
    }

    @Override
    public void onInterrupt() {
    }

    private boolean startFlow() {
        if (running) return false;
        running = true;
        nextAllowedMs = SystemClock.elapsedRealtime() + RETRY_COOLDOWN_MS;
        lastResult = "正在通过工程模式开启";
        new Thread(this::flow, "AdbTap").start();
        return true;
    }

    private void flow() {
        try {
            Intent i = new Intent().setComponent(new ComponentName(CAROTA, MAIN_ACTIVITY));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);

            int[][] corners = waitCorners(8000);
            if (corners == null) {
                fail("未找到远程升级角按钮");
                return;
            }
            // Two-finger taps, up to five rounds, within the app's 3000 ms window.
            for (int round = 1; round <= 5; round++) {
                gesture(corners[0], corners[1]);
                sleep(120);
                if (waitFor(ID_WIFI_ADB, 200)) break;
            }
            if (!waitFor(ID_WIFI_ADB, 2500)) {
                nodeClickFallback();
                if (!waitFor(ID_WIFI_ADB, 1500)) {
                    fail("连点后未进入工程页");
                    return;
                }
            }
            int[] pos = centerOf(ID_WIFI_ADB, POS_WIFI_ADB);
            if (!gesture(pos) && !clickNode(ID_WIFI_ADB)) {
                fail("点击「开启WIFI adb」失败");
                return;
            }
            sleep(600);
            String prop = getprop("sys.wifiadb.enable");
            Log.i(TAG, "adb tap: sys.wifiadb.enable=" + prop + " after tap");
            lastResult = "true".equals(prop) ? "已通过工程模式开启 WIFI ADB" : "已点击工程页按钮，等待 ADB 恢复";
        } catch (Throwable t) {
            fail("异常 " + t);
            Log.w(TAG, "adb tap: flow failed", t);
        } finally {
            // Give the screen back immediately; the UI was only needed for a few taps.
            goHome();
            running = false;
            Log.i(TAG, "adb tap: " + lastResult);
            // The vendor rc may need ~20 s to restart adbd; only read the port, never toggle it.
            new Thread(() -> {
                sleep(1000);
                AdbGuard.refreshStatus(this);
            }, "AdbTapCheck").start();
        }
    }

    /** Vendor launchers often ignore HOME injected by an accessibility service: try three ways. */
    private void goHome() {
        try {
            performGlobalAction(GLOBAL_ACTION_HOME);
        } catch (Throwable ignored) {
        }
        sleep(350);
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(home);
        } catch (Throwable ignored) {
        }
        sleep(350);
        if (!carotaInFront()) return;
        performGlobalAction(GLOBAL_ACTION_BACK);
        sleep(250);
        performGlobalAction(GLOBAL_ACTION_BACK);
    }

    private boolean carotaInFront() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        boolean carota = root != null && CAROTA.equals(String.valueOf(root.getPackageName()));
        if (root != null) root.recycle();
        return carota;
    }

    private void fail(String why) {
        lastResult = why;
        Log.w(TAG, "adb tap: " + why);
    }

    /** Waits for the hidden corner buttons and returns their screen centres. */
    private int[][] waitCorners(long ms) {
        long end = SystemClock.elapsedRealtime() + ms;
        while (SystemClock.elapsedRealtime() < end) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && CAROTA.equals(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo l = child(root, ID_LEFT);
                AccessibilityNodeInfo r = child(root, ID_RIGHT);
                if (l != null && r != null) {
                    int[] a = center(l, POS_LEFT);
                    int[] b = center(r, POS_RIGHT);
                    l.recycle();
                    r.recycle();
                    return new int[][]{a, b};
                }
                if (l != null) l.recycle();
                if (r != null) r.recycle();
                root.recycle();
            } else if (root != null) {
                root.recycle();
            }
            sleep(200);
        }
        return null;
    }

    /** Fallback if gestures are rejected: click the corner nodes through accessibility actions. */
    private void nodeClickFallback() {
        for (int i = 0; i < 4; i++) {
            clickNode(ID_LEFT);
            sleep(60);
            clickNode(ID_RIGHT);
            sleep(60);
            if (waitFor(ID_WIFI_ADB, 100)) return;
        }
    }

    private boolean waitFor(String id, long ms) {
        long end = SystemClock.elapsedRealtime() + ms;
        while (true) {
            AccessibilityNodeInfo n = findNode(id);
            if (n != null) {
                n.recycle();
                return true;
            }
            if (SystemClock.elapsedRealtime() >= end) return false;
            sleep(150);
        }
    }

    private AccessibilityNodeInfo findNode(String id) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo found = child(root, id);
        root.recycle();
        return found;
    }

    private AccessibilityNodeInfo child(AccessibilityNodeInfo root, String id) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(id);
        if (list == null || list.isEmpty()) return null;
        AccessibilityNodeInfo first = list.get(0);
        for (int i = 1; i < list.size(); i++) list.get(i).recycle();
        return first;
    }

    private int[] centerOf(String id, int[] fallback) {
        AccessibilityNodeInfo n = findNode(id);
        if (n == null) return fallback;
        int[] p = center(n, fallback);
        n.recycle();
        return p;
    }

    private int[] center(AccessibilityNodeInfo n, int[] fallback) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return r.width() <= 0 || r.height() <= 0 ? fallback : new int[]{r.centerX(), r.centerY()};
    }

    private boolean clickNode(String id) {
        AccessibilityNodeInfo n = findNode(id);
        if (n == null) return false;
        boolean ok = n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        n.recycle();
        return ok;
    }

    /** Dispatches one gesture with one stroke per point; strokes starting together are multi-touch. */
    private boolean gesture(int[]... points) {
        try {
            GestureDescription.Builder b = new GestureDescription.Builder();
            for (int[] p : points) {
                Path path = new Path();
                path.moveTo(p[0], p[1]);
                b.addStroke(new GestureDescription.StrokeDescription(path, 0, 80));
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = {false};
            if (!dispatchGesture(b.build(), new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription g) {
                    ok[0] = true;
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription g) {
                    latch.countDown();
                }
            }, null)) return false;
            latch.await(1500, TimeUnit.MILLISECONDS);
            return ok[0];
        } catch (Throwable t) {
            Log.w(TAG, "adb tap: gesture failed: " + t);
            return false;
        }
    }

    /** Reads a system property without needing root: only the write side is SELinux-restricted. */
    private static String getprop(String key) {
        try {
            Process p = new ProcessBuilder("getprop", key).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String s = r.readLine();
            r.close();
            p.waitFor();
            return s == null ? "" : s.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
