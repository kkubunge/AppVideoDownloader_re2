package com.aiutil.videodownloader.download

import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.model.HlsVariant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

/**
 * HLS(.m3u8) 다운로더. 세그먼트를 순서대로 이어 붙여 하나의 파일로 만든다.
 *
 * AES-128 암호화 플레이리스트는 복호화한다. SAMPLE-AES(FairPlay 등 DRM)는 지원하지 않는다.
 */
object HlsDownloader {

    /** 동시에 받아둘 세그먼트 수. 너무 키우면 메모리만 먹고 속도 이득이 적다. */
    /** 한 번에 병렬로 내려받을 조각 수. 너무 많으면 429 차단이 날 수 있어 8개로 균형을 맞춘다. */
    private const val PREFETCH = 8
    private const val IO_BUFFER_SIZE = 256 * 1024

    sealed interface Resolved {
        /** 마스터 플레이리스트 — 화질을 골라야 한다. [durationSec]은 화질과 무관하게 같다. */
        data class Variants(val variants: List<HlsVariant>, val durationSec: Double) : Resolved

        /** 바로 받을 수 있는 미디어 플레이리스트. */
        data class Media(
            val playlistUrl: String,
            val playlist: M3u8Parser.MediaPlaylist,
            val estimatedBytes: Long,
        ) : Resolved
    }

    data class Outcome(
        val bytes: Long,
        val isFragmentedMp4: Boolean,
        /** 소리가 따로 온 경우 그 파일. 영상과 합친 뒤 지운다. */
        val audioFile: File? = null,
    )

    suspend fun resolve(url: String, headers: Map<String, String>): Resolved =
        withContext(Dispatchers.IO) {
            val document = fetchPlaylist(url, headers)
            if (M3u8Parser.isMaster(document.text)) {
                val variants = M3u8Parser.parseMaster(document.text, document.baseUrl)
                if (variants.isEmpty()) {
                    throw IOException("마스터 플레이리스트에서 화질 목록을 찾지 못했다")
                }
                // 재생 길이는 어느 화질이든 같다. 가장 가벼운 것 하나만 읽어 길이를 얻는다.
                val duration = runCatching {
                    val lightest = variants.minByOrNull { it.bandwidth } ?: variants.last()
                    val media = fetchPlaylist(lightest.url, headers)
                    M3u8Parser.parseMedia(media.text, media.baseUrl).totalDurationSec
                }.getOrDefault(0.0)

                Resolved.Variants(variants, duration)
            } else {
                val playlist = M3u8Parser.parseMedia(document.text, document.baseUrl)
                rejectIfNotVideo(url, playlist)
                Resolved.Media(url, playlist, estimateFromFirstSegment(playlist, headers))
            }
        }

    /**
     * 자막 트랙을 영상으로 착각해 받는 것을 막는다.
     *
     * HLS 마스터에는 영상 말고 자막 트랙의 플레이리스트도 함께 들어 있다. 그 주소가
     * 감지 목록에 올라오면 .vtt 조각을 이어 붙여 재생되지 않는 파일이 만들어진다.
     */
    private fun segmentExtension(playlist: M3u8Parser.MediaPlaylist): String =
        playlist.segments.firstOrNull()
            ?.url?.substringBefore('?')?.substringAfterLast('.', "")?.lowercase()
            .orEmpty()

    private fun rejectIfNotVideo(url: String, playlist: M3u8Parser.MediaPlaylist) {
        if (playlist.segments.isEmpty()) return
        if (segmentExtension(playlist) in SUBTITLE_EXTENSIONS) {
            throw IOException(SUBTITLE_MESSAGE)
        }
        if (looksAudioOnly(url)) {
            throw IOException(AUDIO_ONLY_MESSAGE)
        }
    }

    private val SUBTITLE_EXTENSIONS = setOf("vtt", "webvtt", "srt", "ttml")

    private val SUBTITLE_URL_HINTS = listOf("/sub/", "/subs/", "subtitle", "caption", ".vtt")

