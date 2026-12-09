package org.moontechlab.selenetv.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

data class AiVisionVerdict(
    val hasAdWatermark: Boolean,
    val hasSplicedAd: Boolean,
    val reason: String,
)

/**
 * 可选多模态 AI 视觉审核服务：
 * 复用 OkHttp 与 kotlinx.serialization（零新增依赖），兼容 Gemini REST API 与 OpenAI 兼容视觉 API。
 * 将不同时间点的 2 帧横向拼接为 640×180 低清图发送，单次仅约 20~30KB。
 */
object AiVisionService {
    private const val TAG = "AiVisionService"
    private const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    private const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
    private const val DECISION_THRESHOLD = 0.65

    private const val PROMPT =
        "这是一部影视剧不同时间点抽取的两张拼接截图（左帧与右帧）。请判断：" +
            "1) 画面上下黑边或边角是否存在固定不变的文字广告/博彩网址/微信群号/跑马灯水印（正常电影中英文字幕不算）；" +
            "2) 其中一帧是否为突兀插入的商业或博彩视频广告。" +
            "请仅返回一行 JSON，不要任何多余文字：" +
            "{\"has_ad_watermark\": true/false, \"has_spliced_ad\": true/false, \"reason\": \"12字以内简短说明\"}"

    private const val SINGLE_AD_PROMPT =
        "这是一张影视剧视频片段中抽出的单张截图。请判断该画面是否为突兀插入的商业广告、博彩/App/二维码推广或插播片花（正常正片剧情、转场、片头片尾字幕或黑屏不算）。" +
            "请仅返回一行 JSON，不要任何多余文字：" +
            "{\"is_ad\": true/false, \"reason\": \"12字以内简短说明\"}"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val visionClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    internal fun isGeminiEndpoint(baseUrl: String): Boolean =
        baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)

    internal fun isGeminiDecisionModel(model: String): Boolean =
        model.trim().removePrefix("models/").lowercase().startsWith("gemini-decision")

    internal fun buildGeminiEndpoint(baseUrl: String, model: String, apiKey: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanModel = model.trim().ifEmpty { DEFAULT_GEMINI_MODEL }
            .removePrefix("models/")
        return "$cleanBase/v1beta/models/$cleanModel:generateContent?key=$apiKey"
    }

    internal fun buildGeminiDecisionEndpoint(baseUrl: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return when {
            cleanBase.endsWith("/v1beta/decisions", ignoreCase = true) -> cleanBase
            cleanBase.endsWith("/v1beta", ignoreCase = true) -> "$cleanBase/decisions"
            else -> "$cleanBase/v1beta/decisions"
        }
    }

    internal fun buildOpenAiEndpoint(baseUrl: String): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.endsWith("/chat/completions", ignoreCase = true)) {
            return cleanBase
        }
        val path = runCatching { URI(cleanBase).path.orEmpty().trimEnd('/') }.getOrDefault("")
        return if (path.isEmpty()) {
            "$cleanBase/v1/chat/completions"
        } else {
            "$cleanBase/chat/completions"
        }
    }

    internal fun parseVisionResponseJson(rawContent: String): AiVisionVerdict? {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return null

        val unwrapped = trimmed
            .replace(Regex("""^```(?:json)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*```$"""), "")
            .trim()
        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonSlice = unwrapped.substring(start, end + 1)

        return try {
            val obj = json.parseToJsonElement(jsonSlice).jsonObject
            if (!obj.containsKey("has_ad_watermark") && !obj.containsKey("has_spliced_ad")) {
                return null
            }
            val watermark = obj["has_ad_watermark"]?.jsonPrimitive?.booleanOrNull ?: false
            val spliced = obj["has_spliced_ad"]?.jsonPrimitive?.booleanOrNull ?: false
            val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            AiVisionVerdict(
                hasAdWatermark = watermark,
                hasSplicedAd = spliced,
                reason = reason,
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseGeminiDecisionResponse(rawJson: String): AiVisionVerdict? {
        if (rawJson.isBlank()) return null
        return try {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val answers = root["answers"]?.jsonObject ?: return null
            val watermarkProb = answers["has_ad_watermark"]?.jsonObject
                ?.get("noul")?.jsonPrimitive?.doubleOrNull
            val splicedProb = answers["has_spliced_ad"]?.jsonObject
                ?.get("noul")?.jsonPrimitive?.doubleOrNull
            if (watermarkProb == null && splicedProb == null) return null

            val hasWatermark = (watermarkProb ?: 0.0) >= DECISION_THRESHOLD
            val hasSpliced = (splicedProb ?: 0.0) >= DECISION_THRESHOLD
            val location = answers["watermark_location"]?.jsonObject
                ?.get("choice")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()

            val reason = when {
                hasSpliced && hasWatermark -> "含插播广告与固定水印"
                hasSpliced -> "AI 识别含插播广告"
                hasWatermark -> when (location) {
                    "letterbox" -> "黑边含固定广告水印"
                    "corner" -> "边角含固定广告水印"
                    "overlay" -> "画面含固定广告水印"
                    else -> "AI 识别含固定水印"
                }
                else -> "正常正片画面"
            }
            AiVisionVerdict(
                hasAdWatermark = hasWatermark,
                hasSplicedAd = hasSpliced,
                reason = reason,
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseSingleAdDecisionResponse(rawJson: String): Boolean? {
        if (rawJson.isBlank()) return null
        return try {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val prob = root["answers"]?.jsonObject
                ?.get("is_midroll_ad")?.jsonObject
                ?.get("noul")?.jsonPrimitive?.doubleOrNull
                ?: return null
            prob >= DECISION_THRESHOLD
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseSingleAdVisionResponseJson(rawContent: String): Boolean? {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return null

        val unwrapped = trimmed
            .replace(Regex("""^```(?:json)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*```$"""), "")
            .trim()
        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonSlice = unwrapped.substring(start, end + 1)

        return try {
            val obj = json.parseToJsonElement(jsonSlice).jsonObject
            if (!obj.containsKey("is_ad")) return null
            obj["is_ad"]?.jsonPrimitive?.booleanOrNull
        } catch (_: Exception) {
            null
        }
    }

    suspend fun inspectFrames(frameA: Bitmap, frameB: Bitmap): AiVisionVerdict? {
        val baseUrl = AppDataService.getAiVisionBaseUrlSync().trim()
        val apiKey = AppDataService.getAiVisionApiKeySync().trim()
        if (baseUrl.isEmpty() || apiKey.isEmpty()) return null
        val model = AppDataService.getAiVisionModelSync().trim()

        return withContext(Dispatchers.IO) {
            try {
                val base64Jpeg = stitchAndEncodeJpeg(frameA, frameB)
                when {
                    isGeminiDecisionModel(model) -> callGeminiDecision(baseUrl, apiKey, model, base64Jpeg)
                    isGeminiEndpoint(baseUrl) -> callGemini(baseUrl, apiKey, model, base64Jpeg)
                    else -> callOpenAiCompatible(baseUrl, apiKey, model, base64Jpeg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "inspectFrames failed: ${e.message}")
                null
            }
        }
    }

    /**
     * 对单张截图判别是否为中插广告；未配置视觉 API 或请求失败时返回 null（供上层降级处理）。
     */
    suspend fun isAdFrame(frame: Bitmap): Boolean? {
        val baseUrl = AppDataService.getAiVisionBaseUrlSync().trim()
        val apiKey = AppDataService.getAiVisionApiKeySync().trim()
        if (baseUrl.isEmpty() || apiKey.isEmpty()) return null
        val model = AppDataService.getAiVisionModelSync().trim()

        return withContext(Dispatchers.IO) {
            try {
                val base64Jpeg = encodeSingleJpeg(frame)
                when {
                    isGeminiDecisionModel(model) -> callGeminiDecisionSingleAd(baseUrl, apiKey, model, base64Jpeg)
                    isGeminiEndpoint(baseUrl) -> callGeminiSingleAd(baseUrl, apiKey, model, base64Jpeg)
                    else -> callOpenAiSingleAd(baseUrl, apiKey, model, base64Jpeg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "isAdFrame failed: ${e.message}")
                null
            }
        }
    }

    private fun callGeminiDecision(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): AiVisionVerdict? {
        val url = buildGeminiDecisionEndpoint(baseUrl)
        val cleanModel = model.trim().removePrefix("models/").ifEmpty { "gemini-decision-1" }
        val bodyJson = buildJsonObject {
            put("model", JsonPrimitive(cleanModel))
            put(
                "input",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put(
                                "text",
                                JsonPrimitive("这是一部影视剧不同时间点抽取的两张拼接截图（左帧与右帧）。正常电影中英文字幕不算广告水印。"),
                            )
                        },
                    )
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("image"))
                            put("data", JsonPrimitive(base64Jpeg))
                            put("mime_type", JsonPrimitive("image/jpeg"))
                            put("resolution", JsonPrimitive("medium"))
                        },
                    )
                },
            )
            put(
                "questions",
                buildJsonObject {
                    put(
                        "has_ad_watermark",
                        buildJsonObject {
                            put("type", JsonPrimitive("noul"))
                            put(
                                "instructions",
                                JsonPrimitive("画面上下黑边或边角是否存在固定不变的文字广告、博彩网址、微信/TG群号或跑马灯水印？正常电影对白字幕不算。"),
                            )
                        },
                    )
                    put(
                        "has_spliced_ad",
                        buildJsonObject {
                            put("type", JsonPrimitive("noul"))
                            put(
                                "instructions",
                                JsonPrimitive("左右两帧中是否包含突兀插入的商业或博彩视频广告片段？"),
                            )
                        },
                    )
                    put(
                        "watermark_location",
                        buildJsonObject {
                            put("type", JsonPrimitive("choice"))
                            put("instructions", JsonPrimitive("如果存在固定广告水印，它位于什么位置？"))
                            put(
                                "criteria",
                                buildJsonObject {
                                    put("none", JsonPrimitive("无固定广告水印（含仅有正常中英字幕）"))
                                    put("letterbox", JsonPrimitive("位于上下黑边区域内"))
                                    put("corner", JsonPrimitive("位于画面四个边角之一"))
                                    put("overlay", JsonPrimitive("位于画面中部或横向跑马灯遮挡正片"))
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        visionClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "Gemini Decisions API error: ${resp.code}")
                return null
            }
            val text = resp.body?.string().orEmpty()
            return parseGeminiDecisionResponse(text)
        }
    }

    private fun stitchAndEncodeJpeg(frameA: Bitmap, frameB: Bitmap): String {
        val w = frameA.width + frameB.width
        val h = maxOf(frameA.height, frameB.height)
        val combined = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        try {
            val canvas = Canvas(combined)
            canvas.drawBitmap(frameA, 0f, 0f, null)
            canvas.drawBitmap(frameB, frameA.width.toFloat(), 0f, null)
            combined.compress(Bitmap.CompressFormat.JPEG, 65, out)
        } finally {
            combined.recycle()
        }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun encodeSingleJpeg(frame: Bitmap): String {
        val out = ByteArrayOutputStream()
        frame.compress(Bitmap.CompressFormat.JPEG, 65, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun callGeminiDecisionSingleAd(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): Boolean? {
        val url = buildGeminiDecisionEndpoint(baseUrl)
        val cleanModel = model.trim().removePrefix("models/").ifEmpty { "gemini-decision-1" }
        val bodyJson = buildJsonObject {
            put("model", JsonPrimitive(cleanModel))
            put(
                "input",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put(
                                "text",
                                JsonPrimitive("这是一张影视剧片段中抽出的截图。正常正片剧情、转场、片头片尾字幕或黑屏不算广告。"),
                            )
                        },
                    )
                    add(
                        buildJsonObject {
                            put("type", JsonPrimitive("image"))
                            put("data", JsonPrimitive(base64Jpeg))
                            put("mime_type", JsonPrimitive("image/jpeg"))
                            put("resolution", JsonPrimitive("medium"))
                        },
                    )
                },
            )
            put(
                "questions",
                buildJsonObject {
                    put(
                        "is_midroll_ad",
                        buildJsonObject {
                            put("type", JsonPrimitive("noul"))
                            put(
                                "instructions",
                                JsonPrimitive("该截图是否为突兀插入的商业广告、博彩/App/二维码推广或插播推广视频画面？"),
                            )
                        },
                    )
                },
            )
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        visionClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "Gemini Decisions API single-ad error: ${resp.code}")
                return null
            }
            val text = resp.body?.string().orEmpty()
            return parseSingleAdDecisionResponse(text)
        }
    }

    private fun callGemini(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): AiVisionVerdict? =
        executeGeminiRaw(baseUrl, apiKey, model, PROMPT, base64Jpeg)
            ?.let(::parseVisionResponseJson)

    private fun callGeminiSingleAd(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): Boolean? =
        executeGeminiRaw(baseUrl, apiKey, model, SINGLE_AD_PROMPT, base64Jpeg)
            ?.let(::parseSingleAdVisionResponseJson)

    private fun executeGeminiRaw(
        baseUrl: String,
        apiKey: String,
        model: String,
        prompt: String,
        base64Jpeg: String,
    ): String? {
        val url = buildGeminiEndpoint(baseUrl, model, apiKey)
        val bodyJson = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put(
                                "parts",
                                buildJsonArray {
                                    add(buildJsonObject { put("text", JsonPrimitive(prompt)) })
                                    add(
                                        buildJsonObject {
                                            put(
                                                "inline_data",
                                                buildJsonObject {
                                                    put("mime_type", JsonPrimitive("image/jpeg"))
                                                    put("data", JsonPrimitive(base64Jpeg))
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put(
                "generationConfig",
                buildJsonObject {
                    put("temperature", JsonPrimitive(0.0))
                    put("response_mime_type", JsonPrimitive("application/json"))
                },
            )
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        visionClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "Gemini vision API error: ${resp.code}")
                return null
            }
            val text = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(text).jsonObject
            return root["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")
                ?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                .orEmpty()
        }
    }

    private fun callOpenAiCompatible(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): AiVisionVerdict? =
        executeOpenAiRaw(baseUrl, apiKey, model, PROMPT, base64Jpeg)
            ?.let(::parseVisionResponseJson)

    private fun callOpenAiSingleAd(
        baseUrl: String,
        apiKey: String,
        model: String,
        base64Jpeg: String,
    ): Boolean? =
        executeOpenAiRaw(baseUrl, apiKey, model, SINGLE_AD_PROMPT, base64Jpeg)
            ?.let(::parseSingleAdVisionResponseJson)

    private fun executeOpenAiRaw(
        baseUrl: String,
        apiKey: String,
        model: String,
        prompt: String,
        base64Jpeg: String,
    ): String? {
        val url = buildOpenAiEndpoint(baseUrl)
        val effectiveModel = model.ifEmpty { DEFAULT_OPENAI_MODEL }
        val bodyJson = buildJsonObject {
            put("model", JsonPrimitive(effectiveModel))
            put("temperature", JsonPrimitive(0.0))
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(prompt)) })
                                    add(
                                        buildJsonObject {
                                            put("type", JsonPrimitive("image_url"))
                                            put(
                                                "image_url",
                                                buildJsonObject {
                                                    put("url", JsonPrimitive("data:image/jpeg;base64,$base64Jpeg"))
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        visionClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "OpenAI vision API error: ${resp.code}")
                return null
            }
            val text = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(text).jsonObject
            return root["choices"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("message")
                ?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                .orEmpty()
        }
    }
}
