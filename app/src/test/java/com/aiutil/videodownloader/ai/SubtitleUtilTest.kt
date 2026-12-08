package com.aiutil.videodownloader.ai

import org.junit.Assert.assertEquals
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
}
