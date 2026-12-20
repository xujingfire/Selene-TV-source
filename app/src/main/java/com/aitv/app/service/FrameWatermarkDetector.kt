package com.aitv.app.service

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class FramePixels(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
)

data class WatermarkRegion(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val inLetterbox: Boolean,
)

data class WatermarkDetectionResult(
    val hasStaticWatermark: Boolean,
    val regions: List<WatermarkRegion>,
    val reason: String = "",
)

/**
 * 端侧轻量跨帧静态文字/水印检测器（零第三方依赖）。
 *
 * 原理：在片源不同时间点抽 2 帧（如 20s 与 90s），比较画面是否变化后：
 * 1. 检查上下黑边带内是否存在高重合度（IoU >= 0.55）且具备密集文字边缘的静态亮字（动态字幕会随对白变化而排除）。
 * 2. 检查四角区域是否存在高重合度（IoU >= 0.65）的固定文字/Logo 水印。
 */
object FrameWatermarkDetector {
    private const val TAG = "FrameWatermarkDetector"
    private const val SAMPLE_WIDTH = 320
    private const val SAMPLE_HEIGHT = 180
    private const val SEGMENT_FRAME_BYTE_BUDGET = 1024 * 1024
    internal const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"

    private val segmentClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    fun detectStaticWatermark(frameA: FramePixels, frameB: FramePixels): WatermarkDetectionResult {
        if (frameA.width <= 0 || frameA.height <= 0 ||
            frameA.width != frameB.width || frameA.height != frameB.height ||
            frameA.pixels.size < frameA.width * frameA.height ||
            frameB.pixels.size < frameB.width * frameB.height
        ) {
            return WatermarkDetectionResult(false, emptyList())
        }

        val w = frameA.width
        val h = frameA.height
        val lumaA = toLumaArray(frameA.pixels, w * h)
        val lumaB = toLumaArray(frameB.pixels, w * h)

        // 若两帧中央正片区域几乎完全静止（例如静帧片头/卡顿帧），跳过检测以免误报
        if (!hasCenterMotion(lumaA, lumaB, w, h)) {
            return WatermarkDetectionResult(false, emptyList())
        }

        val regions = mutableListOf<WatermarkRegion>()

        // 1. 顶部与底部黑边带静态文字检测
        detectLetterboxBand(lumaA, lumaB, w, h, 0, (h * 0.18f).toInt())?.let { regions.add(it) }
        detectLetterboxBand(lumaA, lumaB, w, h, (h * 0.82f).toInt(), h)?.let { regions.add(it) }

        // 2. 四角固定水印检测（若黑边未命中再或同步补充检测）
        val cw = (w * 0.28f).toInt().coerceAtLeast(8)
        val ch = (h * 0.14f).toInt().coerceAtLeast(6)
        val corners = listOf(
            intArrayOf(0, 0, cw, ch),
            intArrayOf(w - cw, 0, w, ch),
            intArrayOf(0, h - ch, cw, h),
            intArrayOf(w - cw, h - ch, w, h),
        )
        for (rect in corners) {
            val reg = detectCornerWatermark(lumaA, lumaB, w, h, rect[0], rect[1], rect[2], rect[3])
            if (reg != null && regions.none { overlaps(it, reg) }) {
                regions.add(reg)
            }
        }

        if (regions.isEmpty()) {
            return WatermarkDetectionResult(false, emptyList())
        }
        val reason = if (regions.any { it.inLetterbox }) "检测到黑边静态广告文字" else "检测到画面边角固定水印"
        return WatermarkDetectionResult(true, regions, reason)
    }

