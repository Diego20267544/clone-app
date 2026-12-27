package com.onebitmonochrome.blacksbbox.network.vpn

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import top.niunaijun.blackbox.fake.frameworks.BLocationManager
import top.niunaijun.blackbox.fake.location.VpnGeo
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds where the VPN / proxy IP is located and hands it to the core, so every clone
 * sees that place as its GPS location, time zone and SIM / network country.
 * When the VPN is off, clones keep the last VPN place.
 */
object VpnGeoLookup {
    private const val TAG = "VpnGeoLookup"

    private val running = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var wasOn = false

    @Volatile
    var busy = false
        private set

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    private fun notifyListeners() = main.post { listeners.forEach { it() } }

    /** Called whenever the VPN status changes. */
    fun onVpnStatus(status: CloneVpn.Status) {
        val on = status == CloneVpn.Status.ON
        if (on && !wasOn) lookup(delayMs = 1500)
        wasOn = on
    }

    /** The place clones currently see, or null when no VPN place was ever found. */
    fun current(): VpnGeo? = try {
        VpnGeo.parse(BLocationManager.get().vpnGeo)
    } catch (_: Throwable) {
        null
    }

    fun lookup(delayMs: Long = 0) {
        if (!running.compareAndSet(false, true)) return
        busy = true
        notifyListeners()
        Thread {
            try {
                if (delayMs > 0) Thread.sleep(delayMs)
                var geo: VpnGeo? = null
                for (attempt in 0 until 3) {
                    geo = fetch()
                    if (geo != null) break
                    Thread.sleep(2500)
                }
                if (geo != null && CloneVpn.status == CloneVpn.Status.ON) {
                    BLocationManager.get().setVpnGeo(geo.toJson())
                    Log.i(TAG, "Clones now see ${geo.label()}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "lookup failed: $t")
            } finally {
                busy = false
                running.set(false)
                notifyListeners()
            }
        }.start()
    }

    private fun get(url: String): JSONObject? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) CloneApp")
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        JSONObject(text)
    } catch (_: Throwable) {
        null
    }

    private fun fetch(): VpnGeo? {
        get("https://ipwho.is/")?.let { o ->
            if (o.optBoolean("success", false) && o.has("latitude")) {
                return VpnGeo(
                    o.getDouble("latitude"), o.getDouble("longitude"),
                    o.optString("country_code"), o.optString("country"), o.optString("city"),
                    o.optJSONObject("timezone")?.optString("id"), o.optString("ip")
                )
            }
        }
        get("https://ipapi.co/json/")?.let { o ->
            if (o.has("latitude") && !o.optBoolean("error", false)) {
                return VpnGeo(
                    o.getDouble("latitude"), o.getDouble("longitude"),
                    o.optString("country_code"), o.optString("country_name"), o.optString("city"),
                    o.optString("timezone"), o.optString("ip")
                )
            }
        }
        get("https://get.geojs.io/v1/ip/geo.json")?.let { o ->
            if (o.has("latitude")) {
                return VpnGeo(
                    o.optString("latitude").toDouble(), o.optString("longitude").toDouble(),
                    o.optString("country_code"), o.optString("country"), o.optString("city"),
                    o.optString("timezone"), o.optString("ip")
                )
            }
        }
        return null
    }
}
