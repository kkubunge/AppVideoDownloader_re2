package com.aiutil.videodownloader.download

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.aiutil.videodownloader.core.DebugLog

/**
 * 다운로드가 끝난 영상을 꺼벙이플레이어(VideoPlayer)의 백그라운드 사전 번역 서비스로 전달한다.
 *
 * 플레이어가 설치되어 있지 않거나 백그라운드 제약으로 호출할 수 없으면 조용히 건너뛴다.
 */
object PreTranslateTrigger {

    private const val TAG = "PreTranslateTrigger"
    private const val ACTION_PRE_TRANSLATE = "com.aiutil.videoplayer.action.PRE_TRANSLATE"
    private const val SERVICE_CLASS = "com.aiutil.videoplayer.ai.PreTranslateService"
    private const val EXTRA_VIDEO_URI = "video_uri"
    private const val EXTRA_DISPLAY_PATH = "display_path"
    private const val EXTRA_FILE_NAME = "file_name"

    private val PLAYER_PACKAGES = listOf(
        "com.aiutil.videoplayer.debug",
        "com.aiutil.videoplayer",
    )

    fun enqueue(context: Context, uri: Uri, displayPath: String, fileName: String) {
        val pm = context.packageManager
        val targetPackage = PLAYER_PACKAGES.firstOrNull { pkg ->
            val probe = Intent(ACTION_PRE_TRANSLATE).setComponent(ComponentName(pkg, SERVICE_CLASS))
            pm.resolveService(probe, 0) != null
        }

        if (targetPackage == null) {
            DebugLog.log("번역연동", "꺼벙이플레이어(사전 번역 서비스)가 설치되어 있지 않아 건너뜀")
            return
        }

        val intent = Intent(ACTION_PRE_TRANSLATE).apply {
            component = ComponentName(targetPackage, SERVICE_CLASS)
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(EXTRA_VIDEO_URI, uri.toString())
            putExtra(EXTRA_DISPLAY_PATH, displayPath)
            putExtra(EXTRA_FILE_NAME, fileName)
        }

        runCatching {
            ContextCompat.startForegroundService(context, intent)
            DebugLog.log("번역연동", "사전 번역 요청 전달 · $targetPackage · $fileName")
        }.onFailure { t ->
            Log.w(TAG, "사전 번역 서비스 호출 실패", t)
            DebugLog.log("번역연동", "사전 번역 요청 실패 · ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
