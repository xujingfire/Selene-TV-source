package com.aitv.app.service

import android.util.Log
import com.aitv.app.server.LocalM3u8Server
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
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
    internal val smart: SmartAdSession? = null,
)

/** 点播列表预处理。播放和下一集预分析共享同一份限时缓存，取消时绝不发布未完成的列表。 */
object AdSkipService {
    private const val ANALYSIS_MS = 3_000L
    private const val FOREGROUND_REVIEW_MS = 8_000L
    private const val FOREGROUND_PROBE_MS = 2_800L
    private const val BACKGROUND_REVIEW_MS = 12_000L
    private val DIRECT_VIDEO_EXTS = listOf(".mp4", ".mkv", ".avi", ".flv", ".mov", ".webm")
    private val visionEnabled get() = AppDataService.isAdVisionEnabledSync() && AppDataService.hasAiVisionConfigSync()
    private val loader by lazy { AdPlaylistLoader(MediaHttp.httpClient) }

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
    private val expiryScope = CoroutineScope(Dispatchers.IO)
    private var expiryJob: Job? = null
    private var nextSession: Pair<String, CacheEntry>? = null

    // 先由准备任务持有目录和路由，直到成功把会话交给播放器或下一集缓存。
    private class Preparation(val root: File?) {
        var disk: SmartSegmentCache? = null
        var session: SmartAdSession? = null
        fun release() {
            session?.close() ?: disk?.close()
            session = null
            disk = null
        }
    }

    /** 只保留下一集的一份预分析会话。播放器取走后独占，不能被缓存过期或另一集关闭。 */
    private fun setNext(next: Pair<String, CacheEntry>?) {
        expiryJob?.cancel()
        nextSession?.second?.value?.smart?.close()
        nextSession = next
        expiryJob = if (next == null) null else expiryScope.launch {
            delay(90_000)
            synchronized(cache) {
                if (nextSession === next) setNext(null)
            }
        }
    }

    internal fun isDirectVideoUrl(url: String): Boolean {
        val path = url.trim().substringBefore('?').substringBefore('#').lowercase()
        return DIRECT_VIDEO_EXTS.any { path.endsWith(it) }
    }

