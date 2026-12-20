package com.aitv.app.service

import android.util.Log
import com.aitv.app.server.SmartHlsProxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 每次 load 独占一次生命周期。播放页只负责上报进度并将确认的跳转交给对应内核。 */
interface SmartAdSession : AutoCloseable {
    val corrections: List<AdCorrection>
    val manual: ManualAdMarker? get() = null
    val failed: Boolean get() = false
    fun preload() {}
    suspend fun warmUp(startMs: Long)
    fun update(positionMs: Long, playing: Boolean, buffering: Boolean, speed: Float): AdTimeRange?
    override fun close()
}

/** 使用播放时钟的半开区间。内核尚未跳出上一段时不重复 seek，到达落点后允许跳过新确认的尾段。 */
internal class SkippedAds(private var remainingMs: Long) {
    private class Jump(val interval: LongRange, val digests: Map<Int, String>)
    private val jumps = mutableListOf<Jump>()
    private var charged = AdTimeline()

    fun canSkip(range: AdTimeRange, positionMs: Long) =
        positionMs >= range.startMs && range.endMs - positionMs >= 1_500L &&
            jumps.none { positionMs in it.interval }

    fun covered(index: Int, digest: String) = jumps.any { it.digests[index] == digest }

    /** 只计自动跳过的并集。候选排序发生变化或用户回拖时，不能清空已经使用的额度。 */
    fun record(range: AdTimeRange, identities: List<Pair<Int, String>> = emptyList()): Boolean {
        val added = charged.toFilteredMs(range.endMs) - charged.toFilteredMs(range.startMs)
        if (added !in 0L..remainingMs) return false
        if (added > 0) {
            charged = charged.withCut(range.startMs, range.endMs)
            remainingMs -= added
        }
        jumps.removeAll { it.interval.first >= range.startMs && it.interval.last < range.endMs }
        jumps += Jump(range.startMs until range.endMs, identities.toMap())
        return true
    }

    fun rearm(positionMs: Long) {
        // 允许从头重播开场插播，同时容忍 seek 落到前一个关键帧的偏差。
        jumps.removeAll { positionMs == 0L || positionMs < it.interval.first - 3_000L }
    }
}

