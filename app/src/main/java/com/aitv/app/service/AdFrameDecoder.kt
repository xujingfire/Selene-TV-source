package com.aitv.app.service

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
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

    suspend fun decode(bytes: ByteArray, durationMs: Long): List<Bitmap>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(SegmentDataSource(bytes))
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return readFrames(extractor, codec, durationMs)
            } finally {
                runCatching { codec.release() }
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    private suspend fun readFrames(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationMs: Long,
    ): List<Bitmap>? {
        val start = System.nanoTime()
        val info = MediaCodec.BufferInfo()
        val timesUs = longArrayOf(durationMs * 100, durationMs * 500, durationMs * 900)
        val frames = ArrayList<Bitmap>(timesUs.size)
        var firstPts: Long? = null
        var ended = false
        var success = false
        try {
            while (System.nanoTime() - start < MAX_DECODE_NS) {
                currentCoroutineContext().ensureActive()
                if (!ended) {
                    val input = codec.dequeueInputBuffer(2_000)
                    if (input >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(input) ?: return null, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            ended = true
                        } else {
                            codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 2_000)
                if (output < 0) continue
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val pts = info.presentationTimeUs
                        val origin = firstPts ?: pts.also { firstPts = it }
                        val offset = pts - origin - timesUs[frames.size]
                        if (offset >= 0) {
                            if (offset > minOf(300_000L, durationMs * 200L)) return null
                            val image = codec.getOutputImage(output) ?: return null
                            frames += image.use { toBitmap(it) } ?: return null
                            if (frames.size == timesUs.size) {
                                success = true
                                return frames
                            }
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } finally {
                    codec.releaseOutputBuffer(output, false)
                }
            }
            return null
        } finally {
            if (!success) frames.forEach { it.recycle() }
        }
    }

    private class Plane(plane: Image.Plane) {
        private val buffer: ByteBuffer = plane.buffer
        private val offset = buffer.position()
        private val row = plane.rowStride
        private val step = plane.pixelStride
        fun at(x: Int, y: Int) = buffer.get(offset + row * y + step * x).toInt() and 255
    }

    /** 直接按目标分辨率读 YUV，不分配原尺寸 RGB 位图。 */
    private fun toBitmap(image: Image): Bitmap? {
        if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return null
        val (y, u, v) = image.planes.map { Plane(it) }
        val crop = image.cropRect
        val pixels = IntArray(WIDTH * HEIGHT)
        for (j in 0 until HEIGHT) {
            val py = crop.top + j * crop.height() / HEIGHT
            for (i in 0 until WIDTH) {
                val px = crop.left + i * crop.width() / WIDTH
                val luma = 298 * (y.at(px, py) - 16) + 128
                val cb = u.at(px / 2, py / 2) - 128
                val cr = v.at(px / 2, py / 2) - 128
                val r = ((luma + 409 * cr) shr 8).coerceIn(0, 255)
                val g = ((luma - 100 * cb - 208 * cr) shr 8).coerceIn(0, 255)
                val b = ((luma + 516 * cb) shr 8).coerceIn(0, 255)
                pixels[j * WIDTH + i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    }
}
