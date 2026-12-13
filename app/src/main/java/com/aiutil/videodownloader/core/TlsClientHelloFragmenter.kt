package com.aiutil.videodownloader.core

/**
 * TLS ClientHello 레코드와 평문 HTTP 요청의 호스트 헤더를 표준 프로토콜 범위 내에서 분할한다.
 *
 * RFC 5246 §6.2.1 / RFC 8446 §5.1에 따라 단일 TLS Handshake 메시지(ClientHello)는
 * 여러 TLSPlaintext 레코드로 나뉘어 전송될 수 있으며, 수신 서버는 이를 투명하게 재조립한다.
 * SNI 호스트명 한가운데를 기준으로 레코드를 둘로 나누고 별도 TCP 세그먼트로 보내면
 * 종단간 TLS 암호화·인증서 검증을 전혀 해치지 않으면서 SNI 기반 패킷 차단(DPI)을 회피할 수 있다.
 */
object TlsClientHelloFragmenter {

    const val RECORD_HEADER_SIZE = 5
    const val CONTENT_TYPE_HANDSHAKE: Byte = 0x16
    const val HANDSHAKE_TYPE_CLIENT_HELLO: Byte = 0x01
    private const val EXT_TYPE_SERVER_NAME = 0x0000
    private const val SNI_HOST_NAME_TYPE = 0x00

