package com.aiutil.videodownloader.ai

import com.aiutil.videodownloader.download.InlineSubtitleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleUtilTest {

    @Test
    fun `parseVttOrSrt parses WebVTT cues and strips HTML tags`() {
        val vtt = """
            WEBVTT

            00:01.500 --> 00:04.200
            <b>Hello</b> world

            01:02:03.100 --> 01:02:05.000
            Second line
        """.trimIndent()

        val cues = SubtitleUtil.parseVttOrSrt(vtt)
        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4200L, cues[0].endMs)
        assertEquals("Hello world", cues[0].originalText)
        assertEquals(3723100L, cues[1].startMs)
        assertEquals(3725000L, cues[1].endMs)
    }

    @Test
    fun `toSrt formats translated cues in standard SRT format`() {
        val cues = listOf(
            SubtitleCue(1, 1500L, 4200L, "Hello", "안녕하세요"),
            SubtitleCue(2, 5000L, 7000L, "Bye", "안녕히 가세요"),
        )
        val srt = SubtitleUtil.toSrt(cues, useTranslated = true)
        assertTrue(srt.contains("00:00:01,500 --> 00:00:04,200"))
        assertTrue(srt.contains("안녕하세요"))
        assertTrue(srt.contains("00:00:05,000 --> 00:00:07,000"))
        assertTrue(srt.contains("안녕히 가세요"))
    }

    @Test
    fun `parseAny parses ASS subtitles and strips override tags and drawings`() {
        val ass = """
            [Script Info]
            Title: Sample Anime
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.50,0:00:08.00,Default,,0,0,0,,{\pos(640,680)}앗, 정말?\N너무 맛있겠다!
            Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\p1}m 0 0 l 100 0 100 100{\p0}
            Dialogue: 0,0:00:02.00,0:00:04.25,Default,,0,0,0,,캠핑 가자, 린!
        """.trimIndent()

        val cues = SubtitleUtil.parseAny(ass)
        assertEquals(2, cues.size)
        assertEquals(2000L, cues[0].startMs)
        assertEquals(4250L, cues[0].endMs)
        assertEquals("캠핑 가자, 린!", cues[0].originalText)
        assertEquals(5500L, cues[1].startMs)
        assertEquals("앗, 정말?\n너무 맛있겠다!", cues[1].originalText)
        assertTrue(SubtitleUtil.looksLikeKorean(cues))
    }

    @Test
    fun `parseAny parses SAMI subtitles and skips blank sync markers`() {
        val smi = """
            <SAMI>
            <BODY>
            <SYNC Start=1000><P Class=KRCC>첫 번째 대사<br>둘째 줄
            <SYNC Start=3500><P Class=KRCC>&nbsp;
            <SYNC Start=5000><P Class=KRCC>두 번째 대사
            <SYNC Start=7500><P Class=KRCC>&nbsp;
            </BODY>
            </SAMI>
        """.trimIndent()

        val cues = SubtitleUtil.parseAny(smi)
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3500L, cues[0].endMs)
        assertEquals("첫 번째 대사\n둘째 줄", cues[0].originalText)
        assertEquals(5000L, cues[1].startMs)
        assertEquals(7500L, cues[1].endMs)
        assertEquals("두 번째 대사", cues[1].originalText)
        assertTrue(SubtitleUtil.looksLikeKorean(cues))
    }

    @Test
    fun `InlineSubtitleRegistry prioritizes Korean full subtitle over foreign track`() {
        InlineSubtitleRegistry.clearForTest()
        val page = "https://toki39.com/anime/7207/1"
        val enVtt = """
            WEBVTT

            00:01.000 --> 00:02.000
            Hello there

            00:03.000 --> 00:04.000
            How are you?
        """.trimIndent()
        val koVtt = """
            WEBVTT

            00:01.000 --> 00:02.000
            앗, 정말?

            00:03.000 --> 00:04.000
            맛있겠다!
        """.trimIndent()

        InlineSubtitleRegistry.registerText(enVtt, "https://cdn.example/en.vtt", page, "en", "fetch")
        val ko = InlineSubtitleRegistry.registerText(koVtt, "https://cdn.example/ko.vtt", page, "", "fetch")
        assertNotNull(ko)
        assertTrue(ko!!.isKorean)

        val best = InlineSubtitleRegistry.bestForPage(page)
        assertNotNull(best)
        assertEquals("https://cdn.example/ko.vtt", best!!.url)
        assertFalse(SubtitleUtil.looksLikeKorean(SubtitleUtil.parseAny(enVtt)))
    }

    @Test
    fun `InlineSubtitleRegistry ignores seekbar thumbnail sprite VTT tracks`() {
        InlineSubtitleRegistry.clearForTest()
        val page = "https://example.com/watch/1"
        val spriteVtt = """
            WEBVTT

            00:00.000 --> 00:05.000
            sprite_01.jpg#xywh=0,0,160,90

            00:05.000 --> 00:10.000
            sprite_01.jpg#xywh=160,0,160,90
        """.trimIndent()

        assertFalse(InlineSubtitleRegistry.looksLikeSubtitleUrl("https://cdn.example/thumbnails.vtt"))
        val byUrl = InlineSubtitleRegistry.registerText(
            rawText = spriteVtt,
            rawSourceUrl = "https://cdn.example/thumbnails.vtt",
            pageUrl = page,
        )
        val byContent = InlineSubtitleRegistry.registerText(
            rawText = spriteVtt,
            rawSourceUrl = "https://cdn.example/track.vtt",
            pageUrl = page,
        )
        assertEquals(null, byUrl)
        assertEquals(null, byContent)
        assertEquals(null, InlineSubtitleRegistry.bestForPage(page))
    }
}