    /** 소리만 담긴 트랙. HLS 마스터는 영상과 오디오를 따로 담는 일이 흔하다. */
    private val AUDIO_URL_HINTS = listOf("/mp4a/", "/aud/", "/audio/", "/aac/", "audio-only")

    private val MASTER_URL_HINTS = listOf("/pl/", "master", "playlist.m3u8", "manifest")
    private val VARIANT_VIDEO_URL_HINTS = listOf(
        "/vid/", "/avc1/", "/hevc/", "/hvc1/", "/h264/", "/vp09/", "/av01/", "video-only"
    )
    private val RESOLUTION_PATH = Regex("""/\d{3,4}x\d{3,4}/""")

    const val AUDIO_ONLY_MESSAGE = "소리만 있는 주소입니다. 같은 영상의 영상 주소를 골라 주세요"

    fun looksAudioOnly(url: String): Boolean {
        val lower = url.lowercase()
        return AUDIO_URL_HINTS.any { it in lower }
    }

    /** 화질별 비디오 전용 하위 플레이리스트로 보이는지 판별한다. */
    fun looksLikeVariantVideo(url: String): Boolean {
        val lower = url.lowercase()
        return VARIANT_VIDEO_URL_HINTS.any { it in lower } || RESOLUTION_PATH.containsMatchIn(lower)
    }

    /** 마스터 플레이리스트(화질·오디오 선택지 포함)로 보이는지 판별한다. */
    fun looksLikeMaster(url: String): Boolean {
        if (looksLikeNonVideo(url) || looksLikeVariantVideo(url)) return false
        val lower = url.lowercase()
        return MASTER_URL_HINTS.any { it in lower }
    }

    /**
     * 같은 영상의 여러 HLS 주소 중 어느 것을 먼저 시도할지 결정하는 우선순위 (작을수록 우선).
     * 0: 마스터 플레이리스트 (/pl/, master 등) — 화질 목록과 오디오 트랙(#EXT-X-MEDIA)을 모두 가짐
     * 1: 일반 HLS 주소
     * 2: 비디오 전용 하위 트랙 (/vid/avc1/720x1280/ 등) — 단독으로 받으면 소리가 빠질 수 있음
     * 3: 자막·오디오 전용 트랙 (/sub/, /mp4a/, .vtt 등)
     */
    fun hlsCandidatePriority(url: String): Int = when {
        looksLikeNonVideo(url) -> 3
        looksLikeVariantVideo(url) -> 2
        looksLikeMaster(url) -> 0
        else -> 1
    }

    /**
     * 주소 모양만 보고 영상이 아닐 가능성을 가늠한다(자막·오디오 전용).
     *
     * 확실하지 않다 — 사이트마다 경로가 다르다. 그래서 거르는 데는 쓰지 않고,
     * 어느 것부터 시도할지 순서를 정하는 데만 쓴다.
     */
    fun looksLikeNonVideo(url: String): Boolean {
        val lower = url.lowercase()
        return SUBTITLE_URL_HINTS.any { it in lower } || AUDIO_URL_HINTS.any { it in lower }
    }

    /** 이 문구를 보면 화면이 감지 목록을 열어 준다. 영상 주소를 바로 고를 수 있게. */
    const val SUBTITLE_MESSAGE = "이 주소는 자막 트랙입니다. 같은 영상의 영상 주소를 골라 주세요"

    /**
     * 화질별 예상 용량. 비트레이트 × 재생시간 ÷ 8.
     * 실제 크기와는 보통 10% 안쪽으로 차이 난다.
     */
    fun estimateBytes(bandwidth: Long, durationSec: Double): Long =
        if (bandwidth <= 0 || durationSec <= 0) -1L else (bandwidth * durationSec / 8).toLong()

    /**
     * 마스터 없이 미디어 플레이리스트만 있을 때는 비트레이트를 알 수 없다.
     * 첫 조각 크기를 재생시간 비율로 환산해 전체를 가늠한다 — 요청 한 번이면 된다.
     */
    private fun estimateFromFirstSegment(
        playlist: M3u8Parser.MediaPlaylist,
        headers: Map<String, String>,
    ): Long {
        val first = playlist.segments.firstOrNull() ?: return -1L
        if (playlist.totalDurationSec <= 0 || first.durationSec <= 0) return -1L

        val size = runCatching { contentLengthOf(first.url, headers) }.getOrDefault(-1L)
        if (size <= 0) return -1L
        return (size / first.durationSec * playlist.totalDurationSec).toLong()
    }

