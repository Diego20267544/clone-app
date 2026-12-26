package top.niunaijun.blackbox.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.net.NetworkInterface;
import java.util.Collections;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * "Require VPN/proxy" lock for single clones.
 *
 * A locked clone does not start while Clone App's VPN or proxy is off, and it is closed
 * as soon as the connection drops, so it never uses the phone's real IP.
 * The lock is a small marker file in Clone App's own files folder, so every clone
 * process can read it.
 */
public final class VpnLockGuard {
    private static final String TAG = "VpnLockGuard";
    private static final String DIR = "vpn_lock";
    private static final long CHECK_EVERY_MS = 700L;
    private static volatile boolean sWatching = false;

    private VpnLockGuard() {
    }

    private static File marker(Context context, String packageName, int userId) {
        return new File(new File(context.getFilesDir(), DIR), userId + "_" + packageName);
    }

    public static boolean isLocked(Context context, String packageName, int userId) {
        try {
            return context != null && packageName != null && marker(context, packageName, userId).exists();
        } catch (Throwable e) {
            return false;
        }
    }

    public static void setLocked(Context context, String packageName, int userId, boolean locked) {
        File f = marker(context, packageName, userId);
        try {
            if (locked) {
                File dir = f.getParentFile();
                if (dir != null && !dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                //noinspection ResultOfMethodCallIgnored
                f.createNewFile();
            } else {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable e) {
            Log.e(TAG, "setLocked failed", e);
        }
    }

    /** True when a VPN (Clone App's VPN or proxy tunnel) carries this app's traffic. */
    public static boolean isVpnActive(Context context) {
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network n = cm.getActiveNetwork();
                    if (n != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return hasTunInterface();
    }

    private static boolean hasTunInterface() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = ni.getName();
                if (name != null && (name.startsWith("tun") || name.startsWith("wg")) && ni.isUp()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Called in the clone's own process before the cloned app starts.
     * Stops a locked clone right away when no VPN is on, otherwise keeps watching.
     */
    public static void enforce(String packageName, int userId) {
        final Context host = BlackBoxCore.getContext();
        if (!isLocked(host, packageName, userId)) return;
        if (!isVpnActive(host)) {
            Log.w(TAG, "Blocked " + packageName + ": VPN/proxy is off");
            Process.killProcess(Process.myPid());
            System.exit(0);
            return;
        }
        if (sWatching) return;
        sWatching = true;
        Thread t = new Thread(() -> {
            int misses = 0;
            while (true) {
                try {
                    Thread.sleep(CHECK_EVERY_MS);
                } catch (InterruptedException ignored) {
                }
                if (!isLocked(host, packageName, userId)) {
                    sWatching = false;
                    return;
                }
                if (isVpnActive(host)) {
                    misses = 0;
                } else if (++misses >= 1) {
                    Log.w(TAG, "VPN/proxy dropped, closing " + packageName);
                    Process.killProcess(Process.myPid());
                    System.exit(0);
                }
            }
        }, "CloneVpnLock");
        t.setDaemon(true);
        t.start();
    }
}
