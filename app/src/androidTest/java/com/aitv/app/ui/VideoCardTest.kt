package com.aitv.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.aitv.app.model.SourcePurity
import com.aitv.app.model.SourceSpeed
import com.aitv.app.model.SpeedTestState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VideoCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun speedResultsStayBelowSelectionAndEpisodeOnBothCardSizes() {
        val style = mutableStateOf(VideoCardStyle.MEDIUM)
        val speed = mutableStateOf(SourceSpeed(SpeedTestState.TESTING))
        compose.setContent {
            TextMeasureProvider {
                VideoCard(
                    videoInfo = createSampleVideoInfo(title = "很长的播放源名称用于检查窄卡片"),
                    from = VideoCardSource.SOURCE,
                    onClick = {},
                    isSelected = true,
                    style = style.value,
                    speed = speed.value,
                )
            }
        }
        fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val check = compose.onNodeWithContentDescription("Selected", useUnmergedTree = true)
        check.assertIsDisplayed()
        bounds("测速中")
        for (size in VideoCardStyle.entries) {
            for ((purity, label) in listOf(
                SourcePurity.HAS_AD to "含广告",
                SourcePurity.SUSPECTED_AD to "疑似广告",
                SourcePurity.CLEAN to "纯净",
            )) {
                compose.runOnIdle {
                    style.value = size
                    speed.value = SourceSpeed(SpeedTestState.DONE, quality = "1080p", purity = purity)
                }
                val badge = bounds(label)
                val selected = check.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(selected.bottom < badge.top)
                assertTrue(bounds("1/12").bottom < badge.top)
                assertTrue(badge.bottom <= bounds("1080p").top)
            }
        }
    }
}
