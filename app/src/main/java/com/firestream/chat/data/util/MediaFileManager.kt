// region: AGENT-NOTE
// Responsibility: Downloads, decrypts, persists, and migrates durable local chat
//   media files (MediaStore `Pictures/FireStream Images/`, private `filesDir/documents/`,
//   `filesDir/thumbs/`, and Downloads exports).
// Owns: `@MediaDownloadClient` HTTP transfers with `Range`-based resume via
//   `cacheDir/downloads/<id>.enc.part`, single-pass streaming decrypt into
//   `IS_PENDING = 1` MediaStore entries, per-key `inFlightDownloads` dedup with
//   stale-download cancellation on explicit manual retry (`forceRestart`), the
//   `downloadStates` (`StateFlow<Map<String, MediaDownloadState>>`) /
//   `activeStateOwners` state machine (throttled progress across `Range` resume,
//   error/retry/cancel transitions, excluding `thumb:*` transfers), and atomic
//   `saveLocalThumbnailBytes` writes to `filesDir/thumbs/`.
// Collaborators: MediaCrypto (chunked AES-256-GCM + SHA-256 verification),
//   DocumentFiles, StickerDownloads, LegacyMediaBackupFetcher, FireStreamApp
//   (24 h stale `.enc.part` cleanup on startup).
// Don't put here: Room persistence (MessageRepositoryImpl / MediaBackfillWorker),
//   auto-download preference policy (MessageRepositoryImpl / MediaBackfillScheduler).
// endregion

