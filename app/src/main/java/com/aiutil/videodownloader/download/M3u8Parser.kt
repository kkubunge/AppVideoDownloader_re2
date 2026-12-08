package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.model.HlsVariant
import java.net.URL

/**
 * HLS 플레이리스트 파서. 필요한 만큼만 구현했다 — 마스터의 화질 목록, 미디어의 세그먼트 목록,
 * AES-128 키, fMP4 초기화 세그먼트.
 */
object M3u8Parser {

    data class KeyInfo(val method: String, val keyUrl: String, val ivHex: String?)

    data class Segment(
        val url: String,
        val durationSec: Double,
        val key: KeyInfo?,
        val sequence: Long,
        /** #EXT-X-DISCONTINUITY를 지날 때마다 증가하는 구간 번호. */
        val discontinuitySection: Int = 0,
    )

    data class MediaPlaylist(
        val segments: List<Segment>,
        val initSegmentUrl: String?,
        val totalDurationSec: Double,
        /** #EXT-X-ENDLIST가 없으면 라이브. 끝이 없으므로 통째로 받을 수 없다. */
        val isLive: Boolean,
        /** 플레이리스트 내 #EXT-X-DISCONTINUITY 등장 횟수. */
        val discontinuityCount: Int = 0,
        /** 본편과 경로·키가 다른 짧은 불연속 끼어들기 광고로 판별해 제외한 조각 수. */
        val skippedAdSegments: Int = 0,
    )

    fun isMaster(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    /**
     * 마스터에 적힌 화질 목록.
     *
     * 영상과 소리를 따로 보내는 스트림이 많다. 그럴 때 화질 줄에는 영상만 들어 있고,
     * 소리는 #EXT-X-MEDIA로 따로 선언된다. 둘을 짝지어 두지 않으면 소리 없는 영상을
     * 받게 된다.
     */
    fun parseMaster(text: String, baseUrl: String): List<HlsVariant> {
        val audioByGroup = parseAudioRenditions(text, baseUrl)
        val subtitleByGroup = parseSubtitleRenditions(text, baseUrl)
        val fallbackSub = subtitleByGroup.values.firstOrNull()
        val variants = mutableListOf<HlsVariant>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = parseAttributes(line.substringAfter(':'))
                val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (uri != null) {
                    val (w, h) = attrs["RESOLUTION"]?.split('x')
                        ?.let { (it.getOrNull(0)?.toIntOrNull() ?: 0) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                        ?: (0 to 0)
                    val subInfo = attrs["SUBTITLES"]?.let { subtitleByGroup[it] } ?: fallbackSub
                    variants += HlsVariant(
                        url = resolve(baseUrl, uri.trim()),
                        bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                        width = w,
                        height = h,
                        codecs = attrs["CODECS"],
                        audioUrl = attrs["AUDIO"]?.let { audioByGroup[it] },
                        subtitleUrl = subInfo?.url,
                        subtitleLang = subInfo?.lang,
                    )
                }
            }
            i++
        }
        return variants.distinctBy { it.url }.sortedByDescending { it.bandwidth }
    }

    private data class SubtitleRendition(val url: String, val lang: String?, val priority: Int)

