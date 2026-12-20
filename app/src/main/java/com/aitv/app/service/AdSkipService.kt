package com.aitv.app.service

import android.util.Log
import com.aitv.app.server.LocalM3u8Server
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class AdSkipFailure(val message: String) {
    LOAD_TIMEOUT("广告过滤超时，播放列表加载过慢，已播放原片"),
    LOAD_FAILED("广告过滤未能加载播放列表，已播放原片"),
    INVALID_PLAYLIST("广告过滤未能解析播放列表，已播放原片"),
    UNSUPPORTED("此播放列表暂不支持广告过滤，已播放原片"),
    REVIEW_TIMEOUT("广告复核超时，已播放原片"),
    PREPARE_TIMEOUT("广告过滤处理超时，已播放原片"),
    REWRITE("过滤后的播放列表校验失败，已播放原片"),
    LOCAL_SERVER("本地播放列表服务启动失败，已播放原片"),
    INTERNAL("广告过滤出错，已播放原片"),
}

data class PreparedPlayUrl(
    val playUrl: String,
    val removedSegmentCount: Int = 0,
    val removedRangeCount: Int = 0,
    val removedDurationMs: Long = 0L,
    val timeline: AdTimeline = AdTimeline(),
    val originalDurationMs: Long = 0L,
    val failure: AdSkipFailure? = null,
    internal val reviewTimedOut: Boolean = false,
    internal val corrections: List<AdCorrection> = emptyList(),
)

/** 点播列表预处理。播放和下一集预分析共享同一份限时缓存，取消时绝不发布未完成的列表。 */
object AdSkipService {
    private const val MIN_SKIP_REMAINING_MS = 1_500L
    private const val SKIP_LEAD_MARGIN_MS = 300L
    internal const val PRE_SKIP_LEAD_MS = 600L
    internal const val REARM_BEFORE_START_MS = 3_000L
    private const val ANALYSIS_MS = 3_000L
    private const val FOREGROUND_REVIEW_MS = 8_000L
    private const val FOREGROUND_PROBE_MS = 2_800L
    private const val BACKGROUND_REVIEW_MS = 12_000L
    private val DIRECT_VIDEO_EXTS = listOf(".mp4", ".mkv", ".avi", ".flv", ".mov", ".webm")
    private val loader by lazy { AdPlaylistLoader(MediaHttp.httpClient) }

    private sealed interface Sample {
        class LocalMatch(val signature: AdFingerprint) : Sample
        class Vision(val jpeg: String, val signature: AdFingerprint?) : Sample
    }

    private class Samples {
        val confirmed = mutableListOf<AdFingerprintLibrary.Entry>()
        val rejected = mutableListOf<AdFingerprint>()
    }

