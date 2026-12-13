package com.aitv.app.screen.player

import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult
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

    /** 由当前源 + 进度构造播放记录。play_time/total_time 单位为秒（MoonTV 约定）。 */
    fun buildRecord(
        source: SearchResult,
        title: String,
        episodeIndex: Int,
        positionMs: Long,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): PlayRecord = PlayRecord(
        id = source.id,
        source = source.source,
        title = title,
        sourceName = source.sourceName,
        year = source.year,
        cover = source.poster,
        index = episodeIndex + 1,
        totalEpisodes = source.episodes.size.coerceAtLeast(1),
        playTime = positionMs / 1000,
        totalTime = durationMs / 1000,
        saveTime = nowMs,
        searchTitle = title,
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