package com.firestream.chat.data.util

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.firestream.chat.data.backup.LegacyMediaBackupFetcher
import com.firestream.chat.data.crypto.MediaCrypto
import com.firestream.chat.data.crypto.MediaEncryptionParams
import com.firestream.chat.data.sticker.StickerDownloads
import com.firestream.chat.di.MediaDownloadClient
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.util.KlipyUrls
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaFileManager internal constructor(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val documentFiles: DocumentFiles,
    private val stickerDownloads: StickerDownloads,
    private val legacyMediaBackupFetcher: LegacyMediaBackupFetcher,
    private val clock: () -> Long,
    private val staleDownloadThresholdMs: Long,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        @MediaDownloadClient httpClient: OkHttpClient,
        documentFiles: DocumentFiles,
        stickerDownloads: StickerDownloads,
        legacyMediaBackupFetcher: LegacyMediaBackupFetcher,
    ) : this(
        context = context,
        httpClient = httpClient,
        documentFiles = documentFiles,
        stickerDownloads = stickerDownloads,
        legacyMediaBackupFetcher = legacyMediaBackupFetcher,
        clock = System::currentTimeMillis,
        staleDownloadThresholdMs = STALE_DOWNLOAD_THRESHOLD_MS,
    )

    internal class HttpStatusException(val code: Int, message: String) : IOException(message) {
        val isPermanent: Boolean get() = code in PERMANENT_HTTP_CODES
    }

    private class InFlightDownload(
        val deferred: CompletableDeferred<File>,
        val job: Job,
        private val clock: () -> Long,
        private val onProgress: ((Float) -> Unit)? = null,
    ) {
        @Volatile
        var lastProgressAtMs: Long = clock()
            private set

        private var lastEmittedProgress: Float = -1f
        private var lastEmittedAtMs: Long = 0L

        @Volatile
        private var activeCall: Call? = null

        @Volatile
        private var cancelled = false

        @Volatile
        var wasReplaced = false
            private set

        fun attachCall(call: Call) {
            activeCall = call
            if (cancelled) call.cancel()
        }

        fun markProgress() {
            lastProgressAtMs = clock()
        }

        fun markByteProgress(transferredBytes: Long, totalBytes: Long?) {
            val now = clock()
            lastProgressAtMs = now
            if (totalBytes == null || totalBytes <= 0L) return
            val progress = (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            if (lastEmittedProgress < 0f ||
                progress - lastEmittedProgress >= PROGRESS_MIN_DELTA ||
                now - lastEmittedAtMs >= PROGRESS_MIN_INTERVAL_MS ||
                progress >= 1f
            ) {
                lastEmittedProgress = progress
                lastEmittedAtMs = now
                onProgress?.invoke(progress)
            }
        }

        fun isStale(thresholdMs: Long): Boolean = clock() - lastProgressAtMs >= thresholdMs

        fun cancelCall() {
            cancelled = true
            activeCall?.cancel()
        }

        fun replaceAndCancel() {
            wasReplaced = true
            cancelled = true
            activeCall?.cancel()
            job.cancel()
        }
    }

    private class EncPartLock {
        val mutex = Mutex()
        var users = 0
    }

    private val inFlightDownloads = ConcurrentHashMap<String, InFlightDownload>()
    private val encPartLocks = HashMap<String, EncPartLock>()
    private val downloadStateLock = Any()
    private val activeStateOwners = HashMap<String, InFlightDownload>()
    private val _downloadStates = MutableStateFlow<Map<String, MediaDownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, MediaDownloadState>> = _downloadStates.asStateFlow()

    internal fun clearDownloadState(messageId: String) {
        synchronized(downloadStateLock) {
            if (activeStateOwners[messageId] == null && _downloadStates.value.containsKey(messageId)) {
                _downloadStates.update { it - messageId }
            }
        }
    }

    @Suppress("DEPRECATION")
    private val mediaRoot: File by lazy {
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            MEDIA_FOLDER
        )
    }

    fun getLocalFile(chatId: String, messageId: String, extension: String): File {
        return File(mediaRoot, "$messageId.${normalizeExtension(extension)}")
    }

    fun fileExists(chatId: String, messageId: String, extension: String): Boolean {
        return getLocalFile(chatId, messageId, extension).exists()
    }

    /** Whether [file] is one of the copies this manager keeps — the durable local file of a sent or received message. */
    fun isManagedFile(file: File): Boolean = file.parentFile == mediaRoot

    suspend fun downloadAndSave(
        chatId: String,
        messageId: String,
        mediaUrl: String,
        forceRestart: Boolean = false,
    ): File = downloadAndSaveWithBackupId(
        chatId = chatId,
        messageId = messageId,
        mediaUrl = mediaUrl,
        backupMessageId = messageId,
        forceRestart = forceRestart,
    )

    private suspend fun downloadAndSaveWithBackupId(
        chatId: String,
        messageId: String,
        mediaUrl: String,
        backupMessageId: String,
        forceRestart: Boolean = false,
    ): File =
        withContext(Dispatchers.IO) {
            if (isEncryptedBlobUrl(mediaUrl)) {
                throw SecurityException("Refusing to download encrypted blob without decryption parameters: $messageId")
            }
            check(!KlipyUrls.isMedia(mediaUrl)) { "This picture is shown from KLIPY and can't be saved" }
            val extension = extractExtension(mediaUrl)
            val localFile = getLocalFile(chatId, messageId, extension)
            if (isReadableFile(localFile)) {
                clearDownloadState(messageId)
                return@withContext localFile
            }
            deduplicated(messageId, forceRestart = forceRestart) { flight ->
                if (isReadableFile(localFile)) return@deduplicated localFile
                try {
                    fetch(mediaUrl, flight) { input, totalBytes ->
                        writeViaMediaStore(localFile.name, mimeFromExtension(extension)) { output ->
                            copyWithProgress(input, output, flight, initialBytes = 0L, totalBytes = totalBytes)
                        }
                    }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    currentCoroutineContext().ensureActive()
                    if (flight.wasReplaced) throw CancellationException("Stalled download replaced")
                    val decPart = File.createTempFile("legacy_dec_${messageId}_", ".$extension", context.cacheDir)
                    try {
                        if (!legacyMediaBackupFetcher.downloadAndDecrypt(backupMessageId, decPart)) {
                            throw e
                        }
                        decPart.inputStream().use { input ->
                            writeViaMediaStore(localFile.name, mimeFromExtension(extension), input)
                        }
                    } finally {
                        decPart.delete()
                    }
                }
                localFile
            }
        }

    private val thumbsDir: File
        get() = File(context.filesDir, THUMBS_FOLDER).apply { mkdirs() }

    private val downloadsDir: File
        get() = File(context.cacheDir, DOWNLOADS_FOLDER).apply { mkdirs() }

    internal fun encPartFile(key: String): File =
        File(downloadsDir, "${sanitizeId(key)}.enc.part")

    fun getLocalThumbFile(messageId: String): File = File(thumbsDir, "$messageId.jpg")

    /** Copies a freshly extracted plaintext video thumbnail to `filesDir/thumbs/{messageId}.jpg`. */
    suspend fun saveLocalThumbnail(messageId: String, sourceFile: File): File =
        withContext(Dispatchers.IO) {
            val target = getLocalThumbFile(messageId)
            val partial = File.createTempFile("${target.name}.", ".part", target.parentFile)
            try {
                sourceFile.inputStream().use { input ->
                    partial.outputStream().use { output -> input.copyTo(output) }
                }
                if (!partial.renameTo(target)) throw IOException("Cannot save thumbnail for $messageId")
            } finally {
                partial.delete()
            }
            target
        }

    /** Writes raw thumbnail bytes atomically (`.part` -> rename) to `filesDir/thumbs/{messageId}.jpg`. */
    suspend fun saveLocalThumbnailBytes(messageId: String, bytes: ByteArray): File =
        withContext(Dispatchers.IO) {
            val target = getLocalThumbFile(messageId)
            val partial = File.createTempFile("${target.name}.", ".part", target.parentFile)
            try {
                partial.writeBytes(bytes)
                if (!partial.renameTo(target)) throw IOException("Cannot save thumbnail for $messageId")
            } finally {
                partial.delete()
            }
            target
        }

    /**
     * Downloads an AES-256-GCM encrypted video thumbnail `.enc` blob, verifies
     * its SHA-256 digest and GCM tags, and writes the decrypted JPEG to
     * `filesDir/thumbs/{messageId}.jpg`.
     */
    suspend fun downloadEncryptedThumbnail(
        messageId: String,
        thumbnailUrl: String,
        encryption: MediaEncryptionParams,
        forceRestart: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        val target = getLocalThumbFile(messageId)
        if (target.exists()) return@withContext target
        deduplicated("thumb:$messageId", forceRestart = forceRestart, trackState = false) { flight ->
            if (target.exists()) return@deduplicated target
            withEncPartFile("thumb_$messageId", flight) { encPart, isShared ->
                fetchToResumableFile(thumbnailUrl, encPart, flight)
                decryptAndCleanupEncPart(encPart, isShared, flight) {
                    MediaCrypto.decryptFile(encPart, target, encryption.key, encryption.iv, encryption.sha256)
                }
                target
            }
        }
    }

    /**
     * Convenience wrapper over [downloadFor] that resolves [message]'s
     * encryption metadata (`mediaKey`/`mediaIv`/`mediaSha256`) inside the data
     * layer so UI ViewModels never import crypto types directly.
     */
    suspend fun downloadForMessage(
        message: Message,
        overrideId: String? = null,
        forceRestart: Boolean = false,
    ): File? {
        val url = message.mediaUrl ?: return null
        val encryption = MediaEncryptionParams.resolve(message.mediaKey, message.mediaIv, message.mediaSha256)
        return downloadForInternal(
            chatId = message.chatId,
            messageId = overrideId ?: message.id,
            type = message.type,
            mediaUrl = url,
            fileName = message.fileName,
            mimeType = message.mimeType,
            stickerId = message.stickerId,
            encryption = encryption,
            backupMessageId = message.id,
            forceRestart = forceRestart,
        )
    }

    /**
     * Downloads a message's media to where its [type] keeps it. The one router,
     * so the auto-download, the chat-open scan and the backfill agree:
     *
     * - A DOCUMENT, GIF, or VOICE goes into the app's documents directory
     *   ([DocumentFiles]) with plain file IO. The MediaStore image collection
     *   refuses a non-image type, and a GIF must not reach the gallery.
     * - A STICKER goes into the sticker directory, checked against [stickerId]
     *   ([StickerDownloads]).
     * - IMAGE and VIDEO go through MediaStore (`downloadAndSave` or
     *   `downloadAndDecryptToMediaStore` when [encryption] is non-null).
     *
     * When [encryption] is provided, the `.enc` blob is decrypted and verified
     * (GCM tags + SHA-256) before being written to its final destination, and
     * local extensions come from [fileName]/[mimeType]/[type] (never `.enc`).
     * Passing `encryption == null` for a `.enc` URL is refused.
     *
     * Returns `null` for a sticker that is refused, and for a url on Klipy's
     * media hosts, whatever the type: Klipy's media is not copied. The message
     * keeps rendering from its url and gets no local file. A failed download
     * throws.
     */
    suspend fun downloadFor(
        chatId: String,
        messageId: String,
        type: MessageType,
        mediaUrl: String,
        fileName: String?,
        mimeType: String?,
        stickerId: String?,
        encryption: MediaEncryptionParams? = null,
        forceRestart: Boolean = false,
    ): File? = downloadForInternal(
        chatId = chatId,
        messageId = messageId,
        type = type,
        mediaUrl = mediaUrl,
        fileName = fileName,
        mimeType = mimeType,
        stickerId = stickerId,
        encryption = encryption,
        backupMessageId = messageId,
        forceRestart = forceRestart,
    )

    private suspend fun downloadForInternal(
        chatId: String,
        messageId: String,
        type: MessageType,
        mediaUrl: String,
        fileName: String?,
        mimeType: String?,
        stickerId: String?,
        encryption: MediaEncryptionParams?,
        backupMessageId: String,
        forceRestart: Boolean,
    ): File? = when {
        KlipyUrls.isMedia(mediaUrl) -> null
        type == MessageType.STICKER -> stickerDownloads.ensureLocal(stickerId, mediaUrl)
        encryption != null -> downloadEncryptedFor(
            chatId, messageId, type, mediaUrl, fileName, mimeType, encryption, forceRestart,
        )
        isEncryptedBlobUrl(mediaUrl) ->
            throw SecurityException("Refusing to download encrypted blob without decryption parameters: $messageId")
        type == MessageType.DOCUMENT || type == MessageType.GIF ->
            downloadToFile(
                messageId,
                mediaUrl,
                documentFiles.fileFor(messageId, fileName, mimeType, mediaUrl),
                backupMessageId,
                forceRestart,
            )
        type == MessageType.VOICE ->
            downloadToFile(
                messageId,
                mediaUrl,
                documentFiles.fileFor(messageId, fileName, mimeType ?: "audio/aac", mediaUrl),
                backupMessageId,
                forceRestart,
            )
        else -> downloadAndSaveWithBackupId(chatId, messageId, mediaUrl, backupMessageId, forceRestart)
    }

    private fun isEncryptedBlobUrl(mediaUrl: String): Boolean =
        mediaUrl.substringBefore("?").substringBefore("#").lowercase().endsWith(".enc")

    private suspend fun downloadEncryptedFor(
        chatId: String,
        messageId: String,
        type: MessageType,
        mediaUrl: String,
        fileName: String?,
        mimeType: String?,
        encryption: MediaEncryptionParams,
        forceRestart: Boolean,
    ): File = when (type) {
        MessageType.DOCUMENT, MessageType.GIF -> {
            // Never pass `.enc` mediaUrl as extension hint for encrypted blobs.
            val target = documentFiles.fileFor(messageId, fileName, mimeType, mediaUrl = null)
            downloadEncryptedToFile(messageId, mediaUrl, target, encryption, forceRestart)
        }
        MessageType.VOICE -> {
            val target = documentFiles.fileFor(messageId, fileName, mimeType ?: "audio/aac", mediaUrl = null)
            downloadEncryptedToFile(messageId, mediaUrl, target, encryption, forceRestart)
        }
        else -> {
            val ext = extensionForEncryptedMedia(type, mimeType)
            downloadAndDecryptToMediaStore(chatId, messageId, mediaUrl, ext, encryption, forceRestart)
        }
    }

    private fun extensionForEncryptedMedia(type: MessageType, mimeType: String?): String = when (type) {
        MessageType.VIDEO -> "mp4"
        MessageType.IMAGE -> when (mimeType?.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> "jpg"
        }
        else -> DocumentFiles.extensionFor(fileName = null, mimeType = mimeType, mediaUrl = null)
    }

    private suspend fun downloadEncryptedToFile(
        messageId: String,
        mediaUrl: String,
        target: File,
        encryption: MediaEncryptionParams,
        forceRestart: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        if (target.exists()) {
            clearDownloadState(messageId)
            return@withContext target
        }
        deduplicated(messageId, forceRestart = forceRestart) { flight ->
            if (target.exists()) return@deduplicated target
            withEncPartFile(messageId, flight) { encPart, isShared ->
                fetchToResumableFile(mediaUrl, encPart, flight)
                decryptAndCleanupEncPart(encPart, isShared, flight) {
                    MediaCrypto.decryptFile(encPart, target, encryption.key, encryption.iv, encryption.sha256)
                }
                target
            }
        }
    }

    /**
     * Resumably downloads an encrypted blob into `cacheDir/downloads/<id>.enc.part`
     * and streams decryption in a single pass straight into MediaStore's
     * `IS_PENDING = 1` output stream (no intermediate `.dec` temp file). Any GCM
     * tag or SHA-256 verification failure deletes the pending MediaStore row and
     * removes the corrupt `.enc.part`; transient network errors keep `.enc.part`
     * so retries resume with HTTP `Range`.
     */
    private suspend fun downloadAndDecryptToMediaStore(
        chatId: String,
        messageId: String,
        mediaUrl: String,
        extension: String,
        encryption: MediaEncryptionParams,
        forceRestart: Boolean = false,
    ): File = withContext(Dispatchers.IO) {
        val localFile = getLocalFile(chatId, messageId, extension)
        if (isReadableFile(localFile)) {
            clearDownloadState(messageId)
            return@withContext localFile
        }
        deduplicated(messageId, forceRestart = forceRestart) { flight ->
            if (isReadableFile(localFile)) return@deduplicated localFile
            withEncPartFile(messageId, flight) { encPart, isShared ->
                fetchToResumableFile(mediaUrl, encPart, flight)
                decryptAndCleanupEncPart(encPart, isShared, flight) {
                    encPart.inputStream().use { input ->
                        writeViaMediaStore(localFile.name, mimeFromExtension(extension)) { output ->
                            MediaCrypto.decryptStream(input, output, encryption.key, encryption.iv, encryption.sha256)
                        }
                    }
                }
                localFile
            }
        }
    }

    /** Downloads [mediaUrl] into [target] through a `.part` sibling, so a cut-off download never looks finished. */
    private suspend fun downloadToFile(
        messageId: String,
        mediaUrl: String,
        target: File,
        backupMessageId: String = messageId,
        forceRestart: Boolean = false,
    ): File =
        withContext(Dispatchers.IO) {
            check(!KlipyUrls.isMedia(mediaUrl)) { "This picture is shown from KLIPY and can't be saved" }
            if (isReadableFile(target)) {
                clearDownloadState(messageId)
                return@withContext target
            }
            deduplicated(messageId, forceRestart = forceRestart) { flight ->
                if (isReadableFile(target)) return@deduplicated target
                target.parentFile?.mkdirs()
                val partialPrefix = "${target.name}.".let { if (it.length < 3) it.padEnd(3, '_') else it }
                val partial = File.createTempFile(partialPrefix, ".part", target.parentFile)
                try {
                    try {
                        fetch(mediaUrl, flight) { input, totalBytes ->
                            partial.outputStream().use { output ->
                                copyWithProgress(input, output, flight, initialBytes = 0L, totalBytes = totalBytes)
                            }
                        }
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        currentCoroutineContext().ensureActive()
                        if (flight.wasReplaced) throw CancellationException("Stalled download replaced")
                        partial.delete()
                        if (!legacyMediaBackupFetcher.downloadAndDecrypt(backupMessageId, partial)) {
                            throw e
                        }
                    }
                    if (!partial.renameTo(target)) throw IOException("Cannot finish download of $messageId")
                } finally {
                    partial.delete()
                }
                target
            }
        }

    private fun isReadableFile(file: File): Boolean =
        file.exists() && file.isFile && file.canRead() &&
            runCatching { file.inputStream().use { true } }.getOrDefault(false)

    /**
     * Runs [download] for [key] unless one is already in flight, in which case
     * its result is awaited instead — the auto-download, the chat-open scan and
     * the backfill can all reach the same message at once.
     *
     * When [forceRestart] is true (explicit user retry) and the in-flight
     * transfer has made no byte progress for [staleDownloadThresholdMs], the
     * stalled flight's OkHttp call and coroutine are cancelled and replaced.
     * Waiters never inherit an unrelated first caller's cancellation.
     */
    private suspend fun deduplicated(
        key: String,
        forceRestart: Boolean = false,
        trackState: Boolean = true,
        download: suspend (InFlightDownload) -> File,
    ): File {
        while (true) {
            currentCoroutineContext().ensureActive()
            val existing = inFlightDownloads[key]
            if (existing != null) {
                if (forceRestart && existing.isStale(staleDownloadThresholdMs)) {
                    if (inFlightDownloads.remove(key, existing)) {
                        existing.replaceAndCancel()
                        withTimeoutOrNull(STALE_CANCEL_WAIT_MS) { existing.job.join() }
                    }
                    continue
                }
                return try {
                    existing.deferred.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }

            val deferred = CompletableDeferred<File>()
            val flightJob = Job(currentCoroutineContext()[Job])
            lateinit var flight: InFlightDownload
            flight = InFlightDownload(
                deferred = deferred,
                job = flightJob,
                clock = clock,
                onProgress = if (trackState) { progress ->
                    synchronized(downloadStateLock) {
                        if (activeStateOwners[key] === flight) {
                            _downloadStates.update { it + (key to MediaDownloadState.Downloading(progress)) }
                        }
                    }
                } else null,
            )
            if (inFlightDownloads.putIfAbsent(key, flight) != null) {
                flightJob.complete()
                continue
            }
            if (trackState) {
                synchronized(downloadStateLock) {
                    activeStateOwners[key] = flight
                    _downloadStates.update { it + (key to MediaDownloadState.Downloading(null)) }
                }
            }

            try {
                val result = withContext(flightJob) {
                    coroutineScope {
                        // Trigger OkHttp Call.cancel() synchronously as soon as flightJob enters
                        // Cancelling state — Job.invokeOnCompletion(onCancelling = false) would wait
                        // until blocking call.execute()/read() already returned, deadlocking cancel.
                        val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                cont.invokeOnCancellation {
                                    if (flightJob.isCancelled) flight.cancelCall()
                                }
                            }
                        }
                        try {
                            download(flight)
                        } finally {
                            cancelWatcher.cancel()
                        }
                    }
                }
                if (trackState) {
                    synchronized(downloadStateLock) {
                        if (activeStateOwners.remove(key, flight)) {
                            _downloadStates.update { it - key }
                        }
                    }
                }
                inFlightDownloads.remove(key, flight)
                deferred.complete(result)
                return result
            } catch (t: Throwable) {
                inFlightDownloads.remove(key, flight)
                // OkHttp Call.cancel() aborts blocking execute()/read() with IOException("Canceled")
                // rather than CancellationException. When forceRestart replaced this stalled flight OR
                // the first caller itself was cancelled, complete the shared deferred with
                // CancellationException so active waiters never inherit a spurious IO failure and
                // instead loop to start/join a fresh download.
                if (flight.wasReplaced) {
                    if (trackState) {
                        synchronized(downloadStateLock) {
                            if (activeStateOwners.remove(key, flight)) {
                                _downloadStates.update { it - key }
                            }
                        }
                    }
                    deferred.completeExceptionally(CancellationException("Stalled download replaced"))
                    if (!currentCoroutineContext().isActive) {
                        throw CancellationException("Download cancelled", t)
                    }
                } else if (flightJob.isCancelled || t is CancellationException) {
                    if (trackState) {
                        synchronized(downloadStateLock) {
                            if (activeStateOwners.remove(key, flight)) {
                                _downloadStates.update { it - key }
                            }
                        }
                    }
                    val cancelEx = (t as? CancellationException)
                        ?: CancellationException("Download caller cancelled", t)
                    deferred.completeExceptionally(cancelEx)
                    throw cancelEx
                } else {
                    if (trackState) {
                        synchronized(downloadStateLock) {
                            if (activeStateOwners.remove(key, flight)) {
                                _downloadStates.update { it + (key to MediaDownloadState.Failed(t.message)) }
                            }
                        }
                    }
                    deferred.completeExceptionally(t)
                    throw t
                }
            } finally {
                if (trackState) {
                    synchronized(downloadStateLock) {
                        activeStateOwners.remove(key, flight)
                    }
                }
                inFlightDownloads.remove(key, flight)
                flightJob.complete()
            }
        }
    }

    private inline fun <T> withEncPartFile(
        partKey: String,
        flight: InFlightDownload,
        block: (encPart: File, isShared: Boolean) -> T,
    ): T {
        val lock = synchronized(encPartLocks) {
            encPartLocks.getOrPut(partKey) { EncPartLock() }.also { it.users++ }
        }
        val acquired = lock.mutex.tryLock(flight)
        var encPart: File? = null
        return try {
            encPart = if (acquired) {
                encPartFile(partKey)
            } else {
                val prefix = "${sanitizeId(partKey)}.".let { if (it.length < 3) it.padEnd(3, '_') else it }
                File.createTempFile(prefix, ".enc.part", downloadsDir)
            }
            block(encPart, acquired)
        } finally {
            if (!acquired) {
                encPart?.delete()
            } else {
                lock.mutex.unlock(flight)
            }
            synchronized(encPartLocks) {
                if (--lock.users == 0) encPartLocks.remove(partKey)
            }
        }
    }

    private inline fun <T> decryptAndCleanupEncPart(
        encPart: File,
        isShared: Boolean,
        flight: InFlightDownload,
        decrypt: () -> T,
    ): T {
        val result = try {
            decrypt()
        } catch (e: SecurityException) {
            if (isShared && !flight.wasReplaced) encPart.delete()
            throw e
        } catch (e: EOFException) {
            if (isShared && !flight.wasReplaced) encPart.delete()
            throw e
        }
        if (isShared && !flight.wasReplaced) encPart.delete()
        return result
    }

    /**
     * Resumable HTTP GET into [partFile]. Sends `Range: bytes=<len>-` when
     * [partFile] already holds partial bytes:
     * - `206 Partial Content`: appends to [partFile] (validating `Content-Range` start if present).
     * - `200 OK`: truncates and writes from byte 0.
     * - `416 Range Not Satisfiable`: deletes [partFile] and retries once from byte 0.
     * - Permanent HTTP errors (`401`/`403`/`404`/`410`): deletes [partFile] and throws [HttpStatusException].
     * - Transient I/O errors: preserves [partFile] so the next retry resumes where it left off.
     */
    private fun fetchToResumableFile(
        mediaUrl: String,
        partFile: File,
        flight: InFlightDownload?,
    ) {
        check(!KlipyUrls.isMedia(mediaUrl)) { "This picture is shown from KLIPY and can't be saved" }
        partFile.parentFile?.mkdirs()

        for (attempt in 0..1) {
            val existingBytes = if (partFile.exists() && partFile.isFile) partFile.length() else 0L
            val requestBuilder = Request.Builder().url(mediaUrl)
            if (existingBytes > 0L) {
                requestBuilder.header("Range", "bytes=$existingBytes-")
            }
            val call = httpClient.newCall(requestBuilder.build())
            flight?.attachCall(call)
            call.execute().use { response ->
                if (response.code == HTTP_RANGE_NOT_SATISFIABLE && existingBytes > 0L && attempt == 0) {
                    partFile.delete()
                    return@use
                }
                if (!response.isSuccessful) {
                    if (response.code in PERMANENT_HTTP_CODES) {
                        partFile.delete()
                    }
                    throw HttpStatusException(response.code, "Download failed: ${response.code}")
                }
                val append = if (response.code == HTTP_PARTIAL_CONTENT && existingBytes > 0L) {
                    val rangeStart = parseContentRangeStart(response.header("Content-Range"))
                    when {
                        rangeStart == null || rangeStart == existingBytes -> true
                        rangeStart == 0L -> false
                        attempt == 0 -> {
                            partFile.delete()
                            return@use
                        }
                        else -> {
                            partFile.delete()
                            throw IOException("Unexpected Content-Range start $rangeStart (expected $existingBytes)")
                        }
                    }
                } else {
                    false
                }
                val body = response.body ?: throw IOException("Empty response body")
                val initialBytes = if (append) existingBytes else 0L
                val totalBytes = if (append) {
                    parseContentRangeTotal(response.header("Content-Range"))
                        ?: body.contentLength().takeIf { it > 0L }?.let { existingBytes + it }
                } else {
                    body.contentLength().takeIf { it > 0L }
                }
                if (initialBytes > 0L && totalBytes != null) {
                    flight?.markByteProgress(initialBytes, totalBytes)
                }
                body.byteStream().use { input ->
                    FileOutputStream(partFile, append).use { output ->
                        copyWithProgress(input, output, flight, initialBytes = initialBytes, totalBytes = totalBytes)
                    }
                }
                return
            }
        }
        throw IOException("Download failed after range reset: $mediaUrl")
    }

    /**
     * GETs [mediaUrl] and hands the body to [write]; a non-2xx answer throws.
     * So does a url on Klipy's media hosts: every download here ends in a file,
     * and [downloadAndSave] is also called with a url straight from a screen.
     */
    private fun fetch(mediaUrl: String, flight: InFlightDownload?, write: (InputStream, Long?) -> Unit) {
        check(!KlipyUrls.isMedia(mediaUrl)) { "This picture is shown from KLIPY and can't be saved" }
        val request = Request.Builder().url(mediaUrl).build()
        val call = httpClient.newCall(request)
        flight?.attachCall(call)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw HttpStatusException(response.code, "Download failed: ${response.code}")
            }
            val body = response.body ?: throw IOException("Empty response body")
            val totalBytes = body.contentLength().takeIf { it > 0L }
            body.byteStream().use { input -> write(input, totalBytes) }
        }
    }

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        flight: InFlightDownload?,
        initialBytes: Long = 0L,
        totalBytes: Long? = null,
    ) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var transferred = initialBytes
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            if (n > 0) {
                output.write(buffer, 0, n)
                transferred += n
                flight?.markByteProgress(transferred, totalBytes)
            }
        }
        output.flush()
    }

    private fun parseContentRangeStart(header: String?): Long? {
        if (header == null || !header.startsWith("bytes ", ignoreCase = true)) return null
        val rangePart = header.substring(6).trim().substringBefore('/')
        return rangePart.substringBefore('-').toLongOrNull()
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header == null || !header.startsWith("bytes ", ignoreCase = true)) return null
        val totalPart = header.substringAfter('/', "").trim()
        return totalPart.toLongOrNull()?.takeIf { it > 0L }
    }

    private fun sanitizeId(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    suspend fun saveToDownloads(localFile: File, mimeType: String): Uri =
        withContext(Dispatchers.IO) {
            writeToDownloads(localFile.name, mimeType) { output ->
                localFile.inputStream().use { it.copyTo(output) }
            }
        }

    /**
     * Save an arbitrary readable [sourceUri] to Downloads under [displayName].
     *
     * The [File] overload above only reaches media we already own a local copy
     * of. A picked-but-unsent image is still a `content://` URI belonging to
     * the gallery provider, so downloading one from the send preview streams
     * straight from the resolver rather than staging a temp file first.
     */
    suspend fun saveToDownloads(sourceUri: Uri, mimeType: String, displayName: String): Uri =
        withContext(Dispatchers.IO) {
            writeToDownloads(displayName, mimeType) { output ->
                context.contentResolver.openInputStream(sourceUri)?.use { it.copyTo(output) }
                    ?: throw Exception("Failed to open source URI")
            }
        }

    /**
     * Creates the pending Downloads entry, lets [writeContent] fill it, then
     * publishes it. A half-written entry is deleted rather than left visible in
     * the user's Downloads as a zero-byte file.
     */
    private fun writeToDownloads(
        displayName: String,
        mimeType: String,
        writeContent: (OutputStream) -> Unit,
    ): Uri {
        // Copy to the user-visible Downloads folder via MediaStore (API 29+).
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: throw Exception("Failed to create MediaStore entry")

        try {
            resolver.openOutputStream(uri)?.use(writeContent)
                ?: throw Exception("Failed to open output stream")

            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }

        return uri
    }

    suspend fun copyToLocal(chatId: String, messageId: String, sourceUri: Uri, extension: String): File =
        withContext(Dispatchers.IO) {
            val localFile = getLocalFile(chatId, messageId, extension)
            if (localFile.exists()) return@withContext localFile

            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: throw Exception("Failed to open source URI")
            inputStream.use { input ->
                writeViaMediaStore(localFile.name, mimeFromExtension(extension), input)
            }
            localFile
        }

    /**
     * Write content to Pictures/FireStream Images/ via MediaStore.
     * The file is owned by our app (readable via File API) and indexed by Google Photos.
     */
    private fun writeViaMediaStore(
        displayName: String,
        mimeType: String,
        inputStream: InputStream,
    ) = writeViaMediaStore(displayName, mimeType) { output ->
        inputStream.copyTo(output)
    }

    private fun writeViaMediaStore(
        displayName: String,
        mimeType: String,
        writeContent: (OutputStream) -> Unit,
    ) {
        val relativePath = "${Environment.DIRECTORY_PICTURES}/$MEDIA_FOLDER"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val collection = if (mimeType.startsWith("video/")) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)
            ?: throw Exception("Failed to create MediaStore entry")

        try {
            resolver.openOutputStream(uri)?.use(writeContent)
                ?: throw Exception("Failed to open output stream")

            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    /**
     * Migrate files from old storage locations to Pictures/FireStream/.
     * Handles both filesDir/media/ (old internal) and Android/media/ (old external).
     */
    suspend fun migrateOldStorage(): Int = withContext(Dispatchers.IO) {
        var moved = 0
        // Old location 1: filesDir/media/
        moved += migrateDirectory(File(context.filesDir, "media"))
        // Old location 2: Android/media/com.firestream.chat/
        val oldExternal = context.externalMediaDirs?.firstOrNull()
        if (oldExternal != null) moved += migrateDirectory(oldExternal)
        moved
    }

    private suspend fun migrateDirectory(root: File): Int {
        if (!root.exists()) return 0

        var moved = 0
        // The old Android/media root also holds the old avatar cache, which is not a chat
        // folder. Moving it would publish every avatar in the Pictures folder.
        val chatDirs = root.listFiles()
            ?.filter { it.isDirectory && it.name != ProfileImageManager.PROFILE_FOLDER }
            ?: return 0

        for (chatDir in chatDirs) {
            val chatId = chatDir.name
            val files = chatDir.listFiles() ?: continue
            for (oldFile in files) {
                val newFile = getLocalFile(chatId, oldFile.nameWithoutExtension, oldFile.extension)
                if (!newFile.exists()) {
                    oldFile.inputStream().use { input ->
                        writeViaMediaStore(newFile.name, mimeFromExtension(oldFile.extension), input)
                    }
                }
                oldFile.delete()
                moved++
            }
        }

        // Clean up
        chatDirs.forEach { it.deleteRecursively() }
        if (root.listFiles()?.isEmpty() == true) root.delete()

        return moved
    }

    private fun extractExtension(url: String): String {
        val path = url.substringBefore("?").substringBefore("#")
        val ext = path.substringAfterLast(".", "")
        return normalizeExtension(if (ext.length in 1..5) ext else "jpg")
    }

    private fun normalizeExtension(ext: String): String = when (val lower = ext.lowercase()) {
        "jpeg" -> "jpg"
        "tiff" -> "tif"
        "mpeg" -> "mpg"
        else -> lower
    }

    companion object {
        private const val MEDIA_FOLDER = "FireStream Images"
        private const val THUMBS_FOLDER = "thumbs"
        internal const val DOWNLOADS_FOLDER = "downloads"
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private val PERMANENT_HTTP_CODES = setOf(401, 403, 404, 410)
        const val STALE_DOWNLOAD_THRESHOLD_MS = 10_000L
        private const val STALE_CANCEL_WAIT_MS = 500L
        private val STALE_PART_MAX_AGE_MS = TimeUnit.HOURS.toMillis(24)
        private const val PROGRESS_MIN_DELTA = 0.02f
        private const val PROGRESS_MIN_INTERVAL_MS = 100L

        /** Sweeps abandoned partial download files older than [maxAgeMs] from `cacheDir/downloads/`. */
        fun cleanStaleDownloads(
            cacheDir: File,
            maxAgeMs: Long = STALE_PART_MAX_AGE_MS,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            val downloadsDir = File(cacheDir, DOWNLOADS_FOLDER)
            if (!downloadsDir.exists()) return
            val cutoff = nowMs - maxAgeMs
            downloadsDir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < cutoff) file.delete()
            }
        }
    }

    private fun mimeFromExtension(ext: String): String = when (normalizeExtension(ext)) {
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }
}
