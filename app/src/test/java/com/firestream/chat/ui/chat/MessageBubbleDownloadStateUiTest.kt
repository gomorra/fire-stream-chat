package com.firestream.chat.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.test.TestData
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class MessageBubbleDownloadStateUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val emptyCallbacks = MessageBubbleCallbacks(
        onDelete = null,
        onEdit = null,
        onReply = {},
        onReaction = {},
        onForward = {},
        onInfo = null,
    )

    private fun encryptedImage(
        fileSize: Long? = 1_887_437L, // 1.8 MB
        localThumbUri: String? = null,
    ) = TestData.message(
        id = "encImg1",
        senderId = "uid2",
        content = "",
        type = MessageType.IMAGE,
        status = MessageStatus.SENT,
    ).copy(
        mediaUrl = "https://storage.example/media/c1/encImg1.enc",
        mediaKey = "k",
        mediaIv = "iv",
        mediaSha256 = "sha",
        mediaWidth = 1200,
        mediaHeight = 900,
        fileSize = fileSize,
        localUri = null,
        localThumbUri = localThumbUri,
    )

    @Test
    fun `idle encrypted image renders Download pill with formatted size instead of fake spinner and invokes onDownloadMedia`() {
        var downloadsTriggered = 0
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(fileSize = 1_887_437L),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks.copy(onDownloadMedia = { downloadsTriggered++ }),
                    state = MessageBubbleState(downloadState = null),
                )
            }
        }

        composeTestRule.onNodeWithText("1.8 MB").assertIsDisplayed()
        composeTestRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            useUnmergedTree = true,
        ).assertDoesNotExist()

        composeTestRule.onNodeWithText("1.8 MB").performClick()
        assertEquals(1, downloadsTriggered)
    }

    @Test
    fun `idle encrypted image without fileSize falls back to Download label`() {
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(fileSize = null),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks,
                    state = MessageBubbleState(downloadState = null),
                )
            }
        }

        composeTestRule.onNodeWithText("Download").assertIsDisplayed()
    }

    @Test
    fun `downloading encrypted image renders determinate progress ring or indeterminate when null`() {
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks,
                    state = MessageBubbleState(downloadState = MediaDownloadState.Downloading(0.45f)),
                )
            }
        }

        composeTestRule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0.45f, 0f..1f),
            ),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText("1.8 MB").assertDoesNotExist()
    }

    @Test
    fun `connecting encrypted image renders indeterminate progress ring`() {
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks,
                    state = MessageBubbleState(downloadState = MediaDownloadState.Downloading(null)),
                )
            }
        }

        composeTestRule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate,
            ),
            useUnmergedTree = true,
        ).assertIsDisplayed()
    }

    @Test
    fun `failed encrypted image renders Tap to retry with size and triggers retry on tap`() {
        var retryCount = 0
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(fileSize = 1_887_437L),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks.copy(onDownloadMedia = { retryCount++ }),
                    state = MessageBubbleState(downloadState = MediaDownloadState.Failed("Network unavailable")),
                )
            }
        }

        composeTestRule.onNodeWithText("Tap to retry").assertIsDisplayed()
        composeTestRule.onNodeWithText("1.8 MB").assertIsDisplayed()
        composeTestRule.onNodeWithText("Tap to retry").performClick()
        assertEquals(1, retryCount)
    }

    @Test
    fun `encrypted image with readable localThumbUri renders blurred preview underneath Download overlay`() {
        val thumbFile = File.createTempFile("inline-preview", ".jpg").apply {
            writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46))
            deleteOnExit()
        }
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = encryptedImage(fileSize = 1_887_437L, localThumbUri = thumbFile.absolutePath),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks,
                    state = MessageBubbleState(downloadState = null),
                )
            }
        }

        composeTestRule.onNodeWithText("1.8 MB").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Download", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `idle encrypted video renders Download pill instead of fake spinner`() {
        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    message = TestData.message(
                        id = "encVid1",
                        senderId = "uid2",
                        content = "",
                        type = MessageType.VIDEO,
                        status = MessageStatus.SENT,
                    ).copy(
                        mediaUrl = "https://storage.example/media/c1/encVid1.enc",
                        mediaKey = "k",
                        mediaIv = "iv",
                        mediaSha256 = "sha",
                        mediaWidth = 1280,
                        mediaHeight = 720,
                        duration = 30,
                        fileSize = 3_145_728L, // 3 MB
                        localUri = null,
                    ),
                    isOwnMessage = false,
                    replyToMessage = null,
                    linkPreview = null,
                    currentUserId = "uid1",
                    callbacks = emptyCallbacks,
                    state = MessageBubbleState(downloadState = null),
                )
            }
        }

        composeTestRule.onNodeWithText("3 MB").assertIsDisplayed()
        composeTestRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
            useUnmergedTree = true,
        ).assertDoesNotExist()
    }
}
