package com.aiutil.videodownloader.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.aiutil.videodownloader.core.DebugLog
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * 이어 붙인 스트림을 일반 MP4로 다시 담는다. 재인코딩 없이 컨테이너만 바꾸므로
 * 빠르고 화질 손실이 없다.
 *
 * 세 가지 핵심 호환성 처리를 수행한다.
 *  1) MPEG-TS의 ADTS AAC 오디오(`audio/mp4a-latm`) 패킷에서 7/9바이트 ADTS 헤더를 제거하고,
 *     한 PES에 여러 개 묶인 프레임을 개별 Raw AAC 샘플로 쪼개 모든 재생기에서 소리가 나오게 한다.
 *  2) H.264/HEVC B-프레임의 출력 순서(PTS)를 보존해 프레임 역전·끊김을 막는다.
 *  3) 세그먼트 경계(#EXT-X-DISCONTINUITY·PTS 0초 리셋)에서 타임스탬프가 튀면 시간축을 이어 붙인다.
 */
object Mp4Remuxer {

    private const val TAG = "Mp4Remuxer"

    /** 조각 하나가 통째로 담길 만큼 넉넉히 잡는다. 작으면 읽다가 터진다. */
    private const val MIN_BUFFER = 2 shl 20

    /** 개별 AAC 프레임 하나를 담기에 충분한 버퍼 크기. */
    private const val AUDIO_FRAME_BUFFER = 64 * 1024

    /**
     * 마지막 변환이 왜 실패했는지. 재생이 안 될 때 원인을 가리기 위해 남긴다.
     * 로그만으로는 기기에서 확인할 수 없다.
     */
    @Volatile
    var lastFailure: String? = null
        private set

    /**
     * [sources]의 트랙을 모아 [dst] 하나로 담는다.
     *
     * 영상과 소리가 따로 온 스트림은 파일이 둘이다. 같은 종류의 트랙은 처음 것만
     * 쓴다 — 영상 쪽에 소리가 이미 들어 있는데 소리 파일까지 더하면 두 번 들어간다.
     *
     * @return 성공하면 true. 실패 시 [dst]는 정리된다.
     */
    fun remux(sources: List<File>, dst: File): Boolean {
        val inputs = sources.filter { it.exists() && it.length() > 0 }
        if (inputs.isEmpty()) {
            lastFailure = "합칠 원본이 없다"
            return false
        }
        DebugLog.log("변환", "시작 · 원본 ${inputs.size}개 · ${inputs.sumOf { it.length() }}바이트")

        // 1차: B-프레임 출력 타임스탬프(CTTS)를 온전히 보존하는 표준 모드로 변환한다.
        if (remuxOnce(inputs, dst, allowVideoReorder = true)) {
            return true
        }

        // 일부 구형 기기 펌웨어의 MediaMuxer가 비단조 비디오 PTS를 거부한 경우에만 단조 보정 모드로 재시도한다.
        dst.delete()
        DebugLog.log("변환", "호환 모드로 재시도 (${lastFailure ?: "오류"})")
        return remuxOnce(inputs, dst, allowVideoReorder = false)
    }

    private fun remuxOnce(
        inputs: List<File>,
        dst: File,
        allowVideoReorder: Boolean,
    ): Boolean {
        val extractors = inputs.map { MediaExtractor() }
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            dst.delete()
            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // 1단계: 모든 원본의 트랙을 먼저 조사하고 등록한다. start() 뒤에는 추가할 수 없다.
            val plans = ArrayList<SourcePlan>(inputs.size)
            val takenKinds = HashSet<String>()
            var bufferSize = MIN_BUFFER

            inputs.forEachIndexed { index, file ->
                val extractor = extractors[index]
                extractor.setDataSource(file.absolutePath)

                val trackMap = HashMap<Int, Int>()
                val videoTracks = HashSet<Int>()
                val adtsAudioTracks = HashSet<Int>()

                for (i in 0 until extractor.trackCount) {
                    val rawFormat = extractor.getTrackFormat(i)
                    val mime = rawFormat.getString(MediaFormat.KEY_MIME).orEmpty()
                    val kind = mime.substringBefore('/')
                    if (kind != "video" && kind != "audio") continue
                    if (!takenKinds.add(kind)) continue

                    if (rawFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        bufferSize = maxOf(
                            bufferSize,
                            rawFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE),
                        )
                    }

                    val muxFormat: MediaFormat
                    if (kind == "video") {
                        videoTracks += i
                        muxFormat = rawFormat
                        DebugLog.log("변환", "트랙 $mime (원본 ${index + 1})")
                    } else {
                        val probed = probeAudioTrack(file, i, rawFormat)
                        muxFormat = probed.format
                        if (probed.isAdts) {
                            adtsAudioTracks += i
                            DebugLog.log(
                                "변환",
                                "트랙 $mime (원본 ${index + 1} · ADTS분리 ${probed.sampleRate}Hz ${probed.channelCount}ch)",
                            )
                        } else {
                            DebugLog.log("변환", "트랙 $mime (원본 ${index + 1})")
                        }
                    }

                    extractor.selectTrack(i)
                    trackMap[i] = muxer.addTrack(muxFormat)
                }

                val initialOffsetUs = if (trackMap.size >= 2) {
                    probeSharedInitialOffsetUs(file, trackMap.keys, videoTracks)
                } else {
                    null
                }

                plans += SourcePlan(
                    extractor = extractor,
                    trackMap = trackMap,
                    videoTracks = videoTracks,
                    adtsAudioTracks = adtsAudioTracks,
                    initialOffsetUs = initialOffsetUs,
                )
            }

            check(plans.any { it.trackMap.isNotEmpty() }) { "옮길 영상/음성 트랙이 없다" }

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(bufferSize)
            val audioOutBuffer = ByteBuffer.allocate(AUDIO_FRAME_BUFFER)
            val scratchArray = ByteArray(bufferSize)
            val info = MediaCodec.BufferInfo()

            var videoWritten = 0
            var audioWritten = 0
            var discontinuities = 0

            plans.forEach { plan ->
                val stats = copySamples(
                    plan = plan,
                    muxer = muxer,
                    buffer = buffer,
                    audioOutBuffer = audioOutBuffer,
                    scratchArray = scratchArray,
                    info = info,
                    allowVideoReorder = allowVideoReorder,
                )
                videoWritten += stats.videoSamples
                audioWritten += stats.audioSamples
                discontinuities += stats.discontinuities
            }

            val totalWritten = videoWritten + audioWritten
            check(totalWritten > 0) { "옮긴 샘플이 하나도 없다" }

            // moov 색인 기록과 컨테이너 마감 검증은 stop()에서 일어난다.
            // 반드시 try 안에서 호출해야 마감 실패를 놓치지 않는다.
            muxer.stop()
            muxerStarted = false

            lastFailure = null
            val discNote = if (discontinuities > 0) " · 불연속보정 ${discontinuities}회" else ""
            DebugLog.log(
                "변환",
                "성공 · 샘플 ${totalWritten}개(영상 $videoWritten / 음성 $audioWritten)$discNote · ${dst.length()}바이트",
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "MP4 변환 실패 (allowVideoReorder=$allowVideoReorder)", t)
            lastFailure = "${t::class.java.simpleName}: ${t.message ?: "원인 불명"}"
            DebugLog.log("변환", "실패 · $lastFailure")
            false
        } finally {
            extractors.forEach { runCatching { it.release() } }
            muxer?.let { m ->
                if (muxerStarted) runCatching { m.stop() }
                runCatching { m.release() }
            }
        }.also { success ->
            if (!success) dst.delete()
        }
    }

    private class AudioProbeResult(
        val format: MediaFormat,
        val isAdts: Boolean,
        val sampleRate: Int,
        val channelCount: Int,
    )

    /**
     * 별도의 일회용 Extractor로 오디오 트랙의 첫 샘플을 확인해 ADTS 스트림인지 판별하고,
     * MP4(`mp4a`) 컨테이너가 요구하는 깨끗한 `csd-0` 포맷을 구성한다.
     */
    private fun probeAudioTrack(
        file: File,
        trackIndex: Int,
        rawFormat: MediaFormat,
    ): AudioProbeResult {
        val mime = rawFormat.getString(MediaFormat.KEY_MIME).orEmpty()
        val fallbackRate = if (rawFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            rawFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else {
            48_000
        }
        val fallbackChannels = if (rawFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            rawFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else {
            2
        }

        if (mime != MediaFormat.MIMETYPE_AUDIO_AAC) {
            return AudioProbeResult(rawFormat, false, fallbackRate, fallbackChannels)
        }

        val probe = MediaExtractor()
        try {
            probe.setDataSource(file.absolutePath)
            probe.selectTrack(trackIndex)
            val tempBuf = ByteBuffer.allocate(64 * 1024)
            val tempBytes = ByteArray(64 * 1024)

            repeat(5) {
                val read = probe.readSampleData(tempBuf, 0)
                if (read < 0) return@repeat
                if (read >= 7) {
                    tempBuf.position(0)
                    tempBuf.limit(read)
                    tempBuf.get(tempBytes, 0, read)
                    val frames = AdtsAacUtil.extractRawFrames(tempBytes, read)
                    if (!frames.isNullOrEmpty()) {
                        val hdr = frames.first().header
                        val clean = MediaFormat.createAudioFormat(
                            MediaFormat.MIMETYPE_AUDIO_AAC,
                            hdr.sampleRate,
                            hdr.channelCount,
                        )
                        val existingCsd = rawFormat.getByteBuffer("csd-0")
                        val csdBytes = if (existingCsd != null && existingCsd.remaining() >= 2) {
                            val copy = ByteArray(existingCsd.remaining())
                            existingCsd.duplicate().get(copy)
                            // 간혹 잘못된 파서가 ADTS 헤더(0xFFF)를 csd-0에 넣는 경우를 거른다.
                            val looksLikeAdts = (copy[0].toInt() and 0xFF) == 0xFF &&
                                (copy[1].toInt() and 0xF0) == 0xF0
                            if (looksLikeAdts) hdr.buildCsd0() else copy
                        } else {
                            hdr.buildCsd0()
                        }
                        clean.setByteBuffer("csd-0", ByteBuffer.wrap(csdBytes))
                        if (rawFormat.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            clean.setInteger(
                                MediaFormat.KEY_BIT_RATE,
                                rawFormat.getInteger(MediaFormat.KEY_BIT_RATE),
                            )
                        }
                        return AudioProbeResult(clean, true, hdr.sampleRate, hdr.channelCount)
                    }
                }
                if (!probe.advance()) return@repeat
            }
        } catch (t: Throwable) {
            Log.w(TAG, "오디오 트랙 사전 검사 실패, 기본 포맷 사용", t)
        } finally {
            runCatching { probe.release() }
        }

        return AudioProbeResult(rawFormat, false, fallbackRate, fallbackChannels)
    }

    /**
     * 같은 원본에 영상과 음성이 함께 들어 있을 때 두 트랙의 초기 시작 오프셋을 맞춘다.
     * 각자 0초로 당기면 초기 무음이나 첫 키프레임 지연만큼 립싱크가 어긋날 수 있다.
     */
    private fun probeSharedInitialOffsetUs(
        file: File,
        selectedTracks: Set<Int>,
        videoTracks: Set<Int>,
    ): Long? {
        val probe = MediaExtractor()
        return try {
            probe.setDataSource(file.absolutePath)
            selectedTracks.forEach { probe.selectTrack(it) }

            var firstVideoSyncUs: Long? = null
            var firstAudioUs: Long? = null
            var steps = 0

            while (steps < 200 && (firstVideoSyncUs == null || firstAudioUs == null)) {
                val track = probe.sampleTrackIndex
                if (track < 0) break
                val time = probe.sampleTime
                val isSync = (probe.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0

                if (time >= 0) {
                    if (track in videoTracks) {
                        if (isSync && firstVideoSyncUs == null) firstVideoSyncUs = time
                    } else if (firstAudioUs == null) {
                        firstAudioUs = time
                    }
                }
                steps++
                if (!probe.advance()) break
            }

            val v = firstVideoSyncUs
            val a = firstAudioUs
            if (v != null && a != null && abs(v - a) <= 5_000_000L) {
                -minOf(v, a)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { probe.release() }
        }
    }

    private class SourcePlan(
        val extractor: MediaExtractor,
        val trackMap: Map<Int, Int>,
        val videoTracks: Set<Int>,
        val adtsAudioTracks: Set<Int>,
        val initialOffsetUs: Long?,
    )

    private class CopyStats(
        val videoSamples: Int,
        val audioSamples: Int,
        val discontinuities: Int,
    )

    /** 원본 하나의 샘플을 전부 옮긴다. */
    private fun copySamples(
        plan: SourcePlan,
        muxer: MediaMuxer,
        buffer: ByteBuffer,
        audioOutBuffer: ByteBuffer,
        scratchArray: ByteArray,
        info: MediaCodec.BufferInfo,
        allowVideoReorder: Boolean,
    ): CopyStats {
        if (plan.trackMap.isEmpty()) return CopyStats(0, 0, 0)

        val timelines = HashMap<Int, TrackTimeline>(plan.trackMap.size)
        plan.trackMap.forEach { (inTrack, outTrack) ->
            timelines[outTrack] = TrackTimeline(
                isVideo = inTrack in plan.videoTracks,
                allowVideoReorder = allowVideoReorder,
                initialBaseOffsetUs = plan.initialOffsetUs,
            )
        }

        var scratch = scratchArray
        var videoSamples = 0
        var audioSamples = 0
        var seenKeyFrame = false

        while (true) {
            buffer.clear()
            val size = plan.extractor.readSampleData(buffer, 0)
            if (size < 0) break

            val inputTrack = plan.extractor.sampleTrackIndex
            val outputTrack = plan.trackMap[inputTrack]
            if (outputTrack == null || size == 0) {
                if (!plan.extractor.advance()) break
                continue
            }

            val isVideo = inputTrack in plan.videoTracks
            val isSync = (plan.extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0

            // 첫 키프레임 이전의 영상 샘플은 혼자서는 디코딩되지 않는다. 버린다.
            if (isVideo) {
                if (!seenKeyFrame && !isSync) {
                    if (!plan.extractor.advance()) break
                    continue
                }
                seenKeyFrame = true
            }

            val rawTime = plan.extractor.sampleTime
            val timeline = timelines.getValue(outputTrack)

            if (!isVideo && inputTrack in plan.adtsAudioTracks) {
                if (size > scratch.size) scratch = ByteArray(size)
                buffer.position(0)
                buffer.limit(size)
                buffer.get(scratch, 0, size)

                val adtsFrames = AdtsAacUtil.extractRawFrames(scratch, size)
                if (!adtsFrames.isNullOrEmpty()) {
                    val basePts = timeline.adjust(rawTime, isSync = true)
                    if (basePts != null) {
                        var audioBuf = audioOutBuffer
                        adtsFrames.forEachIndexed { idx, frame ->
                            if (frame.length <= 0) return@forEachIndexed
                            if (frame.length > audioBuf.capacity()) {
                                audioBuf = ByteBuffer.allocate(frame.length)
                            }
                            audioBuf.clear()
                            audioBuf.put(scratch, frame.offset, frame.length)
                            audioBuf.flip()

                            val targetPts = basePts +
                                (idx.toLong() * 1_024_000_000L) / frame.header.sampleRate
                            val pts = if (idx == 0) basePts else timeline.advanceSubFrame(targetPts)

                            info.offset = 0
                            info.size = frame.length
                            info.presentationTimeUs = pts
                            info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME

                            muxer.writeSampleData(outputTrack, audioBuf, info)
                            audioSamples++
                        }
                    }
                    if (!plan.extractor.advance()) break
                    continue
                }
            }

            val pts = timeline.adjust(rawTime, isSync = if (isVideo) isSync else true)
            if (pts != null) {
                buffer.position(0)
                buffer.limit(size)
                info.offset = 0
                info.size = size
                info.presentationTimeUs = pts
                info.flags = if (!isVideo || isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

                muxer.writeSampleData(outputTrack, buffer, info)
                if (isVideo) videoSamples++ else audioSamples++
            }

            if (!plan.extractor.advance()) break
        }

        val totalDiscontinuities = timelines.values.sumOf { it.discontinuityCount }
        return CopyStats(videoSamples, audioSamples, totalDiscontinuities)
    }
}