    private fun contentLengthOf(url: String, headers: Map<String, String>): Long {
        Http.probeClient.newCall(Http.requestBuilder(url, headers).head().build()).execute()
            .use { resp ->
                if (resp.isSuccessful) {
                    resp.header("Content-Length")?.toLongOrNull()?.let { return it }
                }
            }
        return -1L
    }

    /**
     * [playlistUrl]의 세그먼트를 [target]에 이어 붙인다.
     *
     * @param startSegment 이어받기 시작할 세그먼트 번호
     * @param startBytes 그 시점까지 기록된 바이트 수. 파일을 여기까지 잘라낸 뒤 이어 쓴다.
     * @param startAudioSegment 분리된 오디오 트랙 이어받기 시작 세그먼트 번호
     * @param startAudioBytes 분리된 오디오 트랙 이어받기 시작 바이트 수
     */
    suspend fun download(
        playlistUrl: String,
        audioUrl: String?,
        headers: Map<String, String>,
        target: File,
        startSegment: Int,
        startBytes: Long,
        startAudioSegment: Int = 0,
        startAudioBytes: Long = 0L,
        onProgress: (segmentIndex: Int, segmentCount: Int, bytes: Long) -> Unit,
        onAudioProgress: (segmentIndex: Int, segmentCount: Int, bytes: Long) -> Unit = { _, _, _ -> },
        onAudioReady: ((File) -> Unit)? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        suspend fun fetchSeparateAudio(url: String): File? {
            val file = File(target.parentFile, "${target.nameWithoutExtension}.audio")
            return try {
                DebugLog.log("HLS", "소리 트랙 받기 시작 (조각 ${startAudioSegment}부터)")
                downloadTrack(
                    playlistUrl = url,
                    headers = headers,
                    target = file,
                    startSegment = startAudioSegment,
                    startBytes = startAudioBytes,
                    // 소리 트랙이 맞으므로 '영상이 아니다'로 막으면 안 된다.
                    requireVideo = false,
                    onProgress = onAudioProgress,
                )
                DebugLog.log("HLS", "소리 트랙 ${file.length()}바이트")
                onAudioReady?.invoke(file)
                file
            } catch (ce: CancellationException) {
                // 일시정지/취소 시에는 파일을 보존하고 상위로 전파해야 이어받기가 동작한다.
                throw ce
            } catch (t: Throwable) {
                // 소리를 못 받았다고 영상까지 버릴 이유는 없다.
                DebugLog.log("HLS", "소리 트랙 실패 · ${t.message}")
                file.delete()
                null
            }
        }

        // 분리 오디오가 있고 처음부터 받는 경우 오디오를 먼저 받아 영상 다운로드와 동시에 AI 자막 생성이 돌게 한다.
        val downloadAudioFirst = audioUrl != null && startSegment == 0 && onAudioReady != null
        val earlyAudioFile = if (downloadAudioFirst) fetchSeparateAudio(audioUrl!!) else null

        val video = downloadTrack(
            playlistUrl = playlistUrl,
            headers = headers,
            target = target,
            startSegment = startSegment,
            startBytes = startBytes,
            onProgress = onProgress,
        )

        val audioFile = if (downloadAudioFirst) {
            earlyAudioFile
        } else {
            audioUrl?.let { fetchSeparateAudio(it) }
        }

        Outcome(
            bytes = video.bytes,
            isFragmentedMp4 = video.isFragmentedMp4,
            audioFile = audioFile,
        )
    }

