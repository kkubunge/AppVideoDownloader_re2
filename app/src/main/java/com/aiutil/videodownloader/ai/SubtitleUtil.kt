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
 * WebVTT(.vtt) / SubRip(.srt) 파서 및 SRT 직렬화 유틸리티.
 */
object SubtitleUtil {

    private val TIMING_LINE = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
    )
    private val HTML_TAG = Regex("""<[^>]+>""")

    fun parseVttOrSrt(raw: String): List<SubtitleCue> {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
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
                val clean = HTML_TAG.replace(lines[i], "").trim()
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
