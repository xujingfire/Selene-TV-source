package org.moontechlab.selenetv.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.moontechlab.selenetv.model.LiveSource
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SubscriptionItem
import java.math.BigInteger

class SubscriptionServiceTest {
    @Test fun parses_api_site_and_lives() {
        val payload = """
            {
              "api_site": {
                "dyttzy": {"key":"dyttzy","name":"电影天堂","api":"https://a.example/api","detail":"https://a.example/detail","from":"custom"},
                "heimuer": {"name":"黑木耳","api":"https://b.example/api"}
              },
              "lives": {
                "iptv1": {"key":"iptv1","name":"IPTV1","url":"https://l.example/iptv1.m3u","ua":"ua1","epg":"https://epg.example","from":"custom"}
              }
            }
        """.trimIndent()
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(2, parsed.searchResources.size)
        assertEquals(1, parsed.liveSources.size)
        // 缺 "key" 时用 map entry key 兜底
        val heimuer = parsed.searchResources.first { it.name == "黑木耳" }
        assertEquals("heimuer", heimuer.key)
    }

    @Test fun lone_api_site_is_accepted() {
        val payload = """{"api_site":{"a":{"name":"A","api":"https://x"}}}"""
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(1, parsed.searchResources.size)
        assertEquals(0, parsed.liveSources.size)
    }

    @Test fun lone_lives_is_accepted() {
        val payload = """{"lives":{"l":{"name":"L","url":"https://x"}}}"""
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(0, parsed.searchResources.size)
        assertEquals(1, parsed.liveSources.size)
    }

    @Test fun empty_payload_throws() {
        try {
            SubscriptionService.parseSubscriptionJson("""{"api_site":{},"lives":{}}""")
            fail("应当抛 SubscriptionException")
        } catch (e: SubscriptionService.SubscriptionException) {
            assertEquals("订阅内容无可用源", e.message)
        }
    }

    @Test fun malformed_json_throws() {
        try {
            SubscriptionService.parseSubscriptionJson("not json")
            fail("应当抛 SubscriptionException")
        } catch (_: SubscriptionService.SubscriptionException) {}
    }

    @Test fun api_site_as_array_is_skipped_not_thrown() {
        // api_site 不是对象（这里是数组）：整段降级为空，不抛 IllegalArgumentException
        val payload = """{"api_site":["a","b"],"lives":{"l":{"name":"L","url":"https://x"}}}"""
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(0, parsed.searchResources.size)
        assertEquals(1, parsed.liveSources.size)
    }

    @Test fun bad_entry_in_api_site_is_skipped() {
        // 一个条目的 name 字段被填成嵌套对象：该条目被跳过，其它正常解析
        val payload = """
            {
              "api_site": {
                "good": {"name":"G","api":"https://g"},
                "bad":  {"name":{"lang":"zh"},"api":"https://b"}
              }
            }
        """.trimIndent()
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(1, parsed.searchResources.size)
        assertEquals("G", parsed.searchResources.first().name)
    }

    @Test fun lives_as_string_is_skipped_not_thrown() {
        val payload = """{"api_site":{"a":{"name":"A","api":"https://x"}},"lives":"flat_string"}"""
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(1, parsed.searchResources.size)
        assertEquals(0, parsed.liveSources.size)
    }

    @Test fun decodeAndParseSubscription_supports_plain_json_with_bom_and_whitespace() {
        val payload = "\uFEFF  \n\t{\"api_site\":{\"s1\":{\"name\":\"源1\",\"api\":\"https://s1.example/api\"}}}\n  "
        val parsed = SubscriptionService.decodeAndParseSubscription(payload)
        assertEquals(1, parsed.searchResources.size)
        assertEquals("s1", parsed.searchResources.first().key)
    }

    @Test fun decodeAndParseSubscription_supports_multiline_base58() {
        val json = """{"api_site":{"b1":{"name":"Base58源","api":"https://b1.example/api"}}}"""
        val encoded = encodeBase58(json.toByteArray(Charsets.UTF_8))
        val multiline = encoded.chunked(16).joinToString("\n")
        val parsed = SubscriptionService.decodeAndParseSubscription(multiline)
        assertEquals(1, parsed.searchResources.size)
        assertEquals("Base58源", parsed.searchResources.first().name)
    }

    @Test fun decodeAndParseSubscription_rejects_empty_and_invalid_body() {
        try {
            SubscriptionService.decodeAndParseSubscription("   \n ")
            fail("空内容应当抛 SubscriptionException")
        } catch (e: SubscriptionService.SubscriptionException) {
            assertEquals("订阅内容为空", e.message)
        }

        try {
            SubscriptionService.decodeAndParseSubscription("not_valid_0OIl")
            fail("非法内容应当抛 SubscriptionException")
        } catch (_: SubscriptionService.SubscriptionException) {}
    }

