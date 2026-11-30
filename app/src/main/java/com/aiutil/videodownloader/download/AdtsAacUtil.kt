package com.aiutil.videodownloader.download

/**
 * MPEG-TS·AAC 스트림의 ADTS 오디오 패킷 파서 및 타임스탬프 연속 보정 유틸리티.
 *
 * Android [android.media.MediaExtractor]로 TS 파일을 읽으면 오디오 샘플이:
 *  1) 7바이트(또는 CRC 포함 9바이트) ADTS 헤더가 벗겨지지 않은 채로 나오고,
 *  2) 하나의 PES 패킷 안에 여러 개의 ADTS 프레임(보통 4~8개)이 한 덩어리로 묶여 나온다.
 * 이를 그대로 [android.media.MediaMuxer]의 MP4(`mp4a`) 트랙에 넣으면 모든 재생기에서 소리가
 * 디코딩되지 않아 무음이 된다. 여기서 개별 순수 AAC 프레임으로 쪼개고 AudioSpecificConfig(`csd-0`)를 만든다.
 */
internal object AdtsAacUtil {

    private val SAMPLE_RATES = intArrayOf(
        96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
        24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
    )

    data class Header(
        val headerSize: Int,
        val frameLength: Int,
        val audioObjectType: Int,
        val sampleRateIndex: Int,
        val sampleRate: Int,
        val channelCount: Int,
    ) {
        val payloadLength: Int get() = frameLength - headerSize

        /** ISO/IEC 14496-3 2바이트 AudioSpecificConfig (`csd-0`). */
        fun buildCsd0(): ByteArray {
            val b0 = ((audioObjectType shl 3) or (sampleRateIndex ushr 1)) and 0xFF
            val b1 = (((sampleRateIndex and 0x01) shl 7) or ((channelCount and 0x0F) shl 3)) and 0xFF
            return byteArrayOf(b0.toByte(), b1.toByte())
        }
    }

    data class RawFrame(
        val offset: Int,
        val length: Int,
        val header: Header,
    )

    /**
     * [data]의 [offset] 위치가 유효한 ADTS 헤더인지 검사하고 파싱한다.
     * Raw AAC 프레임의 우연한 바이트 일치를 막기 위해 프레임 길이와 후속 Syncword까지 함께 확인한다.
     */
    fun parseHeader(data: ByteArray, offset: Int, limit: Int): Header? {
        if (offset < 0 || limit - offset < 7) return null
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        // 12비트 syncword(0xFFF) + layer(2비트)는 반드시 00이어야 한다.
        if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return null

        val protectionAbsent = b1 and 0x01
        val headerSize = if (protectionAbsent == 1) 7 else 9
        if (limit - offset < headerSize) return null

        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF
        val b4 = data[offset + 4].toInt() and 0xFF
        val b5 = data[offset + 5].toInt() and 0xFF

        val audioObjectType = ((b2 ushr 6) and 0x03) + 1
        val freqIndex = (b2 ushr 2) and 0x0F
        val sampleRate = SAMPLE_RATES.getOrNull(freqIndex) ?: return null
        val rawChannels = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
        val channelCount = if (rawChannels == 7) 8 else rawChannels.coerceAtLeast(1)

        val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 ushr 5) and 0x07)
        if (frameLength <= headerSize || offset + frameLength > limit) return null

        // 뒤에 바이트가 더 남아 있으면 다음 프레임 시작도 ADTS syncword(또는 0x00 패딩)인지 검증한다.
        val next = offset + frameLength
        if (next + 2 <= limit) {
            val nb0 = data[next].toInt() and 0xFF
            val nb1 = data[next + 1].toInt() and 0xFF
            val nextIsAdts = nb0 == 0xFF && (nb1 and 0xF6) == 0xF0
            val nextIsZeroPadding = nb0 == 0x00 && nb1 == 0x00
            if (!nextIsAdts && !nextIsZeroPadding) return null
        }

        return Header(
            headerSize = headerSize,
            frameLength = frameLength,
            audioObjectType = audioObjectType,
            sampleRateIndex = freqIndex,
            sampleRate = sampleRate,
            channelCount = channelCount,
        )
    }

    /**
     * 패킷 하나에서 모든 ADTS 프레임을 찾아 헤더를 제거한 순수 AAC 프레임 구간 목록을 돌려준다.
     * ADTS 패킷이 아니면(예: fMP4의 Raw AAC 샘플) null을 반환한다.
     */
    fun extractRawFrames(data: ByteArray, size: Int): List<RawFrame>? {
        val limit = size.coerceAtMost(data.size)
        var pos = skipId3Header(data, limit)
        val first = parseHeader(data, pos, limit) ?: return null

        val out = ArrayList<RawFrame>(8)
        out += RawFrame(pos + first.headerSize, first.payloadLength, first)
        pos += first.frameLength

        while (pos + 7 <= limit) {
            if ((data[pos].toInt() and 0xFF) == 0x00) break
            val header = parseHeader(data, pos, limit) ?: break
            out += RawFrame(pos + header.headerSize, header.payloadLength, header)
            pos += header.frameLength
        }
        return out
    }

    /** HLS `.aac` 오디오 조각 앞에 붙는 ID3v2 타임스탬프 태그를 건너뛴다. */
    private fun skipId3Header(data: ByteArray, limit: Int): Int {
        var offset = 0
        while (limit - offset >= 10 &&
            data[offset] == 'I'.code.toByte() &&
            data[offset + 1] == 'D'.code.toByte() &&
            data[offset + 2] == '3'.code.toByte()
        ) {
            val flags = data[offset + 5].toInt() and 0xFF
            val tagSize = ((data[offset + 6].toInt() and 0x7F) shl 21) or
                ((data[offset + 7].toInt() and 0x7F) shl 14) or
                ((data[offset + 8].toInt() and 0x7F) shl 7) or
                (data[offset + 9].toInt() and 0x7F)
            val footer = if ((flags and 0x10) != 0) 10 else 0
            val next = offset + 10 + tagSize + footer
            if (next >= limit) break
            offset = next
        }
        return offset
    }
}

