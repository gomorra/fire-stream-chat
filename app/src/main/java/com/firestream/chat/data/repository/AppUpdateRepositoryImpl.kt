package com.firestream.chat.data.repository

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.firestream.chat.BuildConfig
import com.firestream.chat.data.remote.update.NoReleasePublishedException
import com.firestream.chat.data.remote.update.UpdateManifestSource
import com.firestream.chat.data.util.ApkInstaller
import com.firestream.chat.data.worker.ApkDownloadWorker
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_APK_URL
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_BYTES
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_FAILURE_MESSAGE
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_SHA256
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_TOTAL
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_VERSION_CODE
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.KEY_VERSION_NAME
import com.firestream.chat.data.worker.ApkDownloadWorker.Companion.WORK_APK_DOWNLOAD
import com.firestream.chat.domain.model.AppUpdate
import com.firestream.chat.domain.model.UpdateCheckResult
import com.firestream.chat.domain.repository.AppUpdateRepository
import com.firestream.chat.domain.repository.DownloadProgress
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppUpdateRepositoryImpl @Inject constructor(
    private val manifestSource: UpdateManifestSource,
    private val apkInstaller: ApkInstaller,
    @ApplicationContext private val context: Context
) : AppUpdateRepository {

    override suspend fun checkForUpdate(): Result<UpdateCheckResult> = runCatching {
        val latest = try {
            manifestSource.fetchLatest()
        } catch (_: NoReleasePublishedException) {
            return@runCatching UpdateCheckResult.UpToDate
        }
        if (latest.versionCode > BuildConfig.VERSION_CODE) {
            UpdateCheckResult.Available(latest)
        } else {
            UpdateCheckResult.UpToDate
        }
    }

    override fun downloadUpdate(update: AppUpdate, unmeteredOnly: Boolean): Flow<DownloadProgress> {
        val wm = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<ApkDownloadWorker>()
            .setInputData(workDataOf(
                KEY_VERSION_CODE to update.versionCode,
                KEY_VERSION_NAME to update.versionName,
                KEY_APK_URL to update.apkUrl,
                KEY_SHA256 to update.sha256
            ))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkTypeFor(unmeteredOnly))
                    .build()
            )
            // Expedited: WorkManager handles the FGS lifecycle. If quota is
            // exhausted, RUN_AS_NON_EXPEDITED_WORK_REQUEST falls back to a
            // regular background worker rather than failing.
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            // Linear 10s backoff bounds the checksum-mismatch retry path
            // (worker returns Result.retry() on first attempt; second attempt
            // surfaces a clear error).
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
            .build()
        // KEEP — re-entry to Settings during a download must rejoin the existing
        // worker, not cancel it and restart from byte 0.
        wm.enqueueUniqueWork(WORK_APK_DOWNLOAD, ExistingWorkPolicy.KEEP, request)
        return progressFlow()
    }

    override fun observeUpdateDownload(): Flow<DownloadProgress> = progressFlow()

    override fun cancelUpdateDownload() {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(WORK_APK_DOWNLOAD)
        // Drop the cancelled WorkInfo so the next Settings re-entry doesn't
        // rehydrate a stale Cancelled state on the row.
        wm.pruneWork()
    }

    override suspend fun installUpdate(apkFile: File): Result<Unit> = runCatching {
        apkInstaller.install(apkFile)
        // We've handed off to the system installer. Prune so the row clears
        // and we don't keep re-presenting Done on every Settings re-entry.
        val wm = WorkManager.getInstance(context)
        wm.pruneWork()
    }

    private fun progressFlow(): Flow<DownloadProgress> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(WORK_APK_DOWNLOAD)
            .mapNotNull { it.firstOrNull() }
            .mapNotNull { wi -> translate(wi, context.cacheDir) }
            .distinctUntilChanged()

    companion object {
        /**
         * Pure choice of download network constraint. Extracted so the
         * unmetered-vs-connected decision is testable without initializing
         * `WorkManager`. `UNMETERED` (Wi-Fi) for the background auto-download
         * path; `CONNECTED` for the manual Settings "Download" tap.
         */
        internal fun networkTypeFor(unmeteredOnly: Boolean): NetworkType =
            if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

        /**
         * Pure translator from `WorkInfo` to `DownloadProgress`. Pulled out so the
         * state machine is testable without `WorkManager`. Reads version metadata
         * from `wi.outputData` so the same flow rehydrates a download started in a
         * prior VM lifetime.
         *
         * On `SUCCEEDED`:
         * - Ignores outputs for versions already installed (`versionCode <= installedVersionCode`),
         *   which happen when the user installed via the "Update ready" notification instead of
         *   Settings (`installUpdate()` never ran to prune `WORK_APK_DOWNLOAD`).
         * - Stats the APK file so cache eviction between the worker finishing and the user
         *   reopening Settings never claims "Update ready" for a deleted file.
         */
        internal fun translate(
            wi: WorkInfo,
            cacheDir: File,
            installedVersionCode: Int = BuildConfig.VERSION_CODE,
        ): DownloadProgress? = when (wi.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED ->
                DownloadProgress.InProgress(0L, -1L)
            WorkInfo.State.RUNNING -> DownloadProgress.InProgress(
                bytesDownloaded = wi.progress.getLong(KEY_BYTES, 0L),
                totalBytes = wi.progress.getLong(KEY_TOTAL, -1L)
            )
            WorkInfo.State.SUCCEEDED -> {
                val versionName = wi.outputData.getString(KEY_VERSION_NAME).orEmpty()
                val versionCode = wi.outputData.getInt(KEY_VERSION_CODE, 0)
                if (versionCode <= installedVersionCode) {
                    null
                } else {
                    val file = File(cacheDir, "apk_updates/firestream-v$versionName-$versionCode.apk")
                    if (file.exists() && file.length() > 0) {
                        DownloadProgress.Done(file)
                    } else {
                        DownloadProgress.Failed("Update file expired — please retry")
                    }
                }
            }
            WorkInfo.State.FAILED -> DownloadProgress.Failed(
                wi.outputData.getString(KEY_FAILURE_MESSAGE) ?: "Network error"
            )
            WorkInfo.State.CANCELLED -> DownloadProgress.Failed("Cancelled")
        }
    }
}
