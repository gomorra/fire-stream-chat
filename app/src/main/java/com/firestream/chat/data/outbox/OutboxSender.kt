// region: AGENT-NOTE
// Responsibility: Delivers one own message that is already a Room row to the
//   backend — compress / transcode, video thumbnail, upload, encrypt once, the
//   write, the SENT transaction and the chat preview. Reads the row and skips
//   every step it already records, so a first attempt and a retry run the same
//   code. Which file the media dir keeps for an image — the encoding, or under
//   "Keep Original Images" the input — is decided here too, and so is moving an
//   uploaded document's or GIF's staged copy into the documents dir, so the
//   sender keeps a file to open (keepDocument). A sticker uploads nothing of its
//   own: its url comes from the library row, or from the one shared object
//   (withStickerUrl). Covers TEXT, IMAGE, VIDEO, DOCUMENT, VOICE, LOCATION,
//   STICKER, GIF (SENDABLE_TYPES), and the tombstone of a row deleted while it
//   was queued.
// Owns: uploadProgress (MessageRepository re-exposes it); the outbox columns on
//   MessageEntity — the attempt count, the stored ciphertext — and the if-absent
//   decision the count drives; one in-process lock per message id, so a REPLACE
//   retry never overlaps the attempt it replaces, and the job is decided under it.
//   Cites "Sends are idempotent by client id and drained by OutboxWorker"
//   (docs/PATTERNS.md).
// Collaborators: OutboxWorker (only caller — one run per attempt, online by
//   constraint), MessageWriter, MessageDao, ChatDao, MessageSource, StorageSource,
//   OutboxFiles, ImageCompressor, VideoTranscoder, MediaFileManager,
//   MediaUploadLimiter (process-wide upload concurrency cap),
//   PreferencesDataStore, DocumentFiles, StickerUploads (the lock per sticker
//   and the write of `stickers.remoteUrl`, shared with the pack backup).
// Don't put here: validation, the optimistic insert, staging the input, the
//   block check and FAILED marking — they stay in MessageRepositoryImpl and
//   OutboxWorker, where a definite block and an unanswerable block check part
//   ways (docs/plans/offline-outbox.md §2.5). The encrypt-or-plaintext
//   decision — MessageWriter. No local Semaphore of its own — processing uses
//   MediaProcessingLimiter and uploads use MediaUploadLimiter.
// endregion

package com.firestream.chat.data.outbox

import android.net.Uri
import com.firestream.chat.data.crypto.EncryptedMessage
import com.firestream.chat.data.crypto.MediaCipherInfo
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.ChatDao
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.local.entity.MessageRecord
import com.firestream.chat.data.remote.source.MessageSource
import com.firestream.chat.data.remote.source.StorageSource
import com.firestream.chat.data.sticker.StickerFiles
import com.firestream.chat.data.sticker.StickerUploads
import com.firestream.chat.data.util.DocumentFiles
import com.firestream.chat.data.util.ImageCompressor
import com.firestream.chat.data.util.KeyedMutex
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.data.util.MediaUploadLimiter
import com.firestream.chat.data.util.VideoTranscoder
import com.firestream.chat.data.util.rethrowIfCancellation
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.util.FileKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Types the pipeline re-encodes into a media file the app writes itself. */
private val LOCAL_FILE_TYPES = setOf(MessageType.IMAGE, MessageType.VIDEO)
private const val VOICE_MIME_TYPE = "audio/aac"
private const val FALLBACK_MIME_TYPE = "application/octet-stream"

/** What an IMAGE (and a video thumbnail) or a VIDEO is re-encoded to — the one owner of the jpg/mp4 rule. */
private enum class LocalFormat(val extension: String, val mimeType: String) {
    JPEG("jpg", "image/jpeg"),
    MP4("mp4", "video/mp4");

    companion object {
        fun of(type: MessageType) = if (type == MessageType.VIDEO) MP4 else JPEG
    }
}

/** An encoder's output in cacheDir, with the dimensions (and duration) the row needs from it. */
private class Encoded(
    val file: File,
    val width: Int,
    val height: Int,
    val durationSec: Int?,
    val mimeType: String,
)

