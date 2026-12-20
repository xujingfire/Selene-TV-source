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

    /** 拖回重播时，同一段或重叠的跳过区间只扣一次。输入坐标为原片时间。 */
    internal fun withCut(startMs: Long, endMs: Long): AdTimeline {
        if (startMs < 0 || startMs >= endMs) return this
        val merged = mutableListOf<Cut>()
        for (cut in (cuts + Cut(startMs, endMs)).sortedBy { it.startMs }) {
            merged.appendCut(cut.startMs, cut.endMs)
        }
        return AdTimeline(merged)
    }

    /** 纠错后换源与保存净进度时计入这段正片，保留相邻已合并的其他剪辑点。 */
    internal fun restore(startMs: Long, endMs: Long): AdTimeline {
        if (startMs >= endMs) return this
        return AdTimeline(buildList {
            for (cut in cuts) {
                if (cut.endMs <= startMs || cut.startMs >= endMs) {
                    add(cut)
                } else {
                    if (cut.startMs < startMs) add(Cut(cut.startMs, startMs))
                    if (cut.endMs > endMs) add(Cut(endMs, cut.endMs))
                }
            }
        })
    }

    companion object {
        private fun MutableList<Cut>.appendCut(startMs: Long, endMs: Long) {
            val last = lastOrNull()
            if (last != null && last.endMs >= startMs) {
                this[lastIndex] = Cut(last.startMs, maxOf(last.endMs, endMs))
            } else {
                add(Cut(startMs, endMs))
            }
        }

        /** 只保留按时间合并的区间，避免缓存分片地址、签名和密钥。 */
        fun fromRemoved(segments: List<HlsTimelineSegment>, removed: Set<Int>): AdTimeline {
            if (removed.isEmpty()) return AdTimeline()
            val cuts = mutableListOf<Cut>()
            for (seg in segments) {
                if (seg.index !in removed || seg.endMs <= seg.startMs) continue
                cuts.appendCut(seg.startMs, seg.endMs)
            }
            return AdTimeline(cuts)
        }
    }
}