    private class CacheEntry(
        val value: PreparedPlayUrl,
        val titleDigest: String?,
        var pending: CrossFilmAds.Update?,
        var rules: AdRuleLearning.Update?,
        var samples: Samples?,
    ) {
        val createdNanos = System.nanoTime()
        private var breakVersion = pending?.version
        private var ruleVersion = rules?.version
        private val expiresAt = minOf(rules?.expiresAt ?: Long.MAX_VALUE, pending?.expiresAt ?: Long.MAX_VALUE)

        fun current(title: String?) = title == titleDigest &&
            (breakVersion == null || breakVersion == AdFingerprintStore.breaks.version) &&
            (ruleVersion == null || ruleVersion == AdFingerprintStore.rules.version) &&
            System.currentTimeMillis() < expiresAt

        // 预分析只读。不同地址的下载可以并发，前台提交证据、手动纠错和清空互斥。
        fun record(revision: Int): Boolean = synchronized(writes) {
            fun valid() = generation.get() == revision
            if (!valid()) return false
            val fresh = current(titleDigest)
            val nextRules = rules?.let {
                AdFingerprintStore.rules.rememberAll(if (fresh) it.observations else emptyList(), it.rejected,
                    it.version, ::valid)
            }
            val nextBreaks = pending?.let {
                AdFingerprintStore.breaks.rememberAll(
                    if (fresh) it.observations else emptyList(), it.rejected, it.version, ::valid)
            }
            // 过期任务只写反证，绝不能用新版本号或空版本重新认证旧清单。
            if (!fresh || !valid() || (rules != null && nextRules == null) ||
                (pending != null && nextBreaks == null)) return false
            if (rules != null) ruleVersion = nextRules
            if (pending != null) breakVersion = nextBreaks
            samples?.let {
                AdFingerprintStore.rememberSamples(it.confirmed, ::valid)
                AdFingerprintStore.forget(it.rejected)
            }
            samples = null
            rules = null
            pending = null
            true
        }
    }
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > 16
    }
    private val locks = Array(32) { Mutex() }
    private val writes = Any()
    private val generation = AtomicInteger()
    private val requestIds = AtomicInteger()

    internal fun isDirectVideoUrl(url: String): Boolean {
        val path = url.trim().substringBefore('?').substringBefore('#').lowercase()
        return DIRECT_VIDEO_EXTS.any { path.endsWith(it) }
    }

    internal fun invalidate() = synchronized(cache) {
        generation.incrementAndGet()
        cache.clear()
    }

    suspend fun clearFingerprints() = withContext(Dispatchers.IO) {
        synchronized(writes) {
            invalidate()
            AdFingerprintStore.clear()
        }
    }

    suspend fun clearLearnedRules() = withContext(Dispatchers.IO) {
        synchronized(writes) {
            invalidate()
            AdFingerprintStore.rules.clear()
        }
    }

    internal suspend fun reportFalsePositive(correction: AdCorrection): Boolean = withContext(Dispatchers.IO) {
        synchronized(writes) {
            if (generation.get() != correction.revision || correction.rejected.isEmpty()) return@synchronized false
            invalidate()
            AdFingerprintStore.rules.rememberAll(emptyList(), correction.rejected)
            AdFingerprintStore.breaks.rememberAll(emptyList(), correction.fingerprints)
            AdFingerprintStore.forget(correction.signatures)
            true
        }
    }

    suspend fun prefetch(playUrl: String, title: String = "") {
        if (AppDataService.isAdPrefetchEnabledSync()) prepare(playUrl, title, background = true)
    }

    suspend fun prepareAdFreePlayUrl(playUrl: String, title: String = ""): PreparedPlayUrl =
        prepare(playUrl, title, background = false)

    private suspend fun prepare(playUrl: String, title: String, background: Boolean): PreparedPlayUrl = withContext(Dispatchers.IO) {
        val original = PreparedPlayUrl(playUrl)
        val started = System.nanoTime()
        val id = requestIds.incrementAndGet()
        fun trace(event: String) {
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            // 只记录内部编号、阶段、耗时和结果，绝不输出 URL、签名或异常原文。
            runCatching { Log.i("AdSkipService", "id=$id prefetch=$background elapsedMs=$elapsed $event") }
        }
        if (playUrl.isBlank() || isDirectVideoUrl(playUrl) || !AppDataService.isAutoSkipAdEnabledSync()) {
            trace("stage=skip reason=disabled_or_direct")
            return@withContext original
        }
        val revision = generation.get()
        val titleDigest = if (AppDataService.isAdFingerprintEnabledSync()) CrossFilmAds.titleDigest(title) else null
        val lock = locks[playUrl.hashCode().and(Int.MAX_VALUE) % locks.size]
        trace("stage=start")
        val result = try {
            // 主清单重试成功后，仍须留足子清单加载、分析、复核与重写的时间。
            val reviewMs = if (background) BACKGROUND_REVIEW_MS else FOREGROUND_REVIEW_MS
            withTimeoutOrNull(AdPlaylistLoader.MAX_LOAD_MS + ANALYSIS_MS + reviewMs) {
                lock.withLock {
                    if (generation.get() != revision) return@withLock original
                    val cached = synchronized(cache) { cache[playUrl] }
                    if (cached != null && cached.current(titleDigest)) {
                        val value = cached.value
                        val filtered = value.removedSegmentCount > 0
                        val ttl = if (filtered) TimeUnit.MINUTES.toNanos(90) else TimeUnit.SECONDS.toNanos(60)
                        if (System.nanoTime() - cached.createdNanos < ttl &&
                            (!filtered || LocalM3u8Server.isEntryActive(value.playUrl))) {
                            currentCoroutineContext().ensureActive()
                            if (background || cached.record(revision)) {
                                if (generation.get() != revision) return@withLock original
                                trace("stage=cache hit=true")
                                return@withLock value
                            }
                            synchronized(cache) { cache.remove(playUrl) }
                        }
                    }
                    trace("stage=load")
                    val media = when (val load = loader.load(playUrl, ::trace)) {
                        is PlaylistLoad.Failed -> return@withLock original.copy(failure = load.failure)
                        is PlaylistLoad.Media -> load
                    }
                    currentCoroutineContext().ensureActive()
                    val crossFilm = titleDigest?.let { CrossFilmAds(it, AdFingerprintStore.breaks) }
                    val learning = if (AppDataService.isAdFingerprintEnabledSync() && AppDataService.isAdRuleLearningEnabledSync()) {
                        AdRuleLearning(AdFingerprintStore.rules, canAudit = AppDataService.hasAiVisionConfigSync())
                    } else null
                    val samples = Samples()
                    val prepared = filter(media, original, background, revision, crossFilm, learning, samples, ::trace)
                    currentCoroutineContext().ensureActive()
                    val complete = prepared.failure == null && !prepared.reviewTimedOut
                    // 即使另一个切片或可选抽查超时，已经明确判否的记录也要撤销。
                    val update = crossFilm?.pending?.let { if (complete) it else it.copy(observations = emptyList()) }
                    if (!complete) samples.confirmed.clear()
                    val entry = CacheEntry(prepared, titleDigest, update, learning?.update(complete), samples)
                    val current = if (background) entry.current(titleDigest) else entry.record(revision)
                    currentCoroutineContext().ensureActive()
                    synchronized(cache) {
                        if (generation.get() != revision) return@withLock original
                        if ((!current || !entry.current(titleDigest)) && prepared.removedSegmentCount > 0) return@withLock original
                        // 抽查超时可以静默起播，但不能用未完成的预分析覆盖下次正式复核。
                        if (complete && current) cache[playUrl] = entry
                        prepared
                    }
                }
            } ?: original.copy(failure = AdSkipFailure.PREPARE_TIMEOUT)
        } catch (e: CancellationException) {
            trace("stage=cancel")
            throw e
        } catch (e: Exception) {
            trace("stage=error type=${e.javaClass.simpleName}")
            original.copy(failure = AdSkipFailure.INTERNAL)
        }
        trace("stage=finish failure=${result.failure ?: "none"} removed=${result.removedSegmentCount} " +
            "ranges=${result.removedRangeCount} durationMs=${result.removedDurationMs}")
        result
    }

    private suspend fun filter(
        media: PlaylistLoad.Media,
        original: PreparedPlayUrl,
        background: Boolean,
        revision: Int,
        crossFilm: CrossFilmAds?,
        learning: AdRuleLearning?,
        changes: Samples,
        trace: (String) -> Unit,
    ): PreparedPlayUrl {
        val url = media.url
        val text = media.content
        val analysisStarted = System.nanoTime()
        val report = HlsAdAnalyzer.analyze(text, url, crossFilm?.candidates, learning?.mainDirectories)
        val suspected = report.suspectedAdRanges
        trace("stage=analyze tookMs=${adElapsedMs(analysisStarted)} segments=${report.totalSegments} candidates=${suspected.size} " +
            "repeated=${suspected.count { it.repeatedInsert }}")
        currentCoroutineContext().ensureActive()
        val hasAi = AppDataService.hasAiVisionConfigSync()
        val useLibrary = AppDataService.isAdFingerprintEnabledSync()
        val canCheck = hasAi || (useLibrary && AdFingerprintStore.hasEntries())
        val probe = canCheck && AppDataService.isHiddenAdProbeEnabledSync()
        if (!probe && suspected.none { it.confidence != AdConfidence.LOW }) {
            trace("stage=skip reason=no_candidates")
            return original
        }

        val segments = adStep("timeline", trace) { HlsAdAnalyzer.parseTimelineSegments(text, url) }
        if (segments.isEmpty() || segments.any { it.endMs <= it.startMs }) {
            return original.copy(failure = AdSkipFailure.INVALID_PLAYLIST)
        }
        val safe = learning?.protect(suspected, segments) ?: suspected
        val ranges = crossFilm?.applyTo(safe, segments, learning) ?: safe
        if (crossFilm != null) trace("stage=cross_film candidates=${crossFilm.candidates.size} hits=${crossFilm.hits}")
        if (learning != null) {
            val protected = safe.indices.count { safe[it] !== suspected[it] }
            trace("stage=rules hits=${learning.hits} audits=${learning.audits} " +
                "mainDirs=${learning.mainDirectories.size} protected=$protected")
        }
        val probes = if (probe) HlsAdAnalyzer.hiddenProbeIndices(segments, AdReview.MAX_PROBES, ranges) else emptyList()
        val lowRam = AppDataService.isLowRamDeviceSync()
        val clips = FrameWatermarkDetector.newAdSegmentLoader(lowRam)
        val vision = ConcurrentHashMap<Int, AdFingerprint>()
        val matched = ConcurrentHashMap<Int, AdFingerprint>()
        val samples = AtomicInteger()
        val hits = AtomicInteger()
        val requests = AtomicInteger()
        val budget = when {
            !canCheck -> 0L
            background -> BACKGROUND_REVIEW_MS
            else -> FOREGROUND_REVIEW_MS
        }
        val reviewStarted = System.nanoTime()
        val review = AdReview.decide(
            segments, ranges, probes, budget,
            concurrency = if (background) 1 else 3,
            probeTimeoutMs = if (background) budget else FOREGROUND_PROBE_MS,
            priority = learning?.priority.orEmpty(),
        ) { index ->
            if (learning?.isProtected(index, segments) == true) return@decide null
            val segment = segments[index]
            val duration = segment.endMs - segment.startMs
            if (!hasAi && !AdFingerprintStore.hasDuration(duration)) return@decide null
            samples.incrementAndGet()
            fun log(event: String) = trace("$event index=$index")
            val sample = FrameWatermarkDetector.sampleAdSegment(segment, clips, lowRam, ::log) { frames, bytes ->
                val signature = if (useLibrary) {
                    adStep("fingerprint", ::log) {
                        AdFingerprint.create(frames, duration) {
                            adStep("audio", ::log) { AdFingerprint.audioFromSegment(bytes) }
                        }
                    }
                } else null
                when {
                    signature != null && learning?.isAudit(index) != true &&
                        AdFingerprintStore.match(signature) -> Sample.LocalMatch(signature)
                    hasAi -> Sample.Vision(adStep("jpeg", ::log) { AiVisionService.encodeAdSegment(frames) }, signature)
                    else -> null
                }
            } ?: return@decide null
            currentCoroutineContext().ensureActive()
            if (generation.get() != revision) return@decide null
            when (sample) {
                is Sample.LocalMatch -> {
                    matched[index] = sample.signature
                    log("stage=match result=hit")
                    hits.incrementAndGet()
                    true
                }
                is Sample.Vision -> {
                    requests.incrementAndGet()
                    val ad = adStep("ai", ::log) { AiVisionService.isAdSegment(sample.jpeg) }
                    currentCoroutineContext().ensureActive()
                    if (ad != null && sample.signature != null) vision[index] = sample.signature
                    ad
                }
            }
        }
        val reviewMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reviewStarted)
        val result = learning?.reviewed(review, segments, matched.keys) ?: review
        crossFilm?.reviewed(result, learning)
        // 抽检绕开了旧画面指纹。若旧指纹与本次明确的正片判定冲突，一并撤销。
        for ((index, signature) in vision) {
            if (learning?.isAudit(index) == true && result.verified[index] == false) changes.rejected += signature
        }
        trace("stage=review tookMs=$reviewMs budgetMs=$budget probes=${probes.size} lowRam=$lowRam " +
            "samples=${samples.get()} localHits=${hits.get()} " +
            "aiAttempts=${requests.get()} reviewTimeout=${result.timedOut} timeoutStage=${result.timeout ?: "none"} " +
            "removed=${result.removed.size}")
        if (result.removed.isEmpty()) {
            return original.copy(
                failure = if (result.timeout == AdReview.Timeout.CANDIDATES) AdSkipFailure.REVIEW_TIMEOUT else null,
                reviewTimedOut = result.timedOut,
            )
        }
        currentCoroutineContext().ensureActive()
        val rewriteStarted = System.nanoTime()
        val stripped = HlsAdAnalyzer.stripSegments(text, url, result.removed)
        if (stripped.removedSegmentCount != result.removed.size) return original.copy(failure = AdSkipFailure.REWRITE)
        trace("stage=rewrite tookMs=${adElapsedMs(rewriteStarted)} ranges=${stripped.removedRangeCount}")
        currentCoroutineContext().ensureActive()
        val localUrl = LocalM3u8Server.register(stripped.playlist)
            ?: return original.copy(failure = AdSkipFailure.LOCAL_SERVER)
        // 仅保存通过三帧复核且最终确实过滤的样本。规则命中、单个隐藏疑点、指纹命中均不学习。
        vision.filterKeys { it in result.removed && result.verified[it] == true }.mapTo(changes.confirmed) { (index, fp) ->
            AdFingerprintStore.sample(fp, segments[index].url)
        }
        return PreparedPlayUrl(
            localUrl, stripped.removedSegmentCount, stripped.removedRangeCount, stripped.removedDurationMs,
            AdTimeline.fromRemoved(segments, result.removed), segments.last().endMs,
            reviewTimedOut = result.timedOut,
            corrections = learning?.corrections(segments, result, crossFilm?.candidates.orEmpty(),
                matched + vision, revision).orEmpty(),
        )
    }

    /**
     * 当播放进度回退到已跳过广告起点前超过 [REARM_BEFORE_START_MS] 时重新布防，
     * 使得用户拖回重看时再次播到广告仍会自动跳过。
     */
    fun rearmSkippedRanges(skippedStartTimesMs: MutableSet<Long>, positionMs: Long) {
        if (skippedStartTimesMs.isEmpty()) return
        skippedStartTimesMs.removeAll { startMs -> positionMs < startMs - REARM_BEFORE_START_MS }
    }

    fun pickAdRangeToSkip(
        ranges: List<AdTimeRange>,
        positionMs: Long,
        durationMs: Long,
        skippedStartTimesMs: Set<Long>,
    ): AdTimeRange? {
        for (range in ranges) {
            if (range.endMs <= range.startMs) continue
            if (range.endMs - range.startMs < MIN_SKIP_REMAINING_MS) continue
            if (range.startMs in skippedStartTimesMs) continue
            val triggerStart = (range.startMs - PRE_SKIP_LEAD_MS).coerceAtLeast(0L)
            val effectiveEnd = if (durationMs > 0L) minOf(range.endMs, durationMs) else range.endMs
            if (positionMs in triggerStart until effectiveEnd &&
                effectiveEnd - positionMs >= MIN_SKIP_REMAINING_MS
            ) {
                return range
            }
        }
        return null
    }

    fun computeSkipTargetMs(range: AdTimeRange, durationMs: Long): Long {
        val raw = range.endMs + SKIP_LEAD_MARGIN_MS
        return if (durationMs > 0L) minOf(raw, durationMs) else raw
    }

    fun formatSkipMessage(range: AdTimeRange, currentPositionMs: Long): String {
        val effectiveStart = maxOf(currentPositionMs, range.startMs)
        val sec = ((range.endMs - effectiveStart).coerceAtLeast(1000L) + 500L) / 1000L
        return "已自动跳过插播广告 ${sec}s"
    }

}
