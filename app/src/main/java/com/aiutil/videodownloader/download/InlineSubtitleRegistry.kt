package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.App
import com.aiutil.videodownloader.ai.SubtitleUtil
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 웹 페이지 플레이어가 불러온 자막(`<track>`, `video.textTracks`, XHR/fetch/Blob `.vtt`/`.srt`/`.ass`/`.smi`)을
 * 페이지별로 보관하는 저장소.
 *
 * 영상 다운로드 시 별도 AI 음성인식 없이도 웹 플레이어의 원본 한국어 자막을 그대로 `.ko.srt`로
 * 함께 저장하거나, 외국어 웹 자막을 빠르게 번역해 저장할 수 있게 한다.
 */
object InlineSubtitleRegistry {

    private const val INLINE_MARKER = "/__vdl_sub__/"
    private const val MIN_CUES_TO_CAPTURE = 2

    data class CapturedSubtitle(
        val url: String,
        val pageUrl: String,
        val srtText: String,
        val cueCount: Int,
        val isKorean: Boolean,
        val langHint: String?,
        val sourceHint: String,
        val capturedAt: Long = System.currentTimeMillis(),
    )

    private val byUrl = ConcurrentHashMap<String, CapturedSubtitle>()
    private val byPage = ConcurrentHashMap<String, MutableList<CapturedSubtitle>>()

    /**
     * 원문 자막 텍스트(VTT/SRT/ASS/SMI)를 파싱·정규화해 등록한다.
     * 유효한 대사가 2줄 이상이면 등록된 대표 URL을 반환하고, 아니면 null을 반환한다.
     */
    fun registerText(
        rawText: String,
        rawSourceUrl: String,
        pageUrl: String,
        langHint: String? = null,
        sourceHint: String = "web",
    ): CapturedSubtitle? {
        val cues = SubtitleUtil.parseAny(rawText)
        if (cues.size < MIN_CUES_TO_CAPTURE) return null

        val srt = SubtitleUtil.toSrt(cues, useTranslated = false)
        if (srt.isBlank()) return null

        val normLang = normalizeLang(langHint)
        val isKorean = normLang == "ko" || SubtitleUtil.looksLikeKorean(cues)

        val keyUrl = if (
            (rawSourceUrl.startsWith("http://", true) || rawSourceUrl.startsWith("https://", true)) &&
            normalizePageKey(rawSourceUrl) != normalizePageKey(pageUrl)
        ) {
            rawSourceUrl
        } else {
            val host = hostOf(pageUrl).ifBlank { "inline.local" }
            val hash = sha1Hex(srt).take(16)
            "https://$host$INLINE_MARKER$hash.srt"
        }

        val entry = CapturedSubtitle(
            url = keyUrl,
            pageUrl = pageUrl,
            srtText = srt,
            cueCount = cues.size,
            isKorean = isKorean,
            langHint = normLang ?: if (isKorean) "ko" else null,
            sourceHint = sourceHint,
        )

        byUrl[keyUrl] = entry
        persistToDisk(keyUrl, srt)

        val pageKey = normalizePageKey(pageUrl)
        if (pageKey.isNotEmpty()) {
            val list = byPage.computeIfAbsent(pageKey) { java.util.Collections.synchronizedList(mutableListOf()) }
            synchronized(list) {
                list.removeAll { it.url == keyUrl || (it.cueCount == entry.cueCount && it.srtText == entry.srtText) }
                list.add(entry)
                while (list.size > 12) list.removeAt(0)
            }
        }
        return entry
    }

    /**
     * 아직 본문은 받지 않았지만 `<track src>` 등에서 발견된 자막 URL을 페이지 후보로 등록한다.
     * 이미 같은 URL에 본문이 등록되어 있으면 덮어쓰지 않는다.
     */
    fun registerUrlCandidate(
        subtitleUrl: String,
        pageUrl: String,
        langHint: String? = null,
        sourceHint: String = "track",
    ): CapturedSubtitle? {
        if (!subtitleUrl.startsWith("http://", true) && !subtitleUrl.startsWith("https://", true)) {
            return null
        }
        byUrl[subtitleUrl]?.takeIf { it.cueCount > 0 }?.let { return it }

        val normLang = normalizeLang(langHint) ?: inferLangFromUrl(subtitleUrl)
        val entry = CapturedSubtitle(
            url = subtitleUrl,
            pageUrl = pageUrl,
            srtText = "",
            cueCount = 0,
            isKorean = normLang == "ko",
            langHint = normLang,
            sourceHint = sourceHint,
        )
        byUrl.putIfAbsent(subtitleUrl, entry)
        val pageKey = normalizePageKey(pageUrl)
        if (pageKey.isNotEmpty()) {
            val list = byPage.computeIfAbsent(pageKey) { java.util.Collections.synchronizedList(mutableListOf()) }
            synchronized(list) {
                if (list.none { it.url == subtitleUrl }) {
                    list.add(entry)
                    while (list.size > 12) list.removeAt(0)
                }
            }
        }
        return entry
    }

