package com.aitv.app.service

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** 视频和音频提取器共用一个只读窗口。允许回读和跨页读取，堆占用不随缓存分片大小增长。 */
internal class AdSegmentInput private constructor(
    private val length: Long,
    private val key: ByteArray?,
    private val iv: ByteArray?,
    private val read: (Long, ByteArray) -> Unit,
) {
    companion object {
        private const val PAGE_SIZE = 64 * 1024

        fun cached(channel: FileChannel, key: ByteArray?, iv: ByteArray?) =
            AdSegmentInput(channel.size(), key, iv) { position, target ->
                val buffer = ByteBuffer.wrap(target)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, position + buffer.position()) <= 0) throw EOFException()
                }
            }

        fun memory(bytes: ByteArray, key: ByteArray? = null, iv: ByteArray? = null) =
            AdSegmentInput(bytes.size.toLong(), key, iv) { position, target ->
                bytes.copyInto(target, 0, position.toInt(), position.toInt() + target.size)
            }
    }

    private var raw = ByteArray(0)
    private var page = raw
    private var pageStart = -1L
    private var header = 0
    private var decryptedBytes = 0L
    private var decryptNanos = 0L
    val size get() = length - header

    @Synchronized fun report(trace: (String) -> Unit) {
        if (key != null) trace("stage=decrypt tookMs=${decryptNanos / 1_000_000} bytes=$decryptedBytes paged=true")
    }

    /** 只扫描第一页的包头，遇到不完整密文或无效 TS 时不送往解码器。 */
    fun prepareTs(): Boolean {
        if (length < 376 || (key != null && (iv == null || length % 16 != 0L))) return false
        loadPage(0)
        val offset = FrameWatermarkDetector.mpegTsOffset(page) ?: return false
        if (length - offset < 376) return false
        header = offset
        return true
    }

    private fun loadPage(start: Long) {
        if (start == pageStart) return
        pageStart = -1L
        val count = minOf(length - start, PAGE_SIZE.toLong()).toInt()
        if (raw.size != count) raw = ByteArray(count)
        read(start, raw)
        page = if (key == null) raw else {
            // CBC 分页从块边界开始，首块以外沿用紧邻的前一密文块。原始缓存始终保持密文。
            val pageIv = if (start == 0L) requireNotNull(iv) else ByteArray(16).also { read(start - 16, it) }
            val started = System.nanoTime()
            HlsDecryptor.decryptCbc(raw, key, pageIv).also {
                decryptNanos += System.nanoTime() - started
                decryptedBytes += it.size
            }
        }
        pageStart = start
    }

    @Synchronized fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (position < 0 || position >= size) return -1
        val total = minOf(count.toLong(), size - position).toInt()
        var copied = 0
        while (copied < total) {
            val absolute = header + position + copied
            loadPage(absolute / PAGE_SIZE * PAGE_SIZE)
            val within = (absolute - pageStart).toInt()
            val n = minOf(total - copied, page.size - within)
            if (n <= 0) throw EOFException()
            page.copyInto(buffer, offset + copied, within, within + n)
            copied += n
        }
        return total
    }
}
