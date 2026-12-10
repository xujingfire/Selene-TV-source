package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsAdAnalyzerTest {

    @Test
    fun clean_m3u8_reports_no_ad() {
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        for (i in 1..20) {
            sb.append("#EXTINF:10.0,\n")
            sb.append("https://cdn.example.com/movie/seg_$i.ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        val report = HlsAdAnalyzer.analyze(sb.toString(), "https://cdn.example.com/movie/index.m3u8")
        assertFalse(report.hasAd)
        assertEquals(0, report.adSegmentCount)
        assertTrue(report.suspectedAdRanges.isEmpty())
    }

    @Test
    fun sandwiched_discontinuity_block_is_detected_as_midroll_ad() {
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..10) {
            sb.append("#EXTINF:10.0,\nseg_$i.ts\n")
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        sb.append("#EXTINF:7.5,\nhttps://ad-cdn.other.com/clip/ad_1.ts\n")
        sb.append("#EXTINF:7.5,\nhttps://ad-cdn.other.com/clip/ad_2.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 11..25) {
            sb.append("#EXTINF:10.0,\nseg_$i.ts\n")
        }

        val report = HlsAdAnalyzer.analyze(sb.toString(), "https://video.example.com/hls/index.m3u8")
        assertTrue(report.hasAd)
        assertEquals(2, report.adSegmentCount)
        assertEquals(1, report.suspectedAdRanges.size)
        assertEquals(100_000L, report.suspectedAdRanges[0].startMs)
        assertEquals(115_000L, report.suspectedAdRanges[0].endMs)
    }

    @Test
    fun foreign_host_spike_without_discontinuity_is_detected() {
        val sb = StringBuilder("#EXTM3U\n")
        for (i in 1..15) {
            sb.append("#EXTINF:10.0,\nhttps://main.example.com/v1/part_$i.ts\n")
        }
        // 无 DISCONTINUITY 标签的伪装插播（仅切域名 12s）
        sb.append("#EXTINF:6.0,\nhttps://promo.unknown.net/x/1.ts\n")
        sb.append("#EXTINF:6.0,\nhttps://promo.unknown.net/x/2.ts\n")
        for (i in 16..30) {
            sb.append("#EXTINF:10.0,\nhttps://main.example.com/v1/part_$i.ts\n")
        }

        val report = HlsAdAnalyzer.analyze(sb.toString(), "https://main.example.com/v1/index.m3u8")
        assertTrue(report.hasAd)
        assertEquals(2, report.adSegmentCount)
        assertEquals(12.0, report.adDurationSec, 0.01)
    }

    @Test
    fun short_trailer_is_not_false_positive() {
        val m3u8 = """
            #EXTM3U
            #EXTINF:10.0,
            seg_1.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:5.0,
            seg_2.ts
            #EXTINF:15.0,
            seg_3.ts
        """.trimIndent()

        val report = HlsAdAnalyzer.analyze(m3u8, "https://video.example.com/trailer.m3u8")
        assertFalse(report.hasAd)
    }

    @Test
    fun extracts_first_variant_url_from_master_playlist() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080
            1080p/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://cdn.example.com/vod/1080p/index.m3u8",
            HlsAdAnalyzer.extractFirstVariantUrl(master, "https://cdn.example.com/vod/master.m3u8"),
        )
    }

    @Test
    fun parses_timeline_segments_tracks_key_changes_and_finds_segments() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-KEY:METHOD=AES-128,URI="main.key"
            #EXTINF:10.0,
            seg_0.ts
            #EXTINF:10.0,
            seg_1.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:15.0,
            https://ad.example.com/midroll.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="main.key",IV=0x000000000000000000000000000000AA
            #EXTINF:100.0,
            seg_2.ts
        """.trimIndent()

        val segs = HlsAdAnalyzer.parseTimelineSegments(m3u8, "https://cdn.example.com/hls/index.m3u8")
        assertEquals(4, segs.size)
        assertEquals(100L, segs[0].sequence)
        assertEquals(HlsDecryptor.Method.AES_128, segs[0].keyMethod)
        assertEquals("https://cdn.example.com/hls/main.key", segs[0].keyUri)
        assertEquals(0L, segs[0].startMs)
        assertEquals(10_000L, segs[0].endMs)

        assertEquals(102L, segs[2].sequence)
        assertEquals(HlsDecryptor.Method.NONE, segs[2].keyMethod)
        assertEquals("https://ad.example.com/midroll.ts", segs[2].url)

        assertEquals(HlsDecryptor.Method.AES_128, segs[3].keyMethod)
        assertEquals("0x000000000000000000000000000000AA", segs[3].ivHex)

        assertEquals(segs[0], HlsAdAnalyzer.findSegmentAt(segs, -100L))
        assertEquals(segs[2], HlsAdAnalyzer.findSegmentAt(segs, 25_000L))
        assertEquals(segs[3], HlsAdAnalyzer.findSegmentAt(segs, 500_000L))

        // 总时长 135s >= 120s -> 取 (20_000, 90_000)
        assertEquals(20_000L to 90_000L, HlsAdAnalyzer.pickSampleTwoTimestamps(segs))
    }
}