    /** 해당 페이지에서 포착된 자막 중 가장 적합한 하나를 고른다 (본문 확보 > 한국어 > 대사 수 많음 > 최신). */
    fun bestForPage(pageUrl: String?): CapturedSubtitle? {
        val pageKey = normalizePageKey(pageUrl.orEmpty())
        if (pageKey.isEmpty()) return null
        val list = byPage[pageKey] ?: return null
        return synchronized(list) {
            list.maxWithOrNull(
                compareBy<CapturedSubtitle>(
                    { if (it.cueCount > 0) 1 else 0 },
                    { if (it.isKorean) 1 else 0 },
                    { it.cueCount },
                    { it.capturedAt },
                )
            )
        }
    }

    fun listForPage(pageUrl: String?): List<CapturedSubtitle> {
        val pageKey = normalizePageKey(pageUrl.orEmpty())
        if (pageKey.isEmpty()) return emptyList()
        val list = byPage[pageKey] ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun get(url: String): CapturedSubtitle? = byUrl[url]

    /** 이미 메모리나 디스크에 확보된 자막 본문(SRT)을 돌려준다. */
    fun getSrtText(url: String): String? {
        byUrl[url]?.srtText?.takeIf { it.isNotBlank() }?.let { return it }
        return loadFromDisk(url)?.takeIf { it.isNotBlank() }
    }

    fun isInlineUrl(url: String): Boolean = INLINE_MARKER in url

    fun looksLikeSubtitleUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        val ext = clean.substringAfterLast('.', "")
        return ext in SUBTITLE_EXTENSIONS
    }

    private fun normalizeLang(raw: String?): String? {
        val v = raw?.trim()?.lowercase().orEmpty()
        if (v.isEmpty()) return null
        return when {
            v.startsWith("ko") || v.contains("kor") || v.contains("한국") || v.contains("한글") -> "ko"
            v.startsWith("ja") || v.startsWith("jp") || v.contains("일본") -> "ja"
            v.startsWith("zh") || v.startsWith("cn") || v.contains("중국") -> "zh"
            v.startsWith("en") || v.contains("eng") || v.contains("영어") -> "en"
            else -> v.substringBefore('-').take(5)
        }
    }

    private fun inferLangFromUrl(url: String): String? {
        val lower = url.lowercase()
        return when {
            Regex("""[._/-](ko|kor|kr)(?:[._/-]|$)""").containsMatchIn(lower) -> "ko"
            Regex("""[._/-](ja|jpn|jp)(?:[._/-]|$)""").containsMatchIn(lower) -> "ja"
            Regex("""[._/-](zh|chs|cht|cn)(?:[._/-]|$)""").containsMatchIn(lower) -> "zh"
            Regex("""[._/-](en|eng)(?:[._/-]|$)""").containsMatchIn(lower) -> "en"
            else -> null
        }
    }

    private fun normalizePageKey(url: String): String =
        url.trim().substringBefore('#').trimEnd('/')

    private fun hostOf(url: String): String = runCatching {
        java.net.URL(url).host
    }.getOrDefault("")

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun storageFileFor(url: String): File? = runCatching {
        val dir = File(App.instance.filesDir, "inline_subtitles")
        dir.mkdirs()
        File(dir, "${sha1Hex(url)}.srt")
    }.getOrNull()

    private fun persistToDisk(url: String, srt: String) {
        val file = storageFileFor(url) ?: return
        runCatching { file.writeText(srt, Charsets.UTF_8) }
    }

    private fun loadFromDisk(url: String): String? {
        val file = storageFileFor(url) ?: return null
        if (!file.exists()) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    internal fun clearForTest() {
        byUrl.clear()
        byPage.clear()
    }

    private val SUBTITLE_EXTENSIONS = setOf("vtt", "srt", "ass", "ssa", "smi")
}
