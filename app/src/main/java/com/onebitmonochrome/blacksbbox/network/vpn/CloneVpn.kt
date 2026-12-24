package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.onebitmonochrome.blacksbbox.network.adblock.AdBlockPreferences
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Clone App VPN. Only Clone App and the apps cloned inside it go through the tunnel,
 * because cloned apps run inside Clone App's own processes.
 */
object CloneVpn {
    enum class Status { OFF, CONNECTING, ON, ERROR }

    @Volatile
    var status: Status = Status.OFF
        private set

    @Volatile
    var lastError: String? = null
        private set

    private var backend: GoBackend? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val tunnel = object : Tunnel {
        override fun getName(): String = "cloneapp"
        override fun onStateChange(newState: Tunnel.State) {
            status = if (newState == Tunnel.State.UP) Status.ON else Status.OFF
            notifyListeners()
        }
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun notifyListeners() = main.post { listeners.forEach { it() } }

    @Synchronized
    private fun backend(context: Context): GoBackend =
        backend ?: GoBackend(context.applicationContext).also { backend = it }

    fun refresh(context: Context) {
        executor.execute {
            try {
                val up = backend(context).getState(tunnel) == Tunnel.State.UP
                if (status != Status.CONNECTING && status != Status.ERROR) {
                    status = if (up) Status.ON else Status.OFF
                }
            } catch (_: Throwable) {
            }
            notifyListeners()
        }
    }

    fun connect(context: Context) {
        val app = context.applicationContext
        status = Status.CONNECTING
        lastError = null
        notifyListeners()
        executor.execute {
            try {
                // Android allows one VPN at a time, so turn off the ad blocker VPN first.
                try {
                    AdBlockPreferences.setEnabled(app, false)
                    AdBlockPreferences.stop(app)
                } catch (_: Throwable) {
                }
                val account = WarpAccount.getOrRegister(app)
                backend(app).setState(tunnel, Tunnel.State.UP, buildConfig(app, account))
                status = Status.ON
            } catch (e: Throwable) {
                status = Status.ERROR
                lastError = e.message ?: e.javaClass.simpleName
                try {
                    backend(app).setState(tunnel, Tunnel.State.DOWN, null)
                } catch (_: Throwable) {
                }
            }
            notifyListeners()
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        executor.execute {
            try {
                backend(app).setState(tunnel, Tunnel.State.DOWN, null)
            } catch (_: Throwable) {
            }
            status = Status.OFF
            notifyListeners()
        }
    }

    private fun buildConfig(context: Context, a: WarpAccount.Account): Config {
        val text = """
            [Interface]
            PrivateKey = ${a.privateKey}
            Address = ${a.v4}/32, ${a.v6}/128
            DNS = 1.1.1.1, 1.0.0.1
            MTU = 1280
            IncludedApplications = ${context.packageName}

            [Peer]
            PublicKey = ${a.peerKey}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = ${a.endpointIp}:2408
            PersistentKeepalive = 25
        """.trimIndent()
        return Config.parse(ByteArrayInputStream(text.toByteArray()))
    }
}
