package com.aitv.app.server

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 仅供本机播放器（ExoPlayer / MPV）读取已注册的清单和智能缓冲会话中的切片。
 * 严格绑定 127.0.0.1 随机空闲端口，客户端不能指定上游地址。
 */
object LocalM3u8Server {
    private const val TAG = "LocalM3u8Server"
    private const val MAX_ENTRIES = 24
    private const val SOCKET_TIMEOUT_MS = 3000
    private const val MAX_HEADER_BYTES = 8 * 1024

    private val lock = Any()
    private val entryLock = Any()
    private val idCounter = AtomicLong(1L)
    private val workerCounter = AtomicInteger(1)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    private var port: Int = 0

    // 播放中的会话由播放器主动关闭，不能被下一集预分析的清单挤出。
    private val sessions = mutableMapOf<String, SmartHlsProxy>()

    internal fun registerSession(create: (String) -> SmartHlsProxy?): SmartHlsProxy? {
        val socket = synchronized(lock) {
            if (!ensureStarted()) return null
            serverSocket ?: return null
        }
        val session = create("http://127.0.0.1:${socket.localPort}") ?: return null
        synchronized(lock) {
            if (serverSocket !== socket) return null
            sessions[session.path] = session
        }
        return session
    }

    internal fun unregister(session: SmartHlsProxy) = synchronized(lock) {
        if (sessions[session.path] === session) sessions.remove(session.path)
    }

    private val entries = object : LinkedHashMap<String, ByteArray>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > MAX_ENTRIES
    }

    /**
     * 注册一份重写后的 m3u8 文本并返回本机可播放的 `http://127.0.0.1:<port>/pl_<id>.m3u8` 地址。
     * 若本机回环服务启动失败返回 null（调用方安全回退原地址）。
     */
    fun register(playlistContent: String): String? {
        if (!ensureStarted()) return null
        val path = "/pl_${idCounter.getAndIncrement()}.m3u8"
        val bytes = playlistContent.toByteArray(Charsets.UTF_8)
        synchronized(entryLock) {
            entries[path] = bytes
        }
        return "http://127.0.0.1:$port$path"
    }

    /** 检查此前注册的本机地址是否仍有效（用于缓存命中校验）。 */
    fun isEntryActive(url: String): Boolean {
        if (!isRunning()) return false
        val prefix = "http://127.0.0.1:$port"
        if (!url.startsWith(prefix)) return false
        val path = url.removePrefix(prefix).substringBefore('?')
        return synchronized(entryLock) { entries.containsKey(path) } ||
            synchronized(lock) { sessions[path.substringBeforeLast('/')]?.playUrl == prefix + path }
    }

    fun isRunning(): Boolean {
        val s = serverSocket ?: return false
        return !s.isClosed && s.isBound && port > 0
    }

    fun stop() {
        val active = synchronized(lock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread?.interrupt()
            acceptThread = null
            workerPool?.shutdownNow()
            workerPool = null
            port = 0
            synchronized(entryLock) { entries.clear() }
            sessions.values.toList().also { sessions.clear() }
        }
        active.forEach { it.close() }
    }

    private fun ensureStarted(): Boolean {
        if (isRunning()) return true
        synchronized(lock) {
            if (isRunning()) return true
            var socket: ServerSocket? = null
            return try {
                socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                val pool = Executors.newFixedThreadPool(2) { r ->
                    Thread(r, "LocalM3u8-Worker-${workerCounter.getAndIncrement()}").apply {
                        isDaemon = true
                    }
                }
                val activeSocket = socket
                val acceptor = Thread({ acceptLoop(activeSocket, pool) }, "LocalM3u8-Accept").apply {
                    isDaemon = true
                }
                serverSocket = activeSocket
                workerPool = pool
                acceptThread = acceptor
                port = activeSocket.localPort
                acceptor.start()
                logI("LocalM3u8Server started on 127.0.0.1:$port")
                true
            } catch (t: Throwable) {
                runCatching { socket?.close() }
                logW("LocalM3u8Server failed to start: ${t.message}")
                false
            }
        }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (socket.isClosed) break
                continue
            }
            try {
                pool.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
                break
            } catch (_: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var transferred = false
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val headerBytes = readHeaderBytes(input) ?: return
            if (headerBytes.isEmpty()) return
            val headers = String(headerBytes, Charsets.ISO_8859_1).lineSequence()
            val parts = headers.first().trim().split(" ").filter { it.isNotEmpty() }
            if (parts.size < 2) {
                writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", ByteArray(0))
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val path = parts[1].substringBefore('?')
            if (method != "GET" && method != "HEAD") {
                writeResponse(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", ByteArray(0))
                return
            }
            val session = synchronized(lock) { sessions[path.substringBeforeLast('/')] }
            if (session != null) {
                val ranges = headers.drop(1)
                    .filter { it.startsWith("Range:", ignoreCase = true) }
                    .map { it.substringAfter(':').trim() }.toList()
                val range = if (ranges.isEmpty()) null else ranges.joinToString(",")
                // 下载和回写由会话接管，避免占住清单服务的两个线程。
                transferred = session.dispatch(socket, path.substringAfterLast('/'), method == "HEAD", range)
                if (transferred) return
            }
            val body = synchronized(entryLock) { entries[path] }
            if (body == null) {
                writeResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found".toByteArray(), method == "HEAD")
                return
            }
            writeResponse(output, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", body, method == "HEAD")
        } catch (_: Exception) {
            // 客户端主动断开或超时，忽略
        } finally {
            if (!transferred) runCatching { socket.close() }
        }
    }

    private fun readHeaderBytes(input: BufferedInputStream): ByteArray? {
        val buf = ByteArrayOutputStream(256)
        var b0 = -1
        var b1 = -1
        var b2 = -1
        while (true) {
            val next = input.read()
            if (next == -1) return if (buf.size() == 0) null else buf.toByteArray()
            buf.write(next)
            if (buf.size() > MAX_HEADER_BYTES) return null
            if (b0 == '\r'.code && b1 == '\n'.code && b2 == '\r'.code && next == '\n'.code) {
                val all = buf.toByteArray()
                return all.copyOf(all.size - 4)
            }
            if (b2 == '\n'.code && next == '\n'.code) {
                val all = buf.toByteArray()
                return all.copyOf(all.size - 2)
            }
            b0 = b1
            b1 = b2
            b2 = next
        }
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean = false,
    ) {
        val headers = StringBuilder(192)
            .append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Content-Length: ").append(body.size).append("\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Connection: close\r\n\r\n")
            .toString()
            .toByteArray(Charsets.US_ASCII)
        output.write(headers)
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun logI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }
}
