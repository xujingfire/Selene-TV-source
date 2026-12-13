package com.aitv.app.screen.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.aitv.app.data.Repositories
import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult

/**
 * 播放记录上报：内置节流（见 [PlayProgress.shouldSave]）。
 * 独立 IO 协程依序写入，切换时不丢进度。正常退出会等待最后一次写入完成。
 */
class PlayProgressReporter(
    private val write: (PlayRecord) -> Unit = { Repositories.userData().savePlayRecord(it) },
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var latestWrite: Job? = null
    private var lastSavedPositionMs = -1L
    private var lastSaveAtMs = 0L

    fun save(
        source: SearchResult,
        title: String,
        episodeIndex: Int,
        positionMs: Long,
        durationMs: Long,
        force: Boolean,
        contentPositionMs: Long = positionMs,
    ) {
        val now = System.currentTimeMillis()
        if (!PlayProgress.shouldSave(force, positionMs, lastSavedPositionMs, now - lastSaveAtMs)) return
        lastSavedPositionMs = positionMs
        lastSaveAtMs = now
        val record = PlayProgress.buildRecord(source, title, episodeIndex, positionMs, durationMs, now, contentPositionMs)
        val previous = latestWrite
        latestWrite = scope.launch {
            previous?.join()
            try {
                write(record)
            } catch (_: Exception) {
                // 进度保存失败不打断播放，也不影响后续写入。
            }
        }
    }

    suspend fun awaitPendingWrites() {
        latestWrite?.join()
    }

    /** 切集 / 切源后调用，清空节流，使下一次保存不被 10s 窗口拦住。 */
    fun resetThrottle() {
        lastSavedPositionMs = -1L
        lastSaveAtMs = 0L
    }
}
