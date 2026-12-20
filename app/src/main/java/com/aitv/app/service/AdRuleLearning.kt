package com.aitv.app.service

import java.net.URI

/** 只随当前播放结果存在。反馈按用户选中的原片区间定位，不保存地址和画面。 */
class AdCorrection internal constructor(
    val startMs: Long,
    val endMs: Long,
    internal val rejected: Set<String>,
    internal val fingerprints: Set<String>,
    internal val signatures: List<AdFingerprint>,
    internal val revision: Int,
    internal val digests: Set<String> = emptySet(),
) {
    companion object {
        /** 手动选择的片段可能与正片共用目录。仅撤销选中的文件与对应指纹。 */
        internal fun forFiles(
            segments: List<HlsTimelineSegment>,
            indices: IntRange,
            signatures: List<AdFingerprint>,
            revision: Int,
            digests: Set<String>,
        ) = AdCorrection(
            segments[indices.first].startMs, segments[indices.last].endMs,
            indices.mapTo(mutableSetOf()) { AdRuleLearning.fileKey(segments[it].url) },
            emptySet(), signatures, revision, digests,
        )
    }
}

/** 单次清单的规则判定与反馈。未进入前台播放前，所有证据都只保留在内存中。 */
internal class AdRuleLearning(private val library: AdRuleLibrary, private val canAudit: Boolean) {
    data class Update(
        val observations: List<AdRuleLibrary.Observation>,
        val rejected: Set<String>,
        val version: Long,
        val expiresAt: Long,
    )

    private data class Candidate(
        val observation: AdRuleLibrary.Observation,
        val indices: IntRange,
        val independentId: String,
        val repeated: Boolean,
        val audit: Boolean,
    )

    private val version = library.version
    private val expiresAt = library.nextExpiryMs()
    val mainDirectories = linkedSetOf<String>()
    private val directories = mutableMapOf<Int, String>()
    private val candidates = mutableListOf<Candidate>()
    private val rejected = mutableSetOf<String>()
    private val observations = mutableListOf<AdRuleLibrary.Observation>()
    private val incomplete = mutableSetOf<Int>()
    val priority = mutableSetOf<Int>()
    var hits = 0
        private set
    val audits get() = candidates.count { it.audit }
    fun isAudit(index: Int) = candidates.any { it.audit && index in it.indices }
    fun incompleteAudit(start: Int) = start in incomplete

    /** 反证先于路径规则、重复插播、跨片命中和视觉复核。弱线索本身不代表正片。 */
    fun protect(ranges: List<AdTimeRange>, segments: List<HlsTimelineSegment>): List<AdTimeRange> =
        ranges.map { range ->
            if (range.protectedContent) return@map range
            val start = range.startSegmentIndex
            val end = range.endSegmentIndex
            val dir = directory(segments[start].url)
            val separate = dir != null &&
                (start == 0 || directory(segments[start - 1].url) != dir) &&
                (end == segments.lastIndex || directory(segments[end + 1].url) != dir) &&
                (start + 1..end).all { directory(segments[it].url) == dir }
            if (dir != null && separate) for (i in start..end) directories[i] = dir
            if ((start..end).any { isProtected(it, segments) }) {
                range.copy(confidence = AdConfidence.LOW, repeatedInsert = false, protectedContent = true)
            } else range
        }

    fun isProtected(i: Int, segments: List<HlsTimelineSegment>): Boolean {
        val dir = directories[i]
        if (dir != null && (dir in mainDirectories || dir in rejected || library.isRejected(dir))) return true
        return library.isRejected(fileKey(segments[i].url))
    }

    /** 只接收已通过完整插播结构、片长占比、前后长正片及密钥恢复检查的候选。 */
    fun skipByRule(
        clip: CrossFilmAds.Break,
        work: AdBreakLibrary.Observation,
        range: AdTimeRange,
        segments: List<HlsTimelineSegment>,
    ): Boolean {
        if (clip.lookupOnly) return false
        val dir = directories[clip.start] ?: return false
        val origin = origin(segments[clip.start - 1].url) ?: return false
        if (origin(segments[clip.end + 1].url) != origin) return false
        val indices = clip.start..clip.end
        val assets = indices.map { asset(segments[it].url) }
        if (assets.distinct().size != assets.size) return false
        val rule = CrossFilmAds.digest("rule-v1\n$origin\n$dir\n${work.keyRestored}\n${clip.durations}")
        val state = library.state(rule, dir)
        if (state == AdRuleLibrary.State.DISABLED) return false
        val active = state == AdRuleLibrary.State.ACTIVE && range.confidence == AdConfidence.MEDIUM
        // 稳定抽取约十分之一的作品，走原有复核预算。重播或更换签名不改变抽检结果。
        val audit = active && canAudit && (rule + work.title).hashCode() % 10 == 0
        if (active && !audit) {
            hits++
            return true
        }
        if (state == AdRuleLibrary.State.VERIFYING || audit) priority.addAll(indices)
        val observation = AdRuleLibrary.Observation(rule, dir, work.title, work.media)
        candidates += Candidate(observation, indices, CrossFilmAds.digest(assets.joinToString("\n")),
            range.repeatedInsert, audit)
        return false
    }

