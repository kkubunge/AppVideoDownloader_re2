package com.aiutil.videodownloader.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * 로컬 DoH + SNI 분할 프록시([LocalSniProxy])와 Android WebView [ProxyController],
 * OkHttp [ProxySelector]의 수명과 적용 상태를 일괄 조율한다.
 *
 * 앱 첫 실행 시 WebView가 프록시 적용 전에 먼저 페이지를 불러오는 경쟁 상태를 막기 위해
 * [runWhenReady] 대기를 제공한다.
 */
object SiteAccessManager {

    private val proxy = LocalSniProxy()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "site-access-ctl").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val lock = Any()
    private val readyCallbacks = mutableListOf<() -> Unit>()

    @Volatile
    private var desiredEnabled = false

    @Volatile
    private var webViewProxyApplied = false

    @Volatile
    private var proxySupported = true

    @Volatile
    private var initialized = false

    private val _statusText = MutableStateFlow("초기화 중...")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    /** OkHttp가 매 연결 시 동적으로 로컬 프록시 사용 여부를 결정하도록 하는 ProxySelector. */
    val okHttpProxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host?.lowercase().orEmpty()
            if (host == "127.0.0.1" || host == "localhost" || host == "::1" || host.endsWith(".local")) {
                return listOf(Proxy.NO_PROXY)
            }
            val currentPort = proxy.port
            return if (desiredEnabled && proxy.isRunning && currentPort > 0) {
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", currentPort)))
            } else {
                listOf(Proxy.NO_PROXY)
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // 개별 연결 실패는 호출자(OkHttp)가 처리한다.
        }
    }

    /**
     * 설정값에 따라 로컬 프록시와 WebView ProxyController를 켜거나 끈다.
     * `ServerSocket` 바인딩은 백그라운드 스레드에서 수행하고, `ProxyController` 호출은 메인 스레드에서 수행한다.
     */
    fun apply(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        desiredEnabled = enabled

        if (enabled) {
            synchronized(lock) {
                initialized = false
            }
            _statusText.value = "준비 중..."
            worker.execute {
                val boundPort = runCatching { proxy.start() }.getOrElse { err ->
                    DebugLog.log("네트워크", "보안 접속 프록시 시작 실패: ${err.message}")
                    _statusText.value = "시작 실패 (${err.message ?: "오류"})"
                    markReady()
                    return@execute
                }
                mainHandler.post {
                    applyWebViewProxy(appContext, boundPort)
                }
            }
        } else {
            worker.execute {
                proxy.stop()
                DohResolver.clearCache()
                mainHandler.post {
                    clearWebViewProxy(appContext)
                }
            }
        }
    }

    /**
     * 최초 페이지 로드 전에 WebView 프록시 설정이 끝날 때까지 메인 스레드에서 안전하게 대기한다.
     * 이미 준비됐거나 최대 대기 시간(1.5초)이 지나면 즉시 실행한다.
     */
    fun runWhenReady(action: () -> Unit) {
        var runNow = false
        synchronized(lock) {
            if (initialized || !desiredEnabled) {
                runNow = true
            } else {
                readyCallbacks.add(action)
            }
        }
        if (runNow) {
            if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
            return
        }
        // 혹시 WebView Provider 응답이 지연되더라도 페이지 로드가 영영 멈추지 않게 상한을 둔다.
        mainHandler.postDelayed({ flushPendingCallbacks() }, READY_TIMEOUT_MS)
    }

    fun statusSummary(): String {
        val p = proxy.port
        return when {
            !desiredEnabled -> "꺼짐"
            !proxy.isRunning || p <= 0 -> "활성 요청됨 · 프록시 미가동"
            !proxySupported -> "프록시 가동(127.0.0.1:$p) · WebView 프록시 미지원 기기"
            webViewProxyApplied -> "활성 (127.0.0.1:$p · WebView+다운로더 적용됨)"
            else -> "활성 중 (127.0.0.1:$p · WebView 적용 대기)"
        }
    }

    private fun applyWebViewProxy(context: Context, port: Int) {
        if (!desiredEnabled) {
            markReady()
            return
        }
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)
        proxySupported = supported

        if (!supported) {
            webViewProxyApplied = false
            _statusText.value = "다운로더만 적용됨 (WebView 미지원)"
            DebugLog.log("네트워크", "WebView PROXY_OVERRIDE 미지원 — OkHttp 다운로더에만 적용(127.0.0.1:$port)")
            markReady()
            return
        }

        val config = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:$port")
            .addBypassRule("localhost")
            .addBypassRule("127.0.0.1")
            .addBypassRule("[::1]")
            .addBypassRule("<local>")
            .build()

        runCatching {
            ProxyController.getInstance().setProxyOverride(
                config,
                ContextCompat.getMainExecutor(context),
            ) {
                webViewProxyApplied = true
                _statusText.value = "동작 중 (DoH · SNI 분할 · 127.0.0.1:$port)"
                DebugLog.log("네트워크", "보안 접속 프록시 적용 완료 (127.0.0.1:$port)")
                markReady()
            }
        }.onFailure { err ->
            webViewProxyApplied = false
            _statusText.value = "WebView 적용 실패 (${err.message ?: "오류"})"
            DebugLog.log("네트워크", "WebView 프록시 적용 실패: ${err.message}")
            markReady()
        }
    }

    private fun clearWebViewProxy(context: Context) {
        webViewProxyApplied = false
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)
        if (!supported) {
            _statusText.value = "꺼짐"
            markReady()
            return
        }
        runCatching {
            ProxyController.getInstance().clearProxyOverride(
                ContextCompat.getMainExecutor(context),
            ) {
                _statusText.value = "꺼짐"
                DebugLog.log("네트워크", "보안 접속 프록시 해제됨")
                markReady()
            }
        }.onFailure {
            _statusText.value = "꺼짐"
            markReady()
        }
    }

    private fun markReady() {
        synchronized(lock) {
            initialized = true
        }
        flushPendingCallbacks()
    }

    private fun flushPendingCallbacks() {
        val pending: List<() -> Unit>
        synchronized(lock) {
            initialized = true
            if (readyCallbacks.isEmpty()) return
            pending = readyCallbacks.toList()
            readyCallbacks.clear()
        }
        mainHandler.post {
            pending.forEach { it() }
        }
    }

    private const val READY_TIMEOUT_MS = 1_500L
}
