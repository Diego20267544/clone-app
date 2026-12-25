package top.niunaijun.blackbox.utils;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Install-time ("normal") permissions that Clone App itself holds. Cloned apps run
 * inside Clone App's process, so they really have these. Android 15+ checks them
 * through calls the engine did not translate, which made clones think they had no
 * internet (WebView then shows net::ERR_CACHE_MISS).
 */
public final class HostPermissions {
    private static final Set<String> GRANTED = new HashSet<>(Arrays.asList(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.WAKE_LOCK",
            "android.permission.VIBRATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "com.google.android.c2dm.permission.RECEIVE",
            "com.google.android.gms.permission.AD_ID"
    ));

    private HostPermissions() {}

    public static boolean isGranted(String permission) {
        return permission != null && GRANTED.contains(permission);
    }

    /** True when any String argument of the call names one of these permissions. */
    public static boolean anyArgGranted(Object[] args) {
        if (args == null) return false;
        for (Object a : args) {
            if (a instanceof String && GRANTED.contains(a)) return true;
        }
        return false;
    }
}
