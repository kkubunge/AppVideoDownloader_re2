package com.aiutil.videodownloader.ai

import java.util.Locale

data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val originalText: String,
    val translatedText: String? = null,
)

/**
 * WebVTT(.vtt) / SubRip(.srt) / ASS·SSA(.ass/.ssa) / SAMI(.smi) 파서 및 SRT 직렬화 유틸리티.
 */
object SubtitleUtil {

    private val TIMING_LINE = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
    )
    private val HTML_TAG = Regex("""<[^>]+>""")
    private val ASS_OVERRIDE_TAG = Regex("""\{[^}]*\}""")
    private val ASS_DRAWING_CMD = Regex("""\\p[1-9]""")
    private val ASS_TIME = Regex("""(\d{1,2}):(\d{2}):(\d{2})[.:](\d{1,3})""")
    private val SMI_SYNC = Regex("""<SYNC\b[^>]*\bStart\s*=\s*["']?(\d+)["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val BR_TAG = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)

    /** 형식(WebVTT / SRT / ASS·SSA / SAMI)을 자동 판별해 [SubtitleCue] 목록으로 변환한다. */
    fun parseAny(raw: String): List<SubtitleCue> {
        val cleaned = raw.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) return emptyList()

        return when {
            looksLikeAss(cleaned) -> parseAss(cleaned)
            looksLikeSami(cleaned) -> parseSami(cleaned)
            else -> parseVttOrSrt(cleaned)
        }
    }

    fun looksLikeSubtitleText(raw: String): Boolean {
        val head = raw.removePrefix("\uFEFF").trimStart().take(4096)
        if (head.length < 12) return false
        return head.startsWith("WEBVTT", ignoreCase = true) ||
            TIMING_LINE.containsMatchIn(head) ||
            looksLikeAss(head) ||
            looksLikeSami(head)
    }

    /** 자막 내용이 이미 한국어인지 한글 문자 비율·대사 수로 즉시 판별한다. */
    fun looksLikeKorean(cues: List<SubtitleCue>): Boolean {
        if (cues.isEmpty()) return false
        var hangulChars = 0
        var letterChars = 0
        var hangulCues = 0

        for (cue in cues.take(80)) {
            var cueHasHangul = false
            for (ch in cue.originalText) {
                if (isHangul(ch)) {
                    hangulChars++
                    letterChars++
                    cueHasHangul = true
                } else if (Character.isLetter(ch)) {
                    letterChars++
                }
            }
            if (cueHasHangul) hangulCues++
        }
        if (hangulChars == 0 || letterChars == 0) return false
        val ratio = hangulChars.toFloat() / letterChars.toFloat()
        return ratio >= 0.18f || (hangulCues >= 5 && ratio >= 0.08f)
    }

    fun parseVttOrSrt(raw: String): List<SubtitleCue> {
        val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()

        val lines = normalized.lines()
        val cues = ArrayList<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val match = TIMING_LINE.find(line)
            if (match == null) {
                i++
                continue
            }

            val startMs = parseTimestampMs(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            val endMs = parseTimestampMs(
                match.groupValues[5],
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8],
            ).coerceAtLeast(startMs + 300L)

            i++
            val textLines = ArrayList<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                val clean = decodeEntities(HTML_TAG.replace(lines[i], "")).trim()
                if (clean.isNotEmpty()) textLines.add(clean)
                i++
            }
            val text = textLines.joinToString("\n").trim()
            if (text.isNotEmpty()) {
                cues.add(
                    SubtitleCue(
                        index = cues.size + 1,
                        startMs = startMs,
                        endMs = endMs,
                        originalText = text,
                    )
                )
            }
            i++
        }
        return cues
    }

    /** ASS / SSA 자막 파서 (`[Events]` 내 `Dialogue:` 행). */
    fun parseAss(raw: String): List<SubtitleCue> {
        val lines = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').lines()
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var inEvents = false
        val cues = ArrayList<SubtitleCue>()

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (inEvents && line.startsWith("Format:", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                cols.indexOf("start").takeIf { it >= 0 }?.let { startIdx = it }
                cols.indexOf("end").takeIf { it >= 0 }?.let { endIdx = it }
                cols.indexOf("text").takeIf { it >= 0 }?.let { textIdx = it }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue

            val payload = line.substringAfter(':').trimStart()
            val fields = splitAssFields(payload, textIdx + 1)
            if (fields.size <= maxOf(startIdx, endIdx, textIdx)) continue

            val startMs = parseAssTimestampMs(fields[startIdx].trim()) ?: continue
            val endMs = (parseAssTimestampMs(fields[endIdx].trim()) ?: (startMs + 2000L))
                .coerceAtLeast(startMs + 300L)
            val rawText = fields[textIdx]
            // 벡터 드로잉 명령(\p1 등)으로 그린 도형 자막은 제외한다.
            if (ASS_DRAWING_CMD.containsMatchIn(rawText)) continue

            val text = ASS_OVERRIDE_TAG.replace(rawText, "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .trim()

            if (text.isNotEmpty()) {
                cues.add(
                    SubtitleCue(
                        index = cues.size + 1,
                        startMs = startMs,
                        endMs = endMs,
                        originalText = text,
                    )
                )
            }
        }

        return cues
            .sortedBy { it.startMs }
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
    }

    /** SAMI(.smi) 자막 파서 (`<SYNC Start=ms>` 블록). */
    fun parseSami(raw: String): List<SubtitleCue> {
        val text = raw.removePrefix("\uFEFF")
        val matches = SMI_SYNC.findAll(text).toList()
        if (matches.isEmpty()) return emptyList()

        val rawBlocks = ArrayList<Pair<Long, String>>(matches.size)
        for (i in matches.indices) {
            val startMs = matches[i].groupValues[1].toLongOrNull() ?: continue
            val contentStart = matches[i].range.last + 1
            val contentEnd = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
            val chunk = text.substring(contentStart, contentEnd)
            val cleaned = decodeEntities(
                HTML_TAG.replace(BR_TAG.replace(chunk, "\n"), "")
            )
                .replace('\u00A0', ' ')
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .trim()
            rawBlocks.add(startMs to cleaned)
        }

        val cues = ArrayList<SubtitleCue>()
        for (i in rawBlocks.indices) {
            val (startMs, body) = rawBlocks[i]
            if (body.isEmpty()) continue
            val nextStart = rawBlocks.getOrNull(i + 1)?.first
            val endMs = when {
                nextStart != null && nextStart > startMs -> minOf(nextStart, startMs + 10_000L)
                else -> startMs + 4_000L
            }.coerceAtLeast(startMs + 300L)
            cues.add(
                SubtitleCue(
                    index = cues.size + 1,
                    startMs = startMs,
                    endMs = endMs,
                    originalText = body,
                )
            )
        }
        return cues
    }

    fun toSrt(cues: List<SubtitleCue>, useTranslated: Boolean = true): String {
        if (cues.isEmpty()) return ""
        val sb = StringBuilder()
        cues.forEachIndexed { idx, cue ->
            val body = if (useTranslated) {
                cue.translatedText?.takeIf { it.isNotBlank() } ?: cue.originalText
            } else {
                cue.originalText
            }
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTime(cue.startMs))
                .append(" --> ")
                .append(formatSrtTime(cue.endMs.coerceAtLeast(cue.startMs + 300L)))
                .append('\n')
            sb.append(body.trim()).append("\n\n")
        }
        return sb.toString()
    }

    private fun looksLikeAss(text: String): Boolean =
        text.contains("[Script Info]", ignoreCase = true) ||
            text.contains("\nDialogue:", ignoreCase = true) ||
            text.startsWith("Dialogue:", ignoreCase = true)

    private fun looksLikeSami(text: String): Boolean =
        text.contains("<SAMI", ignoreCase = true) ||
            SMI_SYNC.containsMatchIn(text)

    private fun splitAssFields(payload: String, limit: Int): List<String> {
        val out = ArrayList<String>(limit)
        var start = 0
        var count = 0
        while (count < limit - 1) {
            val comma = payload.indexOf(',', start)
            if (comma < 0) break
            out.add(payload.substring(start, comma))
            start = comma + 1
            count++
        }
        out.add(payload.substring(start))
        return out
    }

    private fun parseAssTimestampMs(ts: String): Long? {
        val m = ASS_TIME.find(ts) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val s = m.groupValues[3].toLongOrNull() ?: return null
        val frac = m.groupValues[4]
        val ms = when (frac.length) {
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L) + (min * 60L) + s) * 1000L + ms
    }

    private fun decodeEntities(text: String): String = text
        .replace("&nbsp;", " ", ignoreCase = true)
        .replace("&amp;", "&", ignoreCase = true)
        .replace("&lt;", "<", ignoreCase = true)
        .replace("&gt;", ">", ignoreCase = true)
        .replace("&quot;", "\"", ignoreCase = true)
        .replace("&#39;", "'", ignoreCase = true)
        .replace("&apos;", "'", ignoreCase = true)

    private fun isHangul(ch: Char): Boolean =
        ch in '\uAC00'..'\uD7A3' || ch in '\u3131'..'\u318E' || ch in '\u1100'..'\u11FF'

    private fun parseTimestampMs(hGroup: String, mGroup: String, sGroup: String, msGroup: String): Long {
        val h = hGroup.removeSuffix(":").toLongOrNull() ?: 0L
        val m = mGroup.toLongOrNull() ?: 0L
        val s = sGroup.toLongOrNull() ?: 0L
        val msStr = msGroup.padEnd(3, '0').take(3)
        val ms = msStr.toLongOrNull() ?: 0L
        return (h * 3600L + m * 60L + s) * 1000L + ms
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }
}
