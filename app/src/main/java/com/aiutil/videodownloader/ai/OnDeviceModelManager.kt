package com.aiutil.videodownloader.ai

import android.content.Context
import android.os.Environment
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 온디바이스 음성인식(Silero VAD + SenseVoice int8) 모델의 다운로드·검증·공유 캐시를 관리한다.
 * 공용 폴더(`Movies/꺼벙이 다운로더/.ai_models`) 접근 가능 시 두 앱이 모델 1벌을 공유하고,
 * 스코프드 스토리지 제약 시 앱 내부 `filesDir/ai_models`로 자동 폴백한다.
 */
object OnDeviceModelManager {

    private const val VAD_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
    private const val SENSE_VOICE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2"

    private const val VAD_FILE = "silero_vad.onnx"
    private const val MODEL_FILE = "model.int8.onnx"
    private const val TOKENS_FILE = "tokens.txt"

    data class ModelPaths(
        val vadPath: String,
        val senseVoiceModelPath: String,
        val tokensPath: String,
        val totalSizeBytes: Long,
    )

    sealed interface ModelState {
        data object NotInstalled : ModelState
        data class Downloading(val phase: String, val progress: Float) : ModelState
        data class Ready(val paths: ModelPaths) : ModelState
        data class Error(val message: String) : ModelState
    }

    private val _state = MutableStateFlow<ModelState>(ModelState.NotInstalled)
    val state: StateFlow<ModelState> = _state.asStateFlow()

    private val mutex = Mutex()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun refreshState(context: Context) {
        val existing = findInstalledPaths(context)
        _state.value = if (existing != null) ModelState.Ready(existing) else ModelState.NotInstalled
    }

    fun isInstalled(context: Context): Boolean = findInstalledPaths(context) != null

    fun findInstalledPaths(context: Context): ModelPaths? {
        for (dir in candidateDirs(context)) {
            val vad = File(dir, VAD_FILE)
            val model = File(dir, MODEL_FILE)
            val tokens = File(dir, TOKENS_FILE)
            if (vad.canRead() && vad.length() > 100_000L &&
                model.canRead() && model.length() > 50_000_000L &&
                tokens.canRead() && tokens.length() > 1_000L
            ) {
                return ModelPaths(
                    vadPath = vad.absolutePath,
                    senseVoiceModelPath = model.absolutePath,
                    tokensPath = tokens.absolutePath,
                    totalSizeBytes = vad.length() + model.length() + tokens.length(),
                )
            }
        }
        return null
    }

