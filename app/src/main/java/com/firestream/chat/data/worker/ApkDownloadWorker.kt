package com.firestream.chat.data.worker

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.firestream.chat.data.util.ApkDownloader
import com.firestream.chat.data.util.ApkInstaller
import com.firestream.chat.domain.model.AppUpdate
import com.firestream.chat.domain.repository.DownloadProgress
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.io.File

/**
 * Foreground download of the release APK. Lives in a service so the OS does
 * not throttle network I/O while the screen is locked — the original
 * inline-in-`viewModelScope` flow stalled mid-stream during Doze.
 *
 * The whole `doWork()` is wrapped in a catch-all so any unexpected throwable
 * surfaces as `Result.failure` with a real `KEY_FAILURE_MESSAGE` instead of
 * crashing the host process. `setForeground` itself is wrapped because on
 * Android 14+ the call can be rejected (FGS-from-background restrictions or
 * manifest-merger gaps in WorkManager); when that happens we degrade to a
 * plain background worker — the download still completes, the user just
 * doesn't see the persistent notification.
 *
 * Notification channel `fire_stream_app_updates` was created at
 * `IMPORTANCE_LOW` by [UpdateCheckWorker]; importance is sticky, so this
 * worker reuses the same channel. `setOnlyAlertOnce(true)` prevents OEMs
 * from re-buzzing on every progress tick.
 */
