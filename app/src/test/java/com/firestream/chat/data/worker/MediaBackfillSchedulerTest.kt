package com.firestream.chat.data.worker

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import javax.inject.Provider

/** What the failed-download retry and push download ask WorkManager for, per auto-download preference. */
class MediaBackfillSchedulerTest {

    private val workManager = mockk<WorkManager>(relaxed = true)
    private val preferencesDataStore = mockk<PreferencesDataStore>()
    private val scheduler = MediaBackfillScheduler(Provider { workManager }, preferencesDataStore)

    private val name = slot<String>()
    private val policy = slot<ExistingWorkPolicy>()
    private val request = slot<OneTimeWorkRequest>()

    @Before
    fun setUp() {
        every { workManager.enqueueUniqueWork(capture(name), capture(policy), capture(request)) } returns mockk()
    }

    private fun preference(option: AutoDownloadOption) {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(option)
    }

    @Test
    fun `queues one expedited retry-only backfill run that keeps existing work and waits for any network`() = runTest {
        preference(AutoDownloadOption.ALWAYS)

        scheduler.retryDownloads()

        assertEquals(MediaBackfillScheduler.RETRY_WORK_NAME, name.captured)
        assertEquals(ExistingWorkPolicy.KEEP, policy.captured)
        val spec = request.captured.workSpec
        assertEquals(MediaBackfillWorker::class.java.name, spec.workerClassName)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        // Not a manual run: the worker must keep honouring the preference.
        assertEquals(false, spec.input.getBoolean(MediaBackfillWorker.KEY_MANUAL, false))
        assertEquals(true, spec.input.getBoolean(MediaBackfillWorker.KEY_RETRY_ONLY, false))
        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(MediaBackfillScheduler.INITIAL_BACKOFF_SECONDS), spec.backoffDelayDuration)
    }

    @Test
    fun `Wi-Fi only waits for an unmetered network`() = runTest {
        preference(AutoDownloadOption.WIFI_ONLY)

        scheduler.retryDownloads()

        assertEquals(NetworkType.UNMETERED, request.captured.workSpec.constraints.requiredNetworkType)
    }

    @Test
    fun `never queues nothing`() = runTest {
        preference(AutoDownloadOption.NEVER)

        scheduler.retryDownloads()

        verify(exactly = 0) { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
    }

    @Test
    fun `enqueuePushDownload queues expedited retry-only work with APPEND_OR_REPLACE`() = runTest {
        preference(AutoDownloadOption.ALWAYS)

        scheduler.enqueuePushDownload()

        assertEquals(MediaBackfillScheduler.PUSH_WORK_NAME, name.captured)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, policy.captured)
        val spec = request.captured.workSpec
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(true, spec.input.getBoolean(MediaBackfillWorker.KEY_RETRY_ONLY, false))
        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(MediaBackfillScheduler.INITIAL_BACKOFF_SECONDS), spec.backoffDelayDuration)
    }

    @Test
    fun `enqueuePushDownload respects Wi-Fi only and Never preferences`() = runTest {
        preference(AutoDownloadOption.WIFI_ONLY)
        scheduler.enqueuePushDownload()
        assertEquals(NetworkType.UNMETERED, request.captured.workSpec.constraints.requiredNetworkType)

        preference(AutoDownloadOption.NEVER)
        scheduler.enqueuePushDownload()
        verify(exactly = 1) { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
    }
}
