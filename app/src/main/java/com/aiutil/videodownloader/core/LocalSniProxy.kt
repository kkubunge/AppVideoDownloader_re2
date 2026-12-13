package com.aiutil.videodownloader.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * 루프백(`127.0.0.1`) 전용 경량 HTTP/HTTPS CONNECT 프록시.
 *
 * - WebView([androidx.webkit.ProxyController])와 OkHttp([java.net.ProxySelector])가 모두 이 프록시를 경유한다.
 * - HTTPS(`CONNECT`) 트래픽은 복호화·변조하지 않고 종단간 TLS 검증을 그대로 유지하면서,
 *   DoH로 도메인을 해석하고 최초 TLS ClientHello 레코드만 SNI 중앙에서 둘로 분할해 전송한다.
 * - 평문 HTTP 요청 역시 DoH로 해석한 뒤 `Host:` 헤더 중앙에서 TCP 분할해 전송한다.
 */
class LocalSniProxy(
    private val resolver: (String) -> List<InetAddress> = { DohResolver.resolve(it) },
    private val splitDelayMs: Long = DEFAULT_SPLIT_DELAY_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val allowLoopbackTarget: Boolean = false,
) {

    @Volatile
    private var running = false

    @Volatile
    var port: Int = 0
        private set

    private var serverSocket: ServerSocket? = null

    private val threadSeq = AtomicInteger(1)
    private val executor = Executors.newCachedThreadPool(
        ThreadFactory { r ->
            Thread(r, "sni-proxy-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
    )

    val isRunning: Boolean
        get() = running && port > 0

    /** 프록시 서버를 시작하고 바인딩된 루프백 포트를 반환한다. 이미 실행 중이면 기존 포트를 반환한다. */
    @Synchronized
    fun start(): Int {
        if (running && port > 0) return port
        val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        port = server.localPort
        running = true

        executor.execute { acceptLoop(server) }
        return port
    }

    @Synchronized
    fun stop() {
        running = false
        port = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            if (!client.inetAddress.isLoopbackAddress) {
                runCatching { client.close() }
                continue
            }
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = HEADER_READ_TIMEOUT_MS

            val clientIn = BufferedInputStream(client.getInputStream(), BUFFER_SIZE)
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaderBlock(clientIn) ?: return
            val headerText = headerBytes.toString(Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            if (requestLine.isBlank()) return

            val parts = requestLine.split(' ')
            if (parts.size < 3) {
                writeErrorResponse(clientOut, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]

            if (method == "CONNECT") {
                handleConnect(client, clientIn, clientOut, target)
            } else {
                handlePlainHttp(client, clientIn, clientOut, method, target, version, lines.drop(1))
            }
        } catch (_: Throwable) {
            // 클라이언트 조기 종료·타임아웃은 정상적인 브라우저 취소 흐름이다.
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleConnect(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        authority: String,
    ) {
        val (host, targetPort) = parseAuthority(authority, defaultPort = 443) ?: run {
            writeErrorResponse(clientOut, 400, "Bad Request")
            return
        }

        val remote = connectToRemote(host, targetPort) ?: run {
            writeErrorResponse(clientOut, 502, "Bad Gateway")
            return
        }

        try {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            // 최초 TLS ClientHello를 읽을 동안만 짧은 타임아웃을 두고, 이후 릴레이는 무제한 유지한다.
            client.soTimeout = CLIENT_HELLO_TIMEOUT_MS
            val remoteOut = remote.getOutputStream()
            val clientClosed = forwardInitialTlsPacket(clientIn, remoteOut)
            if (clientClosed) return

            client.soTimeout = 0
            remote.soTimeout = 0
            relayBidirectional(client, clientIn, clientOut, remote, remote.getInputStream(), remoteOut)
        } finally {
            runCatching { remote.close() }
        }
    }

    /**
     * 터널 시작 직후 클라이언트가 보내는 첫 패킷이 TLS ClientHello라면
     * SNI 중앙에서 두 개의 유효한 TLS 레코드로 나누어 별도 TCP 패킷으로 전송한다.
     *
     * @return 클라이언트 스트림이 이미 EOF에 도달했으면 true
     */
    private fun forwardInitialTlsPacket(clientIn: InputStream, remoteOut: OutputStream): Boolean {
        val header = ByteArray(TlsClientHelloFragmenter.RECORD_HEADER_SIZE)
        val firstByte = clientIn.read()
        if (firstByte < 0) return true
        header[0] = firstByte.toByte()

        // TLS Handshake 레코드(0x16)가 아니면 즉시 원본 바이트를 그대로 전달한다.
        if (header[0] != TlsClientHelloFragmenter.CONTENT_TYPE_HANDSHAKE) {
            remoteOut.write(header, 0, 1)
            remoteOut.flush()
            return false
        }

        val headerRest = readExact(clientIn, header, 1, header.size - 1)
        if (headerRest < header.size - 1) {
            remoteOut.write(header, 0, 1 + headerRest)
            remoteOut.flush()
            return true
        }

        val recordLen = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)
        if (header[1] != 0x03.toByte() || recordLen !in 4..MAX_TLS_RECORD_LEN) {
            remoteOut.write(header)
            remoteOut.flush()
            return false
        }

        val fullRecord = ByteArray(header.size + recordLen)
        System.arraycopy(header, 0, fullRecord, 0, header.size)
        val bodyRead = readExact(clientIn, fullRecord, header.size, recordLen)
        if (bodyRead < recordLen) {
            remoteOut.write(fullRecord, 0, header.size + bodyRead)
            remoteOut.flush()
            return true
        }

        val split = TlsClientHelloFragmenter.splitClientHelloRecord(fullRecord)
        if (split != null) {
            remoteOut.write(split.first)
            remoteOut.flush()
            if (splitDelayMs > 0) {
                runCatching { Thread.sleep(splitDelayMs) }
            }
            remoteOut.write(split.second)
            remoteOut.flush()
        } else {
            remoteOut.write(fullRecord)
            remoteOut.flush()
        }
        return false
    }

    private fun handlePlainHttp(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        method: String,
        rawTarget: String,
        version: String,
        rawHeaders: List<String>,
    ) {
        val uri = runCatching { URI(rawTarget) }.getOrNull()
        val hostHeader = rawHeaders.firstOrNull { it.startsWith("host:", ignoreCase = true) }
            ?.substringAfter(':')?.trim().orEmpty()

        val (host, targetPort) = when {
            uri != null && !uri.host.isNullOrBlank() ->
                uri.host.removePrefix("[").removeSuffix("]") to (if (uri.port > 0) uri.port else 80)
            hostHeader.isNotBlank() ->
                parseAuthority(hostHeader, defaultPort = 80) ?: run {
                    writeErrorResponse(clientOut, 400, "Bad Request")
                    return
                }
            else -> {
                writeErrorResponse(clientOut, 400, "Bad Request")
                return
            }
        }

        val originPath = buildString {
            val path = uri?.rawPath.orEmpty().ifBlank { "/" }
            append(path)
            val query = uri?.rawQuery
            if (!query.isNullOrEmpty()) {
                append('?')
                append(query)
            }
        }

        val rebuilt = StringBuilder(512)
        rebuilt.append(method).append(' ').append(originPath).append(' ').append(version).append("\r\n")

        var hasHost = false
        for (line in rawHeaders) {
            if (line.isBlank()) continue
            val name = line.substringBefore(':').trim().lowercase()
            when (name) {
                "proxy-connection", "proxy-authorization", "connection" -> continue
                "host" -> {
                    hasHost = true
                    rebuilt.append(line).append("\r\n")
                }
                else -> rebuilt.append(line).append("\r\n")
            }
        }
        if (!hasHost) {
            val hostValue = if (targetPort == 80) host else "$host:$targetPort"
            rebuilt.append("Host: ").append(hostValue).append("\r\n")
        }
        rebuilt.append("Connection: close\r\n\r\n")

        val requestBytes = rebuilt.toString().toByteArray(Charsets.ISO_8859_1)
        val remote = connectToRemote(host, targetPort) ?: run {
            writeErrorResponse(clientOut, 502, "Bad Gateway")
            return
        }

        try {
            val remoteOut = remote.getOutputStream()
            val splitAt = TlsClientHelloFragmenter.findHttpHostSplitIndex(requestBytes)
            if (splitAt != null && splitAt in 1 until requestBytes.size) {
                remoteOut.write(requestBytes, 0, splitAt)
                remoteOut.flush()
                if (splitDelayMs > 0) {
                    runCatching { Thread.sleep(splitDelayMs) }
                }
                remoteOut.write(requestBytes, splitAt, requestBytes.size - splitAt)
                remoteOut.flush()
            } else {
                remoteOut.write(requestBytes)
                remoteOut.flush()
            }

            client.soTimeout = 0
            remote.soTimeout = 0
            relayBidirectional(client, clientIn, clientOut, remote, remote.getInputStream(), remoteOut)
        } finally {
            runCatching { remote.close() }
        }
    }

    private fun connectToRemote(host: String, targetPort: Int): Socket? {
        val addresses = runCatching { resolver(host) }.getOrNull().orEmpty()
        if (addresses.isEmpty()) return null

        val candidates = if (allowLoopbackTarget) {
            addresses
        } else {
            addresses.filterNot { it.isLoopbackAddress }
        }
        if (candidates.isEmpty()) return null

        val perAttemptTimeout = if (candidates.size > 1) {
            minOf(connectTimeoutMs, 4_500)
        } else {
            connectTimeoutMs
        }

        for (addr in candidates.take(4)) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(addr, targetPort), perAttemptTimeout)
                return socket
            } catch (_: IOException) {
                runCatching { socket.close() }
            }
        }
        return null
    }

    private fun relayBidirectional(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        remote: Socket,
        remoteIn: InputStream,
        remoteOut: OutputStream,
    ) {
        val downstream = executor.submit {
            try {
                copyStream(remoteIn, clientOut)
            } finally {
                runCatching { client.shutdownOutput() }
            }
        }
        try {
            copyStream(clientIn, remoteOut)
        } finally {
            runCatching { remote.shutdownOutput() }
        }
        runCatching { downstream.get() }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: IOException) {
            // 한쪽이 먼저 소켓을 닫는 것은 정상 종료다.
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return out.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return null
    }

    private fun readExact(input: InputStream, dest: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(dest, offset + total, length - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun writeErrorResponse(out: OutputStream, code: Int, message: String) {
        runCatching {
            out.write("HTTP/1.1 $code $message\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    internal companion object {
        const val DEFAULT_SPLIT_DELAY_MS = 15L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        private const val HEADER_READ_TIMEOUT_MS = 15_000
        private const val CLIENT_HELLO_TIMEOUT_MS = 15_000
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_TLS_RECORD_LEN = 16_384
        private const val BUFFER_SIZE = 64 * 1024

        /** `host:443` 또는 `[2606:4700::1]:443` 형태의 authority를 `(host, port)`로 분해한다. */
        fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int>? {
            val trimmed = authority.trim()
            if (trimmed.isBlank()) return null

            if (trimmed.startsWith('[')) {
                val closeBracket = trimmed.indexOf(']')
                if (closeBracket <= 1) return null
                val host = trimmed.substring(1, closeBracket)
                val rest = trimmed.substring(closeBracket + 1)
                val port = if (rest.startsWith(':')) {
                    rest.substring(1).toIntOrNull() ?: return null
                } else {
                    defaultPort
                }
                return if (port in 1..65535) host to port else null
            }

            val colon = trimmed.lastIndexOf(':')
            return if (colon > 0 && trimmed.indexOf(':') == colon) {
                val host = trimmed.substring(0, colon)
                val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
                if (host.isNotBlank() && port in 1..65535) host to port else null
            } else {
                trimmed to defaultPort
            }
        }
    }
}
