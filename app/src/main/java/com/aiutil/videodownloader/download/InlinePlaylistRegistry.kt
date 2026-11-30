package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.App
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * JS(Blob 생성자, XHR/fetch 응답 본문, hls.js 메모리 등)에서 직접 포착한 `#EXTM3U` 본문 저장소.
 *
 * 최근 스트리밍 사이트 중에는 플레이리스트 주소를 네트워크에 노출하지 않고 암호화된 데이터를 받아
 * 브라우저 안에서 복호화한 뒤 `new Blob(["#EXTM3U..."])`로 재생하거나, 일회용 토큰·POST 요청·
 * `.jpg` 위장 주소로 내려주는 곳이 많다.
 * 브라우저가 이미 손에 넣은 플레이리스트 본문을 메모리와 앱 저장소에 보관해 두면 재요청 실패나
 * 만료 없이 세그먼트를 그대로 내려받을 수 있다.
 */
object InlinePlaylistRegistry {

    private const val INLINE_MARKER = "/__vdl_inline__/"

    data class Entry(val text: String, val baseUrl: String)

    private val memory = ConcurrentHashMap<String, Entry>()

    /**
     * 포착한 `#EXTM3U` 본문을 등록하고 다운로드·감지 목록에 쓸 대표 URL을 돌려준다.
     * 사용할 수 없는 플레이리스트(예: 하위 항목이 전부 `blob:`뿐인 껍데기 마스터)면 null을 반환한다.
     */
    fun register(
        rawText: String,
        rawBaseUrl: String,
        pageUrl: String,
    ): String? {
        val text = rawText.trim()
        if (!text.contains("#EXTM3U")) return null

        val effectiveBase = rawBaseUrl
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: pageUrl.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: "https://inline.local/"

        if (M3u8Parser.isMaster(text)) {
            val variants = M3u8Parser.parseMaster(text, effectiveBase)
            // 하위 화질 주소마저 전부 blob: 인 마스터는 뒤이어 들어올 하위 미디어 Blob을 기다려야 한다.
            if (variants.isEmpty() || variants.all { it.url.startsWith("blob:", true) }) {
                return null
            }
        } else {
            val media = M3u8Parser.parseMedia(text, effectiveBase)
            if (media.segments.isEmpty()) return null
            val firstSegUrl = media.segments.first().url
            if (!firstSegUrl.startsWith("http://", true) && !firstSegUrl.startsWith("https://", true)) {
                return null
            }
        }

        val isDistinctNetworkUrl =
            (rawBaseUrl.startsWith("http://", true) || rawBaseUrl.startsWith("https://", true)) &&
                normalizeUrlKey(rawBaseUrl) != normalizeUrlKey(pageUrl)

        val keyUrl = if (isDistinctNetworkUrl) {
            rawBaseUrl
        } else {
            val host = extractPrimaryMediaHost(text, effectiveBase)
            val hash = sha1Hex(text).take(16)
            "https://$host$INLINE_MARKER$hash.m3u8"
        }

        val entry = Entry(text = text, baseUrl = effectiveBase)
        memory[keyUrl] = entry
        persistToDisk(keyUrl, entry)
        return keyUrl
    }

    fun get(url: String): Entry? {
        memory[url]?.let { return it }
        return loadFromDisk(url)?.also { memory[url] = it }
    }

    fun isInlineUrl(url: String): Boolean = INLINE_MARKER in url

    private fun extractPrimaryMediaHost(text: String, baseUrl: String): String {
        val candidateUrl = if (M3u8Parser.isMaster(text)) {
            M3u8Parser.parseMaster(text, baseUrl).firstOrNull()?.url
        } else {
            M3u8Parser.parseMedia(text, baseUrl).segments.firstOrNull()?.url
        } ?: baseUrl

        return runCatching { java.net.URL(candidateUrl).host }
            .getOrDefault("")
            .ifBlank { "inline.local" }
    }

    private fun normalizeUrlKey(url: String): String =
        url.substringBefore('#').trimEnd('/')

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun storageFileFor(url: String): File? = runCatching {
        val dir = File(App.instance.filesDir, "inline_playlists")
        dir.mkdirs()
        File(dir, "${sha1Hex(url)}.txt")
    }.getOrNull()

    private fun persistToDisk(url: String, entry: Entry) {
        val file = storageFileFor(url) ?: return
        runCatching {
            file.writeText("${entry.baseUrl}\n${entry.text}", Charsets.UTF_8)
        }
    }

    private fun loadFromDisk(url: String): Entry? {
        val file = storageFileFor(url) ?: return null
        if (!file.exists()) return null
        return runCatching {
            val content = file.readText(Charsets.UTF_8)
            val newline = content.indexOf('\n')
            if (newline <= 0) return null
            val base = content.substring(0, newline).trim()
            val body = content.substring(newline + 1)
            if (!body.contains("#EXTM3U")) null else Entry(body, base)
        }.getOrNull()
    }

    /** 단위 테스트용 초기화. */
    internal fun clearMemoryForTest() {
        memory.clear()
    }
}
