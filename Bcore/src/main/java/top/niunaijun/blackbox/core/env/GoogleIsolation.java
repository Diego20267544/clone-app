package top.niunaijun.blackbox.core.env;

import android.app.Application;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Clone App: clones must only use the Google account signed in inside Clone App.
 * Anything aimed at the phone's own Google services or Play Store (which hold the
 * phone's Google account) is refused when that Google app is not installed inside
 * the clone space.
 */
public final class GoogleIsolation {
    private static final String TAG = "GoogleIsolation";
    private static volatile long sLastToast;

    private GoogleIsolation() {
    }

    public static boolean isGooglePackage(String pkg) {
        if (pkg == null) return false;
        return pkg.equals("com.google.android.gms")
                || pkg.startsWith("com.google.android.gms.")
                || pkg.equals("com.google.android.gsf")
                || pkg.equals("com.google.android.gsf.login")
                || pkg.equals("com.android.vending");
    }

    public static boolean isAuthority(String auth) {
        if (auth == null) return false;
        return auth.contains("com.google.android.gms")
                || auth.contains("com.google.android.gsf")
                || auth.contains("com.android.vending");
    }

    /** Authorities of the phone's Google apps that can reveal the phone's Google account. */
    public static boolean isAccountAuthority(String auth) {
        if (!isAuthority(auth)) return false;
        String a = auth.toLowerCase(java.util.Locale.ROOT);
        return a.contains("account") || a.contains("auth") || a.contains("people")
                || a.contains("signin") || a.contains("login") || a.contains("credential");
    }

    private static boolean installedInClone(String pkg) {
        try {
            return BlackBoxCore.get().isInstalled(pkg, BActivityThread.getUserId());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Returns the phone Google package this intent would reach, or null when the intent
     * is fine to send (not Google, or that Google app is installed inside the clone).
     */
    public static String blockedPhoneGoogleTarget(Intent intent, boolean service) {
        if (intent == null) return null;
        try {
            String pkg = intent.getComponent() != null
                    ? intent.getComponent().getPackageName() : intent.getPackage();
            if (pkg == null) {
                ResolveInfo ri = service
                        ? BlackBoxCore.getPackageManager().resolveService(intent, 0)
                        : BlackBoxCore.getPackageManager().resolveActivity(intent, 0);
                if (ri != null) {
                    pkg = ri.activityInfo != null ? ri.activityInfo.packageName
                            : ri.serviceInfo != null ? ri.serviceInfo.packageName : null;
                }
            }
            if (isGooglePackage(pkg) && !installedInClone(pkg)) {
                return pkg;
            }
        } catch (Throwable t) {
            Slog.w(TAG, "check failed: " + t);
        }
        return null;
    }

    public static void tellUser() {
        long now = System.currentTimeMillis();
        if (now - sLastToast < 8000) return;
        sLastToast = now;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Application app = BActivityThread.getApplication();
                    if (app != null) {
                        Toast.makeText(app,
                                "Clone App: Google sign-in uses only the Google account inside Clone App. Turn on GMS for this space and sign in there.",
                                Toast.LENGTH_LONG).show();
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