    internal fun invalidate() = synchronized(cache) {
        generation.incrementAndGet()
        cache.clear()
        setNext(null)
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
            AdFingerprintStore.forget(correction.signatures, correction.digests)
            true
        }
    }

    /** 手动选择仅记住这批文件，不给影片、域名或目录规则投票。 */
    internal fun recordManual(revision: Int, entries: List<AdFingerprintLibrary.Entry>, valid: () -> Boolean): Boolean =
        synchronized(writes) {
            if (generation.get() != revision || !valid() || entries.isEmpty() || entries.any { !it.valid() }) {
                return@synchronized false
            }
            AdFingerprintStore.rememberSamples(entries) { true }
            true
        }

    /** 仅在实际播放中合并独立复核的新证据。预热本身、单个隐藏疑点和本地复用均不能训练库。 */
    internal fun recordPlayback(
        revision: Int,
        rules: AdRuleLearning.Update?,
        breaks: CrossFilmAds.Update?,
        samples: List<AdFingerprintLibrary.Entry>,
        rejected: List<AdFingerprint>,
    ) = synchronized(writes) {
        fun valid() = generation.get() == revision
        if (!valid()) return@synchronized
        rules?.let {
            AdFingerprintStore.rules.rememberAll(it.observations.filter { o -> o.confirmation != null },
                it.rejected, stillValid = ::valid)
        }
        breaks?.let {
            AdFingerprintStore.breaks.rememberAll(it.observations.filter { o -> o.confirmed },
                it.rejected, stillValid = ::valid)
        }
        AdFingerprintStore.rememberSamples(samples, ::valid)
        AdFingerprintStore.forget(rejected)
    }

    suspend fun prefetch(playUrl: String, title: String = "") {
        if (AppDataService.isAdPrefetchEnabledSync()) prepare(playUrl, title, background = true)
    }

    suspend fun prepareAdFreePlayUrl(playUrl: String, title: String = ""): PreparedPlayUrl =
        prepare(playUrl, title, background = false)

    internal suspend fun prepare(
        playUrl: String,
        title: String,
        background: Boolean,
        smartRoot: File? = if (AppDataService.isSmartAdBufferEnabledSync()) {
            AppDataService.getCacheDirSync()?.resolve("smart-hls")
        } else null,
    ): PreparedPlayUrl {
        val owner = Preparation(smartRoot)
        var delivered = false
        try {
            val result = prepareOnIo(playUrl, title, background, owner)
            delivered = result.smart != null && result.smart === owner.session
            return result
        } finally {
            // 包括从 IO 切回主线程交付结果时的取消。
            if (!delivered) owner.release()
        }
    }

    private suspend fun prepareOnIo(
        playUrl: String, title: String, background: Boolean, owner: Preparation,
    ): PreparedPlayUrl = withContext(Dispatchers.IO) {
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
                    val cached = synchronized(cache) {
                        if (owner.root == null) cache[playUrl] else {
                            val next = nextSession?.takeIf { it.first == playUrl }?.second
                            if (next != null && !background) {
                                owner.session = next.value.smart
                                nextSession = null
                                expiryJob?.cancel()
                            }
                            next
                        }
                    }
                    if (cached != null && cached.current(titleDigest)) {
                        val value = cached.value
                        val filtered = value.removedSegmentCount > 0 || value.smart != null
                        val ttl = if (filtered) TimeUnit.MINUTES.toNanos(90) else TimeUnit.SECONDS.toNanos(60)
                        if (System.nanoTime() - cached.createdNanos < ttl &&
                            (!filtered || LocalM3u8Server.isEntryActive(value.playUrl))) {
                            currentCoroutineContext().ensureActive()
                            if (background || cached.record(revision)) {
                                if (generation.get() != revision) return@withLock original
                                trace("stage=cache hit=true")
                                return@withLock if (background && value.smart != null) original else value
                            }
                            synchronized(cache) { cache.remove(playUrl) }
                        }
                    }
                    owner.release()
                    trace("stage=load")
                    val media = when (val load = loader.load(playUrl, ::trace)) {
                        is PlaylistLoad.Failed -> return@withLock original.copy(failure = load.failure)
                        is PlaylistLoad.Media -> load
                    }
                    currentCoroutineContext().ensureActive()
                    val crossFilm = titleDigest?.let { CrossFilmAds(it, AdFingerprintStore.breaks) }
                    val learning = if (AppDataService.isAdFingerprintEnabledSync() && AppDataService.isAdRuleLearningEnabledSync()) {
                        AdRuleLearning(AdFingerprintStore.rules, canAudit = visionEnabled &&
                            (owner.root == null || AppDataService.isPlaybackAdVisionEnabledSync()))
                    } else null
                    val samples = Samples()
                    val prepared = filter(media, original, background, revision, crossFilm, learning, samples, owner, ::trace)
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
                        if ((!current || !entry.current(titleDigest)) &&
                            (prepared.removedSegmentCount > 0 || prepared.smart != null)) return@withLock original
                        if (prepared.smart != null && background) {
                            if (complete && current) {
                                setNext(playUrl to entry)
                                prepared.smart.preload()
                                owner.session = null
                                owner.disk = null
                            }
                            return@withLock original
                        }
                        // 抽查超时可以静默起播，但不能用未完成的预分析覆盖下次正式复核。
                        if (complete && current && prepared.smart == null) cache[playUrl] = entry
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
        owner: Preparation,
        trace: (String) -> Unit,
    ): PreparedPlayUrl {
        val url = media.url
        val text = media.content
        val shared = owner.root?.takeUnless {
            text.contains("#EXT-X-MAP:", true) || text.contains("#EXT-X-GAP", true)
        }?.let { root ->
            SmartSegmentCache(root, MediaHttp.httpClient, AppDataService.smartBufferMiBSync() * 1024L * 1024L, trace)
                .also { owner.disk = it }.takeIf { it.available }
        }
        val analysisStarted = System.nanoTime()
        val report = HlsAdAnalyzer.analyze(text, url, crossFilm?.candidates, learning?.mainDirectories)
        val suspected = report.suspectedAdRanges
        trace("stage=analyze tookMs=${adElapsedMs(analysisStarted)} segments=${report.totalSegments} candidates=${suspected.size} " +
            "repeated=${suspected.count { it.repeatedInsert }}")
        currentCoroutineContext().ensureActive()
        val hasAi = visionEnabled
        val useLibrary = AppDataService.isAdFingerprintEnabledSync()
        val canCheck = hasAi || (useLibrary && AdFingerprintStore.hasEntries())
        val probe = canCheck && AppDataService.isHiddenAdProbeEnabledSync()
        if (shared == null && !probe && suspected.none { it.confidence != AdConfidence.LOW }) {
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
        val engine = AdRecognitionEngine(shared, useLibrary, hasAi, { generation.get() == revision }, trace)
        val evidence = ConcurrentHashMap<Int, AdRecognitionEngine.Evidence>()
        val reviewStarted = System.nanoTime()
        // 智能模式起播只做清单判定。包括续播在内，缓存窗口由播放器的实际落点决定。
        val review = if (shared != null || !canCheck) {
            AdReview.decide(segments, ranges)
        } else {
            val probes = if (probe) HlsAdAnalyzer.hiddenProbeIndices(segments, AdReview.MAX_PROBES, ranges) else emptyList()
            val budget = if (background) BACKGROUND_REVIEW_MS else FOREGROUND_REVIEW_MS
            AdReview.decide(
                segments, ranges, probes, budget, concurrency = if (background) 1 else 3,
                probeTimeoutMs = if (background) budget else FOREGROUND_PROBE_MS,
                priority = learning?.priority.orEmpty(),
            ) { index ->
                if (learning?.isProtected(index, segments) == true) return@decide null
                val hit = engine.inspect(segments[index], null, learning?.isAudit(index) == true, permitVision = true)
                evidence[index] = hit
                hit.ad
            }
        }
        val matched = evidence.filterValues { !it.fromAi && it.ad == true }.keys
        val result = learning?.reviewed(review, segments, matched) ?: review
        crossFilm?.reviewed(result, learning)
        val signatures = evidence.mapNotNull { (i, e) -> e.signature?.let { i to it } }.toMap()
        for ((i, fp) in signatures) {
            if (learning?.isAudit(i) == true && result.verified[i] == false) changes.rejected += fp
        }
        trace("stage=review tookMs=${adElapsedMs(reviewStarted)} smart=${shared != null} " +
            "samples=${evidence.size} localHits=${matched.size} reviewTimeout=${result.timedOut} " +
            "timeoutStage=${result.timeout ?: "none"} removed=${result.removed.size}")
        if (result.removed.isEmpty() && shared == null) {
            return original.copy(
                failure = if (result.timeout == AdReview.Timeout.CANDIDATES) AdSkipFailure.REVIEW_TIMEOUT else null,
                reviewTimedOut = result.timedOut,
            )
        }
        currentCoroutineContext().ensureActive()
        val rewriteStarted = System.nanoTime()
        val stripped = if (result.removed.isEmpty()) {
            HlsStripResult(HlsAdAnalyzer.absolutePlaylist(text, url), 0, 0, 0L)
        } else HlsAdAnalyzer.stripSegments(text, url, result.removed)
        if (stripped.removedSegmentCount != result.removed.size) return original.copy(failure = AdSkipFailure.REWRITE)
        trace("stage=rewrite tookMs=${adElapsedMs(rewriteStarted)} ranges=${stripped.removedRangeCount}")
        currentCoroutineContext().ensureActive()
        val timeline = AdTimeline.fromRemoved(segments, result.removed)
        val smart = shared?.let {
            val detector = SmartAdDetector(segments, result, ranges, timeline, crossFilm,
                learning, revision, it, engine, AppDataService.isHiddenAdProbeEnabledSync())
            SmartBuffer.create(stripped.playlist, it, detector) { generation.get() == revision }
                ?.also { session -> owner.session = session }
        }
        val localUrl = smart?.playUrl ?: if (result.removed.isNotEmpty()) {
            LocalM3u8Server.register(stripped.playlist) ?: return original.copy(failure = AdSkipFailure.LOCAL_SERVER)
        } else return original
        // 仅保存通过三帧复核且最终确实过滤的样本。规则命中、单个隐藏疑点、指纹命中均不学习。
        for ((i, fp) in signatures) {
            if (i in result.removed && evidence[i]?.fromAi == true && result.verified[i] == true) {
                changes.confirmed += AdFingerprintStore.sample(fp, segments[i].url)
            }
        }
        return PreparedPlayUrl(
            localUrl, stripped.removedSegmentCount, stripped.removedRangeCount, stripped.removedDurationMs,
            timeline, segments.last().endMs,
            reviewTimedOut = result.timedOut,
            smart = smart,
            corrections = learning?.corrections(segments, result, crossFilm?.candidates.orEmpty(),
                signatures, revision).orEmpty(),
        )
    }

    fun formatSkipMessage(range: AdTimeRange, currentPositionMs: Long): String {
        val effectiveStart = maxOf(currentPositionMs, range.startMs)
        val sec = ((range.endMs - effectiveStart).coerceAtLeast(1000L) + 500L) / 1000L
        return "已自动跳过插播广告 ${sec}s"
    }

}
