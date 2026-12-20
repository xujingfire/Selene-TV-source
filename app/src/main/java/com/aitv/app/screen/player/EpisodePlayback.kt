package com.aitv.app.screen.player

import com.aitv.app.service.AdCorrection
import com.aitv.app.service.AdSkipFailure
import com.aitv.app.service.AdTimeRange
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.ManualAdMarker
import com.aitv.app.service.PreparedPlayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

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
    val canRestore = prepared.playUrl != originalUrl && (prepared.removedSegmentCount > 0 || prepared.smart != null)
    private var closed = false
    private var pendingSeek: PendingSeek? = null

    private class PendingSeek(val fromMs: Long, val targetMs: Long, val sentAtMs: Long) {
        private var lastMs: Long? = null

        fun settled(positionMs: Long, playing: Boolean, nowMs: Long): Boolean {
            val elapsed = nowMs - sentAtMs
            if (elapsed < 500) return false
            // 小幅拖动也不能把原位置误当成落点。MPV 回报 time-pos 可能比命令晚数秒。
            if (abs(positionMs - targetMs) <= minOf(1_500L, abs(fromMs - targetMs) / 2)) return true
            // 遇到关键帧偏差或内核拒绝 seek，等进度确实重新前进后再恢复检测。
            val previous = lastMs
            lastMs = positionMs.takeIf { elapsed >= 2_000 && playing }
            return playing && previous != null && positionMs - previous in 1L..1_500L
        }
    }

    // 播放中 seek 跳过的区间仍占播放器时长，只有换源净进度需要扣除它们。
    var contentTimeline = prepared.timeline
        private set

    fun contentPositionMs(positionMs: Long) = contentTimeline.toFilteredMs(prepared.timeline.toOriginalMs(positionMs))

    suspend fun markAd(selection: ManualAdMarker.Selection, first: Int, last: Int): Boolean {
        if (closed || pendingSeek != null) return false
        val mark = prepared.smart?.manual?.mark(selection, first, last) ?: return false
        if (closed) return false
        contentTimeline = contentTimeline.withCut(mark.startMs, mark.endMs)
        return true
    }

    val corrections: List<AdCorrection>
        get() {
            val skipped = prepared.smart?.corrections.orEmpty()
            if (skipped.isEmpty()) return prepared.corrections
            return (prepared.corrections + skipped).distinctBy { it.startMs to it.endMs }.sortedBy { it.startMs }
        }

    val filterMessage: String?
        get() {
            prepared.failure?.let { return it.message }
            if (!canRestore || prepared.removedSegmentCount == 0) return null
            val sec = ((prepared.removedDurationMs + 500L) / 1000L).coerceAtLeast(1L)
            return "已过滤 ${prepared.removedRangeCount} 段疑似广告（${sec} 秒）· 按 ↓ 打开菜单可恢复原片"
        }

    /** 遥控器连按时先撤销旧位置的预取，给异步返回位置的内核留出落点更新时间。 */
    fun onManualSeek(targetMs: Long, speed: Float, fromMs: Long, nowMs: Long = System.nanoTime() / 1_000_000) {
        val smart = prepared.smart ?: return
        if (closed) return
        pendingSeek = PendingSeek(fromMs, targetMs, nowMs)
        smart.update(targetMs, false, false, speed)
    }

    fun updateSmart(
        positionMs: Long, playing: Boolean, buffering: Boolean, speed: Float,
        nowMs: Long = System.nanoTime() / 1_000_000,
    ): AdTimeRange? {
        val smart = prepared.smart ?: return null
        if (closed) return null
        val seek = pendingSeek
        if (seek != null) {
            if (!seek.settled(positionMs, playing && !buffering, nowMs)) return null
            pendingSeek = null
        }
        val range = smart.update(positionMs, playing, buffering, speed) ?: return null
        if (!playing || buffering || range.endMs <= positionMs) return null
        contentTimeline = contentTimeline.withCut(
            prepared.timeline.toOriginalMs(range.startMs), prepared.timeline.toOriginalMs(range.endMs),
        )
        return range
    }

    fun close() {
        if (closed) return
        closed = true
        prepared.smart?.close()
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
        val resumeMs = replayStartMs ?: pendingSeek?.let { prepared.timeline.toOriginalMs(it.targetMs) }
            ?: if (hasStarted) prepared.timeline.toOriginalMs(positionMs) else originalStartMs
        close()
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
            val start = startMs.coerceAtLeast(0)
            // 旧版按过滤后的秒数保存进度。仅当历史总时长与当前过滤版相符时复用净进度。
            val oldFilteredRecord = start > 0 && recordedDurationMs > 0 && prepared.removedDurationMs >= 2_000 &&
                kotlin.math.abs(prepared.originalDurationMs - prepared.removedDurationMs - recordedDurationMs) < 1_000
            val contentTime = fromAnotherSource || oldFilteredRecord
            val loaded = EpisodePlayback(
                key, originalUrl, prepared,
                startMs = if (contentTime) start else prepared.timeline.toFilteredMs(start),
                originalStartMs = if (contentTime) prepared.timeline.toOriginalMs(start) else start,
            )
            // 先按过滤后的实际起点预热。切集取消时由本次准备释放尚未交给播放器的会话。
            try {
                currentCoroutineContext().ensureActive()
                prepared.smart?.warmUp(loaded.startMs)
                currentCoroutineContext().ensureActive()
                if (prepared.smart?.failed != true) return loaded
            } catch (e: CancellationException) {
                loaded.close()
                throw e
            } catch (_: Exception) {
                // 预热异常和代理明确失败都回到原 URL 的原片时间。
            }
            loaded.close()
            currentCoroutineContext().ensureActive()
            val fallback = PreparedPlayUrl(originalUrl, failure = AdSkipFailure.LOCAL_SERVER)
            return EpisodePlayback(key, originalUrl, fallback, loaded.originalStartMs, loaded.originalStartMs)
        }
    }
}
