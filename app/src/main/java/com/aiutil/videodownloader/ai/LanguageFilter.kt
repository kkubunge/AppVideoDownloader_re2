package com.aiutil.videodownloader.ai

import java.util.Locale

/**
 * AI 번역 대상 언어 정책:
 * 일본어(ja), 중국어(zh), 영어(en)만 한국어(ko)로 번역하고
 * 한국어 및 기타 언어는 모두 스킵한다.
 */
object LanguageFilter {

    val ALLOWED_SOURCE_LANGS: Set<String> = setOf("ja", "zh", "en")

    private val SENSE_VOICE_TAG_REGEX = Regex("""<\|[^|>]+\|>""")
    private val SENSE_VOICE_LANG_REGEX = Regex("""<\|(ja|zh|en|ko|yue|nospeech)\|>""", RegexOption.IGNORE_CASE)

    /** 언어 코드를 표준 ISO 639-1(`ja`, `zh`, `en`, `ko`) 형태로 정규화한다. */
    fun normalizeLangCode(code: String?): String {
        val raw = code.orEmpty()
            .trim()
            .removePrefix("<|")
            .removeSuffix("|>")
            .lowercase(Locale.US)
        if (raw.isBlank() || raw == "und" || raw == "auto" || raw == "nospeech") return ""
        val base = raw.substringBefore('-').substringBefore('_')
        return when (base) {
            "yue", "cmn", "wuu", "zho" -> "zh"
            "jpn" -> "ja"
            "eng" -> "en"
            "kor" -> "ko"
            else -> base
        }
    }

    fun isAllowedSourceLanguage(langCode: String?): Boolean {
        val norm = normalizeLangCode(langCode)
        return norm in ALLOWED_SOURCE_LANGS
    }

    /** SenseVoice 제어 토큰(`<|ja|>`, `<|NEUTRAL|>` 등)을 제거해 순수 대사만 남긴다. */
    fun stripSenseVoiceTags(rawText: String): String {
        return SENSE_VOICE_TAG_REGEX.replace(rawText, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    /**
     * SenseVoice의 `result.lang` 및 원문 텍스트에서 발화 언어를 판별한다.
     * `yue`(광둥어)는 `zh`로 정규화한다.
     */
    fun parseSenseVoiceLang(rawLang: String?, rawText: String): String {
        val clean = stripSenseVoiceTags(rawText)
        val byUnicode = inferLangFromUnicode(clean)
        val fromField = normalizeLangCode(rawLang).takeIf { it.isNotEmpty() && it != "nospeech" }
        val fromTag = SENSE_VOICE_LANG_REGEX.find(rawText)?.let {
            normalizeLangCode(it.groupValues[1]).takeIf { c -> c.isNotEmpty() && c != "nospeech" }
        }
        val modelLang = fromField ?: fromTag ?: ""

        if (byUnicode == "ja" || byUnicode == "ko" || byUnicode == "en") {
            return byUnicode
        }
        if (byUnicode == "zh") {
            return if (modelLang == "ja") "ja" else "zh"
        }
        return modelLang
    }

    /** 유니코드 문자 분포 기반 보조 언어 판별. */
    fun inferLangFromUnicode(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return ""
        val total = letters.length.toFloat()

        val hangul = letters.count { it in '\uAC00'..'\uD7A3' || it in '\u1100'..'\u11FF' || it in '\u3130'..'\u318F' }
        if (hangul / total >= 0.30f) return "ko"

        val kana = letters.count { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' || it in '\u31F0'..'\u31FF' }
        if (kana / total >= 0.12f) return "ja"

        val cjk = letters.count { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }
        if (cjk / total >= 0.30f) return "zh"

        val latin = letters.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (latin / total >= 0.60f) return "en"

        return ""
    }

    /**
     * 영상 앞부분 유효 발화 샘플에서 허용 언어(`ja`, `zh`, `en`)가 하나도 나오지 않으면
     * 한국어 또는 미지원 언어 영상으로 보고 조기 스킵 여부를 반환한다.
     */
    fun shouldSkipVideoEarly(detectedLangs: List<String>, minSamples: Int = 8): Boolean {
        val valid = detectedLangs.map(::normalizeLangCode).filter { it.isNotEmpty() }
        if (valid.size < minSamples) return false
        return valid.none { it in ALLOWED_SOURCE_LANGS }
    }
}
