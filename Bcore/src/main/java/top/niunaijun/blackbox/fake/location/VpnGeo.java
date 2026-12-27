package top.niunaijun.blackbox.fake.location;

import android.os.SystemClock;
import android.system.Os;
import android.text.TextUtils;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Clone App: the place where the current (or last used) VPN / proxy IP is located.
 * The core service keeps it, clones read it so GPS, time zone and SIM / network country
 * all match the VPN instead of the real phone.
 */
public final class VpnGeo {
    private static final String TAG = "VpnGeo";

    public final double lat;
    public final double lon;
    public final String cc;      // "US"
    public final String country; // "United States"
    public final String city;    // "Dallas"
    public final String tz;      // "America/Chicago"
    public final String ip;

    public VpnGeo(double lat, double lon, String cc, String country, String city, String tz, String ip) {
        this.lat = lat;
        this.lon = lon;
        this.cc = cc == null ? "" : cc.toUpperCase(Locale.US);
        this.country = country == null ? "" : country;
        this.city = city == null ? "" : city;
        this.tz = tz == null ? "" : tz;
        this.ip = ip == null ? "" : ip;
    }

    public static VpnGeo parse(String json) {
        if (TextUtils.isEmpty(json)) return null;
        try {
            JSONObject o = new JSONObject(json);
            if (!o.has("lat") || !o.has("lon")) return null;
            return new VpnGeo(o.getDouble("lat"), o.getDouble("lon"), o.optString("cc"),
                    o.optString("country"), o.optString("city"), o.optString("tz"), o.optString("ip"));
        } catch (Throwable t) {
            return null;
        }
    }

    public String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("lat", lat);
            o.put("lon", lon);
            o.put("cc", cc);
            o.put("country", country);
            o.put("city", city);
            o.put("tz", tz);
            o.put("ip", ip);
            return o.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    public String label() {
        if (!TextUtils.isEmpty(city) && !TextUtils.isEmpty(country)) return city + ", " + country;
        if (!TextUtils.isEmpty(country)) return country;
        return cc;
    }

    // region carriers: a common mobile network per country so SIM / network info matches

    private static final Map<String, String[]> CARRIERS = new HashMap<>();

    private static void c(String cc, String mccMnc, String name) {
        CARRIERS.put(cc, new String[]{mccMnc, name});
    }

    static {
        c("US", "310260", "T-Mobile");
        c("CA", "302720", "Rogers");
        c("MX", "334020", "Telcel");
        c("BR", "72410", "VIVO");
        c("AR", "722070", "Movistar");
        c("GB", "23410", "O2 - UK");
        c("IE", "27201", "Vodafone IE");
        c("DE", "26201", "Telekom.de");
        c("FR", "20801", "Orange F");
        c("NL", "20408", "KPN");
        c("BE", "20601", "Proximus");
        c("LU", "27001", "POST");
        c("CH", "22801", "Swisscom");
        c("AT", "23201", "A1");
        c("IT", "22210", "Vodafone IT");
        c("ES", "21407", "Movistar");
        c("PT", "26806", "MEO");
        c("SE", "24001", "Telia");
        c("NO", "24201", "Telenor");
        c("DK", "23801", "TDC");
        c("FI", "24491", "Telia FI");
        c("PL", "26002", "T-Mobile.pl");
        c("CZ", "23001", "T-Mobile CZ");
        c("SK", "23101", "Orange SK");
        c("HU", "21630", "Telekom HU");
        c("RO", "22610", "Orange RO");
        c("BG", "28401", "A1 BG");
        c("GR", "20201", "Cosmote");
        c("HR", "21901", "HT HR");
        c("RS", "22001", "Yettel");
        c("UA", "25501", "Vodafone UA");
        c("EE", "24801", "Telia EE");
        c("LV", "24701", "LMT");
        c("LT", "24601", "Telia LT");
        c("IS", "27401", "Siminn");
        c("TR", "28601", "Turkcell");
        c("RU", "25001", "MTS");
        c("JP", "44010", "NTT DOCOMO");
        c("KR", "45005", "SK Telecom");
        c("CN", "46000", "CHINA MOBILE");
        c("HK", "45400", "CSL");
        c("TW", "46692", "Chunghwa Telecom");
        c("SG", "52501", "SingTel");
        c("MY", "50219", "CelcomDigi");
        c("TH", "52003", "AIS");
        c("VN", "45204", "Viettel");
        c("PH", "51502", "Globe");
        c("ID", "51010", "Telkomsel");
        c("IN", "40410", "Airtel");
        c("PK", "41001", "Jazz");
        c("BD", "47001", "Grameenphone");
        c("AE", "42402", "Etisalat");
        c("SA", "42001", "STC");
        c("IL", "42501", "Partner");
        c("AU", "50501", "Telstra");
        c("NZ", "53001", "One NZ");
        c("ZA", "65501", "Vodacom");
        c("NG", "62130", "MTN NG");
        c("GH", "62001", "MTN GH");
        c("KE", "63902", "Safaricom");
        c("EG", "60202", "Vodafone EG");
        c("MA", "60400", "Orange MA");
    }

    public static String[] carrierFor(String cc) {
        return cc == null ? null : CARRIERS.get(cc.toUpperCase(Locale.US));
    }

    // endregion

    // region inside a clone

    private static volatile VpnGeo sCached;
    private static volatile long sCachedAt = -1;

    /** The VPN place clones should use, or null when no VPN location was ever set. */
    public static VpnGeo current() {
        long now = SystemClock.elapsedRealtime();
        if (sCachedAt >= 0 && now - sCachedAt < 15_000) return sCached;
        VpnGeo g = null;
        try {
            g = parse(BLocationManager.get().getVpnGeo());
        } catch (Throwable ignored) {
        }
        sCached = g;
        sCachedAt = now;
        return g;
    }

    /** Called when a clone process starts: match time zone and SIM / network country to the VPN. */
    public static void applyToProcess(String pkg) {
        VpnGeo g = current();
        if (g == null) return;
        try {
            if (!TextUtils.isEmpty(g.tz)) {
                TimeZone zone = TimeZone.getTimeZone(g.tz);
                if (zone != null && zone.getID().equals(g.tz)) {
                    TimeZone.setDefault(zone);
                    try {
                        android.icu.util.TimeZone.setDefault(android.icu.util.TimeZone.getTimeZone(g.tz));
                    } catch (Throwable ignored) {
                    }
                    try {
                        Os.setenv("TZ", g.tz, true);
                    } catch (Throwable ignored) {
                    }
                    NativeCore.setPropOverride("persist.sys.timezone", g.tz);
                }
            }
            if (!TextUtils.isEmpty(g.cc)) {
                String iso = g.cc.toLowerCase(Locale.US);
                NativeCore.setPropOverride("gsm.sim.operator.iso-country", iso);
                NativeCore.setPropOverride("gsm.operator.iso-country", iso);
                String[] carrier = carrierFor(g.cc);
                if (carrier != null) {
                    NativeCore.setPropOverride("gsm.sim.operator.numeric", carrier[0]);
                    NativeCore.setPropOverride("gsm.operator.numeric", carrier[0]);
                    NativeCore.setPropOverride("gsm.sim.operator.alpha", carrier[1]);
                    NativeCore.setPropOverride("gsm.operator.alpha", carrier[1]);
                }
            }
            Slog.i(TAG, "Clone " + pkg + " uses VPN place " + g.label() + " tz=" + g.tz);
        } catch (Throwable t) {
            Slog.w(TAG, "Could not apply VPN place: " + t);
        }
    }

    // endregion
}
