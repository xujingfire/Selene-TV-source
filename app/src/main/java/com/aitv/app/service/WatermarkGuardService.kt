package com.aitv.app.service

import android.graphics.Bitmap
import android.util.Log
import com.aitv.app.data.local.LocalStore
import com.aitv.app.model.WatermarkFingerprint
import com.aitv.app.screen.player.CapturedVideoFrame
import kotlin.math.abs

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

data class BlackTextCardCandidate(
    val textBox: NormalizedRect,
    val fingerprintHash: Long,
    val darkRatio: Float,
    val brightRatio: Float,
)

data class MaskHit(
    val screenRect: NormalizedRect,
    val source: String,
    val detail: String,
)

/**
 * 联合文字广告水印守护服务：
 * 1. 本地像素毫秒预筛黑底亮字广告卡（过滤正常剧情与纯黑转场）；
 * 2. 查本地 64-bit 感知指纹水印库（< 5ms 秒级局部黑遮罩）；
 * 3. 未命中则局部裁剪送离线中文 OCR（ML Kit）比对广告词库，命中即自动学习入库；
 * 4. OCR 未覆盖的新套路文案时可选走云端 AI 视觉兜底确认并自动入库。
 */
object WatermarkGuardService {
    private const val TAG = "WatermarkGuardService"

    private const val DARK_LUMA_THRESHOLD = 28
    private const val BRIGHT_LUMA_THRESHOLD = 90
    private const val MIN_DARK_RATIO = 0.78f
    private const val MIN_BRIGHT_RATIO = 0.0025f
    private const val MAX_BRIGHT_RATIO = 0.18f
    private const val MIN_TRANSITIONS = 12
    private const val PAD_X = 0.025f
    private const val PAD_Y = 0.03f
    private const val MAX_HAMMING_MATCH = 10
    private const val MAX_HAMMING_BENIGN = 8
    private const val MAX_POS_DELTA = 0.15f

    private val STRONG_AD_KEYWORDS = listOf(
        "赞助播出", "赞助商", "独家赞助", "友情赞助", "诚招代理",
        "开元棋牌", "新葡京", "威尼斯人", "太阳城", "金沙娱乐", "银河娱乐",
        "永利", "葡京", "澳门", "棋牌", "捕鱼", "美女视讯", "真人视讯",
        "电子游艺", "体育投注", "六合彩", "博彩", "赌博",
        "注册送", "首存送", "充就送", "提现秒到", "免费试玩",
        "官方网址", "最新网址", "永久域名", "防失联",
        "加微信", "加qq", "飞机群", "纸飞机",
        "资源站", "采集站", "全网首发", "免费看片", "约炮", "同城交友",
    )

