package com.aitv.app.service

import com.aitv.app.model.WatermarkFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkGuardServiceTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makeBlackTextCardPixels(
        w: Int = 160,
        h: Int = 90,
        xStart: Int = 44,
        xEnd: Int = 122,
        yStart: Int = 16,
        yEnd: Int = 27,
    ): IntArray {
        val pixels = IntArray(w * h) { argb(4, 4, 4) }
        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                if ((x % 3 != 0) && (y % 2 == 0 || x % 2 == 0)) {
                    pixels[y * w + x] = argb(235, 210, 60)
                }
            }
        }
        return pixels
    }

    @Test
    fun detects_black_text_card_and_rejects_normal_or_pure_black_frames() {
        val w = 160
        val h = 90
        val card = makeBlackTextCardPixels(w, h)
        val cand = WatermarkGuardService.detectBlackTextCard(FramePixels(w, h, card))
        assertNotNull(cand)
        assertTrue(cand!!.textBox.left in 0.20f..0.32f)
        assertTrue(cand.textBox.right in 0.72f..0.84f)
        assertTrue(cand.textBox.top < 0.22f)
        assertTrue(cand.textBox.bottom in 0.25f..0.38f)

        // 正常明亮电影画面：暗背景占比不够 -> 返回 null
        val brightScene = IntArray(w * h) { argb(95, 110, 125) }
        assertNull(WatermarkGuardService.detectBlackTextCard(FramePixels(w, h, brightScene)))

        // 纯黑转场画面：亮像素与跳变不够 -> 返回 null
        val pureBlack = IntArray(w * h) { argb(2, 2, 2) }
        assertNull(WatermarkGuardService.detectBlackTextCard(FramePixels(w, h, pureBlack)))
    }

    @Test
    fun matches_similar_fingerprint_and_rejects_unrelated_or_shifted_positions() {
        val cand = WatermarkGuardService.detectBlackTextCard(
            FramePixels(160, 90, makeBlackTextCardPixels()),
        )!!

        // 微扰 2 bit + 坐标接近 -> 命中
        val slightlyNoisyHash = cand.fingerprintHash xor 0b1010L
        val validFp = WatermarkFingerprint(
            hash = slightlyNoisyHash,
            left = cand.textBox.left,
            top = cand.textBox.top + 0.02f,
            right = cand.textBox.right,
            bottom = cand.textBox.bottom + 0.02f,
            sampleText = "开元棋牌赞助",
            source = "ocr",
        )
        // 无关哈希（反转全部 64 bit）
        val unrelatedFp = validFp.copy(hash = cand.fingerprintHash.inv())
        // 纵坐标偏移过大（> 0.15）
        val farPosFp = validFp.copy(top = 0.70f, bottom = 0.82f)

        assertEquals(2, WatermarkGuardService.hammingDistance(cand.fingerprintHash, slightlyNoisyHash))
        assertEquals(validFp, WatermarkGuardService.matchFingerprint(cand, listOf(unrelatedFp, farPosFp, validFp)))
        assertNull(WatermarkGuardService.matchFingerprint(cand, listOf(unrelatedFp, farPosFp)))
    }

    @Test
    fun identifies_ad_text_and_ignores_normal_movie_credits() {
        val sampleFromUser = "本片由：【开元棋牌 717645.com】赞助播出\n主营：美女视讯 棋牌 电子 捕鱼 注册送888"
        assertNotNull(WatermarkGuardService.isAdText(sampleFromUser))
        assertNotNull(WatermarkGuardService.isAdText("最新防失联地址 abc889.vip 点击访问"))
        assertNotNull(WatermarkGuardService.isAdText("加微信: vip99887 领试玩金"))
        assertNotNull(WatermarkGuardService.isAdText("本片由某神秘组织推广", customKeywords = listOf("神秘组织")))

        // 正常电影片头演职员表 / 片名绝不误杀
        assertNull(WatermarkGuardService.isAdText("导演 张艺谋\n领衔主演 沈腾 易烊千玺"))
        assertNull(WatermarkGuardService.isAdText("Directed by Christopher Nolan\nStarring Cillian Murphy"))
        assertNull(WatermarkGuardService.isAdText("中国电影股份有限公司 出品"))
        assertNull(WatermarkGuardService.isAdText(""))
    }

    @Test
    fun maps_normalized_text_box_to_screen_rect_for_fullscreen_and_letterboxed_surfaces() {
        val box = NormalizedRect(0.25f, 0.20f, 0.75f, 0.40f)

        // 全屏 16:9 TextureView
        val full = WatermarkGuardService.mapToScreenRect(box, 0f, 0f, 1f, 1f)
        assertEquals(0.25f, full.left, 0.0001f)
        assertEquals(0.20f, full.top, 0.0001f)
        assertEquals(0.75f, full.right, 0.0001f)
        assertEquals(0.40f, full.bottom, 0.0001f)

        // 2.35:1 电影居中显示（上下各留 12.5% 黑边，TextureView 高占 0.75）
        val letterbox = WatermarkGuardService.mapToScreenRect(box, 0f, 0.125f, 1f, 0.75f)
        assertEquals(0.25f, letterbox.left, 0.0001f)
        assertEquals(0.275f, letterbox.top, 0.0001f) // 0.125 + 0.20 * 0.75
        assertEquals(0.75f, letterbox.right, 0.0001f)
        assertEquals(0.425f, letterbox.bottom, 0.0001f) // 0.125 + 0.40 * 0.75
    }
}
