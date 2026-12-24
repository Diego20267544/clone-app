package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.Context
import com.wireguard.crypto.KeyPair
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Free Cloudflare WARP account. Created once on first connect and saved on the phone.
 */
object WarpAccount {
    private const val PREFS = "clone_vpn_warp"
    private const val API = "https://api.cloudflareclient.com/v0a2158/reg"

    data class Account(
        val privateKey: String,
        val v4: String,
        val v6: String,
        val peerKey: String,
        val endpointIp: String
    )

    fun load(context: Context): Account? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = p.getString("private_key", null) ?: return null
        return Account(
            key,
            p.getString("v4", null) ?: return null,
            p.getString("v6", null) ?: return null,
            p.getString("peer_key", null) ?: return null,
            p.getString("endpoint_ip", null) ?: "162.159.192.1"
        )
    }

    fun reset(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun getOrRegister(context: Context): Account = load(context) ?: register(context)

    private fun register(context: Context): Account {
        val keyPair = KeyPair()
        val tos = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.000'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val body = JSONObject()
            .put("install_id", "")
            .put("fcm_token", "")
            .put("tos", tos)
            .put("key", keyPair.publicKey.toBase64())
            .put("type", "Android")
            .put("locale", "en_US")
        val json = JSONObject(request("POST", API, body.toString(), null))
        val id = json.getString("id")
        val token = json.getString("token")
        try {
            request("PUT", "$API/$id", "{\"warp_enabled\":true}", token)
        } catch (_: Exception) {
        }
        val config = json.getJSONObject("config")
        val peer = config.getJSONArray("peers").getJSONObject(0)
        val endpointIp = peer.optJSONObject("endpoint")?.optString("v4", "")
            ?.substringBeforeLast(":")?.takeIf { it.isNotBlank() } ?: "162.159.192.1"
        val addresses = config.getJSONObject("interface").getJSONObject("addresses")
        val account = Account(
            keyPair.privateKey.toBase64(),
            addresses.getString("v4"),
            addresses.getString("v6"),
            peer.getString("public_key"),
            endpointIp
        )
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("private_key", account.privateKey)
            .putString("v4", account.v4)
            .putString("v6", account.v6)
            .putString("peer_key", account.peerKey)
            .putString("endpoint_ip", account.endpointIp)
            .apply()
        return account
    }

    private fun request(method: String, url: String, body: String, token: String?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
            conn.setRequestProperty("CF-Client-Version", "a-6.10-2158")
            conn.setRequestProperty("Content-Type", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("WARP signup failed ($code)")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