    private val DOMAIN_REGEX = Regex(
        """[a-z0-9-]{2,}\s*\.\s*(?:com|cn|net|org|vip|cc|tv|xyz|top|app|bet|club|icu|me|pw|info|wang)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val CONTACT_REGEX = Regex(
        """(?:微信|vx|wx|qq|tg|飞机|纸飞机)\s*[:：]?\s*[a-z0-9_-]{5,}""",
        RegexOption.IGNORE_CASE,
    )

    private val libraryLock = Any()
    @Volatile
    private var libraryCache: MutableList<WatermarkFingerprint>? = null

    /**
     * 预筛黑屏文字广告卡，计算局部文本安全外接框与区域内 64-bit dHash 指纹。
     * 正常正片画面或纯黑转场快速返回 null。
     */
    fun detectBlackTextCard(frame: FramePixels): BlackTextCardCandidate? {
        val w = frame.width
        val h = frame.height
        val total = w * h
        if (w <= 8 || h <= 8 || frame.pixels.size < total) return null

        val luma = IntArray(total)
        var darkCount = 0
        var brightCount = 0
        var transitions = 0

        for (y in 0 until h) {
            val row = y * w
            var prevBright = false
            for (x in 0 until w) {
                val c = frame.pixels[row + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val yVal = (77 * r + 150 * g + 29 * b) ushr 8
                luma[row + x] = yVal
                if (yVal < DARK_LUMA_THRESHOLD) darkCount++
                val isBright = yVal > BRIGHT_LUMA_THRESHOLD
                if (isBright) brightCount++
                if (x > 0 && isBright != prevBright) transitions++
                prevBright = isBright
            }
        }

        val darkRatio = darkCount.toFloat() / total.toFloat()
        val brightRatio = brightCount.toFloat() / total.toFloat()
        if (darkRatio < MIN_DARK_RATIO ||
            brightRatio !in MIN_BRIGHT_RATIO..MAX_BRIGHT_RATIO ||
            transitions < MIN_TRANSITIONS
        ) {
            return null
        }

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (luma[row + x] > BRIGHT_LUMA_THRESHOLD && hasBrightNeighbor(luma, w, h, x, y)) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX <= minX || maxY <= minY) return null
        val rawW = (maxX - minX + 1).toFloat() / w.toFloat()
        val rawH = (maxY - minY + 1).toFloat() / h.toFloat()
        if (rawW < 0.03f || rawH < 0.015f) return null

        val box = NormalizedRect(
            left = (minX.toFloat() / w - PAD_X).coerceIn(0f, 1f),
            top = (minY.toFloat() / h - PAD_Y).coerceIn(0f, 1f),
            right = ((maxX + 1).toFloat() / w + PAD_X).coerceIn(0f, 1f),
            bottom = ((maxY + 1).toFloat() / h + PAD_Y).coerceIn(0f, 1f),
        )
        val bw = box.right - box.left
        val bh = box.bottom - box.top
        if (bw < 0.05f || bh < 0.03f || bw * bh > 0.70f) return null

        val hash = computeRegionDHash(luma, w, h, minX, minY, maxX, maxY)
        return BlackTextCardCandidate(
            textBox = box,
            fingerprintHash = hash,
            darkRatio = darkRatio,
            brightRatio = brightRatio,
        )
    }

    private fun hasBrightNeighbor(luma: IntArray, w: Int, h: Int, x: Int, y: Int): Boolean {
        val y0 = (y - 1).coerceAtLeast(0)
        val y1 = (y + 1).coerceAtMost(h - 1)
        val x0 = (x - 1).coerceAtLeast(0)
        val x1 = (x + 1).coerceAtMost(w - 1)
        for (ny in y0..y1) {
            val row = ny * w
            for (nx in x0..x1) {
                if (nx == x && ny == y) continue
                if (luma[row + nx] > BRIGHT_LUMA_THRESHOLD) return true
            }
        }
        return false
    }

    private fun computeRegionDHash(
        luma: IntArray,
        w: Int,
        h: Int,
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int,
    ): Long {
        val spanX = (maxX - minX).coerceAtLeast(1)
        val spanY = (maxY - minY).coerceAtLeast(1)
        var hash = 0L
        var bit = 0
        for (r in 0 until 8) {
            val sy = (minY + ((r + 0.5f) / 8f * spanY).toInt()).coerceIn(0, h - 1)
            val row = sy * w
            val samples = IntArray(9) { c ->
                val sx = (minX + ((c + 0.5f) / 9f * spanX).toInt()).coerceIn(0, w - 1)
                luma[row + sx]
            }
            for (c in 0 until 8) {
                if (samples[c] > samples[c + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun matchFingerprint(
        candidate: BlackTextCardCandidate,
        library: List<WatermarkFingerprint>,
    ): WatermarkFingerprint? {
        var best: WatermarkFingerprint? = null
        var bestDist = Int.MAX_VALUE
        val box = candidate.textBox
        for (fp in library) {
            if (abs(fp.top - box.top) > MAX_POS_DELTA || abs(fp.bottom - box.bottom) > MAX_POS_DELTA) {
                continue
            }
            val dist = hammingDistance(fp.hash, candidate.fingerprintHash)
            if (dist <= MAX_HAMMING_MATCH && dist < bestDist) {
                best = fp
                bestDist = dist
            }
        }
        return best
    }

    /**
     * 判断 OCR 文本是否命中广告规则；命中共返回触发关键词/类型说明，正常演职员表或字幕返回 null。
     */
    fun isAdText(
        recognizedText: String,
        customKeywords: List<String> = emptyList(),
    ): String? {
        val clean = recognizedText.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase()
        val compact = lower.replace(Regex("""[\s·•\-_—:：,，.。!！?？【】\[\]()（）]"""), "")

        for (kw in STRONG_AD_KEYWORDS) {
            if (compact.contains(kw.lowercase()) || lower.contains(kw.lowercase())) {
                return kw
            }
        }

        for (custom in customKeywords) {
            val ck = custom.trim().lowercase()
            if (ck.isNotEmpty() && (lower.contains(ck) || compact.contains(ck))) {
                return custom.trim()
            }
        }

        val hasMainBusinessCombo = compact.contains("主营") &&
            listOf("棋牌", "电子", "视讯", "捕鱼", "彩票", "体育", "娱乐", "注册", "送", "888")
                .any { compact.contains(it) }
        if (hasMainBusinessCombo) return "主营推广文案"

        val hasSponsorCombo = compact.contains("赞助") &&
            listOf("播出", "观看", "呈现", "官网", "网址", "com", "net", "vip", "cc")
                .any { compact.contains(it) }
        if (hasSponsorCombo) return "赞助推广文案"

        DOMAIN_REGEX.find(lower)?.let { m ->
            return "推广域名 ${m.value.replace(" ", "")}"
        }
        CONTACT_REGEX.find(lower)?.let {
            return "推广联系方式"
        }

        return null
    }

    fun mapToScreenRect(
        box: NormalizedRect,
        surfaceLeft: Float,
        surfaceTop: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
    ): NormalizedRect {
        val l = (surfaceLeft + box.left * surfaceWidth).coerceIn(0f, 1f)
        val t = (surfaceTop + box.top * surfaceHeight).coerceIn(0f, 1f)
        val r = (surfaceLeft + box.right * surfaceWidth).coerceIn(l, 1f)
        val b = (surfaceTop + box.bottom * surfaceHeight).coerceIn(t, 1f)
        return NormalizedRect(l, t, r, b)
    }

    private fun ensureLibraryLoaded(): MutableList<WatermarkFingerprint> {
        libraryCache?.let { return it }
        return synchronized(libraryLock) {
            libraryCache ?: runCatching { LocalStore.getWatermarkFingerprints() }
                .getOrDefault(emptyList())
                .toMutableList()
                .also { libraryCache = it }
        }
    }

    fun getLibrarySize(): Int = synchronized(libraryLock) { ensureLibraryLoaded().size }

    fun clearLibrary() {
        synchronized(libraryLock) {
            ensureLibraryLoaded().clear()
            runCatching { LocalStore.clearWatermarkFingerprints() }
        }
    }

    private fun learnFingerprint(
        candidate: BlackTextCardCandidate,
        sampleText: String,
        source: String,
    ) {
        synchronized(libraryLock) {
            val lib = ensureLibraryLoaded()
            if (lib.any { hammingDistance(it.hash, candidate.fingerprintHash) <= 6 }) return
            val entry = WatermarkFingerprint(
                hash = candidate.fingerprintHash,
                left = candidate.textBox.left,
                top = candidate.textBox.top,
                right = candidate.textBox.right,
                bottom = candidate.textBox.bottom,
                sampleText = sampleText.take(64),
                source = source,
                createdAt = System.currentTimeMillis(),
            )
            lib.add(0, entry)
            runCatching { LocalStore.saveWatermarkFingerprints(lib) }
        }
    }

    /**
     * 联合判定黑屏文字广告卡：
     * 指纹命中（<5ms）→ 本地中文 OCR + 词库（自动入库）→ 云端 AI 兜底（自动入库）。
     */
    suspend fun evaluateCandidate(
        candidate: BlackTextCardCandidate,
        captureHighRes: suspend () -> CapturedVideoFrame?,
        benignHashes: MutableSet<Long>,
        surfaceRect: NormalizedRect,
    ): MaskHit? {
        if (benignHashes.any { hammingDistance(it, candidate.fingerprintHash) <= MAX_HAMMING_BENIGN }) {
            return null
        }

        val snapshot = synchronized(libraryLock) { ensureLibraryLoaded().toList() }
        val matchedFp = matchFingerprint(candidate, snapshot)
        if (matchedFp != null) {
            val screenRect = mapToScreenRect(
                candidate.textBox,
                surfaceRect.left,
                surfaceRect.top,
                surfaceRect.right - surfaceRect.left,
                surfaceRect.bottom - surfaceRect.top,
            )
            Log.i(TAG, "Watermark mask hit via local fingerprint: sample=${matchedFp.sampleText}")
            return MaskHit(screenRect, source = "fingerprint", detail = matchedFp.sampleText)
        }

        val highFrame = captureHighRes() ?: return null
        var cropBmp: Bitmap? = null
        return try {
            val srcBmp = highFrame.bitmap
            val w = srcBmp.width
            val h = srcBmp.height
            if (w <= 0 || h <= 0) return null

            val x0 = (((candidate.textBox.left - 0.04f).coerceIn(0f, 1f)) * w).toInt().coerceIn(0, w - 1)
            val y0 = (((candidate.textBox.top - 0.04f).coerceIn(0f, 1f)) * h).toInt().coerceIn(0, h - 1)
            val x1 = (((candidate.textBox.right + 0.04f).coerceIn(0f, 1f)) * w).toInt().coerceIn(x0 + 1, w)
            val y1 = (((candidate.textBox.bottom + 0.04f).coerceIn(0f, 1f)) * h).toInt().coerceIn(y0 + 1, h)
            val cropW = x1 - x0
            val cropH = y1 - y0
            val targetScreenRect = mapToScreenRect(
                candidate.textBox,
                highFrame.surfaceLeftFrac,
                highFrame.surfaceTopFrac,
                highFrame.surfaceWidthFrac,
                highFrame.surfaceHeightFrac,
            )

            val ocrText = if (cropW >= 16 && cropH >= 16) {
                cropBmp = Bitmap.createBitmap(srcBmp, x0, y0, cropW, cropH)
                LocalOcrService.recognizeText(cropBmp)
            } else {
                LocalOcrService.recognizeText(srcBmp)
            }

            if (!ocrText.isNullOrBlank()) {
                val customKeywords = runCatching { LocalStore.getCustomWatermarkKeywords() }.getOrDefault(emptyList())
                val adReason = isAdText(ocrText, customKeywords)
                if (adReason != null) {
                    learnFingerprint(candidate, ocrText, source = "ocr")
                    Log.i(TAG, "Watermark mask hit via local OCR ($adReason): $ocrText")
                    return MaskHit(targetScreenRect, source = "ocr", detail = adReason)
                }
            }

            if (AppDataService.hasAiVisionConfigSync()) {
                val aiVerdict = AiVisionService.isAdFrame(srcBmp)
                if (aiVerdict == true) {
                    learnFingerprint(candidate, ocrText ?: "AI识别文字广告", source = "ai")
                    Log.i(TAG, "Watermark mask hit via AI fallback: ocr=$ocrText")
                    return MaskHit(targetScreenRect, source = "ai", detail = "AI识别文字广告")
                } else if (aiVerdict == false) {
                    benignHashes.add(candidate.fingerprintHash)
                    return null
                }
            } else if (!ocrText.isNullOrBlank() && ocrText.length >= 2) {
                benignHashes.add(candidate.fingerprintHash)
            }
            null
        } finally {
            runCatching { cropBmp?.recycle() }
            runCatching { highFrame.bitmap.recycle() }
        }
    }
}
