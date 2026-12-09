package org.moontechlab.selenetv.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SearchSuggestion(
    val title: String,
    val meta: String = "",
    val isMediaEntity: Boolean = false,
)

/**
 * 影视搜索联想服务：接入爱奇艺 Suggest 接口，支持拼音首字母（如 lldq → 流浪地球）实时联想中文片名。
 */
object SearchSuggestService {
    private const val TAG = "SearchSuggestService"
    private const val MAX_CACHE_ENTRIES = 64
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"

    private val NOISE_CONTAINS = listOf("免费", "预告", "在线观看", "完整版", "解说", "英文版")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val suggestClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, List<SearchSuggestion>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SearchSuggestion>>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    fun getCached(query: String): List<SearchSuggestion>? {
        val key = query.trim().lowercase()
        if (key.isEmpty()) return null
        return synchronized(cacheLock) { cache[key] }
    }

    internal fun putCache(query: String, items: List<SearchSuggestion>) {
        val key = query.trim().lowercase()
        if (key.isEmpty()) return
        synchronized(cacheLock) {
            cache[key] = items
        }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    suspend fun fetchSuggestions(query: String, limit: Int = 12): List<SearchSuggestion> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()
        getCached(trimmed)?.let { cached ->
            return cached.take(limit)
        }

        return withContext(Dispatchers.IO) {
            try {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "https://suggest.video.iqiyi.com/?if=mobile&key=$encoded"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", MOBILE_UA)
                    .header("Accept", "application/json")
                    .build()
                suggestClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Suggest request failed: ${resp.code}")
                        return@withContext emptyList()
                    }
                    val body = resp.body?.string().orEmpty()
                    val parsed = parseIqiyiSuggestJson(body, limit)
                    putCache(trimmed, parsed)
                    parsed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "fetchSuggestions failed: ${e.message}")
                emptyList()
            }
        }
    }

    private data class RankedCandidate(
        val tier: Int,
        val index: Int,
        val suggestion: SearchSuggestion,
    )

    internal fun parseIqiyiSuggestJson(rawJson: String, limit: Int = 12): List<SearchSuggestion> {
        if (rawJson.isBlank() || limit <= 0) return emptyList()
        val root = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        val dataArray = root["data"] as? JsonArray ?: return emptyList()

        val deduped = LinkedHashMap<String, RankedCandidate>()
        dataArray.forEachIndexed { idx, elem ->
            val obj = elem as? JsonObject ?: return@forEachIndexed
            val name = runCatching { obj["name"]?.jsonPrimitive?.contentOrNull?.trim() }.getOrNull().orEmpty()
            if (name.isEmpty()) return@forEachIndexed

            val aid = runCatching { obj["aid"]?.jsonPrimitive?.longOrNull }.getOrNull() ?: 0L
            val cname = runCatching { obj["cname"]?.jsonPrimitive?.contentOrNull?.trim() }.getOrNull().orEmpty()
            val year = runCatching { obj["year"]?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
            val isKnownQuery = runCatching { obj["is_known_query"]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: false

            if (aid <= 0L && !isKnownQuery && isLowQualityTail(name)) {
                return@forEachIndexed
            }

            val meta = buildList {
                if (aid > 0L && year in 1900..2035) add(year.toString())
                if (cname.isNotEmpty()) add(cname)
            }.joinToString(" · ")

            val tier = when {
                aid > 0L -> 0
                isKnownQuery -> 1
                else -> 2
            }
            val candidate = RankedCandidate(
                tier = tier,
                index = idx,
                suggestion = SearchSuggestion(
                    title = name,
                    meta = meta,
                    isMediaEntity = aid > 0L,
                ),
            )

            val dedupKey = name.lowercase()
            val existing = deduped[dedupKey]
            if (existing == null || shouldReplace(existing, candidate)) {
                deduped[dedupKey] = candidate
            }
        }

        return deduped.values
            .sortedWith(compareBy<RankedCandidate> { it.tier }.thenBy { it.index })
            .take(limit)
            .map { it.suggestion }
    }

    private fun isLowQualityTail(name: String): Boolean =
        NOISE_CONTAINS.any { name.contains(it) } || (name.endsWith("电影") && name.length > 2)

    private fun shouldReplace(existing: RankedCandidate, incoming: RankedCandidate): Boolean {
        if (incoming.tier != existing.tier) return incoming.tier < existing.tier
        return existing.suggestion.meta.isEmpty() && incoming.suggestion.meta.isNotEmpty()
    }
}
