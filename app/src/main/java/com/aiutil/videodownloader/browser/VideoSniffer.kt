package com.aiutil.videodownloader.browser

import android.util.Log
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.data.DetectionStore
import com.aiutil.videodownloader.model.DetectedVideo
import com.aiutil.videodownloader.model.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.Response

/**
 * WebView가 내보내는 네트워크 요청을 보고 "받을 만한 영상"을 골라낸다.
 *
 * 판정은 세 단계다.
 *  1) 확장자/경로만 보고 즉시 판정 — 네트워크를 타지 않으므로 페이지 로딩을 막지 않는다.
 *  2) 미디어 요청 헤더(Sec-Fetch-Dest: video, Range 등)나 스트림 경로 힌트가 있으면 백그라운드에서
 *     HEAD 및 앞 32바이트 Range 요청으로 Content-Type과 매직 바이트(#EXTM3U, ftyp, EBML)를 확인한다.
 *  3) 페이지 내 JS fetch/XHR에서 본문이 #EXTM3U임이 확인된 주소는 확장자가 달라도 즉시 HLS로 등록한다.
 */
object VideoSniffer {

    private const val TAG = "VideoSniffer"

    /** 바로 영상으로 인정하는 확장자. */
    private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "flv", "3gp")

    private val HLS_EXTENSIONS = setOf("m3u8", "m3u")

    /**
     * HLS/DASH의 조각들. 이걸 하나씩 잡으면 수백 개가 쏟아지므로 무조건 버린다 —
     * 어차피 상위 플레이리스트(.m3u8)를 잡으면 전부 따라온다.
     */
    private val SEGMENT_EXTENSIONS = setOf("ts", "m4s", "aac", "vtt", "key", "mpd", "cmfv", "cmfa")

    /** 확실히 영상이나 플레이리스트가 아닌 정적 리소스 확장자. */
    private val STATIC_NON_MEDIA_EXTENSIONS = setOf(
        "js", "mjs", "css", "woff", "woff2", "ttf", "otf", "eot",
        "svg", "ico", "png", "jpg", "jpeg", "gif", "webp", "avif", "bmp",
        "html", "htm", "wasm", "map",
    )

    private val HLS_MIME = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
        "vnd.apple.mpegurl",
    )

    /** 광고/트래커 도메인. 영상처럼 생긴 요청이 꽤 나오는데 전부 쓸모없다. */
    private val NOISE_HOSTS = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.",
        "scorecardresearch", "google-analytics", "googletagmanager", "amplitude",
        "criteo", "taboola", "outbrain", "moatads", "adsafeprotected",
    )

    /** 2단계 판정 후보로 올릴 만한 힌트. 확장자 없는 스트림·위장 플레이리스트까지 포괄한다. */
    private val PROBE_HINTS = listOf(
        "video", "/media/", "stream", "playback", "mime=video",
        "/hls/", "/vod/", "m3u8", "manifest", "playlist", "master.", "index.txt",
        "get_file", "/play/", "video_url", "mp4",
    )

    /** 자막 트랙의 플레이리스트. */
    private val SUBTITLE_MARKERS = listOf("/subtitles/", "/subtitle/", "webvtt")

    /** `.jpg`/`.png`/`.txt` 등으로 확장자만 위장한 플레이리스트 파일명 힌트. */
    private val DISGUISED_PLAYLIST_NAMES = listOf(
        "index.", "master.", "playlist.", "manifest.", "chunklist",
    )

    /** 연속 번호가 붙은 개별 세그먼트(`_0024.jpg`, `-001.png` 등)는 프로브 대상에서 제외한다. */
    private val NUMBERED_SEGMENT_PATH =
        Regex("""[_/-]\d{3,6}\.(?:jpg|jpeg|png|gif|bmp|webp|ts|m4s|aac)$""", RegexOption.IGNORE_CASE)

    /** MP4로 인정할 최소 크기. 이보다 작으면 광고 범퍼나 미리보기일 가능성이 높다. */
    private const val MIN_MP4_BYTES = 150L * 1024

    /** 사이트 진단 리포트용으로 최근 관찰한 후보와 판정 사유를 남긴다. */
    private val recentTrace = ArrayDeque<String>()
    private const val MAX_TRACE = 40

    private fun recordTrace(decision: String, url: String) {
        synchronized(recentTrace) {
            recentTrace.addLast("$decision · ${url.take(140)}")
            while (recentTrace.size > MAX_TRACE) recentTrace.removeFirst()
        }
    }

    fun dumpRecentTrace(): List<String> = synchronized(recentTrace) { recentTrace.toList() }

    /**
     * 요청 하나를 검토한다. 호출자(WebViewClient)는 결과를 기다리지 않는다.
     */
    fun offer(
        scope: CoroutineScope,
        store: DetectionStore,
        url: String,
        requestHeaders: Map<String, String>,
        pageUrl: String,
        pageTitle: String,
        isLikelyMediaFetch: Boolean = false,
        bypassStaticFilter: Boolean = false,
    ) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        val lower = url.lowercase()
        if (NOISE_HOSTS.any { it in lower }) return

        val cleanPath = lower.substringBefore('?').substringBefore('#')
        if (NUMBERED_SEGMENT_PATH.containsMatchIn(cleanPath)) return

        val ext = extensionOf(lower)
        if (ext in SEGMENT_EXTENSIONS) return
        if (SUBTITLE_MARKERS.any { it in lower }) return

        val fileName = cleanPath.substringAfterLast('/')
        val looksLikeDisguisedPlaylist = DISGUISED_PLAYLIST_NAMES.any { fileName.startsWith(it) } &&
            ext != "html" && ext != "htm" && ext != "css"

        if (!store.markInspected(url)) return

        when {
            ext in HLS_EXTENSIONS -> {
                recordTrace("HLS확장자채택", url)
                store.add(
                    DetectedVideo(
                        url = url,
                        pageUrl = pageUrl,
                        pageTitle = pageTitle,
                        kind = MediaKind.HLS,
                        mimeType = "application/x-mpegURL",
                        headers = requestHeaders,
                    )
                )
            }

            ext in VIDEO_EXTENSIONS -> scope.launch(Dispatchers.IO) {
                // 확장자로 이미 확신하지만, 크기를 알면 UI에서 보여줄 수 있으니 가볍게 확인한다.
                val meta = probeMeta(url, requestHeaders)
                if (meta != null && meta.contentLength in 1 until MIN_MP4_BYTES) {
                    recordTrace("소용량제외(${meta.contentLength}B)", url)
                    return@launch
                }
                recordTrace("영상확장자채택", url)
                store.add(
                    DetectedVideo(
                        url = url,
                        pageUrl = pageUrl,
                        pageTitle = pageTitle,
                        kind = MediaKind.MP4,
                        mimeType = meta?.contentType ?: "video/$ext",
                        sizeBytes = meta?.contentLength ?: -1L,
                        headers = requestHeaders,
                    )
                )
            }

            (bypassStaticFilter || looksLikeDisguisedPlaylist || ext !in STATIC_NON_MEDIA_EXTENSIONS) &&
                (isLikelyMediaFetch || looksLikeDisguisedPlaylist || PROBE_HINTS.any { it in lower }) ->
                scope.launch(Dispatchers.IO) {
                    val meta = probeMeta(url, requestHeaders) ?: run {
                        recordTrace("탐색응답없음", url)
                        return@launch
                    }
                    val type = meta.contentType?.lowercase()?.substringBefore(';')?.trim()
                    val kind = when {
                        meta.magicKind != null -> meta.magicKind
                        type != null && type in HLS_MIME -> MediaKind.HLS
                        type != null && type.startsWith("video/") -> MediaKind.MP4
                        else -> {
                            recordTrace("비영상(${type ?: "unknown"})", url)
                            return@launch
                        }
                    }
                    if (kind == MediaKind.MP4 && meta.contentLength in 1 until MIN_MP4_BYTES) {
                        recordTrace("소용량제외(${meta.contentLength}B)", url)
                        return@launch
                    }
                    recordTrace("탐색채택($kind/${type ?: "magic"})", url)
                    store.add(
                        DetectedVideo(
                            url = url,
                            pageUrl = pageUrl,
                            pageTitle = pageTitle,
                            kind = kind,
                            mimeType = type,
                            sizeBytes = meta.contentLength,
                            headers = requestHeaders,
                        )
                    )
                }
        }
    }

    /**
     * 페이지 내 JS(Blob/fetch/XHR/플레이어 메모리)가 응답 본문이 `#EXTM3U`임을 직접 확인해 알려온 주소.
     */
    fun offerConfirmedHls(
        store: DetectionStore,
        url: String,
        headers: Map<String, String>,
        pageUrl: String,
        pageTitle: String,
        sourceTag: String = "JS#EXTM3U",
    ) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        if (SUBTITLE_MARKERS.any { it in url.lowercase() }) return
        store.markInspected(url)
        recordTrace("${sourceTag}채택", url)
        store.add(
            DetectedVideo(
                url = url,
                pageUrl = pageUrl,
                pageTitle = pageTitle,
                kind = MediaKind.HLS,
                mimeType = "application/x-mpegURL",
                headers = headers,
            )
        )
    }

    /** 페이지 안의 <video>·리소스 목록에서 뽑아낸 주소. 네트워크 감지가 놓친 것을 메운다. */
    fun offerFromDom(
        scope: CoroutineScope,
        store: DetectionStore,
        url: String,
        headers: Map<String, String>,
        pageUrl: String,
        pageTitle: String,
        isLikelyMediaFetch: Boolean = false,
        bypassStaticFilter: Boolean = false,
    ) {
        if (url.startsWith("blob:") || url.startsWith("data:")) return
        offer(scope, store, url, headers, pageUrl, pageTitle, isLikelyMediaFetch, bypassStaticFilter)
    }

    private data class Meta(
        val contentType: String?,
        val contentLength: Long,
        val magicKind: MediaKind? = null,
    )

    private fun probeMeta(url: String, headers: Map<String, String>): Meta? {
        val head = headRequest(url, headers)
        if (head != null) {
            val type = head.contentType?.lowercase()?.substringBefore(';')?.trim()
            if (type != null && (type in HLS_MIME || type.startsWith("video/"))) {
                return head
            }
        }
        // HEAD가 막혔거나 Content-Type을 text/plain·octet-stream으로 숨긴 서버는 앞 32바이트를 직접 본다.
        return rangeRequest(url, headers) ?: head
    }

    private fun headRequest(url: String, headers: Map<String, String>): Meta? = try {
        Http.probeClient.newCall(Http.requestBuilder(url, headers).head().build()).execute()
            .use { resp -> if (resp.isSuccessful) resp.toMeta(-1, null) else null }
    } catch (t: Throwable) {
        Log.v(TAG, "HEAD 실패: $url", t)
        null
    }

    /** 앞 32바이트만 요청해서 Content-Range와 매직 바이트(#EXTM3U, ftyp, WebM 등)를 함께 확인한다. */
    private fun rangeRequest(url: String, headers: Map<String, String>): Meta? = try {
        Http.probeClient.newCall(
            Http.requestBuilder(url, headers).header("Range", "bytes=0-31").get().build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val prefix = resp.body?.source()?.let { src ->
                src.request(32)
                src.buffer.snapshot().toByteArray()
            }
            val total = parseContentRangeTotal(resp.header("Content-Range"))
            resp.toMeta(total, sniffMagicKind(prefix))
        }
    } catch (t: Throwable) {
        Log.v(TAG, "Range 탐색 실패: $url", t)
        null
    }

    /** Content-Type을 속이는 서버를 뚫기 위해 첫 바이트 시그니처로 실제 포맷을 판별한다. */
    internal fun sniffMagicKind(bytes: ByteArray?): MediaKind? {
        if (bytes == null || bytes.size < 4) return null
        val headText = String(bytes, 0, minOf(bytes.size, 16), Charsets.ISO_8859_1).trimStart()
        if (headText.startsWith("#EXTM3U")) return MediaKind.HLS

        // ISO-BMFF (MP4/M4V/MOV): 바이트 4..7 이 "ftyp", "moov", "mdat", "styp"
        if (bytes.size >= 8) {
            val box = String(bytes, 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "moov" || box == "styp") return MediaKind.MP4
        }
        // WebM / Matroska EBML 헤더: 1A 45 DF A3
        if ((bytes[0].toInt() and 0xFF) == 0x1A &&
            (bytes[1].toInt() and 0xFF) == 0x45 &&
            (bytes[2].toInt() and 0xFF) == 0xDF &&
            (bytes[3].toInt() and 0xFF) == 0xA3
        ) {
            return MediaKind.MP4
        }
        // FLV 헤더: "FLV\x01"
        if (bytes[0] == 'F'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'V'.code.toByte()
        ) {
            return MediaKind.MP4
        }
        return null
    }

    private fun Response.toMeta(totalFromRange: Long, magicKind: MediaKind?): Meta {
        val len = if (totalFromRange > 0) totalFromRange
        else header("Content-Length")?.toLongOrNull() ?: -1L
        return Meta(header("Content-Type"), len, magicKind)
    }

    /** "bytes 0-31/123456" 에서 123456을 꺼낸다. */
    private fun parseContentRangeTotal(value: String?): Long {
        val total = value?.substringAfter('/', "")?.trim() ?: return -1
        return if (total == "*" || total.isEmpty()) -1 else total.toLongOrNull() ?: -1
    }

    private fun extensionOf(lowerUrl: String): String {
        val path = lowerUrl.substringBefore('?').substringBefore('#')
        val last = path.substringAfterLast('/')
        if (!last.contains('.')) return ""
        return last.substringAfterLast('.')
    }
}
