package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.browser.VideoSniffer
import com.aiutil.videodownloader.model.MediaKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class AdtsAndTimelineTest {

    /** 7바이트 표준 ADTS 헤더(AAC-LC=2, 48kHz=index 3, Stereo=2, CRC 없음)를 만든다. */
    private fun buildAdtsFrame(payload: ByteArray): ByteArray {
        val fullLen = 7 + payload.size
        val profileMinus1 = 1 // AAC-LC (audioObjectType 2)
        val freqIdx = 3       // 48000 Hz
        val chanCfg = 2       // Stereo

        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte() // MPEG-4, layer 00, protection_absent=1
        header[2] = ((profileMinus1 shl 6) or (freqIdx shl 2) or (chanCfg ushr 2)).toByte()
        header[3] = (((chanCfg and 0x03) shl 6) or ((fullLen ushr 11) and 0x03)).toByte()
        header[4] = ((fullLen ushr 3) and 0xFF).toByte()
        header[5] = (((fullLen and 0x07) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()
        return header + payload
    }

    @Test
    fun `extractRawFrames splits multi-frame PES packet, strips 7-byte ADTS headers, and builds csd0`() {
        val payloads = (0 until 7).map { idx ->
            ByteArray(120 + idx) { (idx + it).toByte() }
        }
        val pes = ByteArrayOutputStream().apply {
            payloads.forEach { write(buildAdtsFrame(it)) }
        }.toByteArray()

        val frames = AdtsAacUtil.extractRawFrames(pes, pes.size)
        assertNotNull(frames)
        assertEquals(7, frames!!.size)

        frames.forEachIndexed { idx, frame ->
            assertEquals(48_000, frame.header.sampleRate)
            assertEquals(2, frame.header.channelCount)
            // AAC-LC(2), 48kHz(3), Stereo(2) -> AudioSpecificConfig 0x11 0x90
            assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), frame.header.buildCsd0())
            val extracted = pes.copyOfRange(frame.offset, frame.offset + frame.length)
            assertArrayEquals(payloads[idx], extracted)
        }
    }

    @Test
    fun `extractRawFrames skips leading ID3v2 timestamp tag on HLS aac segment`() {
        val id3Body = ByteArray(20) { 0x42 }
        val id3Header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
            0x04, 0x00, 0x00,
            0x00, 0x00, 0x00, 20,
        )
        val rawPayload = ByteArray(96) { 0x5A }
        val packet = id3Header + id3Body + buildAdtsFrame(rawPayload)

        val frames = AdtsAacUtil.extractRawFrames(packet, packet.size)
        assertNotNull(frames)
        assertEquals(1, frames!!.size)
        val extracted = packet.copyOfRange(frames[0].offset, frames[0].offset + frames[0].length)
        assertArrayEquals(rawPayload, extracted)
    }

    @Test
    fun `extractRawFrames returns null for plain raw AAC payload`() {
        val rawAac = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C, 0x00, 0x55, 0xAA.toByte())
        assertNull(AdtsAacUtil.extractRawFrames(rawAac, rawAac.size))
    }

    @Test
    fun `TrackTimeline preserves natural B-frame PTS reordering without collapsing to +1us`() {
        val timeline = TrackTimeline(isVideo = true, allowVideoReorder = true)
        // 디코딩 순서(DTS): I0(0ms), P3(120ms), B1(40ms), B2(80ms), P6(240ms), B4(160ms), B5(200ms)
        val inputs = listOf(
            0L to true,
            120_000L to false,
            40_000L to false,
            80_000L to false,
            240_000L to false,
            160_000L to false,
            200_000L to false,
        )
        val outputs = inputs.map { (pts, sync) -> timeline.adjust(pts, sync) }
        assertEquals(
            listOf<Long?>(0L, 120_000L, 40_000L, 80_000L, 240_000L, 160_000L, 200_000L),
            outputs,
        )
        assertEquals(0, timeline.discontinuityCount)
    }

    @Test
    fun `TrackTimeline seamlessly shifts offset when segment PTS resets to zero`() {
        val timeline = TrackTimeline(isVideo = true, allowVideoReorder = true)
        // 첫 세그먼트: 0ms ~ 4,000ms
        assertEquals(0L, timeline.adjust(0L, isSync = true))
        assertEquals(40_000L, timeline.adjust(40_000L, isSync = false))
        assertEquals(4_000_000L, timeline.adjust(4_000_000L, isSync = false))

        // 두 번째 세그먼트가 PTS=0으로 리셋됨
        val seg2Start = timeline.adjust(0L, isSync = true)!!
        val seg2Next = timeline.adjust(40_000L, isSync = false)!!
        assertEquals(1, timeline.discontinuityCount)
        assertTrue("리셋 이후 PTS가 이전 최대값 뒤에 자연스럽게 이어져야 한다", seg2Start > 4_000_000L)
        assertEquals(40_000L, seg2Next - seg2Start)
    }

    @Test
    fun `sanitizeTsSegment strips fake JPEG header before 188-byte MPEG-TS packets`() {
        val fakeJpegHeader = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
        )
        val tsPackets = ByteArray(188 * 4) { idx ->
            if (idx % 188 == 0) 0x47.toByte() else (idx and 0x7F).toByte()
        }
        val trailingGarbage = byteArrayOf(0x99.toByte(), 0x88.toByte(), 0x77.toByte())
        val disguised = fakeJpegHeader + tsPackets + trailingGarbage

        val (cleaned, stripped) = HlsDownloader.sanitizeTsSegment(disguised)
        assertEquals(fakeJpegHeader.size + trailingGarbage.size, stripped)
        assertArrayEquals(tsPackets, cleaned)
    }

    @Test
    fun `sniffMagicKind detects EXTM3U, MP4 ftyp, and WebM EBML signatures`() {
        assertEquals(
            MediaKind.HLS,
            VideoSniffer.sniffMagicKind("#EXTM3U\n#EXT-X-VERSION:3".toByteArray()),
        )
        assertEquals(
            MediaKind.MP4,
            VideoSniffer.sniffMagicKind(
                byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
            ),
        )
        assertEquals(
            MediaKind.MP4,
            VideoSniffer.sniffMagicKind(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01)),
        )
    }
}
