package com.aiutil.videodownloader.browser

import com.aiutil.videodownloader.BuildConfig
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.DohResolver
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.core.SiteAccessManager
import com.aiutil.videodownloader.download.HlsDownloader
import com.aiutil.videodownloader.download.InlineSubtitleRegistry
import com.aiutil.videodownloader.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL

/**
 * 영상이 감지되지 않거나 다운로드 후 재생·음성에 문제가 있을 때, 현재 열린 사이트의
 * DOM(<video>/<iframe>/DRM), 네트워크 스니퍼 판정 이력, HLS 플레이리스트 및 첫 조각 바이트를
 * 한 번에 점검해 [DebugLog]에 남긴다.
 *
 * 사용자는 시트에서 '전체 복사'만 눌러 전달하면 되므로 PC 연결 없이도 정확한 원인을 파악할 수 있다.
 */
object SiteDiagnostics {

    suspend fun run(tab: BrowserTab?): String = withContext(Dispatchers.IO) {
        DebugLog.log("진단", "===== 사이트 진단 시작 (빌드 ${BuildConfig.BUILD_ID}) =====")
        if (tab == null || tab.url.isBlank()) {
            val msg = "열려 있는 웹페이지가 없습니다. 진단할 사이트를 먼저 열어 주세요."
            DebugLog.log("진단", msg)
            return@withContext msg
        }

        DebugLog.log("진단", "주소: ${tab.url}")
        DebugLog.log("진단", "제목: ${tab.title.ifBlank { "(제목 없음)" }}")
        DebugLog.log("진단", "보안접속(DoH·SNI분할): ${SiteAccessManager.statusSummary()}")
        val pageError = tab.client.lastMainFrameError
        if (!pageError.isNullOrBlank()) {
            DebugLog.log("진단", "웹뷰오류: $pageError")
        }
        val loadFailed = !pageError.isNullOrBlank() ||
            tab.title.contains("사용할 수 없음") ||
            tab.title.contains("not available", ignoreCase = true)
        if (loadFailed) {
            probeConnectivity(tab.url)
        }

        // 진단 직전에 플레이어 메모리 추출기와 초기 XHR 프로브를 한 번 깨워 놓친 후보를 끌어올린다.
        withContext(Dispatchers.Main) {
            tab.webView.evaluateJavascript(
                VideoJsBridge.SCANNER_JS + "\n" + VideoJsBridge.FORCE_RESCAN_JS,
                null,
            )
        }
        delay(500)

        // 1) 페이지 내부 DOM / iframe / DRM / 리소스 점검
        var drmDetected = false
        var videoTagCount = 0
        var iframeCount = 0

        val domJson = runCatching { tab.collectDomDiagnostics() }.getOrDefault("")
        if (domJson.isNotBlank()) {
            runCatching {
                val root = JSONObject(domJson)
                val readyState = root.optString("readyState", "?")
                val players = root.optString("players", "기본")
                val videos = root.optJSONArray("videos")
                val iframes = root.optJSONArray("iframes")
                val resources = root.optJSONArray("resources")

                videoTagCount = videos?.length() ?: 0
                iframeCount = iframes?.length() ?: 0
                DebugLog.log(
                    "진단",
                    "문서상태=$readyState · 플레이어=$players · <video>=${videoTagCount}개 · <iframe>=${iframeCount}개",
                )

                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val v = videos.optJSONObject(i) ?: continue
                        val drm = v.optBoolean("drm", false)
                        if (drm) drmDetected = true
                        val src = v.optString("src").ifBlank { "(src 없음)" }
                        DebugLog.log(
                            "진단",
                            "video#${i + 1}: 해상도=${v.optString("size")} 길이=${v.optInt("dur")}초 " +
                                "DRM=$drm 오류=${v.optInt("err")} src=$src",
                        )
                    }
                }

                val tracks = root.optJSONArray("tracks")
                if (tracks != null && tracks.length() > 0) {
                    for (i in 0 until tracks.length()) {
                        DebugLog.log("진단", "자막트랙#${i + 1}: ${tracks.optString(i)}")
                    }
                }

                if (iframes != null) {
                    for (i in 0 until iframes.length()) {
                        DebugLog.log("진단", "iframe#${i + 1}: ${iframes.optString(i)}")
                    }
                }

                if (resources != null && resources.length() > 0) {
                    for (i in 0 until minOf(resources.length(), 15)) {
                        DebugLog.log("진단", "리소스#${i + 1}: ${resources.optString(i)}")
                    }
                }
            }.onFailure {
                DebugLog.log("진단", "DOM 결과 해석 실패: ${it.message}")
            }
        }

        val capturedSubs = InlineSubtitleRegistry.listForPage(tab.url)
        if (capturedSubs.isNotEmpty()) {
            DebugLog.log("진단", "포착된 웹 자막: ${capturedSubs.size}개")
            capturedSubs.take(4).forEachIndexed { idx, sub ->
                val lang = if (sub.isKorean) "한국어" else (sub.langHint ?: "미상")
                DebugLog.log("진단", "웹자막#${idx + 1}: [${sub.sourceHint}] $lang · ${sub.cueCount}줄 · ${sub.url.take(120)}")
            }
        } else {
            DebugLog.log("진단", "포착된 웹 자막: 없음")
        }

        if (drmDetected) {
            DebugLog.log("진단", "주의: DRM(Widevine/EME) 암호화 플레이어가 감지되어 일반 받기가 제한됩니다.")
        } else if (videoTagCount == 0 && iframeCount > 0) {
            DebugLog.log("진단", "참고: 본문에 <video>가 없고 외부 iframe 플레이어가 있습니다. 재생 버튼을 먼저 눌러 보세요.")
        }

        // 2) 현재 탭에서 감지된 후보 목록 및 대표 HLS 구조 점검
        val all = tab.detections.videos.value
        val onScreen = tab.detections.onScreenVideos.value
        DebugLog.log("진단", "감지목록: 전체 ${all.size}개 / 화면 ${onScreen.size}개")

        val ordered = (onScreen + all).distinctBy { it.url }
        ordered.take(5).forEachIndexed { idx, v ->
            val prio = if (v.kind == MediaKind.HLS) "우선순위=${HlsDownloader.hlsCandidatePriority(v.url)}" else "크기=${v.sizeBytes}B"
            DebugLog.log("진단", "후보#${idx + 1}: [${v.kind}] $prio · ${v.url}")
        }

        ordered.firstOrNull { it.kind == MediaKind.HLS }?.let { topHls ->
            val hlsReport = HlsDownloader.inspectForDiagnostics(topHls.url, topHls.headers)
            DebugLog.log("진단", "HLS정밀검사: $hlsReport")
        }

        // 3) 최근 스니퍼 판정 흔적
        val traces = VideoSniffer.dumpRecentTrace().takeLast(10)
        if (traces.isNotEmpty()) {
            traces.forEach { DebugLog.log("진단추적", it) }
        } else {
            DebugLog.log("진단추적", "최근 네트워크 미디어 후보 기록 없음")
        }

        DebugLog.log("진단", "===== 사이트 진단 완료 =====")

        when {
            drmDetected -> "DRM 보호 영상이 감지되었습니다 (기록 확인)"
            ordered.isNotEmpty() -> "진단 완료 · 후보 ${ordered.size}개 분석됨"
            iframeCount > 0 -> "진단 완료 · iframe 플레이어 감지 (재생 후 다시 시도해 보세요)"
            else -> "진단 완료 · 동작 기록에서 결과를 복사할 수 있습니다"
        }
    }

    /** 페이지가 열리지 않았을 때 DoH DNS 해석 및 프록시 경유 HTTP 응답 상태를 직접 점검한다. */
    private fun probeConnectivity(targetUrl: String) {
        val host = runCatching { URL(targetUrl).host }.getOrNull().orEmpty()
        if (host.isBlank()) return

        val dohResult = runCatching {
            DohResolver.resolve(host).joinToString(", ") { it.hostAddress.orEmpty() }
        }.fold(
            onSuccess = { "성공($it)" },
            onFailure = { "실패(${it.javaClass.simpleName}: ${it.message})" },
        )
        DebugLog.log("진단", "연결점검 DoH($host): $dohResult")

        val httpResult = runCatching {
            val req = Http.requestBuilder(targetUrl, emptyMap()).head().build()
            Http.probeClient.newCall(req).execute().use { resp ->
                "HTTP ${resp.code} ${resp.message} (${resp.protocol})"
            }
        }.fold(
            onSuccess = { it },
            onFailure = { "실패(${it.javaClass.simpleName}: ${it.message})" },
        )
        DebugLog.log("진단", "연결점검 HTTPS요청: $httpResult")
    }
}
