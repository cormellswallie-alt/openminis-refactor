package com.openminis.app.capture

import android.content.Context
import android.os.Build
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Local transparent HTTP/HTTPS MITM proxy server.
 *
 * Accepts TCP connections redirected by [IptablesRedirector] (or explicit HTTP
 * `CONNECT`/proxy requests), recovers the original destination via
 * [CaptureSocketBridge.getOriginalDestination] and TLS SNI via [TlsSniParser],
 * decrypts HTTPS using [MitmCaManager] dynamic leaf certificates, and relays
 * HTTP/1.1 (or raw TCP/TLS fallback) exchanges while emitting [CapturedHttpFlow].
 */
class MitmProxyServer(
    private val context: Context?,
    private val caManager: MitmCaManager = MitmCaManager,
    private val onFlow: (CapturedHttpFlow) -> Unit,
) {

    private val running = AtomicBoolean(false)
    private val flowIdGen = AtomicLong(0L)
    private val threadSeq = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    val listenPort: Int
        get() = serverSocket?.localPort ?: 0

    fun start(requestedPort: Int = 0): Int {
        if (running.get()) return listenPort

        val bound = ServerSocket(requestedPort, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = bound
        running.set(true)

        val pool = Executors.newCachedThreadPool(
            ThreadFactory { r ->
                Thread(r, "openminis-mitm-worker-${threadSeq.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
        )
        executor = pool

        val acceptor = Thread({ acceptLoop(bound, pool) }, "openminis-mitm-accept").apply {
            isDaemon = true
        }
        acceptThread = acceptor
        acceptor.start()

        return bound.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor?.shutdownNow() }
        executor = null
        acceptThread = null
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (running.get() && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            if (!running.get()) {
                runCatching { client.close() }
                break
            }
            runCatching {
                pool.execute { handleClient(client) }
            }.onFailure {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(clientSocket: Socket) {
        try {
            clientSocket.soTimeout = SOCKET_TIMEOUT_MS
            clientSocket.tcpNoDelay = true

            val origDst = CaptureSocketBridge.getOriginalDestination(clientSocket)
            val (uid, pkgName) = SocketUidResolver.resolveUidAndPackage(
                context = context,
                localPort = clientSocket.port,
                protocol = "TCP",
            )

            val pbIn = PushbackInputStream(BufferedInputStream(clientSocket.getInputStream(), 8192), PUSHBACK_BUFFER_SIZE)
            val peekBuf = ByteArray(2048)
            val peekLen = pbIn.read(peekBuf)
            if (peekLen <= 0) return
            pbIn.unread(peekBuf, 0, peekLen)

            if (TlsSniParser.looksLikeTlsClientHello(peekBuf, peekLen)) {
                val sni = TlsSniParser.extractSni(peekBuf, peekLen)
                val targetHost = sni ?: origDst?.first
                val targetPort = origDst?.second ?: 443
                if (targetHost.isNullOrBlank()) return
                val connectHost = origDst?.first ?: targetHost
                handleTlsMitm(
                    clientSocket = clientSocket,
                    clientPbIn = pbIn,
                    connectHost = connectHost,
                    sniHost = targetHost,
                    targetPort = targetPort,
                    uid = uid,
                    packageName = pkgName,
                )
            } else if (looksLikeHttpMethod(peekBuf, peekLen)) {
                handlePlainHttpOrConnect(
                    clientSocket = clientSocket,
                    clientPbIn = pbIn,
                    origDst = origDst,
                    uid = uid,
                    packageName = pkgName,
                )
            } else if (origDst != null) {
                handleRawTcpRelay(
                    clientIn = pbIn,
                    clientOut = clientSocket.getOutputStream(),
                    connectHost = origDst.first,
                    targetPort = origDst.second,
                    scheme = "tcp",
                    method = "TCP",
                    uid = uid,
                    packageName = pkgName,
                )
            }
        } catch (_: Throwable) {
            // Connection reset / TLS client cert / EOF — normal in transparent proxy operation.
        } finally {
            runCatching { clientSocket.close() }
        }
    }

    private fun handleTlsMitm(
        clientSocket: Socket,
        clientPbIn: PushbackInputStream,
        connectHost: String,
        sniHost: String,
        targetPort: Int,
        uid: Int,
        packageName: String,
    ) {
        val startMs = System.currentTimeMillis()
        var sslClient: SSLSocket? = null
        var upstreamSsl: SSLSocket? = null

        try {
            val leafContext = caManager.getOrCreateLeafSslContext(sniHost)
            val prefixedSocket = PrefixedInputSocket(clientSocket, clientPbIn)
            sslClient = leafContext.socketFactory.createSocket(
                prefixedSocket,
                sniHost,
                targetPort,
                true,
            ) as SSLSocket
            sslClient.useClientMode = false
            sslClient.soTimeout = SOCKET_TIMEOUT_MS
            applyHttp11Alpn(sslClient)
            sslClient.startHandshake()

            upstreamSsl = openUpstreamTlsSocket(connectHost, sniHost, targetPort)

            val decIn = PushbackInputStream(BufferedInputStream(sslClient.inputStream, 8192), PUSHBACK_BUFFER_SIZE)
            val decOut = sslClient.outputStream
            val upIn = BufferedInputStream(upstreamSsl.inputStream, 8192)
            val upOut = upstreamSsl.outputStream

            val peek = ByteArray(16)
            val n = decIn.read(peek)
            if (n <= 0) return
            decIn.unread(peek, 0, n)

            if (looksLikeHttpMethod(peek, n)) {
                proxyHttpLoop(
                    clientIn = decIn,
                    clientOut = decOut,
                    upstreamIn = upIn,
                    upstreamOut = upOut,
                    scheme = "https",
                    defaultHost = sniHost,
                    defaultPort = targetPort,
                    uid = uid,
                    packageName = packageName,
                )
            } else {
                val (reqBytes, respBytes) = relayBidirectional(decIn, decOut, upIn, upOut)
                val duration = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                emitFlow(
                    CapturedHttpFlow(
                        id = flowIdGen.incrementAndGet(),
                        timestampMs = startMs,
                        scheme = "tls",
                        method = "TLS",
                        host = sniHost,
                        port = targetPort,
                        path = "/",
                        url = "tls://$sniHost:$targetPort",
                        statusCode = 0,
                        statusReason = "TUNNEL",
                        durationMs = duration,
                        requestHeaders = emptyMap(),
                        requestBodyPreview = "",
                        responseHeaders = emptyMap(),
                        responseBodyPreview = "",
                        requestBytes = reqBytes,
                        responseBytes = respBytes,
                        uid = uid,
                        packageName = packageName,
                        contentType = "application/octet-stream",
                    ),
                )
            }
        } catch (e: Throwable) {
            val duration = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            emitFlow(
                CapturedHttpFlow(
                    id = flowIdGen.incrementAndGet(),
                    timestampMs = startMs,
                    scheme = "https",
                    method = "TLS",
                    host = sniHost,
                    port = targetPort,
                    path = "/",
                    url = "https://$sniHost:$targetPort/",
                    statusCode = 0,
                    statusReason = "TLS_ERROR",
                    durationMs = duration,
                    requestHeaders = emptyMap(),
                    requestBodyPreview = "",
                    responseHeaders = emptyMap(),
                    responseBodyPreview = "",
                    requestBytes = 0,
                    responseBytes = 0,
                    uid = uid,
                    packageName = packageName,
                    error = "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(300),
                ),
            )
        } finally {
            runCatching { upstreamSsl?.close() }
            runCatching { sslClient?.close() }
        }
    }

    private fun handlePlainHttpOrConnect(
        clientSocket: Socket,
        clientPbIn: PushbackInputStream,
        origDst: Pair<String, Int>?,
        uid: Int,
        packageName: String,
    ) {
        val clientOut = clientSocket.outputStream

        // Peek first line without losing bytes if it's regular HTTP; handle explicit CONNECT cleanly.
        val firstReq = readHttpMessageHeaders(clientPbIn) ?: return
        val startParts = parseHttpStartLine(firstReq.startLine) ?: return
        val (method, rawTarget, httpVersion) = startParts

        if (method.equals("CONNECT", ignoreCase = true)) {
            val targetPair = CaptureSocketBridge.parseHostPort(rawTarget)
                ?: (rawTarget.trim() to 443)
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            clientOut.flush()

            val nextPeek = ByteArray(2048)
            val nextLen = clientPbIn.read(nextPeek)
            if (nextLen <= 0) return
            clientPbIn.unread(nextPeek, 0, nextLen)

            if (TlsSniParser.looksLikeTlsClientHello(nextPeek, nextLen)) {
                val sni = TlsSniParser.extractSni(nextPeek, nextLen) ?: targetPair.first
                handleTlsMitm(
                    clientSocket = clientSocket,
                    clientPbIn = clientPbIn,
                    connectHost = targetPair.first,
                    sniHost = sni,
                    targetPort = targetPair.second,
                    uid = uid,
                    packageName = packageName,
                )
            } else {
                handleRawTcpRelay(
                    clientIn = clientPbIn,
                    clientOut = clientOut,
                    connectHost = targetPair.first,
                    targetPort = targetPair.second,
                    scheme = "tcp",
                    method = "CONNECT",
                    uid = uid,
                    packageName = packageName,
                )
            }
            return
        }

        // Resolve upstream host/port from SO_ORIGINAL_DST or Host header or absolute-form URI.
        val (targetHost, targetPort) = resolvePlainHttpTarget(origDst, rawTarget, firstReq.headers)
            ?: return

        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
            upstream.soTimeout = SOCKET_TIMEOUT_MS
            upstream.tcpNoDelay = true

            val upIn = BufferedInputStream(upstream.inputStream, 8192)
            val upOut = upstream.outputStream

            val keepAlive = proxySingleHttpExchange(
                firstHeaderBlock = firstReq,
                parsedStart = Triple(method, rawTarget, httpVersion),
                clientIn = clientPbIn,
                clientOut = clientOut,
                upstreamIn = upIn,
                upstreamOut = upOut,
                scheme = "http",
                defaultHost = targetHost,
                defaultPort = targetPort,
                uid = uid,
                packageName = packageName,
            )

            if (keepAlive) {
                proxyHttpLoop(
                    clientIn = clientPbIn,
                    clientOut = clientOut,
                    upstreamIn = upIn,
                    upstreamOut = upOut,
                    scheme = "http",
                    defaultHost = targetHost,
                    defaultPort = targetPort,
                    uid = uid,
                    packageName = packageName,
                )
            }
        } finally {
            runCatching { upstream.close() }
        }
    }

    private fun handleRawTcpRelay(
        clientIn: InputStream,
        clientOut: OutputStream,
        connectHost: String,
        targetPort: Int,
        scheme: String,
        method: String,
        uid: Int,
        packageName: String,
    ) {
        val startMs = System.currentTimeMillis()
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(connectHost, targetPort), CONNECT_TIMEOUT_MS)
            upstream.soTimeout = SOCKET_TIMEOUT_MS
            upstream.tcpNoDelay = true
            val (reqBytes, respBytes) = relayBidirectional(
                clientIn,
                clientOut,
                upstream.inputStream,
                upstream.outputStream,
            )
            emitFlow(
                CapturedHttpFlow(
                    id = flowIdGen.incrementAndGet(),
                    timestampMs = startMs,
                    scheme = scheme,
                    method = method,
                    host = connectHost,
                    port = targetPort,
                    path = "/",
                    url = "$scheme://$connectHost:$targetPort",
                    statusCode = 0,
                    statusReason = "TUNNEL",
                    durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                    requestHeaders = emptyMap(),
                    requestBodyPreview = "",
                    responseHeaders = emptyMap(),
                    responseBodyPreview = "",
                    requestBytes = reqBytes,
                    responseBytes = respBytes,
                    uid = uid,
                    packageName = packageName,
                ),
            )
        } finally {
            runCatching { upstream.close() }
        }
    }

    private fun proxyHttpLoop(
        clientIn: InputStream,
        clientOut: OutputStream,
        upstreamIn: InputStream,
        upstreamOut: OutputStream,
        scheme: String,
        defaultHost: String,
        defaultPort: Int,
        uid: Int,
        packageName: String,
    ) {
        var exchangeCount = 0
        while (running.get() && exchangeCount < MAX_EXCHANGES_PER_CONN) {
            val reqBlock = readHttpMessageHeaders(clientIn) ?: break
            val parsedStart = parseHttpStartLine(reqBlock.startLine) ?: break
            exchangeCount++
            val keepAlive = proxySingleHttpExchange(
                firstHeaderBlock = reqBlock,
                parsedStart = parsedStart,
                clientIn = clientIn,
                clientOut = clientOut,
                upstreamIn = upstreamIn,
                upstreamOut = upstreamOut,
                scheme = scheme,
                defaultHost = defaultHost,
                defaultPort = defaultPort,
                uid = uid,
                packageName = packageName,
            )
            if (!keepAlive) break
        }
    }

    private fun proxySingleHttpExchange(
        firstHeaderBlock: RawHeaderBlock,
        parsedStart: Triple<String, String, String>,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstreamIn: InputStream,
        upstreamOut: OutputStream,
        scheme: String,
        defaultHost: String,
        defaultPort: Int,
        uid: Int,
        packageName: String,
    ): Boolean {
        val startMs = System.currentTimeMillis()
        val (method, rawTarget, _) = parsedStart
        val reqHeaders = firstHeaderBlock.headers

        val hostHeader = findHeaderIgnoreCase(reqHeaders, "Host")
        val (host, port) = parseHostHeaderOrDefault(hostHeader, defaultHost, defaultPort)
        val path = normalizeRequestPath(rawTarget)
        val url = buildUrl(scheme, host, port, path)

        // Forward request headers unchanged.
        upstreamOut.write(firstHeaderBlock.rawHeaderBytes)

        // Stream request body (if any) to upstream while capturing bounded preview.
        val reqTransferEncoding = findHeaderIgnoreCase(reqHeaders, "Transfer-Encoding")
        val reqContentLength = findHeaderIgnoreCase(reqHeaders, "Content-Length")?.trim()?.toLongOrNull()
        val reqBodyCapture = ByteArrayOutputStream()
        val reqBodyBytes = when {
            reqTransferEncoding?.contains("chunked", ignoreCase = true) == true -> {
                forwardChunkedBody(clientIn, upstreamOut, reqBodyCapture)
            }
            reqContentLength != null && reqContentLength > 0L -> {
                forwardFixedLengthBody(clientIn, upstreamOut, reqContentLength, reqBodyCapture)
            }
            else -> 0L
        }
        upstreamOut.flush()

        // Read response headers (handle optional 100 Continue interim responses).
        var respBlock = readHttpMessageHeaders(upstreamIn) ?: return false
        var respStart = parseHttpStartLine(respBlock.startLine)
        while (respStart != null && respStart.second == "100") {
            clientOut.write(respBlock.rawHeaderBytes)
            clientOut.flush()
            respBlock = readHttpMessageHeaders(upstreamIn) ?: return false
            respStart = parseHttpStartLine(respBlock.startLine)
        }

        val statusCode = respStart?.second?.toIntOrNull() ?: 0
        val statusReason = respStart?.third.orEmpty()
        val respHeaders = respBlock.headers

        // Forward response headers unchanged.
        clientOut.write(respBlock.rawHeaderBytes)

        val respTransferEncoding = findHeaderIgnoreCase(respHeaders, "Transfer-Encoding")
        val respContentLength = findHeaderIgnoreCase(respHeaders, "Content-Length")?.trim()?.toLongOrNull()
        val respBodyCapture = ByteArrayOutputStream()
        var eofTerminated = false

        val noBodyStatus = method.equals("HEAD", ignoreCase = true) ||
            statusCode in 100..199 || statusCode == 204 || statusCode == 304

        val respBodyBytes = when {
            noBodyStatus -> 0L
            respTransferEncoding?.contains("chunked", ignoreCase = true) == true -> {
                forwardChunkedBody(upstreamIn, clientOut, respBodyCapture)
            }
            respContentLength != null -> {
                if (respContentLength > 0L) {
                    forwardFixedLengthBody(upstreamIn, clientOut, respContentLength, respBodyCapture)
                } else {
                    0L
                }
            }
            else -> {
                eofTerminated = true
                forwardUntilEof(upstreamIn, clientOut, respBodyCapture)
            }
        }
        clientOut.flush()

        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val reqContentType = findHeaderIgnoreCase(reqHeaders, "Content-Type").orEmpty()
        val reqContentEncoding = findHeaderIgnoreCase(reqHeaders, "Content-Encoding")
        val respContentType = findHeaderIgnoreCase(respHeaders, "Content-Type").orEmpty()
        val respContentEncoding = findHeaderIgnoreCase(respHeaders, "Content-Encoding")

        val reqPreview = if (reqBodyCapture.size() > 0) {
            decodeBodyPreview(reqBodyCapture.toByteArray(), reqContentEncoding, reqContentType)
        } else {
            ""
        }
        val respPreview = if (respBodyCapture.size() > 0) {
            decodeBodyPreview(respBodyCapture.toByteArray(), respContentEncoding, respContentType)
        } else {
            ""
        }

        emitFlow(
            CapturedHttpFlow(
                id = flowIdGen.incrementAndGet(),
                timestampMs = startMs,
                scheme = scheme,
                method = method.uppercase(Locale.US),
                host = host,
                port = port,
                path = path,
                url = url,
                statusCode = statusCode,
                statusReason = statusReason,
                durationMs = durationMs,
                requestHeaders = reqHeaders,
                requestBodyPreview = reqPreview,
                responseHeaders = respHeaders,
                responseBodyPreview = respPreview,
                requestBytes = (firstHeaderBlock.rawHeaderBytes.size + reqBodyBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                responseBytes = (respBlock.rawHeaderBytes.size + respBodyBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                uid = uid,
                packageName = packageName,
                contentType = respContentType,
            ),
        )

        // Upgrade (101 WebSocket) -> switch to bidirectional raw tunnel.
        if (statusCode == 101) {
            relayBidirectional(clientIn, clientOut, upstreamIn, upstreamOut)
            return false
        }

        val reqConn = findHeaderIgnoreCase(reqHeaders, "Connection").orEmpty()
        val respConn = findHeaderIgnoreCase(respHeaders, "Connection").orEmpty()
        return !eofTerminated &&
            !reqConn.contains("close", ignoreCase = true) &&
            !respConn.contains("close", ignoreCase = true)
    }

    private fun openUpstreamTlsSocket(
        connectHost: String,
        sniHost: String,
        port: Int,
    ): SSLSocket {
        val raw = Socket()
        raw.connect(InetSocketAddress(connectHost, port), CONNECT_TIMEOUT_MS)
        raw.soTimeout = SOCKET_TIMEOUT_MS
        raw.tcpNoDelay = true

        val ssl = upstreamSslContext.socketFactory.createSocket(raw, sniHost, port, true) as SSLSocket
        ssl.useClientMode = true
        ssl.soTimeout = SOCKET_TIMEOUT_MS

        val params = ssl.sslParameters
        if (MitmCaManager.parseIpLiteral(sniHost) == null && sniHost.isNotBlank()) {
            runCatching { params.serverNames = listOf(SNIHostName(sniHost)) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { params.applicationProtocols = arrayOf("http/1.1") }
        }
        ssl.sslParameters = params
        ssl.startHandshake()
        return ssl
    }

    private fun applyHttp11Alpn(socket: SSLSocket) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val params = socket.sslParameters
                params.applicationProtocols = arrayOf("http/1.1")
                socket.sslParameters = params
            }
        }
    }

    private fun relayBidirectional(
        clientIn: InputStream,
        clientOut: OutputStream,
        upstreamIn: InputStream,
        upstreamOut: OutputStream,
    ): Pair<Int, Int> {
        val c2s = AtomicLong(0L)
        val s2c = AtomicLong(0L)
        val t1 = Thread({
            c2s.set(pumpStream(clientIn, upstreamOut))
            runCatching { upstreamOut.flush() }
        }, "openminis-mitm-c2s").apply { isDaemon = true }
        val t2 = Thread({
            s2c.set(pumpStream(upstreamIn, clientOut))
            runCatching { clientOut.flush() }
        }, "openminis-mitm-s2c").apply { isDaemon = true }

        t1.start()
        t2.start()
        runCatching { t1.join() }
        runCatching { t2.join() }
        return c2s.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt() to
            s2c.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun pumpStream(input: InputStream, output: OutputStream): Long {
        val buf = ByteArray(8192)
        var total = 0L
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
                total += n
            }
        } catch (_: Throwable) {
            // Stream closed / timeout
        }
        return total
    }

    private fun emitFlow(flow: CapturedHttpFlow) {
        runCatching { onFlow(flow) }
    }

    private data class RawHeaderBlock(
        val startLine: String,
        val headers: Map<String, String>,
        val rawHeaderBytes: ByteArray,
    )

    private fun readHttpMessageHeaders(input: InputStream): RawHeaderBlock? {
        val raw = ByteArrayOutputStream(512)
        val firstLine = readCrLfLine(input, raw) ?: return null
        if (firstLine.isEmpty()) return null

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (headerCount < 256) {
            val line = readCrLfLine(input, raw) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                val existing = headers[key]
                headers[key] = if (existing == null) value else "$existing, $value"
            }
            headerCount++
        }
        return RawHeaderBlock(
            startLine = firstLine,
            headers = headers,
            rawHeaderBytes = raw.toByteArray(),
        )
    }

    private fun readCrLfLine(input: InputStream, rawSink: ByteArrayOutputStream?): String? {
        val lineBuf = ByteArrayOutputStream(128)
        var sawAny = false
        while (lineBuf.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) {
                return if (!sawAny) null else lineBuf.toString(Charsets.ISO_8859_1.name()).trimEnd('\r')
            }
            sawAny = true
            rawSink?.write(b)
            if (b == '\n'.code) {
                val bytes = lineBuf.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            lineBuf.write(b)
        }
        return lineBuf.toString(Charsets.ISO_8859_1.name()).trimEnd('\r')
    }

    private fun forwardFixedLengthBody(
        input: InputStream,
        output: OutputStream,
        contentLength: Long,
        capture: ByteArrayOutputStream,
    ): Long {
        val buf = ByteArray(8192)
        var remaining = contentLength
        var total = 0L
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            output.write(buf, 0, n)
            appendBounded(capture, buf, 0, n)
            remaining -= n
            total += n
        }
        return total
    }

    private fun forwardChunkedBody(
        input: InputStream,
        output: OutputStream,
        capture: ByteArrayOutputStream,
    ): Long {
        var totalWire = 0L
        val buf = ByteArray(8192)
        while (true) {
            val sizeLineRaw = ByteArrayOutputStream(32)
            val sizeLine = readCrLfLine(input, sizeLineRaw) ?: break
            val sizeLineBytes = sizeLineRaw.toByteArray()
            output.write(sizeLineBytes)
            totalWire += sizeLineBytes.size

            val hexPart = sizeLine.substringBefore(';').trim()
            val chunkSize = hexPart.toLongOrNull(16) ?: break
            if (chunkSize == 0L) {
                // Read and forward trailing headers + final CRLF.
                while (true) {
                    val trailerRaw = ByteArrayOutputStream(64)
                    val trailerLine = readCrLfLine(input, trailerRaw) ?: break
                    val trailerBytes = trailerRaw.toByteArray()
                    output.write(trailerBytes)
                    totalWire += trailerBytes.size
                    if (trailerLine.isEmpty()) break
                }
                break
            }

            var remaining = chunkSize
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) return totalWire
                output.write(buf, 0, n)
                appendBounded(capture, buf, 0, n)
                remaining -= n
                totalWire += n
            }

            // Trailing CRLF after chunk payload
            val crlfRaw = ByteArrayOutputStream(4)
            readCrLfLine(input, crlfRaw)
            val crlfBytes = crlfRaw.toByteArray()
            output.write(crlfBytes)
            totalWire += crlfBytes.size
        }
        return totalWire
    }

    private fun forwardUntilEof(
        input: InputStream,
        output: OutputStream,
        capture: ByteArrayOutputStream,
    ): Long {
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            appendBounded(capture, buf, 0, n)
            total += n
        }
        return total
    }

    private fun appendBounded(sink: ByteArrayOutputStream, buf: ByteArray, offset: Int, len: Int) {
        val remainingCap = MAX_BODY_CAPTURE_BYTES - sink.size()
        if (remainingCap > 0) {
            sink.write(buf, offset, minOf(len, remainingCap))
        }
    }

    private fun resolvePlainHttpTarget(
        origDst: Pair<String, Int>?,
        rawTarget: String,
        headers: Map<String, String>,
    ): Pair<String, Int>? {
        if (origDst != null) return origDst
        val hostHeader = findHeaderIgnoreCase(headers, "Host")
        if (!hostHeader.isNullOrBlank()) {
            return parseHostHeaderOrDefault(hostHeader, "", 80)
                .takeIf { it.first.isNotBlank() }
        }
        if (rawTarget.startsWith("http://", ignoreCase = true)) {
            val afterScheme = rawTarget.substring(7)
            val authority = afterScheme.substringBefore('/')
            return parseHostHeaderOrDefault(authority, "", 80)
                .takeIf { it.first.isNotBlank() }
        }
        return null
    }

    private fun parseHostHeaderOrDefault(
        hostHeader: String?,
        defaultHost: String,
        defaultPort: Int,
    ): Pair<String, Int> {
        val raw = hostHeader?.trim().orEmpty()
        if (raw.isEmpty()) return defaultHost to defaultPort
        val parsed = CaptureSocketBridge.parseHostPort(raw)
        if (parsed != null) return parsed
        return raw.removeSurrounding("[", "]") to defaultPort
    }

    private fun normalizeRequestPath(rawTarget: String): String {
        val trimmed = rawTarget.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            val idx = trimmed.indexOf('/', startIndex = trimmed.indexOf("://") + 3)
            return if (idx >= 0) trimmed.substring(idx) else "/"
        }
        return trimmed.ifEmpty { "/" }
    }

    private fun buildUrl(scheme: String, host: String, port: Int, path: String): String {
        val defaultPort = if (scheme == "https") 443 else 80
        val hostFormatted = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val authority = if (port == defaultPort || port <= 0) hostFormatted else "$hostFormatted:$port"
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        return "$scheme://$authority$normalizedPath"
    }

    private fun findHeaderIgnoreCase(headers: Map<String, String>, name: String): String? {
        for ((k, v) in headers) {
            if (k.equals(name, ignoreCase = true)) return v
        }
        return null
    }

    private fun looksLikeHttpMethod(buf: ByteArray, len: Int): Boolean {
        val prefix = String(buf, 0, minOf(len, 10), Charsets.US_ASCII)
        return HTTP_METHODS.any { prefix.startsWith("$it ") }
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val PUSHBACK_BUFFER_SIZE = 4096
        private const val MAX_HEADER_LINE_BYTES = 16 * 1024
        private const val MAX_BODY_CAPTURE_BYTES = 32 * 1024
        private const val MAX_DECOMPRESSED_BYTES = 64 * 1024
        private const val MAX_EXCHANGES_PER_CONN = 100

        private val HTTP_METHODS = listOf(
            "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "CONNECT", "TRACE",
        )

        private val upstreamSslContext: SSLContext by lazy {
            val trustAll = arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            )
            SSLContext.getInstance("TLS").apply {
                init(null, trustAll, SecureRandom())
            }
        }

        /**
         * Parses either an HTTP request line (`METHOD target HTTP/1.1`) or an HTTP
         * response status line (`HTTP/1.1 200 OK`) into a 3-tuple.
         */
        internal fun parseHttpStartLine(line: String): Triple<String, String, String>? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            val firstSpace = trimmed.indexOf(' ')
            if (firstSpace <= 0) return null
            val p1 = trimmed.substring(0, firstSpace).trim()
            val rest = trimmed.substring(firstSpace + 1).trimStart()
            if (rest.isEmpty()) return null

            val secondSpace = rest.indexOf(' ')
            return if (secondSpace < 0) {
                // e.g. "HTTP/1.1 200" with empty reason phrase
                Triple(p1, rest, "")
            } else {
                val p2 = rest.substring(0, secondSpace).trim()
                val p3 = rest.substring(secondSpace + 1).trim()
                if (p2.isEmpty()) null else Triple(p1, p2, p3)
            }
        }

        /**
         * Safely decodes an HTTP body for previewing: handles `gzip` and `deflate`
         * decompression (bounded against zip bombs), detects binary payloads, and
         * truncates cleanly to [maxChars].
         */
        internal fun decodeBodyPreview(
            raw: ByteArray,
            contentEncoding: String?,
            contentType: String?,
            maxChars: Int = 16384,
        ): String {
            if (raw.isEmpty()) return ""

            val encoding = contentEncoding?.trim()?.lowercase(Locale.US).orEmpty()
            val decoded = when {
                encoding.contains("gzip") -> runCatching { gunzipBounded(raw) }.getOrElse { raw }
                encoding.contains("deflate") -> runCatching { inflateBounded(raw) }.getOrElse { raw }
                else -> raw
            }

            val ct = contentType?.trim()?.lowercase(Locale.US).orEmpty()
            val knownBinary = ct.startsWith("image/") ||
                ct.startsWith("video/") ||
                ct.startsWith("audio/") ||
                ct.startsWith("font/") ||
                ct.contains("application/octet-stream") ||
                ct.contains("application/pdf") ||
                ct.contains("application/zip") ||
                ct.contains("application/protobuf") ||
                ct.contains("application/grpc")

            if (knownBinary || looksBinary(decoded)) {
                val hexPrefix = decoded.take(24).joinToString(" ") { b ->
                    String.format(Locale.US, "%02x", b.toInt() and 0xFF)
                }
                val label = ct.ifEmpty { "binary" }
                return "[binary ${decoded.size} bytes, $label] $hexPrefix".take(maxChars)
            }

            val text = String(decoded, Charsets.UTF_8)
            return if (text.length > maxChars) {
                text.substring(0, maxChars) + "...[truncated]"
            } else {
                text
            }
        }

        /**
         * Formats a [CapturedHttpFlow] as a reproducible `curl` command.
         */
        internal fun formatAsCurl(flow: CapturedHttpFlow): String {
            val sb = StringBuilder()
            sb.append("curl -X ").append(shellSingleQuote(flow.method.ifEmpty { "GET" }))
            for ((k, v) in flow.requestHeaders) {
                if (k.equals("Content-Length", ignoreCase = true)) continue
                if (k.equals("Host", ignoreCase = true)) continue
                sb.append(" -H ").append(shellSingleQuote("$k: $v"))
            }
            if (flow.requestBodyPreview.isNotEmpty() && !flow.requestBodyPreview.startsWith("[binary ")) {
                sb.append(" --data-raw ").append(shellSingleQuote(flow.requestBodyPreview))
            }
            sb.append(' ').append(shellSingleQuote(flow.url))
            return sb.toString()
        }

        private fun gunzipBounded(raw: ByteArray): ByteArray {
            GZIPInputStream(ByteArrayInputStream(raw)).use { gis ->
                return readBounded(gis, MAX_DECOMPRESSED_BYTES)
            }
        }

        private fun inflateBounded(raw: ByteArray): ByteArray {
            return runCatching {
                InflaterInputStream(ByteArrayInputStream(raw)).use { iis ->
                    readBounded(iis, MAX_DECOMPRESSED_BYTES)
                }
            }.getOrElse {
                val rawInflater = Inflater(true)
                try {
                    InflaterInputStream(ByteArrayInputStream(raw), rawInflater).use { iis ->
                        readBounded(iis, MAX_DECOMPRESSED_BYTES)
                    }
                } finally {
                    rawInflater.end()
                }
            }
        }

        private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var remaining = maxBytes
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            return out.toByteArray()
        }

        private fun looksBinary(bytes: ByteArray): Boolean {
            val sampleLen = minOf(bytes.size, 512)
            if (sampleLen == 0) return false
            var suspicious = 0
            for (i in 0 until sampleLen) {
                val c = bytes[i].toInt() and 0xFF
                if (c == 0) return true
                if (c < 0x09 || (c in 0x0E..0x1F && c != 0x1B)) {
                    suspicious++
                }
            }
            return suspicious * 5 > sampleLen
        }

        private fun shellSingleQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }

    /**
     * Socket wrapper exposing an already-peeked [PushbackInputStream] while
     * delegating I/O and metadata to [delegate]. Because this subclass uses the
     * no-arg [Socket] constructor (no raw fd), Android Conscrypt selects its
     * stream-backed engine socket and replays the peeked TLS ClientHello bytes
     * cleanly across API 26–36.
     */
    private class PrefixedInputSocket(
        private val delegate: Socket,
        private val prefixedIn: InputStream,
    ) : Socket() {
        override fun getInputStream(): InputStream = prefixedIn
        override fun getOutputStream(): OutputStream = delegate.getOutputStream()
        override fun getInetAddress(): InetAddress? = delegate.inetAddress
        override fun getLocalAddress(): InetAddress = delegate.localAddress
        override fun getPort(): Int = delegate.port
        override fun getLocalPort(): Int = delegate.localPort
        override fun getRemoteSocketAddress() = delegate.remoteSocketAddress
        override fun getLocalSocketAddress() = delegate.localSocketAddress
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
        override fun isConnected(): Boolean = delegate.isConnected
        override fun isBound(): Boolean = delegate.isBound
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isInputShutdown(): Boolean = delegate.isInputShutdown
        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()
        override fun close() = delegate.close()
    }
}
