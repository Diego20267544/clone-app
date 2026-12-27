package com.onebitmonochrome.blacksbbox.network.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.onebitmonochrome.blacksbbox.network.adblock.AdBlockPreferences
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Clone App VPN. Only Clone App and the apps cloned inside it go through the tunnel,
 * because cloned apps run inside Clone App's own processes.
 *
 * Servers: Cloudflare WARP and imported WireGuard files use WireGuard;
 * free VPN Gate countries and imported .ovpn files use OpenVPN;
 * SOCKS5 / HTTP proxies use [ProxyVpnService].
 */
object CloneVpn : OpenVpnEngine.Callback {
    enum class Status { OFF, CONNECTING, ON, ERROR }
    private enum class Engine { NONE, WIREGUARD, OPENVPN, PROXY }

    private const val ATTEMPT_TIMEOUT_MS = 25_000L
    private const val MAX_FREE_ATTEMPTS = 5

    @Volatile
    var status: Status = Status.OFF
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** The server in use or being tried, e.g. "Japan · public-vpn-129". */
    @Volatile
    var serverLabel: String? = null
        private set

    /** e.g. "Trying server 2 of 5". */
    @Volatile
    var progress: String? = null
        private set

    private var engine = Engine.NONE
    private var backend: GoBackend? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var appContext: Context? = null

    private data class Attempt(val label: String, val config: String, val username: String?, val password: String?)

