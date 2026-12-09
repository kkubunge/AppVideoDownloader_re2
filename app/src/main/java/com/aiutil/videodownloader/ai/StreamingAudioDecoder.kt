package com.aiutil.videodownloader.ai

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 동영상/오디오 파일을 단 1회만 열어 16kHz 모노 Float PCM(-1f..1f) 스트림으로 디코딩한다.
 * Silero VAD 입력 규격(512샘플 단위)에 맞춰 청크를 전달한다.
 */
object StreamingAudioDecoder {

    const val TARGET_SAMPLE_RATE = 16_000
    const val VAD_WINDOW_SAMPLES = 512

    suspend fun decodeTo16kMonoFloatStream(
        context: Context,
        filePath: String,
        uriString: String,
        onChunk: suspend (FloatArray) -> Unit,
        onProgress: (Float) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var totalSamplesEmitted = 0L

        try {
            if (!setExtractorDataSource(extractor, context, filePath, uriString)) {
                return@withContext 0L
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return@withContext 0L

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext 0L
            val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                audioFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            extractor.selectTrack(audioTrackIndex)

            var inputSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44_100
            var channelCount = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else 2
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = createAudioDecoder(mime, audioFormat)

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var tryAgainAfterEos = 0

            // 512샘플 * 32 = 16,384샘플 (~1초) 단위로 모아 전달해 코루틴 호출 오버헤드 최소화
            val emitBatchSize = VAD_WINDOW_SAMPLES * 32
            val accBuffer = FloatArray(emitBatchSize)
            var accPos = 0
            var lastProgressPtsUs = 0L

            while (!outputDone) {
                currentCoroutineContext().ensureActive()

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            tryAgainAfterEos++
                            if (tryAgainAfterEos >= 80) {
                                outputDone = true
                            }
                        }
                    }

                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        tryAgainAfterEos = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            inputSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIdx >= 0 -> {
                        tryAgainAfterEos = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val resampled = downsampleToMono16kFloat(
                                pcmBuffer = outBuf,
                                byteCount = bufferInfo.size,
                                sampleRate = inputSampleRate,
                                channels = channelCount,
                                pcmEncoding = pcmEncoding,
                            )
                            var srcOff = 0
                            while (srcOff < resampled.size) {
                                val space = emitBatchSize - accPos
                                val copyLen = minOf(space, resampled.size - srcOff)
                                System.arraycopy(resampled, srcOff, accBuffer, accPos, copyLen)
                                accPos += copyLen
                                srcOff += copyLen
                                if (accPos == emitBatchSize) {
                                    onChunk(accBuffer.copyOf())
                                    totalSamplesEmitted += emitBatchSize
                                    accPos = 0
                                }
                            }
                            if (durationUs > 0L && bufferInfo.presentationTimeUs - lastProgressPtsUs >= 1_000_000L) {
                                lastProgressPtsUs = bufferInfo.presentationTimeUs
                                onProgress((bufferInfo.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (accPos > 0) {
                onChunk(accBuffer.copyOf(accPos))
                totalSamplesEmitted += accPos
            }
            onProgress(1f)
            totalSamplesEmitted
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun downsampleToMono16kFloat(
        pcmBuffer: ByteBuffer,
        byteCount: Int,
        sampleRate: Int,
        channels: Int,
        pcmEncoding: Int,
    ): FloatArray {
        val ordered = pcmBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val mono: FloatArray = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floatBuf = ordered.asFloatBuffer()
            val count = minOf(byteCount / (4 * channels), floatBuf.remaining() / channels)
            if (count <= 0) return FloatArray(0)
            FloatArray(count) { i ->
                var sum = 0f
                for (ch in 0 until channels) {
                    sum += floatBuf.get(i * channels + ch)
                }
                (sum / channels).coerceIn(-1f, 1f)
            }
        } else {
            val shortBuf = ordered.asShortBuffer()
            val count = minOf(byteCount / (2 * channels), shortBuf.remaining() / channels)
            if (count <= 0) return FloatArray(0)
            FloatArray(count) { i ->
                var sum = 0f
                for (ch in 0 until channels) {
                    sum += shortBuf.get(i * channels + ch).toFloat() / 32768f
                }
                (sum / channels).coerceIn(-1f, 1f)
            }
        }

        if (sampleRate == TARGET_SAMPLE_RATE || mono.isEmpty()) return mono

        val ratio = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = (mono.size / ratio).toInt().coerceAtLeast(1)
        if (ratio > 1.0) {
            return FloatArray(outLen) { i ->
                val start = (i * ratio).toInt().coerceIn(0, mono.size - 1)
                val end = (((i + 1) * ratio).toInt()).coerceIn(start + 1, mono.size)
                var sum = 0f
                for (k in start until end) sum += mono[k]
                sum / (end - start)
            }
        }
        return FloatArray(outLen) { i ->
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, mono.size - 1)
            val nextIdx = (idx + 1).coerceAtMost(mono.size - 1)
            val frac = (pos - idx).toFloat()
            mono[idx] * (1f - frac) + mono[nextIdx] * frac
        }
    }

    private fun setExtractorDataSource(
        extractor: MediaExtractor,
        context: Context,
        filePath: String,
        uriString: String,
    ): Boolean {
        if (filePath.isNotBlank() && File(filePath).canRead()) {
            val ok = runCatching {
                extractor.setDataSource(filePath)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        if (uriString.isNotBlank()) {
            return runCatching {
                extractor.setDataSource(context, Uri.parse(uriString), null)
                true
            }.getOrDefault(false)
        }
        return false
    }

    private fun createAudioDecoder(mime: String, format: MediaFormat): MediaCodec {
        runCatching {
            return MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
        }
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in infos) {
            if (info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            val created = runCatching {
                MediaCodec.createByCodecName(info.name).apply {
                    configure(format, null, null, 0)
                    start()
                }
            }.getOrNull()
            if (created != null) return created
        }
        error("오디오 디코더($mime)를 초기화할 수 없습니다.")
    }
}
