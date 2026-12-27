package top.niunaijun.blackbox.core.system.location;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.AtomicFile;
import android.util.SparseArray;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import black.android.location.BRILocationListenerStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.entity.location.BCell;
import top.niunaijun.blackbox.entity.location.BLocation;
import top.niunaijun.blackbox.entity.location.BLocationConfig;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;
import top.niunaijun.blackbox.fake.location.VpnGeo;
import top.niunaijun.blackbox.utils.compat.LocationListenerCompat;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;


public class BLocationManagerService extends IBLocationManagerService.Stub implements ISystemService {
    public static final String TAG = "BLocationManagerService";

    private static final BLocationManagerService sService = new BLocationManagerService();
    private final SparseArray<HashMap<String, BLocationConfig>> mLocationConfigs = new SparseArray<>();
    private final BLocationConfig mGlobalConfig = new BLocationConfig();
    private final Map<IBinder, LocationRecord> mLocationListeners = new ConcurrentHashMap<>();
    private final Executor mThreadPool = Executors.newCachedThreadPool();

    public static BLocationManagerService get() {
        return sService;
    }

    // region Clone App: clones use the VPN / proxy place unless an app has its own fake location

    private volatile VpnGeo mVpnGeo;
    private final Object mVpnLock = new Object();
    private BLocation mVpnLocation;
    private long mVpnBucket = -1;

    private static File vpnGeoFile() {
        return new File(BEnvironment.getFakeLocationConf().getParentFile(), "vpn-geo.json");
    }

    private boolean followVpn(BLocationConfig config) {
        return mVpnGeo != null && (config == null || config.pattern == BLocationManager.CLOSE_MODE);
    }

    @Override
    public String getVpnGeo() {
        VpnGeo g = mVpnGeo;
        return g == null ? null : g.toJson();
    }

    @Override
    public void setVpnGeo(String json) {
        VpnGeo g = VpnGeo.parse(json);
        if (g == null) return;
        mVpnGeo = g;
        synchronized (mVpnLock) {
            mVpnBucket = -1;
        }
        try {
            File f = vpnGeoFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(g.toJson().getBytes("UTF-8"));
            out.close();
        } catch (Throwable t) {
            Slog.w(TAG, "save vpn geo failed: " + t);
        }
        Slog.i(TAG, "VPN place set: " + g.label());
    }

    private void loadVpnGeo() {
        try {
            File f = vpnGeoFile();
            if (!f.exists()) return;
            FileInputStream in = new FileInputStream(f);
            byte[] bytes = BzFileUtils.toByteArray(in);
            in.close();
            mVpnGeo = VpnGeo.parse(new String(bytes, "UTF-8"));
        } catch (Throwable t) {
            Slog.w(TAG, "load vpn geo failed: " + t);
        }
    }

    /**
     * A spot near the VPN city: a fixed offset (so it is not the exact city centre) plus a
     * few metres of drift that changes every few seconds, like a real phone's GPS.
     */
    private BLocation vpnLocation() {
        VpnGeo g = mVpnGeo;
        if (g == null) return null;
        long bucket = System.currentTimeMillis() / 6000L;
        synchronized (mVpnLock) {
            if (bucket == mVpnBucket && mVpnLocation != null) return mVpnLocation;
            long seed = Double.doubleToLongBits(g.lat) * 31 + Double.doubleToLongBits(g.lon) + g.ip.hashCode();
            java.util.Random base = new java.util.Random(seed);
            double baseDist = 150 + base.nextDouble() * 650;      // metres from the IP point
            double baseAngle = base.nextDouble() * Math.PI * 2;
            java.util.Random drift = new java.util.Random(seed ^ (bucket * 0x9E3779B97F4A7C15L));
            double driftDist = drift.nextDouble() * 12;             // metres of GPS wobble
            double driftAngle = drift.nextDouble() * Math.PI * 2;
            double north = baseDist * Math.cos(baseAngle) + driftDist * Math.cos(driftAngle);
            double east = baseDist * Math.sin(baseAngle) + driftDist * Math.sin(driftAngle);
            double lat = g.lat + north / 111_320d;
            double lon = g.lon + east / (111_320d * Math.max(0.2, Math.cos(Math.toRadians(g.lat))));
            BLocation loc = new BLocation(lat, lon);
            loc.setAccuracy(6f + drift.nextFloat() * 12f);
            mVpnLocation = loc;
            mVpnBucket = bucket;
            return loc;
        }
    }

    // endregion

    private BLocationConfig getOrCreateConfig(int userId, String pkg) {
        synchronized (mLocationConfigs) {
            HashMap<String, BLocationConfig> pkgs = mLocationConfigs.get(userId);
            if (pkgs == null) {
                pkgs = new HashMap<>();
                mLocationConfigs.put(userId, pkgs);
            }
            BLocationConfig config = pkgs.get(pkg);
            if (config == null) {
                config = new BLocationConfig();
                config.pattern = BLocationManager.CLOSE_MODE;
                pkgs.put(pkg, config);
            }
            return config;
        }
    }

