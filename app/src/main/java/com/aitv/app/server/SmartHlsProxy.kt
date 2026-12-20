package com.aitv.app.server

import com.aitv.app.service.HlsAdAnalyzer
import com.aitv.app.service.SmartSegmentCache
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 本次点播独占一个随机路径。只按清单索引查询共享缓存，原始地址绝不取自本机 HTTP 请求。 */
internal class SmartHlsProxy private constructor(
    internal val path: String,
    val playUrl: String,
    private val manifest: ByteArray,
    private val urls: List<String>,
    private val cache: SmartSegmentCache,
    private val onReady: suspend (Int) -> Unit,
) : Closeable {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = mutableSetOf<Socket>()

    @Volatile var failed: Boolean = false
        private set

    internal fun dispatch(socket: Socket, file: String, head: Boolean, range: String?): Boolean {
        val index = if (file == PLAYLIST) null else {
            val n = file.removeSuffix(".ts").toIntOrNull() ?: return false
            if (n !in urls.indices || file != "$n.ts") return false
            n
        }
        synchronized(clients) {
            if (!work.isActive || clients.size >= MAX_CLIENTS) return false
            clients.add(socket)
        }
        work.launch {
            try {
                if (index == null) {
                    send(socket.getOutputStream(), manifest.inputStream(), manifest.size.toLong(), head, range, null)
                } else {
                    serveSegment(socket, index, head, range)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 切源、拖动或播放器主动断开。不能把下游断开算成上游获取失败。
            }
        }.invokeOnCompletion {
            synchronized(clients) { clients.remove(socket) }
            runCatching { socket.close() }
        }
        return true
    }

    override fun close() {
        LocalM3u8Server.unregister(this)
        work.cancel()
        // 取消协程无法唤醒正在等待内核发送缓冲的线程。
        val pending = synchronized(clients) { clients.toList() }
        pending.forEach { runCatching { it.close() } }
    }

    private suspend fun serveSegment(socket: Socket, index: Int, head: Boolean, range: String?) {
        val output = socket.getOutputStream()
        val url = urls[index]
        cache.cached(url)?.use {
            send(output, it.input, it.size, head, range, index)
            return
        }
        // 截止时间与 cache.open 同时完成时，也必须归还已经取得的引用。
        var hit: SmartSegmentCache.Hit? = null
        try {
            val ready = try {
                withTimeoutOrNull(OPEN_TIMEOUT_MS) {
                    // 拖动后只取消旧连接的等待，其他读取者仍可继续使用同一下载。
                    val waiting = this
                    val monitor = launch {
                        while (isActive) {
                            delay(DISCONNECT_CHECK_MS)
                            if (disconnected(socket)) {
                                waiting.cancel()
                                return@launch
                            }
                        }
                    }
                    try {
                        hit = cache.open(url)
                        hit
                    } finally {
                        monitor.cancel()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // 也覆盖两轮探测间完成的下载，过期请求不能触发 onReady 或降级。
            if (!work.isActive || disconnected(socket)) return
            if (ready == null) {
                headers(output, "502 Bad Gateway", "text/plain", 0)
                if (!head && work.isActive) failed = true
                return
            }
            send(output, ready.input, ready.size, head, range, index)
        } finally {
            hit?.close()
        }
    }

    // 长下载期间用户可能已拖到另一处，写入已关闭的 TCP 连接第一次仍可能成功。
    private fun disconnected(socket: Socket): Boolean = try {
        socket.soTimeout = 1
        socket.getInputStream().read() < 0
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private suspend fun send(
        output: OutputStream,
        input: InputStream,
        size: Long,
        head: Boolean,
        range: String?,
        index: Int?,
    ) {
        val bytes = if (range == null) 0L until size else parseRange(range, size)
        if (bytes == null) {
            headers(output, "416 Range Not Satisfiable", "text/plain", 0, "bytes */$size")
            return
        }
        val type = if (index == null) "application/vnd.apple.mpegurl; charset=utf-8" else "video/mp2t"
        if (index != null && !head) onReady(index)
        var remaining = bytes.last - bytes.first + 1
        val contentRange = range?.let { "bytes ${bytes.first}-${bytes.last}/$size" }
        headers(output, if (range == null) "200 OK" else "206 Partial Content", type, remaining, contentRange)
        if (head) return
        var offset = bytes.first
        while (offset > 0) {
            val skipped = input.skip(offset)
            if (skipped <= 0) return
            offset -= skipped
        }
        val buffer = ByteArray(32 * 1024)
        while (remaining > 0 && work.isActive) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read <= 0) return
            output.write(buffer, 0, read)
            remaining -= read
        }
        output.flush()
    }

    private fun headers(output: OutputStream, status: String, type: String, length: Long, range: String? = null) {
        val text = buildString {
            append("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: $length\r\n")
            if (range != null) append("Content-Range: $range\r\n")
            append("Accept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        output.write(text.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    companion object {
        private const val PLAYLIST = "index.m3u8"
        private const val MAX_CLIENTS = 8
        private const val OPEN_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_CHECK_MS = 100L
        private val byteRange = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE)
        private val tagUri = Regex("""(?:[:,])\s*URI\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

        private fun parseRange(range: String, size: Long): LongRange? {
            val (from, to) = byteRange.matchEntire(range)?.destructured ?: return null
            if (from.isEmpty()) {
                val suffix = to.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return maxOf(0L, size - suffix) until size
            }
            val start = from.toLongOrNull()?.takeIf { it < size } ?: return null
            val last = if (to.isEmpty()) size - 1 else to.toLongOrNull() ?: return null
            if (last < start) return null
            return start..minOf(last, size - 1)
        }

        private fun http(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            return (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
                !uri.host.isNullOrBlank() && uri.rawUserInfo == null
        }

        fun register(
            playlist: String,
            urls: List<String>,
            cache: SmartSegmentCache,
            onReady: suspend (Int) -> Unit = {},
        ): SmartHlsProxy? {
            if (urls.isEmpty() || !HlsAdAnalyzer.isVodPlaylist(playlist)) return null
            val sources = urls.toList()
            return LocalM3u8Server.registerSession { base ->
                val path = "/${UUID.randomUUID()}"
                val local = "$base$path"
                val lines = StringBuilder(playlist.length)
                var i = 0
                for (raw in playlist.lineSequence()) {
                    val line = raw.trim().removePrefix("\uFEFF")
                    if (line.isEmpty()) continue
                    if (line.startsWith("#")) {
                        if (line.startsWith("#EXT-X-MAP:", true)) return@registerSession null
                        if (line.startsWith("#EXT-X-KEY:", true) && !line.contains("METHOD=NONE", true)) {
                            val key = tagUri.find(line)?.groupValues?.get(1) ?: return@registerSession null
                            if (!http(key)) return@registerSession null
                        }
                        lines.appendLine(line)
                    } else {
                        if (sources.getOrNull(i) != line || !http(line)) return@registerSession null
                        lines.appendLine("$local/$i.ts")
                        i++
                    }
                }
                if (i != sources.size) return@registerSession null
                SmartHlsProxy(path, "$local/$PLAYLIST", lines.toString().toByteArray(), sources, cache, onReady)
            }
        }
    }
}
