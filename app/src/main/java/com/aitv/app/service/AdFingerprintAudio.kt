package com.aitv.app.service

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import kotlin.math.roundToInt

/** 复用视频提取器的分片读取窗口，读取前 384 毫秒 PCM。失败只影响匹配条件。 */
internal object AdFingerprintAudio {
    private const val WINDOWS = 8
    private const val WINDOW_MS = 48
    private val slots = Semaphore(2)

    fun decode(data: AdSegmentInput): Long? {
        if (data.size <= 0L || !slots.tryAcquire()) return null
        val start = System.nanoTime()
        try {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(SegmentDataSource(data))
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: return null)
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    return readPcm(extractor, codec, start)
                } finally {
                    codec.release()
                }
            } finally {
                extractor.release()
            }
        } catch (_: Exception) {
            // 部分电视不支持从 TS 内存片段解码音轨。
            return null
        } finally {
            slots.release()
        }
    }

    private fun readPcm(extractor: MediaExtractor, codec: MediaCodec, start: Long): Long? {
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var pcm: ShortArray? = null
        var filled = 0
        var rate = 0
        while (System.nanoTime() - start < 300_000_000L && !Thread.currentThread().isInterrupted) {
            if (!inputEnded) {
                val input = codec.dequeueInputBuffer(2_000)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input) ?: return null, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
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
                    val format = codec.getOutputFormat(output)
                    if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT
                    ) return null
                    val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (channels !in 1..8 || sampleRate !in 8_000..96_000) return null
                    if (pcm == null) {
                        rate = sampleRate
                        pcm = ShortArray(rate * WINDOW_MS / 1000 * WINDOWS)
                    }
                    if (sampleRate != rate) return null
                    val samples = codec.getOutputBuffer(output)?.order(ByteOrder.nativeOrder())?.asShortBuffer()
                        ?: return null
                    while (samples.remaining() >= channels) {
                        var sum = 0
                        for (i in 0 until channels) sum += samples.get()
                        pcm[filled++] = (sum / channels).toShort()
                        if (filled == pcm.size) return fingerprint(pcm, rate)
                    }
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } finally {
                codec.releaseOutputBuffer(output, false)
            }
        }
        return null
    }

    /** 八个窗口各取八个不同时间间隔的自相关符号，按能量归一化以容忍音量变化。 */
    internal fun fingerprint(pcm: ShortArray, rate: Int): Long? {
        val width = rate * WINDOW_MS / 1000
        if (rate !in 8_000..96_000 || pcm.size < width * WINDOWS) return null
        val lags = intArrayOf(1, 2, 3, 5, 8, 13, 21, 34).map { (it * rate / 8000.0).roundToInt() }
        var hash = 0L
        var active = 0
        for (w in 0 until WINDOWS) {
            val start = w * width
            val end = start + width
            var energy = 0L
            for (i in start until end) energy += pcm[i] * pcm[i]
            if (energy < width * 128L * 128L) continue
            active++
            for ((band, lag) in lags.withIndex()) {
                var correlation = 0L
                for (i in start + lag until end) correlation += pcm[i] * pcm[i - lag]
                if (correlation > energy / 5) hash = hash or (1L shl (w * 8 + band))
            }
        }
        // 静音和各窗口完全相同的平稳音缺少辨识度。
        return hash.takeIf { active >= 5 && (it xor (it ushr 8)) and 0x00ff_ffff_ffff_ffffL != 0L }
    }
}
