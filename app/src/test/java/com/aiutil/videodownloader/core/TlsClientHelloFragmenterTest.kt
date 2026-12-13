package com.aiutil.videodownloader.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TlsClientHelloFragmenterTest {

    @Test
    fun `finds SNI range and splits ClientHello record in middle of hostname`() {
        val host = "jusokorea16.com"
        val record = buildSampleClientHello(host = host, leadingExtensionPadding = 1200)

        val range = TlsClientHelloFragmenter.findSniRange(record)
        assertNotNull(range)
        val extracted = String(record.sliceArray(range!!), Charsets.US_ASCII)
        assertEquals(host, extracted)

        val split = TlsClientHelloFragmenter.splitClientHelloRecord(record)
        assertNotNull(split)
        val (first, second) = split!!

        // 두 조각 모두 유효한 TLS Handshake 레코드 헤더(0x16 0x03 0x01)를 가져야 한다.
        assertEquals(0x16.toByte(), first[0])
        assertEquals(0x03.toByte(), first[1])
        assertEquals(0x01.toByte(), first[2])
        assertEquals(0x16.toByte(), second[0])
        assertEquals(0x03.toByte(), second[1])
        assertEquals(0x01.toByte(), second[2])

        val len1 = ((first[3].toInt() and 0xFF) shl 8) or (first[4].toInt() and 0xFF)
        val len2 = ((second[3].toInt() and 0xFF) shl 8) or (second[4].toInt() and 0xFF)
        assertEquals(first.size - 5, len1)
        assertEquals(second.size - 5, len2)

        // 어느 한쪽 조각에도 완전한 도메인이 들어 있지 않아야 한다.
        assertFalse(String(first, Charsets.ISO_8859_1).contains(host))
        assertFalse(String(second, Charsets.ISO_8859_1).contains(host))

        // 두 레코드 페이로드를 합치면 원본 ClientHello 페이로드와 바이트 단위로 완전히 일치해야 한다.
        val originalPayload = record.copyOfRange(5, record.size)
        val reassembled = first.copyOfRange(5, first.size) + second.copyOfRange(5, second.size)
        assertArrayEquals(originalPayload, reassembled)
    }

    @Test
    fun `splits ClientHello safely even without SNI extension`() {
        val record = buildSampleClientHello(host = null)
        assertNull(TlsClientHelloFragmenter.findSniRange(record))

        val split = TlsClientHelloFragmenter.splitClientHelloRecord(record)
        assertNotNull(split)
        val (first, second) = split!!
        val originalPayload = record.copyOfRange(5, record.size)
        val reassembled = first.copyOfRange(5, first.size) + second.copyOfRange(5, second.size)
        assertArrayEquals(originalPayload, reassembled)
    }

    @Test
    fun `returns null for non-TLS traffic`() {
        val plain = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertNull(TlsClientHelloFragmenter.splitClientHelloRecord(plain))
    }

    @Test
    fun `finds midpoint of HTTP Host header value`() {
        val req = "GET /index.html HTTP/1.1\r\nUser-Agent: Test\r\nHost: jusokorea16.com:80\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        val idx = TlsClientHelloFragmenter.findHttpHostSplitIndex(req)
        assertNotNull(idx)
        val left = String(req.copyOfRange(0, idx!!), Charsets.ISO_8859_1)
        val right = String(req.copyOfRange(idx, req.size), Charsets.ISO_8859_1)
        assertFalse(left.contains("jusokorea16.com"))
        assertFalse(right.contains("jusokorea16.com"))
        assertEquals(String(req, Charsets.ISO_8859_1), left + right)
    }

    @Test
    fun `parses Cloudflare and Google DoH JSON responses`() {
        val sample = """
            {"Status":0,"Answer":[
                {"name":"jusokorea16.com","type":1,"TTL":300,"data":"104.21.29.133"},
                {"name":"jusokorea16.com","type":1,"TTL":120,"data":"172.67.149.9"}
            ]}
        """.trimIndent()
        val parsed = DohResolver.parseDohJson(sample, 1)
        assertNotNull(parsed)
        val (addrs, ttl) = parsed!!
        assertEquals(listOf("104.21.29.133", "172.67.149.9"), addrs.map { it.hostAddress })
        assertEquals(120L, ttl)
    }

    @Test
    fun `local proxy splits ClientHello over CONNECT tunnel and relays response`() {
        val received = AtomicReference<ByteArray>()
        val serverReady = CountDownLatch(1)
        val mockServer = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            serverReady.countDown()
            mockServer.accept().use { s ->
                s.soTimeout = 3000
                val input = s.getInputStream()
                val buf = ByteArrayOutputStream()
                val tmp = ByteArray(4096)
                // 두 TLS 레코드가 모두 도착할 때까지 읽는다.
                val expectedTotal = buildSampleClientHello("jusokorea16.com").size + 5 // 두 번째 레코드 헤더(+5B)
                while (buf.size() < expectedTotal) {
                    val n = input.read(tmp)
                    if (n < 0) break
                    buf.write(tmp, 0, n)
                }
                received.set(buf.toByteArray())
                s.getOutputStream().write("SERVER_OK".toByteArray(Charsets.US_ASCII))
                s.getOutputStream().flush()
            }
        }.apply { isDaemon = true; start() }

        assertTrue(serverReady.await(2, TimeUnit.SECONDS))

        val proxy = LocalSniProxy(
            resolver = { listOf(InetAddress.getByName("127.0.0.1")) },
            splitDelayMs = 5L,
            allowLoopbackTarget = true,
        )
        val proxyPort = proxy.start()
        try {
            val clientHello = buildSampleClientHello("jusokorea16.com")
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 3000
                val out = client.getOutputStream()
                val inp = client.getInputStream()

                out.write("CONNECT jusokorea16.com:${mockServer.localPort} HTTP/1.1\r\nHost: jusokorea16.com:${mockServer.localPort}\r\n\r\n".toByteArray())
                out.flush()

                // 200 Connection Established 응답 읽기
                val respHeader = ByteArrayOutputStream()
                while (!respHeader.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                    val b = inp.read()
                    if (b < 0) break
                    respHeader.write(b)
                }
                assertTrue(respHeader.toString("ISO-8859-1").startsWith("HTTP/1.1 200"))

                // 원본 단일 ClientHello 전송 -> 프록시가 두 TLS 레코드로 분할해야 함
                out.write(clientHello)
                out.flush()

                val reply = ByteArray(9)
                var read = 0
                while (read < reply.size) {
                    val n = inp.read(reply, read, reply.size - read)
                    if (n < 0) break
                    read += n
                }
                assertEquals("SERVER_OK", String(reply, 0, read, Charsets.US_ASCII))
            }

            serverThread.join(3000)
            val wire = received.get()
            assertNotNull(wire)
            // 분할로 인해 5바이트 TLS 레코드 헤더가 하나 더 추가되어 있어야 한다.
            assertEquals(clientHello.size + 5, wire!!.size)
            assertEquals(0x16.toByte(), wire[0])
            val firstLen = ((wire[3].toInt() and 0xFF) shl 8) or (wire[4].toInt() and 0xFF)
            val secondStart = 5 + firstLen
            assertEquals(0x16.toByte(), wire[secondStart])
        } finally {
            proxy.stop()
            runCatching { mockServer.close() }
        }
    }

    @Test
    fun `parses IPv4 and IPv6 CONNECT authorities`() {
        assertEquals("jusokorea16.com" to 443, LocalSniProxy.parseAuthority("jusokorea16.com:443", 443))
        assertEquals("2606:4700::1" to 443, LocalSniProxy.parseAuthority("[2606:4700::1]:443", 443))
        assertEquals("example.com" to 80, LocalSniProxy.parseAuthority("example.com", 80))
    }

    private fun buildSampleClientHello(host: String?, leadingExtensionPadding: Int = 0): ByteArray {
        val extensions = ByteArrayOutputStream()
        if (leadingExtensionPadding > 0) {
            // Chrome의 ML-KEM 키공유/확장 순서 무작위화 시뮬레이션
            writeU16(extensions, 0x0033)
            writeU16(extensions, leadingExtensionPadding)
            extensions.write(ByteArray(leadingExtensionPadding) { 0x42 })
        }
        if (host != null) {
            val hostBytes = host.toByteArray(Charsets.US_ASCII)
            val sniEntryLen = 1 + 2 + hostBytes.size
            val sniExtLen = 2 + sniEntryLen
            writeU16(extensions, 0x0000) // server_name
            writeU16(extensions, sniExtLen)
            writeU16(extensions, sniEntryLen)
            extensions.write(0x00) // host_name
            writeU16(extensions, hostBytes.size)
            extensions.write(hostBytes)
        }
        val extBytes = extensions.toByteArray()

        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x03, 0x03)) // legacy_version TLS 1.2
        body.write(ByteArray(32) { 0x11 }) // random
        body.write(0) // session_id_len = 0
        writeU16(body, 2) // cipher_suites_len = 2
        writeU16(body, 0x1301) // TLS_AES_128_GCM_SHA256
        body.write(1) // compression_methods_len = 1
        body.write(0) // null compression
        writeU16(body, extBytes.size)
        body.write(extBytes)
        val bodyBytes = body.toByteArray()

        val handshake = ByteArrayOutputStream()
        handshake.write(0x01) // ClientHello
        handshake.write((bodyBytes.size ushr 16) and 0xFF)
        handshake.write((bodyBytes.size ushr 8) and 0xFF)
        handshake.write(bodyBytes.size and 0xFF)
        handshake.write(bodyBytes)
        val hsBytes = handshake.toByteArray()

        val record = ByteArrayOutputStream()
        record.write(0x16) // Handshake
        record.write(0x03)
        record.write(0x01)
        writeU16(record, hsBytes.size)
        record.write(hsBytes)
        return record.toByteArray()
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
