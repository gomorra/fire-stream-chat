package com.firestream.chat.data.worker

import android.app.NotificationManager
import android.content.Context
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.firestream.chat.data.util.ApkDownloader
import com.firestream.chat.data.util.ApkInstaller
import com.firestream.chat.domain.repository.DownloadProgress
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, application = android.app.Application::class)
class ApkDownloadWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun worker(
        downloader: ApkDownloader,
        installer: ApkInstaller = mockk(relaxed = true),
        attemptCount: Int = 0,
        rejectForeground: Boolean = false,
    ): ApkDownloadWorker = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
        .setInputData(
            workDataOf(
                ApkDownloadWorker.KEY_VERSION_CODE to 9999,
                ApkDownloadWorker.KEY_VERSION_NAME to "2.3.0",
                ApkDownloadWorker.KEY_APK_URL to "https://example.com/app.apk",
                ApkDownloadWorker.KEY_SHA256 to "a".repeat(64),
            )
        )
        .setRunAttemptCount(attemptCount)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = ApkDownloadWorker(appContext, workerParameters, downloader, installer)
        })
        .setForegroundUpdater { _, _, _ ->
            if (rejectForeground) {
                CallbackToFutureAdapter.getFuture<Void> {
                    it.setException(IllegalStateException("FGS start not allowed from background"))
                    "rejected"
                }
            } else {
                CallbackToFutureAdapter.getFuture<Void> {
                    it.set(null)
                    "promoted"
                }
            }
        }
        .build()

    @Test
    fun `retries transient network failures up to MAX_NETWORK_RETRY_ATTEMPTS then fails`() = runTest {
        val downloader = mockk<ApkDownloader> {
            every { download(any()) } returns flowOf(DownloadProgress.Failed("Connection dropped — please retry"))
        }

        assertEquals(ListenableWorker.Result.retry(), worker(downloader, attemptCount = 0).doWork())
        assertEquals(
            ListenableWorker.Result.retry(),
            worker(downloader, attemptCount = ApkDownloadWorker.MAX_NETWORK_RETRY_ATTEMPTS - 1).doWork(),
        )
        val finalResult = worker(downloader, attemptCount = ApkDownloadWorker.MAX_NETWORK_RETRY_ATTEMPTS).doWork()
        assertTrue(finalResult is ListenableWorker.Result.Failure)
        assertEquals(
            "Connection dropped — please retry",
            (finalResult as ListenableWorker.Result.Failure).outputData.getString(ApkDownloadWorker.KEY_FAILURE_MESSAGE),
        )
    }

    @Test
    fun `fails immediately on permanent HTTP 404 without retrying`() = runTest {
        val downloader = mockk<ApkDownloader> {
            every { download(any()) } returns flowOf(DownloadProgress.Failed("Download failed: HTTP 404"))
        }

        val result = worker(downloader, attemptCount = 0).doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals(
            "Download failed: HTTP 404",
            (result as ListenableWorker.Result.Failure).outputData.getString(ApkDownloadWorker.KEY_FAILURE_MESSAGE),
        )
    }

    @Test
    fun `retries checksum mismatch and invalid partial once then fails`() = runTest {
        val checksumDownloader = mockk<ApkDownloader> {
            every { download(any()) } returns flowOf(DownloadProgress.Failed("Checksum mismatch — refusing to install"))
        }
        assertEquals(ListenableWorker.Result.retry(), worker(checksumDownloader, attemptCount = 0).doWork())
        val checksumFinal = worker(checksumDownloader, attemptCount = 1).doWork()
        assertTrue(checksumFinal is ListenableWorker.Result.Failure)

        val partialDownloader = mockk<ApkDownloader> {
            every { download(any()) } returns flowOf(DownloadProgress.Failed("Partial file invalid — please retry"))
        }
        assertEquals(ListenableWorker.Result.retry(), worker(partialDownloader, attemptCount = 0).doWork())
        val partialFinal = worker(partialDownloader, attemptCount = 1).doWork()
        assertTrue(partialFinal is ListenableWorker.Result.Failure)
    }

    @Test
    fun `posts fallback progress notification when FGS is rejected and cancels it on failure`() = runTest {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val shadowNm = shadowOf(nm)

        var sawProgressDuringDownload = false
        val downloader = mockk<ApkDownloader> {
            every { download(any()) } returns flow {
                emit(DownloadProgress.InProgress(5L * 1024 * 1024, 10L * 1024 * 1024))
                val active = shadowNm.allNotifications.firstOrNull()
                if (active != null && active.extras.getString(NotificationCompat.EXTRA_TITLE) == "Downloading update") {
                    sawProgressDuringDownload = true
                }
                emit(DownloadProgress.Failed("Download failed: HTTP 404"))
            }
        }

        val result = worker(downloader, rejectForeground = true).doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        assertTrue("Expected fallback progress notification while downloading", sawProgressDuringDownload)
        assertTrue("Fallback notification must be canceled after failure", shadowNm.allNotifications.isEmpty())
    }

    @Test
    fun `isRetryableNetworkFailure distinguishes transient and permanent failures`() {
        assertTrue(ApkDownloadWorker.isRetryableNetworkFailure("No internet connection"))
        assertTrue(ApkDownloadWorker.isRetryableNetworkFailure("Connection timed out — try again on Wi-Fi"))
        assertTrue(ApkDownloadWorker.isRetryableNetworkFailure("Download failed: HTTP 503"))
        assertTrue(ApkDownloadWorker.isRetryableNetworkFailure("Download failed: HTTP 429"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Download failed: HTTP 404"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Download failed: HTTP 403"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Invalid update manifest"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Empty download response"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Checksum mismatch — refusing to install"))
        assertFalse(ApkDownloadWorker.isRetryableNetworkFailure("Partial file invalid — please retry"))
    }

    @Test
    fun `getForegroundInfo returns valid progress ForegroundInfo`() = runTest {
        val downloader = mockk<ApkDownloader>(relaxed = true)
        val info = worker(downloader).getForegroundInfo()
        assertNotNull(info.notification)
        assertEquals(
            "Downloading update",
            info.notification.extras.getString(NotificationCompat.EXTRA_TITLE),
        )
    }
}
