package com.aitv.app.screen.player

import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.resolveEpisodeUrl
import java.net.URLEncoder

/**
 * 播放进度相关的纯逻辑（无副作用、可单元测试）：
 * URL 代理拼接、PlayRecord 映射、定时保存守卫。
 */
object PlayProgress {

    /** 播放和预分析也可能读到旧缓存中的网页地址。先取直链，再拼用户配置的代理。 */
    fun buildPlayUrl(rawUrl: String, proxyUrl: String): String {
        val url = resolveEpisodeUrl(rawUrl)
        if (proxyUrl.isBlank()) return url
        // 用 String 重载而非 Charset 重载：后者需 API 33，minSdk 23 会触发 NewApi lint 错误
        return proxyUrl + URLEncoder.encode(url, "UTF-8")
    }

    data class Resume(val startMs: Long, val fromAnotherSource: Boolean, val recordedDurationMs: Long)

    /** 同一播放页里按集保存毫秒精度，使用该集最后一次有效播放的位置。 */
    internal data class Position(val sourceKey: String, val originalMs: Long, val contentMs: Long) {
        fun resume(target: String, originalOnly: AdTimeline? = null, durationMs: Long = 0L): Resume {
            if (sourceKey == target) return Resume(originalMs, false, durationMs)
            // 跨源按净进度接续。已经恢复原片的源需补回该源的广告时长。
            return Resume(originalOnly?.toOriginalMs(contentMs) ?: contentMs, true, 0L)
        }
    }

    fun resume(record: PlayRecord, target: String, originalOnly: AdTimeline? = null): Resume =
        Position(record.sourceKey, record.playTime * 1000, (record.contentTime ?: record.playTime) * 1000)
            .resume(target, originalOnly, record.totalTime * 1000)

    /** 记录原片和净进度，单位均为秒。保留片源完整标题，避免详情页标题省略季数。 */
    fun buildRecord(
        source: SearchResult,
        title: String,
        episodeIndex: Int,
        positionMs: Long,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        contentPositionMs: Long = positionMs,
    ): PlayRecord = PlayRecord(
        id = source.id,
        source = source.source,
        title = source.title.ifBlank { title },
        sourceName = source.sourceName,
        year = source.year,
        cover = source.poster,
        index = episodeIndex + 1,
        totalEpisodes = source.episodes.size.coerceAtLeast(1),
        playTime = positionMs / 1000,
        totalTime = durationMs / 1000,
        saveTime = nowMs,
        searchTitle = source.title.ifBlank { title },
        doubanId = source.doubanId?.takeIf { it > 0 },
        contentTime = contentPositionMs / 1000,
    )

    /** 是否应保存：<1s 一律不存（含强制）；满 1s 后强制必存；否则需距上次≥10s 且位置有变化。 */
    fun shouldSave(
        force: Boolean,
        positionMs: Long,
        lastSavedPositionMs: Long,
        elapsedSinceLastSaveMs: Long,
    ): Boolean {
        if (positionMs < 1000) return false
        if (force) return true
        if (elapsedSinceLastSaveMs < 10_000) return false
        if (positionMs == lastSavedPositionMs) return false
        return true
    }
}
