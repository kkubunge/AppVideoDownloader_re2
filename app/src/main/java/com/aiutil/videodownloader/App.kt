package com.aiutil.videodownloader

import android.app.Application
import com.aiutil.videodownloader.ai.DownloadTranslateManager
import com.aiutil.videodownloader.ai.OnDeviceModelManager
import com.aiutil.videodownloader.core.SiteAccessManager
import com.aiutil.videodownloader.data.BookmarkStore
import com.aiutil.videodownloader.data.DownloadHistoryStore
import com.aiutil.videodownloader.data.DownloadStore
import com.aiutil.videodownloader.data.SettingsStore
import com.aiutil.videodownloader.data.TabStateStore
import com.aiutil.videodownloader.download.DownloadManagerCore
import com.aiutil.videodownloader.download.Notifications
import com.aiutil.videodownloader.update.AppUpdater

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = DownloadStore(this)
        history = DownloadHistoryStore(this)
        bookmarks = BookmarkStore(this)
        tabs = TabStateStore(this)
        settings = SettingsStore(this)
        SiteAccessManager.apply(this, settings.antiDpiEnabled.value)
        translator = DownloadTranslateManager(this, store)
        downloads = DownloadManagerCore(this, store, history)
        OnDeviceModelManager.refreshState(this)
        updater = AppUpdater(applicationContext)
        Notifications.createChannels(this)
        settings.observeNetwork { downloads.pauseAllForWifi() }

        // 지난 실행이 비정상 종료됐다면 "진행 중"으로 멈춰 있는 항목이 남는다.
        store.reconcileOnStartup()
        // 갤러리·외부 앱에서 이미 지워진 완료 영상과 고아 자막을 정리한다.
        downloads.pruneMissingCompletedFiles()

        if (settings.autoCheckUpdateOnLaunch.value) {
            updater.checkForUpdate(silentIfUpToDate = true)
        }
    }

    companion object {
        lateinit var instance: App
            private set

        lateinit var store: DownloadStore
            private set

        lateinit var history: DownloadHistoryStore
            private set

        lateinit var bookmarks: BookmarkStore
            private set

        lateinit var tabs: TabStateStore
            private set

        lateinit var settings: SettingsStore
            private set

        lateinit var downloads: DownloadManagerCore
            private set

        lateinit var translator: DownloadTranslateManager
            private set

        lateinit var updater: AppUpdater
            private set
    }
}
