package com.aitv.app.service

import com.aitv.app.model.normalizeTitleForMatch
import com.aitv.app.service.AdBreakLibrary.Observation
import java.security.MessageDigest

/** 一次点播的跨片比对。只在内存中查看原始地址，写盘和预分析缓存只传递摘要。 */
internal class CrossFilmAds(private val title: String, private val library: AdBreakLibrary) {
    data class Break(val start: Int, val end: Int, val fingerprint: String, val media: String, val durations: List<Double>)

    private data class Match(
        val observation: Observation,
        val indices: IntRange,
        val repeated: Boolean,
        val reused: Boolean,
    )

    val candidates = mutableListOf<Break>()
    private val matches = mutableListOf<Match>()
    private var version = library.version
    private var expiresAt = Long.MAX_VALUE
    val hits get() = matches.count { it.reused }
    // 播放中只对前后恢复同一密钥、夹在两段长正片间的完整明文插播做重复内容比较。
    fun encryptedBreaks() = matches.filter { it.observation.keyRestored && !it.reused }.map { it.indices }
    var pending: Update? = null
        private set

    /** 完整区间和切片级加密状态都必须吻合。单个地址相同或只命中其中几片不扩展到整段。 */
    fun applyTo(
        ranges: List<AdTimeRange>,
        segments: List<HlsTimelineSegment>,
        learning: AdRuleLearning? = null,
    ): List<AdTimeRange> {
        if (candidates.isEmpty()) return ranges
        version = library.version
        expiresAt = library.nextExpiryMs()
        val byStart = candidates.associateBy { it.start }
        return ranges.map { range ->
            val clip = byStart[range.startSegmentIndex] ?: return@map range
            if (clip.end != range.endSegmentIndex || range.confidence == AdConfidence.LOW ||
                clip.start <= 0 || clip.end >= segments.lastIndex
            ) return@map range
            val indices = clip.start..clip.end
            if (indices.any { segments[it].keyMethod != HlsDecryptor.Method.NONE }) return@map range
            val before = segments[clip.start - 1]
            val after = segments[clip.end + 1]
            val keyRestored = before.keyMethod == HlsDecryptor.Method.AES_128 &&
                after.keyMethod == before.keyMethod && !before.keyUri.isNullOrBlank() &&
                after.keyUri == before.keyUri && after.ivHex == before.ivHex && iv.matches(before.ivHex.orEmpty())
            // 密钥轮换、缺失或未恢复时，沿用原来的逐片复核。
            if (!keyRestored && (before.keyMethod != HlsDecryptor.Method.NONE ||
                    after.keyMethod != HlsDecryptor.Method.NONE)
            ) return@map range
            val observation = Observation(clip.fingerprint, title, clip.media, keyRestored = keyRestored)
            val evidence = library.evidence(observation)
            // 有独立确认时直接复用。仅凭结构，须有 3 部均恢复原密钥，或至少 5 部独立作品。
            val reuse = range.confidence == AdConfidence.MEDIUM &&
                (evidence.confirmedWorks > 0 || (keyRestored && evidence.keyRestoredWorks >= 2) ||
                    evidence.otherWorks >= 4)
            // 精确命中不产生目录规则的证据，目录规则命中也不能反向写入精确库。
            if (!reuse && learning?.skipByRule(clip, observation, range, segments) == true) {
                return@map range.copy(confidence = AdConfidence.HIGH, repeatedInsert = true)
            }
            matches += Match(observation, indices, range.repeatedInsert, reuse)
            if (reuse) range.copy(confidence = AdConfidence.HIGH, repeatedInsert = true) else range
        }
    }

    data class Update(
        val observations: List<Observation>, val rejected: Set<String>, val version: Long, val expiresAt: Long,
    )

    /** 必须等复核、总量限制和清单重写全部通过再提交。跨片命中本身不会生成已确认指纹。 */
    fun reviewed(review: AdReview.Result, learning: AdRuleLearning? = null) {
        if (matches.isEmpty()) return
        val rejected = mutableSetOf<String>()
        val observations = mutableListOf<Observation>()
        for (match in matches) {
            val clip = match.observation
            val indices = match.indices
            if (learning?.vetoed(indices) == true || indices.any { review.verified[it] == false }) {
                rejected += clip.fingerprint
                continue
            }
            if (review.timedOut || review.exceedsLimit || learning?.incompleteAudit(indices.first) == true) continue
            val confirmed = !match.reused && indices.all { it in review.removed } &&
                (match.repeated || indices.all { review.verified[it] == true })
            observations += clip.copy(confirmed = confirmed)
        }
        pending = Update(observations.distinct(), rejected, version, expiresAt)
    }

    companion object {
        private val iv = Regex("0[xX][0-9a-fA-F]{32}")
        private val hex = "0123456789abcdef"

        // 按作品标题去重，不使用源 ID、选集编号或播放地址；同名翻拍宁可少计一次。
        fun titleDigest(title: String): String? = normalizeTitleForMatch(title).lowercase()
            .takeIf { it.isNotBlank() }?.let { digest(it) }

        fun mediaDigest(first: String, last: String): String {
            fun asset(url: String) = url.substringBefore('?').substringBefore('#')
            return digest("${asset(first)}\n${asset(last)}")
        }

        fun breakDigest(host: String, segments: List<Pair<String, Double>>) = digest(buildString {
            appendLine(host)
            for ((url, seconds) in segments) {
                append(seconds).append(' ').appendLine(url)
            }
        })

        fun digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            return buildString(32) {
                for (i in 0 until 16) {
                    val byte = bytes[i].toInt() and 255
                    append(hex[byte ushr 4]).append(hex[byte and 15])
                }
            }
        }
    }
}
