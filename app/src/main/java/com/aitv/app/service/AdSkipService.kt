package com.aitv.app.service

import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 播放期中插广告自动跳播服务：
 * 1. 基于 [HlsAdAnalyzer] 解析当前集 m3u8 中的插播区间；
 * 2. 若配置了 AI 视觉接口，则对疑似区间中点抽帧复核，防止误跳正片；
 * 3. 播放进度进入区间时由播放器执行一次跳过，并支持 UI 标记与防重复触发。
 */
object AdSkipService {

    private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
    private const val SNIFF_BYTES = 512
    private const val MIN_SKIP_REMAINING_MS = 1_500L
    private const val SKIP_LEAD_MARGIN_MS = 300L
    internal const val PRE_SKIP_LEAD_MS = 600L
    internal const val REARM_BEFORE_START_MS = 3_000L
    internal const val SKIP_COOLDOWN_MS = 2_500L
    internal const val MAX_AI_VERIFY_RANGES = 8
    private const val AI_VERIFY_TIMEOUT_MS = 15_000L
    private const val CACHE_MAX_SIZE = 32
    private const val CALL_TIMEOUT_SECONDS = 8L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"

    private val DIRECT_VIDEO_EXTS = listOf(".mp4", ".mkv", ".avi", ".flv", ".mov", ".webm")

    private val client by lazy {
        MediaHttp.httpClient.newBuilder()
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, List<AdTimeRange>>(CACHE_MAX_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<AdTimeRange>>?): Boolean =
            size > CACHE_MAX_SIZE
    }

    internal fun isDirectVideoUrl(url: String): Boolean {
        val cleanPath = url.trim().substringBefore('?').substringBefore('#').lowercase()
        return DIRECT_VIDEO_EXTS.any { cleanPath.endsWith(it) }
    }

    internal suspend fun filterVerifiedRanges(
        ranges: List<AdTimeRange>,
        verifier: suspend (AdTimeRange) -> Boolean?,
    ): List<AdTimeRange> {
        if (ranges.isEmpty()) return emptyList()
        val out = ArrayList<AdTimeRange>(ranges.size)
        for ((idx, range) in ranges.withIndex()) {
            if (idx >= MAX_AI_VERIFY_RANGES) {
                out.add(range)
                continue
            }
            val verdict = verifier(range)
            // true=确认为广告，null=抽帧/网络异常降级保留启发式结果，false=确认为正片丢弃防误跳
            if (verdict != false) {
                out.add(range)
            }
        }
        return out
    }

    /**
     * 探测播放地址中的疑似中插广告区间。失败安全返回空列表，不中断正常起播。
     */
    suspend fun detectAdRanges(playUrl: String): List<AdTimeRange> = withContext(Dispatchers.IO) {
        if (playUrl.isBlank() || isDirectVideoUrl(playUrl)) return@withContext emptyList()

        val hasAi = AppDataService.hasAiVisionConfigSync()
        val cacheKey = "$playUrl|$hasAi"
        synchronized(cacheLock) { cache[cacheKey] }?.let { return@withContext it }

        val content = fetchM3u8Text(playUrl) ?: return@withContext emptyList()
        val variantUrl = HlsAdAnalyzer.extractFirstVariantUrl(content, playUrl)
        val (mediaUrl, mediaContent) = if (variantUrl != null) {
            val sub = fetchM3u8Text(variantUrl)
            if (sub != null) variantUrl to sub else playUrl to content
        } else {
            playUrl to content
        }

        val suspected = HlsAdAnalyzer.analyze(mediaContent, mediaUrl).suspectedAdRanges
        if (suspected.isEmpty()) {
            synchronized(cacheLock) { cache[cacheKey] = emptyList() }
            return@withContext emptyList()
        }

        val verified = if (hasAi) {
            verifyRangesWithAi(playUrl, mediaUrl, mediaContent, suspected)
        } else {
            suspected
        }

        synchronized(cacheLock) { cache[cacheKey] = verified }
        verified
    }

