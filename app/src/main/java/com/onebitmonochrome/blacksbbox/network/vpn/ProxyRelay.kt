package com.onebitmonochrome.blacksbbox.network.vpn

import android.util.Base64
import android.util.Log
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Small SOCKS5 server on 127.0.0.1 that the tunnel engine talks to. Every connection is
 * passed on to the user's proxy (SOCKS5 with or without login, or HTTP CONNECT).
 *
 * Its sockets to the user's proxy are protected, so they go out on the phone's normal
 * network and not back into the tunnel. Only TCP is relayed; DNS is answered inside the
 * tunnel and the host names are resolved by the proxy, so DNS never leaks.
 */
class ProxyRelay(
    private val proxy: ProxyProfile,
    /** The proxy's IP, resolved before the tunnel started. */
    private val proxyAddress: InetAddress,
    private val protect: (Socket) -> Boolean
) {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "ProxyRelay").apply { isDaemon = true } }
    private var server: ServerSocket? = null
    @Volatile
    private var running = false

    val port: Int get() = server?.localPort ?: 0

    fun start(): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 128)
        server = s
        running = true
        pool.execute {
            while (running) {
                val client = try {
                    s.accept()
                } catch (e: IOException) {
                    break
                }
                pool.execute { handle(client) }
            }
        }
        return s.localPort
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: IOException) {
        }
        pool.shutdownNow()
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val cin = client.getInputStream()
            val cout = client.getOutputStream()

            // Greeting: VER NMETHODS METHODS...
            if (cin.readByte() != 5) throw IOException("not socks5")
            val n = cin.readByte()
            cin.readFully(n)
            cout.write(byteArrayOf(5, 0))
            cout.flush()

            // Request: VER CMD RSV ATYP DST.ADDR DST.PORT
            val head = cin.readFully(4)
            val cmd = head[1].toInt()
            val target = readAddress(cin, head[3].toInt())
            val port = cin.readPort()
            if (cmd != 1) {
                // Only CONNECT (TCP). UDP is not relayed.
                cout.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                cout.flush()
                return
            }

            val up = Socket()
            upstream = up
            protect(up)
            up.tcpNoDelay = true
            up.connect(InetSocketAddress(proxyAddress, proxy.port), 15_000)
            up.soTimeout = 20_000
            val uin = up.getInputStream()
            val uout = up.getOutputStream()
            val ok = when (proxy.type) {
                ProxyProfile.Type.SOCKS5 -> socksConnect(uin, uout, proxy, target, port)
                ProxyProfile.Type.HTTP -> httpConnect(uin, uout, proxy, target, port)
            }
            if (!ok) {
                cout.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                cout.flush()
                return
            }
            cout.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            cout.flush()

            client.soTimeout = 0
            up.soTimeout = 0
            val upRef = up
            pool.execute { pipe(uin, cout, client, upRef) }
            pipe(cin, uout, client, upRef)
        } catch (e: Throwable) {
            if (running) Log.d(TAG, "connection closed: ${e.message}")
            closeQuietly(client)
            upstream?.let { closeQuietly(it) }
        }
    }

    private fun pipe(input: InputStream, output: OutputStream, a: Socket, b: Socket) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                output.write(buf, 0, r)
                output.flush()
            }
        } catch (_: Throwable) {
        } finally {
            closeQuietly(a)
            closeQuietly(b)
        }
    }

    companion object {
        private const val TAG = "ProxyRelay"

        private fun closeQuietly(s: Socket) {
            try {
                s.close()
            } catch (_: Throwable) {
            }
        }

        private fun InputStream.readByte(): Int {
            val b = read()
            if (b < 0) throw EOFException()
            return b
        }

        private fun InputStream.readFully(n: Int): ByteArray {
            val out = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = read(out, off, n - off)
                if (r < 0) throw EOFException()
                off += r
            }
            return out
        }

        private fun InputStream.readPort(): Int {
            val p = readFully(2)
            return ((p[0].toInt() and 0xff) shl 8) or (p[1].toInt() and 0xff)
        }

        /** Returns a host name or a literal IP. */
        private fun readAddress(input: InputStream, atyp: Int): String = when (atyp) {
            1 -> InetAddress.getByAddress(input.readFully(4)).hostAddress ?: ""
            3 -> String(input.readFully(input.readByte()), Charsets.US_ASCII)
            4 -> InetAddress.getByAddress(input.readFully(16)).hostAddress ?: ""
            else -> throw IOException("bad address type $atyp")
        }

        private fun writeAddress(out: java.io.ByteArrayOutputStream, host: String, port: Int) {
            val literal = literalIp(host)
            when {
                literal is Inet4Address -> {
                    out.write(1); out.write(literal.address)
                }
                literal != null -> {
                    out.write(4); out.write(literal.address)
                }
                else -> {
                    val b = host.toByteArray(Charsets.US_ASCII)
                    out.write(3); out.write(b.size); out.write(b)
                }
            }
            out.write((port shr 8) and 0xff)
            out.write(port and 0xff)
        }

        /** Parses a literal IPv4/IPv6 address without doing any DNS lookup. */
        private fun literalIp(host: String): InetAddress? {
            val isV4 = host.split('.').let { p -> p.size == 4 && p.all { it.toIntOrNull() in 0..255 } }
            val isV6 = host.contains(':') && host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            return if (isV4 || isV6) try {
                InetAddress.getByName(host)
            } catch (_: Exception) {
                null
            } else null
        }

        /** SOCKS5 handshake with the user's proxy. Throws with a readable message on login errors. */
        fun socksConnect(uin: InputStream, uout: OutputStream, p: ProxyProfile, host: String, port: Int): Boolean {
            if (p.hasLogin) uout.write(byteArrayOf(5, 2, 0, 2)) else uout.write(byteArrayOf(5, 1, 0))
            uout.flush()
            val sel = uin.readFully(2)
            if (sel[0].toInt() != 5) throw IOException("this is not a SOCKS5 proxy (try HTTP)")
            when (sel[1].toInt() and 0xff) {
                0 -> Unit
                2 -> {
                    val u = p.username.toByteArray(Charsets.UTF_8)
                    val pw = p.password.toByteArray(Charsets.UTF_8)
                    val auth = java.io.ByteArrayOutputStream()
                    auth.write(1); auth.write(u.size); auth.write(u); auth.write(pw.size); auth.write(pw)
                    uout.write(auth.toByteArray())
                    uout.flush()
                    val r = uin.readFully(2)
                    if (r[1].toInt() != 0) throw IOException("the proxy refused the username or password")
                }
                0xff -> throw IOException(if (p.hasLogin) "the proxy refused the login method" else "the proxy needs a username and password")
                else -> throw IOException("unsupported proxy login method")
            }
            val req = java.io.ByteArrayOutputStream()
            req.write(byteArrayOf(5, 1, 0))
            writeAddress(req, host, port)
            uout.write(req.toByteArray())
            uout.flush()
            val rep = uin.readFully(4)
            val code = rep[1].toInt()
            // Skip the bound address in the reply.
            when (rep[3].toInt()) {
                1 -> uin.readFully(4)
                3 -> uin.readFully(uin.readByte())
                4 -> uin.readFully(16)
            }
            uin.readFully(2)
            return code == 0
        }

        /** HTTP CONNECT with the user's proxy. */
        fun httpConnect(uin: InputStream, uout: OutputStream, p: ProxyProfile, host: String, port: Int): Boolean {
            val target = if (host.contains(':')) "[$host]:$port" else "$host:$port"
            val sb = StringBuilder()
            sb.append("CONNECT ").append(target).append(" HTTP/1.1\r\n")
            sb.append("Host: ").append(target).append("\r\n")
            if (p.hasLogin) {
                val token = Base64.encodeToString("${p.username}:${p.password}".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                sb.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
            }
            sb.append("Proxy-Connection: keep-alive\r\n\r\n")
            uout.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            uout.flush()
            // Read the response headers byte by byte so no tunnel data is swallowed.
            val headers = StringBuilder()
            while (!headers.endsWith("\r\n\r\n")) {
                headers.append(uin.readByte().toChar())
                if (headers.length > 16 * 1024) throw IOException("bad answer from the HTTP proxy")
            }
            val status = headers.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            if (status == 407) throw IOException("the proxy refused the username or password")
            if (status == 0) throw IOException("this is not an HTTP proxy (try SOCKS5)")
            return status in 200..299
        }

        /**
         * Checks the proxy works before the tunnel starts, and returns its IP.
         * Runs on the phone's normal network.
         */
        fun test(p: ProxyProfile): InetAddress {
            val addr = try {
                InetAddress.getAllByName(p.host).let { all -> all.firstOrNull { it is Inet4Address } ?: all.first() }
            } catch (e: Exception) {
                throw IOException("proxy address ${p.host} was not found")
            }
            val s = Socket()
            try {
                try {
                    s.connect(InetSocketAddress(addr, p.port), 12_000)
                } catch (e: Exception) {
                    throw IOException("the proxy ${p.address()} did not answer (it may be offline)")
                }
                s.soTimeout = 15_000
                val ok = try {
                    when (p.type) {
                        ProxyProfile.Type.SOCKS5 -> socksConnect(s.getInputStream(), s.getOutputStream(), p, "www.cloudflare.com", 443)
                        ProxyProfile.Type.HTTP -> httpConnect(s.getInputStream(), s.getOutputStream(), p, "www.cloudflare.com", 443)
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    throw IOException("the proxy did not answer in time")
                } catch (e: EOFException) {
                    throw IOException(
                        if (p.type == ProxyProfile.Type.SOCKS5) "the proxy closed the connection (is it really SOCKS5? try HTTP)"
                        else "the proxy closed the connection (is it really HTTP? try SOCKS5)"
                    )
                }
                if (!ok) throw IOException("the proxy is up but would not open websites")
            } finally {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
            return addr
        }
    }
}