    public int getPattern(int userId, String pkg) {
        synchronized (mLocationConfigs) {
            BLocationConfig config = getOrCreateConfig(userId, pkg);
            if (followVpn(config)) return BLocationManager.GLOBAL_MODE;
            return config.pattern;
        }
    }

    @Override
    public void setPattern(int userId, String pkg, int pattern) {
        synchronized (mLocationConfigs) {
            getOrCreateConfig(userId, pkg).pattern = pattern;
        }
        save();
    }

    @Override
    public void setCell(int userId, String pkg, BCell cell) {
        synchronized (mLocationConfigs) {
            getOrCreateConfig(userId, pkg).cell = cell;
        }
        save();
    }

    @Override
    public void setAllCell(int userId, String pkg, List<BCell> cells) {
        synchronized (mLocationConfigs) {
            getOrCreateConfig(userId, pkg).allCell = cells;
        }
        save();
    }

    @Override
    public void setNeighboringCell(int userId, String pkg, List<BCell> cells) {
        synchronized (mLocationConfigs) {
            getOrCreateConfig(userId, pkg).neighboringCellInfo = cells;
        }
        save();
    }

    @Override
    public List<BCell> getNeighboringCell(int userId, String pkg) {
        int pattern;
        List<BCell> neighboringCellInfo;
        synchronized (mLocationConfigs) {
            BLocationConfig config = getOrCreateConfig(userId, pkg);
            if (followVpn(config)) return null;
            pattern = config.pattern;
            neighboringCellInfo = config.neighboringCellInfo;
        }
        switch (pattern) {
            case BLocationManager.OWN_MODE:
                return neighboringCellInfo;
            case BLocationManager.GLOBAL_MODE:
                return getGlobalNeighboringCell();
            case BLocationManager.CLOSE_MODE:
            default:
                return null;
        }
    }

    @Override
    public void setGlobalCell(BCell cell) {
        synchronized (mGlobalConfig) {
            mGlobalConfig.cell = cell;
            save();
        }
    }

    @Override
    public void setGlobalAllCell(List<BCell> cells) {
        synchronized (mGlobalConfig) {
            mGlobalConfig.allCell = cells;
            save();
        }
    }

    @Override
    public void setGlobalNeighboringCell(List<BCell> cells) {
        synchronized (mGlobalConfig) {
            mGlobalConfig.neighboringCellInfo = cells;
            save();
        }
    }

    @Override
    public List<BCell> getGlobalNeighboringCell() {
        synchronized (mGlobalConfig) {
            return mGlobalConfig.neighboringCellInfo;
        }
    }

    @Override
    public BCell getCell(int userId, String pkg) {
        int pattern;
        BCell cell;
        synchronized (mLocationConfigs) {
            BLocationConfig config = getOrCreateConfig(userId, pkg);
            if (followVpn(config)) return null;
            pattern = config.pattern;
            cell = config.cell;
        }
        switch (pattern) {
            case BLocationManager.OWN_MODE:
                return cell;
            case BLocationManager.GLOBAL_MODE:
                synchronized (mGlobalConfig) {
                    return mGlobalConfig.cell;
                }
            case BLocationManager.CLOSE_MODE:
            default:
                return null;
        }
    }

    @Override
    public List<BCell> getAllCell(int userId, String pkg) {
        int pattern;
        List<BCell> cells;
        synchronized (mLocationConfigs) {
            BLocationConfig config = getOrCreateConfig(userId, pkg);
            if (followVpn(config)) return null;
            pattern = config.pattern;
            cells = config.allCell;
        }
        switch (pattern) {
            case BLocationManager.OWN_MODE:
                return cells;
            case BLocationManager.GLOBAL_MODE:
                synchronized (mGlobalConfig) {
                    return mGlobalConfig.allCell;
                }
            case BLocationManager.CLOSE_MODE:
            default:
                return null;
        }
    }

    @Override
    public void setLocation(int userId, String pkg, BLocation location) {
        synchronized (mLocationConfigs) {
            getOrCreateConfig(userId, pkg).location = location;
        }
        save();
        Slog.i(TAG, "setLocation userId=" + userId + " pkg=" + pkg + " loc=" + (location != null ? location.toString() : "null"));
    }

    @Override
    public BLocation getLocation(int userId, String pkg) {
        int pattern;
        BLocation location;
        boolean vpn;
        synchronized (mLocationConfigs) {
            BLocationConfig config = getOrCreateConfig(userId, pkg);
            vpn = followVpn(config);
            pattern = config.pattern;
            location = config.location;
        }
        if (vpn) return vpnLocation();
        switch (pattern) {
            case BLocationManager.OWN_MODE:
                return location;
            case BLocationManager.GLOBAL_MODE:
                synchronized (mGlobalConfig) {
                    return mGlobalConfig.location;
                }
            case BLocationManager.CLOSE_MODE:
            default:
                return null;
        }
    }