    @Test fun parseSubscriptionJson_filters_disabled_and_blank_urls_and_supports_object_array() {
        val payload = """
            {
              "api_site": [
                {"key":"ok","name":"可用","api":"https://ok.example/api"},
                {"key":"off","name":"停用","api":"https://off.example/api","disabled":true},
                {"key":"empty","name":"空地址","api":"   "}
              ],
              "lives": {
                "l_ok": {"name":"直播1","url":"https://live.example/1.m3u"},
                "l_off": {"name":"停用直播","url":"https://live.example/2.m3u","disabled":true},
                "l_empty": {"name":"空直播","url":""}
              }
            }
        """.trimIndent()
        val parsed = SubscriptionService.parseSubscriptionJson(payload)
        assertEquals(1, parsed.searchResources.size)
        assertEquals("ok", parsed.searchResources.first().key)
        assertEquals(1, parsed.liveSources.size)
        assertEquals("l_ok", parsed.liveSources.first().key)
    }

    @Test fun resolveRedirectUrl_handles_relative_cross_scheme_and_rejects_unsafe() {
        assertEquals(
            "https://example.com/sub/v2.json",
            SubscriptionService.resolveRedirectUrl("https://example.com/sub/v1.json", "v2.json")
        )
        assertEquals(
            "https://example.com/sub/v2.json",
            SubscriptionService.resolveRedirectUrl("http://example.com/sub/v1.json", "https://example.com/sub/v2.json")
        )
        assertEquals(
            "http://example.com/sub/v2.json",
            SubscriptionService.resolveRedirectUrl("https://example.com/sub/v1.json", "http://example.com/sub/v2.json")
        )
        assertNull(SubscriptionService.resolveRedirectUrl("https://example.com/sub", "ftp://example.com/a"))
        assertNull(SubscriptionService.resolveRedirectUrl("https://example.com/sub", "file:///etc/passwd"))
        assertNull(SubscriptionService.resolveRedirectUrl("https://example.com/sub", "   "))
    }

    @Test fun mergeEnabledSources_skips_disabled_and_deduplicates_with_first_priority() {
        val sub1 = SubscriptionItem(
            id = "1",
            name = "主订阅",
            url = "https://a.example/sub.json",
            enabled = true,
            searchResources = listOf(
                SearchResource(key = "k1", name = "一号源-主", api = "https://api1.example"),
                SearchResource(key = "k2", name = "二号源-主", api = "https://api2.example"),
            ),
            liveSources = listOf(
                LiveSource(key = "l1", name = "直播一", url = "https://live1.example/a.m3u"),
            ),
        )
        val subDisabled = SubscriptionItem(
            id = "2",
            name = "停用订阅",
            url = "https://disabled.example/sub.json",
            enabled = false,
            searchResources = listOf(
                SearchResource(key = "k_disabled", name = "不应出现", api = "https://disabled.example"),
            ),
            liveSources = listOf(
                LiveSource(key = "l_disabled", name = "停用直播", url = "https://disabled.example/l.m3u"),
            ),
        )
        val sub2 = SubscriptionItem(
            id = "3",
            name = "备用订阅",
            url = "https://b.example/sub.json",
            enabled = true,
            searchResources = listOf(
                SearchResource(key = "k1", name = "一号源-备(同key应跳过)", api = "https://other.example"),
                SearchResource(key = "k_dup_api", name = "同api应跳过", api = "https://api2.example"),
                SearchResource(key = "k3", name = "三号源-备", api = "https://api3.example"),
            ),
            liveSources = listOf(
                LiveSource(key = "l1", name = "同key直播应跳过", url = "https://other.example/l.m3u"),
                LiveSource(key = "l2", name = "直播二", url = "https://live2.example/b.m3u"),
            ),
        )

        val merged = SubscriptionService.mergeEnabledSources(listOf(sub1, subDisabled, sub2))
        assertEquals(listOf("k1", "k2", "k3"), merged.searchResources.map { it.key })
        assertEquals("一号源-主", merged.searchResources.first().name)
        assertEquals(listOf("l1", "l2"), merged.liveSources.map { it.key })
    }

    @Test fun deriveSubscriptionName_formats_host_and_filename_with_fallback() {
        assertEquals(
            "example.com/config.json",
            SubscriptionService.deriveSubscriptionName("https://example.com/sub/config.json")
        )
        assertEquals(
            "raw.githubusercontent.com/tv.json",
            SubscriptionService.deriveSubscriptionName("https://raw.githubusercontent.com/user/repo/main/tv.json")
        )
        assertEquals(
            "example.com",
            SubscriptionService.deriveSubscriptionName("https://example.com/sub")
        )
        assertEquals(
            "not a valid url",
            SubscriptionService.deriveSubscriptionName("not a valid url")
        )
    }

    private fun encodeBase58(input: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var num = BigInteger(1, input)
        val sb = StringBuilder()
        val base = BigInteger.valueOf(58)
        while (num > BigInteger.ZERO) {
            val divRem = num.divideAndRemainder(base)
            sb.append(alphabet[divRem[1].toInt()])
            num = divRem[0]
        }
        for (b in input) {
            if (b.toInt() == 0) sb.append('1') else break
        }
        return sb.reverse().toString()
    }
}
