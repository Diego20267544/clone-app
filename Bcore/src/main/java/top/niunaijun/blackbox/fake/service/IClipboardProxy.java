package top.niunaijun.blackbox.fake.service;

import android.os.IBinder;

import java.lang.reflect.Method;

import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.utils.MethodParameterUtils;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Clipboard calls carry the caller's package name. Inside Clone App the cloned
 * app's own package (e.g. com.evermatch) does not belong to Clone App's uid, so
 * Android 16 throws "Package X does not belong to <uid>" and kills the clone.
 * This happens even without the user touching the clipboard: accessibility
 * services make TextView ask hasPrimaryClip() in the background.
 * We swap the package name for Clone App's own and never let a clipboard
 * check crash the clone.
 */
public class IClipboardProxy extends BinderInvocationStub {
    public static final String TAG = "IClipboardProxy";
    private static final String SERVICE_NAME = "clipboard";

    public IClipboardProxy() {
        super(BRServiceManager.get().getService(SERVICE_NAME));
    }

    @Override
    protected Object getWho() {
        try {
            IBinder binder = BRServiceManager.get().getService(SERVICE_NAME);
            Class<?> stub = Class.forName("android.content.IClipboard$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, binder);
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to get clipboard service: " + t);
            return null;
        }
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(SERVICE_NAME);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        MethodParameterUtils.replaceAllAppPkg(args);
        try {
            return super.invoke(proxy, method, args);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause.getCause() != null && !(cause instanceof SecurityException)) {
                cause = cause.getCause();
            }
            if (cause instanceof SecurityException) {
                Slog.w(TAG, "Clipboard blocked for " + method.getName() + ": " + cause.getMessage());
                return safeReturnValue(method);
            }
            throw t;
        }
    }

    private static Object safeReturnValue(Method method) {
        Class<?> rt = method.getReturnType();
        if (rt == null || rt == Void.TYPE) return null;
        if (rt == Boolean.TYPE) return false;
        if (rt == Integer.TYPE) return 0;
        if (rt == Long.TYPE) return 0L;
        if (rt == Float.TYPE) return 0f;
        if (rt == Double.TYPE) return 0d;
        return null;
    }
}