    @Override
    public void setGlobalLocation(BLocation location) {
        synchronized (mGlobalConfig) {
            mGlobalConfig.location = location;
            save();
            Slog.i(TAG, "setGlobalLocation loc=" + (location != null ? location.toString() : "null"));
        }
    }

    @Override
    public BLocation getGlobalLocation() {
        synchronized (mGlobalConfig) {
            return mGlobalConfig.location;
        }
    }

    @Override
    public void requestLocationUpdates(IBinder listener, String packageName, int userId) throws RemoteException {
        if (listener == null || !listener.pingBinder()) {
            return;
        }
        if (mLocationListeners.containsKey(listener))
            return;
        listener.linkToDeath(new DeathRecipient() {
            @Override
            public void binderDied() {
                listener.unlinkToDeath(this, 0);
                mLocationListeners.remove(listener);
            }
        }, 0);
        LocationRecord record = new LocationRecord(packageName, userId);
        mLocationListeners.put(listener, record);
        addTask(listener);
    }

    @Override
    public void removeUpdates(IBinder listener) throws RemoteException {
        if (listener == null || !listener.pingBinder()) {
            return;
        }
        mLocationListeners.remove(listener);
    }

    private void addTask(IBinder locationListener) {
        mThreadPool.execute(() -> {
            BLocation lastLocation = null;
            long l = System.currentTimeMillis();
            while (locationListener.pingBinder()) {
                IInterface iInterface = BRILocationListenerStub.get().asInterface(locationListener);
                LocationRecord locationRecord = mLocationListeners.get(locationListener);
                if (locationRecord == null) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ignored) {
                    }
                    continue;
                }
                BLocation location = getLocation(locationRecord.userId, locationRecord.packageName);
                if (location == null) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ignored) {
                    }
                    continue;
                }
                if (location.equals(lastLocation) && (System.currentTimeMillis() - l) < 3000) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ignored) {
                    }
                    continue;
                }
                lastLocation = location;
                l = System.currentTimeMillis();
                final Object listener = iInterface;
                BlackBoxCore.get().getHandler().post(() -> LocationListenerCompat.dispatchLocationChanged(listener, location.convert2SystemLocation()));
            }
        });
    }

    public void save() {
        synchronized (mGlobalConfig) {
            synchronized (mLocationConfigs) {
                Parcel parcel = Parcel.obtain();
                AtomicFile atomicFile = new AtomicFile(BEnvironment.getFakeLocationConf());
                FileOutputStream fileOutputStream = null;
                try {
                    mGlobalConfig.writeToParcel(parcel, 0);

                    parcel.writeInt(mLocationConfigs.size());
                    for (int i = 0; i < mLocationConfigs.size(); i++) {
                        int tmpUserId = mLocationConfigs.keyAt(i);
                        HashMap<String, BLocationConfig> configArrayMap = mLocationConfigs.valueAt(i);
                        parcel.writeInt(tmpUserId);
                        parcel.writeMap(configArrayMap);
                    }
                    parcel.setDataPosition(0);
                    fileOutputStream = atomicFile.startWrite();
                    BzFileUtils.writeParcelToOutput(parcel, fileOutputStream);
                    atomicFile.finishWrite(fileOutputStream);
                } catch (Throwable e) {
                    e.printStackTrace();
                    if (fileOutputStream != null) {
                        try {
                            atomicFile.failWrite(fileOutputStream);
                        } catch (Throwable failError) {
                            e.addSuppressed(failError);
                        }
                    }
                } finally {
                    parcel.recycle();
                    CloseUtils.close(fileOutputStream);
                }
            }
        }
    }

    public void loadConfig() {
        Parcel parcel = Parcel.obtain();
        InputStream is = null;
        try {
            File fakeLocationConf = BEnvironment.getFakeLocationConf();
            if (!fakeLocationConf.exists()) {
                return;
            }
            is = new FileInputStream(BEnvironment.getFakeLocationConf());
            byte[] bytes = BzFileUtils.toByteArray(is);
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);

            synchronized (mGlobalConfig) {
                mGlobalConfig.refresh(parcel);
            }

            synchronized (mLocationConfigs) {
                mLocationConfigs.clear();
                int size = parcel.readInt();
                for (int i = 0; i < size; i++) {
                    int userId = parcel.readInt();
                    HashMap<String, BLocationConfig> configArrayMap = parcel.readHashMap(BLocationConfig.class.getClassLoader());
                    mLocationConfigs.put(userId, configArrayMap);
                    Slog.d(TAG, "load userId: " + userId + ", config: " + configArrayMap);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            Slog.d(TAG, "bad config");
            BzFileUtils.deleteDir(BEnvironment.getFakeLocationConf());
        } finally {
            parcel.recycle();
            CloseUtils.close(is);
        }
    }

    @Override
    public void systemReady() {
        loadConfig();
        loadVpnGeo();
        for (IBinder iBinder : mLocationListeners.keySet()) {
            addTask(iBinder);
        }
    }
}
