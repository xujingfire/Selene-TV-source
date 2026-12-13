package com.aitv.app.service

import com.aitv.app.model.SearchResource
import com.aitv.app.model.SearchResult
import com.aitv.app.screen.player.PlayProgress
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.URLEncoder

class EpisodeUrlTest {
    private val page = "https://www.modujiexi66.com/?url="
    private val media = "https://play.modujx17.com/example/movie/index.m3u8"
    private val signed = "$media?token=a%2Bb%2Fc+z%3D&expires=123"

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    @Test fun resolves_known_player_page_and_preserves_signed_queries() {
        assertEquals(media, resolveEpisodeUrl(page + media))
        assertEquals(media, resolveEpisodeUrl("https://modujiexi66.com/?url=$media"))
        val oneParam = signed.substringBefore('&')
        assertEquals(oneParam, resolveEpisodeUrl(page + oneParam))
        assertEquals(signed, resolveEpisodeUrl(page + encode(signed)))
        assertEquals(signed, resolveEpisodeUrl(signed))
    }

    @Test fun leaves_other_pages_and_ambiguous_or_malformed_urls_untouched() {
        val unsupported = listOf(
            "https://proxy.test/?url=$media",
            "https://www.modujiexi66.com.evil.test/?url=$media",
            "https://user@www.modujiexi66.com/?url=$media",
            "https://www.modujiexi66.com:8443/?url=$media",
            "http://www.modujiexi66.com/?url=$media",
            "https://www.modujiexi66.com/other?url=$media",
            "https://www.modujiexi66.com/?extra=a&url=$media",
            page + signed,
            page + media + "&url=" + media,
            page + media + "#offset",
            page + encode(media + "#offset"),
            page + encode(encode(media)),
            page + "https://play.modujx17.com.evil.test/index.m3u8",
            page + "https://play.modujx17.com@evil.test/index.m3u8",
            page + "https://user@play.modujx17.com/index.m3u8",
            page + "https://play.modujx17.com:8080/index.m3u8",
            page + "http://play.modujx17.com/index.m3u8",
            page + "https://play.modujx17.com/?link=file.m3u8",
            page + "https://play.modujx17.com/track.ts",
            page + "%zz",
            page,
        )
        unsupported.forEach { assertEquals(it, it, resolveEpisodeUrl(it)) }
    }

    @Test fun subscription_keeps_episode_titles_and_reads_signed_playlists() {
        val item = buildJsonObject {
            put("vod_id", "1")
            put("vod_name", "示例")
            put("vod_play_url", "第1集\$${page}${media}#第2集\$${page}${encode(signed)}#附录\$https://example.test/page")
        }
        val result = DownstreamService.parseSearchResultItem(item, SearchResource("a", "示例", "https://example.test"))
        assertEquals(listOf(media, signed), result?.episodes)
        assertEquals(listOf("第1集", "第2集"), result?.episodesTitles)
    }

    @Test fun cached_page_is_resolved_before_playback_proxy_and_speed_test() {
        val raw = page + encode(signed)
        val proxy = "https://proxy.test/?url="
        assertEquals(signed, PlayProgress.buildPlayUrl(raw, ""))
        assertEquals(proxy + encode(signed), PlayProgress.buildPlayUrl(raw, proxy))
        assertEquals(signed, SpeedTestService.testUrl(SearchResult(episodes = listOf("first", raw))))
        assertEquals(media, SpeedTestService.testUrl(SearchResult(episodes = listOf(page + media))))
        assertNull(SpeedTestService.testUrl(SearchResult()))
    }
}
