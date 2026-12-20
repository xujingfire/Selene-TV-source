package com.aitv.app.server

import com.aitv.app.service.SmartSegmentCache
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 实际回环 HTTP。用老清单路由充当上游，从而也检查慢分片不会阻塞原服务。 */
class SmartHlsProxyTest {
    @get:Rule val temp = TemporaryFolder()
    private val body = "abcdefgh".repeat(10_000)
    private val source by lazy { LocalM3u8Server.register(body)!! + "?signature=private" }
    private val requests = AtomicInteger()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor {
        requests.incrementAndGet()
        it.proceed(it.request())
    }.build()
    private val store by lazy { SmartSegmentCache(temp.newFolder(), client) }
    private val key = """#EXT-X-KEY:METHOD=AES-128,URI="https://media.example/key?a=1,b=2",IV=0x00000000000000000000000000000001"""

    private fun vod(vararg urls: String) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        appendLine(key)
        for (url in urls) appendLine("#EXTINF:6,\n$url")
        appendLine("#EXT-X-ENDLIST")
    }

    private data class Response(
        val code: Int, val text: String, val length: Int, val range: String?, val mime: String?,
    )

    private fun request(url: String, range: String? = null, method: String = "GET"): Response {
        val conn = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            conn.connectTimeout = 2_000
            conn.readTimeout = 4_000
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            if (range != null) conn.setRequestProperty("Range", range)
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            Response(status, text, conn.contentLength, conn.getHeaderField("Content-Range"), conn.contentType)
        } finally {
            conn.disconnect()
        }
    }

    private fun startSegmentRead(address: String): Socket {
        val url = URL(address)
        return Socket(url.host, url.port).apply {
            getOutputStream().write(
                "GET ${url.path} HTTP/1.1\r\nHost: ${url.authority}\r\nRange: bytes=0-\r\nConnection: close\r\n\r\n".toByteArray()
            )
        }
    }

    @After fun tearDown() {
        LocalM3u8Server.stop()
        store.close()
    }

    @Test fun prefetch_playback_and_repeated_urls_share_bytes_and_preserve_signed_keys() = runBlocking {
        val urls = mutableListOf(source, source)
        val ready = CopyOnWriteArrayList<Int>()
        val session = SmartHlsProxy.register(vod(*urls.toTypedArray()), urls, store) { ready.add(it) }!!
        urls.clear()
        val prefix = session.playUrl.substringBeforeLast('/')
        val manifest = request(session.playUrl)
        assertEquals(200, manifest.code)
        assertEquals(vod("$prefix/0.ts", "$prefix/1.ts"), manifest.text)
        assertFalse(manifest.text.contains("signature=private"))
        assertEquals(manifest.length, request(session.playUrl, method = "HEAD").length)
        assertEquals(0, requests.get())
        store.open(source)!!.close()
        val segment = request("$prefix/1.ts")
        assertEquals(200, segment.code)
        assertEquals("video/mp2t", segment.mime)
        assertEquals(body, segment.text)
        assertEquals(body, request("$prefix/0.ts").text)
        assertEquals(listOf(1, 0), ready)
        assertEquals(1, requests.get())
        session.close()
        assertTrue(store.contains(source))
    }

    @Test fun handles_single_ranges_head_and_ffmpeg_open_ended_reads() {
        val callbacks = AtomicInteger()
        val session = SmartHlsProxy.register(vod(source), listOf(source), store) { callbacks.incrementAndGet() }!!
        val url = session.playUrl.substringBeforeLast('/') + "/0.ts"
        val cases = mapOf(
            "bytes=0-" to body.indices, "bytes=8-25" to 8..25,
            "bytes=-12" to body.length - 12..body.lastIndex, "bytes=79980-99999" to 79980..body.lastIndex,
        )
        for ((range, indices) in cases) {
            val response = request(url, range)
            assertEquals(206, response.code)
            assertEquals("bytes ${indices.first}-${indices.last}/${body.length}", response.range)
            assertEquals(body.substring(indices), response.text)
            assertEquals(response.text.length, response.length)
            assertEquals(response.copy(text = ""), request(url, range, "HEAD"))
        }
        for (invalid in listOf("bytes=80000-", "bytes=10-2", "bytes=-0", "bytes=3-5,7-8", "bytes=0-a")) {
            val response = request(url, invalid)
            assertEquals(416, response.code)
            assertEquals("bytes */${body.length}", response.range)
            assertEquals(0, response.length)
        }
        assertEquals(cases.size, callbacks.get())
        assertEquals(1, requests.get())
        assertFalse(session.failed)
    }

    @Test fun rejects_non_vod_unsupported_or_mismatched_sources_before_any_download() {
        val playlist = vod(source)
        assertNull(SmartHlsProxy.register(playlist, listOf(source + "1"), store))
        assertNull(SmartHlsProxy.register(playlist, listOf(source, source), store))
        assertNull(SmartHlsProxy.register(vod(source, source), listOf(source), store))
        assertNull(SmartHlsProxy.register(playlist.substringBefore("#EXT-X-ENDLIST"), listOf(source), store))
        assertNull(SmartHlsProxy.register(playlist.replace("https://media.example/", ""), listOf(source), store))
        assertNull(SmartHlsProxy.register(playlist.replace(key, "#EXT-X-BYTERANGE:30"), listOf(source), store))
        for (url in listOf("file:///secret", "ftp://example.test/file", "relative.ts", "http://user:pw@media.test/")) {
            assertNull(SmartHlsProxy.register(vod(url), listOf(url), store))
        }
        assertEquals(0, requests.get())
    }

    @Test fun routes_are_exact_isolated_and_not_subject_to_playlist_eviction() {
        fun open() = SmartHlsProxy.register(vod(source), listOf(source), store)!!
        val a = open()
        val b = open()
        assertNotEquals(a.playUrl, b.playUrl)
        val prefix = a.playUrl.substringBeforeLast('/')
        for (path in listOf("2.ts", "00.ts", "-1.ts", "0.mp4", "0.ts/0.ts", "unregistered.ts?url=ignored")) {
            assertEquals(404, request("$prefix/$path").code)
        }
        assertEquals(405, request("$prefix/0.ts", method = "POST").code)
        assertEquals(0, requests.get())
        repeat(30) { LocalM3u8Server.register("unrelated") }
        assertTrue(LocalM3u8Server.isEntryActive(a.playUrl))
        assertEquals(200, request(a.playUrl).code)
        a.close()
        a.close()
        assertEquals(404, request(a.playUrl).code)
        assertEquals(404, request("$prefix/0.ts").code)
        assertTrue(LocalM3u8Server.isEntryActive(b.playUrl))
        assertEquals(200, request(b.playUrl).code)
        LocalM3u8Server.stop()
        assertFalse(LocalM3u8Server.isEntryActive(b.playUrl))
    }

    @Test fun only_failed_upstream_get_arms_original_playback_fallback() = runBlocking {
        val missing = source.substringBeforeLast('/') + "/unavailable.ts"
        val session = SmartHlsProxy.register(vod(missing), listOf(missing), store)!!
        val url = session.playUrl.substringBeforeLast('/') + "/0.ts"
        assertEquals(502, request(url, method = "HEAD").code)
        assertFalse(session.failed)
        val response = request(url)
        assertEquals(502, response.code)
        assertTrue(response.text.isEmpty())
        withTimeout(1_000) { while (!session.failed) delay(5) }
    }

    @Test fun abandoning_the_last_get_cancels_a_slow_origin_before_timeout_without_fallback() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4_000
            val started = CompletableDeferred<Unit>()
            val origin = async(Dispatchers.IO) {
                listener.accept().use { peer ->
                    peer.soTimeout = 4_000
                    val input = peer.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    started.complete(Unit)
                    try {
                        assertEquals(-1, input.read())
                    } catch (_: SocketException) {
                        // 中断的 OkHttp 连接也可能直接重置。
                    }
                }
            }
            val remote = "http://127.0.0.1:${listener.localPort}/slow.ts"
            val session = SmartHlsProxy.register(vod(remote), listOf(remote), store)!!
            startSegmentRead(session.playUrl.substringBeforeLast('/') + "/0.ts").use {
                withTimeout(3_000) { started.await() }
            }
            withTimeout(3_000) { origin.await() }
            assertEquals(200, request(session.playUrl).code)
            assertFalse(session.failed)
        }
    }

    @Test fun abandoned_gets_release_slots_without_interrupting_shared_prefetch_or_reporting_ready() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val slow = client.newBuilder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == URL(source).path) {
                started.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
            }
            chain.proceed(chain.request())
        }.build()
        SmartSegmentCache(temp.newFolder(), slow).use { cache ->
            val next = LocalM3u8Server.register("other")!!
            val urls = List(8) { source } + next
            val ready = CopyOnWriteArrayList<Int>()
            val session = SmartHlsProxy.register(vod(*urls.toTypedArray()), urls, cache) { ready.add(it) }!!
            val prefix = session.playUrl.substringBeforeLast('/')
            cache.open(next)!!.close()
            val prefetch = async(Dispatchers.IO) { cache.open(source)?.use { it.size } }
            try {
                withTimeout(3_000) { started.await() }
                repeat(8) { startSegmentRead("$prefix/$it.ts").close() }
                delay(200)
                withTimeout(2_000) {
                    while (request("$prefix/8.ts", method = "HEAD").code != 200) delay(20)
                }
                assertEquals("other", request("$prefix/8.ts").text)
            } finally {
                release.countDown()
            }
            assertEquals(body.length.toLong(), prefetch.await())
            assertEquals("abc", request("$prefix/0.ts", "bytes=0-2").text)
            assertEquals(listOf(8, 0), ready)
            assertEquals(2, requests.get())
            assertFalse(session.failed)
        }
    }

    @Test fun waiting_for_rebuffer_does_not_block_another_client_and_close_cancels_waiters() = runBlocking {
        val starts = List(2) { CompletableDeferred<Unit>() }
        val exits = List(2) { CompletableDeferred<Unit>() }
        val session = SmartHlsProxy.register(vod(source, source), listOf(source, source), store) { i ->
            starts[i].complete(Unit)
            try { awaitCancellation() } finally { exits[i].complete(Unit) }
        }!!
        val prefix = session.playUrl.substringBeforeLast('/')
        val reads = starts.indices.map { i ->
            async(Dispatchers.IO) { runCatching { request("$prefix/$i.ts") }.getOrNull() }
        }
        withTimeout(3_000) { starts.forEach { it.await() } }
        assertEquals(200, request(session.playUrl).code)
        assertEquals(200, request(source).code)
        session.close()
        withTimeout(3_000) { exits.forEach { it.await() } }
        for (response in reads) assertNotEquals(200, response.await()?.code)
        assertFalse(session.failed)
    }
}
