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
        data object LocalMatch : Sample
        class Vision(val jpeg: String, val signature: AdFingerprint?) : Sample
    }

    private data class CacheEntry(val value: PreparedPlayUrl, val createdNanos: Long = System.nanoTime())
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > 16
    }
    private val locks = Array(32) { Mutex() }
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
        invalidate()
        AdFingerprintStore.clear()
    }

    suspend fun prefetch(playUrl: String) {
        if (AppDataService.isAdPrefetchEnabledSync()) prepare(playUrl, background = true)
    }

    suspend fun prepareAdFreePlayUrl(playUrl: String): PreparedPlayUrl = prepare(playUrl, background = false)

    private suspend fun prepare(playUrl: String, background: Boolean): PreparedPlayUrl = withContext(Dispatchers.IO) {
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
        val lock = locks[playUrl.hashCode().and(Int.MAX_VALUE) % locks.size]
        trace("stage=start")
        val result = try {
            // 主清单重试成功后，仍须留足子清单加载、分析、复核与重写的时间。
            val reviewMs = if (background) BACKGROUND_REVIEW_MS else FOREGROUND_REVIEW_MS
            withTimeoutOrNull(AdPlaylistLoader.MAX_LOAD_MS + ANALYSIS_MS + reviewMs) {
                lock.withLock {
                    if (generation.get() != revision) return@withLock original
                    val cached = synchronized(cache) { cache[playUrl] }
                    if (cached != null) {
                        val value = cached.value
                        val filtered = value.removedSegmentCount > 0
                        val ttl = if (filtered) TimeUnit.MINUTES.toNanos(90) else TimeUnit.SECONDS.toNanos(60)
                        if (System.nanoTime() - cached.createdNanos < ttl &&
                            (!filtered || LocalM3u8Server.isEntryActive(value.playUrl))) {
                            trace("stage=cache hit=true")
                            return@withLock value
                        }
                    }
                    trace("stage=load")
                    val media = when (val load = loader.load(playUrl, ::trace)) {
                        is PlaylistLoad.Failed -> return@withLock original.copy(failure = load.failure)
                        is PlaylistLoad.Media -> load
                    }
                    currentCoroutineContext().ensureActive()
                    val prepared = filter(media, original, background, revision, ::trace)
                    currentCoroutineContext().ensureActive()
                    synchronized(cache) {
                        if (generation.get() != revision) return@withLock original
                        // 抽查超时可以静默起播，但不能用未完成的预分析覆盖下次正式复核。
                        if (prepared.failure == null && !prepared.reviewTimedOut) cache[playUrl] = CacheEntry(prepared)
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
        trace: (String) -> Unit,
    ): PreparedPlayUrl {
        val url = media.url
        val text = media.content
        val analysisStarted = System.nanoTime()
        val report = HlsAdAnalyzer.analyze(text, url)
        val ranges = report.suspectedAdRanges
        trace("stage=analyze tookMs=${adElapsedMs(analysisStarted)} segments=${report.totalSegments} candidates=${ranges.size} " +
            "repeated=${ranges.count { it.repeatedInsert }}")
        currentCoroutineContext().ensureActive()
        val hasAi = AppDataService.hasAiVisionConfigSync()
        val useLibrary = AppDataService.isAdFingerprintEnabledSync()
        val canCheck = hasAi || (useLibrary && AdFingerprintStore.hasEntries())
        val probe = canCheck && AppDataService.isHiddenAdProbeEnabledSync()
        if (!probe && ranges.none { it.confidence != AdConfidence.LOW }) {
            trace("stage=skip reason=no_candidates")
            return original
        }

        val segments = adStep("timeline", trace) { HlsAdAnalyzer.parseTimelineSegments(text, url) }
        if (segments.isEmpty() || segments.any { it.endMs <= it.startMs }) {
            return original.copy(failure = AdSkipFailure.INVALID_PLAYLIST)
        }
        val probes = if (probe) HlsAdAnalyzer.hiddenProbeIndices(segments, AdReview.MAX_PROBES, ranges) else emptyList()
        val lowRam = AppDataService.isLowRamDeviceSync()
        val clips = FrameWatermarkDetector.newAdSegmentLoader(lowRam)
        val learned = ConcurrentHashMap<Int, AdFingerprint>()
        val samples = AtomicInteger()
        val hits = AtomicInteger()
        val requests = AtomicInteger()
        val budget = when {
            !canCheck -> 0L
            background -> BACKGROUND_REVIEW_MS
            else -> FOREGROUND_REVIEW_MS
        }
        val reviewStarted = System.nanoTime()
        val result = AdReview.decide(
            segments, ranges, probes, budget,
            concurrency = if (background) 1 else 3,
            probeTimeoutMs = if (background) budget else FOREGROUND_PROBE_MS,
        ) { index ->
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
                    signature != null && AdFingerprintStore.match(signature) -> Sample.LocalMatch
                    hasAi -> Sample.Vision(adStep("jpeg", ::log) { AiVisionService.encodeAdSegment(frames) }, signature)
                    else -> null
                }
            } ?: return@decide null
            currentCoroutineContext().ensureActive()
            if (generation.get() != revision) return@decide null
            when (sample) {
                Sample.LocalMatch -> {
                    log("stage=match result=hit")
                    hits.incrementAndGet()
                    true
                }
                is Sample.Vision -> {
                    requests.incrementAndGet()
                    val ad = adStep("ai", ::log) { AiVisionService.isAdSegment(sample.jpeg) }
                    currentCoroutineContext().ensureActive()
                    if (ad == true && sample.signature != null) learned[index] = sample.signature
                    ad
                }
            }
        }
        val reviewMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reviewStarted)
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
        AdFingerprintStore.rememberAll(
            learned.filterKeys { it in result.removed }.map { (index, fp) -> fp to segments[index].url },
        ) { generation.get() == revision }
        return PreparedPlayUrl(
            localUrl, stripped.removedSegmentCount, stripped.removedRangeCount, stripped.removedDurationMs,
            AdTimeline.fromRemoved(segments, result.removed), segments.last().endMs,
            reviewTimedOut = result.timedOut,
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
