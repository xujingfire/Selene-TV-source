package com.aitv.app.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.toByteString

/** 一次点播一个引擎。预加载、兼容复核和滚动检查共享证据，不持有视频数据、位图或 AI 截图。 */
internal class AdRecognitionEngine(
    cache: SmartSegmentCache?,
    val useLibrary: Boolean,
    val allowVision: Boolean,
    private val valid: () -> Boolean,
    private val trace: (String) -> Unit,
    private val vision: suspend (String) -> Boolean? = AiVisionService::isAdSegment,
    private val sampler: (suspend (HlsTimelineSegment, String?, Boolean) -> Features?)? = null,
) {
    class Features(val signature: AdFingerprint?, val jpeg: String?)
    // false 是明确的正片反证，null 是本次未能判定，二者不能相互替代。
    class Evidence(
        val ad: Boolean?, val signature: AdFingerprint? = null, val fromAi: Boolean = false,
        val manual: Boolean = false,
    )

    private data class Identity(
        val content: String, val duration: Long, val method: HlsDecryptor.Method, val key: String?, val iv: String?,
    )

    private class Slot {
        val lock = Mutex()
        @Volatile var result: Evidence? = null
        var attemptedVision = false
    }

    private val lowRam = AppDataService.isLowRamDeviceSync()
    private val loader = FrameWatermarkDetector.newAdSegmentLoader(lowRam, cache)
    private val slots = ConcurrentHashMap<Identity, Slot>()
    private val attempts = AtomicInteger()
    val remainingVisionChecks get() = if (allowVision) (AdReview.MAX_CHECKS - attempts.get()).coerceAtLeast(0) else 0
    val canRequestVision get() = remainingVisionChecks > 0

    private fun key(clip: HlsTimelineSegment, digest: String?): Identity {
        val iv = if (clip.keyMethod == HlsDecryptor.Method.NONE) null else
            HlsDecryptor.resolveIv(clip.ivHex, clip.sequence).toByteString().hex()
        return Identity(digest ?: clip.url, clip.endMs - clip.startMs, clip.keyMethod, clip.keyUri, iv)
    }

    /** 只查内存，抽检不允许用本地命中替代独立判定。密文摘要不能跨密钥复用。 */
    fun lookup(clip: HlsTimelineSegment, digest: String?, audit: Boolean): Evidence? {
        val id = key(clip, digest)
        val known = slots[id]?.result
        if (known?.fromAi == true) return known
        if (audit) return known?.takeIf { it.ad == null }
        if (useLibrary && digest != null && clip.keyMethod == HlsDecryptor.Method.NONE) {
            AdFingerprintStore.manualMatch(digest, id.duration)?.let { return Evidence(true, it.signature, manual = true) }
            if (known?.ad == true) return known
            AdFingerprintStore.matchBytes(digest, id.duration)?.let { return Evidence(true, it) }
        }
        return known
    }

    /** 手动确认时允许采集新时长的指纹，不消耗视觉请求，也不把画面编码成截图。 */
    suspend fun manualFingerprint(clip: HlsTimelineSegment, digest: String): AdFingerprint? {
        if (!useLibrary || !valid()) return null
        lookup(clip, digest, false)?.signature?.let { return it }
        if (sampler != null) return sampler.invoke(clip, digest, false)?.signature
        return FrameWatermarkDetector.sampleAdSegment(clip, loader, lowRam,
            { trace("$it index=${clip.index} manual=true") }, digest,
        ) { frames, bytes ->
            AdFingerprint.create(frames, clip.endMs - clip.startMs) { AdFingerprint.audioFromSegment(bytes) }
        }
    }

    suspend fun inspect(
        clip: HlsTimelineSegment, digest: String?, audit: Boolean, permitVision: Boolean,
    ): Evidence {
        val id = key(clip, digest)
        val slot = slots.getOrPut(id) { Slot() }
        fun log(event: String) = trace("$event index=${clip.index}")
        return slot.lock.withLock {
            currentCoroutineContext().ensureActive()
            if (!valid()) return@withLock Evidence(null)
            val ai = permitVision && canRequestVision
            lookup(clip, digest, audit)?.let {
                if (it.ad != null || !ai || slot.attemptedVision) return@withLock it
            }
            if (!ai && (audit || !useLibrary || !AdFingerprintStore.hasDuration(id.duration))) {
                return@withLock Evidence(null)
            }
            val features = if (sampler != null) sampler.invoke(clip, digest, ai) else {
                FrameWatermarkDetector.sampleAdSegment(clip, loader, lowRam, ::log, digest) { frames, bytes ->
                    val fp = if (useLibrary) adStep("fingerprint", ::log) {
                        AdFingerprint.create(frames, id.duration) {
                            adStep("audio", ::log) { AdFingerprint.audioFromSegment(bytes) }
                        }
                    } else null
                    val jpeg = if (ai && (audit || fp == null || !AdFingerprintStore.match(fp))) {
                        adStep("jpeg", ::log) { AiVisionService.encodeAdSegment(frames) }
                    } else null
                    Features(fp, jpeg)
                }
            }
            currentCoroutineContext().ensureActive()
            if (features == null) return@withLock Evidence(null)
            val fp = features.signature
            val hit = !audit && fp != null && AdFingerprintStore.match(fp)
            val local = Evidence(true.takeIf { hit }, fp)
            val jpeg = features.jpeg
            // 网络超时或取消仍保留已经提取的特征。未完成时不向滚动扫描发布临时判定。
            var result = local
            try {
                if (!hit && ai && jpeg != null && valid() && attempts.incrementAndGet() <= AdReview.MAX_CHECKS) {
                    slot.attemptedVision = true
                    val verdict = adStep("ai", ::log) { vision(jpeg) }
                    currentCoroutineContext().ensureActive()
                    if (verdict != null && valid()) result = Evidence(verdict, fp, fromAi = true)
                }
                result
            } finally {
                slot.result = result
            }
        }
    }
}
