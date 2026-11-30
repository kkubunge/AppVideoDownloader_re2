package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * 단일 파일(MP4 등) 다운로더.
 *
 * 새 다운로드에서 서버가 Range 요청을 지원하고 파일이 충분히 크면 여러 구간으로 나눠
 * 병렬로 내려받아 속도를 높인다. 이어받기나 Range 미지원 서버는 단일 연결로 안전하게 받는다.
 */
object FileDownloader {

    private const val BUFFER_SIZE = 256 * 1024
    private const val PROGRESS_INTERVAL_MS = 300L
    private const val MULTIPART_WORKERS = 4
    private const val MIN_MULTIPART_BYTES = 4L * 1024L * 1024L

    /**
     * [target]에 내려받는다. 파일이 이미 있으면 그 지점부터 이어받는다.
     *
     * @return 최종 파일 크기
     * @throws IOException 서버 오류나 연결 실패
     */
    suspend fun download(
        url: String,
        headers: Map<String, String>,
        target: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Long {
        target.parentFile?.mkdirs()
        val existing = if (target.exists()) target.length() else 0L

        if (existing == 0L) {
            val totalForMultipart = probeRangeSupport(url, headers)
            if (totalForMultipart >= MIN_MULTIPART_BYTES) {
                try {
                    return downloadMultipart(url, headers, target, totalForMultipart, onProgress)
                } catch (ce: CancellationException) {
                    runCatching { target.delete() }
                    throw ce
                } catch (t: Throwable) {
                    // 서버가 분할 Range를 거부하거나 끊으면 단일 연결로 즉시 전환한다.
                    runCatching { target.delete() }
                    DebugLog.log("MP4", "분할 받기 실패로 단일 연결 전환 · ${t.message}")
                }
            }
        }

        return downloadSingle(url, headers, target, onProgress)
    }

    /** 서버가 바이트 범위(Range) 요청을 지원하는지 HEAD로 빠르게 확인한다. */
    private suspend fun probeRangeSupport(url: String, headers: Map<String, String>): Long =
        withContext(Dispatchers.IO) {
            runCatching {
                Http.probeClient.newCall(Http.requestBuilder(url, headers).head().build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use -1L
                    val acceptRanges = resp.header("Accept-Ranges").orEmpty()
                    val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (acceptRanges.contains("bytes", ignoreCase = true) && length >= MIN_MULTIPART_BYTES) {
                        length
                    } else {
                        -1L
                    }
                }
            }.getOrDefault(-1L)
        }

    /** 파일을 [MULTIPART_WORKERS]개 구간으로 나눠 각 오프셋에 병렬로 기록한다. */
    private suspend fun downloadMultipart(
        url: String,
        headers: Map<String, String>,
        target: File,
        totalBytes: Long,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Long = coroutineScope {
        DebugLog.log("MP4", "분할 병렬 받기 시작 · ${MULTIPART_WORKERS}구간 · ${totalBytes}바이트")
        withContext(Dispatchers.IO) {
            RandomAccessFile(target, "rw").use { it.setLength(totalBytes) }
        }

        val downloaded = AtomicLong(0L)
        val lastReport = AtomicLong(0L)
        onProgress(0L, totalBytes)

        val partSize = totalBytes / MULTIPART_WORKERS
        val jobs = (0 until MULTIPART_WORKERS).map { part ->
            val rangeStart = part * partSize
            val rangeEnd = if (part == MULTIPART_WORKERS - 1) totalBytes - 1 else (rangeStart + partSize - 1)
            async(Dispatchers.IO) {
                downloadRange(
                    url = url,
                    headers = headers,
                    target = target,
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    totalBytes = totalBytes,
                    downloaded = downloaded,
                    lastReport = lastReport,
                    onProgress = onProgress,
                )
            }
        }

        jobs.awaitAll()
        val finalSize = downloaded.get()
        if (finalSize != totalBytes) {
            throw IOException("분할 받기 크기 불일치 ($finalSize / $totalBytes)")
        }
        onProgress(totalBytes, totalBytes)
        totalBytes
    }

    private suspend fun downloadRange(
        url: String,
        headers: Map<String, String>,
        target: File,
        rangeStart: Long,
        rangeEnd: Long,
        totalBytes: Long,
        downloaded: AtomicLong,
        lastReport: AtomicLong,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ) {
        val expected = rangeEnd - rangeStart + 1
        val req = Http.requestBuilder(url, headers)
            .header("Range", "bytes=$rangeStart-$rangeEnd")
            .get()
            .build()

        Http.client.newCall(req).execute().use { response ->
            if (response.code != 206) {
                throw IOException("분할 Range 응답 오류 (${response.code})")
            }
            val body = response.body ?: throw IOException("분할 응답 본문이 비어 있다")
            var written = 0L

            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(rangeStart)
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (written < expected) {
                        coroutineContext.ensureActive()
                        val toRead = minOf(buffer.size.toLong(), expected - written).toInt()
                        val read = input.read(buffer, 0, toRead)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        written += read

                        val totalDone = downloaded.addAndGet(read.toLong())
                        val now = System.currentTimeMillis()
                        val prev = lastReport.get()
                        if (now - prev >= PROGRESS_INTERVAL_MS && lastReport.compareAndSet(prev, now)) {
                            onProgress(totalDone, totalBytes)
                        }
                    }
                }
            }

            if (written != expected) {
                throw IOException("구간 데이터 부족 ($written / $expected)")
            }
        }
    }

    private suspend fun downloadSingle(
        url: String,
        headers: Map<String, String>,
        target: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Long {
        var start = if (target.exists()) target.length() else 0L

        val builder = Http.requestBuilder(url, headers)
        if (start > 0) builder.header("Range", "bytes=$start-")

        Http.client.newCall(builder.get().build()).execute().use { response ->
            when {
                response.code == 416 -> {
                    // 서버가 "요청한 범위 없음"이라 답했다. 이미 다 받았다고 본다.
                    onProgress(start, start)
                    return start
                }

                !response.isSuccessful ->
                    throw IOException("서버 응답 ${response.code} ${response.message}")
            }

            // Range를 무시하고 200으로 전체를 보내는 서버가 있다. 이땐 처음부터 다시 쓴다.
            val appending = response.code == 206
            if (!appending && start > 0) {
                start = 0
                target.delete()
            }

            val body = response.body ?: throw IOException("응답 본문이 비어 있다")
            val total = contentTotal(response.header("Content-Range"), body.contentLength(), start)

            var downloaded = start
            var lastReport = 0L
            onProgress(downloaded, total)

            BufferedOutputStream(FileOutputStream(target, appending && start > 0), BUFFER_SIZE).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                            lastReport = now
                            onProgress(downloaded, total)
                        }
                    }
                }
                out.flush()
            }

            onProgress(downloaded, if (total > 0) total else downloaded)
            return downloaded
        }
    }

    /** 전체 크기 계산. 206이면 Content-Range의 총합을, 아니면 본문 길이를 쓴다. */
    private fun contentTotal(contentRange: String?, bodyLength: Long, start: Long): Long {
        val fromRange = contentRange?.substringAfter('/', "")?.trim()
        if (!fromRange.isNullOrEmpty() && fromRange != "*") {
            fromRange.toLongOrNull()?.let { return it }
        }
        return if (bodyLength > 0) bodyLength + start else -1L
    }
}