    private suspend fun downloadTrack(
        playlistUrl: String,
        headers: Map<String, String>,
        target: File,
        startSegment: Int,
        startBytes: Long,
        requireVideo: Boolean = true,
        onProgress: (segmentIndex: Int, segmentCount: Int, bytes: Long) -> Unit,
    ): Outcome = withContext(Dispatchers.IO) {
        val document = fetchPlaylist(playlistUrl, headers)

        // 받기 직전에 마스터가 넘어오는 경우를 대비한다(주소가 바뀌었을 수 있다).
        val media = if (M3u8Parser.isMaster(document.text)) {
            val best = M3u8Parser.parseMaster(document.text, document.baseUrl).firstOrNull()
                ?: throw IOException("마스터 플레이리스트에서 화질 목록을 찾지 못했다")
            fetchPlaylist(best.url, headers)
        } else {
            document
        }

        val playlist = M3u8Parser.parseMedia(media.text, media.baseUrl)
        if (requireVideo) rejectIfNotVideo(playlistUrl, playlist)

        val extraNotes = buildString {
            if (playlist.discontinuityCount > 0) append(" · 불연속 ${playlist.discontinuityCount}회")
            if (playlist.skippedAdSegments > 0) append(" · 광고제외 ${playlist.skippedAdSegments}개")
        }
        DebugLog.log(
            "HLS",
            "조각 ${playlist.segments.size}개 · 길이 ${playlist.totalDurationSec.toInt()}초 · " +
                "첫 조각 .${segmentExtension(playlist)} · " +
                "초기화조각 ${if (playlist.initSegmentUrl != null) "있음(fMP4)" else "없음(TS)"} · " +
                "암호화 ${if (playlist.segments.any { it.key != null }) "AES-128" else "없음"}$extraNotes",
        )

        if (playlist.isLive) {
            throw IOException("라이브 스트림은 끝이 없어 통째로 받을 수 없다")
        }
        if (playlist.segments.isEmpty()) {
            throw IOException("플레이리스트에 세그먼트가 없다")
        }
        playlist.segments.firstOrNull { it.key?.method?.startsWith("SAMPLE-AES") == true }?.let {
            throw IOException("DRM(SAMPLE-AES)으로 보호된 스트림은 지원하지 않는다")
        }
        playlist.segments.firstOrNull {
            it.key != null && !it.key.method.equals("AES-128", ignoreCase = true)
        }?.let {
            throw IOException("지원하지 않는 암호화 방식: ${it.key?.method}")
        }

        target.parentFile?.mkdirs()
        var written = prepareTarget(target, startSegment, startBytes)
        val segments = playlist.segments
        var index = if (written == 0L) 0 else startSegment.coerceAtMost(segments.size)

        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val isFmp4 = playlist.initSegmentUrl != null
        var loggedDisguiseHeader = false
        onProgress(index, segments.size, written)

        if (index < segments.size) {
            java.io.BufferedOutputStream(FileOutputStream(target, written > 0), IO_BUFFER_SIZE).use { out ->
                // fMP4는 초기화 세그먼트가 맨 앞에 와야 재생된다.
                if (written == 0L && playlist.initSegmentUrl != null) {
                    val init = fetchBytes(playlist.initSegmentUrl, headers)
                    out.write(init)
                    written += init.size
                }

                coroutineScope {
                    val inFlight = ArrayDeque<Deferred<ByteArray>>()
                    var queued = index

                    fun queueNext() {
                        if (queued >= segments.size) return
                        val segment = segments[queued]
                        queued++
                        inFlight.addLast(
                            async(Dispatchers.IO) { fetchSegment(segment, headers, keyCache) }
                        )
                    }

                    repeat(PREFETCH) { queueNext() }

                    while (inFlight.isNotEmpty()) {
                        coroutineContext.ensureActive()
                        val rawData = inFlight.removeFirst().await()
                        val data = if (isFmp4) {
                            rawData
                        } else {
                            val (cleaned, stripped) = sanitizeTsSegment(rawData)
                            if (stripped > 0 && !loggedDisguiseHeader) {
                                loggedDisguiseHeader = true
                                DebugLog.log("HLS", "세그먼트 위장 바이트 제거 · 첫 발견 ${stripped}바이트 정리")
                            }
                            cleaned
                        }
                        out.write(data)
                        written += data.size
                        index++
                        onProgress(index, segments.size, written)
                        queueNext()
                    }
                }
                out.flush()
            }
        }

        DebugLog.log("HLS", "받기 끝 · ${written}바이트 기록")
        Outcome(bytes = written, isFragmentedMp4 = isFmp4)
    }

