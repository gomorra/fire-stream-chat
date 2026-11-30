package com.firestream.chat.data.util

import android.content.Context
import com.firestream.chat.di.DownloadClient
import com.firestream.chat.domain.model.AppUpdate
import com.firestream.chat.domain.repository.DownloadProgress
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLHandshakeException

/**
 * Streaming download of an APK to `cacheDir/apk_updates/`, with SHA-256
 * verified against the manifest. Emits [DownloadProgress.InProgress] roughly
 * every 64 KiB so the UI can render a progress bar; the final emission is
 * always either [DownloadProgress.Done] or [DownloadProgress.Failed].
 *
 * **Resumable.** If a partial file already exists for `update`, the next
 * call sends `Range: bytes=N-` and appends. The SHA-256 is seeded by
 * re-hashing the existing prefix. On `IOException` the partial file is
 * **kept** so the next attempt can pick up where it left off.
 *
 * The download directory is the cache dir so Android can reclaim space if
 * needed; on success the caller hands the file to the system installer
 * before it can be evicted.
 */
@Singleton
class ApkDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
    @DownloadClient private val okHttpClient: OkHttpClient
) {

    fun download(update: AppUpdate): Flow<DownloadProgress> = flow {
        val dir = File(context.cacheDir, APK_DIR).apply { mkdirs() }
        val target = File(dir, "firestream-v${update.versionName}-${update.versionCode}.apk")

        // Wipe stale APKs (other versions) but preserve the file we may resume into.
        dir.listFiles()?.forEach { f ->
            if (f != target) f.delete()
        }

        var resumeFrom = if (target.exists()) target.length() else 0L
        var digest = MessageDigest.getInstance("SHA-256")

        // If a file already exists on disk (partial or already-complete from an earlier
        // run), hash it once up front. If it already matches the expected SHA-256 we
        // short-circuit to Done without sending an HTTP Range request that would trigger
        // 416 Range Not Satisfiable and wipe the valid APK.
        if (resumeFrom > 0) {
            FileInputStream(target).use { existing ->
                val seedBuf = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = existing.read(seedBuf)
                    if (n == -1) break
                    digest.update(seedBuf, 0, n)
                }
            }
            val existingSha = (digest.clone() as MessageDigest).digest().toHexString()
            if (existingSha.equals(update.sha256, ignoreCase = true)) {
                emit(DownloadProgress.Done(target))
                return@flow
            }
        }

        val requestBuilder = Request.Builder().url(update.apkUrl)
        if (resumeFrom > 0) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
        }

        try {
            okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                // 416 — our partial file is longer than the remote object (or stale).
                // Wipe and tell the caller to retry cleanly from byte 0.
                if (response.code == 416) {
                    target.delete()
                    emit(DownloadProgress.Failed("Partial file invalid — please retry"))
                    return@flow
                }
                if (!response.isSuccessful) {
                    emit(DownloadProgress.Failed("Download failed: HTTP ${response.code}"))
                    return@flow
                }

                // Server returned 200 OK despite our Range header — start over from byte 0.
                if (resumeFrom > 0 && response.code == 200) {
                    target.delete()
                    resumeFrom = 0L
                    digest = MessageDigest.getInstance("SHA-256")
                }

                val body = response.body
                    ?: run {
                        emit(DownloadProgress.Failed("Empty download response"))
                        return@flow
                    }

                val remaining = body.contentLength().takeIf { it > 0 } ?: -1L
                val total = if (remaining > 0) resumeFrom + remaining else -1L

                var downloaded = resumeFrom
                var lastEmitted = downloaded
                if (resumeFrom > 0) {
                    emit(DownloadProgress.InProgress(downloaded, total))
                }

                val buffer = ByteArray(BUFFER_SIZE)
                body.byteStream().use { input ->
                    FileOutputStream(target, /* append = */ resumeFrom > 0).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastEmitted >= EMIT_INTERVAL_BYTES) {
                                emit(DownloadProgress.InProgress(downloaded, total))
                                lastEmitted = downloaded
                            }
                        }
                    }
                }

                val actualSha = digest.digest().toHexString()
                if (!actualSha.equals(update.sha256, ignoreCase = true)) {
                    // Almost certainly a stale partial from a different APK at this path.
                    // Wipe so the next attempt starts clean.
                    target.delete()
                    emit(DownloadProgress.Failed("Checksum mismatch — refusing to install"))
                    return@flow
                }
                emit(DownloadProgress.Done(target))
            }
        } catch (e: IOException) {
            // Keep the partial file — the next attempt will resume from where we stopped.
            emit(DownloadProgress.Failed(friendlyMessage(e)))
        }
    }.flowOn(Dispatchers.IO)

    private fun friendlyMessage(e: IOException): String = when (e) {
        is UnknownHostException -> "No internet connection"
        is SocketTimeoutException -> "Connection timed out — try again on Wi-Fi"
        is SSLHandshakeException -> "Couldn't verify update server"
        is EOFException -> "Connection dropped — please retry"
        is ProtocolException -> "Server returned malformed response"
        else -> e.message?.takeIf { it.isNotBlank() } ?: "Network error"
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }

    companion object {
        private const val APK_DIR = "apk_updates"
        private const val BUFFER_SIZE = 8 * 1024
        private const val EMIT_INTERVAL_BYTES = 64L * 1024
    }
}
