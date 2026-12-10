package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiVisionServiceTest {

    @Test
    fun parses_plain_and_fenced_vision_json_responses() {
        val fenced = """
            ```json
            {"has_ad_watermark": true, "has_spliced_ad": false, "reason": "底部黑边含网址水印"}
            ```
        """.trimIndent()
        val parsed = AiVisionService.parseVisionResponseJson(fenced)
        assertTrue(parsed!!.hasAdWatermark)
        assertFalse(parsed.hasSplicedAd)
        assertEquals("底部黑边含网址水印", parsed.reason)

        val clean = AiVisionService.parseVisionResponseJson(
            """{"has_ad_watermark": false, "has_spliced_ad": false, "reason": "正常正片画面"}"""
        )
        assertFalse(clean!!.hasAdWatermark)
        assertFalse(clean.hasSplicedAd)
    }

    @Test
    fun invalid_or_unrelated_vision_response_returns_null() {
        assertNull(AiVisionService.parseVisionResponseJson("not json"))
        assertNull(AiVisionService.parseVisionResponseJson("""{"message":"hello"}"""))
    }

    @Test
    fun detects_gemini_and_builds_openai_endpoints_correctly() {
        assertTrue(AiVisionService.isGeminiEndpoint("https://generativelanguage.googleapis.com"))
        assertFalse(AiVisionService.isGeminiEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"))

        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=k1",
            AiVisionService.buildGeminiEndpoint("https://generativelanguage.googleapis.com/", "", "k1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiVisionService.buildOpenAiEndpoint("https://api.openai.com"),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            AiVisionService.buildOpenAiEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1/"),
        )
    }

    @Test
    fun detects_gemini_decision_model_and_builds_decisions_endpoints() {
        assertTrue(AiVisionService.isGeminiDecisionModel("gemini-decision-1"))
        assertTrue(AiVisionService.isGeminiDecisionModel("models/gemini-decision-1"))
        assertFalse(AiVisionService.isGeminiDecisionModel("gemini-2.5-flash"))

        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/decisions",
            AiVisionService.buildGeminiDecisionEndpoint("https://generativelanguage.googleapis.com/"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/decisions",
            AiVisionService.buildGeminiDecisionEndpoint("https://generativelanguage.googleapis.com/v1beta"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/decisions",
            AiVisionService.buildGeminiDecisionEndpoint("https://generativelanguage.googleapis.com/v1beta/decisions"),
        )
        assertEquals(
            "https://proxy.example.com/gemini/v1beta/decisions",
            AiVisionService.buildGeminiDecisionEndpoint("https://proxy.example.com/gemini"),
        )
    }

    @Test
    fun parses_gemini_decision_answers_for_watermark_spliced_and_clean() {
        val letterboxJson = """
            {
              "answers": {
                "has_ad_watermark": {"type": "noul", "noul": 0.94, "confidence": 0.98},
                "has_spliced_ad": {"type": "noul", "noul": 0.05, "confidence": 0.97},
                "watermark_location": {"type": "choice", "choice": "letterbox"}
              }
            }
        """.trimIndent()
        val letterboxVerdict = AiVisionService.parseGeminiDecisionResponse(letterboxJson)!!
        assertTrue(letterboxVerdict.hasAdWatermark)
        assertFalse(letterboxVerdict.hasSplicedAd)
        assertEquals("黑边含固定广告水印", letterboxVerdict.reason)

        val splicedJson = """
            {
              "answers": {
                "has_ad_watermark": {"type": "noul", "noul": 0.12},
                "has_spliced_ad": {"type": "noul", "noul": 0.88},
                "watermark_location": {"type": "choice", "choice": "none"}
              }
            }
        """.trimIndent()
        val splicedVerdict = AiVisionService.parseGeminiDecisionResponse(splicedJson)!!
        assertFalse(splicedVerdict.hasAdWatermark)
        assertTrue(splicedVerdict.hasSplicedAd)
        assertEquals("AI 识别含插播广告", splicedVerdict.reason)

        val cleanJson = """
            {
              "answers": {
                "has_ad_watermark": {"type": "noul", "noul": 0.10},
                "has_spliced_ad": {"type": "noul", "noul": 0.08},
                "watermark_location": {"type": "choice", "choice": "none"}
              }
            }
        """.trimIndent()
        val cleanVerdict = AiVisionService.parseGeminiDecisionResponse(cleanJson)!!
        assertFalse(cleanVerdict.hasAdWatermark)
        assertFalse(cleanVerdict.hasSplicedAd)
        assertEquals("正常正片画面", cleanVerdict.reason)

        assertNull(AiVisionService.parseGeminiDecisionResponse("not json"))
        assertNull(AiVisionService.parseGeminiDecisionResponse("""{"answers":{}}"""))
    }

    @Test
    fun parses_single_ad_decision_and_vision_json_responses() {
        val adDecision = """
            {"answers":{"is_midroll_ad":{"type":"noul","noul":0.91,"confidence":0.96}}}
        """.trimIndent()
        val normalDecision = """
            {"answers":{"is_midroll_ad":{"type":"noul","noul":0.18,"confidence":0.95}}}
        """.trimIndent()
        assertEquals(true, AiVisionService.parseSingleAdDecisionResponse(adDecision))
        assertEquals(false, AiVisionService.parseSingleAdDecisionResponse(normalDecision))
        assertNull(AiVisionService.parseSingleAdDecisionResponse("""{"answers":{}}"""))
        assertNull(AiVisionService.parseSingleAdDecisionResponse("bad json"))

        val fencedTrue = """
            ```json
            {"is_ad": true, "reason": "博彩二维码推广"}
            ```
        """.trimIndent()
        assertEquals(true, AiVisionService.parseSingleAdVisionResponseJson(fencedTrue))
        assertEquals(
            false,
            AiVisionService.parseSingleAdVisionResponseJson("""{"is_ad": false, "reason": "正片剧情"}"""),
        )
        assertNull(AiVisionService.parseSingleAdVisionResponseJson("""{"reason": "no key"}"""))
    }

    @Test
    fun extracts_and_clips_error_hints_cleanly() {
        assertEquals("", AiVisionService.extractErrorHint(""))
        assertEquals("", AiVisionService.extractErrorHint("not json"))
        assertEquals(
            "：API key not valid",
            AiVisionService.extractErrorHint("""{"error":{"code":400,"message":"API key   not\nvalid"}}"""),
        )
        val longMsg = "x".repeat(60)
        val hint = AiVisionService.extractErrorHint("""[{"error":{"message":"$longMsg"}}]""")
        assertTrue(hint.startsWith("："))
        assertTrue(hint.endsWith("…"))
        assertEquals(50, hint.length) // "：" + 48 + "…"
    }
}
