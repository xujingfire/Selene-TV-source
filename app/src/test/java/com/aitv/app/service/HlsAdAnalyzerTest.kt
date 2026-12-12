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

    @Test
    fun extracts_best_bandwidth_variant_and_detects_external_media_tracks() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            360p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720
            720p/index.m3u8
        """.trimIndent()
        assertEquals(
            "https://cdn.example.com/vod/1080p/index.m3u8",
            HlsAdAnalyzer.extractBestVariantUrl(master, "https://cdn.example.com/vod/master.m3u8"),
        )
        assertFalse(HlsAdAnalyzer.hasExternalMediaTracks(master))

        val separatedAudioMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Chinese",URI="audio/cn.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,AUDIO="aac"
            video/1080p.m3u8
        """.trimIndent()
        assertTrue(HlsAdAnalyzer.hasExternalMediaTracks(separatedAudioMaster))
    }

    @Test
    fun strips_midroll_ad_segments_with_exact_discontinuity_and_absolute_urls() {
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n")
        for (i in 0 until 10) {
            sb.append("#EXTINF:10.0,\nseg_$i.ts\n")
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        sb.append("#EXTINF:7.5,\nhttps://ad-cdn.other.com/ad_0.ts\n")
        sb.append("#EXTINF:7.5,\nhttps://ad-cdn.other.com/ad_1.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 10 until 20) {
            sb.append("#EXTINF:10.0,\nseg_$i.ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        val baseUrl = "https://video.example.com/hls/index.m3u8"
        val report = HlsAdAnalyzer.analyze(sb.toString(), baseUrl)
        assertEquals(1, report.suspectedAdRanges.size)
        val range = report.suspectedAdRanges[0]
        assertEquals(10, range.startSegmentIndex)
        assertEquals(11, range.endSegmentIndex)

        val stripped = HlsAdAnalyzer.stripSegments(
            m3u8Content = sb.toString(),
            baseUrl = baseUrl,
            removeIndices = (range.startSegmentIndex..range.endSegmentIndex).toSet(),
        )
        assertEquals(2, stripped.removedSegmentCount)
        assertEquals(1, stripped.removedRangeCount)
        assertEquals(15_000L, stripped.removedDurationMs)
        assertFalse(stripped.playlist.contains("ad-cdn.other.com"))
        assertTrue(stripped.playlist.contains("https://video.example.com/hls/seg_9.ts"))
        assertTrue(stripped.playlist.contains("https://video.example.com/hls/seg_10.ts"))
        assertTrue(stripped.playlist.contains("#EXT-X-DISCONTINUITY"))
        assertTrue(stripped.playlist.trimEnd().endsWith("#EXT-X-ENDLIST"))

        // 剔除后的播放列表不再被检出任何广告
        val afterReport = HlsAdAnalyzer.analyze(stripped.playlist, baseUrl)
        assertFalse(afterReport.hasAd)
        assertEquals(20, afterReport.totalSegments)
    }

    @Test
    fun strips_encrypted_m3u8_and_preserves_implicit_aes128_sequence_ivs() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA-SEQUENCE:100
            #EXT-X-KEY:METHOD=AES-128,URI="main.key"
            #EXTINF:10.0,
            seg_0.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:10.0,
            https://ad.example.com/ad.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="main.key"
            #EXTINF:10.0,
            seg_2.ts
            #EXTINF:10.0,
            seg_3.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val stripped = HlsAdAnalyzer.stripSegments(
            m3u8Content = m3u8,
            baseUrl = "https://cdn.example.com/hls/index.m3u8",
            removeIndices = setOf(1),
        )
        assertEquals(1, stripped.removedSegmentCount)
        // 原 index=2 (sequence=102 = 0x66) 和 index=3 (sequence=103 = 0x67) 必须带上显式 IV 防序列号错位
        assertTrue(
            stripped.playlist.contains(
                """#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/hls/main.key",IV=0x00000000000000000000000000000066""",
            ),
        )
        assertTrue(
            stripped.playlist.contains(
                """#EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/hls/main.key",IV=0x00000000000000000000000000000067""",
            ),
        )
        assertFalse(stripped.playlist.contains("ad.example.com"))
    }

    @Test
    fun strip_bails_out_safely_on_relative_byterange_or_sample_aes() {
        val byterangeM3u8 = """
            #EXTM3U
            #EXTINF:5.0,
            #EXT-X-BYTERANGE:1000@0
            file.ts
            #EXTINF:5.0,
            #EXT-X-BYTERANGE:1000
            file.ts
        """.trimIndent()
        val r1 = HlsAdAnalyzer.stripSegments(byterangeM3u8, "https://cdn.example.com/a.m3u8", setOf(0))
        assertEquals(0, r1.removedSegmentCount)
        assertEquals(byterangeM3u8, r1.playlist)

        val drmM3u8 = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key"
            #EXTINF:5.0,
            seg_0.ts
            #EXTINF:5.0,
            seg_1.ts
        """.trimIndent()
        val r2 = HlsAdAnalyzer.stripSegments(drmM3u8, "https://cdn.example.com/a.m3u8", setOf(0))
        assertEquals(0, r2.removedSegmentCount)
        assertEquals(drmM3u8, r2.playlist)
    }

    @Test
    fun ignores_discontinuity_sequence_tag_and_parses_extinf_with_colon_title() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-DISCONTINUITY-SEQUENCE:0
            #EXTINF:5.0,chapter:intro
            seg_0.ts
            #EXTINF:5.0,chapter:main
            seg_1.ts
        """.trimIndent()
        val report = HlsAdAnalyzer.analyze(m3u8, "https://cdn.example.com/index.m3u8")
        assertEquals(0, report.discontinuityCount)
        assertEquals(10.0, report.totalDurationSec, 0.01)
    }
}
