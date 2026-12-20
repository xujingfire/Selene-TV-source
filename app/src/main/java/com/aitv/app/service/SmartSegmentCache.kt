package com.aitv.app.service

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.toByteString

/** 一次点播共享原始切片。完整签名地址只在内存中用作索引，文件名与来源无关。 */
internal class SmartSegmentCache(
    root: File,
    private val client: OkHttpClient,
    maxBytes: Long = 64L * 1024 * 1024,
    private val trace: (String) -> Unit = {},
) : Closeable {
    class Hit internal constructor(
        val input: FileInputStream,
        val size: Long,
        val digest: String,
        private val release: () -> Unit,
    ) : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (closed) return
            closed = true
            try { input.close() } finally { release() }
        }
    }

    private class Entry(val file: File, val size: Long, val digest: String) {
        var readers = 0
    }

    private class Download(val call: Call) {
        val done = CompletableDeferred<Boolean>()
        var waiters = 0
        var reserved = 0L
    }

    private companion object {
        const val PREFIX = "aitv-session-"
        const val MAX_ENTRIES = 256
        val initialized = mutableSetOf<File>()
        val cleanup = CoroutineScope(Dispatchers.IO)

        // 专属目录中只有一层随机命名的文件。仅清理本模块创建的目录，避免递归遍历外部路径。
        fun remove(dir: File) {
            runCatching {
                if (dir.canonicalFile != dir) return
                dir.listFiles()?.forEach { it.delete() }
                dir.delete()
            }
        }

        fun session(root: File): File? = runCatching {
            val parent = root.canonicalFile
            synchronized(initialized) {
                if (initialized.add(parent)) {
                    parent.listFiles()?.filter { it.isDirectory && it.name.startsWith(PREFIX) }?.forEach(::remove)
                }
                File(parent, PREFIX + UUID.randomUUID()).takeIf { it.mkdirs() }
            }
        }.getOrNull()
    }

    private val dir = session(root)
    // 只在真正打开文件时更新顺序，滚动查询摘要和缓冲进度不能改变淘汰次序。
    private val entries = linkedMapOf<String, Entry>()
    private val downloads = mutableMapOf<String, Download>()
    private var closed = false
    private var reserved = 0L
    val capacity = maxBytes.coerceAtLeast(0)
    val available get() = synchronized(this) { dir != null && capacity > 0L && !closed }
    @Volatile var bytesUsed = 0L
        private set

    @Synchronized fun contains(url: String): Boolean = entries.containsKey(url)
    @Synchronized fun digest(url: String): String? = entries[url]?.digest
    @Synchronized fun size(url: String): Long? = entries[url]?.size

    /** 只打开完整文件。每个消费者有独立的读取位置，活动读取期间不能被容量淘汰。 */
    @Synchronized fun cached(url: String): Hit? {
        val entry = entries[url] ?: return null
        val input = try {
            if (entry.file.length() != entry.size) throw IOException()
            entry.file.inputStream()
        } catch (_: IOException) {
            entries.remove(url)
            bytesUsed -= entry.size
            entry.file.delete()
            return null
        }
        entries.remove(url)
        entries[url] = entry
        entry.readers++
        return Hit(input, entry.size, entry.digest) { synchronized(this) { entry.readers-- } }
    }

    /** 播放、预取和抽帧共享进行中的下载。单个任务被取消，不会打断仍在等待的播放器。 */
    suspend fun open(url: String): Hit? {
        currentCoroutineContext().ensureActive()
        if (dir == null || capacity == 0L ||
            (!url.startsWith("https://", true) && !url.startsWith("http://", true))) return null
        val task: Download
        val start: Boolean
        synchronized(this) {
            if (closed) return null
            cached(url)?.let { return it }
            task = downloads.getOrPut(url) {
                val request = runCatching {
                    Request.Builder().url(url).header("User-Agent", FrameWatermarkDetector.UA).build()
                }.getOrNull() ?: return null
                Download(client.newCall(request))
            }
            start = task.waiters++ == 0
        }
        try {
            if (start) enqueue(url, task)
            return if (task.done.await()) cached(url) else null
        } finally {
            val cancel = synchronized(this) {
                if (--task.waiters == 0) {
                    downloads.remove(url)
                    !task.done.isCompleted
                } else false
            }
            if (cancel) task.call.cancel()
        }
    }

    private fun enqueue(url: String, task: Download) {
        val started = System.nanoTime()
        fun fail(reason: String) {
            if (!task.call.isCanceled()) trace("stage=cache_download tookMs=${adElapsedMs(started)} failure=$reason")
            task.done.complete(false)
        }
        try {
            task.call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = fail(e.javaClass.simpleName)
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use { download(url, task, it) } }
                    if (result.getOrDefault(false)) task.done.complete(true)
                    else fail(result.exceptionOrNull()?.javaClass?.simpleName ?:
                        "unusable_response status=${response.code} range=${response.header("Content-Range") != null} bytes=${response.body?.contentLength()}")
                }
            })
        } catch (e: RuntimeException) {
            fail(e.javaClass.simpleName)
        }
    }

    // 已发布文件和所有在途写入共同受限。等待者尚未拿到读取句柄时也不允许驱逐。
    @Synchronized private fun reserve(url: String, task: Download, bytes: Long): Boolean {
        if (closed || downloads[url] !== task || bytes > capacity - reserved) return false
        val iterator = entries.iterator()
        while (bytesUsed > capacity - reserved - bytes || entries.size >= MAX_ENTRIES) {
            if (!iterator.hasNext()) return false
            val (key, entry) = iterator.next()
            if (entry.readers != 0 || key in downloads) continue
            if (!entry.file.delete() && entry.file.exists()) continue
            bytesUsed -= entry.size
            iterator.remove()
        }
        reserved += bytes
        task.reserved += bytes
        return true
    }

    /** 在 OkHttp 工作线程流式写入，只有收齐内容并原子重命名成功后才对外可见。 */
    private fun download(url: String, task: Download, response: Response): Boolean {
        if (response.code != 200 && response.code != 206) return false
        val body = response.body ?: return false
        val length = response.completeAdLength() ?: return false
        if (length == 0L || length > capacity) return false
        val file = File(dir, UUID.randomUUID().toString())
        val part = File(dir, file.name + ".part")
        try {
            if (!reserve(url, task, length.coerceAtLeast(0L))) return false
            val hash = MessageDigest.getInstance("SHA-256")
            val source = body.byteStream()
            val buffer = ByteArray(32 * 1024)
            var size = 0L
            part.outputStream().use { output ->
                while (!task.call.isCanceled()) {
                    val n = source.read(buffer)
                    if (n == -1) break
                    size += n
                    if (length >= 0 && size > length) return false
                    if (length < 0 && !reserve(url, task, n.toLong())) return false
                    output.write(buffer, 0, n)
                    hash.update(buffer, 0, n)
                }
            }
            if (size <= 0 || (length >= 0 && size != length) || task.call.isCanceled()) return false
            val digest = hash.digest().toByteString().hex()
            synchronized(this) {
                if (!reserve(url, task, 0) || !part.renameTo(file)) return false
                entries[url] = Entry(file, size, digest)
                bytesUsed += size
                reserved -= task.reserved
                task.reserved = 0
            }
            return true
        } finally {
            part.delete()
            val closing = synchronized(this) {
                reserved -= task.reserved
                closed
            }
            // close 的清理协程有可能刚列完目录，下载才创建 .part。最后一个写者补删空目录。
            if (closing) dir?.delete()
        }
    }

    override fun close() {
        val pending = synchronized(this) {
            if (closed) return
            closed = true
            entries.clear()
            bytesUsed = 0L
            downloads.values.toList().also { downloads.clear() }
        }
        pending.forEach { it.done.complete(false) }
        cleanup.launch {
            pending.forEach { it.call.cancel() }
            dir?.let(::remove)
        }
    }
}
