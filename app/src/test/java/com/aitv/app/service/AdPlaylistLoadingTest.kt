package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdPlaylistLoadingTest {
    private data class Reply(val code: Int = 200, val text: String = "", val delayMs: Long = 0)

    private val master = Reply(text = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nmedia.m3u8\n")
    private val media = Reply(text = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        repeat(30) { i ->
            appendLine("#EXTINF:6,")
            appendLine(if (i == 15) "ads/spot.ts" else "movie/$i.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    })

    // 按请求顺序返回预设响应。null 表示等待客户端取消，检测是否真正关闭网络连接。
    private class Server(port: Int, val replies: Array<out Reply?>) {
        val url = "http://127.0.0.1:$port/index.m3u8"
        val paths = CopyOnWriteArrayList<String>()
        val waiting = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()

        suspend fun serve(socket: Socket) = socket.use {
            it.soTimeout = 5_000
            val reader = it.getInputStream().bufferedReader()
            val path = reader.readLine().split(" ")[1]
            while (!reader.readLine().isNullOrEmpty()) Unit
            val reply = if (paths.size < replies.size) replies[paths.size] else Reply(404)
            paths.add(path)
            if (reply == null) {
                waiting.complete(Unit)
                try {
                    check(reader.read() == -1)
                } catch (_: SocketException) {
                    // 连接重置与 EOF 均表示客户端已主动关闭。
                }
                disconnected.complete(Unit)
                return@use
            }
            delay(reply.delayMs)
            val body = reply.text.toByteArray()
            val headers = "HTTP/1.1 ${reply.code} Test\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            it.getOutputStream().apply {
                write(headers.toByteArray())
                write(body)
                flush()
            }
        }

        suspend fun expectFiltered() {
            val result = AdSkipService.prepareAdFreePlayUrl(url)
            assertNull(result.failure)
            assertEquals(1, result.removedSegmentCount)
            assertEquals(6_000L, result.removedDurationMs)
            assertTrue(LocalM3u8Server.isEntryActive(result.playUrl))
        }

        suspend fun expectFallback(expected: AdSkipFailure = AdSkipFailure.LOAD_FAILED) {
            val result = AdSkipService.prepareAdFreePlayUrl(url)
            assertEquals(expected, result.failure)
            assertEquals(url, result.playUrl)
            assertEquals(0, result.removedSegmentCount)
        }
    }

    private fun runServer(vararg replies: Reply?, test: suspend Server.() -> Unit) = runBlocking {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val server = Server(listener.localPort, replies)
        val worker = launch(Dispatchers.IO) {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (e: SocketException) {
                    if (listener.isClosed) break else throw e
                }
                server.serve(socket)
            }
        }
        try {
            server.test()
        } finally {
            listener.close()
            worker.cancelAndJoin()
            AdSkipService.invalidate()
            LocalM3u8Server.stop()
        }
    }

    @Test fun two_slow_playlists_can_exceed_the_old_combined_limit() =
        runServer(master.copy(delayMs = 1_450), media.copy(delayMs = 1_450)) {
            expectFiltered()
            assertEquals(listOf("/index.m3u8", "/media.m3u8"), paths)
        }

    @Test fun transient_media_failure_retries_only_the_media_playlist() = runServer(master, Reply(503), media) {
        expectFiltered()
        assertEquals(listOf("/index.m3u8", "/media.m3u8", "/media.m3u8"), paths)
    }

    @Test fun media_timeout_closes_the_call_and_retries_the_same_variant() = runServer(master, null, media) {
        // 首次子清单不回包，缩短测试用的超时，不用等待完整的 8 秒。
        val loader = AdPlaylistLoader(MediaHttp.httpClient, loadMs = 1_000L, retryMs = 2_000L)
        val events = mutableListOf<String>()
        val result = loader.load(url) { events.add(it) }
        assertTrue(result is PlaylistLoad.Media)
        assertTrue(disconnected.isCompleted)
        assertEquals(listOf("/index.m3u8", "/media.m3u8", "/media.m3u8"), paths)
        assertTrue(events.none { "127.0.0.1" in it })
    }

    @Test fun entry_and_media_share_one_retry() = runServer(Reply(503), master, Reply(503), media) {
        expectFallback()
        assertEquals(listOf("/index.m3u8", "/index.m3u8", "/media.m3u8"), paths)
    }

    @Test fun media_has_its_full_timeout_after_entry_retry() =
        runServer(null, master.copy(delayMs = 200), media.copy(delayMs = 650)) {
            // 盒子上首次请求挂起，重试主清单成功后，剩余重试时间不应限制首次加载子清单。
            val loader = AdPlaylistLoader(MediaHttp.httpClient, loadMs = 1_200L, retryMs = 500L)
            val result = loader.load(url) {}
            assertTrue(result is PlaylistLoad.Media)
            assertEquals(listOf("/index.m3u8", "/index.m3u8", "/media.m3u8"), paths)
        }

    @Test fun stalled_retry_returns_timeout_and_stops() = runServer(null, null) {
        val loader = AdPlaylistLoader(MediaHttp.httpClient, loadMs = 500L, retryMs = 500L)
        val result = loader.load(url) {}
        assertEquals(AdSkipFailure.LOAD_TIMEOUT, (result as PlaylistLoad.Failed).failure)
        assertEquals(listOf("/index.m3u8", "/index.m3u8"), paths)
    }

    @Test fun malformed_playlist_is_not_retried_or_treated_as_ad_free() = runServer(Reply(text = "<html>")) {
        expectFallback(AdSkipFailure.INVALID_PLAYLIST)
        assertEquals(listOf("/index.m3u8"), paths)
    }

    @Test fun valid_playlist_without_ads_is_not_a_failure() =
        runServer(media.copy(text = media.text.replace("ads/spot.ts", "movie/15.ts"))) {
            val result = AdSkipService.prepareAdFreePlayUrl(url)
            assertNull(result.failure)
            assertEquals(url, result.playUrl)
            assertEquals(0, result.removedSegmentCount)
        }

    @Test fun retry_is_bounded_and_failure_is_not_cached() = runServer(Reply(503), Reply(503), media) {
        expectFallback()
        assertEquals(List(2) { "/index.m3u8" }, paths)
        expectFiltered()
        assertEquals(List(3) { "/index.m3u8" }, paths)
    }

    @Test fun missing_playlist_does_not_trigger_retry() = runServer(Reply(404), media) {
        expectFallback()
        assertEquals(listOf("/index.m3u8"), paths)
    }

    @Test fun cancellation_closes_the_active_request_without_retry() = runServer(master, null, media) {
        coroutineScope {
            val loading = async { AdSkipService.prepareAdFreePlayUrl(url) }
            withTimeout(4_000) {
                waiting.await()
                loading.cancelAndJoin()
                disconnected.await()
            }
            assertTrue(loading.isCancelled)
        }
        assertEquals(listOf("/index.m3u8", "/media.m3u8"), paths)
    }
}
