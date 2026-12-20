package com.aitv.app.screen.player

import com.aitv.app.service.AdSkipFailure
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.PreparedPlayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class EpisodeKey(val sourceKey: String, val index: Int)

internal data class OriginalProgress(val positionMs: Long, val durationMs: Long)

/**
 * 每次 load 独有的播放信息。原片地址包含用户配置的代理，只在当前播放页内保存。
 * 同源的历史进度使用原片时间，跨源则尽量沿用已观看的净时长。
 */
internal class EpisodePlayback private constructor(
    val key: EpisodeKey,
    private val originalUrl: String,
    val prepared: PreparedPlayUrl,
    val startMs: Long,
    private val originalStartMs: Long,
) {
    val canRestore = prepared.removedSegmentCount > 0 && prepared.playUrl != originalUrl

    val filterMessage: String?
        get() {
            prepared.failure?.let { return it.message }
            if (!canRestore) return null
            val sec = ((prepared.removedDurationMs + 500L) / 1000L).coerceAtLeast(1L)
            return "已过滤 ${prepared.removedRangeCount} 段疑似广告（${sec} 秒）· 按 ↓ 打开菜单可恢复原片"
        }

    /** 原片总长来自后端实际时长与已剪时长之和；详情页提供的历史总长已经是原片时长。 */
    fun originalProgress(
        selected: EpisodeKey,
        hasStarted: Boolean,
        positionMs: Long,
        durationMs: Long,
        fallbackDurationMs: Long,
    ): OriginalProgress? {
        if (key != selected || !hasStarted || positionMs < 1_000L) return null
        return OriginalProgress(
            prepared.timeline.toOriginalMs(positionMs),
            if (durationMs > 0L) durationMs + prepared.removedDurationMs else fallbackDurationMs,
        )
    }

    /** 纠错回看使用原片时刻，避免接缝映射跳过该段。首帧前报错沿用指定的续播点。 */
    fun restoreOriginal(positionMs: Long, hasStarted: Boolean, replayStartMs: Long? = null): EpisodePlayback? {
        if (!canRestore) return null
        val resumeMs = replayStartMs ?: if (hasStarted) prepared.timeline.toOriginalMs(positionMs) else originalStartMs
        return EpisodePlayback(key, originalUrl, PreparedPlayUrl(originalUrl), resumeMs, resumeMs)
    }

    companion object {
        /** 已过滤的源直接沿用净时长。恢复过原片的源，切入/切出时使用该源本集已知的剪辑点。 */
        fun transferMs(positionMs: Long, fromOriginal: AdTimeline?, toOriginal: AdTimeline?): Long {
            val contentMs = fromOriginal?.toFilteredMs(positionMs) ?: positionMs
            return toOriginal?.toOriginalMs(contentMs) ?: contentMs
        }

        suspend fun prepare(
            key: EpisodeKey,
            originalUrl: String,
            startMs: Long,
            fromAnotherSource: Boolean,
            recordedDurationMs: Long = 0,
            filter: (suspend (String) -> PreparedPlayUrl)?,
        ): EpisodePlayback {
            val prepared = try {
                filter?.invoke(originalUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PreparedPlayUrl(originalUrl, failure = AdSkipFailure.INTERNAL)
            } ?: PreparedPlayUrl(originalUrl)
            // 即使下游的阻塞调用吞掉取消信号，也不能让旧集覆盖新集。
            currentCoroutineContext().ensureActive()
            val start = startMs.coerceAtLeast(0)
            // 旧版按过滤后的秒数保存进度。仅当历史总时长与当前过滤版相符时复用净进度。
            val oldFilteredRecord = start > 0 && recordedDurationMs > 0 && prepared.removedDurationMs >= 2_000 &&
                kotlin.math.abs(prepared.originalDurationMs - prepared.removedDurationMs - recordedDurationMs) < 1_000
            val contentTime = fromAnotherSource || oldFilteredRecord
            return EpisodePlayback(
                key, originalUrl, prepared,
                startMs = if (contentTime) start else prepared.timeline.toFilteredMs(start),
                originalStartMs = if (contentTime) prepared.timeline.toOriginalMs(start) else start,
            )
        }
    }
}
