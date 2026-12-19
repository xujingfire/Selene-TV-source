package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** 只根据本片的证据删除。相邻切片、超时、抽帧失败均不能把中低置信度提升成广告。 */
internal object AdReview {
    const val MAX_CHECKS = 18
    const val MAX_PROBES = 3
    private const val MAX_HIDDEN_NEIGHBORS = 3

    enum class Timeout { CANDIDATES, PROBES }

    data class Result(val removed: Set<Int>, val timeout: Timeout?) {
        val timedOut get() = timeout != null
    }

    suspend fun decide(
        segments: List<HlsTimelineSegment>,
        ranges: List<AdTimeRange>,
        probes: List<Int> = emptyList(),
        timeoutMs: Long = 0,
        concurrency: Int = 3,
        probeTimeoutMs: Long = timeoutMs,
        check: suspend (Int) -> Boolean? = { null },
    ): Result {
        val candidates = mutableMapOf<Int, AdTimeRange>()
        for (range in ranges) {
            if (range.startSegmentIndex !in segments.indices ||
                range.endSegmentIndex !in range.startSegmentIndex..segments.lastIndex) continue
            for (index in range.startSegmentIndex..range.endSegmentIndex) {
                candidates[index] = range
            }
        }
        val verified = ConcurrentHashMap<Int, Boolean>()
        val anchors = probes.asSequence().filter { it in segments.indices && it !in candidates }
            .distinct().take(MAX_PROBES).toList()
        // 完整重复插播已由本地规则确认。保留它们在候选表中，避免隐藏抽查再次命中。
        val targets = candidates.entries
            .filter { !it.value.repeatedInsert && it.value.confidence != AdConfidence.LOW }
            .sortedBy { it.value.confidence != AdConfidence.MEDIUM }.take(MAX_CHECKS).map { it.key }
        val gate = Semaphore(concurrency)
        val attempted = mutableSetOf<Int>()
        suspend fun review(indices: List<Int>) = coroutineScope {
            // 在父协程中统一预留名额，避免并发超支或重复抽帧。
            indices.filter { attempted.size < MAX_CHECKS && attempted.add(it) }.map { index ->
                async {
                    gate.withPermit {
                        try {
                            currentCoroutineContext().ensureActive()
                            val verdict = check(index)
                            currentCoroutineContext().ensureActive()
                            if (verdict != null) verified[index] = verdict
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // 单片失效不影响其他切片的判定。
                        }
                    }
                }
            }.awaitAll()
        }
        suspend fun reviewProbes() {
            review(anchors)
            // 无标记插播仅从已确认的采样点向两侧探测，遇到正片或未知就停止。
            var edges = anchors.filter { verified[it] == true }.flatMap { listOf(it to -1, it to 1) }
            for (step in 1..MAX_HIDDEN_NEIGHBORS) {
                if (edges.isEmpty() || attempted.size >= MAX_CHECKS) break
                val next = edges.map { (i, dir) -> i + dir to dir }
                    .filter { (i, _) -> i in segments.indices && i !in candidates }
                review(next.map { it.first })
                edges = next.filter { (i, _) -> verified[i] == true }
            }
        }
        // 先处理清单里真正可疑的切片。抽查和邻片扩展只能用总时限内的剩余时间，
        // 避免可选抽查占用候选名额，或在候选已全部判否后触发原片回退提示。
        var stage = Timeout.CANDIDATES
        val complete = timeoutMs <= 0 || withTimeoutOrNull(timeoutMs) {
            if (targets.isNotEmpty()) review(targets)
            stage = Timeout.PROBES
            if (anchors.isEmpty() || attempted.size >= MAX_CHECKS) return@withTimeoutOrNull true
            withTimeoutOrNull(probeTimeoutMs) {
                reviewProbes()
                true
            } == true
        } == true

        val removed = mutableSetOf<Int>()
        for ((i, range) in candidates) {
            when (range.confidence) {
                AdConfidence.HIGH -> if (verified[i] != false) removed += i
                AdConfidence.MEDIUM -> if (verified[i] == true) removed += i
                AdConfidence.LOW -> Unit
            }
        }
        // 无结构证据至少需要两片连续命中，单个植入镜头/品牌特写不触发删除。
        fun hiddenHit(i: Int) = i !in candidates && verified[i] == true
        for (i in verified.keys) {
            if (hiddenHit(i) && (hiddenHit(i - 1) || hiddenHit(i + 1))) removed += i
        }

        // 多条规则一起命中时再检查总量，避免整集被拆成许多小段后大面积误删。
        val duration = segments.lastOrNull()?.endMs ?: 0L
        val removedMs = removed.sumOf { segments[it].endMs - segments[it].startMs }
        if (removedMs <= 0L || removedMs > duration / 5 || removedMs > 180_000L) removed.clear()
        return Result(removed, if (complete) null else stage)
    }
}
