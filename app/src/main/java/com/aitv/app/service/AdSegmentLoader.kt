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
    class Data(val bytes: ByteArray, val key: ByteArray?, val digest: String? = null)

    private class KeySlot {
        val lock = Mutex()
        var completed = false
        var bytes: ByteArray? = null
    }

    private class MissingPart : Exception()
    private val keys = ConcurrentHashMap<String, KeySlot>()

    suspend fun load(segment: HlsTimelineSegment, trace: (String) -> Unit): Data? {
        if (segment.keyMethod == HlsDecryptor.Method.UNSUPPORTED) return null
        if (segment.keyMethod == HlsDecryptor.Method.NONE) {
            return fetchSegment(segment.url, trace)
        }
        val uri = segment.keyUri ?: return null
        // 任一路先失败就取消另一路，避免已知 404 或超限后还要等慢密钥。
        return try {
            coroutineScope {
                val clip = async { fetchSegment(segment.url, trace) ?: throw MissingPart() }
                val key = loadKey(uri, trace) ?: throw MissingPart()
                clip.await().let { Data(it.bytes, key, it.digest) }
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

    private suspend fun fetchSegment(url: String, trace: (String) -> Unit): Data? {
        if (cache == null) return fetch(url, trace)?.let { Data(it, null) }
        val start = System.nanoTime()
        // 智能模式只有预取和播放请求可以发起下载。文件已被淘汰就放弃本次抽帧。
        val hit = cache.cached(url)
        return hit?.use {
            trace("stage=shared_segment tookMs=${adElapsedMs(start)} bytes=${it.size} limit=$maxBytes")
            if (it.size !in 1L..maxBytes.toLong()) return@use null
            val bytes = ByteArray(it.size.toInt())
            java.io.DataInputStream(it.input).readFully(bytes)
            // 复核期间同一地址可能已经被淘汰和重新下载，只采用实际抽帧文件的摘要。
            Data(bytes, null, it.digest)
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
