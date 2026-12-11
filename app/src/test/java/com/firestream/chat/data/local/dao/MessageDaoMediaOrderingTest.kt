package com.firestream.chat.data.local.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.firestream.chat.data.local.AppDatabase
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.local.entity.MessageRecord
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies that pending-media and pending-thumbnail queries return newest rows
 * first (`ORDER BY timestamp DESC`) so newly arrived photos are never stuck
 * behind older missing media.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, application = android.app.Application::class)
class MessageDaoMediaOrderingTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: MessageDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.messageDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `pending local media queries return rows newest-first across chats and per chat`() = runTest {
        dao.upsertRecords(
            listOf(
                mediaRecord("oldest", chatId = "c1", timestamp = 1_000L),
                mediaRecord("newest", chatId = "c1", timestamp = 3_000L),
                mediaRecord("middle", chatId = "c1", timestamp = 2_000L),
                mediaRecord("other-newest", chatId = "c2", timestamp = 4_000L),
            )
        )

        assertEquals(
            listOf("other-newest", "newest", "middle", "oldest"),
            dao.getMessagesWithoutLocalMedia().map { it.id },
        )
        assertEquals(
            listOf("newest", "middle", "oldest"),
            dao.getMessagesWithoutLocalMediaForChat("c1").map { it.id },
        )
    }

    @Test
    fun `pending local thumb queries return rows newest-first across chats and per chat`() = runTest {
        dao.upsertRecords(
            listOf(
                thumbRecord("v-old", chatId = "c1", timestamp = 1_000L),
                thumbRecord("v-new", chatId = "c1", timestamp = 3_000L),
                thumbRecord("v-mid", chatId = "c1", timestamp = 2_000L),
                thumbRecord("v-other", chatId = "c2", timestamp = 5_000L),
            )
        )

        assertEquals(
            listOf("v-other", "v-new", "v-mid", "v-old"),
            dao.getMessagesWithoutLocalThumb().map { it.id },
        )
        assertEquals(
            listOf("v-new", "v-mid", "v-old"),
            dao.getMessagesWithoutLocalThumbForChat("c1").map { it.id },
        )
    }

    private fun mediaRecord(id: String, chatId: String, timestamp: Long) = MessageRecord(
        id = id,
        chatId = chatId,
        senderId = "peer1",
        content = "",
        type = "IMAGE",
        mediaUrl = "https://storage.example/$id.jpg",
        mediaThumbnailUrl = null,
        status = "SENT",
        replyToId = null,
        timestamp = timestamp,
        editedAt = null,
    )

    private fun thumbRecord(id: String, chatId: String, timestamp: Long) = MessageRecord(
        id = id,
        chatId = chatId,
        senderId = "peer1",
        content = "",
        type = "VIDEO",
        mediaUrl = "https://storage.example/$id.enc",
        mediaThumbnailUrl = "https://storage.example/${id}_thumb.enc",
        status = "SENT",
        replyToId = null,
        timestamp = timestamp,
        editedAt = null,
        thumbKey = "k-$id",
        thumbIv = "iv-$id",
        thumbSha256 = "sha-$id",
    )
}