/** Output of [OutboxSender.prepareMedia]: the ready row plus an optional staged original to copy concurrently with send. */
private data class PreparedMedia(
    val row: Message,
    val pendingOriginalCopy: Uri? = null,
)

/**
 * Sends an own message row the repository has inserted, or flipped back to
 * SENDING for a retry, and has staged the input of.
 *
 * Each step writes its result back to the row before the next one starts, and
 * is skipped when the row already carries it:
 *
 * | Step | Skipped when | Persists |
 * |---|---|---|
 * | — | — | `outboxAttempts + 1`, before anything else |
 * | compress (IMAGE) / transcode (VIDEO) | `mediaWidth != null` | `localUri`, dimensions, `duration` |
 * | image bounds (GIF) | `mediaWidth != null` | dimensions |
 * | video thumbnail | `mediaThumbnailUrl != null` | `mediaThumbnailUrl` |
 * | upload (media, VOICE, GIF) | `mediaUrl != null` | `mediaUrl` |
 * | sticker url (STICKER): the library row's, else look up, else upload | `mediaUrl != null` | `mediaUrl`, and `stickers.remoteUrl` |
 * | encrypt (1:1, release) | `outboxCiphertext != null` and the peer's identity is unchanged | `outboxCiphertext`, `outboxSignalType`, `outboxPeerIdentity` |
 * | message write | — | status SENT, outbox columns cleared, staged input deleted |
 *
 * A retry therefore never re-encodes, re-uploads or re-encrypts what an earlier
 * attempt finished. Steps persist with column updates; the outbox columns are
 * cleared by the SENT transaction alone. Runs in the caller's coroutine:
 * cancellation leaves the row, still SENDING, as far as it got.
 */
