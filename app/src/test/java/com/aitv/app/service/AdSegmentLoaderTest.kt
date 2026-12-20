package com.aitv.app.service

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdSegmentLoaderTest {
    @get:Rule val temp = TemporaryFolder()
    private val clip = ByteArray(64) { it.toByte() }
    private val key = ByteArray(16) { 7 }
    private val keyPath = "/private/key?token=secret"
    private data class Reply(val bytes: ByteArray, val code: Int = 200, val length: Int? = bytes.size)

    private class Server {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val base = "http://127.0.0.1:" + listener.localPort
        val paths = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        val disconnected = CompletableDeferred<Unit>()
        val loader = AdSegmentLoader(MediaHttp.httpClient, maxBytes = 64)

        fun segment(index: Int, keyPath: String? = null) =
            HlsTimelineSegment(
                index, index.toLong(), "$base/private/$index.ts?token=secret", 0L, 2_000L,
                if (keyPath == null) HlsDecryptor.Method.NONE else HlsDecryptor.Method.AES_128,
                keyPath?.let { base + it },
            )

        suspend fun load(index: Int, keyPath: String? = null) =
            loader.load(segment(index, keyPath)) { events.add(it) }

        suspend fun serve(socket: Socket, reply: suspend Server.(String) -> Reply?) = socket.use {
            socket.soTimeout = 5_000
            val reader = socket.getInputStream().bufferedReader()
            val path = reader.readLine()?.split(' ')?.get(1) ?: return@use
            while (!reader.readLine().isNullOrEmpty()) Unit
            paths.add(path)
            val response = reply(path)
            if (response == null) {
                // 不发响应，等待客户端取消请求后主动关闭连接。
                try {
                    check(reader.read() == -1)
                } catch (_: SocketException) {
                    // 连接重置也说明对端已断开。
                }
                disconnected.complete(Unit)
                return@use
            }
            val length = response.length?.let { "Content-Length: $it\r\n" }.orEmpty()
            val headers = "HTTP/1.1 ${response.code} Test\r\n${length}Connection: close\r\n\r\n"
            try {
                socket.getOutputStream().write(headers.toByteArray() + response.bytes)
            } catch (_: SocketException) {
                // 并行请求中的另一路先失败时，客户端可以提前取消本次响应。
            }
        }
    }

    private fun runServer(reply: suspend Server.(String) -> Reply?, test: suspend Server.() -> Unit) = runBlocking {
        val server = Server()
        val worker = launch(Dispatchers.IO) {
            while (!server.listener.isClosed) {
                val socket = try {
                    server.listener.accept()
                } catch (e: SocketException) {
                    if (server.listener.isClosed) break else throw e
                }
                launch { server.serve(socket, reply) }
            }
        }
        try {
            withTimeout(4_000) { server.test() }
            assertTrue(server.events.isNotEmpty())
            assertTrue(server.events.none { "127.0.0.1" in it || "/private/" in it || "secret" in it })
        } finally {
            server.listener.close()
            worker.cancelAndJoin()
        }
    }

    @Test fun concurrent_segments_share_one_key_request_and_start_before_key_returns() {
        val ready = CompletableDeferred<Unit>()
        runServer({ path ->
            // 所有请求到达后才回包，串行下载将无法通过。
            if (paths.distinct().size == 3) ready.complete(Unit)
            ready.await()
            Reply(if (path == keyPath) key else clip)
        }) {
            val results = coroutineScope { (1..2).map { async { load(it, keyPath) } }.awaitAll() }
            for (result in results) {
                assertArrayEquals(clip, result?.bytes)
                assertArrayEquals(key, result?.key)
            }
            assertEquals(1, paths.count { it == keyPath })
            assertEquals(3, paths.size)
            assertEquals(1, events.count { it.startsWith("stage=key ") })
            assertEquals(1, events.count { it.startsWith("stage=key_wait ") })
        }
    }

    @Test fun clear_segment_accepts_exact_limit_without_requesting_a_key() = runServer({ Reply(clip) }) {
        val data = checkNotNull(load(1))
        assertArrayEquals(clip, data.bytes)
        assertNull(data.key)
        assertEquals(listOf("/private/1.ts?token=secret"), paths)
        assertTrue(events.single().matches(
            Regex("stage=download tookMs=\\d+ headersMs=\\d+ declaredBytes=64 bytes=64 limit=64 result=ok"),
        ))
    }

    @Test fun large_cached_ts_and_encrypted_ts_can_be_read_backwards_without_a_second_download() {
        // 3 MiB 的伪装 TS，在包头、页边界与尾部使用不同内容。
        val header = 137
        val plain = ByteArray(3 * 1024 * 1024) { (it * 3 + it / 65536).toByte() }
        for (i in header until plain.size step 188) plain[i] = 0x47
        val encrypted = Cipher.getInstance("AES/CBC/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(HlsDecryptor.resolveIv(null, 2)))
            doFinal(plain)
        }
        runServer({ path ->
            Reply(when {
                path == keyPath -> key
                path.contains("2.ts") -> encrypted
                else -> plain
            })
        }) {
            SmartSegmentCache(temp.root, MediaHttp.httpClient, plain.size.toLong()).use { cache ->
                val shared = FrameWatermarkDetector.newAdSegmentLoader(lowRam = true, cache = cache)
                for (segment in listOf(segment(1), segment(2, keyPath))) {
                    val digest = checkNotNull(cache.open(segment.url)).use { it.digest }
                    assertNull(shared.withInput<Boolean>(segment, "stale", {}) { error("不能读取不同内容") })
                    val ok = shared.withInput(segment, digest, { events.add(it) }) { input ->
                        assertTrue(input.prepareTs())
                        val size = plain.size - header
                        assertEquals(size.toLong(), input.size)
                        val bytes = ByteArray(1_024)
                        for (pos in listOf(0, 65_536 - header - 42, size - 36, 1_900_456, 17)) {
                            val count = minOf(size - pos, bytes.size - 10)
                            assertEquals(count, input.readAt(pos.toLong(), bytes, 10, bytes.size - 10))
                            assertArrayEquals(plain.copyOfRange(header + pos, header + pos + count),
                                bytes.copyOfRange(10, 10 + count))
                        }
                        assertEquals(-1, input.readAt(size.toLong(), bytes, 0, 1))
                        assertEquals(0, input.readAt(size.toLong(), bytes, 0, 0))
                        true
                    }
                    assertEquals(true, ok)
                }
                assertNull(shared.withInput<Boolean>(segment(1), null, {}) { error("已淘汰，禁止重新下载") })
                assertArrayEquals(encrypted, cache.cached(segment(2).url)!!.use { it.input.readBytes() })
                assertEquals(2, paths.count { ".ts" in it })
                assertEquals(1, paths.count { it == keyPath })
                assertEquals(1, events.count { it.startsWith("stage=decrypt ") && it.endsWith("paged=true") })
            }
        }
    }

    @Test fun malformed_or_truncated_cached_input_cannot_be_sampled() {
        assertFalse(AdSegmentInput.memory(ByteArray(65_536)).prepareTs())
        assertFalse(AdSegmentInput.memory(ByteArray(375) { 0x47 }).prepareTs())
        assertFalse(AdSegmentInput.memory(ByteArray(1_023), key, ByteArray(16)).prepareTs())
    }

    @Test fun unknown_length_is_bounded_and_truncated_or_empty_clips_are_rejected() = runServer({ path ->
        when (path.substringBefore('?')) {
            "/private/1.ts" -> Reply(clip, length = null)
            "/private/2.ts" -> Reply(clip + 1.toByte(), length = null)
            "/private/3.ts" -> Reply(clip.copyOf(40), length = 64)
            else -> Reply(byteArrayOf())
        }
    }) {
        assertArrayEquals(clip, load(1)?.bytes)
        for (index in 2..4) assertNull(load(index))
        assertTrue(events.any { "result=too_large" in it })
        assertTrue(events.any { "result=empty" in it })
    }

    @Test fun rejects_partial_missing_and_oversized_segments() = runServer({ path ->
        when (path.substringBefore('?')) {
            "/private/1.ts" -> Reply(clip, 206)
            "/private/2.ts" -> Reply(clip, 404)
            else -> Reply(clip + 1.toByte())
        }
    }) {
        for (index in 1..3) assertNull(load(index))
    }

    @Test fun short_key_cannot_produce_a_sample() = runServer({ path ->
        Reply(if (path == keyPath) key.copyOf(15) else clip)
    }) {
        assertNull(load(1, keyPath))
    }

    @Test fun invalid_key_is_not_memoized() = runServer({ path ->
        when {
            path != keyPath -> Reply(clip)
            paths.count { it == keyPath } == 1 -> Reply(key.copyOf(15))
            else -> Reply(key)
        }
    }) {
        assertNull(load(1, keyPath))
        assertArrayEquals(key, load(2, keyPath)?.key)
        assertArrayEquals(key, load(3, keyPath)?.key)
        assertEquals(2, paths.count { it == keyPath })
    }

    @Test fun key_identity_includes_the_query_string() {
        val nextKey = ByteArray(16) { 8 }
        runServer({ path ->
            when (path) {
                keyPath -> Reply(key)
                "$keyPath-v2" -> Reply(nextKey)
                else -> Reply(clip)
            }
        }) {
            assertArrayEquals(key, load(1, keyPath)?.key)
            assertArrayEquals(nextKey, load(2, "$keyPath-v2")?.key)
        }
    }

    @Test fun cancelling_download_closes_the_pending_connection() {
        val waiting = CompletableDeferred<Unit>()
        runServer({
            waiting.complete(Unit)
            null
        }) {
            coroutineScope {
                val loading = async { load(1) }
                waiting.await()
                loading.cancelAndJoin()
                assertTrue(loading.isCancelled)
                disconnected.await()
                assertTrue(events.single().contains("result=cancelled"))
            }
        }
    }

    @Test fun failed_segment_stops_its_pending_key_and_later_segments_can_retry() {
        val waiting = CompletableDeferred<Unit>()
        runServer({ path ->
            when {
                path == keyPath && waiting.complete(Unit) -> null
                path == keyPath -> Reply(key)
                path.startsWith("/private/1.ts") -> {
                    waiting.await()
                    Reply(byteArrayOf(), 404)
                }
                else -> Reply(clip)
            }
        }) {
            assertNull(load(1, keyPath))
            disconnected.await()
            assertTrue(events.any { it.startsWith("stage=key ") && "result=cancelled" in it })
            assertArrayEquals(key, load(2, keyPath)?.key)
        }
    }
}
