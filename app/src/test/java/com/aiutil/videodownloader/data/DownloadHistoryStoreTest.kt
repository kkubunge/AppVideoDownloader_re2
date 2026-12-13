package com.aiutil.videodownloader.data

import com.aiutil.videodownloader.model.DownloadHistoryEntry
import com.aiutil.videodownloader.model.DownloadStatus
import com.aiutil.videodownloader.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadHistoryStoreTest {

    private fun entry(url: String, pageUrl: String? = null) = DownloadHistoryEntry(
        downloadId = "id-${url.hashCode()}",
        url = url,
        title = "sample",
        fileName = "sample.mp4",
        kind = MediaKind.HLS,
        pageUrl = pageUrl,
        status = DownloadStatus.COMPLETED,
    )

    @Test
    fun hashRoutedSpaDifferentVideosAreNotTreatedAsDuplicates() {
        val history = listOf(
            entry(
                url = "https://play3838.com/xxembed/ay/dh/aydhg6cntu85/index.m3u8",
                pageUrl = "https://bam010.com/#!/adult/video/content/?type=1&data=%7B%22id%22%3A%22203711%22%7D",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://play3838.com/xxembed/ot/y9/oty91vw5jyrx/index.m3u8",
            pageUrl = "https://bam010.com/#!/adult/video/content/?type=1&data=%7B%22id%22%3A%22203715%22%7D",
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun distinctVideosOnSamePageUrlAreNotTreatedAsDuplicates() {
        val samePage = "https://bam010.com/#!/adult/video/content/?type=1&data=%7B%22id%22%3A%22203708%22%7D"
        val history = listOf(
            entry(
                url = "https://play3838.com/xxembed/tk/85/tk85d3ft3kay/index.m3u8",
                pageUrl = samePage,
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://play3838.com/xxembed/c8/9j/c89jqivf5awt/index.m3u8",
            pageUrl = samePage,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun exactSameVideoUrlMatchesDuplicate() {
        val page = "https://bam010.com/#!/adult/video/content/?type=1&data=%7B%22id%22%3A%22203711%22%7D"
        val history = listOf(
            entry(
                url = "https://play3838.com/xxembed/ay/dh/aydhg6cntu85/index.m3u8",
                pageUrl = page,
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://play3838.com/xxembed/ay/dh/aydhg6cntu85/index.m3u8",
            pageUrl = page,
        )
        assertEquals(1, result.size)
    }

    @Test
    fun signedQueryParamsRotatedForSameHlsMatchesDuplicate() {
        val history = listOf(
            entry(
                url = "https://aniplayer1.site/h/64/a6/64a67d2052dfc6e2d62b0c7e721d1e79/default/index.m3u8?md5=2h4Exez8&expires=1797183122",
                pageUrl = "https://toki39.com/anime/7207/1",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://aniplayer1.site/h/64/a6/64a67d2052dfc6e2d62b0c7e721d1e79/default/index.m3u8?md5=raZEhAtA&expires=1797184051",
            pageUrl = "https://toki39.com/anime/7207/1",
        )
        assertEquals(1, result.size)
    }

    @Test
    fun differentQueryIdOnSameScriptPathIsNotDuplicate() {
        val history = listOf(
            entry(
                url = "https://example.com/stream.php?id=101&token=aaa",
                pageUrl = "https://example.com/videos",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://example.com/stream.php?id=202&token=bbb",
            pageUrl = "https://example.com/videos",
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun syntheticInlineBlobUrlStillMatchesByPageUrl() {
        val history = listOf(
            entry(
                url = "https://example.com/__vdl_inline__/aaaa1111.m3u8",
                pageUrl = "https://example.com/watch/12345#comments",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://example.com/__vdl_inline__/bbbb2222.m3u8",
            pageUrl = "https://example.com/watch/12345",
        )
        assertEquals(1, result.size)
    }

    @Test
    fun rootHomepagePageUrlNeverTriggersFalseDuplicate() {
        val history = listOf(
            entry(
                url = "https://example.com/__vdl_inline__/aaaa1111.m3u8",
                pageUrl = "https://example.com/",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://example.com/__vdl_inline__/bbbb2222.m3u8",
            pageUrl = "https://example.com",
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun sameUuidDifferentQualityVariantMatchesDuplicate() {
        val history = listOf(
            entry(
                url = "https://vz-d36b7110-456.b-cdn.net/806f3d88-344f-4331-b101-7a2f46e1ca99/720p/video.m3u8",
                pageUrl = "https://example.com/video/1",
            ),
        )

        val result = DownloadHistoryStore.matches(
            entries = history,
            url = "https://vz-d36b7110-456.b-cdn.net/806f3d88-344f-4331-b101-7a2f46e1ca99/1080p/video.m3u8",
            pageUrl = "https://example.com/video/1",
        )
        assertEquals(1, result.size)
    }
}