    private fun toLumaArray(pixels: IntArray, count: Int): IntArray {
        val out = IntArray(count)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            out[i] = (77 * r + 150 * g + 29 * b) ushr 8
        }
        return out
    }

    private fun hasCenterMotion(lumaA: IntArray, lumaB: IntArray, w: Int, h: Int): Boolean {
        val x0 = (w * 0.25f).toInt()
        val x1 = (w * 0.75f).toInt()
        val y0 = (h * 0.25f).toInt()
        val y1 = (h * 0.75f).toInt()
        var diffSum = 0L
        var count = 0
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                diffSum += abs(lumaA[row + x] - lumaB[row + x])
                count++
            }
        }
        return count > 0 && (diffSum.toFloat() / count) >= 2.0f
    }

    private fun detectLetterboxBand(
        lumaA: IntArray,
        lumaB: IntArray,
        w: Int,
        h: Int,
        yStart: Int,
        yEnd: Int,
    ): WatermarkRegion? {
        val bandRows = mutableListOf<Int>()
        for (y in yStart until yEnd) {
            val row = y * w
            var darkCount = 0
            for (x in 0 until w) {
                if (lumaA[row + x] < 28 && lumaB[row + x] < 28) {
                    darkCount++
                }
            }
            if (darkCount >= (w * 0.72f).toInt()) {
                bandRows.add(y)
            }
        }
        if (bandRows.size < 4) return null

        val bandTop = bandRows.first()
        val bandBottom = bandRows.last() + 1
        var intersection = 0
        var union = 0
        var transitions = 0
        var minX = w
        var minY = h
        var maxX = 0
        var maxY = 0

        for (y in bandRows) {
            val row = y * w
            var prevBoth = false
            for (x in 0 until w) {
                val aBright = lumaA[row + x] > 95
                val bBright = lumaB[row + x] > 95
                if (aBright || bBright) union++
                val both = aBright && bBright
                if (both) {
                    intersection++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                if (x > 0 && both != prevBoth) {
                    transitions++
                }
                prevBoth = both
            }
        }

        val bandArea = bandRows.size * w
        if (union < maxOf(12, (bandArea * 0.005f).toInt())) return null
        val iou = intersection.toFloat() / union.toFloat()
        if (iou < 0.55f || transitions < 8) return null

        return WatermarkRegion(
            left = minX.toFloat() / w,
            top = bandTop.toFloat() / h,
            right = (maxX + 1).toFloat() / w,
            bottom = bandBottom.toFloat() / h,
            inLetterbox = true,
        )
    }

    private fun detectCornerWatermark(
        lumaA: IntArray,
        lumaB: IntArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
    ): WatermarkRegion? {
        val area = (x1 - x0) * (y1 - y0)
        if (area <= 0) return null

        var intersection = 0
        var union = 0
        var transitions = 0
        var minX = x1
        var minY = y1
        var maxX = x0
        var maxY = y0

        for (y in y0 until y1) {
            val row = y * w
            var prevBoth = false
            for (x in x0 until x1) {
                val la = lumaA[row + x]
                val lb = lumaB[row + x]
                val aEdge = if (x > x0) abs(la - lumaA[row + x - 1]) > 45 && la > 110 else false
                val bEdge = if (x > x0) abs(lb - lumaB[row + x - 1]) > 45 && lb > 110 else false
                val aFg = la > 165 || aEdge
                val bFg = lb > 165 || bEdge
                if (aFg || bFg) union++
                val both = aFg && bFg
                if (both) {
                    intersection++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                if (x > x0 && both != prevBoth) transitions++
                prevBoth = both
            }
        }

        if (union == 0) return null
        val coverage = intersection.toFloat() / area.toFloat()
        val iou = intersection.toFloat() / union.toFloat()
        if (coverage !in 0.015f..0.35f || iou < 0.65f || transitions < 6) return null

        return WatermarkRegion(
            left = minX.toFloat() / w,
            top = minY.toFloat() / h,
            right = (maxX + 1).toFloat() / w,
            bottom = (maxY + 1).toFloat() / h,
            inLetterbox = false,
        )
    }

    private fun overlaps(a: WatermarkRegion, b: WatermarkRegion): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    /**
     * 扫描前 4KB 寻找连续 MPEG-TS 同步字节（0x47 间隔 188B），截去伪装头（如 PNG/JPG 伪装 TS 分片）。
     */
    internal fun trimToMpegTsSync(bytes: ByteArray): ByteArray {
        if (bytes.size <= 188) return bytes
        val sync = 0x47.toByte()
        val scanLimit = minOf(bytes.size - 189, 4096)
        for (i in 0..scanLimit) {
            if (bytes[i] == sync &&
                bytes[i + 188] == sync &&
                (i + 376 >= bytes.size || bytes[i + 376] == sync)
            ) {
                return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
            }
        }
        return bytes
    }

    // 低内存电视只允许一组本地解码器工作，前台和下一集预分析共用这把锁。
    private val lowRamDecoder = Mutex()

    internal suspend fun <T> withDecoder(
        lowRam: Boolean,
        trace: (String) -> Unit = {},
        block: suspend () -> T,
    ): T {
        if (!lowRam) return block()
        adStep("decoder_wait", trace) { lowRamDecoder.lock() }
        try {
            return block()
        } finally {
            lowRamDecoder.unlock()
        }
    }

    internal fun newAdSegmentLoader(
        lowRam: Boolean,
        cache: SmartSegmentCache? = null,
    ) = AdSegmentLoader(segmentClient, (if (lowRam) 2 else 4) * SEGMENT_FRAME_BYTE_BUDGET, cache)

    /** 下载完整分片后才占用解码器。回调只生成指纹和待发送的图片，返回前回收三帧。 */
    internal suspend fun <T> sampleAdSegment(
        segment: HlsTimelineSegment,
        loader: AdSegmentLoader,
        lowRam: Boolean,
        trace: (String) -> Unit,
        expectedDigest: String?,
        process: (List<Bitmap>, ByteArray) -> T?,
    ): T? {
        val durationMs = segment.endMs - segment.startMs
        if (segment.keyMethod == HlsDecryptor.Method.UNSUPPORTED || durationMs !in 500L..30_000L) {
            trace("stage=skip reason=unsupported_segment")
            return null
        }
        val data = loader.load(segment, trace) ?: return null
        if (expectedDigest != null && data.digest != expectedDigest) return null
        return withDecoder(lowRam, trace) {
            currentCoroutineContext().ensureActive()
            val plain = if (data.key == null) data.bytes else adStep("decrypt", trace) {
                HlsDecryptor.decryptCbc(data.bytes, data.key, HlsDecryptor.resolveIv(segment.ivHex, segment.sequence))
            }
            val bytes = trimToMpegTsSync(plain)
            if (bytes.size < 376 || bytes[0] != 0x47.toByte() || bytes[188] != 0x47.toByte()) {
                trace("stage=skip reason=invalid_ts")
                return@withDecoder null
            }
            val frames = AdFrameDecoder.decode(bytes, durationMs, trace) ?: return@withDecoder null
            try {
                currentCoroutineContext().ensureActive()
                process(frames, bytes)
            } finally {
                frames.forEach { it.recycle() }
            }
        }
    }

    /**
     * 直接下载单个 HLS 分片（最多采样 1MB，加密分片先 AES-128 解密并剥离伪装头），
     * 写临时本地文件后交给 [MediaMetadataRetriever] 抽帧——比直接传入远程 .m3u8 URL 稳定得多。
     */
    fun sampleFrameFromSegment(
        segment: HlsTimelineSegment,
        keyCache: MutableMap<String, ByteArray> = mutableMapOf(),
    ): Bitmap? {
        if (segment.keyMethod == HlsDecryptor.Method.UNSUPPORTED) return null
        val rawBytes = downloadBytesLimited(segment.url, SEGMENT_FRAME_BYTE_BUDGET) ?: return null
        if (rawBytes.isEmpty()) return null

        val plainBytes = if (segment.keyMethod == HlsDecryptor.Method.AES_128 && segment.keyUri != null) {
            val key = keyCache.getOrPut(segment.keyUri) {
                downloadBytesLimited(segment.keyUri, 4096) ?: return null
            }
            if (key.size != 16) return null
            val iv = HlsDecryptor.resolveIv(segment.ivHex, segment.sequence)
            runCatching { HlsDecryptor.decryptCbc(rawBytes, key, iv) }.getOrNull() ?: return null
        } else {
            rawBytes
        }

        val tsBytes = trimToMpegTsSync(plainBytes)
        val cacheDir = AppDataService.getCacheDirSync()
            ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        var tempFile: File? = null
        val retriever = MediaMetadataRetriever()
        return try {
            tempFile = File.createTempFile("aitv_frame_", ".ts", cacheDir)
            tempFile.writeBytes(tsBytes)
            retriever.setDataSource(tempFile.absolutePath)
            extractScaledFrame(retriever, 500_000L)
                ?: extractScaledFrame(retriever, 0L)
        } catch (e: Exception) {
            Log.d(TAG, "sampleFrameFromSegment failed for ${segment.url}: ${e.message}")
            null
        } finally {
            runCatching { retriever.release() }
            runCatching { tempFile?.delete() }
        }
    }

    /**
     * 复用同一个密钥缓存，从两个不同时间点的 HLS 分片抽取 320×180 位图。
     */
    fun sampleTwoFramesFromSegments(
        segA: HlsTimelineSegment,
        segB: HlsTimelineSegment,
    ): Pair<Bitmap, Bitmap>? {
        val keyCache = mutableMapOf<String, ByteArray>()
        val f1 = sampleFrameFromSegment(segA, keyCache) ?: return null
        if (segA.url == segB.url) {
            val copy = f1.copy(f1.config ?: Bitmap.Config.ARGB_8888, false)
            if (copy == null) {
                runCatching { f1.recycle() }
                return null
            }
            return f1 to copy
        }
        val f2 = sampleFrameFromSegment(segB, keyCache)
        if (f2 == null) {
            runCatching { f1.recycle() }
            return null
        }
        return f1 to f2
    }

    private fun downloadBytesLimited(url: String, maxBytes: Int): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .build()
        return try {
            segmentClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val stream = resp.body?.byteStream() ?: return null
                val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < maxBytes) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    val keep = minOf(n, maxBytes - total)
                    out.write(buf, 0, keep)
                    total += keep
                    if (keep < n) break
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.d(TAG, "downloadBytesLimited failed for $url: ${e.message}")
            null
        }
    }

    /**
     * 按指定时间戳列表批量抽取缩放帧（320×180）；仅建立一次 [MediaMetadataRetriever]。
     * 失败时回收已抽取的位图并安全返回空 Map。
     */
    fun sampleFramesAt(streamUrl: String, timestampsMs: List<Long>): Map<Long, Bitmap> {
        if (timestampsMs.isEmpty()) return emptyMap()
        val retriever = MediaMetadataRetriever()
        val captured = LinkedHashMap<Long, Bitmap>()
        return try {
            retriever.setDataSource(streamUrl, mapOf("User-Agent" to UA))
            for (ms in timestampsMs.distinct()) {
                val frame = extractScaledFrame(retriever, ms.coerceAtLeast(0L) * 1000L)
                if (frame != null) {
                    captured[ms] = frame
                }
            }
            captured
        } catch (e: Exception) {
            Log.d(TAG, "sampleFramesAt failed for $streamUrl: ${e.message}")
            captured.values.forEach { bmp -> runCatching { bmp.recycle() } }
            emptyMap()
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * 使用系统 [MediaMetadataRetriever] 抽取视频流 2 帧并缩放到 320×180；失败安全返回 null。
     */
    fun sampleTwoFrames(streamUrl: String): Pair<Bitmap, Bitmap>? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(streamUrl, mapOf("User-Agent" to UA))
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val (t1Us, t2Us) = when {
                durationMs >= 120_000L -> 20_000_000L to 90_000_000L
                durationMs > 10_000L -> (durationMs * 150L) to (durationMs * 450L)
                else -> 10_000_000L to 30_000_000L
            }
            val f1 = extractScaledFrame(retriever, t1Us) ?: return null
            val f2 = extractScaledFrame(retriever, t2Us)
            if (f2 == null) {
                f1.recycle()
                return null
            }
            f1 to f2
        } catch (e: Exception) {
            Log.d(TAG, "sampleTwoFrames failed for $streamUrl: ${e.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun toFramePixels(bitmap: Bitmap): FramePixels {
        val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        val w = software.width
        val h = software.height
        val pixels = IntArray(w * h)
        software.getPixels(pixels, 0, w, 0, 0, w, h)
        if (software !== bitmap) software.recycle()
        return FramePixels(w, h, pixels)
    }

    private fun extractScaledFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                SAMPLE_WIDTH,
                SAMPLE_HEIGHT,
            )
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } ?: return null

        val sw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            raw.config == Bitmap.Config.HARDWARE
        ) {
            raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
        } else {
            raw
        }
        return if (sw.width == SAMPLE_WIDTH && sw.height == SAMPLE_HEIGHT) {
            sw
        } else {
            Bitmap.createScaledBitmap(sw, SAMPLE_WIDTH, SAMPLE_HEIGHT, true).also {
                if (it !== sw) sw.recycle()
            }
        }
    }
}
