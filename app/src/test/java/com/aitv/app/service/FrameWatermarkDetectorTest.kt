package com.aitv.app.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameWatermarkDetectorTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makeCinemaFrame(
        w: Int = 160,
        h: Int = 90,
        centerR: Int,
        centerG: Int,
        centerB: Int,
    ): IntArray {
        val pixels = IntArray(w * h)
        val topBar = (h * 0.14f).toInt()
        val bottomBar = (h * 0.86f).toInt()
        for (y in 0 until h) {
            val isBar = y < topBar || y >= bottomBar
            for (x in 0 until w) {
                pixels[y * w + x] = if (isBar) argb(5, 5, 5) else argb(centerR, centerG, centerB)
            }
        }
        return pixels
    }

    private fun drawTextPattern(pixels: IntArray, w: Int, xStart: Int, xEnd: Int, yStart: Int, yEnd: Int) {
        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                // 模拟密集文字笔画跳变（明暗交替条纹）
                if ((x % 3 != 0) && (y % 2 == 0 || x % 2 == 0)) {
                    pixels[y * w + x] = argb(240, 220, 60)
                }
            }
        }
    }

    @Test
    fun static_letterbox_text_across_two_frames_is_detected() {
        val w = 160
        val h = 90
        val a = makeCinemaFrame(w, h, centerR = 40, centerG = 80, centerB = 120)
        val b = makeCinemaFrame(w, h, centerR = 140, centerG = 60, centerB = 50)

        // 上黑边同一坐标写入固定广告文字
        drawTextPattern(a, w, xStart = 30, xEnd = 130, yStart = 3, yEnd = 10)
        drawTextPattern(b, w, xStart = 30, xEnd = 130, yStart = 3, yEnd = 10)

        val result = FrameWatermarkDetector.detectStaticWatermark(
            FramePixels(w, h, a),
            FramePixels(w, h, b),
        )
        assertTrue(result.hasStaticWatermark)
        assertTrue(result.regions.any { it.inLetterbox })
    }

    @Test
    fun changing_subtitles_in_letterbox_do_not_trigger_false_positive() {
        val w = 160
        val h = 90
        val a = makeCinemaFrame(w, h, centerR = 40, centerG = 80, centerB = 120)
        val b = makeCinemaFrame(w, h, centerR = 140, centerG = 60, centerB = 50)

        // 帧 A 与帧 B 底部字幕位于完全不同的水平位置（正常动态对白字幕）
        drawTextPattern(a, w, xStart = 20, xEnd = 65, yStart = 80, yEnd = 87)
        drawTextPattern(b, w, xStart = 85, xEnd = 145, yStart = 80, yEnd = 87)

        val result = FrameWatermarkDetector.detectStaticWatermark(
            FramePixels(w, h, a),
            FramePixels(w, h, b),
        )
        assertFalse(result.hasStaticWatermark)
    }

    @Test
    fun static_corner_watermark_is_detected_when_scene_moves() {
        val w = 160
        val h = 90
        val a = IntArray(w * h) { argb(40, 70, 110) }
        val b = IntArray(w * h) { argb(130, 90, 60) }

        // 右上角写入固定高对比度台标/水印
        drawTextPattern(a, w, xStart = 120, xEnd = 155, yStart = 2, yEnd = 10)
        drawTextPattern(b, w, xStart = 120, xEnd = 155, yStart = 2, yEnd = 10)

        val result = FrameWatermarkDetector.detectStaticWatermark(
            FramePixels(w, h, a),
            FramePixels(w, h, b),
        )
        assertTrue(result.hasStaticWatermark)
        assertTrue(result.regions.any { !it.inLetterbox })
    }

    @Test
    fun trimToMpegTsSync_strips_disguised_header_and_keeps_valid_or_non_ts() {
        val tsPayload = ByteArray(188 * 3)
        tsPayload[0] = 0x47
        tsPayload[188] = 0x47
        tsPayload[376] = 0x47

        // 正常 0x47 开头直接原样返回
        assertArrayEquals(tsPayload, FrameWatermarkDetector.trimToMpegTsSync(tsPayload))

        // 模拟前面拼了 PNG/JPG 伪装头
        val disguised = ByteArray(64 + tsPayload.size) { 0x55 }
        disguised[0] = 0x89.toByte() // PNG magic
        System.arraycopy(tsPayload, 0, disguised, 64, tsPayload.size)
        val trimmed = FrameWatermarkDetector.trimToMpegTsSync(disguised)
        assertEquals(tsPayload.size, trimmed.size)
        assertEquals(0x47.toByte(), trimmed[0])

        // 非 TS 数据原样保留
        val randomBytes = ByteArray(512) { 0x12 }
        assertArrayEquals(randomBytes, FrameWatermarkDetector.trimToMpegTsSync(randomBytes))
    }
}
