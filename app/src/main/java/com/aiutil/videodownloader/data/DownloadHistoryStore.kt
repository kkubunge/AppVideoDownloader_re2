package com.aiutil.videodownloader.data

import android.content.Context
import com.aiutil.videodownloader.model.DownloadHistoryEntry
import com.aiutil.videodownloader.model.DownloadItem
import com.aiutil.videodownloader.model.DownloadStatus
import kotlinx.serialization.builtins.ListSerializer

/**
 * 과거 다운로드 기록.
 *
 * 보관함([DownloadStore])에서 영상을 지워도 "전에 받은 적 있다"는 사실은 남겨야 하므로
 * 따로 보관한다. 같은 영상을 다시 받으려 할 때 확인 팝업을 띄우는 근거가 된다.
 */
class DownloadHistoryStore(context: Context) : JsonListStore<DownloadHistoryEntry>(
    context = context,
    fileName = "download-history.json",
    serializer = ListSerializer(DownloadHistoryEntry.serializer()),
    tag = "DownloadHistory",
) {

    fun record(item: DownloadItem) {
        val entry = DownloadHistoryEntry(
            downloadId = item.id,
            url = item.url,
            title = item.title,
            fileName = item.fileName,
            kind = item.kind,
            pageUrl = item.pageUrl,
            status = item.status,
            sizeBytes = item.totalBytes,
        )
        snapshot = (listOf(entry) + snapshot).take(MAX_ENTRIES)
        persist()
    }

    fun markFinished(downloadId: String, status: DownloadStatus, sizeBytes: Long, fileName: String? = null) {
        var changed = false
        snapshot = snapshot.map {
            if (it.downloadId == downloadId) {
                changed = true
                it.copy(
                    status = status,
                    sizeBytes = if (sizeBytes > 0) sizeBytes else it.sizeBytes,
                    fileName = fileName ?: it.fileName,
                    finishedAt = System.currentTimeMillis(),
                )
            } else it
        }
        if (changed) persist()
    }

    /**
     * 같은 영상을 전에 받은 적이 있는지 찾는다.
     *
     * 스트리밍 주소는 서명 쿼리(`md5`, `expires`, `token` 등)가 매번 달라지므로 이를 제거해 비교하고,
     * 인라인 Blob 주소 등 URL만으로 판별이 어려운 경우에만 페이지 주소로 보조 비교한다.
     * SPA 해시 라우팅(`#!/...`, `#/...`)을 보존하며, 같은 페이지 안의 명백히 다른 영상은 중복으로 보지 않는다.
     */
    fun findMatches(url: String, pageUrl: String?): List<DownloadHistoryEntry> =
        matches(items.value, url, pageUrl)

    fun remove(downloadId: String) {
        snapshot = snapshot.filterNot { it.downloadId == downloadId }
        persist()
    }

    fun clear() {
        snapshot = emptyList()
        persist()
    }

    companion object {
        /** 무한정 쌓이지 않도록 상한을 둔다. */
        const val MAX_ENTRIES = 500

        /** 서명·만료 시각·캐시 무효화용으로 매번 바뀌는 쿼리 파라미터. */
        private val VOLATILE_QUERY_KEYS = setOf(
            "md5", "expires", "expire", "exp", "token", "sig", "signature", "hash",
            "hdnts", "policy", "key-pair-id", "auth", "st", "e", "t", "ts", "v",
            "_", "rnd", "rand", "nonce", "hmac", "verify", "validfrom", "validto",
            "ip", "ttl", "tag", "wmsauthsign",
        )

        /** 경로 안에 매번 바뀌는 서명/만료 토큰이 박혀 있는 경우 판별. */
        private val PATH_TOKEN_RE = Regex(
            """/(?:e|exp|expires|sig|signature|token|hash|h|st)=[^/]+|/[A-Za-z0-9+_-]{24,}==?(?:,[^/]+)?/""",
            RegexOption.IGNORE_CASE,
        )

        private val UUID_RE = Regex(
            """[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}""",
            RegexOption.IGNORE_CASE,
        )

        /** Unix 초(10자리)와 겹치지 않도록 12자리 이상 숫자 ID만 미디어 식별자로 인정한다. */
        private val LONG_MEDIA_ID_RE = Regex("""\d{12,}""")

        /**
         * 영상 주소에서 매번 달라지는 서명·만료 쿼리만 덜어낸 비교 키.
         */
        fun normalizeMediaKey(url: String): String {
            val cleaned = url.trim().substringBefore('#')
            val parsed = runCatching { java.net.URL(cleaned) }.getOrNull()
                ?: return cleaned.trimEnd('/').lowercase()
            val scheme = parsed.protocol.lowercase()
            val host = parsed.host.lowercase()
            val port = if (parsed.port > 0 && parsed.port != parsed.defaultPort) ":${parsed.port}" else ""
            val path = (parsed.path ?: "").trimEnd('/')
            val keptQuery = keptQueryString(parsed.query)
            return buildString {
                append(scheme).append("://").append(host).append(port).append(path.lowercase())
                if (keptQuery.isNotEmpty()) append('?').append(keptQuery)
            }
        }

        /**
         * 페이지 주소 비교 키.
         *
         * SPA 해시 라우팅(`#!/adult/video/content/?...`, `#/watch/...`)은 해시 뒤가 실제 페이지 식별자이므로
         * 그대로 보존하고, 일반 앵커(`#comments`, `#top`)만 제거한다.
         */
        fun normalizePageKey(url: String): String {
            val trimmed = url.trim()
            val hashIdx = trimmed.indexOf('#')
            val effective = if (hashIdx >= 0) {
                val frag = trimmed.substring(hashIdx + 1)
                if (frag.startsWith("/") || frag.startsWith("!/")) trimmed
                else trimmed.substring(0, hashIdx)
            } else {
                trimmed
            }
            return effective.trimEnd('/').lowercase()
        }

        fun matches(
            entries: List<DownloadHistoryEntry>,
            url: String,
            pageUrl: String?,
        ): List<DownloadHistoryEntry> {
            val targetMediaKey = normalizeMediaKey(url)
            val byUrl = entries.filter { entry ->
                normalizeMediaKey(entry.url) == targetMediaKey || sharedStrongMediaId(entry.url, url)
            }
            if (byUrl.isNotEmpty()) return byUrl.sortedByDescending { it.recordedAt }

            if (pageUrl.isNullOrBlank()) return emptyList()
            val targetPageKey = normalizePageKey(pageUrl)
            if (isRootOnlyPage(targetPageKey)) return emptyList()

            return entries
                .filter { entry ->
                    val entryPage = entry.pageUrl
                    !entryPage.isNullOrBlank() &&
                        normalizePageKey(entryPage) == targetPageKey &&
                        !areDistinctStableMediaUrls(entry.url, url)
                }
                .sortedByDescending { it.recordedAt }
        }

        private fun keptQueryString(rawQuery: String?): String =
            rawQuery
                ?.split('&')
                ?.filter { param ->
                    if (param.isBlank()) return@filter false
                    val key = param.substringBefore('=').lowercase()
                    key !in VOLATILE_QUERY_KEYS
                }
                ?.sorted()
                ?.joinToString("&")
                ?.lowercase()
                .orEmpty()

        /** 경로·쿼리·해시 라우트가 전혀 없는 도메인 루트 주소(`https://site.com/`)인지 확인한다. */
        private fun isRootOnlyPage(normalizedPage: String): Boolean {
            if (normalizedPage.contains('#') || normalizedPage.contains('?')) return false
            val parsed = runCatching { java.net.URL(normalizedPage) }.getOrNull() ?: return true
            return parsed.path.isNullOrBlank() || parsed.path == "/"
        }

        private fun isSyntheticOrTokenizedPath(url: String): Boolean {
            if (url.contains("/__vdl_inline__/", ignoreCase = true)) return true
            return PATH_TOKEN_RE.containsMatchIn(url)
        }

        private fun sharedStrongMediaId(a: String, b: String): Boolean {
            val parsedA = runCatching { java.net.URL(a) }.getOrNull() ?: return false
            val parsedB = runCatching { java.net.URL(b) }.getOrNull() ?: return false
            if (parsedA.host.isBlank() || !parsedA.host.equals(parsedB.host, ignoreCase = true)) return false
            val pathA = parsedA.path.orEmpty()
            val pathB = parsedB.path.orEmpty()

            val uuidsA = UUID_RE.findAll(pathA).map { it.value.lowercase() }.toSet()
            if (uuidsA.isNotEmpty()) {
                val uuidsB = UUID_RE.findAll(pathB).map { it.value.lowercase() }.toSet()
                if (uuidsA.any { it in uuidsB }) return true
            }
            val numsA = LONG_MEDIA_ID_RE.findAll(pathA).map { it.value }.toSet()
            if (numsA.isNotEmpty()) {
                val numsB = LONG_MEDIA_ID_RE.findAll(pathB).map { it.value }.toSet()
                if (numsA.any { it in numsB }) return true
            }
            return false
        }

        /**
         * 두 영상 주소가 서로 다른 실제 영상임이 명백한지 판별한다.
         *
         * 같은 페이지(다중 영상 게시물·SPA 피드 등)에서 서로 다른 영상을 받을 때
         * 페이지 주소만 같다는 이유로 "이미 받은 영상"으로 오인하지 않기 위해 사용한다.
         */
        private fun areDistinctStableMediaUrls(a: String, b: String): Boolean {
            if (a.isBlank() || b.isBlank()) return false
            if (isSyntheticOrTokenizedPath(a) || isSyntheticOrTokenizedPath(b)) return false
            if (sharedStrongMediaId(a, b)) return false

            val keyA = normalizeMediaKey(a)
            val keyB = normalizeMediaKey(b)
            if (keyA == keyB) return false

            // CDN 미러 도메인만 바뀌고 경로·핵심 쿼리가 동일한 경우는 같은 영상으로 유지한다.
            val parsedA = runCatching { java.net.URL(a) }.getOrNull()
            val parsedB = runCatching { java.net.URL(b) }.getOrNull()
            if (parsedA != null && parsedB != null) {
                val pathA = parsedA.path.orEmpty().lowercase().trimEnd('/')
                val pathB = parsedB.path.orEmpty().lowercase().trimEnd('/')
                val qA = keptQueryString(parsedA.query)
                val qB = keptQueryString(parsedB.query)
                if (pathA.isNotBlank() && pathA == pathB && qA == qB) return false
            }
            return true
        }
    }
}
