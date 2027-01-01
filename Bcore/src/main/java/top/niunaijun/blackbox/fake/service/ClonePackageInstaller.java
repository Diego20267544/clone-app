package top.niunaijun.blackbox.fake.service;

import android.app.Application;
import android.content.IntentSender;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.entity.pm.InstallResult;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.ParceledListSliceCompat;

/**
 * Clone App: the package installer that apps running inside Clone App see.
 *
 * When the Play Store (or any app) inside a clone space installs an app, the
 * install session is kept inside Clone App and the finished app is installed
 * into that same clone space, never onto the phone. Sessions live on disk so
 * every process of the installing app can use them.
 */
public final class ClonePackageInstaller implements InvocationHandler {
    private static final String TAG = "ClonePkgInstaller";

    private static final int CMD_WRITE = 1;
    private static final int CMD_FSYNC = 2;
    private static final int CMD_CLOSE = 3;

    private static volatile Object sProxy;
    private static final List<Object> sCallbacks = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<Integer, Float> sProgress = new ConcurrentHashMap<>();
    private static final Binder sBinder = new Binder();

    public static synchronized Object get() {
        if (sProxy == null) {
            try {
                Class<?> iface = Class.forName("android.content.pm.IPackageInstaller");
                sProxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class[]{iface},
                        new ClonePackageInstaller());
            } catch (Throwable t) {
                Slog.e(TAG, "cannot create installer", t);
            }
        }
        return sProxy;
    }

    // ---------------------------------------------------------------- storage

    private static File root() {
        File f = new File(BEnvironment.getCacheDir(), "clone_install_sessions/u" + BActivityThread.getUserId());
        //noinspection ResultOfMethodCallIgnored
        f.mkdirs();
        return f;
    }

    private static File dir(int id) {
        return new File(root(), String.valueOf(id));
    }

    private static Properties meta(int id) {
        Properties p = new Properties();
        File f = new File(dir(id), "meta.properties");
        if (f.exists()) {
            try (InputStream in = new FileInputStream(f)) {
                p.load(in);
            } catch (IOException ignored) {
            }
        }
        return p;
    }

    private static void saveMeta(int id, Properties p) {
        File f = new File(dir(id), "meta.properties");
        try (OutputStream out = new FileOutputStream(f)) {
            p.store(out, null);
        } catch (IOException e) {
            Slog.w(TAG, "saveMeta: " + e);
        }
    }

    private static boolean exists(int id) {
        return new File(dir(id), "meta.properties").exists();
    }

    private static File apkDir(int id) {
        File f = new File(dir(id), "apks");
        //noinspection ResultOfMethodCallIgnored
        f.mkdirs();
        return f;
    }

    private static String safeName(String name) {
        if (name == null || name.isEmpty()) name = "base";
        name = name.replace('/', '_').replace('\\', '_');
        if (name.startsWith(".")) name = "_" + name;
        return name;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---------------------------------------------------------------- helpers

    private static Object field(Object o, String name) {
        if (o == null) return null;
        try {
            Field f = o.getClass().getField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) {
            try {
                Field f = o.getClass().getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static void setField(Object o, String name, Object value) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, value);
                return;
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
    }

    static Object defaultFor(Class<?> rt) {
        if (rt == void.class) return null;
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == float.class) return 0f;
        if (rt == double.class) return 0d;
        if (rt.isArray()) return java.lang.reflect.Array.newInstance(rt.getComponentType(), 0);
        if (rt.getName().equals("android.content.pm.ParceledListSlice")) {
            return ParceledListSliceCompat.create(new ArrayList<>());
        }
        return null;
    }

    private static void notifyCallbacks(String name, Object... args) {
        for (Object cb : sCallbacks) {
            try {
                for (Method m : cb.getClass().getMethods()) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == args.length) {
                        m.invoke(cb, args);
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object sessionInfo(int id) {
        if (!exists(id)) return null;
        Properties p = meta(id);
        try {
            Class<?> c = PackageInstaller.SessionInfo.class;
            java.lang.reflect.Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object info = ctor.newInstance();
            setField(info, "sessionId", id);
            setField(info, "userId", BActivityThread.getUserId());
            setField(info, "installerPackageName", p.getProperty("installer"));
            setField(info, "appPackageName", p.getProperty("pkg"));
            setField(info, "appLabel", p.getProperty("label"));
            setField(info, "mode", Integer.parseInt(p.getProperty("mode", "1")));
            setField(info, "installFlags", Integer.parseInt(p.getProperty("flags", "0")));
            setField(info, "sizeBytes", Long.parseLong(p.getProperty("size", "-1")));
            Float prog = sProgress.get(id);
            setField(info, "progress", prog == null ? 0f : prog);
            setField(info, "sealed", "1".equals(p.getProperty("sealed")));
            setField(info, "active", true);
            setField(info, "parentSessionId", -1);
            setField(info, "childSessionIds", new int[0]);
            setField(info, "isMultiPackage", false);
            setField(info, "isStaged", false);
            return info;
        } catch (Throwable t) {
            Slog.w(TAG, "sessionInfo: " + t);
            return null;
        }
    }

    private static List<Object> allInfos() {
        List<Object> out = new ArrayList<>();
        File[] kids = root().listFiles();
        if (kids != null) {
            for (File k : kids) {
                try {
                    Object info = sessionInfo(Integer.parseInt(k.getName()));
                    if (info != null) out.add(info);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    private static void sendStatus(Object receiver, int sessionId, String pkg, boolean ok, String msg) {
        if (!(receiver instanceof IntentSender)) return;
        try {
            Intent fill = new Intent();
            fill.putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId);
            fill.putExtra(PackageInstaller.EXTRA_STATUS,
                    ok ? PackageInstaller.STATUS_SUCCESS : PackageInstaller.STATUS_FAILURE);
            fill.putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, msg == null ? (ok ? "INSTALL_SUCCEEDED" : "INSTALL_FAILED") : msg);
            if (pkg != null) fill.putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, pkg);
            fill.putExtra("android.content.pm.extra.LEGACY_STATUS", ok ? 1 : -110);
            Application app = BActivityThread.getApplication();
            ((IntentSender) receiver).sendIntent(app != null ? app : BlackBoxCore.getContext(),
                    0, fill, null, null);
        } catch (Throwable t) {
            Slog.w(TAG, "sendStatus: " + t);
        }
    }

    // ---------------------------------------------------------------- IPackageInstaller

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if (method.getDeclaringClass() == Object.class) {
            switch (name) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return "ClonePackageInstaller";
            }
        }
        try {
            switch (name) {
                case "asBinder":
                    return sBinder;
                case "createSession":
                    return createSession(args);
                case "openSession":
                    return openSession((Integer) args[0]);
                case "getSessionInfo":
                    return sessionInfo((Integer) args[0]);
                case "getAllSessions":
                case "getMySessions":
                    return ParceledListSliceCompat.create(allInfos());
                case "getStagedSessions":
                    return ParceledListSliceCompat.create(new ArrayList<>());
                case "registerCallback":
                    if (args != null && args.length > 0 && args[0] != null) sCallbacks.add(args[0]);
                    return null;
                case "unregisterCallback":
                    if (args != null && args.length > 0) sCallbacks.remove(args[0]);
                    return null;
                case "abandonSession": {
                    int id = (Integer) args[0];
                    deleteTree(dir(id));
                    notifyCallbacks("onSessionFinished", id, false);
                    return null;
                }
                case "uninstall":
                case "uninstallExistingPackage":
                    uninstall(args);
                    return null;
                default:
                    Slog.d(TAG, "ignored " + name);
                    return defaultFor(method.getReturnType());
            }
        } catch (Throwable t) {
            Slog.e(TAG, name + " failed", t);
            return defaultFor(method.getReturnType());
        }
    }

    private int createSession(Object[] args) {
        Object params = args[0];
        String installer = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i] instanceof String) {
                installer = (String) args[i];
                break;
            }
        }
        int id;
        Random r = new Random();
        do {
            id = 1 + r.nextInt(Integer.MAX_VALUE - 1);
        } while (exists(id));
        //noinspection ResultOfMethodCallIgnored
        dir(id).mkdirs();
        Properties p = new Properties();
        Object pkg = field(params, "appPackageName");
        Object mode = field(params, "mode");
        Object flags = field(params, "installFlags");
        Object size = field(params, "sizeBytes");
        Object label = field(params, "appLabel");
        if (pkg != null) p.setProperty("pkg", pkg.toString());
        if (installer != null) p.setProperty("installer", installer);
        if (label != null) p.setProperty("label", label.toString());
        p.setProperty("mode", String.valueOf(mode instanceof Integer ? mode : 1));
        p.setProperty("flags", String.valueOf(flags instanceof Integer ? flags : 0));
        p.setProperty("size", String.valueOf(size instanceof Long ? size : -1L));
        saveMeta(id, p);
        Slog.d(TAG, "CloneApp: install session " + id + " for " + pkg + " kept inside Clone App");
        notifyCallbacks("onSessionCreated", id);
        return id;
    }

    private Object openSession(int id) throws Exception {
        if (!exists(id)) {
            throw new SecurityException("Caller has no access to session " + id);
        }
        Class<?> iface = Class.forName("android.content.pm.IPackageInstallerSession");
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class[]{iface}, new Session(id));
    }

    private void uninstall(Object[] args) {
        String pkg = null;
        Object receiver = null;
        for (Object a : args) {
            if (a instanceof String && pkg == null) pkg = (String) a;
            if (a instanceof android.content.pm.VersionedPackage) pkg = ((android.content.pm.VersionedPackage) a).getPackageName();
            if (a instanceof IntentSender) receiver = a;
        }
        boolean ok = false;
        if (pkg != null) {
            try {
                BlackBoxCore.get().uninstallPackageAsUser(pkg, BActivityThread.getUserId());
                ok = true;
            } catch (Throwable t) {
                Slog.w(TAG, "uninstall: " + t);
            }
        }
        sendStatus(receiver, 0, pkg, ok, ok ? "DELETE_SUCCEEDED" : "DELETE_FAILED");
    }

    // ---------------------------------------------------------------- IPackageInstallerSession

    private static final class Session implements InvocationHandler {
        private final int id;

        Session(int id) {
            this.id = id;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                switch (name) {
                    case "hashCode": return id;
                    case "equals": return proxy == args[0];
                    default: return "CloneSession#" + id;
                }
            }
            switch (name) {
                case "asBinder":
                    return sBinder;
                case "setClientProgress":
                case "addClientProgress": {
                    float v = args[0] instanceof Float ? (Float) args[0] : 0f;
                    Float cur = sProgress.get(id);
                    float next = name.equals("addClientProgress") ? (cur == null ? 0f : cur) + v : v;
                    sProgress.put(id, Math.min(1f, next));
                    notifyCallbacks("onSessionProgressChanged", id, Math.min(0.8f, next * 0.8f));
                    return null;
                }
                case "getNames": {
                    String[] names = apkDir(id).list();
                    return names == null ? new String[0] : names;
                }
                case "openWrite":
                    return openWrite((String) args[0], toLong(args[1]), toLong(args[2]));
                case "write":
                    write(args);
                    return null;
                case "openRead":
                    return ParcelFileDescriptor.open(new File(apkDir(id), safeName((String) args[0])),
                            ParcelFileDescriptor.MODE_READ_ONLY);
                case "removeSplit": {
                    Properties p = meta(id);
                    String removed = p.getProperty("removed", "");
                    p.setProperty("removed", removed + "|" + args[0]);
                    saveMeta(id, p);
                    return null;
                }
                case "commit":
                    commit(args != null && args.length > 0 ? args[0] : null);
                    return null;
                case "abandon":
                    deleteTree(dir(id));
                    notifyCallbacks("onSessionFinished", id, false);
                    return null;
                case "close":
                case "seal":
                case "fsync":
                    return null;
                case "getParentSessionId":
                    return -1;
                case "getInstallFlags":
                    return Integer.parseInt(meta(id).getProperty("flags", "0"));
                default:
                    Slog.d(TAG, "session ignored " + name);
                    return defaultFor(method.getReturnType());
            }
        }

        private static long toLong(Object o) {
            return o instanceof Number ? ((Number) o).longValue() : 0L;
        }

        private static boolean revocableFd() {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                return (Boolean) sp.getMethod("getBoolean", String.class, boolean.class)
                        .invoke(null, "fw.revocable_fd", false);
            } catch (Throwable t) {
                return false;
            }
        }

        private ParcelFileDescriptor openWrite(String name, long offset, long length) throws Exception {
            final File target = new File(apkDir(id), safeName(name));
            if (revocableFd()) {
                ParcelFileDescriptor pfd = ParcelFileDescriptor.open(target,
                        ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
                Os.lseek(pfd.getFileDescriptor(), Math.max(0, offset), OsConstants.SEEK_SET);
                return pfd;
            }
            // Same protocol as the system's FileBridge: the caller writes framed
            // commands into a socket and we copy the bytes into the file.
            final FileDescriptor server = new FileDescriptor();
            final FileDescriptor client = new FileDescriptor();
            Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM, 0, server, client);
            ParcelFileDescriptor clientPfd = ParcelFileDescriptor.dup(client);
            Os.close(client);
            Thread t = new Thread(() -> bridge(server, target, offset), "CloneInstallBridge-" + id);
            t.setDaemon(true);
            t.start();
            return clientPfd;
        }

        private static void bridge(FileDescriptor server, File target, long offset) {
            byte[] head = new byte[8];
            byte[] buf = new byte[64 * 1024];
            try (RandomAccessFile out = new RandomAccessFile(target, "rw");
                 DataInputStream in = new DataInputStream(new FileInputStream(server));
                 FileOutputStream reply = new FileOutputStream(server)) {
                out.seek(Math.max(0, offset));
                while (true) {
                    try {
                        in.readFully(head);
                    } catch (IOException eof) {
                        break;
                    }
                    int cmd = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                            | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
                    if (cmd == CMD_WRITE) {
                        int len = ((head[4] & 0xff) << 24) | ((head[5] & 0xff) << 16)
                                | ((head[6] & 0xff) << 8) | (head[7] & 0xff);
                        while (len > 0) {
                            int n = in.read(buf, 0, Math.min(buf.length, len));
                            if (n < 0) throw new IOException("unexpected end of stream");
                            out.write(buf, 0, n);
                            len -= n;
                        }
                    } else if (cmd == CMD_FSYNC) {
                        out.getFD().sync();
                        reply.write(head);
                    } else if (cmd == CMD_CLOSE) {
                        out.getFD().sync();
                        reply.write(head);
                        break;
                    }
                }
            } catch (Throwable t) {
                Slog.w(TAG, "bridge: " + t);
            } finally {
                try {
                    Os.close(server);
                } catch (Throwable ignored) {
                }
            }
        }

        private void write(Object[] args) throws IOException {
            String name = (String) args[0];
            long offset = toLong(args[1]);
            ParcelFileDescriptor src = null;
            for (Object a : args) if (a instanceof ParcelFileDescriptor) src = (ParcelFileDescriptor) a;
            if (src == null) return;
            File target = new File(apkDir(id), safeName(name));
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(src);
                 RandomAccessFile out = new RandomAccessFile(target, "rw")) {
                out.seek(Math.max(0, offset));
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }

        private void commit(final Object receiver) {
            Properties p = meta(id);
            p.setProperty("sealed", "1");
            saveMeta(id, p);
            notifyCallbacks("onSessionActiveChanged", id, true);
            final int userId = BActivityThread.getUserId();
            Thread t = new Thread(() -> {
                String pkg = meta(id).getProperty("pkg");
                boolean ok = false;
                String msg;
                try {
                    InstallResult r = install(userId);
                    ok = r != null && r.success;
                    if (r != null && r.packageName != null) pkg = r.packageName;
                    msg = r == null ? "Install failed" : (ok ? "INSTALL_SUCCEEDED" : r.msg);
                } catch (Throwable e) {
                    Slog.e(TAG, "commit failed", e);
                    msg = String.valueOf(e.getMessage());
                }
                Slog.w(TAG, "CloneApp: Play install of " + pkg + " into clone space " + userId
                        + (ok ? " succeeded" : " failed: " + msg));
                sProgress.put(id, 1f);
                notifyCallbacks("onSessionProgressChanged", id, 1f);
                sendStatus(receiver, id, pkg, ok, msg);
                notifyCallbacks("onSessionFinished", id, ok);
                deleteTree(dir(id));
                sProgress.remove(id);
            }, "CloneInstallCommit-" + id);
            t.start();
        }

        private InstallResult install(int userId) throws IOException {
            Properties p = meta(id);
            File apks = apkDir(id);
            List<File> files = new ArrayList<>();
            File[] written = apks.listFiles();
            if (written != null) for (File f : written) if (f.length() > 0) files.add(f);

            // Updates that only send changed pieces keep the rest of the installed app.
            String pkg = p.getProperty("pkg");
            int mode = Integer.parseInt(p.getProperty("mode", "1"));
            if (mode == 2 && pkg != null) {
                String removed = p.getProperty("removed", "");
                try {
                    ApplicationInfo ai = BlackBoxCore.getBPackageManager().getApplicationInfo(pkg, 0, userId);
                    if (ai != null) {
                        List<String> existing = new ArrayList<>();
                        if (ai.sourceDir != null) existing.add(ai.sourceDir);
                        if (ai.splitSourceDirs != null) java.util.Collections.addAll(existing, ai.splitSourceDirs);
                        for (String path : existing) {
                            File src = new File(path);
                            String n = src.getName();
                            boolean isBase = path.equals(ai.sourceDir);
                            boolean have = false;
                            for (File f : files) {
                                if (f.getName().equals(n) || (isBase && isBaseName(f.getName()))) have = true;
                            }
                            if (!have && !removed.contains(n.replace(".apk", "")) && src.canRead()) {
                                File copy = new File(apks, isBase ? "base.apk" : n);
                                copyFile(src, copy);
                                files.add(copy);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Slog.w(TAG, "inherit existing: " + t);
                }
            }

            if (files.isEmpty()) {
                return new InstallResult().installError(pkg, "No APK was written to the session");
            }
            File toInstall;
            if (files.size() == 1) {
                toInstall = new File(dir(id), "install.apk");
                if (!files.get(0).renameTo(toInstall)) copyFile(files.get(0), toInstall);
            } else {
                File base = null;
                for (File f : files) if (isBaseName(f.getName())) base = f;
                if (base == null) {
                    for (File f : files) if (base == null || f.length() > base.length()) base = f;
                }
                toInstall = new File(dir(id), "install.apks");
                try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(toInstall))) {
                    for (File f : files) {
                        String entry = f == base ? "base.apk" : withApk(f.getName());
                        if (entry.equals("base.apk") && f != base) entry = "split_" + entry;
                        zip.putNextEntry(new ZipEntry(entry));
                        try (InputStream in = new FileInputStream(f)) {
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) zip.write(buf, 0, n);
                        }
                        zip.closeEntry();
                    }
                }
            }
            return BlackBoxCore.get().installPackageAsUser(toInstall, userId);
        }

        private static boolean isBaseName(String n) {
            String l = n.toLowerCase(Locale.ROOT);
            return l.equals("base.apk") || l.equals("base") || (!l.contains("split") && !l.contains("config."));
        }

        private static String withApk(String n) {
            return n.toLowerCase(Locale.ROOT).endsWith(".apk") ? n : n + ".apk";
        }

        private static void copyFile(File src, File dst) throws IOException {
            try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }
}
