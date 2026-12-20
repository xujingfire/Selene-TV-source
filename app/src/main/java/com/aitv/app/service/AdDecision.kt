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
            // 弱线索不在起播时发送复核，播放中仍可核对已知指纹。明确反证在两个阶段都受保护。
            if (range.protectedContent || (review == null && range.confidence == AdConfidence.LOW) ||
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
    fun confirmed(
        matches: Set<Int>,
        repeated: Set<Int>,
        checked: Map<Int, String>,
        manual: Set<Int> = emptySet(),
    ): List<Int> = select(matches, repeated, checked, manual).orEmpty().sorted()

    private fun select(
        matches: Set<Int>,
        direct: Collection<Int>,
        checked: Map<Int, String>?,
        manual: Set<Int> = emptySet(),
    ): Set<Int>? {
        fun eligible(i: Int) = i in segments.indices && i !in protected &&
            (checked == null || i in checked)
        // 弱线索与隐藏广告都须相邻双片命中，不能借用另一个候选段的证据。
        fun neighbor(i: Int, other: Int) = other in matches && candidates[i] === candidates[other] && eligible(other) &&
            (checked == null || checked[i] != checked[other])

        val selected = direct.filterTo(mutableSetOf()) { eligible(it) && candidates[it]?.confidence != AdConfidence.LOW }
        // 用户亲自标注的完整切片摘要命中可以独立使用，仍需通过正片与时长保护。
        manual.filterTo(selected, ::eligible)
        for (i in matches) {
            val strong = i in candidates && candidates.getValue(i).confidence != AdConfidence.LOW
            if (eligible(i) && (strong || neighbor(i, i - 1) || neighbor(i, i + 1))) selected += i
        }
        if (selected.isEmpty()) return selected
        if (selected.any { duration(it) <= 0 }) return null
        if (selected.sumOf(::duration) <= remainingMs) return selected

        // 不能为凑够上限截掉半段，也不能因最后多了一段让先前确认的整部影片回退。
        // 明确路径及内容确认优先于结构推断，补认的开场副本最后计入。
        val runs = mutableListOf<IntRange>()
        var start = -1
        var end = -1
        for (i in selected.sorted()) {
            if (start < 0 || i != end + 1 || candidates[i] !== candidates[end]) {
                if (start >= 0) runs += start..end
                start = i
            }
            end = i
        }
        runs += start..end
        runs.sortBy { run ->
            val range = candidates[run.first]
            when {
                range?.openingCopy == true -> 2
                range?.repeatedInsert == true -> 1
                else -> 0
            }
        }
        var budget = remainingMs
        val kept = mutableSetOf<Int>()
        for (run in runs) {
            val ms = run.sumOf(::duration)
            if (ms > budget) continue
            kept.addAll(run)
            budget -= ms
        }
        return kept.ifEmpty { null }
    }
}
