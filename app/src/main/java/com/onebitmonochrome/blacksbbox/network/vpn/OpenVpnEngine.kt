package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import java.io.StringReader
import java.util.Locale
import java.util.regex.Pattern

/**
 * OpenVPN engine (ics-openvpn) for VPN Gate servers and imported .ovpn files.
 * Only Clone App (and so its cloned apps) goes through the tunnel.
 */
object OpenVpnEngine : VpnStatus.StateListener {
    interface Callback {
        fun onConnected()
        fun onFailed(reason: String)
        fun onStopped()
    }

    private const val DEFAULT_DATA_CIPHERS = "AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305"

    var callback: Callback? = null
    private val main = Handler(Looper.getMainLooper())
    private var initialized = false
    private var active = false
    private var stopping = false
    private var sawProgress = false

    @Volatile
    var lastState: String = ""
        private set

    private fun init(context: Context) {
        if (initialized) return
        initialized = true
        try {
            VpnStatus.initLogCache(context.cacheDir)
        } catch (_: Throwable) {
        }
        VpnStatus.addStateListener(this)
    }

    /** Starts OpenVPN. VPN permission must already be granted. Call on the main thread. */
    fun start(context: Context, config: String, name: String, username: String?, password: String?) {
        val app = context.applicationContext
        init(app)
        val parser = ConfigParser()
        parser.parseConfig(StringReader(config))
        val profile = parser.convertProfile()
        profile.mName = name
        profile.mProfileCreator = app.packageName
        val hasUser = !username.isNullOrEmpty()
        if (hasUser) profile.mUsername = username
        if (!password.isNullOrEmpty()) profile.mPassword = password
        if (profile.mAuthenticationType == VpnProfile.TYPE_KEYSTORE && profile.mAlias == null && hasUser) {
            profile.mAuthenticationType = VpnProfile.TYPE_USERPASS
        }
        profile.mAllowedAppsVpnAreDisallowed = false
        profile.mAllowedAppsVpn = hashSetOf(app.packageName)
        addCipherFallback(profile)
        val problem = profile.checkProfile(app)
        if (problem != de.blinkt.openvpn.R.string.no_error_found) {
            throw IllegalStateException(app.getString(problem))
        }
        active = true
        stopping = false
        sawProgress = false
        ProfileManager.setTemporaryProfile(app, profile)
        VPNLaunchHelper.startOpenVpn(profile, app)
    }

    fun isRunning(): Boolean = active || VpnStatus.isVPNActive()

    /** Stops OpenVPN if it runs. Safe to call any time. */
    fun stop(context: Context) {
        val app = context.applicationContext
        val wasActive = active || VpnStatus.isVPNActive()
        active = false
        if (!wasActive) return
        stopping = true
        try {
            ProfileManager.setConntectedVpnProfileDisconnected(app)
        } catch (_: Throwable) {
        }
        val intent = Intent(app, OpenVPNService::class.java).setAction(OpenVPNService.START_SERVICE)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                try {
                    (binder as? OpenVPNService.LocalBinder)?.service?.stopVPN(false)
                } catch (_: Throwable) {
                }
                try {
                    app.unbindService(this)
                } catch (_: Throwable) {
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        try {
            app.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (_: Throwable) {
        }
    }

    override fun updateState(state: String?, logmessage: String?, localizedResId: Int, level: ConnectionStatus?, intent: Intent?) {
        main.post {
            lastState = state ?: ""
            when (level) {
                ConnectionStatus.LEVEL_CONNECTED -> {
                    if (active) callback?.onConnected()
                }
                ConnectionStatus.LEVEL_AUTH_FAILED -> {
                    if (active) {
                        active = false
                        callback?.onFailed("the server rejected the username or password")
                    }
                }
                ConnectionStatus.LEVEL_NOTCONNECTED -> {
                    if (active && sawProgress) {
                        active = false
                        callback?.onFailed(
                            if (logmessage.isNullOrBlank()) "the server closed the connection" else logmessage
                        )
                    } else if (stopping) {
                        stopping = false
                        callback?.onStopped()
                    }
                }
                null -> Unit
                else -> {
                    if (active) sawProgress = true
                }
            }
        }
    }

    override fun setConnectedVPN(uuid: String?) {}

    /**
     * OpenVPN 2.6+ ignores --cipher when negotiating, so older servers such as
     * VPN Gate (SoftEther) fail with "No usable data channel cipher". Accept the
     * file's cipher and fall back to it, as OpenVPN 2.4 did.
     */
    private fun addCipherFallback(profile: VpnProfile) {
        val cipher = profile.mCipher?.trim().orEmpty()
        if (cipher.isEmpty() || cipher.equals("none", true)) return
        var custom = profile.mCustomConfigOptions ?: ""
        val extra = StringBuilder()
        if (!hasOption(custom, "data-ciphers") && !hasOption(custom, "ncp-ciphers")) {
            val known = DEFAULT_DATA_CIPHERS.split(":").any { it.equals(cipher, true) }
            extra.append("data-ciphers ").append(if (known) DEFAULT_DATA_CIPHERS else "$DEFAULT_DATA_CIPHERS:$cipher").append('\n')
        }
        if (!hasOption(custom, "data-ciphers-fallback")) {
            extra.append("data-ciphers-fallback ").append(cipher).append('\n')
        }
        val up = cipher.uppercase(Locale.ROOT)
        val legacy = listOf("BF-", "CAST", "DES", "RC2", "SEED", "IDEA").any { up.startsWith(it) }
        if (legacy && !hasOption(custom, "providers")) {
            extra.append("providers legacy default\n")
        }
        if (extra.isEmpty()) return
        if (custom.isNotEmpty() && !custom.endsWith("\n")) custom += "\n"
        profile.mCustomConfigOptions = custom + extra
        profile.mUseCustomConfig = true
    }

    private fun hasOption(options: String, option: String): Boolean =
        Pattern.compile("(?m)^\\s*" + Pattern.quote(option) + "(\\s|$)").matcher(options).find()
}
