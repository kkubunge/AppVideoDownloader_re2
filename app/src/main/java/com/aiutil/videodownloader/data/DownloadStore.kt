package com.aiutil.videodownloader.data

import android.content.Context
import com.aiutil.videodownloader.model.DownloadItem
import com.aiutil.videodownloader.model.DownloadStatus
import com.aiutil.videodownloader.model.TranslateStatus
import kotlinx.serialization.builtins.ListSerializer

/**
 * 진행 중·완료된 다운로드 목록.
 *
 * 진행률 갱신은 초당 여러 번 들어오므로 디스크에는 즉시 쓰지 않고, 상태가 바뀔 때만 즉시
 * 플러시하고 나머지는 모아 쓴다.
 */
class DownloadStore(context: Context) : JsonListStore<DownloadItem>(
    context = context,
    fileName = "downloads.json",
    serializer = ListSerializer(DownloadItem.serializer()),
    tag = "DownloadStore",
) {

    fun get(id: String): DownloadItem? = items.value.firstOrNull { it.id == id }

    fun add(item: DownloadItem) {
        snapshot = listOf(item) + snapshot
        persist()
    }

    /** 이미 같은 URL로 끝나지 않은 작업이 있으면 그 항목을 돌려준다. 중복 큐잉 방지. */
    fun findActiveByUrl(url: String): DownloadItem? =
        items.value.firstOrNull { it.url == url && !it.status.isTerminal }

    /**
     * 항목을 수정한다. [immediate]가 true면 바로 디스크에 쓴다(상태 전이 등).
     * 진행률만 바뀌는 호출은 false로 두어 I/O를 아낀다.
     */
    fun update(id: String, immediate: Boolean = true, transform: (DownloadItem) -> DownloadItem) {
        var changed = false
        snapshot = snapshot.map {
            if (it.id == id) {
                changed = true
                transform(it)
            } else it
        }
        if (changed) persist(immediate)
    }

    fun remove(id: String) {
        snapshot = snapshot.filterNot { it.id == id }
        persist()
    }

    /** 여러 항목을 한 번에 지운다. 하나씩 지우면 그만큼 디스크에 쓰게 된다. */
    fun removeWhere(predicate: (DownloadItem) -> Boolean) {
        val remaining = snapshot.filterNot(predicate)
        if (remaining.size == snapshot.size) return
        snapshot = remaining
        persist()
    }

    /**
     * 프로세스가 종료·재시작되면 이전 메모리의 다운로드·자막 대기열은 모두 비워진다.
     * - 진행/대기 중이던 다운로드는 PAUSED로 내리고,
     * - 대기/실행 중이던 AI 자막 상태(QUEUED/RUNNING/PREPARING_MODEL)는 NONE으로 초기화해
     *   실제로 돌지 않는데도 "AI 자막 대기 중…"이 영구히 남는 현상을 막는다.
     */
    fun reconcileOnStartup() {
        var changed = false
        snapshot = snapshot.map { item ->
            var next = item
            if (next.status == DownloadStatus.RUNNING || next.status == DownloadStatus.QUEUED) {
                next = next.copy(status = DownloadStatus.PAUSED)
                changed = true
            }
            if (next.translateStatus == TranslateStatus.QUEUED ||
                next.translateStatus == TranslateStatus.RUNNING ||
                next.translateStatus == TranslateStatus.PREPARING_MODEL
            ) {
                next = next.copy(
                    translateStatus = TranslateStatus.NONE,
                    translateProgress = 0f,
                    translateMessage = null,
                )
                changed = true
            }
            next
        }
        if (changed) persist()
    }
}
