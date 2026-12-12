package com.aitv.app.service

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume

/** 在 OkHttp 的回调内读完有限长度的响应体。切集或到达预算时连同正在读的连接一起取消。 */
internal suspend fun <T> Call.readAdResponse(maxBytes: Int, read: (ByteArray, String) -> T): T? =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resume(null)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (!cont.isActive || !it.isSuccessful || it.code == 206) return@use null
                        val body = it.body ?: return@use null
                        if (body.contentLength() > maxBytes) return@use null
                        val source = body.source()
                        if (source.request(maxBytes + 1L)) return@use null
                        read(source.readByteArray(), it.request.url.toString())
                    }
                } catch (_: Exception) {
                    null
                }
                cont.resume(result)
            }
        })
    }
