package com.aitv.app.service

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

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
    internal val manual = ManualAdMarker(original, ranges, clips, cache, engine, learning, revision)
    class Skip(
        val range: AdTimeRange,
        val correction: AdCorrection?,
        val identities: List<Pair<Int, String>>,
    )

    private val decision = AdDecision(original, ranges, review)
    val remainingMs get() = decision.remainingMs
    private val probes = if (hidden) HiddenAdProbes(original, ranges, AppDataService.isLowRamDeviceSync()) else null
    private var manualVersion = AdFingerprintStore.manualVersion
    private val checked = mutableMapOf<Int, String>()
    private val matches = mutableMapOf<Int, AdRecognitionEngine.Evidence>()
    private val rejected = mutableMapOf<Int, AdFingerprint?>()
    private val failed = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val repeated = mutableSetOf<Int>()
    private val groups = crossFilm?.bufferedBreaks()?.takeIf { breaks -> breaks.count { !it.lookupOnly } >= 3 }.orEmpty()
    private val groupIndices = groups.flatMapTo(mutableSetOf()) { it.indices }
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
            inspect(clip, digest, decision.candidates[index]?.confidence != AdConfidence.LOW)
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
        val version = AdFingerprintStore.manualVersion
        if (version != manualVersion) {
            // 本集或另一集新标记的广告可能已做过无结果的摘要扫描。
            checked.clear()
            matches.clear()
            failed.clear()
            changed = true
            manualVersion = version
        }
        var queued: (suspend () -> Unit)? = null
        var priority = Int.MAX_VALUE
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
            if (hit == null && failed[index] != digest) {
                val candidate = decision.candidates[index]
                val adjacent = hidden && candidate == null && (index - 1 in matches || index + 1 in matches)
                val probe = if (candidate == null) probes?.sample(clip.source, engine.remainingVisionChecks) else null
                val vision = playbackVision && engine.canRequestVision && (adjacent ||
                    probe == HiddenAdProbes.Sample.VISION || candidate?.let { it.confidence != AdConfidence.LOW } == true)
                if ((candidate != null || adjacent || probe != null) &&
                    (vision || (!audit && AdFingerprintStore.hasDuration(clip.duration))) &&
                    cache.digest(clip.url) == digest
                ) {
                    // 每轮最多一次本地解码。先处理候选与已命中片两侧，再做普通抽查。
                    val rank = when {
                        audit || learning?.priority?.contains(index) == true -> 0
                        adjacent || (candidate != null && candidate.confidence != AdConfidence.LOW) -> 1
                        candidate != null || probe == HiddenAdProbes.Sample.VISION -> 2
                        else -> 3
                    }
                    if (rank < priority) {
                        queued = { inspect(clip, digest, vision) }
                        priority = rank
                    }
                    continue
                }
            }
            if (digest != (delivered[i] ?: cache.digest(clip.url))) continue
            checked[index] = digest
            if (hit?.ad != null || index in matches || index in groupIndices) changed = true
            if (hit?.ad == true) {
                matches[index] = hit
                // 上一轮可能只比对过邻片摘要。抽样点稍后命中时，两侧都要有独立抽帧机会。
                if (hidden) {
                    if (index - 1 !in matches && index - 1 !in decision.candidates) checked.remove(index - 1)
                    if (index + 1 !in matches && index + 1 !in decision.candidates) checked.remove(index + 1)
                }
            } else matches.remove(index)
            if (hit?.ad == false) {
                val range = decision.candidates[index]
                if (range != null) decision.protected.addAll(range.startSegmentIndex..range.endSegmentIndex)
                decision.protected += index
                rejected[index] = hit.signature
            }
        }
        queued?.let { submit(it) }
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
        val marked = matches.filterValues { it.manual }.keys
        val selected = decision.confirmed(matches.keys, repeated, checked, marked).filter(::permitted)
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
                val correction = if (indices.any { it in marked }) {
                    AdCorrection.forFiles(
                        original, indices, indices.mapNotNull { signatures[it] }, revision,
                        indices.mapNotNullTo(mutableSetOf()) {
                            if (original[it].keyMethod == HlsDecryptor.Method.NONE) checked[it] else null
                        },
                    )
                } else learning?.corrections(original, AdReview.Result(indices.toSet(), null),
                    crossFilm?.candidates.orEmpty(), signatures, revision, checked)?.singleOrNull()
                add(Skip(range, correction, indices.map { byOriginal[it] to checked.getValue(it) }))
            }
        }
    }

    /** 不按文件名或单个重复镜头跳过。只在本集生效，不由此训练跨片指纹。 */
    private fun findRepeats() {
        repeated.clear()
        val copies = mutableMapOf<List<String>, MutableList<CrossFilmAds.BufferedBreak>>()
        for (group in groups) {
            if (group.indices.any { it !in checked || it in decision.protected || learning?.isAudit(it) == true }) continue
            val key = group.indices.map { checked.getValue(it) }
            if (key.distinct().size != key.size) continue
            copies.getOrPut(key) { mutableListOf() }.add(group)
        }
        // 完整内容和次序均相同，才容忍清单四舍五入造成的毫秒差。首尾可以跟随，不能凑票。
        fun sameTiming(first: IntRange, other: IntRange): Boolean {
            fun duration(i: Int) = original[i].endMs - original[i].startMs
            val total = original[first.last].endMs - original[first.first].startMs
            val otherTotal = original[other.last].endMs - original[other.first].startMs
            return abs(total - otherTotal) <= 2 && first.all {
                abs(duration(it) - duration(other.first + it - first.first)) <= 2
            }
        }
        for (same in copies.values) {
            if (same.count { !it.lookupOnly } < 3) continue
            for (anchor in same) {
                if (anchor.lookupOnly) continue
                val complete = same.filter { sameTiming(anchor.indices, it.indices) }
                if (complete.count { !it.lookupOnly } >= 3) complete.forEach { repeated.addAll(it.indices) }
            }
        }
    }
}
