package com.aitv.app.service

import java.net.URI
import kotlin.math.roundToLong

data class AdTimeRange(
    val startMs: Long,
    val endMs: Long,
    val reason: String,
    val startSegmentIndex: Int = -1,
    val endSegmentIndex: Int = -1,
)

data class HlsStripResult(
    val playlist: String,
    val removedSegmentCount: Int,
    val removedRangeCount: Int,
    val removedDurationMs: Long,
)

data class HlsTimelineSegment(
    val index: Int,
    val sequence: Long,
    val url: String,
    val startMs: Long,
    val endMs: Long,
    val keyMethod: HlsDecryptor.Method = HlsDecryptor.Method.NONE,
    val keyUri: String? = null,
    val ivHex: String? = null,
)

data class HlsAdReport(
    val totalDurationSec: Double,
    val totalSegments: Int,
    val discontinuityCount: Int,
    val suspectedAdRanges: List<AdTimeRange>,
    val adSegmentCount: Int,
    val adDurationSec: Double,
    val reasons: List<String>,
) {
    val hasAd: Boolean get() = adSegmentCount > 0
}

/**
 * 纯 Kotlin 的 HLS (m3u8) 切片广告分析器：零网络/Android 依赖。
 *
 * 识别策略：
 * 1. 夹心 / 异域 / 异目录 `#EXT-X-DISCONTINUITY` 分段（时长 2~90s 且占比 < 20%）。
 * 2. 无 DISCONTINUITY 标签时的异域突刺（主域名占比 >= 70% 时突然切到其他域名 2~90s）。
 * 3. URL 命中显式广告路径关键词。
 */
object HlsAdAnalyzer {

    private val AD_KEYWORDS = listOf(
        "/ad/", "/ads/", "/adv/", "guanggao", "advert", "casino", "macau", "_ad.", "/gg/",
    )

    private data class SegmentInfo(
        val index: Int,
        val url: String,
        val host: String,
        val dirPrefix: String,
        val durationSec: Double,
        val startMs: Long,
        val endMs: Long,
        val groupId: Int,
        val hasAdKeyword: Boolean,
    )

    private data class GroupInfo(
        val groupId: Int,
        val segments: List<SegmentInfo>,
        val durationSec: Double,
        val dominantHost: String,
        val dominantDir: String,
    )