@HiltWorker
class ApkDownloadWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val apkDownloader: ApkDownloader,
    private val apkInstaller: ApkInstaller
) : CoroutineWorker(context, params) {

    private var channelCreated = false

    override suspend fun getForegroundInfo(): ForegroundInfo = buildForegroundInfo(0L, -1L)

    override suspend fun doWork(): Result = try {
        runDownload()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.e(TAG, "ApkDownloadWorker crashed", t)
        Result.failure(workDataOf(KEY_FAILURE_MESSAGE to friendlyMessage(t)))
    }

    private suspend fun runDownload(): Result {
        val update = AppUpdate(
            versionCode = inputData.getInt(KEY_VERSION_CODE, 0),
            versionName = inputData.getString(KEY_VERSION_NAME).orEmpty(),
            apkUrl = inputData.getString(KEY_APK_URL).orEmpty(),
            sha256 = inputData.getString(KEY_SHA256).orEmpty(),
            minSupportedVersionCode = 0,
            releaseNotes = "",
            publishedAt = "",
            mandatory = false
        )
        if (update.apkUrl.isBlank() || update.sha256.isBlank()) {
            return Result.failure(workDataOf(KEY_FAILURE_MESSAGE to "Invalid update manifest"))
        }

        // Try to promote to foreground service so the OS doesn't kill us during
        // Doze or backgrounding. If Android 12+ rejects FGS start from the
        // background, degrade to a regular background worker and still post
        // progress via NotificationManager so the download remains visible.
        var fgsActive = tryPromoteForeground(0L, -1L)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!fgsActive) {
            nm?.notify(NOTIF_ID, buildProgressNotification(0L, -1L))
        }
        var installReadyPosted = false
        var lastNotifiedKey: String? = null

        return try {
            var terminal: DownloadProgress = DownloadProgress.Failed("No progress emitted")
            apkDownloader.download(update).collect { progress ->
                terminal = progress
                if (progress is DownloadProgress.InProgress) {
                    setProgress(workDataOf(
                        KEY_BYTES to progress.bytesDownloaded,
                        KEY_TOTAL to progress.totalBytes
                    ))
                    val key = progressNotificationKey(progress.bytesDownloaded, progress.totalBytes)
                    if (key != lastNotifiedKey) {
                        lastNotifiedKey = key
                        if (fgsActive) {
                            fgsActive = tryPromoteForeground(progress.bytesDownloaded, progress.totalBytes)
                            if (!fgsActive) {
                                nm?.notify(
                                    NOTIF_ID,
                                    buildProgressNotification(progress.bytesDownloaded, progress.totalBytes),
                                )
                            }
                        } else {
                            nm?.notify(
                                NOTIF_ID,
                                buildProgressNotification(progress.bytesDownloaded, progress.totalBytes),
                            )
                        }
                    }
                }
            }
            when (val t = terminal) {
                is DownloadProgress.Done -> {
                    postInstallReadyNotification(t.apkFile)
                    installReadyPosted = true
                    Result.success(workDataOf(
                        KEY_VERSION_CODE to update.versionCode,
                        KEY_VERSION_NAME to update.versionName
                    ))
                }
                is DownloadProgress.Failed -> {
                    // Checksum mismatch or invalid partial: downloader already wiped the
                    // corrupt file, so retry once cleanly before failing.
                    val isChecksumMismatch = t.message.startsWith("Checksum mismatch")
                    val isInvalidPartial = t.message.startsWith("Partial file invalid")
                    when {
                        isChecksumMismatch && runAttemptCount < 1 -> Result.retry()
                        isChecksumMismatch -> Result.failure(workDataOf(
                            KEY_FAILURE_MESSAGE to "Update file is corrupt — please report to the team"
                        ))
                        isInvalidPartial && runAttemptCount < 1 -> Result.retry()
                        isRetryableNetworkFailure(t.message) && runAttemptCount < MAX_NETWORK_RETRY_ATTEMPTS ->
                            Result.retry()
                        else -> Result.failure(workDataOf(KEY_FAILURE_MESSAGE to t.message))
                    }
                }
                is DownloadProgress.InProgress -> Result.failure(
                    workDataOf(KEY_FAILURE_MESSAGE to "Download ended without completion")
                )
            }
        } finally {
            if (!fgsActive && !installReadyPosted) {
                nm?.cancel(NOTIF_ID)
            }
        }
    }

    private suspend fun tryPromoteForeground(bytes: Long, total: Long): Boolean =
        tryPromoteForeground(TAG, buildForegroundInfo(bytes, total))

    private fun buildForegroundInfo(bytes: Long, total: Long): ForegroundInfo =
        dataSyncForegroundInfo(NOTIF_ID, buildProgressNotification(bytes, total))

    private fun buildProgressNotification(bytes: Long, total: Long): Notification {
        ensureChannel()
        val indeterminate = total <= 0L
        val percent = if (!indeterminate) ((bytes * 100) / total).toInt().coerceIn(0, 100) else 0
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading update")
            .setContentText(progressText(bytes, total))
            .setProgress(if (indeterminate) 0 else 100, percent, indeterminate)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun postInstallReadyNotification(apkFile: File) {
        ensureChannel()
        val uri: Uri = FileProvider.getUriForFile(context, apkInstaller.authority, apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // PendingIntent.getActivity from a notification tap qualifies for the
        // background-activity-launch exemption; broadcasts do not. Using the
        // activity PI lets the user install even when the app is backgrounded.
        val pendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_INSTALL,
            installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Update ready")
            .setContentText("Tap to install")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif)
    }

    private fun progressText(bytes: Long, total: Long): String {
        val mbDone = bytes / 1024 / 1024
        return if (total > 0) "$mbDone MB / ${total / 1024 / 1024} MB" else "$mbDone MB"
    }

    private fun ensureChannel() {
        if (channelCreated) return
        context.ensureLowImportanceChannel(CHANNEL_ID, "App updates")
        channelCreated = true
    }

    private fun friendlyMessage(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    companion object {
        private const val TAG = "ApkDownloadWorker"
        const val WORK_APK_DOWNLOAD = "apk_download"
        const val KEY_VERSION_CODE = "versionCode"
        const val KEY_VERSION_NAME = "versionName"
        const val KEY_APK_URL = "apkUrl"
        const val KEY_SHA256 = "sha256"
        const val KEY_BYTES = "bytes"
        const val KEY_TOTAL = "total"
        const val KEY_FAILURE_MESSAGE = "failureMessage"
        private const val CHANNEL_ID = "fire_stream_app_updates"
        private const val NOTIF_ID = 0xFC_5A_DF
        private const val REQUEST_INSTALL = 0xFC_5A_E0
        internal const val MAX_NETWORK_RETRY_ATTEMPTS = 3

        internal fun progressNotificationKey(bytes: Long, total: Long): String =
            if (total > 0L) "p:${((bytes * 100) / total).toInt().coerceIn(0, 100)}"
            else "mb:${bytes / (1024L * 1024L)}"

        internal fun isRetryableNetworkFailure(message: String): Boolean {
            if (message == "Invalid update manifest" || message == "Empty download response") {
                return false
            }
            if (message.startsWith("Checksum mismatch") || message.startsWith("Partial file invalid")) {
                return false
            }
            val httpMatch = Regex("""HTTP (\d{3})""").find(message)
            if (httpMatch != null) {
                val code = httpMatch.groupValues[1].toIntOrNull() ?: return false
                return code == 408 || code == 429 || code >= 500
            }
            return true
        }
    }
}
