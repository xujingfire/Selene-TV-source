package com.aitv.app.service

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** source 保留原始序号和密钥。start/end 属于预删后的实际播放时间轴。 */
internal class BufferedClip(val source: HlsTimelineSegment, val start: Long, val end: Long) {
    val url get() = source.url
    val duration get() = source.endMs - source.startMs
}

internal class SmartAdDetector(
    private val original: List<HlsTimelineSegment>,
    private val review: AdReview.Result,
    ranges: List<AdTimeRange>,
    timeline: AdTimeline,
    private val crossFilm: CrossFilmAds?,
    private val learning: AdRuleLearning?,
    private val revision: Int,
    private val cache: SmartSegmentCache,
    private val engine: AdRecognitionEngine,
    private val hidden: Boolean,
    private val playbackVision: Boolean = AppDataService.isPlaybackAdVisionEnabledSync(),
) {
    val clips = original.filterNot { it.index in review.removed }.map {
        BufferedClip(it, timeline.toFilteredMs(it.startMs), timeline.toFilteredMs(it.endMs))
    }
    class Skip(
        val range: AdTimeRange,
        val correction: AdCorrection?,
        val identities: List<Pair<Int, String>>,
    )

    private val decision = AdDecision(original, ranges, review)
    private val probeInterval = if (AppDataService.isLowRamDeviceSync()) 30_000L else 15_000L
    private val checked = mutableMapOf<Int, String>()
    private val matches = mutableMapOf<Int, AdRecognitionEngine.Evidence>()
    private val rejected = mutableMapOf<Int, AdFingerprint?>()
    private val failed = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val repeated = mutableSetOf<Int>()
    private val groups = crossFilm?.encryptedBreaks()?.takeIf { it.size >= 3 }.orEmpty()
    private val groupIndices = groups.flatten().toSet()
    private var changed = false
    private var skips = emptyList<Skip>()
    private val byOriginal = IntArray(original.size).apply {
        for ((i, clip) in clips.withIndex()) this[clip.source.index] = i
    }
    // 下一集预热只在片头窗口内读取完整缓存，不提前提交指纹或规则。
    suspend fun preload(window: IntRange) {
        if (!engine.useLibrary || review.exceedsLimit) return
        for (i in window) {
            currentCoroutineContext().ensureActive()
            val clip = clips[i]
            val index = clip.source.index
            if (index !in decision.candidates || index in decision.protected ||
                learning?.isProtected(index, original) == true) continue
            val digest = cache.digest(clip.url) ?: continue
            inspect(clip, digest, true)
        }
    }

    private suspend fun inspect(clip: BufferedClip, digest: String, permitVision: Boolean) {
        val index = clip.source.index
        try {
            engine.inspect(clip.source, digest, learning?.isAudit(index) == true, permitVision)
        } finally {
            // 暂时不可用的片不在每次进度回调重试。被取消的任务和内容变更允许重新检查。
            currentCoroutineContext().ensureActive()
            if (engine.lookup(clip.source, digest, learning?.isAudit(index) == true) == null &&
                cache.digest(clip.url) == digest) {
                failed[index] = digest
            }
        }
    }

    /** 摘要扫描不等待解码和网络。每次只交给工作协程一个最近的疑点。 */
    suspend fun scan(
        window: IntRange, delivered: Map<Int, String>, submit: (suspend () -> Unit) -> Unit,
    ): List<Skip> {
        if (review.exceedsLimit || !engine.useLibrary || decision.remainingMs < 1500L) return emptyList()
        val context = currentCoroutineContext()
        var scheduled = false
        for (i in window) {
            context.ensureActive()
            val clip = clips[i]
            val index = clip.source.index
            if (index in decision.protected) continue
            val digest = delivered[i] ?: cache.digest(clip.url) ?: continue
            if (checked[index] == digest) continue
            if (learning?.isProtected(index, original) == true) {
                decision.protected += index
                continue
            }
            val audit = learning?.isAudit(index) == true
            val hit = engine.lookup(clip.source, digest, audit)
            val probe = hidden && (index - 1 in matches || clip.start / probeInterval != clip.end / probeInterval)
            if (hit == null && failed[index] != digest && (index in decision.candidates || probe) &&
                cache.digest(clip.url) == digest &&
                ((playbackVision && engine.canRequestVision) || (!audit && AdFingerprintStore.hasDuration(clip.duration)))) {
                if (!scheduled) {
                    submit { inspect(clip, digest, playbackVision) }
                    scheduled = true
                }
                continue
            }
            if (digest != (delivered[i] ?: cache.digest(clip.url))) continue
            checked[index] = digest
            if (hit?.ad != null || index in matches || index in groupIndices) changed = true
            if (hit?.ad == true) {
                matches[index] = hit
                // 上一轮只比对过邻片摘要。抽样点稍后才命中时，让下一片获得独立抽帧机会。
                if (hidden && index + 1 !in matches) checked.remove(index + 1)
            } else matches.remove(index)
            if (hit?.ad == false) {
                val range = decision.candidates[index]
                if (range != null) decision.protected.addAll(range.startSegmentIndex..range.endSegmentIndex)
                decision.protected += index
                rejected[index] = hit.signature
            }
        }
        if (changed) {
            skips = confirmedSkips()
            changed = false
        }
        return skips
    }

    private fun confirmedSkips(): List<Skip> {
        if (groups.isNotEmpty()) findRepeats()
        val signatures = matches.mapNotNull { (i, e) -> e.signature?.let { i to it } }.toMap()
        val verified = matches.filterValues { it.fromAi }.keys.associateWith { true } +
            rejected.keys.associateWith { false }
        // 抽检需整段独立确认。仅结构重复或本地命中不得为正在抽检的旧规则背书。
        fun permitted(i: Int): Boolean {
            if (learning?.isAudit(i) != true) return true
            val range = decision.candidates[i] ?: return false
            return (range.startSegmentIndex..range.endSegmentIndex).all { verified[it] == true }
        }
        val selected = decision.confirmed(matches.keys, repeated, checked).filter(::permitted)
        val confirmed = if (verified.isEmpty()) selected else {
            val verdict = AdReview.Result(selected.toSet(), null, verified)
            val safe = learning?.reviewed(verdict, original) ?: verdict
            crossFilm?.reviewed(safe, learning)
            val samples = safe.removed.mapNotNull { i ->
                val fp = signatures[i]?.takeIf { verified[i] == true } ?: return@mapNotNull null
                val digest = checked[i]?.takeIf { original[i].keyMethod == HlsDecryptor.Method.NONE }
                AdFingerprintStore.sample(fp, original[i].url, digest)
            }
            AdSkipService.recordPlayback(revision, learning?.update(true), crossFilm?.pending,
                samples, rejected.values.filterNotNull())
            safe.removed.sorted()
        }
        return buildList {
            var n = 0
            while (n < confirmed.size) {
                val first = confirmed[n]
                while (n + 1 < confirmed.size && confirmed[n + 1] == confirmed[n] + 1) n++
                val last = confirmed[n++]
                val start = byOriginal[first]
                val end = byOriginal[last]
                val indices = first..last
                val range = AdTimeRange(clips[start].start, clips[end].end, "本机切片复核", start, end, AdConfidence.HIGH)
                val correction = learning?.corrections(original, AdReview.Result(indices.toSet(), null),
                    crossFilm?.candidates.orEmpty(), signatures, revision)?.singleOrNull()
                add(Skip(range, correction, indices.map { byOriginal[it] to checked.getValue(it) }))
            }
        }
    }

    /** 不按文件名或单个重复镜头跳过。只在本集生效，不由此训练跨片指纹。 */
    private fun findRepeats() {
        repeated.clear()
        val copies = mutableMapOf<List<Pair<String, Long>>, MutableList<IntRange>>()
        for (group in groups) {
            if (group.any { it !in checked || it in decision.protected || learning?.isAudit(it) == true }) continue
            val key = group.map { checked.getValue(it) to (original[it].endMs - original[it].startMs) }
            if (key.distinctBy { it.first }.size != key.size) continue
            copies.getOrPut(key) { mutableListOf() }.add(group)
        }
        for (same in copies.values) {
            if (same.size >= 3) same.forEach { repeated.addAll(it) }
        }
    }
}
