package com.aiutil.videodownloader.ai

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import com.aiutil.videodownloader.App
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.data.DownloadStore
import com.aiutil.videodownloader.download.InlineSubtitleRegistry
import com.aiutil.videodownloader.download.M3u8Parser
import com.aiutil.videodownloader.download.MediaStoreSaver
import com.aiutil.videodownloader.model.DownloadItem
import com.aiutil.videodownloader.model.TranslateStatus
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 다운로드 중(HLS 분리 오디오 선행) 또는 완료 직후 무료 온디바이스 AI(Silero VAD + SenseVoice + ML Kit)로
 * 일본어·중국어·영어 영상을 자동 전사/번역해 동반 `.ko.srt` 파일을 생성한다.
 * 한국어 및 기타 언어 영상은 조기 감지 후 스킵한다.
 */
class DownloadTranslateManager(
    private val appContext: Context,
    private val store: DownloadStore,
) {
    private data class TranslateRequest(
        val downloadId: String,
        val fileName: String,
        val outputUri: String?,
        val subtitleUrl: String?,
        val headers: Map<String, String>,
        val forceAi: Boolean = false,
    )

    private data class EarlyAudioOutcome(
        val cues: List<SubtitleCue>,
        val skippedReason: String? = null,
    )

    data class ActiveTaskInfo(
        val downloadId: String,
        val title: String,
        val message: String,
        val progress: Float,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<TranslateRequest>(Channel.UNLIMITED)
    private val translator = HybridTextTranslator()
    private val earlyAudioJobs = ConcurrentHashMap<String, Deferred<EarlyAudioOutcome>>()
    private val canceledIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var activeTaskDownloadId: String? = null

    @Volatile
    private var activeTaskJob: Job? = null

    private val _activeTask = MutableStateFlow<ActiveTaskInfo?>(null)
    val activeTask: StateFlow<ActiveTaskInfo?> = _activeTask.asStateFlow()

    @Volatile
    private var workerStarted = false

    fun startEarlyForAudio(
        downloadId: String,
        audioFile: File,
        title: String,
    ) {
        if (!App.settings.autoPreTranslate.value) return
        if (!audioFile.exists() || audioFile.length() < 4_096L) return
        if (earlyAudioJobs.containsKey(downloadId)) return

        // 영상 다운로드가 진행되는 동안 오디오 전용 복사본을 만들어 동시에 전사·번역
        val workCopy = File(appContext.cacheDir, "downloads/${downloadId}_ai_early.audio")
        runCatching {
            audioFile.copyTo(workCopy, overwrite = true)
        }.onFailure { return }

        DebugLog.log("AI자막", "다운로드와 동시 AI 번역 시작 · $title")
        val deferred = scope.async {
            try {
                store.update(downloadId) {
                    it.copy(
                        translateStatus = TranslateStatus.RUNNING,
                        translateProgress = 0.02f,
                        translateMessage = "영상 다운로드와 함께 AI 자막 생성 중…",
                    )
                }
                val result = runOnDeviceAudioPipeline(
                    downloadId = downloadId,
                    title = title,
                    filePath = workCopy.absolutePath,
                    uriString = "",
                    onIntermediateSave = null,
                )
                result
            } finally {
                workCopy.delete()
            }
        }
        earlyAudioJobs[downloadId] = deferred
    }

    fun cancelFor(downloadId: String) {
        canceledIds.add(downloadId)
        earlyAudioJobs.remove(downloadId)?.cancel()
        if (activeTaskDownloadId == downloadId) {
            activeTaskJob?.cancel()
        }
    }

    fun enqueueOrFinalize(item: DownloadItem, force: Boolean = false) {
        val hasSubtitleUrl = !item.subtitleUrl.isNullOrBlank()
        if (!force && !hasSubtitleUrl && !App.settings.autoPreTranslate.value) return
        if (!item.outputUri.isNullOrBlank() && !MediaStoreSaver.exists(appContext, item.outputUri)) {
            cancelFor(item.id)
            store.remove(item.id)
            return
        }
        canceledIds.remove(item.id)
        ensureWorkerStarted()
        store.update(item.id) {
            if (it.translateStatus == TranslateStatus.NONE || force) {
                it.copy(
                    translateStatus = TranslateStatus.QUEUED,
                    translateProgress = 0f,
                    translateMessage = if (hasSubtitleUrl) "웹 자막 저장 대기 중…" else "AI 자막 대기 중…",
                )
            } else it
        }
        queue.trySend(
            TranslateRequest(
                downloadId = item.id,
                fileName = item.fileName,
                outputUri = item.outputUri,
                subtitleUrl = item.subtitleUrl,
                headers = item.headers,
                forceAi = force,
            )
        )
    }

    private fun ensureWorkerStarted() {
        if (workerStarted) return
        synchronized(this) {
            if (workerStarted) return
            workerStarted = true
        }
        scope.launch {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            for (req in queue) {
                if (isCanceledOrRemoved(req.downloadId, req.outputUri)) {
                    earlyAudioJobs.remove(req.downloadId)?.cancel()
                    continue
                }
                val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader:AiSubtitle")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire(2 * 60 * 60 * 1000L) }
                }
                try {
                    activeTaskDownloadId = req.downloadId
                    val job = launch {
                        try {
                            processRequest(req)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            if (!isCanceledOrRemoved(req.downloadId, req.outputUri)) {
                                Log.w(TAG, "AI 자막 생성 실패: ${req.fileName}", t)
                                DebugLog.log("AI자막", "실패 · ${req.fileName} · ${t.message}")
                                store.update(req.downloadId) {
                                    it.copy(
                                        translateStatus = TranslateStatus.FAILED,
                                        translateProgress = 0f,
                                        translateMessage = "자막 생성 실패: ${t.message ?: "오류"}",
                                    )
                                }
                            }
                        }
                    }
                    activeTaskJob = job
                    job.join()
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                } finally {
                    activeTaskJob = null
                    activeTaskDownloadId = null
                    runCatching {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    }
                    _activeTask.value = null
                }
            }
        }
    }

    private fun isCanceledOrRemoved(downloadId: String, outputUri: String?): Boolean {
        if (downloadId in canceledIds) return true
        if (store.get(downloadId) == null) return true
        if (!outputUri.isNullOrBlank() && !MediaStoreSaver.exists(appContext, outputUri)) {
            canceledIds.add(downloadId)
            store.remove(downloadId)
            return true
        }
        return false
    }

    private suspend fun processRequest(req: TranslateRequest) {
        if (isCanceledOrRemoved(req.downloadId, req.outputUri)) {
            earlyAudioJobs.remove(req.downloadId)?.cancel()
            return
        }
        val early = earlyAudioJobs.remove(req.downloadId)
        if (early != null) {
            _activeTask.value = ActiveTaskInfo(req.downloadId, req.fileName, "동시 번역 마무리 중…", 0.9f)
            val outcome = early.await()
            if (isCanceledOrRemoved(req.downloadId, req.outputUri)) return
            if (outcome.skippedReason != null) {
                markSkipped(req.downloadId, req.fileName, outcome.skippedReason)
                return
            }
            if (outcome.cues.isEmpty()) {
                markSkipped(req.downloadId, req.fileName, "인식된 일·중·영 대사 없음")
                return
            }
            val srt = SubtitleUtil.toSrt(outcome.cues, useTranslated = true)
            val savedUri = MediaStoreSaver.saveOrUpdateSubtitle(
                context = appContext,
                existingUri = null,
                baseVideoFileName = req.fileName,
                targetLang = "ko",
                srtContent = srt,
            )
            saveSubtitleUri(req.downloadId, savedUri)
            markCompleted(req.downloadId, req.fileName, outcome.cues.size)
            return
        }

        // 1순위: 웹 플레이어/HLS 원본 자막이 있으면 1초 만에 바로 저장(한국어면 그대로, 외국어면 번역)
        if (!req.subtitleUrl.isNullOrBlank()) {
            val handled = runCatching {
                processSubtitleUrl(req)
            }.getOrDefault(false)
            if (handled) return
        }

        // 자동 AI 자막이 꺼져 있고 사용자가 수동 요청하지 않았으면 음성인식 파이프라인으로 넘어가지 않는다.
        if (!req.forceAi && !App.settings.autoPreTranslate.value) {
            store.update(req.downloadId) {
                it.copy(
                    translateStatus = TranslateStatus.NONE,
                    translateProgress = 0f,
                    translateMessage = null,
                )
            }
            return
        }

        // 2순위: 완전 무료 온디바이스 (Silero VAD + SenseVoice + ML Kit)
        var savedSubtitleUri: Uri? = null
        val outcome = runOnDeviceAudioPipeline(
            downloadId = req.downloadId,
            title = req.fileName,
            filePath = "",
            uriString = req.outputUri.orEmpty(),
            onIntermediateSave = { cues ->
                if (isCanceledOrRemoved(req.downloadId, req.outputUri)) return@runOnDeviceAudioPipeline
                val srt = SubtitleUtil.toSrt(cues, useTranslated = true)
                if (srt.isNotBlank()) {
                    val updatedUri = MediaStoreSaver.saveOrUpdateSubtitle(
                        context = appContext,
                        existingUri = savedSubtitleUri,
                        baseVideoFileName = req.fileName,
                        targetLang = "ko",
                        srtContent = srt,
                    )
                    if (updatedUri != null && updatedUri != savedSubtitleUri) {
                        savedSubtitleUri = updatedUri
                        saveSubtitleUri(req.downloadId, updatedUri)
                    }
                }
            },
        )

        if (isCanceledOrRemoved(req.downloadId, req.outputUri)) return
        if (outcome.skippedReason != null) {
            markSkipped(req.downloadId, req.fileName, outcome.skippedReason)
            return
        }
        if (outcome.cues.isEmpty()) {
            markSkipped(req.downloadId, req.fileName, "인식된 일·중·영 대사 없음")
            return
        }

        val finalSrt = SubtitleUtil.toSrt(outcome.cues, useTranslated = true)
        val finalUri = MediaStoreSaver.saveOrUpdateSubtitle(
            context = appContext,
            existingUri = savedSubtitleUri,
            baseVideoFileName = req.fileName,
            targetLang = "ko",
            srtContent = finalSrt,
        )
        saveSubtitleUri(req.downloadId, finalUri)
        markCompleted(req.downloadId, req.fileName, outcome.cues.size)
    }

    private suspend fun processSubtitleUrl(req: TranslateRequest): Boolean {
        val url = req.subtitleUrl ?: return false
        updateProgress(req.downloadId, req.fileName, TranslateStatus.RUNNING, 0.2f, "웹 원본 자막 확인 중…")

        // 먼저 브라우저에서 이미 확보해 둔 본문(InlineSubtitleRegistry)을 확인하고, 없으면 네트워크로 받는다.
        val rawText = InlineSubtitleRegistry.getSrtText(url)
            ?: withContext(Dispatchers.IO) {
                if (InlineSubtitleRegistry.isInlineUrl(url)) return@withContext ""
                val body = fetchText(url, req.headers) ?: return@withContext ""
                if (body.contains("#EXTM3U")) {
                    val media = M3u8Parser.parseMedia(body, url)
                    val sb = StringBuilder()
                    for (seg in media.segments) {
                        fetchText(seg.url, req.headers)?.let { part ->
                            sb.append(part).append('\n')
                        }
                    }
                    sb.toString()
                } else {
                    body
                }
            }
        if (rawText.isBlank()) return false

        val cues = SubtitleUtil.parseAny(rawText)
        if (cues.isEmpty()) return false
        if (isCanceledOrRemoved(req.downloadId, req.outputUri)) return true

        // 이미 한국어 자막이면 AI 번역 없이 원본 그대로 .ko.srt로 즉시 저장한다.
        if (SubtitleUtil.looksLikeKorean(cues)) {
            val srt = SubtitleUtil.toSrt(cues, useTranslated = false)
            val savedUri = MediaStoreSaver.saveOrUpdateSubtitle(
                context = appContext,
                existingUri = null,
                baseVideoFileName = req.fileName,
                targetLang = "ko",
                srtContent = srt,
            )
            saveSubtitleUri(req.downloadId, savedUri)
            markCompletedWithMessage(req.downloadId, req.fileName, "웹 한국어 자막 저장 완료 (${cues.size}줄)")
            return true
        }

        val sample = cues.take(8).joinToString(" ") { it.originalText }
        val lang = translator.detectSourceLanguage(sample)
        if (lang == "ko") {
            val srt = SubtitleUtil.toSrt(cues, useTranslated = false)
            val savedUri = MediaStoreSaver.saveOrUpdateSubtitle(
                context = appContext,
                existingUri = null,
                baseVideoFileName = req.fileName,
                targetLang = "ko",
                srtContent = srt,
            )
            saveSubtitleUri(req.downloadId, savedUri)
            markCompletedWithMessage(req.downloadId, req.fileName, "웹 한국어 자막 저장 완료 (${cues.size}줄)")
            return true
        }

        val shouldTranslate = (req.forceAi || App.settings.autoPreTranslate.value) &&
            LanguageFilter.isAllowedSourceLanguage(lang)

        if (!shouldTranslate) {
            // 번역 대상 외 언어라도 웹 원본 자막은 그대로 함께 저장해 둔다.
            val srt = SubtitleUtil.toSrt(cues, useTranslated = false)
            val suffix = lang.takeIf { it.isNotBlank() && it != "und" } ?: "orig"
            val savedUri = MediaStoreSaver.saveOrUpdateSubtitle(
                context = appContext,
                existingUri = null,
                baseVideoFileName = req.fileName,
                targetLang = suffix,
                srtContent = srt,
            )
            saveSubtitleUri(req.downloadId, savedUri)
            markCompletedWithMessage(req.downloadId, req.fileName, "웹 원본 자막 저장 완료 (${cues.size}줄)")
            return true
        }

        updateProgress(req.downloadId, req.fileName, TranslateStatus.RUNNING, 0.5f, "웹 자막(${cues.size}줄) 번역 중…")
        val geminiKey = App.settings.geminiApiKey.value
        val translatedTexts = translator.translateBatch(
            inputs = cues.map { HybridTextTranslator.LineInput(it.originalText, lang) },
            geminiApiKey = geminiKey,
        )
        if (isCanceledOrRemoved(req.downloadId, req.outputUri)) return true
        val merged = cues.mapIndexed { idx, cue ->
            cue.copy(translatedText = translatedTexts.getOrNull(idx)?.ifBlank { cue.originalText } ?: cue.originalText)
        }
        val srt = SubtitleUtil.toSrt(merged, useTranslated = true)
        val savedUri = MediaStoreSaver.saveOrUpdateSubtitle(
            context = appContext,
            existingUri = null,
            baseVideoFileName = req.fileName,
            targetLang = "ko",
            srtContent = srt,
        )
        saveSubtitleUri(req.downloadId, savedUri)
        markCompletedWithMessage(req.downloadId, req.fileName, "웹 자막 한국어 번역 완료 (${merged.size}줄)")
        return true
    }

    private fun markCompletedWithMessage(downloadId: String, fileName: String, message: String) {
        DebugLog.log("AI자막", "$fileName · $message")
        store.update(downloadId) {
            it.copy(
                translateStatus = TranslateStatus.COMPLETED,
                translateProgress = 1f,
                translateMessage = message,
            )
        }
    }

    private fun saveSubtitleUri(downloadId: String, uri: Uri?) {
        if (uri == null) return
        store.update(downloadId, immediate = false) {
            it.copy(subtitleOutputUri = uri.toString())
        }
    }

    private suspend fun runOnDeviceAudioPipeline(
        downloadId: String,
        title: String,
        filePath: String,
        uriString: String,
        onIntermediateSave: (suspend (List<SubtitleCue>) -> Unit)?,
    ): EarlyAudioOutcome {
        updateProgress(downloadId, title, TranslateStatus.PREPARING_MODEL, 0.05f, "AI 모델 확인 중…")
        val paths = OnDeviceModelManager.ensureModelsReady(appContext)

        val vadConfig = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = paths.vadPath,
                threshold = 0.25f,
                minSilenceDuration = 0.55f,
                minSpeechDuration = 0.15f,
                windowSize = StreamingAudioDecoder.VAD_WINDOW_SAMPLES,
                maxSpeechDuration = 15.0f,
            ),
            sampleRate = StreamingAudioDecoder.TARGET_SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )

        val fixedLang = LanguageFilter.normalizeLangCode(App.settings.sourceLangCode.value)
            .takeIf { it in LanguageFilter.ALLOWED_SOURCE_LANGS }
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = StreamingAudioDecoder.TARGET_SAMPLE_RATE,
                featureDim = 80,
            ),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = paths.senseVoiceModelPath,
                    language = fixedLang ?: "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = paths.tokensPath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )

        val vad = Vad(assetManager = null, config = vadConfig)
        val recognizer = OfflineRecognizer(assetManager = null, config = recognizerConfig)

        val pendingSegments = ArrayList<RawSpeechSegment>()
        val collectedCues = ArrayList<SubtitleCue>()
        val detectedLangSamples = ArrayList<String>()
        val langCounts = HashMap<String, Int>()
        var dominantLang = fixedLang ?: ""
        var languageConfirmed = fixedLang != null
        var skippedEarly = false
        var lastSaveTimeMs = System.currentTimeMillis()
        var lastSavedCount = 0
        val geminiKey = App.settings.geminiApiKey.value

        suspend fun flushPendingBatch() {
            if (pendingSegments.isEmpty()) return
            val batch = pendingSegments.toList()
            pendingSegments.clear()

            val translated = translator.translateBatch(
                inputs = batch.map { HybridTextTranslator.LineInput(it.text, it.lang) },
                geminiApiKey = geminiKey,
            )
            batch.forEachIndexed { idx, seg ->
                val tr = translated.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: seg.text
                collectedCues.add(
                    SubtitleCue(
                        index = collectedCues.size + 1,
                        startMs = seg.startMs,
                        endMs = seg.endMs,
                        originalText = seg.text,
                        translatedText = tr,
                    )
                )
            }

            val now = System.currentTimeMillis()
            if (onIntermediateSave != null &&
                (collectedCues.size - lastSavedCount >= 10 || now - lastSaveTimeMs >= 20_000L)
            ) {
                lastSavedCount = collectedCues.size
                lastSaveTimeMs = now
                onIntermediateSave(collectedCues.toList())
            }
        }

        fun handleVadSegments() {
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                if (seg.samples.size < 1600) continue

                val prepared = preprocessForSenseVoice(seg.samples)
                val stream = recognizer.createStream()
                val res = try {
                    stream.acceptWaveform(prepared, StreamingAudioDecoder.TARGET_SAMPLE_RATE)
                    recognizer.decode(stream)
                    recognizer.getResult(stream)
                } finally {
                    stream.release()
                }

                val cleanText = LanguageFilter.stripSenseVoiceTags(res.text)
                if (cleanText.isBlank()) continue

                val rawLang = fixedLang ?: LanguageFilter.parseSenseVoiceLang(res.lang, res.text)
                val substantiveLen = cleanText.count { !it.isWhitespace() }
                if (fixedLang == null && rawLang.isNotEmpty() && substantiveLen >= 4) {
                    detectedLangSamples.add(rawLang)
                    if (LanguageFilter.isAllowedSourceLanguage(rawLang)) {
                        val nextCount = (langCounts[rawLang] ?: 0) + 1
                        langCounts[rawLang] = nextCount
                        if (dominantLang.isEmpty() || nextCount >= (langCounts[dominantLang] ?: 0)) {
                            dominantLang = rawLang
                        }
                    }
                }

                if (!languageConfirmed) {
                    if (LanguageFilter.shouldSkipVideoEarly(detectedLangSamples, minSamples = 8)) {
                        skippedEarly = true
                        return
                    }
                    if (LanguageFilter.isAllowedSourceLanguage(rawLang) && substantiveLen >= 4) {
                        languageConfirmed = true
                    }
                }

                val finalLang = when {
                    fixedLang != null -> fixedLang
                    LanguageFilter.isAllowedSourceLanguage(rawLang) -> rawLang
                    languageConfirmed && LanguageFilter.inferLangFromUnicode(cleanText) != "ko" ->
                        dominantLang.takeIf { it.isNotEmpty() } ?: continue
                    else -> continue
                }

                val startMs = (seg.start * 1000L) / StreamingAudioDecoder.TARGET_SAMPLE_RATE
                val durMs = (seg.samples.size * 1000L) / StreamingAudioDecoder.TARGET_SAMPLE_RATE
                pendingSegments.add(
                    RawSpeechSegment(
                        startMs = startMs,
                        endMs = startMs + durMs.coerceAtLeast(500L),
                        text = cleanText,
                        lang = finalLang,
                    )
                )
            }
        }

        try {
            updateProgress(downloadId, title, TranslateStatus.RUNNING, 0.08f, "음성 인식 · 번역 중…")
            var vadBufPos = 0
            val vadWindow = FloatArray(StreamingAudioDecoder.VAD_WINDOW_SAMPLES)

            StreamingAudioDecoder.decodeTo16kMonoFloatStream(
                context = appContext,
                filePath = filePath,
                uriString = uriString,
                onChunk = { chunk ->
                    if (skippedEarly) throw EarlySkipSignal()
                    var off = 0
                    while (off < chunk.size) {
                        val copyLen = minOf(vadWindow.size - vadBufPos, chunk.size - off)
                        System.arraycopy(chunk, off, vadWindow, vadBufPos, copyLen)
                        vadBufPos += copyLen
                        off += copyLen
                        if (vadBufPos == vadWindow.size) {
                            vad.acceptWaveform(vadWindow)
                            vadBufPos = 0
                            handleVadSegments()
                            if (skippedEarly) throw EarlySkipSignal()
                            if (pendingSegments.size >= 12) {
                                flushPendingBatch()
                            }
                        }
                    }
                },
                onProgress = { decodeProgress ->
                    val scaled = (0.08f + decodeProgress * 0.88f).coerceIn(0.08f, 0.96f)
                    updateProgress(
                        downloadId,
                        title,
                        TranslateStatus.RUNNING,
                        scaled,
                        "AI 자막 생성 중 ${(scaled * 100).toInt()}% (${collectedCues.size}줄)",
                    )
                },
            )

            vad.flush()
            handleVadSegments()
            if (skippedEarly) {
                return EarlyAudioOutcome(emptyList(), "한국어/미지원 언어 영상으로 판단되어 스킵됨")
            }
            flushPendingBatch()

            val sorted = collectedCues.sortedBy { it.startMs }
                .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
            return EarlyAudioOutcome(sorted, null)
        } catch (_: EarlySkipSignal) {
            return EarlyAudioOutcome(emptyList(), "한국어/미지원 언어 영상으로 판단되어 스킵됨")
        } finally {
            runCatching { vad.release() }
            runCatching { recognizer.release() }
        }
    }

    private fun updateProgress(
        downloadId: String,
        title: String,
        status: TranslateStatus,
        progress: Float,
        message: String,
    ) {
        _activeTask.value = ActiveTaskInfo(downloadId, title, message, progress)
        store.update(downloadId, immediate = false) {
            it.copy(
                translateStatus = status,
                translateProgress = progress,
                translateMessage = message,
            )
        }
    }

    private fun markCompleted(downloadId: String, title: String, lineCount: Int) {
        val msg = "한국어 자막 완료 (${lineCount}줄)"
        DebugLog.log("AI자막", "$title · $msg")
        store.update(downloadId) {
            it.copy(
                translateStatus = TranslateStatus.COMPLETED,
                translateProgress = 1f,
                translateMessage = msg,
            )
        }
    }

    private fun markSkipped(downloadId: String, title: String, reason: String) {
        DebugLog.log("AI자막", "스킵 · $title · $reason")
        store.update(downloadId) {
            it.copy(
                translateStatus = TranslateStatus.SKIPPED,
                translateProgress = 1f,
                translateMessage = reason,
            )
        }
    }

    private fun preprocessForSenseVoice(samples: FloatArray): FloatArray {
        var peak = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        val gain = if (peak in 0.01f..0.35f) (0.70f / peak).coerceAtMost(4.0f) else 1.0f
        val pad = 2560 // 160ms @ 16kHz
        val padded = FloatArray(pad * 2 + samples.size)
        if (gain == 1.0f) {
            System.arraycopy(samples, 0, padded, pad, samples.size)
        } else {
            for (i in samples.indices) {
                padded[pad + i] = (samples[i] * gain).coerceIn(-0.95f, 0.95f)
            }
        }
        return padded
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? = runCatching {
        Http.client.newCall(Http.requestBuilder(url, headers).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }.getOrNull()

    private data class RawSpeechSegment(
        val startMs: Long,
        val endMs: Long,
        val text: String,
        val lang: String,
    )

    private class EarlySkipSignal : Exception()

    companion object {
        private const val TAG = "DownloadTranslateMgr"
    }
}