    private val attempts = ArrayDeque<Attempt>()
    private var attemptTotal = 0
    private var attemptNumber = 0
    private var session = 0
    private var timeout: Runnable? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = "cloneapp"
        override fun onStateChange(newState: Tunnel.State) {
            if (engine == Engine.WIREGUARD) {
                status = if (newState == Tunnel.State.UP) Status.ON else Status.OFF
                notifyListeners()
            }
        }
    }

    init {
        OpenVpnEngine.callback = this
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun notifyListeners() {
        try {
            VpnGeoLookup.onVpnStatus(status)
        } catch (_: Throwable) {
        }
        main.post { listeners.forEach { it() } }
    }

    @Synchronized
    private fun backend(context: Context): GoBackend =
        backend ?: GoBackend(context.applicationContext).also { backend = it }

    fun refresh(context: Context) {
        appContext = context.applicationContext
        executor.execute {
            try {
                if (status != Status.CONNECTING && status != Status.ERROR) {
                    val wgUp = try {
                        backend(context).getState(tunnel) == Tunnel.State.UP
                    } catch (_: Throwable) {
                        false
                    }
                    val ovpnUp = engine == Engine.OPENVPN && OpenVpnEngine.isRunning()
                    val proxyUp = ProxyVpnService.isRunning
                    if (proxyUp) engine = Engine.PROXY
                    status = if (wgUp || ovpnUp || proxyUp) Status.ON else Status.OFF
                }
            } catch (_: Throwable) {
            }
            notifyListeners()
        }
    }

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        val mySession = ++session
        status = Status.CONNECTING
        lastError = null
        progress = null
        serverLabel = null
        notifyListeners()
        executor.execute {
            try {
                // Android allows one VPN at a time, so turn off the ad blocker VPN first.
                try {
                    AdBlockPreferences.setEnabled(app, false)
                    AdBlockPreferences.stop(app)
                } catch (_: Throwable) {
                }
                stopEnginesBlocking(app)
                val choice = VpnChoice.current(app)
                when (choice.type) {
                    VpnChoice.Type.WARP -> {
                        serverLabel = "Cloudflare WARP"
                        val account = WarpAccount.getOrRegister(app)
                        wireGuardUp(app, buildWarpConfig(app, account))
                    }
                    VpnChoice.Type.IMPORTED -> {
                        val saved = VpnChoice.findImported(app, choice.importedId ?: "")
                            ?: throw IllegalStateException("That VPN file was removed. Choose another server.")
                        serverLabel = saved.name
                        if (saved.isProxy) {
                            proxyUp(app, saved)
                        } else if (saved.isWireGuard) {
                            wireGuardUp(app, buildImportedWireGuard(app, saved.config))
                        } else {
                            startOpenVpnAttempts(mySession, listOf(Attempt(saved.name, saved.config, saved.username, saved.password)))
                        }
                    }
                    VpnChoice.Type.FREE_COUNTRY -> {
                        val all = VpnGate.servers(app)
                        val list = all.filter { it.countryCode == choice.countryCode }
                            .sortedByDescending { it.score }
                            .take(MAX_FREE_ATTEMPTS)
                        if (list.isEmpty()) {
                            throw IllegalStateException("No free servers in ${choice.countryName} right now. Pick another country.")
                        }
                        startOpenVpnAttempts(mySession, list.map {
                            Attempt("${it.countryName} · ${it.host}", it.config(), "vpn", "vpn")
                        })
                    }
                }
            } catch (e: Throwable) {
                if (mySession == session) {
                    status = Status.ERROR
                    lastError = e.message ?: e.javaClass.simpleName
                    try {
                        backend(app).setState(tunnel, Tunnel.State.DOWN, null)
                    } catch (_: Throwable) {
                    }
                    engine = Engine.NONE
                }
            }
            notifyListeners()
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        session++
        main.post {
            attempts.clear()
            cancelTimeout()
        }
        executor.execute {
            stopEnginesBlocking(app)
            status = Status.OFF
            progress = null
            notifyListeners()
        }
    }

    // region Proxy

    private fun proxyUp(app: Context, saved: VpnChoice.Saved) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            throw IllegalStateException("Proxies need Android 10 or newer")
        }
        val proxy = ProxyProfile.fromSaved(saved)
            ?: throw IllegalStateException("This proxy could not be read. Delete it and add it again.")
        progress = "Testing proxy…"
        notifyListeners()
        val address = ProxyRelay.test(proxy)
        progress = null
        engine = Engine.PROXY
        ProxyVpnService.startBlocking(app, proxy, address, saved.name)
        status = Status.ON
    }

    /** The proxy tunnel was closed by Android or another VPN. */
    fun onProxyStopped(reason: String) {
        if (engine != Engine.PROXY) return
        engine = Engine.NONE
        if (status == Status.ON) {
            status = Status.ERROR
            lastError = reason
        }
        notifyListeners()
    }

    // endregion

    // region WireGuard

    private fun wireGuardUp(app: Context, config: Config) {
        engine = Engine.WIREGUARD
        backend(app).setState(tunnel, Tunnel.State.UP, config)
        status = Status.ON
    }

    private fun buildWarpConfig(context: Context, a: WarpAccount.Account): Config {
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

    /** Uses the imported file as is, except that only Clone App goes through it. */
    private fun buildImportedWireGuard(context: Context, original: String): Config {
        val out = StringBuilder()
        for (line in original.lines()) {
            val key = line.substringBefore("=").trim().lowercase()
            if (key == "includedapplications" || key == "excludedapplications") continue
            out.append(line).append('\n')
            if (line.trim().equals("[Interface]", ignoreCase = true)) {
                out.append("IncludedApplications = ").append(context.packageName).append('\n')
            }
        }
        return try {
            Config.parse(ByteArrayInputStream(out.toString().toByteArray()))
        } catch (e: Exception) {
            throw IllegalStateException("This WireGuard file could not be read (${e.message})")
        }
    }

    // endregion

    // region OpenVPN

    private fun startOpenVpnAttempts(mySession: Int, list: List<Attempt>) {
        engine = Engine.OPENVPN
        main.post {
            if (mySession != session) return@post
            attempts.clear()
            attempts.addAll(list)
            attemptTotal = list.size
            attemptNumber = 0
            nextAttempt()
        }
    }

    /** Main thread. */
    private fun nextAttempt() {
        val app = appContext ?: return
        cancelTimeout()
        val a = attempts.pollFirst()
        if (a == null) {
            status = Status.ERROR
            progress = null
            if (lastError.isNullOrBlank()) lastError = "No server answered"
            if (attemptTotal > 1) lastError = "None of the $attemptTotal servers answered. Try again or pick another country. (${lastError})"
            engine = Engine.NONE
            notifyListeners()
            return
        }
        attemptNumber++
        serverLabel = a.label
        progress = if (attemptTotal > 1) "Trying server $attemptNumber of $attemptTotal" else null
        status = Status.CONNECTING
        notifyListeners()
        try {
            OpenVpnEngine.start(app, a.config, a.label, a.username, a.password)
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            main.postDelayed({ nextAttempt() }, 300)
            return
        }
        val mySession = session
        val r = Runnable {
            if (mySession == session && status == Status.CONNECTING) {
                lastError = "server did not answer in time"
                OpenVpnEngine.stop(app)
                main.postDelayed({ if (mySession == session) nextAttempt() }, 1500)
            }
        }
        timeout = r
        main.postDelayed(r, ATTEMPT_TIMEOUT_MS)
    }

    private fun cancelTimeout() {
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
    }

    override fun onConnected() {
        if (engine != Engine.OPENVPN || status == Status.OFF) return
        cancelTimeout()
        attempts.clear()
        status = Status.ON
        progress = null
        lastError = null
        notifyListeners()
    }

    override fun onFailed(reason: String) {
        if (engine != Engine.OPENVPN || status == Status.OFF) return
        cancelTimeout()
        lastError = reason
        val app = appContext
        if (app != null) OpenVpnEngine.stop(app)
        if (status == Status.ON) {
            // A working connection dropped.
            status = Status.ERROR
            engine = Engine.NONE
            notifyListeners()
            return
        }
        val mySession = session
        main.postDelayed({ if (mySession == session) nextAttempt() }, 1500)
    }

    override fun onStopped() {
        // Status is set by disconnect() or by the next attempt.
    }

    // endregion

    private fun stopEnginesBlocking(app: Context) {
        if (ProxyVpnService.isRunning) {
            engine = Engine.NONE
            ProxyVpnService.stop(app)
            try {
                Thread.sleep(600)
            } catch (_: InterruptedException) {
            }
        }
        try {
            backend(app).setState(tunnel, Tunnel.State.DOWN, null)
        } catch (_: Throwable) {
        }
        if (OpenVpnEngine.isRunning()) {
            main.post { OpenVpnEngine.stop(app) }
            try {
                Thread.sleep(1200)
            } catch (_: InterruptedException) {
            }
        }
        engine = Engine.NONE
    }
}
