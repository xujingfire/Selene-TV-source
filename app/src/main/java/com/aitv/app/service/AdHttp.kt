package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume

internal fun adElapsedMs(started: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

private val wholeRange = Regex("""bytes\s+0-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

/** 部分 CDN 对完整 GET 也返回 206。只接受覆盖整个文件的单一区间，调用方还要核实实收长度。 */
internal fun Response.completeAdLength(): Long? {
    val length = body?.contentLength() ?: return null
    val ranges = headers("Content-Range")
    if (ranges.isEmpty() && code != 206) return length
    val range = ranges.singleOrNull() ?: return null
    val (end, size) = wholeRange.matchEntire(range.trim())?.destructured ?: return null
    val total = size.toLongOrNull() ?: return null
    if (total <= 0 || end.toLongOrNull() != total - 1 || (length >= 0 && length != total)) return null
    return total
}

internal sealed interface AdHttpResult {
    class Body(val bytes: ByteArray, val url: String) : AdHttpResult
    class Failure(val reason: String, val retryable: Boolean = false, val timedOut: Boolean = false) : AdHttpResult
}

private fun IOException.asAdFailure() = AdHttpResult.Failure(
    javaClass.simpleName,
    retryable = this !is SSLHandshakeException && this !is SSLPeerUnverifiedException,
    timedOut = this is InterruptedIOException,
)

/** 取消发生在另一个线程时，也能区分等待响应头和读取分片。 */
internal class AdHttpStats {
    val started = System.nanoTime()
    @Volatile var headersMs = -1L
    @Volatile var declaredBytes = -1L
    @Volatile var received = 0
}

/** 在 OkHttp 的回调内读完有限长度的响应体。切集或到达预算时连同正在读的连接一起取消。 */
internal suspend fun Call.readAdBody(maxBytes: Int, stats: AdHttpStats? = null): AdHttpResult =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resume(e.asAdFailure())

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (!cont.isActive) return
                        if (stats != null) stats.headersMs = adElapsedMs(stats.started)
                        if (!it.isSuccessful) {
                            return@use AdHttpResult.Failure("http_${it.code}", it.code == 408 || it.code in 500..599)
                        }
                        val body = it.body ?: return@use AdHttpResult.Failure("empty_body")
                        val source = body.source()
                        val length = it.completeAdLength() ?: return@use AdHttpResult.Failure("partial_response")
                        stats?.declaredBytes = length
                        if (length > maxBytes) return@use AdHttpResult.Failure("too_large")
                        val bytes = if (length >= 0) {
                            // 已知长度时直接读入最终数组，低内存设备不再同时保留整片的 Okio 缓冲。
                            val data = ByteArray(length.toInt())
                            var offset = 0
                            while (offset < data.size) {
                                if (!cont.isActive) return
                                val n = source.read(data, offset, data.size - offset)
                                if (n < 0) return@use AdHttpResult.Failure("truncated", retryable = true)
                                offset += n
                                stats?.received = offset
                            }
                            if (!source.exhausted()) return@use AdHttpResult.Failure("length_mismatch")
                            data
                        } else {
                            if (source.request(maxBytes + 1L)) return@use AdHttpResult.Failure("too_large")
                            source.readByteArray().also { stats?.received = it.size }
                        }
                        AdHttpResult.Body(bytes, it.request.url.toString())
                    }
                } catch (e: IOException) {
                    e.asAdFailure()
                } catch (e: Exception) {
                    AdHttpResult.Failure(e.javaClass.simpleName)
                }
                cont.resume(result)
            }
        })
    }

/** 切片和视觉接口沿用单次请求，清单加载单独处理可重试的错误。 */
internal suspend fun <T> Call.readAdResponse(maxBytes: Int, read: (ByteArray, String) -> T): T? {
    val body = readAdBody(maxBytes) as? AdHttpResult.Body ?: return null
    return try {
        read(body.bytes, body.url)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