    /**
     * TS 세그먼트 앞뒤에 붙은 이미지 위장 헤더(.jpg/.png/.gif 등)나 비정렬 쓰레기 바이트를 벗겨낸다.
     *
     * MPEG-TS 패킷은 188바이트 고정 크기이며 항상 0x47 동기 바이트로 시작한다.
     * 연속된 188바이트 간격의 0x47이 확인될 때만 잘라내고, TS가 아닌 스트림(초기화 맵 없는 fMP4나
     * 순수 ADTS 오디오 조각)은 원본 그대로 돌려보낸다.
     *
     * @return (정제된 바이트 배열, 제거된 총 바이트 수)
     */
    internal fun sanitizeTsSegment(data: ByteArray): Pair<ByteArray, Int> {
        if (data.size < TS_PACKET_SIZE) return data to 0
        val offset = findTsSyncOffset(data)
        if (offset < 0) return data to 0

        val alignedLen = ((data.size - offset) / TS_PACKET_SIZE) * TS_PACKET_SIZE
        if (alignedLen <= 0) return data to 0
        if (offset == 0 && alignedLen == data.size) return data to 0

        val cleaned = data.copyOfRange(offset, offset + alignedLen)
        return cleaned to (data.size - cleaned.size)
    }

    private fun findTsSyncOffset(data: ByteArray): Int {
        val size = data.size
        when {
            size >= TS_PACKET_SIZE * 3 -> {
                val limit = size - TS_PACKET_SIZE * 2 - 1
                // 대부분의 위장 이미지 헤더는 앞쪽 8KB 이내에 끝나므로 앞부분을 먼저 빠르게 훑는다.
                for (i in 0..limit) {
                    if (data[i] == TS_SYNC_BYTE &&
                        data[i + TS_PACKET_SIZE] == TS_SYNC_BYTE &&
                        data[i + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
                    ) {
                        return i
                    }
                }
                return -1
            }

            size >= TS_PACKET_SIZE * 2 -> {
                val limit = size - TS_PACKET_SIZE - 1
                for (i in 0..limit) {
                    if (data[i] == TS_SYNC_BYTE && data[i + TS_PACKET_SIZE] == TS_SYNC_BYTE) {
                        return i
                    }
                }
                return -1
            }

            else -> {
                val limit = size - TS_PACKET_SIZE
                for (i in 0..limit) {
                    if (data[i] == TS_SYNC_BYTE) return i
                }
                return -1
            }
        }
    }

    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47

    /**
     * 이어받기 준비. 기록된 바이트 수까지만 남기고 잘라낸다 — 중간에 끊긴 세그먼트 조각이
     * 남아 있으면 파일이 깨진다.
     */
    private fun prepareTarget(target: File, startSegment: Int, startBytes: Long): Long {
        if (startSegment <= 0 || startBytes <= 0 || !target.exists()) {
            target.delete()
            return 0L
        }
        return try {
            RandomAccessFile(target, "rw").use { raf ->
                if (raf.length() > startBytes) raf.setLength(startBytes)
                raf.length()
            }
        } catch (t: Throwable) {
            target.delete()
            0L
        }
    }

    private suspend fun fetchSegment(
        segment: M3u8Parser.Segment,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>,
    ): ByteArray {
        val raw = fetchBytes(segment.url, headers)
        val key = segment.key ?: return raw
        val keyBytes = keyCache[key.keyUrl]
            ?: fetchKeyWithFallback(key.keyUrl, segment.url, headers).also { keyCache[key.keyUrl] = it }
        return decryptAes128(raw, keyBytes, key.ivHex, segment.sequence)
    }

    /**
     * 키 주소가 상대경로로 적혀 있으면 페이지 주소 기준으로 잘못 풀려 404가 난다.
     * 조각이 실제로 있는 서버 기준으로도 풀어 보며 되는 주소를 찾는다.
     */
    private suspend fun fetchKeyWithFallback(
        keyUrl: String,
        segmentUrl: String,
        headers: Map<String, String>,
    ): ByteArray {
        try {
            return fetchKeyBytes(keyUrl, headers)
        } catch (first: IOException) {
            if (keyUrl.startsWith("data:", true)) throw first
            val candidates = linkedSetOf<String>()
            runCatching {
                val k = java.net.URL(keyUrl)
                val s = java.net.URL(segmentUrl)
                val pathQuery = k.file // 경로 + 쿼리
                val segDir = segmentUrl.substringBefore('?').substringBeforeLast('/') + "/"
                candidates += "${s.protocol}://${s.authority}$pathQuery"
                candidates += segDir + pathQuery.substringBefore('?').substringAfterLast('/') +
                    (k.query?.let { "?$it" } ?: "")
            }
            candidates.remove(keyUrl)
            for (c in candidates) {
                try {
                    val bytes = fetchKeyBytes(c, headers)
                    DebugLog.log("HLS", "키 주소 대체 성공 · ${c.take(120)}")
                    return bytes
                } catch (_: IOException) {
                }
            }
            DebugLog.log("HLS", "키 받기 실패 · 원래=${keyUrl.take(120)} · 시도=${candidates.joinToString(" | ") { it.take(100) }}")
            throw IOException("암호화 키를 받지 못했다 (${first.message})")
        }
    }

    /** AES-128 키를 가져온다. `data:...;base64,...` 인라인 키와 `text/plain` 16바이트 키도 지원한다. */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private suspend fun fetchKeyBytes(keyUrl: String, headers: Map<String, String>): ByteArray {
        if (keyUrl.startsWith("data:", ignoreCase = true)) {
            val payload = keyUrl.substringAfter(',', "")
            val isBase64 = keyUrl.substringBefore(',').contains("base64", ignoreCase = true)
            val decoded = if (isBase64) {
                kotlin.io.encoding.Base64.decode(payload.trim())
            } else {
                java.net.URLDecoder.decode(payload, "ISO-8859-1").toByteArray(Charsets.ISO_8859_1)
            }
            if (decoded.isEmpty()) throw IOException("인라인 암호화 키가 비어 있다")
            return decoded
        }
        val raw = fetchBytes(keyUrl, headers, allowTextualKey = true)
        // 일부 서버가 16바이트 바이너리 대신 32글자 16진수 문자열로 키를 내려주는 경우 대응
        if (raw.size == 32 && raw.all {
                val c = it.toInt().toChar()
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            }
        ) {
            return hexToBytes(String(raw, Charsets.US_ASCII))
        }
        return raw
    }

    private fun decryptAes128(
        data: ByteArray,
        key: ByteArray,
        ivHex: String?,
        sequence: Long,
    ): ByteArray {
        val iv = if (ivHex != null) hexToBytes(ivHex) else sequenceToIv(sequence)
        val secretKey = SecretKeySpec(key, "AES")
        val ivSpec = IvParameterSpec(iv)

        if (data.size % 16 == 0) {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)
            return cipher.doFinal(data)
        }

        // 암호문 앞에 16바이트 배수가 아닌 위장 시그니처가 붙은 변종 스트림 대응
        val remainder = data.size % 16
        val trimmed = data.copyOfRange(remainder, data.size)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)
        return cipher.doFinal(trimmed)
    }

    /** 사이트 진단 리포트용으로 HLS 플레이리스트와 첫 조각의 구조를 짧게 요약한다. */
    suspend fun inspectForDiagnostics(url: String, headers: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            try {
                val doc = fetchPlaylist(url, headers)
                if (M3u8Parser.isMaster(doc.text)) {
                    val variants = M3u8Parser.parseMaster(doc.text, doc.baseUrl)
                    val firstSummary = variants.firstOrNull()?.let { top ->
                        runCatching {
                            val sub = fetchPlaylist(top.url, headers)
                            val media = M3u8Parser.parseMedia(sub.text, sub.baseUrl)
                            "대표화질 조각=${media.segments.size}, 길이=${media.totalDurationSec.toInt()}초, " +
                                "불연속=${media.discontinuityCount}, 광고제외=${media.skippedAdSegments}, " +
                                "컨테이너=${if (media.initSegmentUrl != null) "fMP4" else "TS"}"
                        }.getOrDefault("하위 플레이리스트 조회 실패")
                    } ?: "화질 없음"
                    "마스터 플레이리스트 · 화질 ${variants.size}개 " +
                        "(오디오분리=${variants.any { it.audioUrl != null }}) · $firstSummary"
                } else {
                    val media = M3u8Parser.parseMedia(doc.text, doc.baseUrl)
                    val firstSeg = media.segments.firstOrNull()
                    val headHex = firstSeg?.let { seg ->
                        runCatching {
                            val raw = fetchSegment(seg, headers, ConcurrentHashMap())
                            val (_, stripped) = sanitizeTsSegment(raw)
                            val hex = raw.take(12).joinToString(" ") { "%02X".format(it) }
                            "첫조각크기=${raw.size}B, 앞12B=[$hex], 위장바이트=${stripped}B"
                        }.getOrElse {
                            "첫조각확인실패(${it.message}) · 헤더변형시험[${probeSegmentVariants(seg.url, headers)}]"
                        }
                    } ?: "세그먼트 없음"
                    "미디어 플레이리스트 · 조각=${media.segments.size}, 길이=${media.totalDurationSec.toInt()}초, " +
                        "확장자=.${segmentExtension(media)}, 컨테이너=${if (media.initSegmentUrl != null) "fMP4" else "TS"}, " +
                        "암호화=${firstSeg?.key?.method ?: "없음"}, 불연속=${media.discontinuityCount}, " +
                        "광고제외=${media.skippedAdSegments} · $headHex"
                }
            } catch (t: Throwable) {
                "플레이리스트 진단 실패: ${t.message}"
            }
        }

    /**
     * 첫 조각이 404/403일 때, 어떤 요청 헤더 조합이 서버에서 통하는지 시험해 한 줄로 요약한다.
     * (Referer·Origin·Cookie·User-Agent 중 무엇이 문제인지 가려내기 위한 진단 전용)
     */
    private fun probeSegmentVariants(segUrl: String, headers: Map<String, String>): String {
        val host = hostOf(segUrl)
        val rootOrigin = "https://$host"
        fun lower(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
        val cookie = lower("Cookie")
        val pageReferer = lower("Referer")
        val variants = linkedMapOf<String, Map<String, String>>(
            "현재" to headers,
            "쿠키없음" to headers.filterKeys { !it.equals("Cookie", true) },
            "Referer없음" to headers.filterKeys { !it.equals("Referer", true) && !it.equals("Origin", true) },
            "Referer=미디어호스트" to headers + mapOf("Referer" to "$rootOrigin/", "Origin" to rootOrigin),
            "Origin없음" to headers.filterKeys { !it.equals("Origin", true) },
            "PC-UA" to headers + mapOf("User-Agent" to Http.DESKTOP_UA),
            "XHR헤더" to headers + mapOf("X-Requested-With" to "XMLHttpRequest", "Accept" to "*/*"),
        )
        val parts = variants.map { (label, h) ->
            val result = runCatching {
                Http.probeClient.newCall(Http.requestBuilder(segUrl, h).get().build()).execute().use { resp ->
                    val len = resp.header("Content-Length") ?: "?"
                    val type = resp.header("Content-Type")?.substringBefore(';') ?: "?"
                    "${resp.code}/$type/${len}B"
                }
            }.getOrElse { "오류:${it.javaClass.simpleName}" }
            "$label=$result"
        }
        val cookieNames = cookie.split(';').map { it.substringBefore('=').trim() }.filter { it.isNotEmpty() }
        return parts.joinToString(" ; ") +
            " ; 보낸쿠키=${cookieNames.joinToString(",").take(80).ifEmpty { "없음" }}" +
            " ; Referer=${pageReferer.take(60)}"
    }

    /** IV가 명시되지 않으면 미디어 시퀀스 번호를 16바이트 빅엔디안으로 쓴다(RFC 8216). */
    private fun sequenceToIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until 8) {
            iv[15 - i] = ((sequence shr (8 * i)) and 0xFF).toByte()
        }
        return iv
    }

    private fun hexToBytes(input: String): ByteArray {
        val hex = input.removePrefix("0x").removePrefix("0X").trim()
        val padded = if (hex.length % 2 == 0) hex else "0$hex"
        return ByteArray(padded.length / 2) {
            padded.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }

    /** 플레이리스트 본문과, 상대 경로를 풀 때 기준이 될 주소. */
    private data class Playlist(val text: String, val baseUrl: String)

    /**
     * 플레이리스트를 받는다.
     *
     * 리다이렉트를 따라갔다면 조각의 상대 경로는 **최종 주소**를 기준으로 풀어야 한다.
     * 원래 주소로 풀면 전혀 다른 곳을 가리키게 되고, 서버는 보통 오류 페이지를 돌려준다.
     */
    private fun fetchPlaylist(url: String, headers: Map<String, String>): Playlist {
        InlinePlaylistRegistry.get(url)?.let { cached ->
            return Playlist(cached.text, cached.baseUrl)
        }
        if (InlinePlaylistRegistry.isInlineUrl(url)) {
            throw IOException("브라우저 메모리 플레이리스트가 만료되었습니다. 원본 페이지에서 새로 스캔 후 받아 주세요")
        }
        return Http.client.newCall(Http.requestBuilder(url, headers).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("플레이리스트를 받지 못했다 (${resp.code})")
            val body = resp.body?.string() ?: throw IOException("플레이리스트가 비어 있다")
            if (!body.contains("#EXTM3U")) {
                throw IOException("플레이리스트가 아닌 응답을 받았습니다. 주소가 만료됐을 수 있습니다")
            }
            Playlist(body, resp.request.url.toString())
        }
    }

    /** 한 번 끊겼다고 전체가 날아가면 아깝다. 몇 번 더 시도해 본다. */
    private suspend fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        allowTextualKey: Boolean = false,
    ): ByteArray {
        var last: IOException? = null
        repeat(SEGMENT_ATTEMPTS) { attempt ->
            try {
                return fetchBytesOnce(url, headers, allowTextualKey)
            } catch (e: IOException) {
                last = e
                if (attempt < SEGMENT_ATTEMPTS - 1) delay(RETRY_DELAY_MS * (attempt + 1))
            }
        }
        throw last ?: IOException("조각을 받지 못했다")
    }

    private fun fetchBytesOnce(
        url: String,
        headers: Map<String, String>,
        allowTextualKey: Boolean = false,
    ): ByteArray =
        Http.client.newCall(Http.requestBuilder(url, headers).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("조각을 받지 못했다 (${resp.code})")

            val bytes = resp.body?.bytes() ?: throw IOException("조각이 비어 있다")
            if (bytes.isEmpty()) throw IOException("조각이 비어 있다")

            // 오류를 404가 아니라 200 + HTML/JSON으로 돌려주는 서버가 많다.
            // 단, 16/32바이트 AES 키 파일을 text/plain으로 내려주는 서버는 허용한다.
            val type = resp.header("Content-Type")?.lowercase().orEmpty()
            val isValidSmallKey = allowTextualKey && (bytes.size == 16 || bytes.size == 32)
            if (!isValidSmallKey && TEXTUAL_TYPES.any { it in type }) {
                throw IOException(
                    "조각 대신 오류 응답을 받았습니다 " +
                        "(${resp.code} ${type.substringBefore(';')} · ${hostOf(url)}). " +
                        "주소가 만료됐거나 로그인이 필요할 수 있습니다"
                )
            }
            bytes
        }

    private fun hostOf(url: String): String =
        runCatching { java.net.URL(url).host }.getOrDefault("")

    private val TEXTUAL_TYPES = listOf("text/", "html", "json", "xml")

    /** 조각 하나를 포기하기 전까지의 시도 횟수. */
    private const val SEGMENT_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 400L
}
