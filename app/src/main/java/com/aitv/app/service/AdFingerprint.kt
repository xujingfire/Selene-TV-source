package com.aitv.app.service

import android.graphics.Bitmap
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/** 整个切片按时间顺序采样，避免仅凭一张推广图或一段重复配乐删除正片。 */
@Serializable
internal class AdFingerprint private constructor(
    val durationMs: Long,
    private val first: Long,
    private val middle: Long,
    private val last: Long,
    private val audio: Long?,
) {
    internal fun valid(): Boolean =
        durationMs in 500L..90_000L &&
            distance(first, middle) >= 6 && distance(middle, last) >= 6 && distance(first, last) >= 6

    internal fun fitsDuration(ms: Long): Boolean =
        ms in 500L..90_000L && abs(ms - durationMs) <= (minOf(ms, durationMs) / 50).coerceIn(40L, 120L)

    internal fun matches(other: AdFingerprint): Boolean {
        if (!fitsDuration(other.durationMs)) return false
        val a = distance(first, other.first)
        val b = distance(middle, other.middle)
        val c = distance(last, other.last)
        // 任意一边没有音频时收紧视觉阈值，音频明确冲突时即使三帧相同也不删。
        if (audio == null || other.audio == null) return maxOf(a, b, c) <= 3 && a + b + c <= 6
        return maxOf(a, b, c) <= 6 && a + b + c <= 12 && distance(audio, other.audio) <= 6
    }

    companion object {
        fun create(frames: List<Bitmap>, durationMs: Long, audio: () -> Long?): AdFingerprint? {
            if (frames.size != 3) return null
            val hashes = frames.map { frame ->
                if (frame.isRecycled) return null
                val small = Bitmap.createScaledBitmap(frame, SIZE, SIZE, true)
                val pixels = IntArray(SIZE * SIZE)
                try {
                    small.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
                } finally {
                    if (small !== frame) small.recycle()
                }
                perceptualHash(pixels) ?: return null
            }
            // 三帧过于相似时不会学习或匹配，省去第二次创建提取器和音频解码器。
            val visual = fromHashes(hashes, null, durationMs) ?: return null
            val sound = audio() ?: return visual
            return AdFingerprint(durationMs, visual.first, visual.middle, visual.last, sound)
        }

        fun audioFromSegment(data: ByteArray): Long? = audioFromSegment(AdSegmentInput.memory(data))

        fun audioFromSegment(data: AdSegmentInput): Long? = AdFingerprintAudio.decode(data)

        internal fun fromHashes(hashes: List<Long>, audio: Long?, durationMs: Long): AdFingerprint? {
            if (hashes.size != 3) return null
            return AdFingerprint(durationMs, hashes[0], hashes[1], hashes[2], audio).takeIf { it.valid() }
        }

        private fun distance(a: Long, b: Long): Int = (a xor b).countOneBits()

        private const val SIZE = 32
        private val basis = Array(8) { k ->
            DoubleArray(SIZE) { i -> cos(PI * (i + 0.5) * k / SIZE) / SIZE }
        }

        /** 32×32 灰度图的低频 8×8 DCT，忽略直流亮度，用其余 63 项的中位数生成 pHash。 */
        internal fun perceptualHash(pixels: IntArray): Long? {
            val luma = IntArray(SIZE * SIZE) { i ->
                val p = pixels[i]
                (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
            }
            val rows = DoubleArray(SIZE * 8)
            for (y in 0 until SIZE) for (u in 0..7) {
                var sum = 0.0
                for (x in 0 until SIZE) sum += luma[y * SIZE + x] * basis[u][x]
                rows[y * 8 + u] = sum
            }
            val ac = DoubleArray(63) { i ->
                val u = (i + 1) % 8
                val v = (i + 1) / 8
                var sum = 0.0
                for (y in 0 until SIZE) sum += rows[y * 8 + u] * basis[v][y]
                sum
            }
            // 黑屏、纯色、只有上下黑边等低信息画面不参与比对。
            if (ac.count { abs(it) > 1.0 } < 10) return null
            val median = ac.sortedArray()[31]
            var hash = 0L
            for (i in ac.indices) if (ac[i] > median) hash = hash or (1L shl i)
            return hash
        }
    }
}
