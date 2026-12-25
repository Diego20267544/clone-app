package top.niunaijun.blackbox.core.system;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.BundleCompat;


public class SystemCallProvider extends ContentProvider {
    public static final String TAG = "SystemCallProvider";

    @Override
    public boolean onCreate() {
        try {
            Slog.d(TAG, "SystemCallProvider onCreate called");
            return initSystem();
        } catch (Exception e) {
            Slog.e(TAG, "Error in SystemCallProvider onCreate", e);
            return false;
        }
    }

    private boolean initSystem() {
        try {
            Slog.d(TAG, "Initializing BlackBox system...");
            killOrphanClones();
            BlackBoxSystem.getSystem().startup();
            Slog.d(TAG, "BlackBox system initialized successfully");
            keepCoreAlive();
            return true;
        } catch (Exception e) {
            Slog.e(TAG, "Failed to initialize BlackBox system", e);
            return false;
        }
    }

    /**
     * If this core process was frozen or killed by Android, cloned apps from the old
     * session keep running without it. A relaunch then starts a second copy, which
     * crashes (for example "Using WebView from more than one process"). The new core
     * has no record of the old copies, so close them first.
     */
    private void killOrphanClones() {
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) return;
            String prefix = ctx.getPackageName() + ":p";
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (am == null) return;
            java.util.List<android.app.ActivityManager.RunningAppProcessInfo> list = am.getRunningAppProcesses();
            if (list == null) return;
            int me = android.os.Process.myPid();
            for (android.app.ActivityManager.RunningAppProcessInfo info : list) {
                if (info.pid == me || info.processName == null) continue;
                if (info.processName.startsWith(prefix) && info.processName.substring(prefix.length()).matches("\\d+")) {
                    Slog.w(TAG, "Closing orphan clone process " + info.processName + " pid " + info.pid);
                    android.os.Process.killProcess(info.pid);
                }
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Orphan cleanup failed: " + t.getMessage());
        }
    }

    /** Run the core as a foreground service so Android does not freeze it while clones are open. */
    private void keepCoreAlive() {
        try {
            android.content.Context ctx = getContext();
            if (ctx == null) return;
            android.content.Intent intent = new android.content.Intent(ctx, DaemonService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
            Slog.d(TAG, "Core keep-alive service requested");
        } catch (Throwable t) {
            Slog.w(TAG, "Could not start core keep-alive service: " + t.getMessage());
        }
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        try {
            Slog.d(TAG, "call: " + method + ", " + extras);
            if ("VM".equals(method)) {
                Bundle bundle = new Bundle();
                if (extras != null) {
                    String name = extras.getString("_B_|_server_name_");
                    Slog.d(TAG, "Requesting service: " + name);
                    IBinder service = ServiceManager.getService(name);
                    if (service != null) {
                        BundleCompat.putBinder(bundle, "_B_|_server_", service);
                        Slog.d(TAG, "Service " + name + " provided successfully");
                    } else {
                        Slog.w(TAG, "Service " + name + " not found");
                    }
                }
                return bundle;
            }
            return super.call(method, arg, extras);
        } catch (Exception e) {
            Slog.e(TAG, "Error in SystemCallProvider call method: " + method, e);
            
            Bundle errorBundle = new Bundle();
            errorBundle.putString("error", e.getMessage());
            return errorBundle;
        }
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        return null;
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }
}
