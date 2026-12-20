package com.aitv.app.service

/** 未标记段的抽帧计划。摘要一直逐片检查，只有本地画面比对和可选的视觉请求需要抽样。 */
internal class HiddenAdProbes(
    segments: List<HlsTimelineSegment>,
    ranges: List<AdTimeRange>,
    lowRam: Boolean,
) {
    enum class Sample { LOCAL, VISION }

    private val duration = segments.lastOrNull()?.endMs ?: 0L
    private val localInterval = if (lowRam) 30_000L else 15_000L
    private val hints = HlsAdAnalyzer.hiddenProbeIndices(segments, 4, ranges).toSet()
    // 先给正式候选和命中后的相邻分片留出额度，再把其余抽查分散到整部影片。
    private val reserve = if (ranges.any { it.confidence == AdConfidence.MEDIUM }) 8 else 4
    private val slots = (AdReview.MAX_CHECKS - reserve - hints.size - 2).coerceAtLeast(1)
    private val visionInterval = maxOf(localInterval, duration / (slots + 1))

    fun sample(clip: HlsTimelineSegment, remaining: Int): Sample? {
        fun crosses(period: Long) = clip.startMs / period != clip.endMs / period
        // 第一轮尤其检查开场几秒后才出现的广告。编号中断等线索优先于定时抽样。
        val opening = clip.startMs < 15_000 && crosses(7_500L)
        val clue = opening || clip.index in hints
        val periodic = clip.endMs < duration && crosses(visionInterval)
        if (remaining > reserve && (clue || periodic)) return Sample.VISION
        val nearEdge = clip.startMs < 30_000 || duration - clip.endMs < 30_000
        val interval = if (nearEdge) localInterval / 2 else localInterval
        return if (clue || crosses(interval)) Sample.LOCAL else null
    }
}