    /**
     * 若 [masterM3u8] 为含独立音频/字幕轨道引用的 Master Playlist（`#EXT-X-MEDIA` 含 `URI=`），
     * 返回 true，调用方应放弃压平为单媒体列表，避免丢失独立音轨。
     */
    fun hasExternalMediaTracks(masterM3u8: String): Boolean {
        for (raw in masterM3u8.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                line.contains("URI=", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * 若 [masterM3u8] 为 Master Playlist（含 `#EXT-X-STREAM-INF`），提取最高码率（`BANDWIDTH` 最大，
     * 缺省按首条）媒体播放列表的绝对 URL；否则返回 null。
     */
    fun extractBestVariantUrl(masterM3u8: String, baseUrl: String): String? {
        var expectVariantUrl = false
        var currentBandwidth = -1L
        var bestBandwidth = -1L
        var bestUrl: String? = null
        var firstUrl: String? = null
        for (raw in masterM3u8.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                expectVariantUrl = true
                currentBandwidth = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                    .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
                continue
            }
            if (expectVariantUrl && !line.startsWith("#")) {
                val resolved = resolveUrl(line, baseUrl)
                if (firstUrl == null) firstUrl = resolved
                if (currentBandwidth > bestBandwidth) {
                    bestBandwidth = currentBandwidth
                    bestUrl = resolved
                }
                expectVariantUrl = false
                currentBandwidth = -1L
            }
        }
        return bestUrl ?: firstUrl
    }

    /**
     * 若 [masterM3u8] 为 Master Playlist（含 `#EXT-X-STREAM-INF`），提取第一条媒体播放列表的绝对 URL；
     * 否则返回 null。
     */
    fun extractFirstVariantUrl(masterM3u8: String, baseUrl: String): String? {
        var expectVariantUrl = false
        for (raw in masterM3u8.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                expectVariantUrl = true
                continue
            }
            if (expectVariantUrl && !line.startsWith("#")) {
                return resolveUrl(line, baseUrl)
            }
        }
        return null
    }

    /**
     * 解析媒体播放列表的完整时间线（含序号与分段加密信息），供按时间点定位 `.ts` 分片抽帧。
     */
    fun parseTimelineSegments(m3u8Content: String, baseUrl: String): List<HlsTimelineSegment> {
        if (m3u8Content.isBlank()) return emptyList()
        if (m3u8Content.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return emptyList()

        val result = mutableListOf<HlsTimelineSegment>()
        var pendingDuration = 0.0
        var hasPendingInf = false
        var cursorUs = 0L
        var nextSequence = 0L
        var seenSegment = false
        var keyMethod = HlsDecryptor.Method.NONE
        var keyUri: String? = null
        var ivHex: String? = null

        for (raw in m3u8Content.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    if (!seenSegment) {
                        nextSequence = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                    }
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val normalizedLine = "#EXT-X-KEY:" + line.substringAfter(":")
                    val tag = HlsDecryptor.parseKeyTag(normalizedLine, baseUrl)
                    if (tag != null) {
                        keyMethod = tag.method
                        keyUri = tag.keyUri
                        ivHex = tag.ivHex
                    }
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val durStr = line.substringAfter(":").substringBefore(",").trim()
                    pendingDuration = durStr.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                    hasPendingInf = true
                }
                !line.startsWith("#") -> {
                    seenSegment = true
                    val absUrl = resolveUrl(line, baseUrl)
                    val dur = if (hasPendingInf) pendingDuration else 0.0
                    val durUs = (dur * 1_000_000.0).roundToLong()
                    val startMs = cursorUs / 1000L
                    cursorUs += durUs
                    val endMs = cursorUs / 1000L
                    result.add(
                        HlsTimelineSegment(
                            index = result.size,
                            sequence = nextSequence++,
                            url = absUrl,
                            startMs = startMs,
                            endMs = endMs,
                            keyMethod = keyMethod,
                            keyUri = keyUri,
                            ivHex = ivHex,
                        ),
                    )
                    pendingDuration = 0.0
                    hasPendingInf = false
                }
            }
        }
        return result
    }

    /** 按播放时间戳定位对应的切片；超出首尾时分别钳位至首片或末片。 */
    fun findSegmentAt(segments: List<HlsTimelineSegment>, timeMs: Long): HlsTimelineSegment? {
        if (segments.isEmpty()) return null
        if (timeMs <= segments.first().startMs) return segments.first()
        return segments.firstOrNull { timeMs in it.startMs until it.endMs } ?: segments.last()
    }

    /** 根据总时长为双帧对比选出两个间隔合理的采样时间戳。 */
    fun pickSampleTwoTimestamps(segments: List<HlsTimelineSegment>): Pair<Long, Long>? {
        if (segments.isEmpty()) return null
        val totalMs = segments.last().endMs
        return when {
            totalMs >= 120_000L -> 20_000L to 90_000L
            totalMs >= 20_000L -> (totalMs * 15L / 100L) to (totalMs * 55L / 100L)
            segments.size >= 2 -> segments.first().startMs to segments[segments.size / 2].startMs
            else -> segments.first().startMs to segments.first().startMs
        }
    }

