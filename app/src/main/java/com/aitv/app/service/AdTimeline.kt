package com.aitv.app.service

/** 保存的是原片位置。过滤后的接缝对应被移除区间结束的位置，续播不会重复上一帧。 */
class AdTimeline private constructor(private val cuts: List<Cut>) {
    constructor() : this(emptyList())

    private data class Cut(val startMs: Long, val endMs: Long)

    fun toOriginalMs(filteredMs: Long): Long {
        var position = filteredMs.coerceAtLeast(0L)
        for (cut in cuts) {
            if (position < cut.startMs) break
            position += cut.endMs - cut.startMs
        }
        return position
    }

    fun toFilteredMs(originalMs: Long): Long {
        var position = originalMs.coerceAtLeast(0L)
        for (cut in cuts) {
            if (originalMs <= cut.startMs) break
            // 原片进度落在广告中间时，定位到过滤后的接缝。
            position -= minOf(originalMs, cut.endMs) - cut.startMs
        }
        return position
    }

    companion object {
        /** 只保留按时间合并的区间，避免缓存分片地址、签名和密钥。 */
        fun fromRemoved(segments: List<HlsTimelineSegment>, removed: Set<Int>): AdTimeline {
            if (removed.isEmpty()) return AdTimeline()
            val cuts = mutableListOf<Cut>()
            for (seg in segments) {
                if (seg.index !in removed || seg.endMs <= seg.startMs) continue
                val last = cuts.lastOrNull()
                if (last != null && last.endMs == seg.startMs) {
                    cuts[cuts.lastIndex] = Cut(last.startMs, seg.endMs)
                } else {
                    cuts.add(Cut(seg.startMs, seg.endMs))
                }
            }
            return AdTimeline(cuts)
        }
    }
}
