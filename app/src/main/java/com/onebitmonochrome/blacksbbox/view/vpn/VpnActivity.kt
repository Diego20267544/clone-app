package com.onebitmonochrome.blacksbbox.view.vpn

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import com.google.android.material.button.MaterialButton
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.network.vpn.CloneVpn
import com.onebitmonochrome.blacksbbox.network.vpn.VpnChoice
import com.onebitmonochrome.blacksbbox.network.vpn.VpnGeoLookup
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import java.net.HttpURLConnection
import java.net.URL

class VpnActivity : BaseActivity() {

    private lateinit var statusText: TextView
    private lateinit var connectButton: MaterialButton
    private lateinit var ipText: TextView
    private lateinit var serverText: TextView
    private lateinit var progressText: TextView
    private lateinit var geoText: TextView
    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = Toolbar(this)
        root.addView(toolbar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (56 * dp).toInt()))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }
        statusText = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
        }
        serverText = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
        }
        val changeButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.vpn_change_server)
            setOnClickListener { ServerListActivity.start(this@VpnActivity) }
        }
        progressText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            alpha = 0.8f
        }
        connectButton = MaterialButton(this).apply {
            textSize = 18f
            setOnClickListener { onConnectClicked() }
        }
        val checkButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.vpn_check_ip)
            setOnClickListener { checkIp() }
        }
        ipText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
        }
        geoText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
        }
        val note = TextView(this).apply {
            setText(R.string.vpn_note)
            textSize = 13f
            gravity = Gravity.CENTER
            alpha = 0.7f
        }
        val wrap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = pad
        }
        body.addView(serverText, wrap)
        body.addView(changeButton, LinearLayout.LayoutParams(wrap).apply { topMargin = (6 * dp).toInt() })
        body.addView(statusText, wrap)
        body.addView(progressText, LinearLayout.LayoutParams(wrap).apply { topMargin = (6 * dp).toInt() })
        body.addView(connectButton, LinearLayout.LayoutParams(wrap).apply { height = (64 * dp).toInt() })
        body.addView(checkButton, LinearLayout.LayoutParams(wrap))
        body.addView(ipText, LinearLayout.LayoutParams(wrap))
        body.addView(geoText, LinearLayout.LayoutParams(wrap))
        body.addView(note, LinearLayout.LayoutParams(wrap))
        val scroll = android.widget.ScrollView(this)
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        initToolbar(toolbar, R.string.vpn_title, true)
        render()
    }

    override fun onResume() {
        super.onResume()
        CloneVpn.addListener(listener)
        VpnGeoLookup.addListener(listener)
        CloneVpn.refresh(this)
    }

    override fun onPause() {
        CloneVpn.removeListener(listener)
        VpnGeoLookup.removeListener(listener)
        super.onPause()
    }

    private fun onConnectClicked() {
        when (CloneVpn.status) {
            CloneVpn.Status.ON -> CloneVpn.disconnect(this)
            CloneVpn.Status.CONNECTING -> Unit
            else -> {
                val permission = VpnService.prepare(this)
                if (permission != null) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(permission, REQUEST_VPN)
                } else {
                    CloneVpn.connect(this)
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN) {
            if (resultCode == Activity.RESULT_OK) CloneVpn.connect(this)
            else statusText.setText(R.string.vpn_permission_denied)
        }
    }

    private fun render() {
        renderGeo()
        serverText.text = getString(R.string.vpn_server_label, VpnChoice.label(this))
        val prog = CloneVpn.progress
        val server = CloneVpn.serverLabel
        progressText.text = when (CloneVpn.status) {
            CloneVpn.Status.CONNECTING -> listOfNotNull(prog, server).joinToString("\n")
            CloneVpn.Status.ON -> server ?: ""
            else -> ""
        }
        when (CloneVpn.status) {
            CloneVpn.Status.OFF -> {
                statusText.setText(R.string.vpn_status_off)
                connectButton.setText(R.string.vpn_connect)
                connectButton.isEnabled = true
            }
            CloneVpn.Status.CONNECTING -> {
                statusText.setText(R.string.vpn_status_connecting)
                connectButton.setText(R.string.vpn_connecting)
                connectButton.isEnabled = false
            }
            CloneVpn.Status.ON -> {
                statusText.setText(R.string.vpn_status_on)
                connectButton.setText(R.string.vpn_disconnect)
                connectButton.isEnabled = true
            }
            CloneVpn.Status.ERROR -> {
                statusText.text = getString(R.string.vpn_status_error, CloneVpn.lastError ?: "")
                connectButton.setText(R.string.vpn_try_again)
                connectButton.isEnabled = true
            }
        }
    }

    private fun renderGeo() {
        val geo = VpnGeoLookup.current()
        geoText.text = when {
            VpnGeoLookup.busy -> "Finding the VPN location for your clones…"
            geo == null -> "Clones see: your real location\n(connect a VPN or proxy once to change it)"
            else -> {
                val tz = if (geo.tz.isNotEmpty()) "\nTime zone: ${geo.tz}" else ""
                val off = if (CloneVpn.status != CloneVpn.Status.ON) "\n(last VPN location, VPN is off)" else ""
                "Clones see: ${VpnChoice.flag(geo.cc)} ${geo.label()}$tz$off"
            }
        }
    }

    private fun checkIp() {
        if (CloneVpn.status == CloneVpn.Status.ON) VpnGeoLookup.lookup()
        ipText.setText(R.string.vpn_checking)
        Thread {
            val result = try {
                val conn = URL("https://www.cloudflare.com/cdn-cgi/trace").openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                val lines = conn.inputStream.bufferedReader().use { it.readLines() }
                conn.disconnect()
                val map = lines.mapNotNull { l -> l.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                val loc = map["loc"] ?: "?"
                getString(R.string.vpn_ip_result, map["ip"] ?: "?", VpnChoice.flag(loc) + " " + loc)
            } catch (e: Exception) {
                getString(R.string.vpn_ip_failed)
            }
            runOnUiThread { ipText.text = result }
        }.start()
    }

    companion object {
        private const val REQUEST_VPN = 4201
        fun start(context: Context) {
            context.startActivity(Intent(context, VpnActivity::class.java))
        }
    }
}