    suspend fun ensureModelsReady(context: Context): ModelPaths = mutex.withLock {
        findInstalledPaths(context)?.let { ready ->
            _state.value = ModelState.Ready(ready)
            return@withLock ready
        }

        withContext(Dispatchers.IO) {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoDownloader:ModelDownload")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(30 * 60 * 1000L) }
            }
            try {
                val targetDir = resolveWritableDir(context)
                _state.value = ModelState.Downloading("음성 감지기(Silero VAD) 받는 중…", 0.02f)

                val vadFile = File(targetDir, VAD_FILE)
                if (!vadFile.exists() || vadFile.length() < 100_000L) {
                    downloadToFileWithRetry(VAD_URL, vadFile) { frac ->
                        _state.value = ModelState.Downloading(
                            "음성 감지기(Silero VAD) 받는 중…",
                            (frac * 0.08f).coerceIn(0.01f, 0.08f),
                        )
                    }
                }

                val modelFile = File(targetDir, MODEL_FILE)
                val tokensFile = File(targetDir, TOKENS_FILE)
                if (!modelFile.exists() || modelFile.length() < 50_000_000L ||
                    !tokensFile.exists() || tokensFile.length() < 1_000L
                ) {
                    val archiveFile = File(context.cacheDir, "sense_voice_int8.tar.bz2")
                    try {
                        _state.value = ModelState.Downloading("오프라인 음성인식 모델 받는 중 (~158MB)…", 0.08f)
                        downloadToFileWithRetry(SENSE_VOICE_URL, archiveFile) { frac ->
                            val overall = 0.08f + frac * 0.77f
                            _state.value = ModelState.Downloading(
                                "오프라인 음성인식 모델 받는 중 (${(frac * 100).toInt()}%)…",
                                overall.coerceIn(0.08f, 0.85f),
                            )
                        }

                        _state.value = ModelState.Downloading("모델 압축 해제 중…", 0.88f)
                        extractSenseVoiceArchive(archiveFile, targetDir)
                    } finally {
                        archiveFile.delete()
                    }
                }

                val ready = findInstalledPaths(context)
                    ?: throw IOException("모델 파일 검증에 실패했습니다.")
                _state.value = ModelState.Ready(ready)
                ready
            } catch (t: Throwable) {
                _state.value = ModelState.Error(t.message ?: "모델 다운로드 실패")
                throw t
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
            }
        }
    }

    suspend fun deleteModels(context: Context) = mutex.withLock {
        withContext(Dispatchers.IO) {
            candidateDirs(context).forEach { dir ->
                runCatching {
                    File(dir, VAD_FILE).delete()
                    File(dir, MODEL_FILE).delete()
                    File(dir, TOKENS_FILE).delete()
                }
            }
            _state.value = ModelState.NotInstalled
        }
    }

    private fun candidateDirs(context: Context): List<File> {
        val list = ArrayList<File>(2)
        runCatching {
            @Suppress("DEPRECATION")
            val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            if (movies != null) {
                list.add(File(movies, "꺼벙이 다운로더/.ai_models"))
            }
        }
        list.add(File(context.filesDir, "ai_models"))
        return list
    }

    private fun resolveWritableDir(context: Context): File {
        val internal = File(context.filesDir, "ai_models")
        internal.mkdirs()
        return internal
    }

    private fun downloadToFileWithRetry(url: String, target: File, onProgress: (Float) -> Unit) {
        var lastError: Throwable? = null
        val delays = longArrayOf(1_500L, 3_000L)
        for (attempt in 0..2) {
            try {
                downloadToFileResumable(url, target, onProgress)
                return
            } catch (t: Throwable) {
                lastError = t
                if (attempt < delays.size) {
                    runCatching { Thread.sleep(delays[attempt]) }
                }
            }
        }
        throw lastError ?: IOException("모델 다운로드 실패")
    }

    private fun downloadToFileResumable(url: String, target: File, onProgress: (Float) -> Unit) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val existingBytes = if (tmp.exists()) tmp.length() else 0L

        val reqBuilder = Request.Builder().url(url).get()
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
            val isPartial = resp.code == 206 && existingBytes > 0L
            if (!resp.isSuccessful && resp.code != 206) {
                if (resp.code == 416) tmp.delete()
                throw IOException("모델 다운로드 실패 (${resp.code})")
            }
            val body = resp.body ?: throw IOException("응답 본문이 비어 있습니다")
            val contentLen = body.contentLength()
            val total = if (isPartial && contentLen > 0L) existingBytes + contentLen else contentLen
            var copied = if (isPartial) existingBytes else 0L
            val buf = ByteArray(64 * 1024)

            if (!isPartial && tmp.exists()) {
                tmp.delete()
            }

            body.byteStream().use { input ->
                FileOutputStream(tmp, isPartial).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        copied += n
                        if (total > 0L) {
                            onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                    output.flush()
                }
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun extractSenseVoiceArchive(archiveFile: File, targetDir: File) {
        val tmpModel = File(targetDir, "$MODEL_FILE.tmp")
        val tmpTokens = File(targetDir, "$TOKENS_FILE.tmp")
        tmpModel.delete()
        tmpTokens.delete()

        var foundModel = false
        var foundTokens = false

        BufferedInputStream(archiveFile.inputStream(), 64 * 1024).use { fis ->
            BZip2CompressorInputStream(fis).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val name = entry.name.substringAfterLast('/')
                            when (name) {
                                MODEL_FILE -> {
                                    copyStreamExact(tar, tmpModel)
                                    foundModel = true
                                }
                                TOKENS_FILE -> {
                                    copyStreamExact(tar, tmpTokens)
                                    foundTokens = true
                                }
                            }
                        }
                        if (foundModel && foundTokens) break
                        entry = tar.nextEntry
                    }
                }
            }
        }

        if (!foundModel || !foundTokens) {
            tmpModel.delete()
            tmpTokens.delete()
            throw IOException("압축 파일에서 모델 또는 토큰 파일을 찾지 못했습니다.")
        }

        val finalModel = File(targetDir, MODEL_FILE)
        val finalTokens = File(targetDir, TOKENS_FILE)
        finalModel.delete()
        finalTokens.delete()
        if (!tmpModel.renameTo(finalModel)) {
            tmpModel.copyTo(finalModel, overwrite = true)
            tmpModel.delete()
        }
        if (!tmpTokens.renameTo(finalTokens)) {
            tmpTokens.copyTo(finalTokens, overwrite = true)
            tmpTokens.delete()
        }
    }

    private fun copyStreamExact(input: InputStream, target: File) {
        val buf = ByteArray(64 * 1024)
        FileOutputStream(target).use { out ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }
}
