package com.aiutil.videodownloader.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageFilterTest {

    @Test
    fun `normalizeLangCode normalizes yue and regional tags`() {
        assertEquals("zh", LanguageFilter.normalizeLangCode("<|yue|>"))
        assertEquals("zh", LanguageFilter.normalizeLangCode("zh-CN"))
        assertEquals("ja", LanguageFilter.normalizeLangCode("<|ja|>"))
        assertEquals("en", LanguageFilter.normalizeLangCode("en_US"))
        assertEquals("ko", LanguageFilter.normalizeLangCode("<|ko|>"))
    }

    @Test
    fun `only ja zh en are allowed source languages`() {
        assertTrue(LanguageFilter.isAllowedSourceLanguage("ja"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("zh"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("yue"))
        assertTrue(LanguageFilter.isAllowedSourceLanguage("en"))

        assertFalse(LanguageFilter.isAllowedSourceLanguage("ko"))
        assertFalse(LanguageFilter.isAllowedSourceLanguage("es"))
        assertFalse(LanguageFilter.isAllowedSourceLanguage("fr"))
        assertFalse(LanguageFilter.isAllowedSourceLanguage(""))
    }

    @Test
    fun `stripSenseVoiceTags removes control tokens and collapses whitespace`() {
        val raw = "<|ja|><|NEUTRAL|><|Speech|><|withitn|> こんにちは   世界！"
        assertEquals("こんにちは 世界！", LanguageFilter.stripSenseVoiceTags(raw))
    }

    @Test
    fun `parseSenseVoiceLang uses tag or unicode fallback`() {
        assertEquals("ja", LanguageFilter.parseSenseVoiceLang("<|ja|>", "こんにちは"))
        assertEquals("ko", LanguageFilter.parseSenseVoiceLang("", "안녕하세요 반갑습니다"))
        assertEquals("zh", LanguageFilter.parseSenseVoiceLang("<|yue|>", "你好世界"))
        assertEquals("ja", LanguageFilter.parseSenseVoiceLang("<|ko|>", "<|ko|>おはようございます"))
        assertEquals("en", LanguageFilter.parseSenseVoiceLang("<|ko|>", "<|ko|>Hello everyone"))
    }

    @Test
    fun `shouldSkipVideoEarly skips when first 4 samples have no ja zh en`() {
        assertFalse(LanguageFilter.shouldSkipVideoEarly(listOf("ko", "ko", "ko"), minSamples = 4))
        assertTrue(LanguageFilter.shouldSkipVideoEarly(listOf("ko", "ko", "es", "ko"), minSamples = 4))
        assertFalse(LanguageFilter.shouldSkipVideoEarly(listOf("ko", "ja", "ko", "ko"), minSamples = 4))
    }
}
