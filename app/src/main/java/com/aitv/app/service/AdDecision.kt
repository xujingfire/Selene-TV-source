package com.aitv.app.service

/** 起播前与播放中均按原始切片序号判定。只索引候选区间，证据变化时只检查命中的位置。 */
internal class AdDecision(
    private val segments: List<HlsTimelineSegment>,
    ranges: List<AdTimeRange>,
    review: AdReview.Result? = null,
) {
    val candidates: Map<Int, AdTimeRange>
    val disjoint: Boolean
    val protected = mutableSetOf<Int>()
    val remainingMs: Long

    init {
        val indexed = mutableMapOf<Int, AdTimeRange>()
        var valid = true
        for (range in ranges) {
            val start = range.startSegmentIndex
            val end = range.endSegmentIndex
            if (start !in segments.indices || end !in start..segments.lastIndex) {
                valid = false
                continue
            }
            val indices = start..end
            // 播放中不能用新命中推翻预审对同一候选段的正片判定。
            if (range.confidence == AdConfidence.LOW ||
                (review != null && indices.any { review.verified[it] == false })
            ) protected.addAll(indices)
            for (i in indices) if (indexed.put(i, range) != null) valid = false
        }
        candidates = indexed
        disjoint = valid
        val limit = minOf(180_000L, (segments.lastOrNull()?.endMs ?: 0L) / 5)
        if (review == null) {
            remainingMs = limit
        } else {
            for ((i, verdict) in review.verified) if (!verdict) protected += i
            protected += review.removed
            remainingMs = if (review.exceedsLimit) 0L else limit - review.removed.sumOf { duration(it) }
        }
    }

    private fun duration(i: Int) = segments[i].endMs - segments[i].startMs

    /** 仅起播前的 HIGH 允许凭结构预删，明确否决始终优先。null 表示超出总量保护。 */
    fun preflight(verified: Map<Int, Boolean>): Set<Int>? {
        val high = candidates.keys.filter { i ->
            candidates.getValue(i).confidence == AdConfidence.HIGH && verified[i] != false
        }
        return select(verified.filterValues { it }.keys, high, null)
    }

    /** 播放中只接受有内容摘要的实证，预删部分已扣除，不再计入跳过区间。 */
    fun confirmed(matches: Set<Int>, repeated: Set<Int>, checked: Map<Int, String>): List<Int> =
        select(matches, repeated, checked).orEmpty().sorted()

    private fun select(
        matches: Set<Int>,
        direct: Collection<Int>,
        checked: Map<Int, String>?,
    ): Set<Int>? {
        fun eligible(i: Int) = i in segments.indices && i !in protected &&
            (checked == null || i in checked)
        // 隐藏广告须有两个相邻、各自命中的切片。播放中还要求两份文件的摘要不同。
        fun neighbor(i: Int, other: Int) = other in matches && other !in candidates && eligible(other) &&
            (checked == null || checked[i] != checked[other])

        val selected = direct.filterTo(mutableSetOf()) { eligible(it) }
        for (i in matches) {
            if (eligible(i) && (i in candidates || neighbor(i, i - 1) || neighbor(i, i + 1))) selected += i
        }
        var budget = remainingMs
        for (i in selected) {
            val ms = duration(i)
            if (ms !in 1L..budget) return null
            budget -= ms
        }
        return selected
    }
}
