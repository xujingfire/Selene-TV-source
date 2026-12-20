package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只在本次智能缓冲会话内使用。界面上的索引按实际播放顺序，纠错按原片时间。 */
class ManualAdMarker internal constructor(
    private val original: List<HlsTimelineSegment>,
    private val ranges: List<AdTimeRange>,
    private val clips: List<BufferedClip>,
    private val cache: SmartSegmentCache,
    private val engine: AdRecognitionEngine,
    private val learning: AdRuleLearning?,
    private val revision: Int,
) {
    internal class Selection(
        val parts: List<BufferedClip>,
        val anchor: Int,
        val suggested: IntRange,
        val digests: List<String>,
    ) {
        fun allows(first: Int, last: Int): Boolean =
            first in 0..anchor && last in anchor..parts.lastIndex &&
                last - first < AdReview.MAX_CHECKS && parts[last].end - parts[first].start <= 60_000L
    }

    private val marked = mutableMapOf<Long, AdCorrection>()
    val corrections get() = synchronized(marked) { marked.values.toList() }
    val enabled get() = engine.useLibrary && cache.available

    // 不跨预删接缝、空洞或未完成下载。没有可靠的结构边界时，默认仅选择当前一片。
    internal fun selection(positionMs: Long): Selection? {
        if (!enabled) return null
        val center = clips.indexOfFirst { positionMs in it.start until it.end }
        if (center < 0) return null
        val current = clips[center].source.index
        val candidate = ranges.firstOrNull { current in it.startSegmentIndex..it.endSegmentIndex }
        if (candidate?.protectedContent == true) return null
        fun available(i: Int): Boolean {
            val clip = clips[i]
            return clip.source.index - current == i - center && clip.duration in 500L..60_000L &&
                cache.contains(clip.url)
        }
        if (!available(center)) return null
        var left = center
        var right = center
        while (left > 0 && center - left + 1 < AdReview.MAX_CHECKS && available(left - 1) &&
            clips[center].end - clips[left - 1].start <= 60_000L) left--
        while (right < clips.lastIndex && right - center + 1 < AdReview.MAX_CHECKS && available(right + 1) &&
            clips[right + 1].end - clips[center].start <= 60_000L) right++
        val parts = clips.subList(left, right + 1)
        val anchor = center - left
        val first = parts.first().source.index
        val suggested = if (candidate != null && candidate.endMs - candidate.startMs <= 60_000L &&
            candidate.endSegmentIndex - candidate.startSegmentIndex < AdReview.MAX_CHECKS) {
            (candidate.startSegmentIndex - first).coerceAtLeast(0)..
                (candidate.endSegmentIndex - first).coerceAtMost(parts.lastIndex)
        } else anchor..anchor
        return Selection(parts, anchor, suggested, parts.map { cache.digest(it.url) ?: return null })
    }

    /** 用户确认后才读取本地三帧。静帧和解码失败可按明文原始字节学习，绝不单独复用密文。 */
    internal suspend fun mark(selection: Selection, first: Int, last: Int): AdCorrection? = withContext(Dispatchers.IO) {
        if (!selection.allows(first, last)) return@withContext null
        val chosen = selection.parts.subList(first, last + 1)
        val indices = chosen.first().source.index..chosen.last().source.index
        fun valid() = enabled && chosen.indices.all { n ->
            val clip = chosen[n]
            original.getOrNull(clip.source.index) === clip.source &&
                cache.digest(clip.url) == selection.digests[first + n]
        }
        if (!valid() || ranges.any { it.protectedContent &&
                it.startSegmentIndex <= indices.last && it.endSegmentIndex >= indices.first } ||
            indices.any { learning?.isProtected(it, original) == true }) return@withContext null
        val signatures = mutableMapOf<Int, AdFingerprint>()
        withTimeoutOrNull(3_000L) {
            for ((n, part) in chosen.withIndex()) {
                currentCoroutineContext().ensureActive()
                try {
                    engine.manualFingerprint(part.source, selection.digests[first + n])?.let { signatures[n] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 部分盒子无法同时解码两路高清视频，仍可使用完整文件的摘要。
                }
            }
        }
        val entries = chosen.mapIndexed { n, part ->
            val fp = signatures[n]
            if (part.source.keyMethod == HlsDecryptor.Method.NONE) {
                AdFingerprintLibrary.Entry(fp, 0L, selection.digests[first + n], part.duration)
            } else {
                AdFingerprintStore.sample(fp ?: return@withContext null, part.url)
            }
        }
        val correction = AdCorrection.forFiles(
            original, indices, signatures.values.toList(), revision, entries.mapNotNullTo(mutableSetOf()) { it.digest },
        )
        currentCoroutineContext().ensureActive()
        if (!AdSkipService.recordManual(revision, entries, ::valid)) return@withContext null
        synchronized(marked) { marked[correction.startMs] = correction }
        correction
    }
}