@Singleton
class OutboxSender @Inject constructor(
    private val messageDao: MessageDao,
    private val chatDao: ChatDao,
    private val messageSource: MessageSource,
    private val storageSource: StorageSource,
    private val messageWriter: MessageWriter,
    private val outboxFiles: OutboxFiles,
    private val imageCompressor: ImageCompressor,
    private val videoTranscoder: VideoTranscoder,
    private val mediaFileManager: MediaFileManager,
    private val preferencesDataStore: PreferencesDataStore,
    private val documentFiles: DocumentFiles,
    private val stickerUploads: StickerUploads,
    private val uploadLimiter: MediaUploadLimiter,
) {

    private val _uploadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val uploadProgress: StateFlow<Map<String, Float>> = _uploadProgress.asStateFlow()

    // A manual retry REPLACEs the message's work while an attempt may still be
    // running; WorkManager cancels that attempt, but not before the new one can
    // start. Per id, so parallel sends of different messages never wait on
    // each other.
    private val locks = KeyedMutex<String>()

    /**
     * Runs the pipeline for the row at [messageId] and returns it SENT — or, for
     * a row deleted while it was queued, writes its tombstone (see [tombstone]).
     * Throws on any failure; marking the row FAILED is the caller's job.
     *
     * Everything comes from the row, read under the lock: a row the backend
     * acknowledged meanwhile (an echo healed it while the caller was still
     * deciding) owes nothing and is returned as it is. Its recorded [SendTarget]
     * is who to encrypt for; a row without one is refused, since guessing would
     * send in plaintext. `outboxAttempts` above zero means an earlier run may
     * already have landed its write, so the write is create-if-absent (see
     * [MessageSource]). The chat preview is updated the same way on every attempt:
     * `ChatDao.updateLastMessage` is newer-only, so an attempt finishing late never
     * takes it from a later message.
     */
    suspend fun send(messageId: String): Message = locks.withLock(messageId) {
        val entity = messageDao.getMessageById(messageId)
            ?: throw IllegalStateException("Cannot send unknown message $messageId")
        when (entity.outboxJob) {
            null -> return@withLock entity.toDomain()
            OutboxJob.TOMBSTONE -> return@withLock tombstone(entity)
            OutboxJob.SEND -> Unit
        }
        val stored = entity.toDomain()
        if (stored.type !in SENDABLE_TYPES) {
            throw IllegalStateException("Send not supported for message type ${stored.type}")
        }
        val target = entity.sendTarget
            ?: throw IllegalStateException("Cannot send message $messageId: no recipient recorded")

        // Counted before any step can fail, so whatever this run gets through,
        // the next one knows it is a re-attempt.
        val isReattempt = entity.outboxAttempts > 0
        messageDao.incrementOutboxAttempts(messageId)

        val encryptMedia = messageWriter.willEncrypt(target)
        val imageQuality = entity.outboxImageQuality
            ?.let { runCatching { ImageQuality.valueOf(it) }.getOrNull() }
            ?: if (stored.isHd) ImageQuality.HIGH else ImageQuality.STANDARD
        val includeMetadata = entity.outboxIncludeMetadata ?: false

        val prepared = when (stored.type) {
            MessageType.IMAGE, MessageType.VIDEO ->
                prepareMedia(stored, encryptMedia, imageQuality, includeMetadata)
            MessageType.DOCUMENT -> PreparedMedia(keepDocument(prepareMedia(withAudioDuration(stored), encryptMedia).row))
            // The document route: the bytes go out as they are, and the sender keeps the copy.
            MessageType.GIF -> PreparedMedia(keepDocument(prepareMedia(withImageBounds(stored), encryptMedia).row))
            MessageType.STICKER -> PreparedMedia(withStickerUrl(stored))
            MessageType.VOICE -> {
                val uploaded = uploadIfNeeded(stored, VOICE_MIME_TYPE, encryptMedia)
                PreparedMedia(if (encryptMedia) keepDocument(uploaded) else uploaded)
            }
            else -> PreparedMedia(stored)
        }

        val pendingCopy = prepared.pendingOriginalCopy
        if (pendingCopy == null) {
            val row = prepared.row
            val encrypted = reusableCiphertext(entity, target) ?: encodeOnce(row, target)
            return@withLock commitWrite(row, encrypted, isReattempt)
        }

        // "Keep Original Images" fast path: overlap copying the full original into
        // MediaStore concurrently with Signal encryption + the Firestore message
        // write so the recipient receives the message without waiting on local
        // disk I/O, while still awaiting the copy before markSent() and deleting
        // the staged outbox input so crash-atomicity is preserved.
        supervisorScope {
            val row = prepared.row
            val originalExtension = pendingCopy.path
                ?.let(::File)
                ?.extension
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() && it != "bin" }
                ?: stored.mimeType?.let(::extensionForMimeType)
                ?: extensionForMimeType(row.mimeType)
            val copyDeferred = async(Dispatchers.IO) {
                mediaFileManager.copyToLocal(row.chatId, row.id, pendingCopy, originalExtension)
            }
            val encrypted = try {
                reusableCiphertext(entity, target) ?: encodeOnce(row, target)
            } catch (t: Throwable) {
                copyDeferred.cancel()
                throw t
            }
            withContext(NonCancellable) {
                val remoteId = try {
                    messageWriter.write(row, encrypted, ifAbsent = isReattempt)
                } catch (t: Throwable) {
                    // If the concurrent original copy completed cleanly, persist the
                    // durable localUri alongside the already-persisted upload fields
                    // so the retry skips both re-uploading and re-copying.
                    val copied = runCatching { copyDeferred.await() }.getOrNull()
                    if (copied != null) {
                        runCatching { persist(row.copy(localUri = copied.absolutePath)) }
                    }
                    throw t
                }
                val localFile = runCatching { copyDeferred.await() }.getOrNull()
                val finalRow = if (localFile != null) {
                    persist(row.copy(localUri = localFile.absolutePath))
                } else {
                    row
                }
                finalizeSent(finalRow, remoteId)
            }
        }
    }

    /**
     * The commit phase runs to its end once started. A manual retry REPLACEs
     * this work and WorkManager cancels it, but a Firestore transaction the
     * SDK has begun keeps running with nobody awaiting it — outside the
     * tombstone's flush, so a message deleted meanwhile could land after its
     * tombstone had found nothing. Bounded by the ack timeout in the source.
     */
    private suspend fun commitWrite(row: Message, encrypted: EncryptedMessage?, isReattempt: Boolean): Message =
        withContext(NonCancellable) {
            val remoteId = messageWriter.write(row, encrypted, ifAbsent = isReattempt)
            finalizeSent(row, remoteId)
        }

    private suspend fun finalizeSent(row: Message, remoteId: String): Message {
        val sent = row.copy(
            id = remoteId,
            status = MessageStatus.SENT,
            // Kept only when it is a file the app keeps — the media dir copy an
            // image or video was encoded into, a document moved into the documents
            // dir (keepDocument). A staged input (a voice note) is deleted below;
            // a picked URI would not outlive the process anyway.
            localUri = row.localUri?.takeIf { outboxFiles.isDurable(it) },
        )
        // One transaction: the row as written, and out of the outbox — the stored
        // ciphertext and the attempt count end with the send. Declined for a row
        // deleted while this ran: the delete re-queued it, and the tombstone
        // finds the document this write just created.
        if (!messageDao.markSent(row.id, MessageRecord.fromDomain(sent), sent.localUri)) {
            return sent
        }
        outboxFiles.delete(row.id)

        // Newer-only, so a first attempt and a re-attempt update it alike: a send
        // finishing after a later one leaves that one's preview, and a backend-
        // swapped id (same timestamp) takes over the preview of its own row.
        val preview = messageSource.lastContentFor(row.type, row.content)
        chatDao.updateLastMessage(row.chatId, remoteId, preview, row.timestamp)

        return if (remoteId != row.id && row.type in LOCAL_FILE_TYPES) {
            sent.copy(localUri = renameLocalFile(sent, remoteId))
        } else {
            sent
        }
    }

    /**
     * A row deleted while it was queued. Cancelling its work was not enough: a
     * first attempt's write the SDK has persisted still replays. So the row stayed,
     * soft-deleted, and this run asks the backend to tombstone the document if —
     * and only if — it exists: pending writes flushed first, then a transaction
     * that never creates it. A row no run ever started (attempt count 0) has
     * nothing pending and nothing landed, so nothing is asked. Either way the row
     * leaves the outbox as SENT: deleted here, and there if it ever arrived.
     */
    private suspend fun tombstone(entity: MessageEntity): Message {
        val deletedAt = entity.deletedAt ?: error("not a deleted row")
        if (entity.outboxAttempts > 0) messageSource.deleteIfExists(entity.chatId, entity.id, deletedAt)
        messageDao.acknowledge(entity.id, MessageStatus.SENT.name)
        outboxFiles.delete(entity.id)
        // A document an earlier run already moved out of the outbox (keepDocument).
        // By this message's id, so a queued forward — whose localUri is its
        // source's file — never takes the source's copy with it.
        documentFiles.discard(entity.id)
        if (entity.localThumbUri != null) {
            mediaFileManager.getLocalThumbFile(entity.id).delete()
        }
        return entity.toDomain().copy(status = MessageStatus.SENT)
    }

    /**
     * Encrypts the body when [MessageWriter] says so and keeps the ciphertext on
     * the row before anything is written. A later attempt reuses those bytes
     * rather than spend another ratchet step on the same message. `null`: the
     * message travels in plaintext.
     */
    private suspend fun encodeOnce(row: Message, target: SendTarget): EncryptedMessage? =
        messageWriter.encode(row, target)?.also {
            messageDao.storeOutboxCiphertext(row.id, it.ciphertext, it.signalType, it.peerIdentity)
        }

    /**
     * The ciphertext an earlier attempt kept on the row, if the peer can still
     * decrypt it. A peer who re-registered in between has a new identity and no
     * session for these bytes; writing them would land a message they can never
     * read while this side shows it SENT. Then `null`, and [encodeOnce] runs again
     * for the new identity.
     */
    private suspend fun reusableCiphertext(entity: MessageEntity, target: SendTarget): EncryptedMessage? {
        val peer = target.peerId ?: return null
        val stored = entity.storedCiphertext() ?: return null
        return stored.takeIf { messageWriter.isReusable(peer, it) }
    }

    private suspend fun prepareMedia(
        stored: Message,
        encryptMedia: Boolean,
        imageQuality: ImageQuality = ImageQuality.STANDARD,
        includeMetadata: Boolean = false,
    ): PreparedMedia {
        // Already uploaded — a resumed row past its upload, or a forward, whose
        // media is the source message's — ONLY when its encryption state matches
        // the current mode (so toggling E2EE between retries never pairs a
        // plaintext write with an `.enc` URL or vice versa).
        val mediaMatchesMode = stored.mediaUrl != null && (stored.mediaKey != null) == encryptMedia
        if (mediaMatchesMode) {
            val withThumb = ensureInlineImagePreview(stored, encryptMedia)
            // If an earlier "Keep Original Images" attempt persisted the upload before
            // the concurrent local copy landed, retry the local copy without re-uploading.
            if (withThumb.type == MessageType.IMAGE &&
                withThumb.localUri != null &&
                !outboxFiles.isDurable(withThumb.localUri) &&
                preferencesDataStore.keepOriginalImagesFlow.first()
            ) {
                return PreparedMedia(withThumb, pendingOriginalCopy = localUriOf(withThumb))
            }
            return PreparedMedia(withThumb)
        }
        var row = if (stored.mediaUrl != null) {
            stored.copy(mediaUrl = null, mediaKey = null, mediaIv = null, mediaSha256 = null)
        } else {
            stored
        }
        // Decided only for a row no attempt has encoded yet: one an earlier run
        // compressed into the media dir finishes as it began, whatever the
        // preference says now, so the local file and the upload never disagree.
        if (row.type == MessageType.IMAGE && row.mediaWidth == null &&
            preferencesDataStore.keepOriginalImagesFlow.first()
        ) {
            return uploadKeepingOriginal(row, encryptMedia, imageQuality, includeMetadata)
        }
        if (row.type in LOCAL_FILE_TYPES && row.mediaWidth == null) {
            row = persist(encodeToLocalFile(row, imageQuality, includeMetadata))
        }
        row = ensureInlineImagePreview(row, encryptMedia)
        val thumbMatchesMode = row.mediaThumbnailUrl != null && (row.thumbKey != null) == encryptMedia
        if (row.type == MessageType.VIDEO && !thumbMatchesMode) {
            val thumbFile = videoTranscoder.extractThumbnail(localUriOf(row))
            row = try {
                if (encryptMedia) {
                    val localThumb = mediaFileManager.saveLocalThumbnail(row.id, thumbFile)
                    val (encThumb, thumbCipher) = outboxFiles.encryptToTempFile(
                        thumbStorageId(row.id),
                        Uri.fromFile(thumbFile),
                    )
                    val thumbnailUrl = try {
                        uploadLimiter.withPermit {
                            storageSource.uploadEncryptedMedia(row.chatId, thumbStorageId(row.id), encThumb)
                        }
                    } finally {
                        encThumb.delete()
                    }
                    persist(
                        row.copy(
                            mediaThumbnailUrl = thumbnailUrl,
                            localThumbUri = localThumb.absolutePath,
                            thumbKey = thumbCipher.keyB64,
                            thumbIv = thumbCipher.ivB64,
                            thumbSha256 = thumbCipher.sha256B64,
                        )
                    )
                } else {
                    val thumbnailUrl = uploadLimiter.withPermit {
                        storageSource.uploadMedia(
                            row.chatId, thumbStorageId(row.id), Uri.fromFile(thumbFile), LocalFormat.JPEG.mimeType
                        )
                    }
                    persist(
                        row.copy(
                            mediaThumbnailUrl = thumbnailUrl,
                            thumbKey = null,
                            thumbIv = null,
                            thumbSha256 = null,
                        )
                    )
                }
            } finally {
                thumbFile.delete()
            }
        }
        val uploadMimeType = if (row.type in LOCAL_FILE_TYPES) {
            row.mimeType ?: LocalFormat.of(row.type).mimeType
        } else {
            // A document uploads under the type it was picked as; a row from before
            // that was a column, under the type its staged copy's extension carries.
            row.mimeType ?: row.localUri?.let(outboxFiles::mimeTypeOf) ?: FALLBACK_MIME_TYPE
        }
        return PreparedMedia(uploadIfNeeded(row, uploadMimeType, encryptMedia))
    }

    /**
     * An audio document's playing time, read from its staged copy and persisted
     * like any other step, so the receiver's inline player shows the length
     * before it is played. Here rather than before the optimistic insert: it
     * reads a local file, not the picker's provider. Skipped once recorded.
     */
    private suspend fun withAudioDuration(row: Message): Message {
        if (row.duration != null || FileKind.of(row.mimeType, row.fileName) != FileKind.AUDIO) return row
        val localUri = row.localUri ?: return row
        val seconds = documentFiles.audioDurationSeconds(localUri) ?: return row
        return persist(row.copy(duration = seconds))
    }

    /**
     * A GIF's pixel size, read from the header of its staged copy and persisted
     * like any other step, so the receiver's bubble has its shape before the file
     * arrives. Nothing is decoded or re-encoded. Skipped once recorded.
     */
    private suspend fun withImageBounds(row: Message): Message {
        if (row.mediaWidth != null) return row
        val localUri = row.localUri ?: return row
        val (width, height) = documentFiles.imageBounds(localUri) ?: return row
        return persist(row.copy(mediaWidth = width, mediaHeight = height))
    }

    /**
     * Where the backend holds a sticker's file: the url its library row already
     * has, else the object's, which is looked up and uploaded only when the
     * backend does not hold it ([StickerUploads], one sticker at a time). The url
     * is kept on the library row as well as on the message, so the next send of
     * this sticker asks nobody.
     */
    private suspend fun withStickerUrl(row: Message): Message {
        // Already there: the library row had it at the insert, an earlier attempt
        // stored it, or this is a forward of a sticker someone else sent.
        if (row.mediaUrl != null) return row
        val id = row.stickerId?.takeIf(StickerFiles::isValidId)
            ?: throw IllegalStateException("Cannot send sticker message ${row.id}: it names no sticker")
        return persist(row.copy(mediaUrl = stickerUploads.ensureUploaded(id)))
    }

    /**
     * Moves an uploaded document's staged copy into the documents directory, so
     * the sender keeps a file to open instead of downloading its own document
     * back. A GIF's copy takes the same way, which keeps it out of the gallery.
     *
     * A crash between the move and the column update leaves the row pointing at
     * the vanished staged path. SENT then drops it as not durable, and the
     * auto-download fetches the copy, so nothing is lost.
     */
    private suspend fun keepDocument(row: Message): Message {
        val staged = row.localUri?.takeIf { row.mediaUrl != null && outboxFiles.isStaged(it) } ?: return row
        val effectiveMime = row.mimeType ?: if (row.type == MessageType.VOICE) VOICE_MIME_TYPE else null
        val kept = documentFiles.adopt(row.id, staged, row.fileName, effectiveMime) ?: return row
        messageDao.updateLocalUri(row.id, kept)
        return row.copy(localUri = kept)
    }

    /** Compresses an IMAGE or transcodes a VIDEO, then copies the result into the app's media dir. */
    private suspend fun encodeToLocalFile(
        row: Message,
        imageQuality: ImageQuality,
        includeMetadata: Boolean,
    ): Message {
        val source = localUriOf(row)
        val encoded = if (row.type == MessageType.IMAGE) {
            val result = imageCompressor.processImage(source, imageQuality, includeMetadata)
            Encoded(result.file, result.width, result.height, durationSec = null, mimeType = result.mimeType)
        } else {
            // Read again rather than handed over from the repository's pre-insert
            // guard: a retry has only the row. Cheap next to the transcode itself.
            val metadata = videoTranscoder.ensureWithinLimits(source)
            val targetHeight = preferencesDataStore.videoQualityFlow.first().targetHeight
            val result = videoTranscoder.transcode(source, targetHeight, metadata)
            Encoded(result.file, result.width, result.height, result.durationSec, mimeType = LocalFormat.MP4.mimeType)
        }
        // Capture the encoded image byte length before deleting the temp output.
        val encodedFileSize = if (row.type == MessageType.IMAGE) {
            encoded.file.length().takeIf { it > 0L } ?: row.fileSize
        } else {
            row.fileSize
        }
        // The encoder output lives in cacheDir; the upload reads the local copy.
        val localFile = try {
            mediaFileManager.copyToLocal(
                row.chatId, row.id, Uri.fromFile(encoded.file), extensionForMimeType(encoded.mimeType)
            )
        } finally {
            encoded.file.delete()
        }
        return row.copy(
            localUri = localFile.absolutePath,
            mediaWidth = encoded.width,
            mediaHeight = encoded.height,
            duration = encoded.durationSec,
            fileSize = encodedFileSize,
            mimeType = if (row.type == MessageType.IMAGE) encoded.mimeType else row.mimeType,
        )
    }

    /**
     * The "Keep Original Images" send: the backend gets the encoding at the row's
     * quality setting, the media dir — what this user's own bubble shows and what
     * the SENT row keeps — the untouched input.
     *
     * Persists the completed upload before returning [PreparedMedia.pendingOriginalCopy]
     * so [send] can run `copyToLocal` concurrently with encryption + message write
     * without re-uploading (or desyncing E2EE media keys) on retry. If upload fails,
     * nothing is persisted so a retry starts cleanly.
     */
    private suspend fun uploadKeepingOriginal(
        row: Message,
        encryptMedia: Boolean,
        imageQuality: ImageQuality,
        includeMetadata: Boolean,
    ): PreparedMedia {
        val source = localUriOf(row)
        val encoded = imageCompressor.processImage(source, imageQuality, includeMetadata)
        val encodedFileSize = encoded.file.length().takeIf { it > 0L }
        val localThumbUri = generateAndSaveInlinePreview(row, source, encryptMedia) ?: row.localThumbUri
        val (mediaUrl, cipher) = try {
            upload(row, Uri.fromFile(encoded.file), encoded.mimeType, encryptMedia)
        } finally {
            encoded.file.delete()
        }
        val uploaded = persist(
            row.copy(
                localThumbUri = localThumbUri,
                mediaWidth = encoded.width,
                mediaHeight = encoded.height,
                fileSize = encodedFileSize ?: cipher?.ciphertextSize?.takeIf { it > 0L } ?: row.fileSize,
                mimeType = encoded.mimeType,
                mediaUrl = mediaUrl,
                mediaKey = cipher?.keyB64,
                mediaIv = cipher?.ivB64,
                mediaSha256 = cipher?.sha256B64,
            )
        )
        return PreparedMedia(row = uploaded, pendingOriginalCopy = source)
    }

    private suspend fun ensureInlineImagePreview(row: Message, encryptMedia: Boolean): Message {
        if (!encryptMedia || row.type != MessageType.IMAGE || row.localThumbUri != null || row.localUri == null) {
            return row
        }
        val path = generateAndSaveInlinePreview(row, localUriOf(row), encryptMedia = true) ?: return row
        return persist(row.copy(localThumbUri = path))
    }

    private suspend fun generateAndSaveInlinePreview(
        row: Message,
        source: Uri,
        encryptMedia: Boolean,
    ): String? {
        if (!encryptMedia || row.type != MessageType.IMAGE || row.localThumbUri != null) return null
        return try {
            val bytes = imageCompressor.generateInlinePreview(source) ?: return null
            mediaFileManager.saveLocalThumbnailBytes(row.id, bytes).absolutePath
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            null
        }
    }

    /** Uploads the row's local file unless an earlier attempt already uploaded in the matching encryption mode. */
    private suspend fun uploadIfNeeded(row: Message, mimeType: String, encryptMedia: Boolean): Message {
        if (row.mediaUrl != null && (row.mediaKey != null) == encryptMedia) return row
        val (mediaUrl, cipher) = upload(row, localUriOf(row), mimeType, encryptMedia)
        val imageSize = if (row.type == MessageType.IMAGE && row.fileSize == null) {
            cipher?.ciphertextSize?.takeIf { it > 0L }
        } else {
            row.fileSize
        }
        return persist(
            row.copy(
                mediaUrl = mediaUrl,
                mediaKey = cipher?.keyB64,
                mediaIv = cipher?.ivB64,
                mediaSha256 = cipher?.sha256B64,
                fileSize = imageSize,
            )
        )
    }

    /** Uploads [uri] under the row's id, publishing progress for every type but voice, and returns the URL (+ cipher info). */
    private suspend fun upload(
        row: Message,
        uri: Uri,
        mimeType: String,
        encryptMedia: Boolean,
    ): Pair<String, MediaCipherInfo?> {
        // Voice sends have never reported upload progress.
        val onProgress: ((Float) -> Unit)? = if (row.type == MessageType.VOICE) null else { progress ->
            _uploadProgress.update { it + (row.id to progress) }
        }
        return try {
            if (encryptMedia) {
                val (encFile, cipherInfo) = outboxFiles.encryptToTempFile(row.id, uri)
                try {
                    uploadLimiter.withPermit {
                        storageSource.uploadEncryptedMedia(row.chatId, row.id, encFile, onProgress)
                    } to cipherInfo
                } finally {
                    encFile.delete()
                }
            } else {
                uploadLimiter.withPermit {
                    storageSource.uploadMedia(row.chatId, row.id, uri, mimeType, onProgress)
                } to null
            }
        } finally {
            _uploadProgress.update { it - row.id }
        }
    }

    /** Writes a finished step back to Room so the next attempt resumes after it. */
    private suspend fun persist(row: Message): Message {
        messageDao.updateSendProgress(
            messageId = row.id,
            localUri = row.localUri,
            localThumbUri = row.localThumbUri,
            mediaWidth = row.mediaWidth,
            mediaHeight = row.mediaHeight,
            duration = row.duration,
            mediaThumbnailUrl = row.mediaThumbnailUrl,
            mediaUrl = row.mediaUrl,
            mediaKey = row.mediaKey,
            mediaIv = row.mediaIv,
            mediaSha256 = row.mediaSha256,
            thumbKey = row.thumbKey,
            thumbIv = row.thumbIv,
            thumbSha256 = row.thumbSha256,
            fileSize = row.fileSize,
            mimeType = row.mimeType,
        )
        return row
    }

    /** The row's `localUri` as a [Uri] — a bare path is a file the app wrote, anything else is already a URI. */
    private fun localUriOf(row: Message): Uri {
        val localUri = row.localUri
            ?: throw IllegalStateException("Cannot send ${row.type} message ${row.id}: local file is missing")
        val parsed = Uri.parse(localUri)
        return if (parsed.scheme == null) Uri.fromFile(File(localUri)) else parsed
    }

    /**
     * A backend that mints its own ids (PocketBase) swaps the row's id on SENT;
     * rename the local media file to match so it is not orphaned. Returns the
     * path the row ends up pointing at.
     */
    private suspend fun renameLocalFile(row: Message, remoteId: String): String? {
        val current = row.localUri?.let(::File) ?: return null
        val ext = current.extension.takeIf { it.isNotEmpty() }
            ?: extensionForMimeType(row.mimeType ?: LocalFormat.of(row.type).mimeType)
        val renamed = mediaFileManager.getLocalFile(row.chatId, remoteId, ext)
        if (!current.renameTo(renamed)) return current.absolutePath
        messageDao.updateLocalUri(remoteId, renamed.absolutePath)
        return renamed.absolutePath
    }

    private fun extensionForMimeType(mimeType: String?): String = when (mimeType?.lowercase()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "video/mp4" -> "mp4"
        else -> "jpg"
    }

    /** Storage object id for a video's JPEG thumbnail, derived from the media message id. */
    private fun thumbStorageId(messageId: String) = "${messageId}_thumb"

    companion object {
        /** Types [send] delivers; any other row is refused before any IO, and never queued (`OutboxScheduler.requeueAll`). */
        val SENDABLE_TYPES = setOf(
            MessageType.TEXT, MessageType.IMAGE, MessageType.VIDEO,
            MessageType.DOCUMENT, MessageType.VOICE, MessageType.LOCATION,
            MessageType.STICKER, MessageType.GIF,
        )
    }
}

/** The ciphertext an earlier attempt encrypted and kept, if any. */
private fun MessageEntity.storedCiphertext(): EncryptedMessage? {
    val ciphertext = outboxCiphertext ?: return null
    val signalType = outboxSignalType ?: return null
    return EncryptedMessage(ciphertext, signalType, outboxPeerIdentity)
}
