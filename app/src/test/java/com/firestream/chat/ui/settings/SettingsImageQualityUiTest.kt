package com.firestream.chat.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.firestream.chat.domain.model.ImageQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class SettingsImageQualityUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `ImageQualityRow opens 3-tier picker dialog and selects chosen quality`() {
        var selected = ImageQuality.STANDARD
        composeTestRule.setContent {
            MaterialTheme {
                var quality by remember { mutableStateOf(ImageQuality.STANDARD) }
                var showPicker by remember { mutableStateOf(false) }

                ImageQualityRow(quality = quality, onClick = { showPicker = true })
                if (showPicker) {
                    ImageQualityPickerDialog(
                        currentQuality = quality,
                        onSelect = {
                            quality = it
                            selected = it
                            showPicker = false
                        },
                        onDismiss = { showPicker = false },
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("Image Quality").assertIsDisplayed()
        composeTestRule.onNodeWithText("Standard (recommended)").assertIsDisplayed()

        composeTestRule.onNodeWithText("Image Quality").performClick()

        composeTestRule.onNodeWithText("Faster to send, smaller file (recommended)").assertIsDisplayed()
        composeTestRule.onNodeWithText("Light compression, minimal quality loss").assertIsDisplayed()
        composeTestRule.onNodeWithText("Full original file without re-compression").assertIsDisplayed()

        composeTestRule.onNodeWithText("Original").performClick()

        assertEquals(ImageQuality.ORIGINAL, selected)
        composeTestRule.onNodeWithText("Original").assertIsDisplayed()
    }

    @Test
    fun `IncludePhotoMetadataRow defaults OFF and toggles on tap`() {
        var current = false
        composeTestRule.setContent {
            MaterialTheme {
                var checked by remember { mutableStateOf(false) }
                IncludePhotoMetadataRow(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        current = it
                    },
                )
            }
        }

        composeTestRule.onNodeWithText("Include Photo Metadata").assertIsDisplayed()
        composeTestRule.onNodeWithText("Keep camera info and GPS location (EXIF) when sending Original images")
            .assertIsDisplayed()
        val switchNode = composeTestRule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        )
        switchNode.assertIsOff()
        assertFalse(current)

        composeTestRule.onNodeWithText("Include Photo Metadata").performClick()
        switchNode.assertIsOn()
        assertTrue(current)
    }
}
