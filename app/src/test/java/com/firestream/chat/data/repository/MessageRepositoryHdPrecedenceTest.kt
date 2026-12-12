package com.firestream.chat.data.repository

import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.outbox.OutboxSender
import com.firestream.chat.data.remote.source.AuthSource
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.repository.ChatRepository
import com.firestream.chat.domain.repository.ListRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Per-image [ImageQuality] beats the global preference; `null` falls through to it.
 *
 * Asserted on the optimistic Room row's `isHd` (which renders the HD badge) and
 * `outboxImageQuality` / `outboxIncludeMetadata` (which survive process death,
 * offline queuing, and setting changes before retry). [OutboxSender] reads those
 * same columns, so badge and bytes have one source and cannot disagree.
 */
class MessageRepositoryHdPrecedenceTest {

    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val authSource = mockk<AuthSource>()
    private val chatRepository = mockk<dagger.Lazy<ChatRepository>>()
    private val listRepository = mockk<dagger.Lazy<ListRepository>>()
    private val preferencesDataStore = mockk<PreferencesDataStore>(relaxed = true)

    private val insertedEntities = mutableListOf<MessageEntity>()

    private lateinit var repository: MessageRepositoryImpl

    @Before
    fun setUp() {
        every { authSource.currentUserId } returns "uid1"
        every { preferencesDataStore.includePhotoMetadataFlow } returns flowOf(false)

        coEvery { messageDao.insertOutbox(any()) } answers {
            insertedEntities += firstArg<MessageEntity>()
        }
        coEvery { messageDao.updateMessageStatus(any(), any()) } just Runs

        repository = messageRepository(
            messageDao = messageDao,
            authSource = authSource,
            chatRepository = chatRepository,
            listRepository = listRepository,
            preferencesDataStore = preferencesDataStore,
        )
    }

    private suspend fun send(imageQuality: ImageQuality?) {
        repository.sendMediaMessage(
            chatId = "chat1",
            uri = "content://pick/1",
            mimeType = "image/jpeg",
            caption = "",
            imageQuality = imageQuality,
        )
    }

    @Test
    fun `per-item HIGH wins over a global preference of STANDARD`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.STANDARD)

        send(imageQuality = ImageQuality.HIGH)

        val entity = insertedEntities.single()
        assertEquals(true, entity.isHd)
        assertEquals(ImageQuality.HIGH.name, entity.outboxImageQuality)
    }

    @Test
    fun `per-item ORIGINAL wins over a global preference of STANDARD`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.STANDARD)
        every { preferencesDataStore.includePhotoMetadataFlow } returns flowOf(true)

        send(imageQuality = ImageQuality.ORIGINAL)

        val entity = insertedEntities.single()
        assertEquals(true, entity.isHd)
        assertEquals(ImageQuality.ORIGINAL.name, entity.outboxImageQuality)
        assertEquals(true, entity.outboxIncludeMetadata)
    }

    @Test
    fun `per-item STANDARD wins over a global preference of ORIGINAL`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.ORIGINAL)

        send(imageQuality = ImageQuality.STANDARD)

        val entity = insertedEntities.single()
        assertEquals(false, entity.isHd)
        assertEquals(ImageQuality.STANDARD.name, entity.outboxImageQuality)
    }

    @Test
    fun `a null override falls through to global HIGH and ORIGINAL`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.HIGH)

        send(imageQuality = null)

        val entity = insertedEntities.single()
        assertEquals(true, entity.isHd)
        assertEquals(ImageQuality.HIGH.name, entity.outboxImageQuality)
    }

    @Test
    fun `a null override falls through to global STANDARD`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.STANDARD)

        send(imageQuality = null)

        val entity = insertedEntities.single()
        assertEquals(false, entity.isHd)
        assertEquals(ImageQuality.STANDARD.name, entity.outboxImageQuality)
        assertEquals(false, entity.outboxIncludeMetadata)
    }

    @Test
    fun `a caller that omits the argument entirely still follows the global preference`() = runTest {
        every { preferencesDataStore.imageQualityFlow } returns flowOf(ImageQuality.ORIGINAL)
        every { preferencesDataStore.includePhotoMetadataFlow } returns flowOf(true)

        repository.sendMediaMessage("chat1", "content://pick/1", "image/jpeg")

        val entity = insertedEntities.single()
        assertEquals(true, entity.isHd)
        assertEquals(ImageQuality.ORIGINAL.name, entity.outboxImageQuality)
        assertEquals(true, entity.outboxIncludeMetadata)
    }
}