    /**
     * TLS Handshake ClientHello 레코드에서 SNI 호스트명 바이트 범위(`[start, end]`, 레코드 시작 기준)를 찾는다.
     * Chromium의 확장 순서 무작위화(permute_extensions) 및 ML-KEM 대용량 키공유 확장이 포함되어도 정확히 탐색한다.
     */
    fun findSniRange(record: ByteArray): IntRange? {
        if (record.size < 43) return null
        if (record[0] != CONTENT_TYPE_HANDSHAKE) return null
        if (record[1] != 0x03.toByte()) return null
        if (record[5] != HANDSHAKE_TYPE_CLIENT_HELLO) return null

        val recordLen = u16(record, 3)
        val recordEnd = minOf(record.size, RECORD_HEADER_SIZE + recordLen)

        // record header(5) + handshake header(4) + legacy_version(2) + random(32) = 43
        var pos = 43
        if (pos >= recordEnd) return null

        // legacy_session_id
        val sessionIdLen = u8(record, pos)
        pos += 1 + sessionIdLen
        if (pos + 2 > recordEnd) return null

        // cipher_suites
        val cipherSuitesLen = u16(record, pos)
        pos += 2 + cipherSuitesLen
        if (pos + 1 > recordEnd) return null

        // legacy_compression_methods
        val compressionLen = u8(record, pos)
        pos += 1 + compressionLen
        if (pos + 2 > recordEnd) return null

        // extensions
        val extensionsLen = u16(record, pos)
        pos += 2
        val extensionsEnd = minOf(recordEnd, pos + extensionsLen)

        while (pos + 4 <= extensionsEnd) {
            val extType = u16(record, pos)
            val extLen = u16(record, pos + 2)
            pos += 4
            if (pos + extLen > extensionsEnd) break

            if (extType == EXT_TYPE_SERVER_NAME && extLen >= 5) {
                val listLen = u16(record, pos)
                var entryPos = pos + 2
                val listEnd = minOf(pos + extLen, entryPos + listLen)
                while (entryPos + 3 <= listEnd) {
                    val nameType = u8(record, entryPos)
                    val nameLen = u16(record, entryPos + 1)
                    val nameStart = entryPos + 3
                    if (nameStart + nameLen > listEnd) break
                    if (nameType == SNI_HOST_NAME_TYPE && nameLen > 0) {
                        return nameStart until (nameStart + nameLen)
                    }
                    entryPos = nameStart + nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    /**
     * 단일 TLS ClientHello 레코드를 유효한 두 개의 TLS Handshake 레코드로 분할한다.
     * SNI 호스트명이 있으면 호스트명의 정중앙에서 나누고, 없으면 페이로드 앞부분(2바이트 지점)에서 나눈다.
     * 레코드 뒤에 후속 바이트가 붙어 있다면 두 번째 조각 뒤에 그대로 이어 붙인다.
     *
     * ClientHello가 아니거나 분할할 수 없으면 `null`을 반환한다.
     */
    fun splitClientHelloRecord(record: ByteArray): Pair<ByteArray, ByteArray>? {
        if (record.size < RECORD_HEADER_SIZE + 4) return null
        if (record[0] != CONTENT_TYPE_HANDSHAKE) return null
        if (record[1] != 0x03.toByte()) return null

        val recordLen = u16(record, 3)
        if (recordLen < 4 || record.size < RECORD_HEADER_SIZE + recordLen) return null
        if (record[RECORD_HEADER_SIZE] != HANDSHAKE_TYPE_CLIENT_HELLO) return null

        val sniRange = findSniRange(record)
        val rawPayloadSplit = if (sniRange != null && (sniRange.last - sniRange.first + 1) >= 2) {
            // 호스트명의 정중앙에서 절단해 양쪽 조각 모두에 완전한 도메인이 남지 않게 한다.
            ((sniRange.first + sniRange.last + 1) / 2) - RECORD_HEADER_SIZE
        } else {
            minOf(2, recordLen / 2)
        }
        val payloadSplit = rawPayloadSplit.coerceIn(1, recordLen - 1)
        val secondPayloadLen = recordLen - payloadSplit
        val trailingLen = record.size - (RECORD_HEADER_SIZE + recordLen)

        val verMajor = record[1]
        val verMinor = record[2]

        val first = ByteArray(RECORD_HEADER_SIZE + payloadSplit)
        first[0] = CONTENT_TYPE_HANDSHAKE
        first[1] = verMajor
        first[2] = verMinor
        first[3] = ((payloadSplit ushr 8) and 0xFF).toByte()
        first[4] = (payloadSplit and 0xFF).toByte()
        System.arraycopy(record, RECORD_HEADER_SIZE, first, RECORD_HEADER_SIZE, payloadSplit)

        val second = ByteArray(RECORD_HEADER_SIZE + secondPayloadLen + trailingLen)
        second[0] = CONTENT_TYPE_HANDSHAKE
        second[1] = verMajor
        second[2] = verMinor
        second[3] = ((secondPayloadLen ushr 8) and 0xFF).toByte()
        second[4] = (secondPayloadLen and 0xFF).toByte()
        System.arraycopy(
            record,
            RECORD_HEADER_SIZE + payloadSplit,
            second,
            RECORD_HEADER_SIZE,
            secondPayloadLen,
        )
        if (trailingLen > 0) {
            System.arraycopy(
                record,
                RECORD_HEADER_SIZE + recordLen,
                second,
                RECORD_HEADER_SIZE + secondPayloadLen,
                trailingLen,
            )
        }

        return first to second
    }

    /**
     * 평문 HTTP 요청 헤더에서 `Host:` 값의 정중앙 바이트 오프셋을 찾는다.
     * HTTP Host 헤더 기반 차단(warning.or.kr 리다이렉트 등) 회피용 TCP 분할 지점이다.
     */
    fun findHttpHostSplitIndex(headerBytes: ByteArray): Int? {
        val text = headerBytes.toString(Charsets.ISO_8859_1)
        val lower = text.lowercase()
        val markerIdx = lower.indexOf("\r\nhost:")
        if (markerIdx < 0) return null

        var valueStart = markerIdx + "\r\nhost:".length
        while (valueStart < text.length && (text[valueStart] == ' ' || text[valueStart] == '\t')) {
            valueStart++
        }
        var valueEnd = text.indexOf("\r\n", valueStart).let { if (it < 0) text.length else it }
        // 포트가 붙어 있으면 호스트명 구간만 자른다.
        val colonIdx = text.indexOf(':', valueStart)
        if (colonIdx in (valueStart + 1) until valueEnd) {
            valueEnd = colonIdx
        }
        if (valueEnd - valueStart < 2) return null
        return (valueStart + valueEnd) / 2
    }

    private fun u8(data: ByteArray, offset: Int): Int = data[offset].toInt() and 0xFF

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}