internal class SmartBuffer private constructor(
    private val cache: SmartSegmentCache,
    private val detector: SmartAdDetector,
    private val valid: () -> Boolean,
) : SmartAdSession {
    private val clips = detector.clips
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private lateinit var proxy: SmartHlsProxy
    override val failed get() = proxy.failed
    val playUrl get() = proxy.playUrl
    private val feedback = linkedMapOf<Long, AdCorrection>()
    override val manual get() = detector.manual
    override val corrections get() = feedback.values + manual.corrections
    private val skipped = SkippedAds(detector.remainingMs)
    private var download: Job? = null
    private var inspection: Job? = null
    private var review: Job? = null
    private val aheadMs = AppDataService.smartBufferSecondsSync() * 1000L
    private var lastPosition = -1L
    private var started = false
    private var stalled = false
    private val refill = AtomicBoolean()
    @Volatile private var position = 0L
    @Volatile private var filling = false
    @Volatile private var epoch = 0
    @Volatile private var ready = emptyList<SmartAdDetector.Skip>()
    // 内核可能比磁盘窗口预读得更远。已经交付或预取后被容量淘汰的片段，只由真实播放请求补取。
    @Volatile private var fetched = ConcurrentHashMap<Int, Boolean>()
    @Volatile private var delivered = ConcurrentHashMap<Int, String>()

    companion object {
        private const val START_MS = 10_000L
        private const val REFILL_MS = 12_000L
        private const val LOW_MS = 5_000L
        private const val SCAN_MS = 30_000L
        private const val MAX_SEGMENTS = 64

        fun create(
            playlist: String,
            cache: SmartSegmentCache,
            detector: SmartAdDetector,
            valid: () -> Boolean,
        ): SmartBuffer? {
            val buffer = SmartBuffer(cache, detector, valid)
            buffer.proxy = SmartHlsProxy.register(playlist, detector.clips.map { it.url }, cache, buffer::onReady)
                ?: return null
            return buffer
        }

        private fun log(event: String) {
            runCatching { Log.i("AdSkipService", "stage=smart_buffer $event") }
        }
    }

    private fun window(from: Long, ahead: Long): IntRange {
        var left = 0
        var right = clips.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (clips[mid].end <= from) left = mid + 1 else right = mid
        }
        var end = left
        while (end < clips.size && end - left < MAX_SEGMENTS && clips[end].start < from + ahead) end++
        return left until end
    }

    // 预热只负责片头。不持有清单锁等网络，点播可以随时接管进行中的下载。
    override fun preload() {
        val head = window(0, START_MS)
        val initial = fetch(head)
        submit(epoch) {
            initial.join()
            if (valid()) detector.preload(head)
        }
    }

    @Synchronized private fun submit(generation: Int, action: suspend () -> Unit) {
        if (epoch != generation || review?.isCompleted == false || !valid()) return
        review = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log("sample=unavailable")
            }
        }
    }

    @Synchronized private fun cancelReview() {
        epoch++
        inspection?.cancel()
        review?.cancel()
    }

    override suspend fun warmUp(startMs: Long) {
        if (closed.get()) return
        cancelReview()
        position = startMs
        lastPosition = startMs
        val startedAt = System.nanoTime()
        val initial = download?.takeIf { startMs == 0L } ?: run {
            download?.cancel()
            fetch(window(startMs, START_MS))
        }
        // 慢网到时即交给内核，同一下载仍可由内核加入等待，不发起第二次请求。
        withTimeoutOrNull(3_500L) { initial.join() }
        log("warmMs=${adElapsedMs(startedAt)} bytes=${cache.bytesUsed}")
    }

    private fun fetch(indices: IntRange): Job {
        val seen = fetched
        return scope.launch {
            try {
                var aheadBytes = 0L
                var largest = 0L
                for (index in indices) {
                    currentCoroutineContext().ensureActive()
                    val clip = clips[index]
                    if (clip.end <= position) continue
                    var size = cache.size(clip.url)
                    if (size == null) {
                        if (seen.containsKey(index)) continue
                        // 高码率时提前收缩窗口，按最近最大片估算，并给内核请求至少留四分之一。
                        if (aheadBytes + largest > cache.capacity * 3 / 4) break
                        // 只有一路预取。失败的地址仅让实际播放请求重试，避免每个进度回调反复拉取。
                        val hit = cache.open(clip.url)
                        if (hit == null) {
                            seen[index] = false
                            break
                        }
                        size = hit.use { it.size }
                    }
                    aheadBytes += size
                    largest = maxOf(largest, size)
                    seen[index] = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log("prefetch=unavailable")
            }
        }.also { download = it }
    }

    /** 仅在播放已实际中断时稍等补足；不改变用户的暂停意图，不拦截正常播放的读取。 */
    private suspend fun onReady(index: Int) {
        fetched[index] = true
        cache.digest(clips[index].url)?.let { delivered[index] = it }
        if (!filling || index !in window(position, REFILL_MS) || !refill.compareAndSet(true, false)) return
        val start = position
        val needed = window(start, REFILL_MS)
        withTimeoutOrNull(1_500L) {
            while (filling && abs(start - position) < 1_000 && needed.any { !cache.contains(clips[it].url) }) {
                delay(60)
            }
        }
    }

    override fun update(positionMs: Long, playing: Boolean, buffering: Boolean, speed: Float): AdTimeRange? {
        if (closed.get() || failed) return null
        val from = positionMs.coerceAtLeast(0)
        position = from
        val moved = lastPosition >= 0 && (from - lastPosition !in -1000L..3000L)
        lastPosition = from
        if (moved) {
            fetched = ConcurrentHashMap()
            delivered = ConcurrentHashMap()
            ready = emptyList()
            skipped.rearm(from)
        }
        if (moved || (!playing && !buffering)) {
            download?.cancel()
            cancelReview()
        }
        filling = started && buffering
        if (filling && !stalled) refill.set(true)
        stalled = filling
        if (!playing && !buffering) return null
        val rate = speed.coerceIn(1f, 2f)
        val ahead = window(from, (aheadMs * rate).toLong())
        if (download?.isCompleted != false && ahead.any { !fetched.containsKey(it) }) fetch(ahead)
        if (!playing || buffering || !valid()) {
            cancelReview()
            return null
        }
        started = true
        val scan = window(from, (SCAN_MS * rate).toLong())
        val low = window(from, (LOW_MS * rate).toLong()).any {
            !delivered.containsKey(it) && !cache.contains(clips[it].url)
        }
        if (low) cancelReview()
        else if (inspection?.isCompleted != false) {
            val generation = epoch
            inspection = scope.launch {
                try {
                    val found = detector.scan(scan, delivered) { submit(generation, it) }
                    currentCoroutineContext().ensureActive()
                    if (epoch == generation && valid()) ready = found
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    log("review=unavailable")
                }
            }
        }
        // 被跳过的前缀可能已被缓存淘汰。新增尾段仍须逐片核对，若已知内容发生变化则整段放弃。
        for (skip in ready) {
            val range = skip.range
            if (!skipped.canSkip(range, from) || skip.identities.any { (i, id) ->
                    val actual = delivered[i] ?: cache.digest(clips[i].url)
                    if (actual == null) !skipped.covered(i, id) else actual != id
                }) continue
            if (!skipped.record(range, skip.identities)) continue
            skip.correction?.let { correction ->
                feedback.values.removeAll { it.startMs >= correction.startMs && it.endMs <= correction.endMs }
                feedback[correction.startMs] = correction
            }
            log("skipMs=${range.endMs - from} clips=${skip.identities.size}")
            return range
        }
        return null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        proxy.close()
        cache.close()
    }
}
