package com.aitv.app.service

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal sealed interface PlaylistLoad {
    class Media(val url: String, val content: String) : PlaylistLoad
    class Failed(val failure: AdSkipFailure) : PlaylistLoad
}

/** 主、子清单各有独立的加载时限，整条链路仅对失败的那次请求补试一次。 */
internal class AdPlaylistLoader(
    private val client: OkHttpClient,
    private val loadMs: Long = LOAD_MS,
    private val retryMs: Long = RETRY_MS,
) {
    companion object {
        private const val LOAD_MS = 8_000L
        private const val RETRY_MS = 4_000L
        private const val RETRY_DELAY_MS = 150L
        const val MAX_LOAD_MS = LOAD_MS * 2 + RETRY_MS + RETRY_DELAY_MS
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
    }

    suspend fun load(url: String, trace: (String) -> Unit): PlaylistLoad {
        var address = url
        var variant = false
        var retriedStage: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val stage = if (variant) "media" else "entry"
            val retrying = retriedStage == stage
            val start = System.nanoTime()
            val response = withTimeoutOrNull(if (retrying) retryMs else loadMs) {
                val request = Request.Builder().url(address).header("User-Agent", UA)
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8").build()
                client.newCall(request).readAdBody(MAX_BYTES)
            } ?: AdHttpResult.Failure("deadline", retryable = true, timedOut = true)
            val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val info = "stage=$stage tookMs=$took retry=$retrying"
            when (response) {
                is AdHttpResult.Failure -> {
                    val retry = retriedStage == null && response.retryable
                    trace("$info error=${response.reason} willRetry=$retry")
                    if (!retry) {
                        return PlaylistLoad.Failed(
                            if (response.timedOut) AdSkipFailure.LOAD_TIMEOUT else AdSkipFailure.LOAD_FAILED
                        )
                    }
                    retriedStage = stage
                    delay(RETRY_DELAY_MS)
                }
                is AdHttpResult.Body -> {
                    val text = response.bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                    trace("$info bytes=${response.bytes.size}")
                    if (!text.trimStart().startsWith("#EXTM3U")) {
                        trace("stage=$stage error=not_hls")
                        return PlaylistLoad.Failed(AdSkipFailure.INVALID_PLAYLIST)
                    }
                    if (!variant && text.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        if (HlsAdAnalyzer.hasExternalMediaTracks(text)) {
                            trace("stage=entry error=external_tracks")
                            return PlaylistLoad.Failed(AdSkipFailure.UNSUPPORTED)
                        }
                        address = HlsAdAnalyzer.extractBestVariantUrl(text, response.url)
                            ?: return PlaylistLoad.Failed(AdSkipFailure.INVALID_PLAYLIST)
                        variant = true
                        continue
                    }
                    if (!HlsAdAnalyzer.isVodPlaylist(text)) {
                        trace("stage=$stage error=unsupported_playlist")
                        return PlaylistLoad.Failed(AdSkipFailure.UNSUPPORTED)
                    }
                    return PlaylistLoad.Media(response.url, text)
                }
            }
        }
    }
}
