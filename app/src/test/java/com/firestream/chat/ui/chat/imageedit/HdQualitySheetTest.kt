package com.firestream.chat.ui.chat.imageedit

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.util.SizeEstimate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The size label and 3-tier quality selection in [HdQualitySheet].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class HdQualitySheetTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `bytes render as decimal KB below a megabyte`() {
        assertEquals("340 KB", formatBytes(340_000))
        assertEquals("999 KB", formatBytes(999_400))
    }

    @Test
    fun `a megabyte and above renders with one decimal place`() {
        assertEquals("1.0 MB", formatBytes(1_000_000))
        assertEquals("3.9 MB", formatBytes(3_900_000))
    }

    @Test
    fun `a sub-KB result still reads as 1 KB rather than 0`() {
        assertEquals("1 KB", formatBytes(800))
        assertEquals("1 KB", formatBytes(1))
    }

    @Test
    fun `a size we could not estimate renders as nothing at all`() {
        assertEquals("", formatBytes(0))
        assertEquals("", formatBytes(-1))
    }

    @Test
    fun `sheet renders all three quality tiers with estimates and invokes onSelect`() {
        var selected: ImageQuality? = null
        composeTestRule.setContent {
            MaterialTheme {
                HdQualitySheet(
                    selectedQuality = ImageQuality.STANDARD,
                    estimate = { quality ->
                        when (quality) {
                            ImageQuality.STANDARD -> SizeEstimate(1600, 1200, 320_000)
                            ImageQuality.HIGH -> SizeEstimate(4000, 3000, 1_800_000)
                            ImageQuality.ORIGINAL -> SizeEstimate(4000, 3000, 2_400_000)
                        }
                    },
                    onSelect = { selected = it },
                    onDismiss = {},
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Standard").assertIsDisplayed()
        composeTestRule.onNodeWithText("1600 × 1200 · about 320 KB").assertIsDisplayed()
        composeTestRule.onNodeWithText("High").assertIsDisplayed()
        composeTestRule.onNodeWithText("4000 × 3000 · about 1.8 MB").assertIsDisplayed()
        composeTestRule.onNodeWithText("Original").assertIsDisplayed()
        composeTestRule.onNodeWithText("4000 × 3000 · about 2.4 MB").assertIsDisplayed()

        composeTestRule.onNodeWithText("Original").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        assertEquals(ImageQuality.ORIGINAL, selected)
    }
}
