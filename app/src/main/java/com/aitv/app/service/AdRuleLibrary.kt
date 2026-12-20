package com.aitv.app.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** 本地规则只保存摘要。正片目录的反证独立于具体规则，换时长、换片名也不能绕过。 */
internal class AdRuleLibrary(
    private val file: File?,
    private val capacity: Int = 128,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class State { OBSERVING, VERIFYING, ACTIVE, DISABLED }

    data class Observation(
        val rule: String,
        val directory: String,
        val title: String,
        val media: String,
        val confirmation: String? = null,
    ) {
        fun valid() = digest.matches(rule) && digest.matches(directory) && digest.matches(title) &&
            digest.matches(media) && (confirmation == null || digest.matches(confirmation))
    }

    data class Row(val rule: String, val state: State, val works: Int, val confirmations: Int)

    @Serializable
    private data class Work(
        val titles: Set<String>,
        val media: Set<String>,
        val since: Long,
        val confirmations: Set<String>,
    ) {
        fun matches(o: Observation) = o.title in titles || o.media in media
    }

    @Serializable
    private data class Rule(val directory: String, val works: List<Work>) {
        // 不从磁盘读取票数或生效标志。身份重叠、过量投票的损坏记录整条舍弃。
        fun valid(): Boolean {
            val titles = mutableSetOf<String>()
            val media = mutableSetOf<String>()
            return digest.matches(directory) && works.size <= MAX_WORKS &&
                works.sumOf { it.titles.size + it.media.size } <= MAX_IDENTITIES && works.all { work ->
                    work.titles.isNotEmpty() && work.media.isNotEmpty() &&
                        work.titles.all { digest.matches(it) && titles.add(it) } &&
                        work.media.all { digest.matches(it) && media.add(it) } &&
                        work.confirmations.size <= MAX_PER_WORK && work.confirmations.all(digest::matches)
                }
        }
    }

    @Serializable
    private data class Snapshot(val rules: Map<String, Rule>, val rejected: Map<String, Long>)

    companion object {
        const val VERIFYING_WORKS = 3
        const val ACTIVE_WORKS = 5
        const val ACTIVE_CONFIRMATIONS = 10
        const val TTL_DAYS = 60
        private const val DAY_MS = 86_400_000L
        private const val TTL_MS = TTL_DAYS * DAY_MS
        private const val MAX_DIRECTORIES = 1024
        private const val MAX_WORKS = 16
        private const val MAX_IDENTITIES = 80
        private const val MAX_PER_WORK = 2
        private val digest = Regex("[0-9a-f]{32}")
        private fun active(since: Long, time: Long) = since in 0..time && time - since < TTL_MS
    }

    private val rules = linkedMapOf<String, Rule>()
    private val blocked = linkedMapOf<String, Long>()
    @Volatile var version: Long = 0
        private set

    init {
        val snapshot = runCatching {
            if (file == null || file.length() !in 1L..1_048_576L) null
            else Json.decodeFromString<Snapshot>(file.readText())
        }.getOrNull()
        if (snapshot != null) {
            val time = now()
            for ((directory, since) in snapshot.rejected) {
                if (digest.matches(directory) && active(since, time)) blocked[directory] = since
            }
            for ((id, rule) in snapshot.rules) {
                if (digest.matches(id) && rule.valid()) rules[id] = rule
            }
            prune(time)
        }
    }

    private fun row(id: String, entry: Rule, time: Long): Row? {
        if (blocked[entry.directory]?.let { active(it, time) } == true) return Row(id, State.DISABLED, 0, 0)
        val works = entry.works.filter { active(it.since, time) }
        if (works.isEmpty()) return null
        val confirmations = works.flatMapTo(mutableSetOf()) { it.confirmations }.size
        val state = when {
            confirmations >= ACTIVE_CONFIRMATIONS &&
                works.count { it.confirmations.isNotEmpty() } >= ACTIVE_WORKS -> State.ACTIVE
            works.size >= VERIFYING_WORKS -> State.VERIFYING
            else -> State.OBSERVING
        }
        return Row(id, state, works.size, confirmations)
    }

    @Synchronized
    fun isRejected(directory: String): Boolean = blocked[directory]?.let { active(it, now()) } == true

    @Synchronized
    fun state(rule: String, directory: String): State? {
        val time = now()
        if (blocked[directory]?.let { active(it, time) } == true) return State.DISABLED
        val entry = rules[rule]?.takeIf { it.directory == directory } ?: return null
        return row(rule, entry, time)?.state
    }

    @Synchronized
    fun rows(): List<Row> {
        val time = now()
        return rules.mapNotNull { (id, entry) -> row(id, entry, time) }
    }

    /** 即使期间没有新写入，播放缓存也不能比使用的证据存活更久。 */
    @Synchronized
    fun nextExpiryMs(): Long {
        val time = now()
        val workTimes = rules.values.asSequence().flatMap { it.works }.map { it.since }
        val earliest = (workTimes + blocked.values).filter { active(it, time) }.minOrNull()
        return earliest?.let { it + TTL_MS } ?: Long.MAX_VALUE
    }

    @Synchronized
    fun rememberAll(
        observations: List<Observation>,
        rejected: Set<String> = emptySet(),
        expectedVersion: Long? = null,
        stillValid: () -> Boolean = { true },
    ): Long? {
        if (!stillValid()) return null
        val current = expectedVersion == null || expectedVersion == version
        val time = now()
        var changed = false
        // 旧预分析只能增加反证。正片目录每天最多续期一次，反复点播不反复写盘。
        for (directory in rejected) {
            if (!digest.matches(directory)) continue
            val previous = blocked[directory]
            if (previous != null && previous <= time && time - previous < DAY_MS) continue
            blocked.remove(directory)
            blocked[directory] = time
            changed = true
        }
        if (prune(time)) changed = true
        if (current) {
            val byWork = observations.filter { it.valid() && it.directory !in blocked && it.directory !in rejected }
                .groupBy { it.copy(confirmation = null) }
            for ((key, batch) in byWork) {
                if (merge(key, batch, time)) changed = true
            }
        }
        if (changed) {
            version++
            persist()
        }
        return if (current) version else null
    }

    private fun merge(o: Observation, batch: List<Observation>, time: Long): Boolean {
        val prior = rules[o.rule]
        if (prior != null && prior.directory != o.directory) return false
        val works = prior?.works.orEmpty()
        val (same, others) = works.partition { it.matches(o) }
        // 同一作品只取第一次有独立确认的播放。后续集数、换源、别名只合并身份。
        val confirmations = same.firstOrNull { it.confirmations.isNotEmpty() }?.confirmations
            ?: batch.mapNotNull { it.confirmation }.distinct().take(MAX_PER_WORK).toSet()
        val merged = Work(
            (same.flatMap { it.titles } + o.title).toSet(),
            (same.flatMap { it.media } + o.media).toSet(),
            same.minOfOrNull { it.since } ?: time,
            confirmations,
        )
        if (merged == same.singleOrNull()) return false
        // 满库时优先保留提供不同插播的作品，防止同一广告在多部片中占满所有名额。
        val seen = mutableSetOf<String>()
        val (unique, rest) = (others + merged).partition { seen.addAll(it.confirmations) }
        val next = (unique + rest).take(MAX_WORKS)
        if (next == works) return false
        rules.remove(o.rule)
        // 别名截断会使后续播放重复投票，超限时宁可重新积累。
        if (next.sumOf { it.titles.size + it.media.size } <= MAX_IDENTITIES) {
            rules[o.rule] = Rule(o.directory, next)
            if (rules.size > capacity) rules.remove(rules.keys.first())
        }
        return true
    }

    private fun prune(time: Long): Boolean {
        var changed = blocked.entries.removeAll { !active(it.value, time) }
        while (blocked.size > MAX_DIRECTORIES) {
            blocked.remove(blocked.keys.first())
            changed = true
        }
        val iterator = rules.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val rule = entry.value
            // 反证直接抹掉证据，只保留停用行。反证过期或淘汰后不能恢复旧票。
            val disabled = rule.directory in blocked
            val works = if (disabled) emptyList() else rule.works.filter { active(it.since, time) }
            if (!disabled && works.isEmpty()) iterator.remove()
            else if (works.size != rule.works.size) entry.setValue(rule.copy(works = works))
            else continue
            changed = true
        }
        while (rules.size > capacity.coerceAtLeast(0)) {
            rules.remove(rules.keys.first())
            changed = true
        }
        return changed
    }

    @Synchronized
    fun clear() {
        rules.clear()
        blocked.clear()
        version++
        persist()
    }

    private fun persist() {
        val target = file ?: return
        val pending = File(target.parentFile, target.name + ".tmp")
        runCatching {
            if (rules.isEmpty() && blocked.isEmpty()) {
                pending.delete()
                if (!target.exists() || target.delete()) return
            }
            pending.writeText(Json.encodeToString(Snapshot(rules, blocked)))
            if (!pending.renameTo(target)) pending.delete()
        }
    }
}
