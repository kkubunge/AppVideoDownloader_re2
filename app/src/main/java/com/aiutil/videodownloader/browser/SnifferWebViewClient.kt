package com.aiutil.videodownloader.browser

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.data.DetectionStore
import com.aiutil.videodownloader.download.InlineSubtitleRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 한 탭의 모든 요청을 지켜보는 WebViewClient.
 *
 * [shouldInterceptRequest]는 UI 스레드가 아닌 곳에서 불린다. 그래서 현재 페이지 정보를
 * WebView에서 직접 읽지 않고 [currentUrl]/[currentTitle]에 복사해 둔 값을 쓴다.
 */
class SnifferWebViewClient(
    private val scope: CoroutineScope,
    private val detections: DetectionStore,
    private val onNavigate: (url: String, canGoBack: Boolean) -> Unit,
    private val onLoadingChanged: (Boolean) -> Unit,
    /** 페이지가 자리를 잡았을 때. 보던 위치를 되돌리는 데 쓴다. */
    private val onPageSettled: (String) -> Unit = {},
    /** 시스템 메모리 부족 등으로 WebView 렌더러 프로세스가 종료됐을 때 자동 복구 콜백. */
    private val onRendererGone: () -> Unit = {},
) : WebViewClient() {

    @Volatile
    var currentUrl: String = ""
        private set

    @Volatile
    var currentTitle: String = ""

    /** 메인 프레임 로드 중 발생한 마지막 오류 요약. 진단 시 원인 파악에 사용한다. */
    @Volatile
    var lastMainFrameError: String? = null
        private set

    /** 다운로드할 때도 같은 자격증명이 필요하다. 감지 시점의 헤더를 그대로 물려준다. */
    fun downloadHeaders(forUrl: String): Map<String, String> = buildMap<String, String> {
        put("User-Agent", Http.MOBILE_UA)
        if (currentUrl.isNotBlank()) {
            put("Referer", currentUrl)
            originOf(currentUrl)?.let { put("Origin", it) }
        }
        runCatching { CookieManager.getInstance().getCookie(forUrl) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { put("Cookie", it) }
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        currentUrl = url
        currentTitle = view.title.orEmpty()
        lastMainFrameError = null
        detections.onNewDocument(url)
        onLoadingChanged(true)
        onNavigate(url, view.canGoBack())
        view.evaluateJavascript(VideoJsBridge.SCANNER_JS, null)
    }

    override fun onPageCommitVisible(view: WebView, url: String) {
        super.onPageCommitVisible(view, url)
        // 광고나 부가 리소스 때문에 onPageFinished가 늦어져도 스캐너와 XHR/fetch 후킹이 먼저 돌게 한다.
        view.evaluateJavascript(VideoJsBridge.SCANNER_JS, null)
    }

    override fun onPageFinished(view: WebView, url: String) {
        super.onPageFinished(view, url)
        currentUrl = url
        currentTitle = view.title.orEmpty()
        onLoadingChanged(false)
        onNavigate(url, view.canGoBack())
        view.evaluateJavascript(VideoJsBridge.SCANNER_JS, null)
        onPageSettled(url)
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        super.onReceivedError(view, request, error)
        if (request.isForMainFrame) {
            val summary = "코드=${error.errorCode} (${error.description}) · ${request.url}"
            lastMainFrameError = summary
            DebugLog.log("브라우저", "페이지 로드 오류: $summary")
        }
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) {
        super.onReceivedHttpError(view, request, errorResponse)
        if (request.isForMainFrame) {
            val summary = "HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase} · ${request.url}"
            lastMainFrameError = summary
            DebugLog.log("브라우저", "페이지 HTTP 오류: $summary")
        }
    }

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError,
    ) {
        val summary = "SSL 오류(코드=${error.primaryError}) · ${error.url}"
        if (error.url == currentUrl || currentUrl.isBlank()) {
            lastMainFrameError = summary
        }
        DebugLog.log("브라우저", summary)
        handler.cancel()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        DebugLog.log(
            "브라우저",
            "웹뷰 렌더러 종료(didCrash=${detail.didCrash()}) · 자동 복구 진행 · ${currentUrl.take(100)}",
        )
        onRendererGone()
        return true
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        // SPA는 페이지 전환을 해도 onPageStarted가 오지 않는다. 여기서 보강한다.
        currentUrl = url
        detections.onSoftNavigation(url)
        onNavigate(url, view.canGoBack())
        onPageSettled(url)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        // intent://, market://, tel:// 등은 WebView가 처리하지 못한다. 그냥 무시해서
        // "페이지를 찾을 수 없음"으로 빠지는 것을 막는다.
        return !(url.startsWith("http://", true) || url.startsWith("https://", true))
    }

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? {
        if (request.method.equals("GET", ignoreCase = true)) {
            val url = request.url.toString()
            val rawHeaders = request.requestHeaders.orEmpty()
            val isLikelyMediaFetch = isMediaRequestHeaders(rawHeaders)
            val headers = LinkedHashMap<String, String>().apply {
                // 기본 헤더를 먼저 깔고, 브라우저가 실제 요청(특히 크로스-오리진 iframe)에 실은
                // Referer·Origin·Cookie·Authorization 헤더가 있으면 그것을 우선 보존한다.
                putAll(downloadHeaders(url))
                rawHeaders.forEach { (k, v) ->
                    if (k.lowercase() in FORWARDED_HEADERS && v.isNotBlank()) {
                        keys.removeAll { it.equals(k, ignoreCase = true) }
                        put(k, v)
                    }
                }
            }
            if (InlineSubtitleRegistry.looksLikeSubtitleUrl(url)) {
                val pageUrlSnapshot = currentUrl
                if (InlineSubtitleRegistry.get(url)?.cueCount?.let { it > 0 } != true &&
                    detections.markInspected("sub:$url")
                ) {
                    InlineSubtitleRegistry.registerUrlCandidate(
                        subtitleUrl = url,
                        pageUrl = pageUrlSnapshot,
                        sourceHint = "네트워크",
                    )
                    scope.launch(Dispatchers.IO) {
                        val body = runCatching {
                            val req = Http.requestBuilder(url, headers).get().build()
                            Http.probeClient.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) return@use null
                                val len = resp.body?.contentLength() ?: -1L
                                if (len > 4 * 1024 * 1024L) return@use null
                                resp.body?.string()
                            }
                        }.getOrNull() ?: return@launch
                        val saved = InlineSubtitleRegistry.registerText(
                            rawText = body,
                            rawSourceUrl = url,
                            pageUrl = pageUrlSnapshot,
                            sourceHint = "네트워크",
                        )
                        if (saved != null) {
                            val lang = if (saved.isKorean) "한국어" else (saved.langHint ?: "미상")
                            DebugLog.log("자막감지", "웹 자막 포착(네트워크 · $lang · ${saved.cueCount}줄) · ${url.take(110)}")
                        }
                    }
                }
            }
            VideoSniffer.offer(
                scope = scope,
                store = detections,
                url = url,
                requestHeaders = headers,
                pageUrl = currentUrl,
                pageTitle = currentTitle,
                isLikelyMediaFetch = isLikelyMediaFetch,
            )
        }
        // 응답은 건드리지 않는다. 관찰만 한다.
        return null
    }

    /** 확장자가 없는 난독화 주소라도 <video> 태그나 미디어 요청임을 드러내는 브라우저 헤더를 확인한다. */
    private fun isMediaRequestHeaders(headers: Map<String, String>): Boolean {
        for ((k, v) in headers) {
            when (k.lowercase()) {
                "sec-fetch-dest" -> if (v.equals("video", true) || v.equals("audio", true)) return true
                "range" -> if (v.startsWith("bytes=", ignoreCase = true)) return true
                "accept" -> {
                    val lower = v.lowercase()
                    if (lower.startsWith("video/") || "mpegurl" in lower) return true
                }
            }
        }
        return false
    }

    private companion object {
        /** 다운로드에 실제로 필요한 헤더만 물려준다. */
        val FORWARDED_HEADERS = setOf("user-agent", "referer", "origin", "cookie", "authorization")
    }

    private fun originOf(url: String): String? = runCatching {
        val u = java.net.URL(url)
        val port = if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else ""
        "${u.protocol}://${u.host}$port"
    }.getOrNull()
}
