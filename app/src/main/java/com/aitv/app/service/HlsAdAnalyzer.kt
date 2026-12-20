package com.aitv.app.service

import java.net.URI
import kotlin.math.roundToLong

enum class AdConfidence { HIGH, MEDIUM, LOW }

data class AdTimeRange(
    val startMs: Long,
    val endMs: Long,
    val reason: String,
    val startSegmentIndex: Int = -1,
    val endSegmentIndex: Int = -1,
    val confidence: AdConfidence = AdConfidence.MEDIUM,
    val repeatedInsert: Boolean = false,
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

/** 分片级分析。明确广告路径及严格匹配的重复插播可以在本地判定。 */
object HlsAdAnalyzer {
    private val explicitPath = Regex(
        """(?:^|/)(?:ads?|advertisements?|guanggao)(?:/|(?:[-_]?\d+)?\.(?:ts|m4s|mp4)$)""",
    )
    // 数字编号后也必须是分隔符，避免随机文件名（如 gG74tqvh.ts）触发整套下载、解码和复核。
    private val possiblePath = Regex(
        """(?:^|[/._-])(?:ads?|adv|advert|gg|casino|macau|guanggao)\d*(?=$|[/._-])""",
    )

    private enum class Evidence(val confidence: AdConfidence, val reason: String) {
        REPEATED_INSERT(AdConfidence.HIGH, "多次重复的独立插播"),
        EXPLICIT(AdConfidence.HIGH, "明确广告路径"),
        KEYWORD(AdConfidence.MEDIUM, "疑似广告路径"),
        SOURCE_BREAK(AdConfidence.MEDIUM, "分段处短暂切换来源或目录"),
        SAME_SOURCE_BREAK(AdConfidence.LOW, "同源短分段"),
        CDN_CHANGE(AdConfidence.LOW, "短暂切换域名"),
    }

    private data class SegmentInfo(
        val index: Int,
        val url: String,
        val host: String,
        val dirPrefix: String,
        val durationSec: Double,
        val startMs: Long,
        val endMs: Long,
        val groupId: Int,
        val keyBefore: String?,
        val pathEvidence: Evidence?,
    )

    /**
     * 片尾的独立短片至少两次原样出现在长正片之间，且整体占比很低时才免复核。
     * 单独换源、重置加密或重复节目转场仍沿用普通的候选判定。
     */
    private fun markRepeatedInserts(
        groups: List<List<SegmentInfo>>,
        durations: List<Double>,
        mainHost: String,
        mainDir: String,
        evidence: Array<Evidence?>,
    ) {
        if (groups.size < 6 || mainHost.isBlank() || mainDir.isBlank()) return
        val tail = groups.last()
        if (tail.size < 2 || durations.last() !in 3.0..60.0) return
        val first = tail.first()
        if (first.dirPrefix.isBlank() || first.dirPrefix == mainDir || first.host.isBlank() ||
            tail.any { it.dirPrefix != first.dirPrefix || it.host != first.host } ||
            tail.all { it.url == first.url }
        ) return

        fun mainSection(i: Int): Boolean = durations[i] >= 60.0 &&
            groups[i].all { it.host == mainHost && it.dirPrefix == mainDir }
        fun matchesTail(i: Int): Boolean {
            val group = groups[i]
            if (group.size != tail.size || (i > 0 && !mainSection(i - 1))) return false
            if (i != groups.lastIndex && !mainSection(i + 1)) return false
            if (!group.first().keyBefore.equals("#EXT-X-KEY:METHOD=NONE", ignoreCase = true)) return false
            // 按原顺序比较完整地址（含大小写和查询串）和每片时长。
            return group.indices.all { j ->
                (j == 0 || group[j].keyBefore == null) &&
                    group[j].url == tail[j].url && group[j].durationSec == tail[j].durationSec
            }
        }
        val copies = groups.indices.filter(::matchesTail)
        // 片头可能也是同一短片，但不能代替至少两次正片中间的完整插播。
        if (copies.lastOrNull() != groups.lastIndex || copies.count { it > 0 } < 3 ||
            copies.size * durations.last() > durations.sum() * 0.05
        ) return
        // 有些清单会将同一批插播改写为站内相对路径。缺少跨域证据时，仅接受完整交替的
        // 「同一加密正片 → 另一目录的明文短片」至少五次，含片尾。不能单凭超限或换目录跳过。
        if (first.host == mainHost) {
            val start = copies.first()
            if (copies.size < 5 || start !in 0..1) return
            val movie = groups[1 - start].first()
            val key = movie.keyBefore ?: return
            val tag = HlsDecryptor.parseKeyTag(key, movie.url) ?: return
            if (tag.method != HlsDecryptor.Method.AES_128 || tag.keyUri.isNullOrBlank() ||
                !tag.ivHex.orEmpty().matches(Regex("0[xX][0-9a-fA-F]{32}"))
            ) return
            for ((i, copy) in copies.withIndex()) {
                if (copy != 2 * i + start) return
                if (copy == 0) continue
                val main = groups[copy - 1]
                if (main.first().keyBefore != key || main.count { it.keyBefore != null } != 1) return
            }
        }
        for (i in copies) {
            for (seg in groups[i]) evidence[seg.index] = Evidence.REPEATED_INSERT
        }
    }

    /**
     * 本机服务只返回静态快照，不能替代直播窗口或截断的播放列表。
     * 抽帧按独立文件读取，不能将同一文件的不同字节范围当成相同画面。
     */
    fun isVodPlaylist(content: String): Boolean {
        var header = false
        var hasSegment = false
        var hasDuration = false
        var ended = false
        for (raw in content.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            if (!header) {
                if (!line.equals("#EXTM3U", ignoreCase = true)) return false
                header = true
                continue
            }
            if (!line.startsWith("#")) {
                if (!hasDuration || ended) return false
                hasSegment = true
                hasDuration = false
                continue
            }
            when (line.substringBefore(':').uppercase()) {
                "#EXT-X-ENDLIST" -> ended = true
                "#EXT-X-STREAM-INF", "#EXT-X-I-FRAMES-ONLY", "#EXT-X-PART", "#EXT-X-SKIP",
                "#EXT-X-PRELOAD-HINT", "#EXT-X-DEFINE", "#EXT-X-BYTERANGE" -> return false
                "#EXT-X-MAP" -> if (hasSegment || hasDuration) return false
                "#EXT-X-KEY" -> {
                    val tag = HlsDecryptor.parseKeyTag("#EXT-X-KEY:" + line.substringAfter(':'), "") ?: return false
                    if (tag.method == HlsDecryptor.Method.UNSUPPORTED ||
                        (tag.method == HlsDecryptor.Method.AES_128 && tag.keyUri.isNullOrBlank())
                    ) return false
                }
                "#EXTINF" -> {
                    if (hasDuration || ended) return false
                    val seconds = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: return false
                    if (!seconds.isFinite() || seconds <= 0.0) return false
                    hasDuration = true
                }
            }
        }
        return ended && hasSegment && !hasDuration
    }

    /**
     * 若 [masterM3u8] 为含独立音频/字幕轨道引用的 Master Playlist（`#EXT-X-MEDIA` 含 `URI=`），
     * 返回 true，调用方应放弃压平为单媒体列表，避免丢失独立音轨。
     */
    fun hasExternalMediaTracks(masterM3u8: String): Boolean {
        for (raw in masterM3u8.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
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
            val line = raw.trim().removePrefix("\uFEFF")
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
            val line = raw.trim().removePrefix("\uFEFF")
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
            val line = raw.trim().removePrefix("\uFEFF")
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
                    pendingDuration = durStr.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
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

    private data class SegmentName(val prefix: String, val number: Long)

    private fun segmentName(segment: HlsTimelineSegment): SegmentName? {
        val file = segment.url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val path = file.substringBeforeLast('.')
        val digits = path.takeLastWhile { it in '0'..'9' }
        if (digits.length !in 1..12) return null
        return SegmentName(path.dropLast(digits.length), digits.toLong())
    }

    /**
     * 返回待视觉复核的位置，不直接产生删除区间。优先检查短暂打断编号规律的片段，
     * 无线索时只抽查少量固定位置。完全同构的插播有可能落在抽样点之间。
     */
    fun hiddenProbeIndices(
        segments: List<HlsTimelineSegment>,
        maxProbes: Int,
        knownRanges: List<AdTimeRange> = emptyList(),
    ): List<Int> {
        if (maxProbes <= 0 || segments.size < 5 || segments.last().endMs < 120_000L) return emptyList()
        val limit = minOf(maxProbes, 4)
        val probes = linkedSetOf<Int>()
        val covered = BooleanArray(segments.size)
        for (range in knownRanges) {
            if (range.startSegmentIndex in segments.indices &&
                range.endSegmentIndex in range.startSegmentIndex..segments.lastIndex
            ) covered.fill(true, range.startSegmentIndex, range.endSegmentIndex + 1)
        }
        val names = segments.map { segmentName(it) }
        var start = 2
        while (start < names.lastIndex && probes.size < limit) {
            val first = start++
            val before = names[first - 1]
            if (before == null || names[first - 2] != before.copy(number = before.number - 1)) continue
            val next = before.copy(number = before.number + 1)
            if (names[first] == next) continue
            // 只考察紧接着的短片段。编号可能接着前段递增，或还原到原列表中的位置。
            for (after in first + 1..minOf(first + 24, names.lastIndex)) {
                if (segments[after].startMs - segments[first].startMs > 90_000L) break
                val restored = names[after] ?: continue
                if (restored.prefix != next.prefix) continue
                if (restored.number != next.number && restored.number != next.number + after - first) continue
                val middle = first + (after - first) / 2
                if (!covered[middle]) probes.add(segments[middle].index)
                start = after + 1
                break
            }
        }
        if (probes.isEmpty()) {
            val duration = segments.last().endMs
            for (percent in listOf(50, 25, 75, 40)) {
                val sample = findSegmentAt(segments, duration * percent / 100) ?: continue
                if (sample.index in 1 until segments.lastIndex && !covered[sample.index]) {
                    probes.add(sample.index)
                }
                if (probes.size >= limit) break
            }
        }
        return probes.toList()
    }

    fun analyze(m3u8Content: String, baseUrl: String): HlsAdReport = analyze(m3u8Content, baseUrl, null)

    internal fun analyze(
        m3u8Content: String,
        baseUrl: String,
        breaks: MutableList<CrossFilmAds.Break>?,
        mainDirectories: MutableSet<String>? = null,
    ): HlsAdReport {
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
        var keyBefore: String? = null
        var cursorUs = 0L

        for (raw in m3u8Content.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val durStr = line.substringAfter(":").substringBefore(",").trim()
                    pendingDuration = durStr.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
                    hasPendingInf = true
                }
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> keyBefore = line
                line.equals("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    discontinuityCount++
                    if (segments.isNotEmpty()) {
                        groupId++
                    }
                }
                !line.startsWith("#") -> {
                    val absUrl = resolveUrl(line, baseUrl)
                    val uri = runCatching { URI(absUrl) }.getOrNull()
                    // 路径使用原始分隔符，避免域名、签名参数和 URL 编码的嵌套地址触发规则。
                    val path = uri?.rawPath.orEmpty().lowercase()
                    val dur = if (hasPendingInf) pendingDuration else 0.0
                    val durUs = (dur * 1_000_000.0).roundToLong()
                    val startMs = cursorUs / 1000L
                    cursorUs += durUs
                    val endMs = cursorUs / 1000L
                    segments.add(
                        SegmentInfo(
                            index = segments.size,
                            url = absUrl,
                            host = uri?.host.orEmpty().lowercase(),
                            dirPrefix = path.substringBeforeLast('/', ""),
                            durationSec = dur,
                            startMs = startMs,
                            endMs = endMs,
                            groupId = groupId,
                            keyBefore = keyBefore,
                            pathEvidence = when {
                                explicitPath.containsMatchIn(path) -> Evidence.EXPLICIT
                                possiblePath.containsMatchIn(path) -> Evidence.KEYWORD
                                else -> null
                            },
                        )
                    )
                    keyBefore = null
                    pendingDuration = 0.0
                    hasPendingInf = false
                }
            }
        }

        if (segments.isEmpty()) {
            return emptyReport()
        }

        val totalDuration = segments.sumOf { it.durationSec }
        val evidence = arrayOfNulls<Evidence>(segments.size)
        fun isShortRun(duration: Double) = duration in 2.0..90.0 && duration < totalDuration * 0.20

        if (totalDuration > 60.0 && segments.size >= 3) {
            // 逐片记录路径证据。一个 /ads/ 地址不能让前后同 CDN 的完整正片一起升级。
            val explicitDuration = segments.filter { it.pathEvidence == Evidence.EXPLICIT }.sumOf { it.durationSec }
            var i = 0
            while (i < segments.size) {
                val start = i
                val signal = segments[i].pathEvidence
                var duration = 0.0
                while (i < segments.size && segments[i].pathEvidence == signal) {
                    duration += segments[i++].durationSec
                }
                if (signal == null || !isShortRun(duration)) continue
                val decision = if (signal == Evidence.EXPLICIT && explicitDuration >= totalDuration * 0.20) {
                    Evidence.KEYWORD
                } else signal
                evidence.fill(decision, start, i)
            }

            val groups = segments.groupBy { it.groupId }.values.toList()
            if (mainDirectories != null && totalDuration >= 300.0) {
                // 无插播的普通清单也能提供反证。只采信至少连续两分钟、同一完整目录的长段。
                for (group in groups) {
                    if (group.size < 12 || group.last().endMs - group.first().startMs < 120_000) continue
                    val first = group.first()
                    val prefix = first.url.substringBefore('?').substringBefore('#').substringBeforeLast('/') + "/"
                    if (group.all { it.dirPrefix == first.dirPrefix && it.url.startsWith(prefix) }) {
                        AdRuleLearning.directory(first.url)?.let(mainDirectories::add)
                        if (mainDirectories.size >= 8) break
                    }
                }
            }
            if (groups.size >= 2) {
                val durations = groups.map { group -> group.sumOf { it.durationSec } }
                val main = groups[durations.indices.maxBy { durations[it] }]
                val mainHost = main.groupingBy { it.host }.eachCount().maxBy { it.value }.key
                val mainDir = main.groupingBy { it.dirPrefix }.eachCount().maxBy { it.value }.key
                markRepeatedInserts(groups, durations, mainHost, mainDir, evidence)
                if (breaks != null && mainHost.isNotBlank() && mainDir.isNotBlank()) {
                    collectBreaks(groups, durations, mainHost, mainDir, breaks)
                }
                for ((g, group) in groups.withIndex()) {
                    val duration = durations[g]
                    if (!isShortRun(duration)) continue
                    val betweenLonger = g > 0 && g < groups.lastIndex &&
                        durations[g - 1] > duration && durations[g + 1] > duration
                    for (seg in group) {
                        if (evidence[seg.index] != null) continue
                        val changed = seg.host != mainHost || seg.dirPrefix != mainDir
                        evidence[seg.index] = when {
                            changed -> Evidence.SOURCE_BREAK
                            betweenLonger -> Evidence.SAME_SOURCE_BREAK
                            else -> null
                        }
                    }
                }
            }

            // 单独切换 CDN 不足以证实插播，仅作为低置信度线索。
            val mainHost = segments.groupBy { it.host }.mapValues { (_, group) -> group.sumOf { it.durationSec } }
                .maxBy { it.value }.takeIf { it.value >= totalDuration * 0.70 }?.key
            if (!mainHost.isNullOrEmpty()) {
                i = 0
                while (i < segments.size) {
                    if (segments[i].host == mainHost) {
                        i++
                        continue
                    }
                    val start = i
                    var duration = 0.0
                    while (i < segments.size && segments[i].host != mainHost) {
                        duration += segments[i++].durationSec
                    }
                    if (!isShortRun(duration)) continue
                    for (idx in start until i) {
                        if (evidence[idx] == null) evidence[idx] = Evidence.CDN_CHANGE
                    }
                }
            }
        }

        val ranges = mutableListOf<AdTimeRange>()
        var index = 0
        var adDuration = 0.0
        var count = 0
        while (index < segments.size) {
            val start = index
            val signal = evidence[index]
            while (index < segments.size && evidence[index] == signal) {
                if (signal != null) adDuration += segments[index].durationSec
                index++
            }
            if (signal == null) continue
            count += index - start
            ranges.add(
                AdTimeRange(
                    startMs = segments[start].startMs,
                    endMs = segments[index - 1].endMs,
                    reason = signal.reason,
                    startSegmentIndex = start,
                    endSegmentIndex = index - 1,
                    confidence = signal.confidence,
                    repeatedInsert = signal == Evidence.REPEATED_INSERT,
                ),
            )
        }
        return HlsAdReport(
            totalDurationSec = totalDuration,
            totalSegments = segments.size,
            discontinuityCount = discontinuityCount,
            suspectedAdRanges = ranges,
            adSegmentCount = count,
            adDurationSec = adDuration,
            reasons = if (ranges.isEmpty()) emptyList() else
                listOf("检测到 ${ranges.size} 段疑似插播广告") + ranges.map { it.reason }.distinct(),
        )
    }

    /**
     * 按分片下标精确剔除 m3u8 媒体播放列表中的广告切片，返回可直接播放的干净播放列表。
     *
     * 关键保障：
     * - 所有分片 URL、`#EXT-X-KEY` URI、`#EXT-X-MAP` URI 统一解析为绝对地址，便于本地代理服务回传。
     * - 剔除位置自动补齐单个 `#EXT-X-DISCONTINUITY`（若位于片头则不补），确保 ExoPlayer/MPV 接缝处时钟平滑衔接。
     * - 加密流（AES-128）若原播放列表未写显式 `IV=`，剔除片段后自动为后续分片补全原始媒体序号对应的显式 128-bit `IV=0x...`，防止序列号错位导致解密花屏/失败。
     * - 遇到 `SAMPLE-AES` 或 `#EXT-X-BYTERANGE` 时放弃剔除，原样返回。
     */
    fun stripSegments(
        m3u8Content: String,
        baseUrl: String,
        removeIndices: Set<Int>,
    ): HlsStripResult {
        if (removeIndices.isEmpty() || !isVodPlaylist(m3u8Content)) {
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
        var pendingDiscontinuity = false
        var pendingExtraTags = mutableListOf<String>()
        var currentKey = KeyState()

        for (raw in m3u8Content.lineSequence()) {
            val line = raw.trim().removePrefix("\uFEFF")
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
                    pendingDuration = durStr.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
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
                            hadDiscontinuityBefore = pendingDiscontinuity,
                            keyState = currentKey,
                            extraTags = pendingExtraTags.toList(),
                        ),
                    )
                    pendingExtinfLine = null
                    pendingDuration = 0.0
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

    /** 即使没有预删，转到本机播放的清单也要按源清单地址解析相对分片和密钥。 */
    internal fun absolutePlaylist(text: String, baseUrl: String): String =
        text.lineSequence().map { raw ->
            val line = raw.trim().removePrefix("\uFEFF")
            when {
                line.startsWith("#EXT-X-KEY:", true) || line.startsWith("#EXT-X-MAP:", true) ->
                    rewriteTagUri(line, baseUrl)
                line.isEmpty() || line.startsWith('#') -> line
                else -> resolveUrl(line, baseUrl)
            }
        }.joinToString("\n")

    private fun rewriteTagUri(tagLine: String, baseUrl: String): String {
        val regex = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
        return regex.replace(tagLine) { match ->
            val rawUri = match.groupValues[1]
            val resolved = resolveUrl(rawUri, baseUrl)
            """URI="$resolved""""
        }
    }

    /** 只观察夹在两段长正片之间的完整独立短片。片头、片尾、单片和同目录转场均不参与跨片学习。 */
    private fun collectBreaks(
        groups: List<List<SegmentInfo>>,
        durations: List<Double>,
        mainHost: String,
        mainDir: String,
        output: MutableList<CrossFilmAds.Break>,
    ) {
        val total = durations.sum()
        if (total < 300.0 || groups.size < 3) return
        fun isMovie(s: SegmentInfo) = s.host == mainHost && s.dirPrefix == mainDir
        fun longMovie(i: Int) = durations[i] >= 60 && groups[i].all(::isMovie)
        // 不使用清单 URL 作影片身份。代理、签名和插播位置可能随请求变化。
        val media by lazy {
            val start = groups.first { it.any(::isMovie) }.first(::isMovie)
            val end = groups.last { it.any(::isMovie) }.last(::isMovie)
            CrossFilmAds.mediaDigest(start.url, end.url)
        }
        var candidateSeconds = 0.0
        for (i in 1 until groups.lastIndex) {
            val group = groups[i]
            if (group.size !in 2..AdReview.MAX_CHECKS || durations[i] !in 3.0..60.0 ||
                durations[i] > total * 0.05 || !longMovie(i - 1) || !longMovie(i + 1)
            ) continue
            val first = group.first()
            val last = group.last()
            if (first.startMs < 120_000 || groups.last().last().endMs - last.endMs < 120_000 ||
                first.host.isBlank() || first.dirPrefix.isBlank() || first.dirPrefix == mainDir ||
                group.any { it.host != first.host || it.dirPrefix != first.dirPrefix } ||
                group.drop(1).any { it.keyBefore != null } ||
                (first.keyBefore != null && !first.keyBefore.equals("#EXT-X-KEY:METHOD=NONE", ignoreCase = true)) ||
                group.distinctBy { it.url }.size != group.size
            ) continue
            // 多组候选合计也必须满足占比限制，不能用跨片规则绕过本片的重复插播保护。
            candidateSeconds += durations[i]
            if (output.size >= AdReview.MAX_CHECKS || candidateSeconds > total * 0.05) {
                output.clear()
                return
            }
            // 保留完整地址（包括大小写和查询串）、播放顺序和每片原始时长。绝不只按文件名匹配。
            val fingerprint = CrossFilmAds.breakDigest(mainHost, group.map { it.url to it.durationSec })
            output += CrossFilmAds.Break(first.index, last.index, fingerprint, media, group.map { it.durationSec })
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
}
