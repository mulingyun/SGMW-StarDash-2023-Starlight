package com.sgmwstarlight.stardash;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

/**
 * Whether this is the 2023 Wuling Starlight 150 head unit (MT8666 / MT6771, Android 9).
 * All three markers were confirmed by read-only probing of the actual vehicle.
 */
final class CarCheck {
    private static Boolean supported;

    private CarCheck() {
    }

    static synchronized boolean isSupported() {
        if (supported == null) {
            boolean platform = "mt6771".equals(getprop("ro.board.platform"));
            boolean camera = "1".equals(getprop("avm.cam.status"));
            boolean build = new File("/system/priv-app/SGMWInnerAvm").exists()
                    || new File("/system/bin/avm3d_service").exists();
            supported = platform && camera && build;
        }
        return supported;
    }

    private static String getprop(String key) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (Exception e) {
            return "";
        }
    }
}
