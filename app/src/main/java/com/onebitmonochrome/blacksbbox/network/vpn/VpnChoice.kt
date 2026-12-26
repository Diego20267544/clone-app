package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Which server the Clone App VPN uses, and the VPN files the user imported.
 */
object VpnChoice {
    private const val PREFS = "clone_vpn_choice"

    enum class Type { WARP, FREE_COUNTRY, IMPORTED }

    data class Selection(
        val type: Type,
        val countryCode: String? = null,
        val countryName: String? = null,
        val importedId: String? = null
    )

    data class Saved(
        val id: String,
        val name: String,
        /** "wg" for WireGuard, "ovpn" for OpenVPN, "socks" or "http" for a proxy (config is host:port). */
        val kind: String,
        val config: String,
        val username: String,
        val password: String
    ) {
        val isWireGuard: Boolean get() = kind == "wg"
        val isProxy: Boolean get() = kind == KIND_SOCKS || kind == KIND_HTTP

        /** Short description for lists, e.g. "SOCKS5 proxy · 1.2.3.4:1080". */
        val typeLabel: String
            get() = when (kind) {
                "wg" -> "WireGuard"
                KIND_SOCKS -> "SOCKS5 proxy · $config"
                KIND_HTTP -> "HTTP proxy · $config"
                else -> "OpenVPN"
            }
    }

    const val KIND_SOCKS = "socks"
    const val KIND_HTTP = "http"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun current(context: Context): Selection {
        val p = prefs(context)
        return when (p.getString("type", "WARP")) {
            "FREE_COUNTRY" -> {
                val code = p.getString("country_code", null)
                if (code == null) Selection(Type.WARP)
                else Selection(Type.FREE_COUNTRY, code, p.getString("country_name", code))
            }
            "IMPORTED" -> {
                val id = p.getString("imported_id", null)
                if (id == null || findImported(context, id) == null) Selection(Type.WARP)
                else Selection(Type.IMPORTED, importedId = id)
            }
            else -> Selection(Type.WARP)
        }
    }

    fun setWarp(context: Context) {
        prefs(context).edit().putString("type", "WARP").apply()
    }

    fun setCountry(context: Context, code: String, name: String) {
        prefs(context).edit()
            .putString("type", "FREE_COUNTRY")
            .putString("country_code", code)
            .putString("country_name", name)
            .apply()
    }

    fun setImported(context: Context, id: String) {
        prefs(context).edit()
            .putString("type", "IMPORTED")
            .putString("imported_id", id)
            .apply()
    }

    fun listImported(context: Context): List<Saved> {
        val raw = prefs(context).getString("imported", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Saved(
                    o.getString("id"),
                    o.getString("name"),
                    o.getString("kind"),
                    o.getString("config"),
                    o.optString("username", ""),
                    o.optString("password", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun findImported(context: Context, id: String): Saved? = listImported(context).firstOrNull { it.id == id }

    private fun saveAll(context: Context, list: List<Saved>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("kind", it.kind)
                    .put("config", it.config)
                    .put("username", it.username)
                    .put("password", it.password)
            )
        }
        prefs(context).edit().putString("imported", arr.toString()).apply()
    }

    /** Returns "wg", "ovpn" or null when the text is not a VPN file Clone App can use. */
    fun detectKind(text: String): String? {
        val lower = text.lowercase()
        if (lower.contains("[interface]") && lower.contains("[peer]")) return "wg"
        val lines = lower.lines().map { it.trim() }
        if (lines.any { it.startsWith("remote ") } && (lines.any { it == "client" || it.startsWith("tls-client") } || lower.contains("<ca>"))) return "ovpn"
        return null
    }

    /** True when an OpenVPN file asks for a username and password that it does not contain. */
    fun needsLogin(text: String): Boolean {
        val lower = text.lowercase()
        if (lower.contains("<auth-user-pass>")) return false
        return lower.lines().map { it.trim() }.any { it == "auth-user-pass" || it.startsWith("auth-user-pass ") }
    }

    fun addImported(context: Context, name: String, kind: String, config: String, username: String, password: String): Saved {
        val saved = Saved(UUID.randomUUID().toString(), name, kind, config, username, password)
        saveAll(context, listImported(context) + saved)
        return saved
    }

    fun deleteImported(context: Context, id: String) {
        saveAll(context, listImported(context).filterNot { it.id == id })
        if (current(context).type == Type.IMPORTED && prefs(context).getString("imported_id", null) == id) {
            setWarp(context)
        }
    }

    fun flag(code: String?): String {
        if (code == null || code.length != 2) return "🌐"
        val up = code.uppercase()
        if (!up.all { it in 'A'..'Z' }) return "🌐"
        val first = Character.codePointAt(up, 0) - 'A'.code + 0x1F1E6
        val second = Character.codePointAt(up, 1) - 'A'.code + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }

    /** Short label of the chosen server, for the VPN screen. */
    fun label(context: Context): String {
        val s = current(context)
        return when (s.type) {
            Type.WARP -> "⚡ Cloudflare WARP (nearest server)"
            Type.FREE_COUNTRY -> "${flag(s.countryCode)} ${s.countryName} (free VPN Gate)"
            Type.IMPORTED -> {
                val saved = findImported(context, s.importedId ?: "")
                (if (saved?.isProxy == true) "🧦 " else "🔑 ") + (saved?.name ?: "VPN file")
            }
        }
    }
}
