package com.aitv.app.screen.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.aitv.app.data.Repositories
import com.aitv.app.model.SearchResult

/**
 * 播放记录上报：内置节流（见 [PlayProgress.shouldSave]）。
 * 用独立 IO scope 发起 fire-and-forget 保存，使退出/切换时的保存不被 composition 取消打断。
 */
class PlayProgressReporter {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var latestWrite: Job? = null
    private val retired = mutableSetOf<Pair<String, String>>()
    private var lastSavedPositionMs = -1L
    private var lastSaveAtMs = 0L

    // 主线程按顺序提交写入，后台依次执行，避免上一集的慢保存覆盖新进度或在换源删除后重新出现。
    private fun enqueue(write: () -> Unit) {
        val previous = latestWrite
        latestWrite = scope.launch {
            previous?.join()
            try {
                write()
            } catch (_: Exception) {
                // 进度保存失败不打断播放
            }
        }
    }

    fun save(
        source: SearchResult,
        title: String,
        episodeIndex: Int,
        positionMs: Long,
        durationMs: Long,
        force: Boolean,
    ) {
        val now = System.currentTimeMillis()
        if (!PlayProgress.shouldSave(force, positionMs, lastSavedPositionMs, now - lastSaveAtMs)) return
        lastSavedPositionMs = positionMs
        lastSaveAtMs = now
        val record = PlayProgress.buildRecord(source, title, episodeIndex, positionMs, durationMs, now)
        val obsolete = retired - (source.source to source.id)
        retired.clear()
        enqueue {
            val repository = Repositories.userData()
            repository.savePlayRecord(record)
            obsolete.forEach { (name, id) -> repository.deletePlayRecord(name, id) }
        }
    }

    fun retireAfterSave(source: SearchResult) {
        retired.add(source.source to source.id)
    }

    /** 切集 / 切源后调用，清空节流，使下一次保存不被 10s 窗口拦住。 */
    fun resetThrottle() {
        lastSavedPositionMs = -1L
        lastSaveAtMs = 0L
    }
}
