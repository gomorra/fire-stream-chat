package com.firestream.chat.data.worker

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.local.entity.MessageRecord
import com.firestream.chat.data.util.MediaFileManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, application = android.app.Application::class)
class MediaBackfillWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val mediaFileManager = mockk<MediaFileManager>(relaxed = true)
    private val preferencesDataStore = mockk<PreferencesDataStore>()
    private val connectivityManager = mockk<ConnectivityManager>(relaxed = true)

    @Before
    fun setUp() {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.ALWAYS)
        coEvery { mediaFileManager.migrateOldStorage() } returns 0
        coEvery { messageDao.getAllMediaMessages() } returns emptyList()
        coEvery { messageDao.getMessagesWithoutLocalMedia() } returns emptyList()
        coEvery { messageDao.getMessagesWithoutLocalThumb() } returns emptyList()
    }

    private fun buildWorker(
        retryOnly: Boolean = false,
        manual: Boolean = false,
        runAttemptCount: Int = 0,
    ): MediaBackfillWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = MediaBackfillWorker(
                appContext,
                workerParameters,
                messageDao,
                mediaFileManager,
                preferencesDataStore,
                connectivityManager,
            )
        }
        return TestListenableWorkerBuilder<MediaBackfillWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(
                workDataOf(
                    MediaBackfillWorker.KEY_RETRY_ONLY to retryOnly,
                    MediaBackfillWorker.KEY_MANUAL to manual,
                )
            )
            .setRunAttemptCount(runAttemptCount)
            .build()
    }

    @Test
    fun `KEY_RETRY_ONLY skips migrateOldStorage and full-DB getAllMediaMessages scan`() = runTest {
        coEvery { messageDao.getMessagesWithoutLocalMedia() } returns listOf(pendingImage("m1"))
        coEvery {
            mediaFileManager.downloadFor("c1", "m1", any(), any(), any(), any(), any(), any())
        } returns File("/media/m1.jpg")

        val result = buildWorker(retryOnly = true, manual = false).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { mediaFileManager.migrateOldStorage() }
        coVerify(exactly = 0) { messageDao.getAllMediaMessages() }
        coVerify(exactly = 1) { messageDao.updateLocalUri("m1", "/media/m1.jpg") }
    }

    @Test
    fun `periodic sweep without KEY_RETRY_ONLY runs migration and full-DB stale check`() = runTest {
        val result = buildWorker(retryOnly = false, manual = false).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { mediaFileManager.migrateOldStorage() }
        coVerify(exactly = 1) { messageDao.getAllMediaMessages() }
    }

    @Test
    fun `manual run still performs migration and full-DB stale check even if KEY_RETRY_ONLY is set`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.NEVER)

        val result = buildWorker(retryOnly = true, manual = true).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { mediaFileManager.migrateOldStorage() }
        coVerify(exactly = 1) { messageDao.getAllMediaMessages() }
    }

    @Test
    fun `transient download failure returns Result retry until MAX_RETRY_ATTEMPTS is reached`() = runTest {
        coEvery { messageDao.getMessagesWithoutLocalMedia() } returns listOf(pendingImage("m1"))
        coEvery {
            mediaFileManager.downloadFor("c1", "m1", any(), any(), any(), any(), any(), any())
        } throws IOException("connection reset")

        val retryResult = buildWorker(retryOnly = true, runAttemptCount = 0).doWork()
        assertEquals(ListenableWorker.Result.retry(), retryResult)

        val lastRetryResult = buildWorker(
            retryOnly = true,
            runAttemptCount = MediaBackfillWorker.MAX_RETRY_ATTEMPTS - 1,
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), lastRetryResult)

        val cappedResult = buildWorker(
            retryOnly = true,
            runAttemptCount = MediaBackfillWorker.MAX_RETRY_ATTEMPTS,
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), cappedResult)
    }

    @Test
    fun `permanent failure such as 404 or SecurityException does not trigger Result retry`() = runTest {
        coEvery { messageDao.getMessagesWithoutLocalMedia() } returns listOf(pendingImage("m1"), pendingImage("m2"))
        coEvery {
            mediaFileManager.downloadFor("c1", "m1", any(), any(), any(), any(), any(), any())
        } throws MediaFileManager.HttpStatusException(404, "Not Found")
        coEvery {
            mediaFileManager.downloadFor("c1", "m2", any(), any(), any(), any(), any(), any())
        } throws SecurityException("SHA-256 mismatch")

        val result = buildWorker(retryOnly = true, runAttemptCount = 0).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
    }

    private fun pendingImage(id: String) = MessageEntity(
        MessageRecord(
            id = id,
            chatId = "c1",
            senderId = "peer1",
            content = "",
            type = "IMAGE",
            mediaUrl = "https://storage.example/$id.jpg",
            mediaThumbnailUrl = null,
            status = "SENT",
            replyToId = null,
            timestamp = 1_000L,
            editedAt = null,
        )
    )
}
