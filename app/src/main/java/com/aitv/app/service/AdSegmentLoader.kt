package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/** 同一清单内合并密钥请求。智能模式与播放器共享切片，后台抽帧只读已经下载的完整文件。 */
internal class AdSegmentLoader(
    private val client: OkHttpClient,
    private val maxBytes: Int,
    private val cache: SmartSegmentCache? = null,
) {
    class Data(val bytes: ByteArray, val key: ByteArray?)

    private class KeySlot {
        val lock = Mutex()
        var completed = false
        var bytes: ByteArray? = null
    }

    private class MissingPart : Exception()
    private val keys = ConcurrentHashMap<String, KeySlot>()

    /** 先完成网络请求，再进入调用方的解码锁。智能模式在回调结束前持有同一份完整分片。 */
    suspend fun <T> withInput(
        segment: HlsTimelineSegment,
        expectedDigest: String?,
        trace: (String) -> Unit,
        consume: suspend (AdSegmentInput) -> T?,
    ): T? {
        if (segment.keyMethod == HlsDecryptor.Method.UNSUPPORTED) return null
        suspend fun sample(input: AdSegmentInput): T? = try {
            consume(input)
        } finally {
            input.report(trace)
        }
        val iv = if (segment.keyMethod == HlsDecryptor.Method.AES_128) {
            HlsDecryptor.resolveIv(segment.ivHex, segment.sequence)
        } else null
        if (cache == null) {
            if (expectedDigest != null) return null
            val data = load(segment, trace) ?: return null
            return sample(AdSegmentInput.memory(data.bytes, data.key, iv))
        }
        // 先取密钥再打开文件，网络等待期间不占用缓存。被淘汰或内容变化时不得重下或替换。
        val digest = cache.digest(segment.url) ?: return null
        if (expectedDigest != null && digest != expectedDigest) return null
        val key = if (iv == null) null else loadKey(segment.keyUri ?: return null, trace) ?: return null
        val start = System.nanoTime()
        return cache.cached(segment.url)?.use { hit ->
            if (hit.digest != digest) return@use null
            trace("stage=shared_segment tookMs=${adElapsedMs(start)} bytes=${hit.size} paged=true")
            sample(AdSegmentInput.cached(hit.input.channel, key, iv))
        }
    }

    /** 未开启共享缓存的兼容模式沿用完整下载的体积上限。 */
    suspend fun load(segment: HlsTimelineSegment, trace: (String) -> Unit): Data? {
        check(cache == null)
        if (segment.keyMethod == HlsDecryptor.Method.UNSUPPORTED) return null
        if (segment.keyMethod == HlsDecryptor.Method.NONE) {
            return fetch(segment.url, trace)?.let { Data(it, null) }
        }
        val uri = segment.keyUri ?: return null
        // 任一路先失败就取消另一路，避免已知 404 或超限后还要等慢密钥。
        return try {
            coroutineScope {
                val clip = async { fetch(segment.url, trace) ?: throw MissingPart() }
                val key = loadKey(uri, trace) ?: throw MissingPart()
                Data(clip.await(), key)
            }
        } catch (_: MissingPart) {
            null
        }
    }

    private suspend fun loadKey(uri: String, trace: (String) -> Unit): ByteArray? {
        val slot = keys.getOrPut(uri) { KeySlot() }
        val started = System.nanoTime()
        return slot.lock.withLock {
            if (slot.completed) {
                trace("stage=key_wait tookMs=${adElapsedMs(started)} result=${if (slot.bytes == null) "failed" else "ok"}")
            } else {
                // 本切片被取消时不发布空结果，其他等待者可以接手下载。
                slot.bytes = fetch(uri, trace, isKey = true)
                slot.completed = true
                if (slot.bytes == null) keys.remove(uri, slot)
            }
            slot.bytes
        }
    }

    private suspend fun fetch(url: String, trace: (String) -> Unit, isKey: Boolean = false): ByteArray? {
        val limit = if (isKey) 16 else maxBytes
        val stage = if (isKey) "key" else "download"
        val stats = AdHttpStats()
        var result = "error"
        try {
            val request = Request.Builder().url(url).header("User-Agent", FrameWatermarkDetector.UA).build()
            when (val response = client.newCall(request).readAdBody(limit, stats)) {
                is AdHttpResult.Failure -> {
                    result = response.reason
                    return null
                }
                is AdHttpResult.Body -> {
                    val bytes = response.bytes
                    result = when {
                        isKey && bytes.size != limit -> "invalid_key_length"
                        bytes.isEmpty() -> "empty"
                        else -> "ok"
                    }
                    return bytes.takeIf { result == "ok" }
                }
            }
        } catch (e: CancellationException) {
            result = "cancelled"
            throw e
        } finally {
            trace("stage=$stage tookMs=${adElapsedMs(stats.started)} headersMs=${stats.headersMs} " +
                "declaredBytes=${stats.declaredBytes} bytes=${stats.received} limit=$limit result=$result")
        }
    }
}

/** 不输出切片地址、异常原文、密钥和图片内容。 */
internal inline fun <T> adStep(stage: String, trace: (String) -> Unit, block: () -> T): T {
    val start = System.nanoTime()
    var result = "error"
    try {
        val value = block()
        result = when (value) {
            null -> "unknown"
            is Boolean -> value.toString()
            else -> "ok"
        }
        return value
    } catch (e: CancellationException) {
        result = "cancelled"
        throw e
    } finally {
        trace("stage=$stage tookMs=${adElapsedMs(start)} result=$result")
    }
}
