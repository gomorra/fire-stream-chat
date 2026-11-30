package com.firestream.chat.data.worker

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.domain.model.AppUpdate
import com.firestream.chat.domain.model.UpdateCheckResult
import com.firestream.chat.domain.repository.AppUpdateRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, application = android.app.Application::class)
class UpdateCheckWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val sampleUpdate = AppUpdate(
        versionCode = 2000,
        versionName = "2.3.0",
        apkUrl = "https://github.com/gomorra/fire-stream-chat/releases/download/v2.3.0/app.apk",
        sha256 = "b".repeat(64),
        minSupportedVersionCode = 1,
        releaseNotes = "Notes",
        publishedAt = "2026-11-30T19:00:00Z",
        mandatory = false,
    )

    private fun worker(
        repo: AppUpdateRepository,
        prefs: PreferencesDataStore,
    ): UpdateCheckWorker = TestListenableWorkerBuilder<UpdateCheckWorker>(context)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = UpdateCheckWorker(appContext, workerParameters, repo, prefs)
        })
        .build()

    @Test
    fun `topicForFlavor formats flavor-scoped topic names`() {
        assertEquals("app_updates_firebase", UpdateCheckWorker.topicForFlavor("firebase"))
        assertEquals("app_updates_pocketbase", UpdateCheckWorker.topicForFlavor("pocketbase"))
    }

    @Test
    fun `shouldTriggerCheckForPush checks push type and versionCode boundary`() {
        assertTrue(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "app_update", "versionCode" to "1001"),
                installedVersionCode = 1000,
            )
        )
        assertTrue(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "app_update"),
                installedVersionCode = 1000,
            )
        )
        assertFalse(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "app_update", "versionCode" to "1000"),
                installedVersionCode = 1000,
            )
        )
        assertFalse(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "app_update", "versionCode" to "999"),
                installedVersionCode = 1000,
            )
        )
        assertFalse(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "app_update", "versionCode" to "not-a-number"),
                installedVersionCode = 1000,
            )
        )
        assertFalse(
            UpdateCheckWorker.shouldTriggerCheckForPush(
                mapOf("type" to "incoming_call", "versionCode" to "2000"),
                installedVersionCode = 1000,
            )
        )
    }

    @Test
    fun `doWork enqueues unmetered download without notification when autoDownloadUpdates is on`() = runTest {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowNm = shadowOf(nm)

        val repo = mockk<AppUpdateRepository> {
            coEvery { checkForUpdate() } returns Result.success(UpdateCheckResult.Available(sampleUpdate))
            every { downloadUpdate(sampleUpdate, unmeteredOnly = true) } returns emptyFlow()
        }
        val prefs = mockk<PreferencesDataStore> {
            every { autoDownloadUpdatesFlow } returns flowOf(true)
        }

        val result = worker(repo, prefs).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        verify(exactly = 1) { repo.downloadUpdate(sampleUpdate, unmeteredOnly = true) }
        assertTrue(shadowNm.allNotifications.isEmpty())
    }

    @Test
    fun `doWork posts available notification when autoDownloadUpdates is off`() = runTest {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowNm = shadowOf(nm)

        val repo = mockk<AppUpdateRepository> {
            coEvery { checkForUpdate() } returns Result.success(UpdateCheckResult.Available(sampleUpdate))
        }
        val prefs = mockk<PreferencesDataStore> {
            every { autoDownloadUpdatesFlow } returns flowOf(false)
        }

        val result = worker(repo, prefs).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, shadowNm.allNotifications.size)
        assertEquals(
            "FireStream Chat 2.3.0 available",
            shadowNm.allNotifications.first().extras.getString(NotificationCompat.EXTRA_TITLE),
        )
    }

    @Test
    fun `doWork returns retry when manifest fetch fails`() = runTest {
        val repo = mockk<AppUpdateRepository> {
            coEvery { checkForUpdate() } returns Result.failure(IOException("offline"))
        }
        val prefs = mockk<PreferencesDataStore>(relaxed = true)

        assertEquals(ListenableWorker.Result.retry(), worker(repo, prefs).doWork())
    }
}
