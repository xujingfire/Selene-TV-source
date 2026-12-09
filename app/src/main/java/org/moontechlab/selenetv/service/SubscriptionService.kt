package org.moontechlab.selenetv.service

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.moontechlab.selenetv.data.local.LocalStore
import org.moontechlab.selenetv.model.LiveSource
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SubscriptionItem
import org.moontechlab.selenetv.util.Base58
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object SubscriptionService {
    private const val TAG = "SubscriptionService"
    private const val MAX_SUBSCRIPTION_BYTES = 2 * 1024 * 1024  // 2 MB 上限：防止恶意订阅 OOM
    private const val MAX_REDIRECTS = 5

    class SubscriptionException(message: String) : Exception(message)

    data class ParsedSubscription(
        val searchResources: List<SearchResource>,
        val liveSources: List<LiveSource>,
    )

    data class RefreshSummary(
        val total: Int,
        val succeeded: Int,
        val failed: Int,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val storeLock = Any()

    /**
     * 解析重定向 Location，支持相对路径与跨协议跳转，仅允许 http/https。
     */
    internal fun resolveRedirectUrl(currentUrl: String, location: String?): String? {
        val raw = location?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val resolved = try {
            URL(URL(currentUrl), raw)
        } catch (_: MalformedURLException) {
            return null
        }
        val scheme = resolved.protocol?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return resolved.toString()
    }

    /**
     * 自动识别明文 JSON 与 Base58 订阅响应体并解析。
     */
    fun decodeAndParseSubscription(rawBody: String): ParsedSubscription {
        val trimmed = rawBody.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) {
            throw SubscriptionException("订阅内容为空")
        }
        if (trimmed.startsWith("{")) {
            return parseSubscriptionJson(trimmed)
        }
        val compact = trimmed.filterNot { it.isWhitespace() }
        val decoded = try {
            Base58.decode(compact)
        } catch (e: Exception) {
            throw SubscriptionException("订阅内容格式无效：既不是有效的 JSON，也不是有效的 Base58 订阅")
        }
        val text = String(decoded, Charsets.UTF_8)
        return parseSubscriptionJson(text)
    }

    /** 纯解析：JSON 字符串 → ParsedSubscription。失败抛 SubscriptionException。 */
    fun parseSubscriptionJson(text: String): ParsedSubscription {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            throw SubscriptionException("订阅内容格式无效: ${e.message}")
        }

        val apiSiteEntries = extractObjectEntries(root["api_site"])
        val livesEntries = extractObjectEntries(root["lives"])

        val searchResources = apiSiteEntries.mapNotNull { (fallbackKey, obj) ->
            try {
                if (obj["disabled"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
                val api = obj["api"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (api.isEmpty()) return@mapNotNull null
                SearchResource(
                    key = obj["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackKey,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    api = api,
                    detail = obj["detail"]?.jsonPrimitive?.contentOrNull,
                    from = obj["from"]?.jsonPrimitive?.contentOrNull,
                    disabled = false,
                )
            } catch (_: Exception) {
                null
            }
        }

        val liveSources = livesEntries.mapNotNull { (fallbackKey, obj) ->
            try {
                if (obj["disabled"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
                val liveUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (liveUrl.isEmpty()) return@mapNotNull null
                LiveSource(
                    key = obj["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackKey,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    url = liveUrl,
                    ua = obj["ua"]?.jsonPrimitive?.contentOrNull ?: "",
                    epg = obj["epg"]?.jsonPrimitive?.contentOrNull ?: "",
                    from = obj["from"]?.jsonPrimitive?.contentOrNull ?: "",
                    disabled = false,
                )
            } catch (_: Exception) {
                null
            }
        }

        if (searchResources.isEmpty() && liveSources.isEmpty()) {
            throw SubscriptionException("订阅内容无可用源")
        }

        return ParsedSubscription(searchResources, liveSources)
    }

    /**
     * 兼容 MoonTV 常见的 JsonObject Map 形态与 JsonArray 对象列表形态；
     * 数组内的非对象元素（如纯字符串）安全跳过。
     */
    private fun extractObjectEntries(element: kotlinx.serialization.json.JsonElement?): List<Pair<String, JsonObject>> {
        if (element == null) return emptyList()
        return when (element) {
            is JsonObject -> element.entries.mapNotNull { (k, v) ->
                (v as? JsonObject)?.let { k to it }
            }
            is JsonArray -> element.mapIndexedNotNull { idx, v ->
                (v as? JsonObject)?.let { "item_$idx" to it }
            }
            else -> emptyList()
        }
    }

    /**
     * 从订阅 URL 提取可读名称，优先 host/文件名，失败兜底截断原串。
     */
    fun deriveSubscriptionName(url: String): String {
        val trimmed = url.trim()
        return try {
            val parsed = URL(trimmed)
            val host = parsed.host?.takeIf { it.isNotBlank() } ?: return trimmed.take(32)
            val lastSegment = parsed.path
                ?.split('/')
                ?.lastOrNull { it.isNotBlank() }
            if (lastSegment != null && lastSegment.contains('.')) {
                "$host/$lastSegment"
            } else {
                host
            }
        } catch (_: Exception) {
            trimmed.take(32).ifEmpty { "订阅" }
        }
    }

    /**
     * 按列表顺序合并所有已启用订阅的影视源与直播源，按 key 与 URL/API 去重（先启用者优先）。
     */
    fun mergeEnabledSources(subscriptions: List<SubscriptionItem>): ParsedSubscription {
        val mergedSearch = mutableListOf<SearchResource>()
        val seenSearchKeys = HashSet<String>()
        val seenSearchApis = HashSet<String>()

        val mergedLives = mutableListOf<LiveSource>()
        val seenLiveKeys = HashSet<String>()
        val seenLiveUrls = HashSet<String>()

        for (sub in subscriptions) {
            if (!sub.enabled) continue

            for (res in sub.searchResources) {
                if (res.disabled) continue
                val api = res.api.trim()
                if (api.isEmpty()) continue
                val key = res.key.trim()
                if (key.isNotEmpty() && key in seenSearchKeys) continue
                if (api in seenSearchApis) continue
                if (key.isNotEmpty()) seenSearchKeys.add(key)
                seenSearchApis.add(api)
                mergedSearch.add(if (api == res.api) res else res.copy(api = api))
            }

            for (live in sub.liveSources) {
                if (live.disabled) continue
                val liveUrl = live.url.trim()
                if (liveUrl.isEmpty()) continue
                val key = live.key.trim()
                if (key.isNotEmpty() && key in seenLiveKeys) continue
                if (liveUrl in seenLiveUrls) continue
                if (key.isNotEmpty()) seenLiveKeys.add(key)
                seenLiveUrls.add(liveUrl)
                mergedLives.add(if (liveUrl == live.url) live else live.copy(url = liveUrl))
            }
        }

        return ParsedSubscription(mergedSearch, mergedLives)
    }

    /**
     * 同步阻塞：HTTP GET 订阅 URL → 自动识别 JSON/Base58 → 解析并校验。失败抛 SubscriptionException。
     * 必须在 Dispatchers.IO 调用。
     */
    fun fetchAndParse(url: String): ParsedSubscription {
        val body = httpGet(url)
        return decodeAndParseSubscription(body)
    }

    /**
     * 添加订阅并立即拉取校验。成功后写入 LocalStore 并刷新运行时缓存。
     * 必须在 Dispatchers.IO 调用。
     */
    fun addSubscription(url: String, name: String = ""): SubscriptionItem {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            throw SubscriptionException("请输入订阅链接")
        }
        synchronized(storeLock) {
            if (LocalStore.getSubscriptions().any { it.url.trim() == trimmedUrl }) {
                throw SubscriptionException("该订阅链接已存在")
            }
        }
        val parsed = fetchAndParse(trimmedUrl)
        val trimmedName = name.trim()
        val item = SubscriptionItem(
            id = UUID.randomUUID().toString(),
            name = trimmedName.ifEmpty { deriveSubscriptionName(trimmedUrl) },
            url = trimmedUrl,
            enabled = true,
            searchResources = parsed.searchResources,
            liveSources = parsed.liveSources,
            updatedAt = System.currentTimeMillis(),
            lastError = null,
        )
        synchronized(storeLock) {
            val current = LocalStore.getSubscriptions()
            if (current.any { it.url.trim() == trimmedUrl }) {
                throw SubscriptionException("该订阅链接已存在")
            }
            LocalStore.saveSubscriptions(current + item)
        }
        clearCaches()
        return item
    }

    /**
     * 更新订阅。URL 未变化时仅改备注名称（无需联网）；URL 变更则重新拉取校验。
     * 必须在 Dispatchers.IO 调用。
     */
    fun updateSubscription(id: String, url: String, name: String): SubscriptionItem {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            throw SubscriptionException("请输入订阅链接")
        }
        val existing = synchronized(storeLock) {
            val list = LocalStore.getSubscriptions()
            if (list.any { it.id != id && it.url.trim() == trimmedUrl }) {
                throw SubscriptionException("该订阅链接已存在")
            }
            list.firstOrNull { it.id == id }
                ?: throw SubscriptionException("订阅不存在")
        }

        val finalName = name.trim().ifEmpty { deriveSubscriptionName(trimmedUrl) }
        val urlChanged = existing.url.trim() != trimmedUrl
        val parsed = if (urlChanged) fetchAndParse(trimmedUrl) else null

        val updated = synchronized(storeLock) {
            val list = LocalStore.getSubscriptions()
            if (list.any { it.id != id && it.url.trim() == trimmedUrl }) {
                throw SubscriptionException("该订阅链接已存在")
            }
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) throw SubscriptionException("订阅不存在")
            val cur = list[idx]
            val next = if (parsed != null) {
                cur.copy(
                    name = finalName,
                    url = trimmedUrl,
                    searchResources = parsed.searchResources,
                    liveSources = parsed.liveSources,
                    updatedAt = System.currentTimeMillis(),
                    lastError = null,
                )
            } else {
                cur.copy(name = finalName)
            }
            val newList = list.toMutableList().apply { set(idx, next) }
            LocalStore.saveSubscriptions(newList)
            next
        }
        if (urlChanged) clearCaches()
        return updated
    }

    fun toggleSubscription(id: String): List<SubscriptionItem> {
        val updated = synchronized(storeLock) {
            val list = LocalStore.getSubscriptions()
            val next = list.map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
            LocalStore.saveSubscriptions(next)
            next
        }
        clearCaches()
        return updated
    }

    fun deleteSubscription(id: String): List<SubscriptionItem> {
        val updated = synchronized(storeLock) {
            val list = LocalStore.getSubscriptions()
            val next = list.filterNot { it.id == id }
            LocalStore.saveSubscriptions(next)
            next
        }
        clearCaches()
        return updated
    }

    /**
     * 刷新单条订阅：成功更新源并清空错误；失败仅记录 lastError 并保留上次成功缓存的源。
     * 必须在 Dispatchers.IO 调用。
     */
    fun refreshSubscription(id: String): Result<SubscriptionItem> {
        val target = synchronized(storeLock) {
            LocalStore.getSubscriptions().firstOrNull { it.id == id }
        } ?: return Result.failure(SubscriptionException("订阅不存在"))

        val outcome = runCatching { fetchAndParse(target.url) }
        var resultItem: SubscriptionItem? = null
        synchronized(storeLock) {
            val list = LocalStore.getSubscriptions()
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) return@synchronized
            val cur = list[idx]
            if (cur.url != target.url) {
                Log.w(TAG, "刷新期间订阅 URL 已变更，丢弃旧结果 id=$id")
                return@synchronized
            }
            val next = outcome.fold(
                onSuccess = { parsed ->
                    cur.copy(
                        searchResources = parsed.searchResources,
                        liveSources = parsed.liveSources,
                        updatedAt = System.currentTimeMillis(),
                        lastError = null,
                    )
                },
                onFailure = { err ->
                    cur.copy(lastError = err.message ?: "刷新失败")
                },
            )
            resultItem = next
            val newList = list.toMutableList().apply { set(idx, next) }
            LocalStore.saveSubscriptions(newList)
        }

        return outcome.fold(
            onSuccess = {
                clearCaches()
                Result.success(resultItem ?: target)
            },
            onFailure = { err ->
                Log.w(TAG, "刷新订阅失败 id=$id: ${err::class.simpleName}: ${err.message}")
                Result.failure(err)
            },
        )
    }

    /**
     * 并发刷新所有已启用订阅；单条失败保留其上次成功缓存的源并记录 lastError。
     */
    suspend fun refreshAllEnabled(): RefreshSummary = withContext(Dispatchers.IO) {
        val targets = synchronized(storeLock) {
            LocalStore.getSubscriptions().filter { it.enabled }
        }
        if (targets.isEmpty()) {
            return@withContext RefreshSummary(total = 0, succeeded = 0, failed = 0)
        }

        val fetched = coroutineScope {
            targets.map { item ->
                async {
                    item.id to (item.url to runCatching { fetchAndParse(item.url) })
                }
            }.awaitAll().toMap()
        }

        var succeeded = 0
        var failed = 0
        synchronized(storeLock) {
            val current = LocalStore.getSubscriptions()
            val now = System.currentTimeMillis()
            val updated = current.map { item ->
                val pair = fetched[item.id] ?: return@map item
                val (expectedUrl, outcome) = pair
                if (!item.enabled || item.url != expectedUrl) return@map item
                outcome.fold(
                    onSuccess = { parsed ->
                        succeeded++
                        item.copy(
                            searchResources = parsed.searchResources,
                            liveSources = parsed.liveSources,
                            updatedAt = now,
                            lastError = null,
                        )
                    },
                    onFailure = { err ->
                        failed++
                        Log.w(TAG, "刷新订阅失败 (${item.name}): ${err::class.simpleName}: ${err.message}")
                        item.copy(lastError = err.message ?: "刷新失败")
                    },
                )
            }
            LocalStore.saveSubscriptions(updated)
        }

        if (succeeded > 0) {
            clearCaches()
        }
        RefreshSummary(total = targets.size, succeeded = succeeded, failed = failed)
    }

    suspend fun refreshAndPersist(): Boolean =
        refreshAllEnabled().let { it.total > 0 && it.failed == 0 }

    private fun clearCaches() {
        LiveService.clearAllCache()
        SearchCacheService.clearCache()
    }

    private fun httpGet(url: String): String {
        var currentUrl = url.trim()
        val initial = try {
            URL(currentUrl)
        } catch (e: MalformedURLException) {
            throw SubscriptionException("订阅链接格式无效: ${e.message}")
        }
        val initialScheme = initial.protocol?.lowercase()
        if (initialScheme != "http" && initialScheme != "https") {
            throw SubscriptionException("订阅链接协议不支持（仅 http/https）")
        }

        var redirects = 0
        while (true) {
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            if (conn is HttpsURLConnection) {
                conn.sslSocketFactory = trustAllSslSocketFactory()
                conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.setRequestProperty("User-Agent", "Selene-TV")
            try {
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val nextUrl = resolveRedirectUrl(currentUrl, conn.getHeaderField("Location"))
                        ?: throw SubscriptionException("订阅重定向地址无效")
                    if (redirects >= MAX_REDIRECTS) {
                        throw SubscriptionException("订阅重定向次数过多")
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }
                if (code != 200) throw SubscriptionException("获取订阅内容失败 ($code)")
                return conn.inputStream.use { input ->
                    val capped = readBytesCapped(input, MAX_SUBSCRIPTION_BYTES)
                    String(capped, Charsets.UTF_8).trim()
                }
            } finally {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
    }

    /**
     * 读取输入流并限制最大字节数。超出 cap 抛 SubscriptionException。
     */
    private fun readBytesCapped(input: InputStream, cap: Int): ByteArray {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(tmp)
            if (n < 0) break
            total += n
            if (total > cap) throw SubscriptionException("订阅内容超过 ${cap / 1024} KB 上限")
            buf.write(tmp, 0, n)
        }
        return buf.toByteArray()
    }

    private fun trustAllSslSocketFactory(): SSLSocketFactory {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tm, SecureRandom())
        return ctx.socketFactory
    }
}
