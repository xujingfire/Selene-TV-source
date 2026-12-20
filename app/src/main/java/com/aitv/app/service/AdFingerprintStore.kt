package com.aitv.app.service

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest

/** 只收录经复核的广告切片。首次访问及持久化由播放服务在 IO 线程执行。 */
internal object AdFingerprintStore {
    private var app: Context? = null
    private val library by lazy {
        val file = app?.let { File(it.noBackupFilesDir, "ad-fingerprints-v1.json") }
        AdFingerprintLibrary(file)
    }
    // 结构观察和已确认的画面指纹分别保存，旧版指纹无需迁移。观察记录不能触发抽帧。
    val breaks by lazy { AdBreakLibrary(app?.let { File(it.noBackupFilesDir, "ad-breaks-v1.json") }) }
    val rules by lazy { AdRuleLibrary(app?.let { File(it.noBackupFilesDir, "ad-rules-v1.json") }) }

    fun init(context: Context) { app = context.applicationContext }
    fun hasEntries(): Boolean = count() > 0
    fun hasDuration(durationMs: Long): Boolean = library.hasDuration(durationMs)
    fun count(): Int = library.count()
    fun breakCount(): Int = breaks.count()
    fun match(signature: AdFingerprint): Boolean = library.match(signature)
    fun forget(samples: List<AdFingerprint>, digests: Set<String> = emptySet()) = library.forget(samples, digests)
    val manualVersion get() = library.manualVersion
    fun manualMatch(digest: String, durationMs: Long) = library.manualMatch(digest, durationMs)
    fun remember(signature: AdFingerprint, source: String) = library.remember(signature, source)
    fun sample(signature: AdFingerprint, source: String, digest: String? = null) = library.sample(signature, source, digest)
    fun matchBytes(digest: String, durationMs: Long) = library.matchBytes(digest, durationMs)
    fun rememberSamples(samples: List<AdFingerprintLibrary.Entry>, stillValid: () -> Boolean) {
        if (samples.isNotEmpty()) library.rememberSamples(samples, stillValid)
    }
    fun clear() {
        library.clear()
        breaks.clear()
        rules.clear()
    }
}

internal class AdFingerprintLibrary(private val file: File?, private val capacity: Int = 256) {
    @Serializable
    data class Entry(
        val signature: AdFingerprint?,
        val sourceHash: Long,
        val digest: String? = null,
        // 仅用户明确确认的明文切片可以单独按字节摘要命中。旧记录仍沿用原来的双片规则。
        val manualDurationMs: Long? = null,
    ) {
        fun valid() = if (manualDurationMs != null) {
            manualDurationMs in 500L..60_000L && digest != null && digest.matches(Regex("[0-9a-f]{64}")) &&
                (signature == null || (signature.valid() && signature.fitsDuration(manualDurationMs)))
        } else signature?.valid() == true
    }

    @Volatile var manualVersion = 0
        private set

    private val entries = runCatching {
        if (file == null || file.length() !in 1L..256 * 1024L) emptyList()
        else Json.decodeFromString<List<Entry>>(file.readText())
            .filter { it.valid() }
            .takeLast(capacity)
    }.getOrDefault(emptyList()).toMutableList()

    @Synchronized
    fun count(): Int = entries.size

    @Synchronized
    fun hasDuration(durationMs: Long): Boolean = entries.any { it.signature?.fitsDuration(durationMs) == true }

    @Synchronized
    fun match(signature: AdFingerprint): Boolean =
        signature.valid() && entries.any { it.signature?.matches(signature) == true }

    @Synchronized
    fun forget(samples: List<AdFingerprint>, digests: Set<String> = emptySet()) {
        if (entries.removeAll { entry ->
                entry.digest in digests || samples.any { entry.signature?.matches(it) == true }
            }) {
            manualVersion++
            persist()
        }
    }

    private fun sourceHash(source: String): Long {
        val name = source.substringBefore('?').substringBefore('#')
        val host = runCatching { URI(name).host?.lowercase() }.getOrNull() ?: name
        val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray())
        return ByteBuffer.wrap(digest).long
    }

    fun remember(signature: AdFingerprint, source: String) = rememberAll(listOf(signature to source))

    // 自动学习仍需有效的三帧指纹。手动确认的无画面记录只通过 manualMatch 精确复用。
    @Synchronized
    fun matchBytes(digest: String, durationMs: Long): AdFingerprint? =
        entries.firstOrNull { it.digest == digest && it.signature?.fitsDuration(durationMs) == true }?.signature

    @Synchronized
    fun manualMatch(digest: String, durationMs: Long): Entry? = entries.firstOrNull {
        it.manualDurationMs != null && it.digest == digest && kotlin.math.abs(it.manualDurationMs - durationMs) <= 2L
    }

    fun sample(signature: AdFingerprint, source: String, digest: String? = null) =
        Entry(signature, sourceHash(source), digest?.takeIf { it.matches(Regex("[0-9a-f]{64}")) })

    fun rememberAll(samples: List<Pair<AdFingerprint, String>>, stillValid: () -> Boolean = { true }) =
        rememberSamples(samples.map { (signature, source) -> sample(signature, source) }, stillValid)

    @Synchronized
    fun rememberSamples(samples: List<Entry>, stillValid: () -> Boolean) {
        // 守护清空操作：清空前启动的旧任务不得在清空后重新写入。
        if (!stillValid()) return
        var changed = false
        for (entry in samples) {
            // 保留首次确认的特征，避免把相似样本不断写回造成匹配阈值漂移。
            if (!entry.valid()) continue
            if (entry.manualDurationMs != null) {
                entries.removeAll { it.digest == entry.digest }
                manualVersion++
            } else if (entry.signature?.let(::match) == true) continue
            entries.add(entry)
            if (entries.size > capacity) entries.removeAt(0)
            changed = true
        }
        if (changed) persist()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        manualVersion++
        persist()
    }

    private fun persist() {
        val target = file ?: return
        // 同目录重命名避免中途退出损坏原库。磁盘不可写时本次会话仍能使用内存库。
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
