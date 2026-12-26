package com.onebitmonochrome.blacksbbox.network.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.onebitmonochrome.blacksbbox.view.vpn.VpnActivity
import hev.htproxy.TProxyService
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Proxy mode of the Clone App VPN: a tunnel for Clone App and its clones only, whose
 * traffic is sent to the user's SOCKS5 or HTTP proxy, so every clone shows the proxy's IP.
 *
 * Uses hev-socks5-tunnel (MIT) to turn the tunnel's packets into proxy connections.
 */
class ProxyVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null
    private var relay: ProxyRelay? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val req = pending
                pending = null
                if (req == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, notification(req.label))
                try {
                    startTunnel(req)
                    instance = this
                    req.result = null
                } catch (e: Throwable) {
                    Log.e(TAG, "proxy tunnel failed", e)
                    stopTunnel()
                    stopForegroundCompat()
                    stopSelf()
                    req.result = e.message ?: e.javaClass.simpleName
                }
                req.done.countDown()
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(req: Request) {
        stopTunnel()
        val r = ProxyRelay(req.proxy, req.address) { s -> protect(s) }
        val port = r.start()
        relay = r

        val builder = Builder()
            .setSession(req.label)
            .setMtu(MTU)
            .addAddress(TUN_V4, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(DNS_V4)
            .addAllowedApplication(packageName)
        try {
            // Also take IPv6, so nothing goes around the proxy.
            builder.addAddress(TUN_V6, 128)
            builder.addRoute("::", 0)
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        val fd = builder.establish() ?: throw IllegalStateException("VPN permission was not allowed")
        tun = fd

        val conf = File(cacheDir, "proxy-tunnel.yml")
        conf.writeText(
            """
            tunnel:
              mtu: $MTU
              ipv4: $TUN_V4
              ipv6: '$TUN_V6'
            socks5:
              port: $port
              address: 127.0.0.1
              udp: 'tcp'
            mapdns:
              address: $DNS_V4
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              task-stack-size: 81920
              connect-timeout: 15000
              log-level: warn
            """.trimIndent() + "\n"
        )
        if (!TProxyService.TProxyStartService(conf.absolutePath, fd.fd)) {
            throw IllegalStateException("the proxy tunnel could not start")
        }
    }

    private fun stopTunnel() {
        try {
            TProxyService.TProxyStopService()
        } catch (_: Throwable) {
        }
        relay?.stop()
        relay = null
        try {
            tun?.close()
        } catch (_: Throwable) {
        }
        tun = null
        if (instance === this) instance = null
    }

    override fun onRevoke() {
        // Another VPN took over, or the user turned it off in Android settings.
        stopTunnel()
        stopForegroundCompat()
        stopSelf()
        CloneVpn.onProxyStopped("Another VPN was turned on, or Android turned this one off")
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }

    private fun notification(label: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Clone App proxy", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, VpnActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setContentTitle("Clone App proxy is on")
            .setContentText(label)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    class Request(val proxy: ProxyProfile, val address: InetAddress, val label: String) {
        val done = CountDownLatch(1)
        @Volatile
        var result: String? = "the proxy tunnel did not start"
    }

    companion object {
        private const val TAG = "ProxyVpnService"
        private const val ACTION_START = "com.diego.cloneapp.PROXY_START"
        private const val ACTION_STOP = "com.diego.cloneapp.PROXY_STOP"
        private const val CHANNEL = "clone_proxy"
        private const val NOTIFICATION_ID = 4301
        private const val MTU = 8500
        private const val TUN_V4 = "198.18.0.1"
        private const val TUN_V6 = "fc00::1"
        private const val DNS_V4 = "198.18.0.2"

        @Volatile
        private var pending: Request? = null

        @Volatile
        private var instance: ProxyVpnService? = null

        val isRunning: Boolean get() = instance != null

        /** Starts the proxy tunnel and waits until it is up. Throws with a readable message. */
        fun startBlocking(context: Context, proxy: ProxyProfile, address: InetAddress, label: String) {
            val req = Request(proxy, address, label)
            pending = req
            val intent = Intent(context, ProxyVpnService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
            if (!req.done.await(20, TimeUnit.SECONDS)) throw IllegalStateException("the proxy tunnel did not start in time")
            req.result?.let { throw IllegalStateException(it) }
        }

        fun stop(context: Context) {
            if (instance == null) return
            try {
                context.startService(Intent(context, ProxyVpnService::class.java).setAction(ACTION_STOP))
            } catch (_: Throwable) {
                instance?.stopTunnel()
            }
        }
    }
}
