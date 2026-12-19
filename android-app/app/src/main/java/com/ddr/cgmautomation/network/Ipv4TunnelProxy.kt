package com.ddr.cgmautomation.network

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local loopback HTTP/CONNECT proxy that forces IPv4 resolution first for upstream hosts,
 * bypassing broken dual-stack IPv6 routes that trigger net::ERR_CONNECTION_ABORTED in WebView.
 * TLS remains strictly end-to-end between WebView and the remote server.
 */
object Ipv4TunnelProxy {
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    private val lock = Any()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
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
        if (colonIdx <= 0) return authority to 443
        val host = authority.substring(0, colonIdx).trim('[', ']')
        val port = authority.substring(colonIdx + 1).toIntOrNull() ?: 443
        return host to port
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            activeSockets.add(client)
            val accepted = runCatching {
                relayExecutor.execute { handleClient(client) }
            }
            if (accepted.isFailure) {
                activeSockets.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 30_000
            val clientIn = BufferedInputStream(client.getInputStream())
            val clientOut = BufferedOutputStream(client.getOutputStream())
            val headerBytes = readHeaderBlock(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()

            val connectTarget = parseConnectTarget(requestLine)
            if (connectTarget != null) {
                val (host, port) = connectTarget
                val addr = resolvePreferIpv4(host)
                if (addr.isLoopbackAddress && port == boundPort) {
                    return
                }
                val up = Socket()
                upstream = up
                activeSockets.add(up)
                up.connect(InetSocketAddress(addr, port), 10_000)
                client.soTimeout = 120_000
                up.soTimeout = 120_000

                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()

                pumpBidirectional(client, clientIn, clientOut, up, up.getInputStream(), up.getOutputStream())
            } else {
                val parts = requestLine.split(Regex("\\s+"))
                if (parts.size < 3) return
                val method = parts[0]
                val uri = URI(parts[1])
                val host = uri.host ?: return
                val port = if (uri.port > 0) uri.port else 80
                val path = (uri.rawPath ?: "/").ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")

                val addr = resolvePreferIpv4(host)
                if (addr.isLoopbackAddress && port == boundPort) {
                    return
                }
                val up = Socket()
                upstream = up
                activeSockets.add(up)
                up.connect(InetSocketAddress(addr, port), 10_000)
                client.soTimeout = 120_000
                up.soTimeout = 120_000

                val upOut = BufferedOutputStream(up.getOutputStream())
                val rewritten = buildString {
                    append("$method $path ${parts[2]}\r\n")
                    for (i in 1 until lines.size) {
                        val line = lines[i]
                        if (line.isBlank()) break
                        if (line.startsWith("Proxy-Connection:", ignoreCase = true)) continue
                        append(line).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                upOut.write(rewritten.toByteArray(Charsets.ISO_8859_1))
                upOut.flush()

                pumpBidirectional(client, clientIn, clientOut, up, up.getInputStream(), upOut)
            }
        } catch (_: Throwable) {
        } finally {
            upstream?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
            activeSockets.remove(client)
            runCatching { client.close() }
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
        return baos.toByteArray()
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
        }.getOrNull()

        if (reverseFuture == null) {
            return
        }

        try {
            pipe(upIn, clientOut)
            runCatching { if (!client.isClosed) client.shutdownOutput() }
        } finally {
            // Wait briefly for half-closed reverse stream to drain, then close sockets so threads never leak.
            runCatching { reverseFuture.get(1500L, TimeUnit.MILLISECONDS) }
            runCatching { up.close() }
            runCatching { client.close() }
            reverseFuture.cancel(true)
        }
    }

    private fun pipe(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16_384)
        try {
            while (true) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { dst.flush() }
        }
    }
}