    private suspend fun verifyRangesWithAi(
        playUrl: String,
        mediaUrl: String,
        mediaContent: String,
        suspected: List<AdTimeRange>,
    ): List<AdTimeRange> {
        val timelineSegments = HlsAdAnalyzer.parseTimelineSegments(mediaContent, mediaUrl)
        val result = if (timelineSegments.isNotEmpty()) {
            val keyCache = mutableMapOf<String, ByteArray>()
            try {
                withTimeoutOrNull(AI_VERIFY_TIMEOUT_MS) {
                    filterVerifiedRanges(suspected) { range ->
                        val mid = range.startMs + (range.endMs - range.startMs) / 2L
                        val seg = HlsAdAnalyzer.findSegmentAt(timelineSegments, mid)
                            ?: return@filterVerifiedRanges null
                        val bmp = FrameWatermarkDetector.sampleFrameFromSegment(seg, keyCache)
                            ?: return@filterVerifiedRanges null
                        try {
                            AiVisionService.isAdFrame(bmp)
                        } finally {
                            runCatching { bmp.recycle() }
                        }
                    }
                } ?: suspected
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                suspected
            }
        } else {
            val candidates = suspected.take(MAX_AI_VERIFY_RANGES)
            val midPoints = candidates.map { range ->
                range.startMs + (range.endMs - range.startMs) / 2L
            }
            val sampled = mutableMapOf<Long, Bitmap>()
            try {
                withTimeoutOrNull(AI_VERIFY_TIMEOUT_MS) {
                    val frames = FrameWatermarkDetector.sampleFramesAt(playUrl, midPoints)
                    sampled.putAll(frames)
                    if (frames.isEmpty()) {
                        suspected
                    } else {
                        filterVerifiedRanges(suspected) { range ->
                            val mid = range.startMs + (range.endMs - range.startMs) / 2L
                            val bmp = frames[mid] ?: return@filterVerifiedRanges null
                            AiVisionService.isAdFrame(bmp)
                        }
                    }
                } ?: suspected
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                suspected
            } finally {
                sampled.values.forEach { bmp -> runCatching { bmp.recycle() } }
            }
        }
        Log.i(
            "AdSkipService",
            "AI midroll verify: url=${playUrl.take(64)}, suspected=${suspected.size}, kept=${result.size}",
        )
        return result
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

    private suspend fun fetchM3u8Text(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .build()
        val resp = execute(req) ?: return null
        return resp.use {
            if (!it.isSuccessful) return@use null
            val stream = it.body?.byteStream() ?: return@use null
            val sniffBuf = ByteArray(SNIFF_BYTES)
            var sniffTotal = 0
            while (sniffTotal < SNIFF_BYTES) {
                val n = stream.read(sniffBuf, sniffTotal, SNIFF_BYTES - sniffTotal)
                if (n < 0) break
                sniffTotal += n
            }
            if (sniffTotal <= 0) return@use null
            val headText = String(sniffBuf, 0, sniffTotal, Charsets.UTF_8)
            if (!headText.contains("#EXTM3U", ignoreCase = true)) {
                return@use null
            }

            val out = ByteArrayOutputStream(maxOf(sniffTotal, 16 * 1024))
            out.write(sniffBuf, 0, sniffTotal)
            var total = sniffTotal
            val buf = ByteArray(16 * 1024)
            while (total < MAX_PLAYLIST_BYTES) {
                val n = stream.read(buf)
                if (n < 0) break
                val keep = minOf(n, MAX_PLAYLIST_BYTES - total)
                out.write(buf, 0, keep)
                total += keep
                if (keep < n) break
            }
            out.toString("UTF-8")
        }
    }

    private suspend fun execute(req: Request): Response? = suspendCancellableCoroutine { cont ->
        val call = client.newCall(req)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }
}