    /** 자막 그룹 이름 → 대표 자막 트랙. 한국어 > 일본어/중국어/영어 > 기본 순으로 선택한다. */
    private fun parseSubtitleRenditions(text: String, baseUrl: String): Map<String, SubtitleRendition> {
        val bestByGroup = HashMap<String, SubtitleRendition>()

        for (raw in text.lines()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue

            val attrs = parseAttributes(line.substringAfter(':'))
            if (!attrs["TYPE"].equals("SUBTITLES", ignoreCase = true)) continue

            val group = attrs["GROUP-ID"] ?: continue
            val uri = attrs["URI"] ?: continue
            val lang = attrs["LANGUAGE"]?.trim()?.lowercase()?.substringBefore('-')
            val isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true)

            val priority = when (lang) {
                "ko" -> 0
                "ja" -> 1
                "zh", "yue" -> 2
                "en" -> 3
                else -> if (isDefault) 4 else 5
            }

            val existing = bestByGroup[group]
            if (existing == null || priority < existing.priority) {
                bestByGroup[group] = SubtitleRendition(
                    url = resolve(baseUrl, uri),
                    lang = lang,
                    priority = priority,
                )
            }
        }
        return bestByGroup
    }

    /** 그룹 이름 → 소리 플레이리스트 주소. 기본으로 표시된 것을 우선한다. */
    private fun parseAudioRenditions(text: String, baseUrl: String): Map<String, String> {
        val result = HashMap<String, String>()
        val pinned = HashSet<String>()

        for (raw in text.lines()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue

            val attrs = parseAttributes(line.substringAfter(':'))
            if (!attrs["TYPE"].equals("AUDIO", ignoreCase = true)) continue

            val group = attrs["GROUP-ID"] ?: continue
            val uri = attrs["URI"] ?: continue
            if (group in pinned) continue

            val isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true)
            if (isDefault || group !in result) {
                result[group] = resolve(baseUrl, uri)
                if (isDefault) pinned += group
            }
        }
        return result
    }

    fun parseMedia(text: String, baseUrl: String): MediaPlaylist {
        val rawSegments = mutableListOf<Segment>()
        var currentKey: KeyInfo? = null
        var pendingDuration = 0.0
        var initSegment: String? = null
        var sequence = text.lineSequence()
            .firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }
            ?.substringAfter(':')?.trim()?.toLongOrNull() ?: 0L
        var isLive = true
        var section = 0
        var discontinuities = 0

        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit

                line.startsWith("#EXTINF:") ->
                    pendingDuration = line.substringAfter(':').substringBefore(',')
                        .trim().toDoubleOrNull() ?: 0.0

                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val method = attrs["METHOD"].orEmpty()
                    currentKey = if (method.equals("NONE", true) || attrs["URI"] == null) null
                    else KeyInfo(method, resolve(baseUrl, attrs["URI"]!!), attrs["IV"])
                }

                line.startsWith("#EXT-X-MAP:") ->
                    parseAttributes(line.substringAfter(':'))["URI"]
                        ?.let { initSegment = resolve(baseUrl, it) }

                line.startsWith("#EXT-X-DISCONTINUITY") &&
                    !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> {
                    discontinuities++
                    if (rawSegments.isNotEmpty()) section++
                }

                line == "#EXT-X-ENDLIST" -> isLive = false

                line.startsWith("#") -> Unit

                else -> {
                    rawSegments += Segment(
                        url = resolve(baseUrl, line),
                        durationSec = pendingDuration,
                        key = currentKey,
                        sequence = sequence,
                        discontinuitySection = section,
                    )
                    sequence++
                    pendingDuration = 0.0
                }
            }
        }

        val filtered = stripInjectedAds(rawSegments, discontinuities)
        val skippedAds = rawSegments.size - filtered.size

        return MediaPlaylist(
            segments = filtered,
            initSegmentUrl = initSegment,
            totalDurationSec = filtered.sumOf { it.durationSec },
            isLive = isLive,
            discontinuityCount = discontinuities,
            skippedAdSegments = skippedAds,
        )
    }

    /**
     * #EXT-X-DISCONTINUITY 사이에 끼어든 외부 광고 조각을 걸러낸다.
     *
     * 일부 HLS 서버는 본편 조각 사이에 다른 경로·암호화 설정의 짧은 광고 구간을 끼워 넣는다.
     * 광고 조각은 해상도(SPS/PPS)나 오디오 샘플레이트가 본편과 달라 MP4 변환 시 영상 끊김이나
     * 음성 무음을 유발한다. 같은 경로·키를 쓰는 정상 본편 분할 구간은 절대 건드리지 않는다.
     */
    private fun stripInjectedAds(segments: List<Segment>, discontinuities: Int): List<Segment> {
        if (discontinuities <= 0 || segments.size < 6) return segments
        val totalDuration = segments.sumOf { it.durationSec }
        if (totalDuration < MIN_MAIN_DURATION_FOR_AD_FILTER_SEC) return segments

        val bySection = segments.groupBy { it.discontinuitySection }
        if (bySection.size <= 1) return segments

        fun signatureOf(seg: Segment): String {
            val dir = seg.url.substringBefore('?').substringBeforeLast('/', "")
            val ext = seg.url.substringBefore('?').substringAfterLast('.', "").lowercase()
            val keyId = seg.key?.keyUrl?.substringBefore('?').orEmpty()
            return "$dir|$ext|$keyId"
        }

        val durationBySig = HashMap<String, Double>()
        for (seg in segments) {
            val sig = signatureOf(seg)
            durationBySig[sig] = (durationBySig[sig] ?: 0.0) + seg.durationSec
        }

        val (dominantSig, dominantDuration) = durationBySig.maxByOrNull { it.value } ?: return segments
        if (dominantDuration / totalDuration < 0.75) return segments

        val adSections = bySection.filter { (_, secSegments) ->
            val secDuration = secSegments.sumOf { it.durationSec }
            val allForeign = secSegments.all { signatureOf(it) != dominantSig }
            allForeign && secDuration <= MAX_AD_SECTION_DURATION_SEC && secSegments.size <= MAX_AD_SECTION_SEGMENTS
        }.keys

        if (adSections.isEmpty()) return segments
        return segments.filterNot { it.discontinuitySection in adSections }
    }

    private const val MIN_MAIN_DURATION_FOR_AD_FILTER_SEC = 60.0
    private const val MAX_AD_SECTION_DURATION_SEC = 30.0
    private const val MAX_AD_SECTION_SEGMENTS = 15

    /** `KEY=VALUE,KEY="VALUE,WITH,COMMAS"` 형태를 따옴표를 존중하며 쪼갠다. */
    private fun parseAttributes(input: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val sb = StringBuilder()
        var inQuotes = false
        val parts = mutableListOf<String>()
        for (c in input) {
            when {
                c == '"' -> { inQuotes = !inQuotes; sb.append(c) }
                c == ',' && !inQuotes -> { parts += sb.toString(); sb.setLength(0) }
                else -> sb.append(c)
            }
        }
        if (sb.isNotEmpty()) parts += sb.toString()

        for (part in parts) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim().trim('"')
            result[key] = value
        }
        return result
    }

    fun resolve(baseUrl: String, ref: String): String {
        if (ref.startsWith("data:", ignoreCase = true) || ref.startsWith("blob:", ignoreCase = true)) {
            return ref
        }
        return runCatching {
            URL(URL(baseUrl), ref).toString()
        }.getOrDefault(ref)
    }
}
