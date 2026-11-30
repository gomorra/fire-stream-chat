package com.firestream.chat.data.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.firestream.chat.MainActivity
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.domain.model.UpdateCheckResult
import com.firestream.chat.domain.repository.AppUpdateRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first

/**
 * Periodic background check (24h cadence, scheduled in [com.firestream.chat.FireStreamApp]).
 * On finding a newer release, behavior forks on the `autoDownloadUpdates` opt-in:
 *
 * - **off (default):** posts a low-priority notification deep-linking to
 *   MainActivity; the user opens Settings → Check for updates to install.
 * - **on:** enqueues the APK download immediately (constrained to Wi-Fi via
 *   `unmeteredOnly`) and suppresses the "available" notification — [ApkDownloadWorker]
 *   surfaces its own progress and the single "ready to install" notification.
 *
 * Per the project's notification-only update UX: no start-up dialogs, no nag.
 * If the user dismisses the notification it's gone — a duplicate notification
 * may post on the next 24h tick, which is acceptable.
 */
@HiltWorker
class UpdateCheckWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val appUpdateRepository: AppUpdateRepository,
    private val preferencesDataStore: PreferencesDataStore
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val outcome = appUpdateRepository.checkForUpdate().getOrElse {
            return Result.retry()
        }
        if (outcome is UpdateCheckResult.Available) {
            if (preferencesDataStore.autoDownloadUpdatesFlow.first()) {
                // Enqueue only — ApkDownloadWorker runs independently, carries its
                // own UNMETERED constraint (defers if Wi-Fi drops rather than
                // falling to cellular), and posts its own progress + "ready to
                // install" notification. No "available" notification here.
                appUpdateRepository.downloadUpdate(outcome.update, unmeteredOnly = true)
            } else {
                postNotification(outcome.update.versionName)
            }
        }
        return Result.success()
    }

    private fun postNotification(versionName: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "App updates",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra("openSettings", true)
            putExtra("focusUpdate", true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIF_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("FireStream Chat $versionName available")
            .setContentText("Tap to download and install.")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("A new version is ready to install. Tap to download.")
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID, notification)
    }

    companion object {
        const val UNIQUE_NAME = "app_update_check"
        const val UNIQUE_PUSH_NAME = "app_update_check_push"
        const val PUSH_TYPE_APP_UPDATE = "app_update"
        const val PUSH_KEY_VERSION_CODE = "versionCode"
        private const val CHANNEL_ID = "fire_stream_app_updates"
        private const val NOTIF_ID = 0xFC_5A_DE

        /** Flavor-scoped FCM topic subscribed to on startup for instant release pokes. */
        fun topicForFlavor(flavor: String): String = "app_updates_$flavor"

        /**
         * Returns `true` when an FCM data payload is an `app_update` poke for a
         * version newer than [installedVersionCode] (or without a `versionCode` hint).
         * The worker still fetches and verifies the manifest from GitHub directly —
         * push payloads are never trusted for download URLs or hashes.
         */
        internal fun shouldTriggerCheckForPush(
            data: Map<String, String>,
            installedVersionCode: Int,
        ): Boolean {
            if (data["type"] != PUSH_TYPE_APP_UPDATE) return false
            val rawCode = data[PUSH_KEY_VERSION_CODE]?.trim()
            if (rawCode.isNullOrEmpty()) return true
            val remoteCode = rawCode.toIntOrNull() ?: return false
            return remoteCode > installedVersionCode
        }

        /**
         * Enqueues a one-time manifest check right after an `app_update` FCM push.
         * Uses `NetworkType.CONNECTED` because the JSON manifest is ~1 KB; if
         * auto-download is enabled, `UpdateCheckWorker` still constrains the APK
         * download itself to Wi-Fi (`UNMETERED`).
         */
        fun enqueuePushCheck(context: Context) {
            val request = OneTimeWorkRequestBuilder<UpdateCheckWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_PUSH_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
