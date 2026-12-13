package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume

internal sealed interface AdHttpResult {
    class Body(val bytes: ByteArray, val url: String) : AdHttpResult
    class Failure(val reason: String, val retryable: Boolean = false, val timedOut: Boolean = false) : AdHttpResult
}

private fun IOException.asAdFailure() = AdHttpResult.Failure(
    javaClass.simpleName,
    retryable = this !is SSLHandshakeException && this !is SSLPeerUnverifiedException,
    timedOut = this is InterruptedIOException,
)

/** 在 OkHttp 的回调内读完有限长度的响应体。切集或到达预算时连同正在读的连接一起取消。 */
internal suspend fun Call.readAdBody(maxBytes: Int): AdHttpResult =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resume(e.asAdFailure())

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (!cont.isActive) return
                        if (!it.isSuccessful || it.code == 206) {
                            return@use AdHttpResult.Failure("http_${it.code}", it.code == 408 || it.code in 500..599)
                        }
                        val body = it.body ?: return@use AdHttpResult.Failure("empty_body")
                        val source = body.source()
                        if (body.contentLength() > maxBytes || source.request(maxBytes + 1L)) {
                            return@use AdHttpResult.Failure("too_large")
                        }
                        AdHttpResult.Body(source.readByteArray(), it.request.url.toString())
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
