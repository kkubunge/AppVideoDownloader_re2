package com.aiutil.videodownloader.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 앱 전역 환경 설정 및 네트워크 상태 감시.
 *
 * 현재는 Wi-Fi 전용 다운로드 옵션만 보관한다.
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val connectivity =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _wifiOnly = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, false))
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    private val _antiDpiEnabled = MutableStateFlow(prefs.getBoolean(KEY_ANTI_DPI_ENABLED, true))
    val antiDpiEnabled: StateFlow<Boolean> = _antiDpiEnabled.asStateFlow()

    private val _autoCheckUpdateOnLaunch =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true))
    val autoCheckUpdateOnLaunch: StateFlow<Boolean> = _autoCheckUpdateOnLaunch.asStateFlow()

    private val _skippedUpdateVersionCode =
        MutableStateFlow(prefs.getInt(KEY_SKIPPED_UPDATE_VERSION_CODE, 0))
    val skippedUpdateVersionCode: StateFlow<Int> = _skippedUpdateVersionCode.asStateFlow()

    private val _autoPreTranslate =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_PRE_TRANSLATE, true))
    val autoPreTranslate: StateFlow<Boolean> = _autoPreTranslate.asStateFlow()

    private val _geminiApiKey =
        MutableStateFlow(prefs.getString(KEY_GEMINI_API_KEY, "") ?: "")
    val geminiApiKey: StateFlow<String> = _geminiApiKey.asStateFlow()

    private val _sourceLangCode =
        MutableStateFlow(prefs.getString(KEY_SOURCE_LANG_CODE, "auto") ?: "auto")
    val sourceLangCode: StateFlow<String> = _sourceLangCode.asStateFlow()

    @Volatile
    private var onMeteredHandler: (() -> Unit)? = null
    private var networkRegistered = false

    fun setWifiOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
        _wifiOnly.value = enabled
        if (enabled && !isUnmeteredConnected()) {
            onMeteredHandler?.invoke()
        }
    }

    fun setAntiDpiEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ANTI_DPI_ENABLED, enabled).apply()
        _antiDpiEnabled.value = enabled
    }

    fun setAutoCheckUpdateOnLaunch(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATE, enabled).apply()
        _autoCheckUpdateOnLaunch.value = enabled
    }

    fun setSkippedUpdateVersionCode(versionCode: Int) {
        prefs.edit().putInt(KEY_SKIPPED_UPDATE_VERSION_CODE, versionCode).apply()
        _skippedUpdateVersionCode.value = versionCode
    }

    fun setAutoPreTranslate(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_PRE_TRANSLATE, enabled).apply()
        _autoPreTranslate.value = enabled
    }

    fun setGeminiApiKey(key: String) {
        val clean = key.trim()
        prefs.edit().putString(KEY_GEMINI_API_KEY, clean).apply()
        _geminiApiKey.value = clean
    }

    fun setSourceLangCode(code: String) {
        val norm = code.trim().lowercase().ifBlank { "auto" }
        prefs.edit().putString(KEY_SOURCE_LANG_CODE, norm).apply()
        _sourceLangCode.value = norm
    }

    /** Wi-Fi 또는 비과금 유선/무선 네트워크에 연결되어 있는지 확인한다. */
    fun isUnmeteredConnected(): Boolean {
        val cm = connectivity ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return isUnmetered(caps)
    }

    private fun isUnmetered(caps: NetworkCapabilities): Boolean {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Wi-Fi 전용 모드일 때 모바일 데이터로 전환되거나 연결이 끊기면 콜백을 호출한다. */
    fun observeNetwork(onMeteredNetworkDetected: () -> Unit) {
        onMeteredHandler = onMeteredNetworkDetected
        if (networkRegistered) return
        val cm = connectivity ?: return

        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    if (_wifiOnly.value && !isUnmetered(networkCapabilities)) {
                        onMeteredHandler?.invoke()
                    }
                }

                override fun onLost(network: Network) {
                    if (_wifiOnly.value && !isUnmeteredConnected()) {
                        onMeteredHandler?.invoke()
                    }
                }
            })
            networkRegistered = true
        }
    }

    private companion object {
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_ANTI_DPI_ENABLED = "anti_dpi_enabled"
        const val KEY_AUTO_CHECK_UPDATE = "auto_check_update_on_launch"
        const val KEY_SKIPPED_UPDATE_VERSION_CODE = "skipped_update_version_code"
        const val KEY_AUTO_PRE_TRANSLATE = "auto_pre_translate"
        const val KEY_GEMINI_API_KEY = "gemini_api_key"
        const val KEY_SOURCE_LANG_CODE = "source_lang_code"
    }
}
