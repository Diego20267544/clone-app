package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.Context
import android.util.Base64
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Free volunteer servers from VPN Gate (University of Tsukuba), https://www.vpngate.net
 */
object VpnGate {
    private val URLS = listOf(
        "https://www.vpngate.net/api/iphone/",
        "http://www.vpngate.net/api/iphone/"
    )
    private const val MAX_AGE_MS = 10 * 60 * 1000L

    data class Server(
        val host: String,
        val ip: String,
        val score: Long,
        val ping: Int,
        val speed: Long,
        val countryName: String,
        val countryCode: String,
        val sessions: Int,
        private val configBase64: String
    ) {
        val speedMbps: Int get() = (speed / 1_000_000L).toInt()
        fun config(): String = String(Base64.decode(configBase64, Base64.DEFAULT), Charsets.UTF_8)
    }

    data class Country(val code: String, val name: String, val servers: List<Server>) {
        val bestSpeedMbps: Int get() = servers.maxOfOrNull { it.speedMbps } ?: 0
    }

    @Volatile
    private var cache: List<Server>? = null
    @Volatile
    private var cacheTime = 0L

    /** Loads the server list. Call off the main thread. */
    @Synchronized
    fun servers(context: Context, forceRefresh: Boolean = false): List<Server> {
        val cached = cache
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cacheTime < MAX_AGE_MS) return cached
        val file = File(context.cacheDir, "vpngate.csv")
        var error: Exception? = null
        for (url in URLS) {
            try {
                val text = download(url)
                val list = parse(text)
                if (list.isNotEmpty()) {
                    try {
                        file.writeText(text)
                    } catch (_: Exception) {
                    }
                    cache = list
                    cacheTime = System.currentTimeMillis()
                    return list
                }
            } catch (e: Exception) {
                error = e
            }
        }
        if (cached != null) return cached
        if (file.exists()) {
            val list = parse(file.readText())
            if (list.isNotEmpty()) {
                cache = list
                cacheTime = 0L
                return list
            }
        }
        throw IllegalStateException("Could not load the free server list. " + (error?.message ?: ""))
    }

    fun countries(servers: List<Server>): List<Country> =
        servers.groupBy { it.countryCode }
            .map { (code, list) -> Country(code, list.first().countryName, list.sortedByDescending { it.score }) }
            .sortedWith(compareByDescending<Country> { it.servers.size }.thenBy { it.name })

    private fun download(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) CloneApp")
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(text: String): List<Server> {
        val out = ArrayList<Server>()
        for (line in text.lineSequence()) {
            if (line.isBlank() || line.startsWith("*") || line.startsWith("#")) continue
            val p = line.trim().split(",")
            if (p.size < 15) continue
            val config = p.last().trim()
            if (config.length < 100) continue
            val code = p[6].trim()
            if (code.length != 2) continue
            out.add(
                Server(
                    host = p[0].trim(),
                    ip = p[1].trim(),
                    score = p[2].trim().toLongOrNull() ?: 0L,
                    ping = p[3].trim().toIntOrNull() ?: 0,
                    speed = p[4].trim().toLongOrNull() ?: 0L,
                    countryName = p[5].trim().ifEmpty { code },
                    countryCode = code.uppercase(),
                    sessions = p[7].trim().toIntOrNull() ?: 0,
                    configBase64 = config
                )
            )
        }
        return out
    }
}