/**
 * 트랙 하나의 타임스탬프(PTS)를 보정한다.
 *
 * 두 가지 상충하는 문제를 동시에 해결한다.
 *  1) H.264/HEVC B-프레임은 디코딩 순서(DTS)로 들어오므로 정상 스트림에서도 PTS가 수백 ms 범위에서
 *     앞뒤로 오간다. 이를 억지로 `previous + 1`로 덮어쓰면 CTTS가 깨져 영상이 극심하게 끊긴다.
 *  2) 반면 세그먼트를 이어 붙인 TS 스트림에서는 경계(#EXT-X-DISCONTINUITY 또는 세그먼트별 0초 리셋)마다
 *     PTS가 0으로 초기화되거나 크게 점프한다. 그대로 두면 변환이 실패하거나 뒷부분이 한 점에 뭉친다.
 *
 * 해결: B-프레임의 자연스러운 역전은 그대로 보존하고, 키프레임 역전이나 큰 폭의 시간 리셋·점프만
 * 불연속으로 감지해 시간축 오프셋을 평행 이동시킨다.
 */
internal class TrackTimeline(
    private val isVideo: Boolean,
    private val allowVideoReorder: Boolean = true,
    initialBaseOffsetUs: Long? = null,
) {
    private var initialized = false
    private var baseOffsetUs: Long = initialBaseOffsetUs ?: 0L
    private val hasPresetBase = initialBaseOffsetUs != null

    private var sectionStartRawUs: Long = 0L
    private var sectionMaxRawUs: Long = 0L
    private var lastRawUs: Long = 0L
    private var maxOutUs: Long = 0L
    private var lastOutUs: Long = -1L
    private var estimatedStepUs: Long = if (isVideo) DEFAULT_VIDEO_STEP_US else DEFAULT_AUDIO_STEP_US

    /** 동일 트랙 내 중복 PTS 충돌을 막기 위한 최근 출력 타임스탬프 창. */
    private val recentPtsRing = LongArray(RECENT_WINDOW) { Long.MIN_VALUE }
    private var ringCursor = 0

    var discontinuityCount: Int = 0
        private set

    /**
     * 원시 샘플 시각([rawTimeUs])을 출력 MP4 시각(µs)으로 변환한다.
     *
     * @return 출력할 PTS(>= 0). 첫 키프레임 이전의 Open-GOP RASL 프레임처럼 건너뛰어야 할 샘플이면 null.
     */
    fun adjust(rawTimeUs: Long, isSync: Boolean): Long? {
        val safeRaw = rawTimeUs.coerceAtLeast(0L)

        if (!initialized) {
            initialized = true
            if (!hasPresetBase) {
                baseOffsetUs = -safeRaw
            }
            sectionStartRawUs = safeRaw
            sectionMaxRawUs = safeRaw
            lastRawUs = safeRaw
            val out = (safeRaw + baseOffsetUs).coerceAtLeast(0L)
            recordOut(out)
            return out
        }

        if (isVideo) {
            // 현재 구간의 시작 키프레임보다 작은 PTS를 가진 초기 Open-GOP 리딩 B-프레임은
            // 이전 구간 참조 프레임이 없어 화면이 깨지거나 음수 오프셋을 만들므로 첫 구간에서 건너뛴다.
            if (discontinuityCount == 0 && safeRaw < sectionStartRawUs) {
                return null
            }

            val isDiscontinuity =
                safeRaw < sectionMaxRawUs - VIDEO_DISCONTINUITY_BACK_US ||
                    (isSync && safeRaw < sectionMaxRawUs - SYNC_BACK_TOLERANCE_US) ||
                    safeRaw > sectionMaxRawUs + MAX_FORWARD_JUMP_US

            if (isDiscontinuity) {
                discontinuityCount++
                baseOffsetUs = (maxOutUs + estimatedStepUs) - safeRaw
                sectionStartRawUs = safeRaw
                sectionMaxRawUs = safeRaw
            } else {
                if (safeRaw > sectionMaxRawUs) {
                    val forward = safeRaw - sectionMaxRawUs
                    if (forward in MIN_REASONABLE_STEP_US..MAX_REASONABLE_STEP_US) {
                        estimatedStepUs = forward
                    }
                    sectionMaxRawUs = safeRaw
                }
            }

            lastRawUs = safeRaw
            var out = (safeRaw + baseOffsetUs).coerceAtLeast(0L)
            if (!allowVideoReorder && out <= lastOutUs) {
                out = lastOutUs + 1L
            } else {
                while (containsRecent(out)) {
                    out += 1L
                }
            }
            recordOut(out)
            return out
        } else {
            // 오디오는 B-프레임이 없으므로 항상 단조증가다.
            val isDiscontinuity =
                safeRaw < lastRawUs - AUDIO_DISCONTINUITY_BACK_US ||
                    safeRaw > lastRawUs + MAX_FORWARD_JUMP_US

            if (isDiscontinuity) {
                discontinuityCount++
                baseOffsetUs = (maxOutUs + estimatedStepUs) - safeRaw
            } else if (safeRaw > lastRawUs) {
                val forward = safeRaw - lastRawUs
                if (forward in 5_000L..250_000L) {
                    estimatedStepUs = forward
                }
            }

            lastRawUs = safeRaw
            var out = (safeRaw + baseOffsetUs).coerceAtLeast(0L)
            if (out <= lastOutUs) {
                out = lastOutUs + 1L
            }
            recordOut(out)
            return out
        }
    }

    /** ADTS 패킷 하나에서 쪼개진 후속 오디오 프레임의 타임스탬프를 등록하고 겹침을 방지한다. */
    fun advanceSubFrame(targetPtsUs: Long): Long {
        val out = if (targetPtsUs <= lastOutUs) lastOutUs + 1L else targetPtsUs
        recordOut(out)
        return out
    }

    private fun recordOut(out: Long) {
        lastOutUs = out
        if (out > maxOutUs) maxOutUs = out
        recentPtsRing[ringCursor] = out
        ringCursor = (ringCursor + 1) % RECENT_WINDOW
    }

    private fun containsRecent(pts: Long): Boolean {
        for (v in recentPtsRing) {
            if (v == pts) return true
        }
        return false
    }

    companion object {
        private const val RECENT_WINDOW = 64
        private const val DEFAULT_VIDEO_STEP_US = 33_333L
        private const val DEFAULT_AUDIO_STEP_US = 21_333L
        private const val MIN_REASONABLE_STEP_US = 8_000L
        private const val MAX_REASONABLE_STEP_US = 100_000L

        /** B-프레임 재정렬 최대 폭(보통 40~250ms)을 충분히 넘는 역전만 불연속으로 본다. */
        private const val VIDEO_DISCONTINUITY_BACK_US = 800_000L

        /** 키프레임(IDR)은 이전 GOP의 최대 PTS보다 과거일 수 없으므로 짧은 세그먼트 리셋도 즉시 잡는다. */
        private const val SYNC_BACK_TOLERANCE_US = 40_000L

        /** 오디오는 B-프레임이 없으므로 150ms 이상 역전이면 리셋이다. */
        private const val AUDIO_DISCONTINUITY_BACK_US = 150_000L

        /** 10초 이상 비정상 점프는 PCR/PTS 불연속으로 보고 이어 붙인다. */
        private const val MAX_FORWARD_JUMP_US = 10_000_000L
    }
}
