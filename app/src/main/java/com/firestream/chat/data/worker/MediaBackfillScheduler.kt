// region: AGENT-NOTE
// Responsibility: The WorkManager side of failed and push-triggered media
//   downloads — expedited retry-only MediaBackfillWorker runs constrained by
//   the auto-download preference with exponential backoff.
// Owns: the unique-work names (`media-download-retry` with KEEP,
//   `media-push-download` with APPEND_OR_REPLACE), the preference →
//   network-constraint mapping (never = no run), KEY_RETRY_ONLY input flag,
//   and expedited + backoff configuration.
// Collaborators: MessageRepositoryImpl (`retryDownloads` after a failed
//   foreground tryAutoDownload or per-chat scan; `enqueuePushDownload` after
//   background reconcileFromPush), MediaBackfillWorker (what the run does),
//   PreferencesDataStore.
// Don't put here: the download itself (MediaFileManager), the periodic run
//   (FireStreamApp) or the manual one (SettingsViewModel) — both pre-date this
//   class and stay where they are (TECH_DEBT "Three MediaBackfillWorker request
//   builders").
// endregion

package com.firestream.chat.data.worker

import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

private const val TAG = "MediaBackfillScheduler"

/**
 * Queues expedited, retry-only [MediaBackfillWorker] runs for failed media
 * downloads ([retryDownloads]) and background push arrivals
 * ([enqueuePushDownload]), constrained by the user's auto-download preference.
 *
 * Each request passes [MediaBackfillWorker.KEY_RETRY_ONLY] = `true` so the
 * worker skips old-storage migration and full-DB `File.exists()` sweeps and
 * downloads newest-first immediately, retrying transient network failures with
 * exponential backoff starting at [INITIAL_BACKOFF_SECONDS].
 */
@Singleton
class MediaBackfillScheduler @Inject constructor(
    private val workManager: Provider<WorkManager>,
    private val preferencesDataStore: PreferencesDataStore,
) {

    suspend fun retryDownloads() {
        val networkType = networkTypeForPreference() ?: return
        val request = buildRetryOnlyRequest(networkType)
        workManager.get().enqueueUniqueWork(RETRY_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        Log.d(TAG, "retryDownloads: queued, network=$networkType")
    }

    /**
     * Enqueues an expedited download run for media reconciled in the background
     * by a push notification (when the chat is not open). Routing background
     * downloads through WorkManager instead of an in-process fire-and-forget
     * coroutine prevents Android 12+ cached-app freezing from stranding dead
     * sockets in `MediaFileManager.inFlightDownloads`.
     */
    suspend fun enqueuePushDownload() {
        val networkType = networkTypeForPreference() ?: return
        val request = buildRetryOnlyRequest(networkType)
        workManager.get().enqueueUniqueWork(PUSH_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        Log.d(TAG, "enqueuePushDownload: queued, network=$networkType")
    }

    private suspend fun networkTypeForPreference(): NetworkType? =
        when (preferencesDataStore.autoDownloadFlow.first()) {
            AutoDownloadOption.NEVER -> null
            AutoDownloadOption.WIFI_ONLY -> NetworkType.UNMETERED
            AutoDownloadOption.ALWAYS -> NetworkType.CONNECTED
        }

    private fun buildRetryOnlyRequest(networkType: NetworkType): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<MediaBackfillWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
            .setInputData(workDataOf(MediaBackfillWorker.KEY_RETRY_ONLY to true))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, INITIAL_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

    companion object {
        const val RETRY_WORK_NAME = "media-download-retry"
        const val PUSH_WORK_NAME = "media-push-download"
        const val INITIAL_BACKOFF_SECONDS = 10L
    }
}
