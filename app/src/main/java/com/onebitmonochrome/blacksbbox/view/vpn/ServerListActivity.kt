package com.onebitmonochrome.blacksbbox.view.vpn

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import com.google.android.material.button.MaterialButton
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.network.vpn.CloneVpn
import com.onebitmonochrome.blacksbbox.network.vpn.ProxyProfile
import com.onebitmonochrome.blacksbbox.network.vpn.VpnChoice
import com.onebitmonochrome.blacksbbox.network.vpn.VpnGate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity

/** Pick the VPN server: WARP, a proxy, an imported VPN file, or a free VPN Gate country. */
class ServerListActivity : BaseActivity() {

    private lateinit var list: LinearLayout
    private lateinit var freeBox: LinearLayout
    private var dp = 1f
    private var countries: List<VpnGate.Country>? = null
    private var freeError: String? = null
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = Toolbar(this)
        root.addView(toolbar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (56 * dp).toInt()))
        val scroll = ScrollView(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt())
        }
        freeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        initToolbar(toolbar, R.string.vpn_choose_server, true)
        build()
        loadFree(false)
    }

    private fun build() {
        list.removeAllViews()
        val sel = VpnChoice.current(this)

        header(getString(R.string.vpn_section_fast))
        row(
            "⚡  Cloudflare WARP",
            getString(R.string.vpn_warp_sub),
            sel.type == VpnChoice.Type.WARP
        ) { VpnChoice.setWarp(this); chosen() }

        header(getString(R.string.proxy_section))
        val proxies = VpnChoice.listImported(this).filter { it.isProxy }
        proxies.forEach { s ->
            val r = row(
                "🧦  " + s.name,
                s.typeLabel + (if (s.username.isNotEmpty()) " · 🔑" else ""),
                sel.type == VpnChoice.Type.IMPORTED && sel.importedId == s.id
            ) { VpnChoice.setImported(this, s.id); chosen() }
            r.setOnLongClickListener { confirmDelete(s); true }
        }
        list.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.proxy_add)
            setOnClickListener { addProxyDialog() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (6 * dp).toInt()
        })
        list.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.proxy_import_file)
            setOnClickListener { pickFile() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        list.addView(note(getString(if (proxies.isEmpty()) R.string.proxy_help else R.string.vpn_import_help_short)))

        header(getString(R.string.vpn_section_files))
        val saved = VpnChoice.listImported(this).filterNot { it.isProxy }
        saved.forEach { s ->
            val r = row(
                "🔑  " + s.name,
                s.typeLabel,
                sel.type == VpnChoice.Type.IMPORTED && sel.importedId == s.id
            ) { VpnChoice.setImported(this, s.id); chosen() }
            r.setOnLongClickListener { confirmDelete(s); true }
        }
        list.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.vpn_import)
            setOnClickListener { pickFile() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (6 * dp).toInt()
        })
        list.addView(note(getString(if (saved.isEmpty()) R.string.vpn_import_help else R.string.vpn_import_help_short)))

        header(getString(R.string.vpn_section_free))
        list.addView(freeBox)
        renderFree()
    }

    private fun renderFree() {
        freeBox.removeAllViews()
        val sel = VpnChoice.current(this)
        val c = countries
        when {
            loading && c == null -> freeBox.addView(note(getString(R.string.vpn_free_loading)))
            c == null -> {
                freeBox.addView(note(getString(R.string.vpn_free_failed, freeError ?: "")))
            }
            c.isEmpty() -> freeBox.addView(note(getString(R.string.vpn_free_empty)))
            else -> c.forEach { country ->
                val sub = resources.getQuantityString(R.plurals.vpn_free_servers, country.servers.size, country.servers.size) +
                        " · " + getString(R.string.vpn_free_speed, country.bestSpeedMbps)
                row(
                    VpnChoice.flag(country.code) + "  " + country.name,
                    sub,
                    sel.type == VpnChoice.Type.FREE_COUNTRY && sel.countryCode == country.code,
                    freeBox
                ) { VpnChoice.setCountry(this, country.code, country.name); chosen() }
            }
        }
        freeBox.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(if (loading) R.string.vpn_free_loading_short else R.string.vpn_free_refresh)
            isEnabled = !loading
            setOnClickListener { loadFree(true) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (6 * dp).toInt()
        })
        freeBox.addView(note(getString(R.string.vpn_free_note)))
    }

    private fun loadFree(force: Boolean) {
        if (loading) return
        loading = true
        renderFree()
        val app = applicationContext
        Thread {
            var result: List<VpnGate.Country>? = null
            var err: String? = null
            try {
                result = VpnGate.countries(VpnGate.servers(app, force))
            } catch (e: Exception) {
                err = e.message
            }
            runOnUiThread {
                loading = false
                if (result != null) countries = result
                freeError = err
                if (!isFinishing) renderFree()
            }
        }.start()
    }

    /** A server was picked: reconnect if the VPN is on, then go back. */
    private fun chosen() {
        if (CloneVpn.status == CloneVpn.Status.ON || CloneVpn.status == CloneVpn.Status.CONNECTING) {
            CloneVpn.connect(this)
        }
        finish()
    }

    // region Import

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_FILE)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.vpn_import_no_picker, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_FILE && resultCode == Activity.RESULT_OK) {
            data?.data?.let { importFile(it) }
        }
    }

    private fun importFile(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > 512 * 1024) null else String(bytes, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        }
        if (text == null) {
            Toast.makeText(this, R.string.vpn_import_bad, Toast.LENGTH_LONG).show()
            return
        }
        val kind = VpnChoice.detectKind(text)
        if (kind == null) {
            // Not a VPN file: maybe a proxy or a list of proxies (one per line).
            if (ProxyProfile.parseAll(text, ProxyProfile.Type.SOCKS5).isNotEmpty()) {
                askProxyListType(text, displayName(uri)?.substringBeforeLast('.'))
            } else {
                Toast.makeText(this, R.string.proxy_import_bad, Toast.LENGTH_LONG).show()
            }
            return
        }
        val defaultName = displayName(uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: if (kind == "wg") "WireGuard" else "OpenVPN"
        askDetails(kind, text, defaultName, kind == "ovpn" && VpnChoice.needsLogin(text))
    }

    private fun askDetails(kind: String, text: String, defaultName: String, askLogin: Boolean) {
        val pad = (20 * dp).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * dp).toInt(), pad, 0)
        }
        val nameField = EditText(this).apply {
            hint = getString(R.string.vpn_import_name_hint)
            setText(defaultName)
            setSingleLine()
        }
        box.addView(nameField)
        val userField = EditText(this).apply {
            hint = getString(R.string.vpn_import_user_hint)
            setSingleLine()
        }
        val passField = EditText(this).apply {
            hint = getString(R.string.vpn_import_pass_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        if (askLogin) {
            box.addView(note(getString(R.string.vpn_import_login_note)))
            box.addView(userField)
            box.addView(passField)
        }
        AlertDialog.Builder(this)
            .setTitle(if (kind == "wg") R.string.vpn_import_title_wg else R.string.vpn_import_title_ovpn)
            .setView(box)
            .setPositiveButton(R.string.vpn_import_save) { _, _ ->
                val name = nameField.text.toString().trim().ifEmpty { defaultName }
                val saved = VpnChoice.addImported(
                    this, name, kind, text,
                    userField.text.toString().trim(), passField.text.toString()
                )
                VpnChoice.setImported(this, saved.id)
                Toast.makeText(this, getString(R.string.vpn_import_done, name), Toast.LENGTH_SHORT).show()
                chosen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // region Proxies

    /** A file with proxies: ask whether lines without socks5:// or http:// are SOCKS5 or HTTP. */
    private fun askProxyListType(text: String, fileName: String?) {
        val pad = (20 * dp).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * dp).toInt(), pad, 0)
        }
        val count = ProxyProfile.parseAll(text, ProxyProfile.Type.SOCKS5).size
        box.addView(note(resources.getQuantityString(R.plurals.proxy_found, count, count)))
        val group = typeGroup()
        box.addView(group)
        AlertDialog.Builder(this)
            .setTitle(R.string.proxy_import_title)
            .setView(box)
            .setPositiveButton(R.string.vpn_import_save) { _, _ ->
                val type = selectedType(group)
                val found = ProxyProfile.parseAll(text, type).take(MAX_PROXIES_PER_FILE)
                var first: VpnChoice.Saved? = null
                found.forEachIndexed { i, p ->
                    val name = if (found.size == 1 && !fileName.isNullOrBlank()) fileName else p.address()
                    val saved = VpnChoice.addImported(this, name, p.kind(), p.address(), p.username, p.password)
                    if (i == 0) first = saved
                }
                first?.let { VpnChoice.setImported(this, it.id) }
                Toast.makeText(this, resources.getQuantityString(R.plurals.proxy_added, found.size, found.size), Toast.LENGTH_SHORT).show()
                if (found.size == 1) chosen() else build()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun typeGroup(): RadioGroup {
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val socks = RadioButton(this).apply {
            id = android.view.View.generateViewId()
            text = getString(R.string.proxy_type_socks)
        }
        val http = RadioButton(this).apply {
            id = android.view.View.generateViewId()
            text = getString(R.string.proxy_type_http)
            tag = TAG_HTTP
        }
        group.addView(socks)
        group.addView(http)
        group.check(socks.id)
        return group
    }

    private fun selectedType(group: RadioGroup) =
        if (group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag == TAG_HTTP) ProxyProfile.Type.HTTP
        else ProxyProfile.Type.SOCKS5

    /** Type a proxy in by hand, or paste the line the proxy shop gave you. */
    private fun addProxyDialog() {
        val pad = (20 * dp).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * dp).toInt(), pad, 0)
        }
        val group = typeGroup()
        box.addView(group)
        val pasteField = EditText(this).apply {
            hint = getString(R.string.proxy_paste_hint)
            setSingleLine()
        }
        box.addView(pasteField)
        box.addView(note(getString(R.string.proxy_or_fields)))
        val hostField = EditText(this).apply {
            hint = getString(R.string.proxy_host_hint)
            setSingleLine()
        }
        val portField = EditText(this).apply {
            hint = getString(R.string.proxy_port_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        val userField = EditText(this).apply {
            hint = getString(R.string.proxy_user_hint)
            setSingleLine()
        }
        val passField = EditText(this).apply {
            hint = getString(R.string.proxy_pass_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val nameField = EditText(this).apply {
            hint = getString(R.string.proxy_name_hint)
            setSingleLine()
        }
        listOf(hostField, portField, userField, passField, nameField).forEach { box.addView(it) }
        val scroll = ScrollView(this).apply { addView(box) }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.proxy_add_title)
            .setView(scroll)
            .setPositiveButton(R.string.vpn_import_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val type = selectedType(group)
                val pasted = pasteField.text.toString().trim()
                val parsed = if (pasted.isNotEmpty()) {
                    ProxyProfile.parse(pasted, type)
                } else {
                    val host = hostField.text.toString().trim()
                    val port = portField.text.toString().trim()
                    ProxyProfile.parse("$host:$port", type)
                }
                if (parsed == null) {
                    Toast.makeText(this, R.string.proxy_bad, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val user = userField.text.toString().trim()
                val pass = passField.text.toString()
                val p = if (user.isNotEmpty()) parsed.copy(username = user, password = pass) else parsed
                val name = nameField.text.toString().trim().ifEmpty { p.address() }
                val saved = VpnChoice.addImported(this, name, p.kind(), p.address(), p.username, p.password)
                VpnChoice.setImported(this, saved.id)
                Toast.makeText(this, getString(R.string.vpn_import_done, name), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                chosen()
            }
        }
        dialog.show()
    }

    // endregion

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun confirmDelete(s: VpnChoice.Saved) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.vpn_delete_title, s.name))
            .setPositiveButton(R.string.vpn_delete) { _, _ ->
                VpnChoice.deleteImported(this, s.id)
                build()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // endregion

    // region Views

    private fun header(text: String) {
        list.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            alpha = 0.75f
            setPadding((4 * dp).toInt(), (20 * dp).toInt(), 0, (6 * dp).toInt())
        })
    }

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        alpha = 0.7f
        setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
    }

    private fun row(
        title: String,
        subtitle: String,
        selected: Boolean,
        parent: LinearLayout = list,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
            val tv = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                setBackgroundResource(tv.resourceId)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 17f
        })
        texts.addView(TextView(this).apply {
            text = subtitle
            textSize = 13f
            alpha = 0.65f
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = if (selected) "✓" else ""
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        })
        parent.addView(row)
        return row
    }

    // endregion

    companion object {
        private const val REQUEST_FILE = 4202
        private const val MAX_PROXIES_PER_FILE = 200
        private const val TAG_HTTP = "http"
        fun start(context: Context) {
            context.startActivity(Intent(context, ServerListActivity::class.java))
        }
    }
}