    fun analyze(m3u8Content: String, baseUrl: String): HlsAdReport {
        if (m3u8Content.isBlank()) {
            return emptyReport()
        }
        // Master playlist 不直接含分片时长与 DISCONTINUITY 结构
        if (m3u8Content.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            return emptyReport()
        }

        val segments = mutableListOf<SegmentInfo>()
        var pendingDuration = 0.0
        var hasPendingInf = false
        var groupId = 0
        var discontinuityCount = 0
        var cursorUs = 0L

        for (raw in m3u8Content.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val durStr = line.substringAfter(":").substringBefore(",").trim()
                    pendingDuration = durStr.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                    hasPendingInf = true
                }
                line.equals("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    discontinuityCount++
                    if (segments.isNotEmpty()) {
                        groupId++
                    }
                }
                !line.startsWith("#") -> {
                    val absUrl = resolveUrl(line, baseUrl)
                    val (host, dir) = parseHostAndDir(absUrl)
                    val dur = if (hasPendingInf) pendingDuration else 0.0
                    val durUs = (dur * 1_000_000.0).roundToLong()
                    val startMs = cursorUs / 1000L
                    cursorUs += durUs
                    val endMs = cursorUs / 1000L
                    val lowerUrl = absUrl.lowercase()
                    segments.add(
                        SegmentInfo(
                            index = segments.size,
                            url = absUrl,
                            host = host,
                            dirPrefix = dir,
                            durationSec = dur,
                            startMs = startMs,
                            endMs = endMs,
                            groupId = groupId,
                            hasAdKeyword = AD_KEYWORDS.any { lowerUrl.contains(it) },
                        )
                    )
                    pendingDuration = 0.0
                    hasPendingInf = false
                }
            }
        }

        if (segments.isEmpty()) {
            return emptyReport()
        }

        val totalDuration = segments.sumOf { it.durationSec }
        val markedReasons = LinkedHashMap<Int, String>()

        // 短片 / 预告片（<= 60s 或 < 3 片）不做启发式误判，仅在显式命中广告 URL 时标记
        val isShortClip = totalDuration <= 60.0 || segments.size < 3
        if (isShortClip) {
            for (seg in segments) {
                if (seg.hasAdKeyword) {
                    markedReasons[seg.index] = "广告关键词路径"
                }
            }
            return buildReport(totalDuration, segments, discontinuityCount, markedReasons)
        }

        // 规则 1：#EXT-X-DISCONTINUITY 分组检测
        val groups = segments.groupBy { it.groupId }.values.map { list ->
            val dur = list.sumOf { it.durationSec }
            val domHost = list.groupingBy { it.host }.eachCount().maxByOrNull { it.value }?.key ?: ""
            val domDir = list.groupingBy { it.dirPrefix }.eachCount().maxByOrNull { it.value }?.key ?: ""
            GroupInfo(
                groupId = list.first().groupId,
                segments = list,
                durationSec = dur,
                dominantHost = domHost,
                dominantDir = domDir,
            )
        }

        if (groups.size >= 2) {
            val mainGroup = groups.maxByOrNull { it.durationSec }
            val mainHost = mainGroup?.dominantHost.orEmpty()
            val mainDir = mainGroup?.dominantDir.orEmpty()

            groups.forEachIndexed { gi, g ->
                val dur = g.durationSec
                val ratio = if (totalDuration > 0.0) dur / totalDuration else 1.0
                if (dur in 2.0..90.0 && ratio < 0.20) {
                    val isSandwiched = gi > 0 &&
                        gi < groups.lastIndex &&
                        groups[gi - 1].durationSec > dur &&
                        groups[gi + 1].durationSec > dur
                    val hostDiffers = mainHost.isNotEmpty() && g.dominantHost != mainHost
                    val dirDiffers = mainDir.isNotEmpty() && g.dominantDir != mainDir
                    val keywordHit = g.segments.any { it.hasAdKeyword }

                    val reason = when {
                        keywordHit -> "DISCONTINUITY 广告路径切片"
                        isSandwiched && (hostDiffers || dirDiffers) -> "夹心异源插播切片"
                        isSandwiched -> "夹心 DISCONTINUITY 插播切片"
                        hostDiffers || dirDiffers -> "DISCONTINUITY 异源/异目录切片"
                        else -> null
                    }
                    if (reason != null) {
                        g.segments.forEach { markedReasons.putIfAbsent(it.index, reason) }
                    }
                }
            }
        }

        // 规则 2：无 DISCONTINUITY（或漏标）时的异域突刺 / 显式广告关键词突刺
        val hostDurations = segments.groupBy { it.host }.mapValues { (_, list) -> list.sumOf { it.durationSec } }
        val topHostEntry = hostDurations.maxByOrNull { it.value }
        val primaryHost = if (topHostEntry != null && totalDuration > 0.0 && topHostEntry.value / totalDuration >= 0.70) {
            topHostEntry.key
        } else {
            null
        }

        var idx = 0
        while (idx < segments.size) {
            val seg = segments[idx]
            val foreign = primaryHost != null && seg.host != primaryHost
            if (!foreign && !seg.hasAdKeyword) {
                idx++
                continue
            }
            val runStart = idx
            var runDur = 0.0
            var anyKeyword = false
            while (idx < segments.size) {
                val cur = segments[idx]
                val curForeign = primaryHost != null && cur.host != primaryHost
                if (!curForeign && !cur.hasAdKeyword) break
                runDur += cur.durationSec
                if (cur.hasAdKeyword) anyKeyword = true
                idx++
            }
            val ratio = if (totalDuration > 0.0) runDur / totalDuration else 1.0
            val matchesSpike = (runDur in 2.0..90.0 && ratio < 0.20) || (anyKeyword && ratio < 0.35)
            if (matchesSpike) {
                val reason = if (anyKeyword) "广告关键词切片" else "异域插播突刺"
                for (k in runStart until idx) {
                    markedReasons.putIfAbsent(segments[k].index, reason)
                }
            }
        }

        return buildReport(totalDuration, segments, discontinuityCount, markedReasons)
    }

    private fun buildReport(
        totalDuration: Double,
        segments: List<SegmentInfo>,
        discontinuityCount: Int,
        markedReasons: Map<Int, String>,
    ): HlsAdReport {
        if (markedReasons.isEmpty()) {
            return HlsAdReport(
                totalDurationSec = totalDuration,
                totalSegments = segments.size,
                discontinuityCount = discontinuityCount,
                suspectedAdRanges = emptyList(),
                adSegmentCount = 0,
                adDurationSec = 0.0,
                reasons = emptyList(),
            )
        }

        val sortedIndices = markedReasons.keys.sorted()
        val ranges = mutableListOf<AdTimeRange>()
        var rangeStartIdx = sortedIndices.first()
        var rangePrevIdx = rangeStartIdx
        var currentReason = markedReasons[rangeStartIdx].orEmpty()

        for (i in 1 until sortedIndices.size) {
            val curIdx = sortedIndices[i]
            if (curIdx == rangePrevIdx + 1) {
                rangePrevIdx = curIdx
            } else {
                ranges.add(
                    AdTimeRange(
                        startMs = segments[rangeStartIdx].startMs,
                        endMs = segments[rangePrevIdx].endMs,
                        reason = currentReason,
                        startSegmentIndex = rangeStartIdx,
                        endSegmentIndex = rangePrevIdx,
                    )
                )
                rangeStartIdx = curIdx
                rangePrevIdx = curIdx
                currentReason = markedReasons[curIdx].orEmpty()
            }
        }
        ranges.add(
            AdTimeRange(
                startMs = segments[rangeStartIdx].startMs,
                endMs = segments[rangePrevIdx].endMs,
                reason = currentReason,
                startSegmentIndex = rangeStartIdx,
                endSegmentIndex = rangePrevIdx,
            )
        )

        val adDuration = sortedIndices.sumOf { segments[it].durationSec }
        val distinctTriggers = markedReasons.values.distinct()
        val summary = buildList {
            add("检测到 ${ranges.size} 段疑似插播广告")
            addAll(distinctTriggers)
        }

        return HlsAdReport(
            totalDurationSec = totalDuration,
            totalSegments = segments.size,
            discontinuityCount = discontinuityCount,
            suspectedAdRanges = ranges,
            adSegmentCount = sortedIndices.size,
            adDurationSec = adDuration,
            reasons = summary,
        )
    }

    /**
     * 按分片下标精确剔除 m3u8 媒体播放列表中的广告切片，返回可直接播放的干净播放列表。
     *
     * 关键保障：
     * - 所有分片 URL、`#EXT-X-KEY` URI、`#EXT-X-MAP` URI 统一解析为绝对地址，便于本地代理服务回传。
     * - 剔除位置自动补齐单个 `#EXT-X-DISCONTINUITY`（若位于片头则不补），确保 ExoPlayer/MPV 接缝处时钟平滑衔接。
     * - 加密流（AES-128）若原播放列表未写显式 `IV=`，剔除片段后自动为后续分片补全原始媒体序号对应的显式 128-bit `IV=0x...`，防止序列号错位导致解密花屏/失败。
     * - 遇到 `SAMPLE-AES` 或无 `@offset` 的相对 `#EXT-X-BYTERANGE` 时安全放弃剔除，原样返回。
     */
    fun stripSegments(
        m3u8Content: String,
        baseUrl: String,
        removeIndices: Set<Int>,
    ): HlsStripResult {
        if (m3u8Content.isBlank() || removeIndices.isEmpty() ||
            m3u8Content.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        ) {
            return HlsStripResult(m3u8Content, 0, 0, 0L)
        }

        data class KeyState(
            val method: HlsDecryptor.Method = HlsDecryptor.Method.NONE,
            val uri: String? = null,
            val explicitIv: String? = null,
        )

        data class RawSegment(
            val index: Int,
            val sequence: Long,
            val url: String,
            val durationSec: Double,
            val extinfLine: String,
            val byterangeLine: String?,
            val hadDiscontinuityBefore: Boolean,
            val keyState: KeyState,
            val extraTags: List<String>,
        )

        val headerLines = mutableListOf<String>()
        val segments = mutableListOf<RawSegment>()
        var hasEndList = false
        var mediaSequence = 0L
        var seenSegment = false
        var pendingExtinfLine: String? = null
        var pendingDuration = 0.0
        var pendingByterange: String? = null
        var pendingDiscontinuity = false
        var pendingExtraTags = mutableListOf<String>()
        var currentKey = KeyState()

        for (raw in m3u8Content.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.equals("#EXT-X-ENDLIST", ignoreCase = true) -> {
                    hasEndList = true
                }
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    if (!seenSegment) {
                        mediaSequence = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                        headerLines.add(line)
                    }
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val normalized = "#EXT-X-KEY:" + line.substringAfter(":")
                    val parsed = HlsDecryptor.parseKeyTag(normalized, baseUrl)
                    if (parsed != null) {
                        if (parsed.method == HlsDecryptor.Method.UNSUPPORTED) {
                            return HlsStripResult(m3u8Content, 0, 0, 0L)
                        }
                        currentKey = KeyState(parsed.method, parsed.keyUri, parsed.ivHex)
                    }
                }
                line.equals("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    if (seenSegment) {
                        pendingDiscontinuity = true
                    }
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    pendingExtinfLine = line
                    val durStr = line.substringAfter(":").substringBefore(",").trim()
                    pendingDuration = durStr.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    // 无 @offset 的相对字节范围依赖前一片末尾偏移，剔除分片会破坏偏移，安全回退
                    if (!line.contains("@")) {
                        return HlsStripResult(m3u8Content, 0, 0, 0L)
                    }
                    pendingByterange = line
                }
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val rewritten = rewriteTagUri(line, baseUrl)
                    if (!seenSegment && pendingExtinfLine == null) {
                        headerLines.add(rewritten)
                    } else {
                        pendingExtraTags.add(rewritten)
                    }
                }
                line.startsWith("#") -> {
                    if (!seenSegment && pendingExtinfLine == null) {
                        headerLines.add(line)
                    } else {
                        pendingExtraTags.add(line)
                    }
                }
                else -> {
                    seenSegment = true
                    val idx = segments.size
                    segments.add(
                        RawSegment(
                            index = idx,
                            sequence = mediaSequence + idx,
                            url = resolveUrl(line, baseUrl),
                            durationSec = pendingDuration,
                            extinfLine = pendingExtinfLine ?: "#EXTINF:0.0,",
                            byterangeLine = pendingByterange,
                            hadDiscontinuityBefore = pendingDiscontinuity,
                            keyState = currentKey,
                            extraTags = pendingExtraTags.toList(),
                        ),
                    )
                    pendingExtinfLine = null
                    pendingDuration = 0.0
                    pendingByterange = null
                    pendingDiscontinuity = false
                    pendingExtraTags = mutableListOf()
                }
            }
        }

        val actualRemoved = segments.filter { it.index in removeIndices }
        if (actualRemoved.isEmpty() || actualRemoved.size >= segments.size) {
            return HlsStripResult(m3u8Content, 0, 0, 0L)
        }

        // 统计被剔除的连续段数量与总时长
        var removedRangeCount = 0
        var prevRemovedIdx = -2
        var removedDurationUs = 0L
        for (seg in actualRemoved) {
            if (seg.index != prevRemovedIdx + 1) removedRangeCount++
            prevRemovedIdx = seg.index
            removedDurationUs += (seg.durationSec * 1_000_000.0).roundToLong()
        }

        val out = StringBuilder(m3u8Content.length)
        if (headerLines.none { it.equals("#EXTM3U", ignoreCase = true) }) {
            out.append("#EXTM3U\n")
        }
        for (h in headerLines) {
            out.append(h).append('\n')
        }

        var emittedCount = 0
        var skippedSinceLastKept = false
        var lastEmittedKeyTag: String? = null

        for (seg in segments) {
            if (seg.index in removeIndices) {
                skippedSinceLastKept = true
                continue
            }

            if (emittedCount > 0 && (seg.hadDiscontinuityBefore || skippedSinceLastKept)) {
                out.append("#EXT-X-DISCONTINUITY\n")
            }

            val desiredKeyTag = when (seg.keyState.method) {
                HlsDecryptor.Method.NONE -> {
                    if (lastEmittedKeyTag != null && lastEmittedKeyTag != "#EXT-X-KEY:METHOD=NONE") {
                        "#EXT-X-KEY:METHOD=NONE"
                    } else {
                        null
                    }
                }
                HlsDecryptor.Method.AES_128 -> {
                    val uri = seg.keyState.uri
                    if (uri == null) {
                        null
                    } else if (seg.keyState.explicitIv != null) {
                        """#EXT-X-KEY:METHOD=AES-128,URI="$uri",IV=${seg.keyState.explicitIv}"""
                    } else if (seg.sequence == mediaSequence + emittedCount) {
                        """#EXT-X-KEY:METHOD=AES-128,URI="$uri""""
                    } else {
                        val ivHex = "0x" + seg.sequence.toString(16).padStart(32, '0')
                        """#EXT-X-KEY:METHOD=AES-128,URI="$uri",IV=$ivHex"""
                    }
                }
                HlsDecryptor.Method.UNSUPPORTED -> null
            }
            if (desiredKeyTag != null && desiredKeyTag != lastEmittedKeyTag) {
                out.append(desiredKeyTag).append('\n')
                lastEmittedKeyTag = desiredKeyTag
            }

            for (tag in seg.extraTags) {
                out.append(tag).append('\n')
            }
            out.append(seg.extinfLine).append('\n')
            if (seg.byterangeLine != null) {
                out.append(seg.byterangeLine).append('\n')
            }
            out.append(seg.url).append('\n')

            emittedCount++
            skippedSinceLastKept = false
        }

        if (hasEndList) {
            out.append("#EXT-X-ENDLIST\n")
        }

        return HlsStripResult(
            playlist = out.toString(),
            removedSegmentCount = actualRemoved.size,
            removedRangeCount = removedRangeCount,
            removedDurationMs = removedDurationUs / 1000L,
        )
    }

    private fun rewriteTagUri(tagLine: String, baseUrl: String): String {
        val regex = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
        return regex.replace(tagLine) { match ->
            val rawUri = match.groupValues[1]
            val resolved = resolveUrl(rawUri, baseUrl)
            """URI="$resolved""""
        }
    }

    private fun emptyReport() = HlsAdReport(
        totalDurationSec = 0.0,
        totalSegments = 0,
        discontinuityCount = 0,
        suspectedAdRanges = emptyList(),
        adSegmentCount = 0,
        adDurationSec = 0.0,
        reasons = emptyList(),
    )

    private fun resolveUrl(url: String, baseUrl: String): String {
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            return url
        }
        return try {
            URI(baseUrl).resolve(url).toString()
        } catch (_: Exception) {
            url
        }
    }

    private fun parseHostAndDir(url: String): Pair<String, String> {
        return try {
            val uri = URI(url)
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path.orEmpty()
            val dir = path.substringBeforeLast("/", "")
            host to dir
        } catch (_: Exception) {
            "" to ""
        }
    }
}
