package com.aitv.app.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** 以整段插播的摘要为索引。片名和正片也只接收摘要，避免把观看记录或签名地址写入指纹库。 */
internal class AdBreakLibrary(
    private val file: File?,
    private val capacity: Int = 256,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Observation(
        val fingerprint: String,
        val title: String,
        val media: String,
        val confirmed: Boolean = false,
        val keyRestored: Boolean = false,
    ) {
        fun valid() = digest.matches(fingerprint) && digest.matches(title) && digest.matches(media)
    }

    data class Evidence(val otherWorks: Int, val confirmedWorks: Int, val keyRestoredWorks: Int = 0)

    @Serializable
    private data class Work(
        val titles: Set<String>,
        val media: Set<String>,
        val since: Long,
        val confirmed: Boolean,
        val keyRestored: Boolean = false,
    ) {
        fun matches(o: Observation) = o.title in titles || o.media in media
        fun active(time: Long) = since >= 0 && since <= time && time - since < TTL_MS
    }

    private companion object {
        const val TTL_MS = 60L * 24 * 60 * 60 * 1000
        const val MAX_WORKS = 8
        // 每组共享上限，兼顾长剧的多集地址和整个文件的大小限制。
        const val MAX_IDENTITIES = 72
        val digest = Regex("[0-9a-f]{32}")
    }

    private val entries = linkedMapOf<String, List<Work>>()
    @Volatile var version: Long = 0
        private set

    init {
        val time = now()
        val stored = runCatching {
            if (file == null || file.length() !in 1L..1_048_576L) emptyMap()
            else Json.decodeFromString<Map<String, List<Work>>>(file.readText())
        }.getOrDefault(emptyMap())
        for ((id, works) in stored) {
            if (!digest.matches(id) || !independent(works)) continue
            val active = works.filter { it.active(time) }
            if (active.isNotEmpty()) put(id, active)
        }
    }

    // 损坏的文件不能通过重复列出同一作品抬高票数。
    private fun independent(works: List<Work>): Boolean {
        val titles = mutableSetOf<String>()
        val media = mutableSetOf<String>()
        return works.size in 1..MAX_WORKS && works.sumOf { it.titles.size + it.media.size } <= MAX_IDENTITIES &&
            works.all { work ->
                work.titles.isNotEmpty() && work.media.isNotEmpty() &&
                work.titles.all { digest.matches(it) && titles.add(it) } &&
                work.media.all { digest.matches(it) && media.add(it) }
            }
    }

    private fun put(id: String, works: List<Work>) {
        entries.remove(id)
        entries[id] = works
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun count(): Int {
        val time = now()
        return entries.values.count { works -> works.any { it.active(time) } }
    }

    @Synchronized
    fun nextExpiryMs(): Long {
        val time = now()
        return entries.values.asSequence().flatten().filter { it.active(time) }
            .minOfOrNull { it.since + TTL_MS } ?: Long.MAX_VALUE
    }

    @Synchronized
    fun evidence(observation: Observation): Evidence {
        if (!observation.valid()) return Evidence(0, 0)
        val time = now()
        val others = entries[observation.fingerprint].orEmpty().filter { it.active(time) && !it.matches(observation) }
        return Evidence(others.size, others.count { it.confirmed }, others.count { it.keyRestored })
    }

    /** 已独立确认过的整段可用于重播和同剧下一集。只读命中不增加作品数，也不更新有效期。 */
    @Synchronized
    fun isConfirmed(fingerprint: String): Boolean {
        val time = now()
        return entries[fingerprint].orEmpty().any { it.confirmed && it.active(time) }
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
        var changed = entries.keys.removeAll(rejected)
        // 比对之后若其他播放已修改记录，旧预分析只能撤销证据，不能重新添加它。
        for (o in if (current) observations else emptyList()) {
            if (!o.valid() || o.fingerprint in rejected) continue
            val works = entries[o.fingerprint].orEmpty().filter { it.active(time) }
            // 同名换源或同一正片改名只算一部。保留别名，避免下一次只匹配其中一个字段时重复计票。
            val (same, others) = works.partition { it.matches(o) }
            val merged = Work(
                (same.flatMap { it.titles } + o.title).toSet(),
                (same.flatMap { it.media } + o.media).toSet(),
                same.minOfOrNull { it.since } ?: time,
                o.confirmed || same.any { it.confirmed },
                o.keyRestored || same.any { it.keyRestored },
            )
            if (merged == same.singleOrNull()) continue
            // 优先保留已核实的样本。重复播放不会刷新过期时间。
            val next = (others + merged).sortedByDescending { it.confirmed }.take(MAX_WORKS)
            if (next == works) continue
            // 只截断别名会让换源或改名的剧集再次计票。身份过多时整组重新积累。
            if (next.sumOf { it.titles.size + it.media.size } > MAX_IDENTITIES) entries.remove(o.fingerprint)
            else put(o.fingerprint, next)
            changed = true
        }
        if (changed) {
            version++
            // 顺带淘汰其他片段的过期记录，不为单纯读取或重播额外写盘。
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.all { it.active(time) }) continue
                val active = entry.value.filter { it.active(time) }
                if (active.isEmpty()) iterator.remove() else entry.setValue(active)
            }
            persist()
        }
        return if (current) version else null
    }

    @Synchronized
    fun clear() {
        entries.clear()
        version++
        persist()
    }

    private fun persist() {
        val target = file ?: return
        val pending = File(target.parentFile, target.name + ".tmp")
        runCatching {
            if (entries.isEmpty()) {
                pending.delete()
                if (!target.exists() || target.delete()) return
            }
            pending.writeText(Json.encodeToString(entries))
            if (!pending.renameTo(target)) pending.delete()
        }
    }
}
