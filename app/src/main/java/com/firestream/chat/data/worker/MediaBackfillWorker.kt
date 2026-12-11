package com.firestream.chat.data.worker

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.firestream.chat.data.crypto.MediaEncryptionParams
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.data.util.parseMessageType
import com.firestream.chat.data.util.rethrowIfCancellation
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first

@HiltWorker
class MediaBackfillWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val messageDao: MessageDao,
    private val mediaFileManager: MediaFileManager,
    private val preferencesDataStore: PreferencesDataStore,
    private val connectivityManager: ConnectivityManager
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        val isRetryOnly = inputData.getBoolean(KEY_RETRY_ONLY, false)

        if (!isManual) {
            when (preferencesDataStore.autoDownloadFlow.first()) {
                AutoDownloadOption.NEVER -> return Result.success()
                AutoDownloadOption.WIFI_ONLY -> if (!isOnWifi()) return Result.success()
                AutoDownloadOption.ALWAYS -> Unit
            }
        }

        // Skip legacy migration and full-DB File.exists() sweep on expedited retry /
        // push-triggered runs so newly received photos start downloading immediately.
        if (!isRetryOnly || isManual) {
            // Migrate files from old storage locations to Pictures/FireStream Images/
            val migrated = mediaFileManager.migrateOldStorage()
            if (migrated > 0) {
                val allMedia = messageDao.getAllMediaMessages()
                for (msg in allMedia) {
                    val oldUri = msg.localUri ?: continue
                    val ext = oldUri.substringAfterLast(".", "jpg")
                    val newFile = mediaFileManager.getLocalFile(msg.chatId, msg.id, ext)
                    if (newFile.exists() && newFile.absolutePath != oldUri) {
                        messageDao.updateLocalUri(msg.id, newFile.absolutePath)
                    }
                }
            }

            // Clear stale localUri values where file no longer exists. Asked once per
            // path: every message that points at one sticker shares its file.
            val exists = HashMap<String, Boolean>()
            for (msg in messageDao.getAllMediaMessages()) {
                val uri = msg.localUri ?: continue
                if (!exists.getOrPut(uri) { java.io.File(uri).exists() }) {
                    messageDao.updateLocalUri(msg.id, null)
                }
            }
        }

        val messages = messageDao.getMessagesWithoutLocalMedia()
        val missingThumbs = messageDao.getMessagesWithoutLocalThumb()
        val total = messages.size + missingThumbs.size
        if (total == 0) return Result.success()

        var done = 0
        var transientFailures = 0
        for (msg in messages) {
            try {
                val encryption = MediaEncryptionParams.resolve(msg.mediaKey, msg.mediaIv, msg.mediaSha256)
                // null: a sticker that was refused. It keeps rendering from its url.
                mediaFileManager.downloadFor(
                    msg.chatId, msg.id, parseMessageType(msg.type), msg.mediaUrl!!, msg.fileName, msg.mimeType, msg.stickerId,
                    encryption = encryption,
                )?.let { messageDao.updateLocalUri(msg.id, it.absolutePath) }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (isTransientFailure(e)) transientFailures++
            }
            done++
            setProgress(workDataOf("done" to done, "total" to total))
        }
        for (msg in missingThumbs) {
            try {
                val thumbUrl = msg.mediaThumbnailUrl ?: continue
                val enc = MediaEncryptionParams.resolve(msg.thumbKey, msg.thumbIv, msg.thumbSha256) ?: continue
                val thumbFile = mediaFileManager.downloadEncryptedThumbnail(msg.id, thumbUrl, enc)
                messageDao.updateLocalThumbUri(msg.id, thumbFile.absolutePath)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (isTransientFailure(e)) transientFailures++
            }
            done++
            setProgress(workDataOf("done" to done, "total" to total))
        }
        if (transientFailures > 0 && runAttemptCount < MAX_RETRY_ATTEMPTS) {
            return Result.retry()
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        context.ensureLowImportanceChannel(CHANNEL_ID, "Media downloads")
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading media")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
        return dataSyncForegroundInfo(NOTIF_ID, notification)
    }

    private fun isTransientFailure(e: Exception): Boolean = when (e) {
        is SecurityException -> false
        is IllegalStateException -> false
        is MediaFileManager.HttpStatusException -> !e.isPermanent
        else -> true
    }

    private fun isOnWifi(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    companion object {
        /** Input flag of a run the user asked for: skips the auto-download preference gate. */
        const val KEY_MANUAL = "manual"
        /** Input flag of an expedited retry / push run: skips migration and full-DB File.exists() audit. */
        const val KEY_RETRY_ONLY = "retry_only"
        /** Maximum WorkManager retry attempts before letting the periodic sweep / next chat open take over. */
        const val MAX_RETRY_ATTEMPTS = 5
        private const val CHANNEL_ID = "fire_stream_media_download"
        private const val NOTIF_ID = 0xFC_5A_E2
    }
}
