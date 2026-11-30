package com.aiutil.videodownloader.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.aiutil.videodownloader.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

@Serializable
data class RemoteVersionInfo(
    val versionCode: Int,
    val versionName: String,
    val buildId: String = "",
    val publishedAt: String = "",
    val apkSizeBytes: Long = 0L,
    val releaseNotes: String = "",
    val apkUrl: String,
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val checkedAtMillis: Long, val remoteVersion: RemoteVersionInfo?) : UpdateUiState
    data class UpdateAvailable(val info: RemoteVersionInfo) : UpdateUiState
    data class Downloading(
        val info: RemoteVersionInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateUiState {
        val progressFraction: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class NeedsInstallPermission(
        val info: RemoteVersionInfo,
        val downloadedApkPath: String,
    ) : UpdateUiState
    data class ReadyToInstall(
        val info: RemoteVersionInfo,
        val downloadedApkPath: String,
    ) : UpdateUiState
    data class Error(val message: String) : UpdateUiState
}

/**
 * GitHub latest 릴리스의 version.json을 조회하고,
 * 앱 내부에서 최신 APK를 직접 내려받아 시스템 설치 화면을 실행하는 원터치 인앱 업데이터.
 */
class AppUpdater(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private var activeJob: Job? = null

    fun checkForUpdate(silentIfUpToDate: Boolean = false) {
        if (_state.value is UpdateUiState.Downloading) return
        activeJob?.cancel()
        activeJob = scope.launch {
            if (!silentIfUpToDate) {
                _state.value = UpdateUiState.Checking
            }
            val result = withContext(Dispatchers.IO) { fetchLatestVersionInfo() }
            result.fold(
                onSuccess = { remote ->
                    if (isNewerThanInstalled(remote)) {
                        _state.value = UpdateUiState.UpdateAvailable(remote)
                    } else {
                        _state.value = if (silentIfUpToDate) {
                            UpdateUiState.Idle
                        } else {
                            UpdateUiState.UpToDate(System.currentTimeMillis(), remote)
                        }
                    }
                },
                onFailure = { err ->
                    if (!silentIfUpToDate) {
                        _state.value = UpdateUiState.Error(
                            err.message ?: "최신 업데이트 정보를 불러오지 못했습니다.",
                        )
                    }
                },
            )
        }
    }

    fun startDownloadAndInstall(info: RemoteVersionInfo) {
        if (_state.value is UpdateUiState.Downloading) return
        activeJob?.cancel()
        activeJob = scope.launch {
            _state.value = UpdateUiState.Downloading(
                info = info,
                downloadedBytes = 0L,
                totalBytes = info.apkSizeBytes,
            )

            val downloadResult = withContext(Dispatchers.IO) {
                downloadApkToCache(info) { downloaded, total ->
                    _state.value = UpdateUiState.Downloading(
                        info = info,
                        downloadedBytes = downloaded,
                        totalBytes = total,
                    )
                }
            }

            downloadResult.fold(
                onSuccess = { apkFile ->
                    proceedToInstall(info, apkFile)
                },
                onFailure = { err ->
                    _state.value = UpdateUiState.Error(
                        "업데이트 파일 다운로드 실패: ${err.message ?: "네트워크 오류"}",
                    )
                },
            )
        }
    }

    fun resumePendingInstallIfPermitted() {
        val current = _state.value
        if (current is UpdateUiState.NeedsInstallPermission && canInstallPackages(appContext)) {
            val file = File(current.downloadedApkPath)
            if (file.exists()) {
                proceedToInstall(current.info, file)
            }
        }
    }

    fun triggerInstallAgain(info: RemoteVersionInfo, apkPath: String) {
        val file = File(apkPath)
        if (file.exists()) {
            proceedToInstall(info, file)
        } else {
            startDownloadAndInstall(info)
        }
    }

    fun openUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    fun dismissBanner() {
        val cur = _state.value
        if (cur !is UpdateUiState.Downloading) {
            _state.value = UpdateUiState.Idle
        }
    }

    private fun proceedToInstall(info: RemoteVersionInfo, apkFile: File) {
        if (!canInstallPackages(appContext)) {
            _state.value = UpdateUiState.NeedsInstallPermission(
                info = info,
                downloadedApkPath = apkFile.absolutePath,
            )
            openUnknownSourcesSettings(appContext)
            return
        }

        _state.value = UpdateUiState.ReadyToInstall(
            info = info,
            downloadedApkPath = apkFile.absolutePath,
        )

        runCatching {
            val apkUri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(installIntent)
        }.onFailure { err ->
            _state.value = UpdateUiState.Error("설치 화면을 열지 못했습니다: ${err.message}")
        }
    }

    private fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    companion object {
        fun isNewerVersion(
            installedVersionCode: Int,
            installedBuildId: String,
            remote: RemoteVersionInfo,
        ): Boolean {
            if (remote.versionCode > installedVersionCode) return true
            if (
                remote.versionCode == installedVersionCode &&
                remote.buildId.isNotBlank() &&
                installedBuildId != "local" &&
                remote.buildId != installedBuildId
            ) {
                return true
            }
            return false
        }
    }

    private fun isNewerThanInstalled(remote: RemoteVersionInfo): Boolean {
        return isNewerVersion(
            installedVersionCode = BuildConfig.VERSION_CODE,
            installedBuildId = BuildConfig.BUILD_ID,
            remote = remote,
        )
    }

    private fun fetchLatestVersionInfo(): Result<RemoteVersionInfo> = runCatching {
        val repo = BuildConfig.GITHUB_REPO
        val versionJsonUrl =
            "https://github.com/$repo/releases/download/latest/version.json?t=${System.currentTimeMillis()}"

        val directReq = Request.Builder()
            .url(versionJsonUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()

        httpClient.newCall(directReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val bodyStr = resp.body?.string().orEmpty()
                if (bodyStr.isNotBlank()) {
                    return@runCatching json.decodeFromString<RemoteVersionInfo>(bodyStr)
                }
            }
        }

        // 폴백: GitHub Releases API 직접 조회
        val apiUrl = "https://api.github.com/repos/$repo/releases/tags/latest"
        val apiReq = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .build()

        httpClient.newCall(apiReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 404) {
                    throw IllegalStateException("아직 배포된 최신 릴리스가 없습니다.")
                }
                throw IllegalStateException("서버 응답 오류 (HTTP ${resp.code})")
            }
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val title = root["name"]?.jsonPrimitive?.content.orEmpty()
            val body = root["body"]?.jsonPrimitive?.content.orEmpty()
            val publishedAt = root["published_at"]?.jsonPrimitive?.content.orEmpty()
            val assets = root["assets"]?.jsonArray.orEmpty()

            val apkAsset = assets
                .map { it.jsonObject }
                .firstOrNull {
                    it["name"]?.jsonPrimitive?.content?.endsWith(".apk", ignoreCase = true) == true
                } ?: throw IllegalStateException("릴리스에 APK 파일이 없습니다.")

            val downloadUrl = apkAsset["browser_download_url"]?.jsonPrimitive?.content
                ?: throw IllegalStateException("다운로드 URL을 찾을 수 없습니다.")
            val size = apkAsset["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L

            val parsedCode = Regex("""#(\d+)""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: BuildConfig.VERSION_CODE
            val parsedName = Regex("""v(\d+\.\d+\.\d+)""").find(title)?.groupValues?.getOrNull(1)
                ?: BuildConfig.VERSION_NAME

            RemoteVersionInfo(
                versionCode = parsedCode,
                versionName = parsedName,
                publishedAt = publishedAt.take(16).replace('T', ' '),
                apkSizeBytes = size,
                releaseNotes = body,
                apkUrl = downloadUrl,
            )
        }
    }

    private fun downloadApkToCache(
        info: RemoteVersionInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Result<File> = runCatching {
        val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { it.delete() }

        val partFile = File(updatesDir, "VideoDownloader-update.apk.part")
        val finalFile = File(updatesDir, "VideoDownloader-update.apk")

        val request = Request.Builder()
            .url("${info.apkUrl}?t=${System.currentTimeMillis()}")
            .header("Cache-Control", "no-cache")
            .build()

        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("응답 본문이 비어 있습니다.")
            val total = body.contentLength().takeIf { it > 0L } ?: info.apkSizeBytes

            body.byteStream().use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastReportTime = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportTime >= 80L || downloaded == total) {
                            lastReportTime = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
        }

        if (partFile.length() < 100_000L) {
            partFile.delete()
            throw IllegalStateException("내려받은 APK 파일 크기가 비정상적입니다.")
        }

        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        finalFile
    }
}
