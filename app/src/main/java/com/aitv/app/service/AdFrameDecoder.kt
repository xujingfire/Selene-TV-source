package com.aitv.app.service

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer

internal class SegmentDataSource(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun close() = Unit
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0 || position >= bytes.size) return -1
        val pos = position.toInt()
        val count = minOf(size, bytes.size - pos)
        bytes.copyInto(buffer, offset, pos, pos + count)
        return count
    }
}

/**
 * Android 的 TS 提取器可能把 OPTION_CLOSEST 退化为上一关键帧。按显示时间顺序解码，
 * 一个分片只建一次解码器。任一目标缺帧时不提交审核，避免将一帧重复当成三帧。
 */
internal object AdFrameDecoder {
    private const val WIDTH = 320
    private const val HEIGHT = 180
    private const val MAX_DECODE_NS = 1_500_000_000L

    suspend fun decode(
        bytes: ByteArray,
        durationMs: Long,
        trace: (String) -> Unit = {},
    ): List<Bitmap>? {
        var stage = "extractor"
        var started = System.nanoTime()
        fun report(result: String) = trace("stage=$stage tookMs=${adElapsedMs(started)} result=$result")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(SegmentDataSource(bytes))
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: run {
                report("no_video")
                return null
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
            val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
            currentCoroutineContext().ensureActive()
            report("ok width=$width height=$height")
            stage = "codec"
            started = System.nanoTime()
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                currentCoroutineContext().ensureActive()
                report("ok")
                stage = "frames"
                return readFrames(extractor, codec, durationMs, trace)
            } finally {
                runCatching { codec.release() }
            }
        } catch (e: Exception) {
            if (stage != "frames") report(if (e is CancellationException) "cancelled" else "error")
            throw e
        } finally {
            runCatching { extractor.release() }
        }
    }

    private suspend fun readFrames(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationMs: Long,
        trace: (String) -> Unit,
    ): List<Bitmap>? {
        val start = System.nanoTime()
        val context = currentCoroutineContext()
        val info = MediaCodec.BufferInfo()
        val timesUs = longArrayOf(durationMs * 100, durationMs * 500, durationMs * 900)
        val frames = ArrayList<Bitmap>(timesUs.size)
        var firstPts: Long? = null
        var firstMs = -1L
        var decoded = 0
        var ended = false
        var result = "error"
        fun reject(reason: String): Nothing? {
            result = reason
            return null
        }
        try {
            while (System.nanoTime() - start < MAX_DECODE_NS) {
                context.ensureActive()
                // 有输入就继续喂帧并顺手取出可用输出。输入队列满或已结束才等待输出。
                val input = if (ended) -1 else codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val buffer = codec.getInputBuffer(input) ?: return reject("no_input_buffer")
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                val output = codec.dequeueOutputBuffer(info, if (input >= 0) 0L else 2_000L)
                if (output < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        decoded++
                        val pts = info.presentationTimeUs
                        val origin = firstPts ?: pts.also {
                            firstPts = it
                            firstMs = adElapsedMs(start)
                        }
                        val offset = pts - origin - timesUs[frames.size]
                        if (offset >= 0) {
                            if (offset > minOf(300_000L, durationMs * 200L)) return reject("pts_gap")
                            val image = codec.getOutputImage(output) ?: return reject("no_image")
                            frames += image.use { toBitmap(it) } ?: return reject("image_format")
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(output, false)
                }
                if (frames.size == timesUs.size) {
                    context.ensureActive()
                    result = "ok"
                    return frames
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return reject("early_end")
            }
            return reject("deadline")
        } catch (e: CancellationException) {
            result = "cancelled"
            throw e
        } finally {
            if (result != "ok") frames.forEach { it.recycle() }
            trace("stage=frames tookMs=${adElapsedMs(start)} result=$result firstMs=$firstMs " +
                "decoded=$decoded sampled=${frames.size}")
        }
    }

    // 每个目标行只批量读一次直接缓冲区，避免逐像素跨过 JNI 边界。末行可能没有填充字节。
    private class Plane(plane: Image.Plane, xs: IntArray, scale: Int) {
        private val buffer: ByteBuffer = plane.buffer.duplicate()
        private val stride = plane.rowStride
        private val step = plane.pixelStride
        private val left = xs.first() / scale
        private val offset = buffer.position() + left * step
        private val columns = IntArray(WIDTH) { (xs[it] / scale - left) * step }

        init {
            require(columns.last() in 0 until minOf(stride, 64 * 1024))
        }

        private val row = ByteArray(columns.last() + 1)

        fun readRow(y: Int) {
            buffer.position(offset + y * stride)
            buffer.get(row)
        }

        fun at(i: Int) = row[columns[i]].toInt() and 255
    }

    /** 直接按目标分辨率读 YUV，不分配原尺寸 RGB 位图。 */
    private fun toBitmap(image: Image): Bitmap? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val planes = image.planes
        val crop = image.cropRect
        if (planes.size < 3 || crop.isEmpty) return null
        val xs = IntArray(WIDTH) { crop.left + it * crop.width() / WIDTH }
        val y = Plane(planes[0], xs, 1)
        val u = Plane(planes[1], xs, 2)
        val v = Plane(planes[2], xs, 2)
        val pixels = IntArray(WIDTH * HEIGHT)
        for (j in 0 until HEIGHT) {
            val py = crop.top + j * crop.height() / HEIGHT
            y.readRow(py)
            u.readRow(py / 2)
            v.readRow(py / 2)
            for (i in 0 until WIDTH) {
                val luma = 298 * (y.at(i) - 16) + 128
                val cb = u.at(i) - 128
                val cr = v.at(i) - 128
                val r = ((luma + 409 * cr) shr 8).coerceIn(0, 255)
                val g = ((luma - 100 * cb - 208 * cr) shr 8).coerceIn(0, 255)
                val b = ((luma + 516 * cb) shr 8).coerceIn(0, 255)
                pixels[j * WIDTH + i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    }
}
