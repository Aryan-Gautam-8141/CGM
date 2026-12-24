package com.ddr.cgmautomation.network

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local loopback HTTPS CONNECT proxy that forces IPv4 resolution first for upstream hosts,
 * bypassing broken dual-stack IPv6 routes that trigger net::ERR_CONNECTION_ABORTED in WebView.
 * Strictly allows only CONNECT tunnels to port 443 on public IP addresses (TLS stays end-to-end).
 */
object Ipv4TunnelProxy {
    // Max 20 concurrent client+upstream tunnels so relayExecutor (48 threads) never starves reverseFuture.
    private const val MAX_ACTIVE_TUNNELS = 20

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    @Volatile
    internal var testAllowedLoopbackPort: Int? = null

    private val lock = Any()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeTunnels = AtomicInteger(0)
    private val threadSeq = AtomicInteger(1)

    private fun daemonFactory(prefix: String): ThreadFactory = ThreadFactory { r ->
        Thread(r, "$prefix-${threadSeq.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private var acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("cgm-proxy-accept"))

    private val relayExecutor = ThreadPoolExecutor(
        2,
        48,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        daemonFactory("cgm-proxy-relay")
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun ensureStarted(): Int {
        synchronized(lock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed && boundPort > 0) {
                return boundPort
            }
            if (acceptExecutor.isShutdown) {
                acceptExecutor = Executors.newSingleThreadExecutor(daemonFactory("cgm-proxy-accept"))
            }
            val ss = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
            serverSocket = ss
            boundPort = ss.localPort
            acceptExecutor.execute { acceptLoop(ss) }
            return boundPort
        }
    }

    fun getPort(): Int = boundPort

    fun stop() {
        synchronized(lock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            boundPort = -1
            for (s in activeSockets) {
                runCatching { s.close() }
            }
            activeSockets.clear()
        }
    }

    fun resolvePreferIpv4(host: String): InetAddress {
        val all = InetAddress.getAllByName(host)
        return all.firstOrNull { it is Inet4Address } ?: all.first()
    }

    internal fun parseConnectTarget(requestLine: String): Pair<String, Int>? {
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) return null
        val authority = parts[1]
        val colonIdx = authority.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx == authority.lastIndex) return null
        val host = authority.substring(0, colonIdx).trim('[', ']')
        if (host.isEmpty() || host.length > 253 || host.any { it.isWhitespace() || it.code < 33 || it.code > 126 }) {
            return null
        }
        val port = authority.substring(colonIdx + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return host to port
    }

    internal fun isAllowedUpstream(addr: InetAddress, port: Int, allowLoopbackPort: Int? = testAllowedLoopbackPort): Boolean {
        if (allowLoopbackPort != null && addr.isLoopbackAddress && port == allowLoopbackPort) {
            return true
        }
        if (port != 443) return false
        if (addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        if (addr is Inet4Address) {
            return isPublicIpv4(addr.address)
        }
        if (addr is Inet6Address) {
            val bytes = addr.address
            val b0 = bytes[0].toInt() and 0xFF
            // Block IPv6 Unique Local Addresses (fc00::/7)
            if ((b0 and 0xFE) == 0xFC) return false
            // Block IPv4-mapped IPv6 addresses (::ffff:a.b.c.d) unless the embedded IPv4 is public.
            val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() &&
                bytes[11] == 0xFF.toByte()
            if (isIpv4Mapped) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
        }
        return true
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // Block 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16,
        // 172.16.0.0/12, 192.168.0.0/16, 198.18.0.0/15, multicast/reserved >= 224.0.0.0
        if (b0 == 0 || b0 == 10 || b0 == 127) return false
        if (b0 == 100 && b1 in 64..127) return false
        if (b0 == 169 && b1 == 254) return false
        if (b0 == 172 && b1 in 16..31) return false
        if (b0 == 192 && b1 == 168) return false
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false
        if (b0 >= 224) return false
        return true
    }

    private fun tryAcquireTunnelSlot(): Boolean {
        while (true) {
            val cur = activeTunnels.get()
            if (cur >= MAX_ACTIVE_TUNNELS) return false
            if (activeTunnels.compareAndSet(cur, cur + 1)) return true
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        try {
            while (!ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    if (ss.isClosed) break
                    runCatching { Thread.sleep(25L) }
                    continue
                }
                if (!tryAcquireTunnelSlot()) {
                    runCatching { client.close() }
                    continue
                }
                activeSockets.add(client)
                val accepted = runCatching {
                    relayExecutor.execute { handleClient(client) }
                }
                if (accepted.isFailure) {
                    activeSockets.remove(client)
                    activeTunnels.decrementAndGet()
                    runCatching { client.close() }
                }
            }
        } finally {
            synchronized(lock) {
                if (serverSocket === ss) {
                    serverSocket = null
                    boundPort = -1
                }
            }
            runCatching { ss.close() }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        var established = false
        var clientOutRef: OutputStream? = null
        try {
            client.soTimeout = 30_000
            val clientIn = BufferedInputStream(client.getInputStream())
            val clientOut = BufferedOutputStream(client.getOutputStream())
            clientOutRef = clientOut
            val headerBytes = readHeaderBlock(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val requestLine = headerText.substringBefore("\r\n")

            if (!requestLine.startsWith("CONNECT ", ignoreCase = true)) {
                sendSimpleResponse(clientOut, "405 Method Not Allowed")
                return
            }

            val connectTarget = parseConnectTarget(requestLine)
            if (connectTarget == null) {
                sendSimpleResponse(clientOut, "400 Bad Request")
                return
            }

            val (host, port) = connectTarget
            val addr = resolvePreferIpv4(host)
            if ((addr.isLoopbackAddress && port == boundPort) || !isAllowedUpstream(addr, port)) {
                sendSimpleResponse(clientOut, "403 Forbidden")
                return
            }
            if (serverSocket == null) {
                sendSimpleResponse(clientOut, "503 Service Unavailable")
                return
            }

            val up = Socket()
            upstream = up
            activeSockets.add(up)
            up.connect(InetSocketAddress(addr, port), 10_000)
            client.soTimeout = 120_000
            up.soTimeout = 120_000

            sendSimpleResponse(clientOut, "200 Connection Established")
            established = true
            pumpBidirectional(client, clientIn, clientOut, up, up.getInputStream(), up.getOutputStream())
        } catch (_: Throwable) {
            if (!established) {
                clientOutRef?.let { sendSimpleResponse(it, "502 Bad Gateway") }
            }
        } finally {
            upstream?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
            activeSockets.remove(client)
            activeTunnels.decrementAndGet()
            runCatching { client.close() }
        }
    }

    private fun sendSimpleResponse(out: OutputStream, status: String) {
        val raw = if (status.startsWith("200")) {
            "HTTP/1.1 $status\r\n\r\n"
        } else {
            "HTTP/1.1 $status\r\nConnection: close\r\n\r\n"
        }
        runCatching {
            out.write(raw.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream(512)
        var state = 0
        while (baos.size() < 32_768) {
            val b = input.read()
            if (b < 0) return if (baos.size() == 0) null else baos.toByteArray()
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return baos.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return null
    }

    private fun pumpBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        up: Socket,
        upIn: InputStream,
        upOut: OutputStream
    ) {
        val reverseFuture = runCatching {
            relayExecutor.submit {
                try {
                    pipe(clientIn, upOut)
                    runCatching { if (!up.isClosed) up.shutdownOutput() }
                } catch (_: Throwable) {
                    runCatching { up.close() }
                    runCatching { client.close() }
                }
            }
        }.getOrNull() ?: return

        try {
            pipe(upIn, clientOut)
            runCatching { if (!client.isClosed) client.shutdownOutput() }
        } catch (_: Throwable) {
            runCatching { up.close() }
            runCatching { client.close() }
        } finally {
            runCatching { reverseFuture.get(250L, TimeUnit.MILLISECONDS) }
            runCatching { up.close() }
            runCatching { client.close() }
            reverseFuture.cancel(true)
        }
    }

    private fun pipe(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16_384)
        while (true) {
            val n = src.read(buf)
            if (n <= 0) break
            dst.write(buf, 0, n)
            dst.flush()
        }
        runCatching { dst.flush() }
    }
}
