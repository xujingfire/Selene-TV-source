package com.aitv.app.service

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SmartSegmentCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val client = MediaHttp.httpClient

    private class Server {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:" + listener.localPort
        val paths = CopyOnWriteArrayList<String>()
        val url = "$base/private/video.ts?token=secret"
    }

    private fun Socket.reply(data: String, length: Int? = data.length, code: Int = 200, range: String? = null) {
        val size = length?.let { "Content-Length: $it\r\n" }.orEmpty()
        val contentRange = range?.let { "Content-Range: $it\r\n" }.orEmpty()
        val headers = "HTTP/1.1 $code Test\r\n${size}${contentRange}Connection: close\r\n\r\n"
        getOutputStream().write((headers + data).toByteArray())
    }

    private fun runServer(
        limit: Long = 64,
        respond: suspend Socket.(String) -> Unit = { reply("abc") },
        test: suspend Server.(SmartSegmentCache) -> Unit,
    ) = runBlocking {
        val server = Server()
        val worker = launch(Dispatchers.IO) {
            while (!server.listener.isClosed) {
                val socket = try {
                    server.listener.accept()
                } catch (e: SocketException) {
                    if (server.listener.isClosed) break else throw e
                }
                launch {
                    socket.use {
                        socket.soTimeout = 3_000
                        val input = socket.getInputStream().bufferedReader()
                        val path = input.readLine()?.split(' ')?.get(1) ?: return@use
                        while (!input.readLine().isNullOrEmpty()) Unit
                        server.paths += path
                        socket.respond(path)
                    }
                }
            }
        }
        try {
            SmartSegmentCache(temp.root, client, limit).use { cache ->
                withTimeout(5_000) { server.test(cache) }
            }
            withTimeout(2_000) {
                while (temp.root.listFiles().orEmpty().isNotEmpty()) delay(10)
            }
        } finally {
            server.listener.close()
            worker.cancelAndJoin()
        }
    }

    private fun SmartSegmentCache.Hit?.read() = requireNotNull(this).use { it.input.readBytes().decodeToString() }

    @Test fun concurrent_playback_verification_and_prefetch_share_one_atomic_download() {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        runServer(respond = {
            reply("a", 3)
            started.complete(Unit)
            finish.await()
            getOutputStream().write("bc".toByteArray())
        }) { cache ->
            coroutineScope {
                val prefetch = async { cache.open(url).read() }
                started.await()
                val player = async(start = CoroutineStart.UNDISPATCHED) { cache.open(url) }
                val verifier = async(start = CoroutineStart.UNDISPATCHED) { cache.open(url) }
                assertFalse(cache.contains(url))
                assertNull(cache.digest(url))
                assertNull(cache.size(url))
                assertNull(cache.cached(url))
                prefetch.cancelAndJoin()
                finish.complete(Unit)
                val first = requireNotNull(player.await())
                assertEquals(3L, first.size)
                assertEquals(first.size, cache.size(url))
                assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", first.digest)
                assertEquals(first.digest, cache.digest(url))
                assertEquals('a'.code, first.input.read())
                assertEquals("abc", verifier.await().read())
                assertEquals("bc", first.read())
            }
            assertTrue(cache.contains(url))
            assertEquals(3L, cache.bytesUsed)
            assertEquals("abc", cache.open(url).read())
            assertEquals("abc", cache.cached(url).read())
            assertEquals(listOf("/private/video.ts?token=secret"), paths)
            assertTrue(temp.root.walk().none { "secret" in it.name || "private" in it.name || "video" in it.name })
        }
    }

    @Test fun query_case_and_episode_have_separate_identity() = runServer { cache ->
        assertNull(cache.open("file:///tmp/no"))
        assertNull(cache.open("ws://127.0.0.1/socket"))
        assertNull(cache.open("http://"))
        for (address in listOf(url, url + "2", url.replace("video", "Video"))) {
            assertEquals("abc", cache.open(address).read())
        }
        SmartSegmentCache(temp.root, client).use { second ->
            assertNull(second.cached(url))
            assertEquals("abc", second.open(url).read())
            assertEquals("abc", cache.cached(url).read())
        }
        assertEquals(4, paths.size)
    }

    @Test fun lru_eviction_respects_active_readers_and_full_capacity() = runServer(limit = 6) { cache ->
        cache.open(url).read()
        cache.open(url + "2").read()
        cache.cached(url).read()
        assertNotNull(cache.digest(url + "2"))
        assertEquals(3L, cache.size(url + "2"))
        cache.open(url + "3").read()
        assertFalse(cache.contains(url + "2"))
        val pinned = requireNotNull(cache.cached(url))
        cache.cached(url + "3").read()
        cache.open(url + "4").read()
        assertFalse(cache.contains(url + "3"))
        assertTrue(cache.contains(url))
        cache.cached(url + "4")!!.use {
            assertNull(cache.open(url + "5"))
            assertEquals(cache.capacity, cache.bytesUsed)
        }
        assertEquals("abc", pinned.read())
        pinned.close()
        assertEquals("abc", cache.open(url + "5").read())
        assertFalse(cache.contains(url))
        assertEquals(6L, cache.bytesUsed)
    }

    @Test fun concurrent_writers_respect_the_same_disk_budget() {
        val finish = CompletableDeferred<Unit>()
        runServer(limit = 6, respond = {
            if (it == "/slow") {
                reply("ab", 4)
                finish.await()
                getOutputStream().write("cd".toByteArray())
            } else reply("abc")
        }) { cache ->
            coroutineScope {
                val slow = async { cache.open("$base/slow").read() }
                while (temp.root.walk().none { it.extension == "part" && it.length() == 2L }) delay(10)
                assertNull(cache.open(url))
                assertEquals(0L, cache.bytesUsed)
                finish.complete(Unit)
                assertEquals("abcd", slow.await())
                assertEquals("abc", cache.open(url).read())
                assertFalse(cache.contains("$base/slow"))
                assertEquals(3L, cache.bytesUsed)
            }
        }
    }

    @Test fun full_206_is_reusable_but_true_subranges_and_inconsistent_lengths_are_rejected() = runServer(respond = {
        when (it) {
            "/full" -> reply("abc", 3, 206, "bytes 0-2/3")
            "/stream" -> reply("abc", null, 206, "bytes 0-2/3")
            "/offset" -> reply("abc", 3, 206, "bytes 1-3/4")
            "/short" -> reply("ab", null, 206, "bytes 0-2/3")
            "/unknown" -> reply("abc", 3, 206, "bytes 0-2/*")
            "/mismatch" -> reply("abc", 3, 206, "bytes 0-3/4")
            else -> reply("abc", 3, 200, "bytes 0-2/4")
        }
    }) { cache ->
        for (path in listOf("/full", "/stream")) {
            repeat(2) { assertEquals("abc", cache.open(base + path).read()) }
            assertEquals(1, paths.count { it == path })
        }
        for (path in listOf("/offset", "/short", "/unknown", "/mismatch", "/partial")) {
            assertNull(cache.open(base + path))
            assertFalse(cache.contains(base + path))
        }
    }

    @Test fun incomplete_oversized_empty_and_partial_responses_are_never_published() = runServer(3, {
        when (it) {
            "/unknown" -> reply("abc", null)
            "/oversized" -> reply("abcd")
            "/unknown-big" -> reply("abcd", null)
            "/short" -> reply("ab", 3)
            "/empty" -> reply("")
            "/unknown-empty" -> reply("", null)
            "/partial" -> reply("abc", code = 206)
            else -> reply("abc", code = 404)
        }
    }) { cache ->
        for (path in listOf("/oversized", "/unknown-big", "/short", "/empty", "/unknown-empty", "/partial", "/missing", "/missing")) {
            assertNull(cache.open(base + path))
            assertFalse(cache.contains(base + path))
            assertEquals(0L, cache.bytesUsed)
            assertTrue(temp.root.walk().none { it.isFile })
        }
        assertEquals(2, paths.count { it == "/missing" })
        assertEquals("abc", cache.open("$base/unknown").read())
    }

    @Test fun last_waiter_cancels_socket_and_a_retry_can_start_immediately() = cancellation(close = false)
    @Test fun closing_session_cancels_inflight_request_and_blocks_late_publication() = cancellation(close = true)

    private fun cancellation(close: Boolean) {
        val started = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        runServer(respond = {
            if (started.isCompleted) {
                reply("abc")
            } else {
                reply("a", 3)
                started.complete(Unit)
                try {
                    assertEquals(-1, getInputStream().read())
                } catch (_: SocketException) {
                    // 主动重置也说明下载已取消。
                }
                disconnected.complete(Unit)
            }
        }) { cache ->
            coroutineScope {
                val first = async { cache.open(url) }
                started.await()
                if (close) {
                    assertTrue(cache.available)
                    cache.close()
                    assertFalse(cache.available)
                    assertNull(first.await())
                    assertNull(cache.open(url))
                } else {
                    first.cancelAndJoin()
                    assertTrue(first.isCancelled)
                }
                disconnected.await()
                assertFalse(cache.contains(url))
                if (!close) assertEquals("abc", cache.open(url).read())
            }
        }
    }

    @Test fun startup_removes_only_stale_session_directories() = runBlocking {
        val root = temp.newFolder()
        val old = File(root, "aitv-session-orphan").apply { mkdir() }
        File(old, "unfinished.part").writeText("old")
        val unrelated = File(root, "unrelated").apply { mkdir() }
        SmartSegmentCache(root, client).use {
            assertFalse(old.exists())
            assertTrue(unrelated.exists())
        }
        withTimeout(2_000) {
            while (root.listFiles().orEmpty().size > 1) delay(10)
        }
        assertTrue(unrelated.exists())
    }
}