    /** 一片明确判为正片，即撤回同目录的整段决定，包括同一次播放中已通过的其他位置。 */
    fun reviewed(
        review: AdReview.Result,
        segments: List<HlsTimelineSegment>,
        localHits: Set<Int> = emptySet(),
    ): AdReview.Result {
        // 播放中可能补到新证据，用当前完整判定重算，旧的待抽检状态不能沿用。
        observations.clear()
        incomplete.clear()
        for ((index, verdict) in review.verified) {
            if (!verdict) directories[index]?.let(rejected::add)
        }
        val kept = review.removed.filterTo(mutableSetOf()) { !isProtected(it, segments) }
        for (candidate in candidates) {
            val (observation, indices, independentId, repeated, audit) = candidate
            // 复用旧画面指纹只帮助本次播放，不能用同一条旧证据给改名后的插播反复加票。
            val verified = indices.all { review.verified[it] == true && (review.copiedFrom[it] ?: it) !in localHits }
            if (audit && !verified) {
                kept.removeAll(indices)
                incomplete += indices.first
                continue
            }
            if (review.timedOut || review.exceedsLimit || observation.directory in rejected) continue
            val confirmed = (repeated || verified) && indices.all { it in kept }
            observations += if (confirmed) observation.copy(confirmation = independentId) else observation
        }
        return review.copy(removed = kept)
    }

    fun vetoed(indices: IntRange) = directories[indices.first] in rejected

    fun update(complete: Boolean) = Update(
        if (complete) observations.distinct() else emptyList(), mainDirectories + rejected, version, expiresAt,
    )

    fun corrections(
        segments: List<HlsTimelineSegment>,
        review: AdReview.Result,
        breaks: List<CrossFilmAds.Break>,
        signatures: Map<Int, AdFingerprint>,
        revision: Int,
        digests: Map<Int, String> = emptyMap(),
    ): List<AdCorrection> = buildList {
        val removed = review.removed
        // 片头/片尾的副本不独立参与跨片学习，反馈时也要找到同一素材在片中的精确记录。
        val byFile = mutableMapOf<String, MutableSet<String>>()
        for (clip in breaks) {
            for (j in clip.start..clip.end) {
                byFile.getOrPut(segments[j].url) { mutableSetOf() }.add(clip.fingerprint)
            }
        }
        var i = 0
        while (i < segments.size) {
            if (i !in removed) { i++; continue }
            val start = i
            while (i in removed) i++
            val cut = start until i
            val keys = cut.mapTo(mutableSetOf()) { fileKey(segments[it].url) }
            cut.mapNotNullTo(keys) { directories[it] }
            add(AdCorrection(
                segments[start].startMs, segments[i - 1].endMs,
                keys,
                cut.flatMapTo(mutableSetOf()) { byFile[segments[it].url].orEmpty() },
                cut.mapNotNull { signatures[review.copiedFrom[it] ?: it] }, revision,
                cut.mapNotNullTo(mutableSetOf()) { index ->
                    if (segments[index].keyMethod == HlsDecryptor.Method.NONE) digests[index] else null
                },
            ))
        }
    }

    companion object {
        private val generic = Regex("""(?i)(?:videos?|movies?|media|hls|ts|m3u8|live|vod|segments?|chunks?|files?|\d+p?)""")
        private fun asset(url: String) = url.substringBefore('?').substringBefore('#')

        // 隐藏抽查和正片同目录，纠错只保护特定文件。
        internal fun fileKey(url: String) = CrossFilmAds.digest("file\n" + asset(url))

        private fun origin(url: String) = runCatching { URI(url) }.getOrNull()?.let(::origin)

        private fun origin(uri: URI): String? {
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (scheme !in listOf("https", "http") || uri.rawUserInfo != null) return null
            return "$scheme://$host:${uri.port}"
        }

        /** 保留协议、端口和完整目录的大小写。拒绝根目录、通用目录、路径穿越和编码歧义。 */
        fun directory(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val origin = origin(uri) ?: return null
            val path = uri.rawPath.orEmpty()
            if ('%' in path || "//" in path || path.endsWith('/') ||
                path.startsWith("/../") || path != uri.normalize().rawPath) return null
            val dir = path.substringBeforeLast('/', "")
            if (dir.split('/').none { it.length >= 3 && !generic.matches(it) }) return null
            return CrossFilmAds.digest("dir\n$origin$dir")
        }
    }
}
