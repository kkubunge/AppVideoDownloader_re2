package com.aiutil.videodownloader.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3u8ParserTest {

    @Test
    fun `parseMaster matches audio rendition group and sorts by bandwidth descending`() {
        val baseUrl = "https://video.example.com/amplify_video/1890001234567/pl/master.m3u8"
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-high",NAME="Korean, Main",DEFAULT=NO,URI="/amplify_video/1890001234567/aud/mp4a/128000/alt.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio-high",NAME="Original",DEFAULT=YES,URI="/amplify_video/1890001234567/aud/mp4a/128000/main.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=832000,RESOLUTION=480x854,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="audio-high"
            /amplify_video/1890001234567/vid/avc1/480x854/low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2176000,RESOLUTION=720x1280,CODECS="avc1.640020,mp4a.40.2",AUDIO="audio-high"
            /amplify_video/1890001234567/vid/avc1/720x1280/high.m3u8
        """.trimIndent()

        assertTrue(M3u8Parser.isMaster(playlist))

        val variants = M3u8Parser.parseMaster(playlist, baseUrl)
        assertEquals(2, variants.size)

        val highest = variants[0]
        assertEquals(2176000L, highest.bandwidth)
        assertEquals(720, highest.width)
        assertEquals(1280, highest.height)
        assertEquals("1280p", highest.label)
        assertEquals(
            "https://video.example.com/amplify_video/1890001234567/vid/avc1/720x1280/high.m3u8",
            highest.url,
        )
        assertEquals(
            "https://video.example.com/amplify_video/1890001234567/aud/mp4a/128000/main.m3u8",
            highest.audioUrl,
        )

        val lowest = variants[1]
        assertEquals(832000L, lowest.bandwidth)
        assertEquals(
            "https://video.example.com/amplify_video/1890001234567/aud/mp4a/128000/main.m3u8",
            lowest.audioUrl,
        )
    }

    @Test
    fun `parseMedia extracts segments, AES-128 key, fMP4 init map, and VOD flag`() {
        val baseUrl = "https://cdn.example.com/streams/12345/media.m3u8"
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example.com/k.key",IV=0x0000000000000000000000000000000A
            #EXTINF:4.5,
            seg_10.m4s
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:3.5,
            seg_11.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        assertFalse(M3u8Parser.isMaster(playlist))

        val parsed = M3u8Parser.parseMedia(playlist, baseUrl)
        assertFalse(parsed.isLive)
        assertEquals("https://cdn.example.com/streams/12345/init.mp4", parsed.initSegmentUrl)
        assertEquals(8.0, parsed.totalDurationSec, 0.001)
        assertEquals(2, parsed.segments.size)

        val first = parsed.segments[0]
        assertEquals("https://cdn.example.com/streams/12345/seg_10.m4s", first.url)
        assertEquals(10L, first.sequence)
        assertEquals(4.5, first.durationSec, 0.001)
        assertEquals("AES-128", first.key?.method)
        assertEquals("https://keys.example.com/k.key", first.key?.keyUrl)
        assertEquals("0x0000000000000000000000000000000A", first.key?.ivHex)

        val second = parsed.segments[1]
        assertEquals("https://cdn.example.com/streams/12345/seg_11.m4s", second.url)
        assertEquals(11L, second.sequence)
        assertNull(second.key)
    }

    @Test
    fun `parseMedia marks playlist without ENDLIST as live`() {
        val baseUrl = "https://live.example.com/stream.m3u8"
        val playlist = """
            #EXTM3U
            #EXTINF:2.0,
            chunk1.ts
            #EXTINF:2.0,
            chunk2.ts
        """.trimIndent()

        val parsed = M3u8Parser.parseMedia(playlist, baseUrl)
        assertTrue(parsed.isLive)
        assertNull(parsed.initSegmentUrl)
        assertEquals(2, parsed.segments.size)
    }

    @Test
    fun `parseMedia removes short foreign ad discontinuity section while keeping main segments`() {
        val baseUrl = "https://jpxm3u8.com/20261127/93c4df6925c962d7/index.m3u8"
        val sb = StringBuilder()
        sb.appendLine("#EXTM3U")
        sb.appendLine("#EXT-X-VERSION:3")
        sb.appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"")
        // 본편 전반부 10개 (50초)
        for (i in 1..10) {
            sb.appendLine("#EXTINF:5.0,")
            sb.appendLine("seg_%03d.jpg".format(i))
        }
        // 다른 경로·비암호화로 끼어든 10초짜리 광고 2개
        sb.appendLine("#EXT-X-DISCONTINUITY")
        sb.appendLine("#EXT-X-KEY:METHOD=NONE")
        sb.appendLine("#EXTINF:5.0,")
        sb.appendLine("https://ads.example.org/promo/ad_1.ts")
        sb.appendLine("#EXTINF:5.0,")
        sb.appendLine("https://ads.example.org/promo/ad_2.ts")
        // 본편 후반부 10개 (50초, 총 본편 100초)
        sb.appendLine("#EXT-X-DISCONTINUITY")
        sb.appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"")
        for (i in 11..20) {
            sb.appendLine("#EXTINF:5.0,")
            sb.appendLine("seg_%03d.jpg".format(i))
        }
        sb.appendLine("#EXT-X-ENDLIST")

        val parsed = M3u8Parser.parseMedia(sb.toString(), baseUrl)
        assertEquals(2, parsed.discontinuityCount)
        assertEquals(2, parsed.skippedAdSegments)
        assertEquals(20, parsed.segments.size)
        assertEquals(100.0, parsed.totalDurationSec, 0.001)
        assertTrue(parsed.segments.all { it.url.endsWith(".jpg") })
    }

    @Test
    fun `InlinePlaylistRegistry stores decrypted Blob M3U8 and preserves data URI AES key`() {
        InlinePlaylistRegistry.clearMemoryForTest()
        val pageUrl = "https://yaskorea01.tv/premium/?_Action=items&items_id=28"
        val inlineKeyUri = "data:text/plain;base64,MDAxMTIyMzM0NDU1NjY3Nw=="
        val blobM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=AES-128,URI="$inlineKeyUri"
            #EXTINF:5.0,
            https://jkyuilkgjh88788.com/C3079C72813F445997DBFCF14A1C8855/d762a9648c86af04_0001.jpg
            #EXTINF:5.0,
            https://jkyuilkgjh88788.com/C3079C72813F445997DBFCF14A1C8855/d762a9648c86af04_0002.jpg
            #EXT-X-ENDLIST
        """.trimIndent()

        // 하위 화질이 전부 blob: 인 껍데기 마스터는 무시해야 한다.
        val shellMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080
            blob:https://yaskorea01.tv/sub-variant-uuid
        """.trimIndent()
        assertNull(InlinePlaylistRegistry.register(shellMaster, pageUrl, pageUrl))

        val registeredUrl = InlinePlaylistRegistry.register(blobM3u8, pageUrl, pageUrl)
        assertNotNull(registeredUrl)
        assertTrue(registeredUrl!!.startsWith("https://jkyuilkgjh88788.com/__vdl_inline__/"))
        assertTrue(InlinePlaylistRegistry.isInlineUrl(registeredUrl))

        val entry = InlinePlaylistRegistry.get(registeredUrl)
        assertNotNull(entry)
        val media = M3u8Parser.parseMedia(entry!!.text, entry.baseUrl)
        assertEquals(2, media.segments.size)
        assertEquals(inlineKeyUri, media.segments[0].key?.keyUrl)
    }

    @Test
    fun `parseMaster links subtitle rendition to variants`() {
        val baseUrl = "https://cdn.example.com/hls/master.m3u8"
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Japanese",LANGUAGE="ja",DEFAULT=YES,URI="sub_ja.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Spanish",LANGUAGE="es",DEFAULT=NO,URI="sub_es.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720,SUBTITLES="subs"
            720p/index.m3u8
        """.trimIndent()

        val variants = M3u8Parser.parseMaster(playlist, baseUrl)
        assertEquals(1, variants.size)
        assertEquals("https://cdn.example.com/hls/sub_ja.m3u8", variants[0].subtitleUrl)
        assertEquals("ja", variants[0].subtitleLang)
    }
}
