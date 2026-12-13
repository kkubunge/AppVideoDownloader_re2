package com.aiutil.videodownloader.browser

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.core.Http
import com.aiutil.videodownloader.core.SiteAccessManager
import com.aiutil.videodownloader.data.DetectionStore
import com.aiutil.videodownloader.model.DetectedVideo
import com.aiutil.videodownloader.model.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * 브라우저 탭 하나. 자기 WebView와 자기 감지 목록을 가진다.
 *
 * 상태를 Compose 상태로 들고 있어서, 탭 목록 화면과 주소창이 같은 값을 자동으로 따라간다.
 */
class BrowserTab(
    val id: String,
    context: Context,
    restoredUrl: String? = null,
    restoredTitle: String? = null,
    restoredHistory: List<String> = emptyList(),
    private val onDownloadRequested: (DetectedVideo) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {

    /** 탭마다 따로 둔다 — 다른 탭에서 찾은 영상이 섞이면 안 된다. */
    val detections = DetectionStore()

    /**
     * 스니핑용 백그라운드 작업 스코프. 컴포지션이 아니라 이 탭의 수명을 따른다 —
     * 탭을 옮겼다고 확인 중이던 요청이 끊기면 안 된다.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var title by mutableStateOf(restoredTitle.orEmpty())
        private set
    var url by mutableStateOf(restoredUrl.orEmpty())
        private set

    /**
     * 복원된 탭이 아직 불러오지 않은 주소.
     *
     * 앱을 켤 때 열려 있던 탭을 전부 한꺼번에 불러오면 느리고 데이터도 많이 쓴다.
     * 그 탭을 실제로 볼 때 비로소 불러온다.
     */
    private var pendingUrl: String? = restoredUrl?.takeIf { it.isNotBlank() }

    /**
     * 앱 재시작 이전의 뒤로가기 스택(맨 뒤가 가장 최근 이전 페이지).
     * WebView 자체 히스토리는 프로세스 종료 시 사라지므로, 이 스택을 보조로 들고 있다가
     * WebView가 더 이상 뒤로 갈 수 없을 때 이전 페이지를 직접 불러온다.
     */
    private val restoredBackStack = ArrayDeque(
        restoredHistory
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .takeLast(MAX_BACK_HISTORY)
    )

    /** 복원된 뒤로가기 스택으로 이동 중일 때, 로드 완료 후 WebView 히스토리를 정리하기 위한 표시. */
    private var clearHistoryOnNextFinish = false

    /** 주소별로 마지막에 보던 세로 위치. 오래된 것부터 버린다. */
    private val scrollPositions = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>) =
            size > MAX_SCROLL_MEMORY
    }

    private var returningBack = false

    /** 새 복원이 시작되면 이전 복원 시도를 무효로 만든다. */
    private var restoreToken = 0
    private var restoringUrl: String? = null
    private var restoringTargetY: Int = 0
    private var restoringUntilMs: Long = 0L
    var isLoading by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(restoredBackStack.isNotEmpty())
        private set
    var progress by mutableIntStateOf(0)
        private set

    /** 탭 목록에 보여줄 이름. */
    val displayTitle: String
        get() = title.ifBlank { hostOf(url) }.ifBlank { "새 탭" }

    val client: SnifferWebViewClient
    val webView: WebView

    init {
        val snifferClient = SnifferWebViewClient(
            scope = scope,
            detections = detections,
            onNavigate = { navigatedUrl, back ->
                // about:blank은 '빈 탭'을 뜻한다. 주소로 보이면 시작 화면이 가려진다.
                url = if (navigatedUrl == BLANK_PAGE) "" else navigatedUrl
                canGoBack = (!clearHistoryOnNextFinish && back) || restoredBackStack.isNotEmpty()
                onStateChanged()
            },
            onLoadingChanged = { loading ->
                isLoading = loading
                if (!loading) {
                    progress = 100
                    if (clearHistoryOnNextFinish) {
                        clearHistoryOnNextFinish = false
                        webView.clearHistory()
                        canGoBack = webView.canGoBack() || restoredBackStack.isNotEmpty()
                    }
                }
            },
            onPageSettled = ::restoreScrollIfReturning,
        )
        client = snifferClient
        webView = createWebView(context, snifferClient)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context, snifferClient: SnifferWebViewClient): WebView =
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

            // 비워 두면 내용이 없을 때 검게 그려진다. 페이지가 뜨기 전 검은 화면이
            // 번쩍이는 것도 이걸로 막는다.
            setBackgroundColor(android.graphics.Color.WHITE)

            // 보던 자리를 계속 기억해 둔다. 뒤로 가기·로딩 중 초기 scrollY=0으로
            // 리셋될 때 기존에 기억해 둔 위치를 덮어쓰지 않도록 보호한다.
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                val key = snifferClient.currentUrl
                if (key.isBlank()) return@setOnScrollChangeListener
                val now = System.currentTimeMillis()
                if (returningBack || isLoading || (key == restoringUrl && now < restoringUntilMs)) {
                    val prev = scrollPositions[key] ?: 0
                    if (scrollY < prev) return@setOnScrollChangeListener
                }
                scrollPositions[key] = scrollY
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = true
                displayZoomControls = false
                userAgentString = Http.MOBILE_UA
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                javaScriptCanOpenWindowsAutomatically = true
            }

            // 로그인이 필요한 사이트를 위해 서드파티 쿠키까지 허용한다.
            CookieManager.getInstance().also { cookies ->
                cookies.setAcceptCookie(true)
                cookies.setAcceptThirdPartyCookies(this, true)
            }

            webViewClient = snifferClient
            // apply의 수신자가 WebView라서 title/progress를 그냥 쓰면 WebView의
            // 읽기 전용 프로퍼티로 해석된다. 탭의 상태임을 명시해야 한다.
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, received: String?) {
                    snifferClient.currentTitle = received.orEmpty()
                    this@BrowserTab.title = received.orEmpty()
                    onStateChanged()
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    this@BrowserTab.progress = newProgress
                    if (newProgress in 15..85) {
                        view?.evaluateJavascript(VideoJsBridge.SCANNER_JS, null)
                    }
                }
            }

            addJavascriptInterface(
                VideoJsBridge(
                    scope = scope,
                    detections = detections,
                    pageInfo = {
                        VideoJsBridge.PageInfo(snifferClient.currentUrl, snifferClient.currentTitle)
                    },
                    headers = { snifferClient.downloadHeaders(snifferClient.currentUrl) },
                ),
                VideoJsBridge.NAME,
            )

            // 사이트가 직접 내려주는 파일 링크(<a download>, Content-Disposition)를 가로챈다.
            setDownloadListener { downloadUrl, _, contentDisposition, mimeType, contentLength ->
                onDownloadRequested(
                    DetectedVideo(
                        url = downloadUrl,
                        pageUrl = snifferClient.currentUrl,
                        pageTitle = fileNameFrom(contentDisposition, downloadUrl),
                        kind = if (mimeType?.contains("mpegurl", true) == true) {
                            MediaKind.HLS
                        } else {
                            MediaKind.MP4
                        },
                        mimeType = mimeType,
                        sizeBytes = contentLength,
                        headers = snifferClient.downloadHeaders(downloadUrl),
                    )
                )
            }
        }

    private var loadSeq = 0
    private var destroyed = false

    fun loadUrl(target: String) {
        clearPendingRestore()
        clearHistoryOnNextFinish = false
        pendingUrl = null
        url = target
        val seq = ++loadSeq
        SiteAccessManager.runWhenReady {
            if (!destroyed && seq == loadSeq) {
                webView.loadUrl(target)
            }
        }
        onStateChanged()
    }

    /** 시작 화면으로 돌아간다. 보던 페이지를 비우고 찾아 둔 영상도 버린다. */
    fun goHome() {
        clearPendingRestore()
        loadSeq++
        pendingUrl = null
        restoredBackStack.clear()
        clearHistoryOnNextFinish = true
        url = ""
        title = ""
        canGoBack = false
        detections.clear()
        webView.loadUrl(BLANK_PAGE)
        onStateChanged()
    }

    /** 복원된 탭을 처음 볼 때 호출한다. 불러올 것이 없으면 아무 일도 하지 않는다. */
    fun loadPendingIfNeeded() {
        val target = pendingUrl ?: return
        pendingUrl = null
        val seq = ++loadSeq
        SiteAccessManager.runWhenReady {
            if (!destroyed && seq == loadSeq) {
                webView.loadUrl(target)
            }
        }
    }

    fun goBack() {
        if (!clearHistoryOnNextFinish && webView.canGoBack()) {
            // 돌아간 페이지에서 보던 자리로 되돌리기 위한 표시.
            loadSeq++
            returningBack = true
            restoringUntilMs = System.currentTimeMillis() + 2_500L
            webView.goBack()
            return
        }
        val previous = restoredBackStack.removeLastOrNull() ?: return
        returningBack = true
        restoringUntilMs = System.currentTimeMillis() + 2_500L
        clearHistoryOnNextFinish = true
        url = previous
        canGoBack = restoredBackStack.isNotEmpty()
        val seq = ++loadSeq
        SiteAccessManager.runWhenReady {
            if (!destroyed && seq == loadSeq) {
                webView.loadUrl(previous)
            }
        }
        onStateChanged()
    }

    /**
     * 현재 페이지 이전까지의 방문 기록을 저장용 리스트로 내보낸다.
     * 복원된 스택과 현재 WebView의 뒤로가기 목록을 이어 붙여 앱을 껐다 켜도 그대로 이어진다.
     */
    fun exportBackHistory(): List<String> {
        val merged = mutableListOf<String>()
        fun append(candidate: String) {
            if (!candidate.startsWith("http://", true) && !candidate.startsWith("https://", true)) return
            if (merged.lastOrNull() != candidate) merged.add(candidate)
        }
        restoredBackStack.forEach(::append)
        if (pendingUrl == null && !clearHistoryOnNextFinish) {
            val list = runCatching { webView.copyBackForwardList() }.getOrNull()
            if (list != null) {
                val limit = list.currentIndex.coerceAtLeast(0)
                for (i in 0 until limit) {
                    val itemUrl = list.getItemAtIndex(i)?.url.orEmpty()
                    append(itemUrl)
                }
            }
        }
        // 현재 보고 있는 주소와 똑같은 마지막 항목은 중복이므로 제거한다.
        while (merged.isNotEmpty() && merged.last() == url) {
            merged.removeAt(merged.lastIndex)
        }
        return merged.takeLast(MAX_BACK_HISTORY)
    }

    private fun clearPendingRestore() {
        returningBack = false
        restoringUrl = null
        restoringTargetY = 0
        restoringUntilMs = 0L
        restoreToken++
    }

    /**
     * 뒤로 갔을 때 보던 자리로 되돌린다.
     *
     * doUpdateVisitedHistory와 onPageFinished 양쪽에서 불릴 수 있으므로, 복원 중에는
     * 목표 위치를 유지한 채 타이머를 재설정한다.
     */
    private fun restoreScrollIfReturning(pageUrl: String) {
        val now = System.currentTimeMillis()
        val target = when {
            returningBack -> {
                returningBack = false
                val saved = scrollPositions[pageUrl]?.takeIf { it > 0 } ?: return
                restoringUrl = pageUrl
                restoringTargetY = saved
                saved
            }

            pageUrl == restoringUrl && now < restoringUntilMs && restoringTargetY > 0 -> {
                restoringTargetY
            }

            else -> return
        }

        restoringUntilMs = now + 2_200L
        val token = ++restoreToken

        // 내용이 다 그려지기 전에는 그만큼 내려갈 수 없다. 자리가 날 때까지 몇 번 시도한다.
        RESTORE_DELAYS_MS.forEach { delay ->
            webView.postDelayed({
                if (token != restoreToken) return@postDelayed
                if (webView.scrollY < target) {
                    webView.scrollTo(0, target)
                    webView.evaluateJavascript("window.scrollTo(0, $target);", null)
                }
            }, delay)
        }
    }

    fun reload() = webView.reload()

    fun stopLoading() = webView.stopLoading()

    /**
     * 엉킨 감지 목록을 깨끗이 비운 뒤 현재 문서의 DOM·네트워크 기록·스크립트를 즉시 다시 스캔한다.
     * 페이지 전체 새로고침 없이도 이미 로드된 HLS/MP4 후보를 다시 불러올 수 있다.
     */
    fun rescanVideos() {
        detections.clear()
        DebugLog.log("감지", "목록 초기화 후 다시 스캔 · ${url.take(120)}")
        webView.evaluateJavascript(
            VideoJsBridge.SCANNER_JS + "\n" + VideoJsBridge.FORCE_RESCAN_JS,
            null,
        )
    }

    /** 현재 페이지의 <video>, <iframe>, DRM, 리소스 요청 상태를 JSON 문자열로 수집한다. */
    suspend fun collectDomDiagnostics(): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(VideoJsBridge.DIAGNOSE_PAGE_JS) { raw ->
                val decoded = runCatching {
                    if (raw.isNullOrBlank() || raw == "null") ""
                    else JSONTokener(raw).nextValue()?.toString().orEmpty()
                }.getOrDefault(raw.orEmpty())
                if (cont.isActive) cont.resume(decoded)
            }
        }
    }

    /** 다른 탭을 보여주기 전에 화면에서 떼어낸다. View는 부모가 하나뿐이다. */
    fun detachFromParent() {
        (webView.parent as? ViewGroup)?.removeView(webView)
    }

    fun destroy() {
        destroyed = true
        loadSeq++
        scope.cancel()
        detachFromParent()
        webView.destroy()
    }

    private fun fileNameFrom(contentDisposition: String?, target: String): String =
        contentDisposition
            ?.substringAfter("filename=", "")
            ?.trim('"', ' ', ';')
            ?.takeIf { it.isNotBlank() }
            ?: target.substringBefore('?').substringAfterLast('/')

    private fun hostOf(value: String): String = runCatching {
        java.net.URL(value).host.removePrefix("www.")
    }.getOrDefault("")

    private companion object {
        const val BLANK_PAGE = "about:blank"

        /** 기억해 둘 주소 수. 한 탭에서 오간 페이지를 넉넉히 덮는다. */
        const val MAX_SCROLL_MEMORY = 40

        /** 앱을 껐다 켜도 이어갈 뒤로가기 방문 기록 최대 수. */
        const val MAX_BACK_HISTORY = 30

        /**
         * 되돌리기를 시도할 시점들.
         *
         * 한 번만 해서는 거의 안 된다. 페이지가 뜬 직후에는 내용이 짧아 그만큼
         * 내려갈 수 없고, 이미지와 지연 로딩이 채워지면서 길어진다.
         */
        val RESTORE_DELAYS_MS = longArrayOf(80, 200, 450, 800, 1_300, 2_000)
    }
}
