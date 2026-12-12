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
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class PreparedPlayUrl(
    val playUrl: String,
    val removedSegmentCount: Int = 0,
    val removedRangeCount: Int = 0,
    val removedDurationMs: Long = 0L,
    val timeline: AdTimeline = AdTimeline(),
    val originalDurationMs: Long = 0L,
)

/** 点播列表预处理。播放和下一集预分析共享同一份限时缓存，取消时绝不发布未完成的列表。 */
object AdSkipService {
    private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
    private const val MIN_SKIP_REMAINING_MS = 1_500L
    private const val SKIP_LEAD_MARGIN_MS = 300L
    internal const val PRE_SKIP_LEAD_MS = 600L
    internal const val REARM_BEFORE_START_MS = 3_000L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
    private val DIRECT_VIDEO_EXTS = listOf(".mp4", ".mkv", ".avi", ".flv", ".mov", ".webm")
    private val client by lazy {
        MediaHttp.httpClient.newBuilder().callTimeout(8L, TimeUnit.SECONDS).build()
    }

    private data class Playlist(val url: String, val content: String)
    private data class CacheEntry(val value: PreparedPlayUrl, val createdNanos: Long = System.nanoTime())
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > 16
    }
    private val locks = Array(32) { Mutex() }
    private val generation = AtomicInteger()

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
        if (playUrl.isBlank() || isDirectVideoUrl(playUrl) || !AppDataService.isAutoSkipAdEnabledSync()) {
            return@withContext original
        }
        val revision = generation.get()
        val lock = locks[playUrl.hashCode().and(Int.MAX_VALUE) % locks.size]
        try {
            // 预分析可多等一会儿。前台等待播放列表和复核均有独立上限。
            withTimeoutOrNull(if (background) 25_000L else 5_500L) {
                lock.withLock {
                    val cached = synchronized(cache) { cache[playUrl] }
                    if (cached != null && System.nanoTime() - cached.createdNanos < TimeUnit.MINUTES.toNanos(90) &&
                        (cached.value.removedSegmentCount == 0 || LocalM3u8Server.isEntryActive(cached.value.playUrl))
                    ) return@withLock cached.value

                    val playlist = withTimeoutOrNull(if (background) 10_000L else 2_500L) {
                        fetchMediaPlaylist(playUrl)
                    } ?: return@withLock original
                    val result = filter(playlist, original, background, revision)
                    currentCoroutineContext().ensureActive()
                    synchronized(cache) {
                        if (generation.get() == revision) {
                            cache[playUrl] = CacheEntry(result)
                            result
                        } else original
                    }
                }
            } ?: original
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            original
        }
    }

    private suspend fun fetchMediaPlaylist(url: String): Playlist? {
        suspend fun fetch(address: String): Playlist? {
            val req = Request.Builder().url(address).header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8").build()
            return client.newCall(req).readAdResponse(MAX_PLAYLIST_BYTES) { bytes, resolved ->
                val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                if (text.trimStart().startsWith("#EXTM3U")) Playlist(resolved, text) else null
            }
        }
        val top = fetch(url) ?: return null
        val media = if (top.content.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            if (HlsAdAnalyzer.hasExternalMediaTracks(top.content)) return null
            val variant = HlsAdAnalyzer.extractBestVariantUrl(top.content, top.url) ?: return null
            fetch(variant) ?: return null
        } else top
        return media.takeIf { HlsAdAnalyzer.isVodPlaylist(it.content) }
    }

    private suspend fun filter(
        media: Playlist,
        original: PreparedPlayUrl,
        background: Boolean,
        revision: Int,
    ): PreparedPlayUrl {
        val (url, text) = media
        val ranges = HlsAdAnalyzer.analyze(text, url).suspectedAdRanges
        val hasAi = AppDataService.hasAiVisionConfigSync()
        val useLibrary = AppDataService.isAdFingerprintEnabledSync()
        val canCheck = hasAi || (useLibrary && AdFingerprintStore.hasEntries())
        val probe = canCheck && AppDataService.isHiddenAdProbeEnabledSync()
        if (!probe && ranges.none { it.confidence != AdConfidence.LOW }) return original

        val segments = HlsAdAnalyzer.parseTimelineSegments(text, url)
        if (segments.isEmpty() || segments.any { it.endMs <= it.startMs }) return original
        val probes = if (probe) HlsAdAnalyzer.hiddenProbeIndices(segments, AdReview.MAX_PROBES, ranges) else emptyList()
        val keys = ConcurrentHashMap<String, ByteArray>()
        val learned = ConcurrentHashMap<Int, AdFingerprint>()
        val hits = AtomicInteger()
        val requests = AtomicInteger()
        val budget = when {
            !canCheck -> 0L
            background -> 12_000L
            else -> 2_800L
        }
        val result = AdReview.decide(
            segments, ranges, probes, budget,
            concurrency = if (AppDataService.isLowRamDeviceSync() || background) 1 else 3,
        ) { index ->
            val segment = segments[index]
            val duration = segment.endMs - segment.startMs
            if (!hasAi && !AdFingerprintStore.hasDuration(duration)) return@decide null
            val (frames, bytes) = FrameWatermarkDetector.sampleAdSegment(segment, keys) ?: return@decide null
            try {
                currentCoroutineContext().ensureActive()
                val signature = if (useLibrary) {
                    val audio = AdFingerprint.audioFromSegment(bytes)
                    AdFingerprint.create(frames, audio, duration)
                } else null
                if (signature != null && AdFingerprintStore.match(signature)) {
                    hits.incrementAndGet()
                    return@decide true
                }
                if (!hasAi || generation.get() != revision) return@decide null
                currentCoroutineContext().ensureActive()
                requests.incrementAndGet()
                val ad = AiVisionService.isAdSegment(frames)
                if (ad == true && signature != null) learned[index] = signature
                ad
            } finally {
                frames.forEach { it.recycle() }
            }
        }
        runCatching {
            Log.i("AdSkipService", "prefetch=$background candidates=${ranges.size} probes=${probes.size} " +
                "localHits=${hits.get()} aiAttempts=${requests.get()} timeout=${result.timedOut} removed=${result.removed.size}")
        }
        if (result.removed.isEmpty()) return original
        val stripped = HlsAdAnalyzer.stripSegments(text, url, result.removed)
        if (stripped.removedSegmentCount != result.removed.size) return original
        currentCoroutineContext().ensureActive()
        val localUrl = LocalM3u8Server.register(stripped.playlist) ?: return original
        // 仅保存通过三帧复核且最终确实过滤的样本。规则命中、单个隐藏疑点、指纹命中均不学习。
        AdFingerprintStore.rememberAll(
            learned.filterKeys { it in result.removed }.map { (index, fp) -> fp to segments[index].url },
        ) { generation.get() == revision }
        return PreparedPlayUrl(
            localUrl, stripped.removedSegmentCount, stripped.removedRangeCount, stripped.removedDurationMs,
            AdTimeline.fromRemoved(segments, result.removed), segments.last().endMs,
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
