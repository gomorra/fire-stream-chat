package com.firestream.chat.domain.repository

import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.model.ListDiff
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageAvailability
import com.firestream.chat.domain.model.OnlineMedia
import com.firestream.chat.domain.model.PushReconcileResult
import com.firestream.chat.domain.model.MessageSearchFilter
import com.firestream.chat.domain.model.MessageSearchResults
import com.firestream.chat.domain.model.TimerAlarmSound
import com.firestream.chat.domain.model.TimerAlarmStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface MessageRepository {
    val uploadProgress: StateFlow<Map<String, Float>>
    val downloadStates: StateFlow<Map<String, MediaDownloadState>>
    fun getMessages(chatId: String): Flow<List<Message>>
    suspend fun sendMessage(chatId: String, content: String, replyToId: String? = null, mentions: List<String> = emptyList(), emojiSizes: Map<Int, Float> = emptyMap()): Result<Message>
    suspend fun deleteMessage(chatId: String, messageId: String): Result<Unit>
    suspend fun updateMessageStatus(chatId: String, messageId: String, status: String): Result<Unit>
    suspend fun editMessage(chatId: String, messageId: String, newContent: String, emojiSizes: Map<Int, Float> = emptyMap()): Result<Unit>
    /**
     * @param uri URI string (e.g. `content://...` or `file://...`). Parsed in the data layer.
     * @param imageQuality per-image quality override for images; `null` follows the
     *   global "Image Quality" preference, which is what every caller that
     *   does not offer the choice wants.
     */
    /**
     * [fileName] names a document whose [uri] no longer carries its name — a
     * share-sheet cache copy is a random id; `null` reads the name off the uri.
     */
    suspend fun sendMediaMessage(
        chatId: String,
        uri: String,
        mimeType: String,
        caption: String = "",
        imageQuality: ImageQuality? = null,
        fileName: String? = null,
    ): Result<Message>
    /**
     * Sends the library sticker [stickerId]. The repository reads its file,
     * size and url from the library, so a caller never passes a file. Fails for
     * a sticker the library does not hold.
     *
     * [packId] is the pack the sticker was picked from. The recipient gets it
     * only for a pack the user made, imported or installed. The favourites and
     * the loose stickers are never named to anyone.
     */
    suspend fun sendStickerMessage(chatId: String, stickerId: String, packId: String? = null): Result<Message>

    /**
     * Sends the animated image at [uri] as it is. Nothing re-encodes it, so
     * animation and transparency survive. [mimeType] must be an image type.
     * Refused when the file is over `MAX_GIF_BYTES`.
     */
    suspend fun sendGifMessage(chatId: String, uri: String, mimeType: String, caption: String = ""): Result<Message>

    /**
     * Sends a pick from the online catalogue. The message points at the
     * provider's url: nothing is uploaded, and no device keeps a copy of the
     * file. The recipient's device loads it from the provider. Refused when the
     * url is not on one of the provider's media hosts.
     */
    suspend fun sendOnlineMedia(chatId: String, media: OnlineMedia): Result<Message>

    /**
     * Re-drive the send pipeline for a previously-failed message, mutating the
     * existing Room row in place (no new optimistic placeholder, no duplicate
     * bubble). The [messageId] must reference a row whose status is
     * [com.firestream.chat.domain.model.MessageStatus.FAILED]; any other state
     * fails fast. Supported types: TEXT, IMAGE, VIDEO, DOCUMENT, VOICE,
     * LOCATION, STICKER, GIF.
     */
    suspend fun retryFailedMessage(messageId: String): Result<Message>
    // Phase 1: reactions
    suspend fun addReaction(chatId: String, messageId: String, userId: String, emoji: String): Result<Unit>
    suspend fun removeReaction(chatId: String, messageId: String, userId: String): Result<Unit>
    // Phase 1: forwarding
    suspend fun forwardMessage(message: Message, targetChatId: String): Result<Message>
    // Phase 1: voice messages
    /** @param uri URI string (e.g. `content://...` or `file://...`). Parsed in the data layer. */
    suspend fun sendVoiceMessage(chatId: String, uri: String, durationSeconds: Int): Result<Message>
    // Phase 2: starred messages
    suspend fun starMessage(messageId: String, starred: Boolean): Result<Unit>
    fun getStarredMessages(): Flow<List<Message>>
    // Phase 2: search
    /**
     * Message search, scoped to [chatId] or — when it is null — across every
     * chat, optionally prefiltered.
     *
     * A blank [query] with an active [filter] is browse mode; a blank query
     * with no filter matches everything in scope, so callers gate that case
     * (see `SearchMessagesUseCase`).
     */
    suspend fun searchMessages(
        chatId: String?,
        query: String,
        filter: MessageSearchFilter = MessageSearchFilter.NONE,
    ): MessageSearchResults
    // Delivery / read receipts
    suspend fun markChatAsDelivered(chatId: String): Result<Unit>
    suspend fun markMessagesAsDelivered(chatId: String, messageIds: List<String>): Result<Unit>
    suspend fun markMessagesAsRead(chatId: String, messageIds: List<String>): Result<Unit>
    // Shared media
    fun getSharedMediaForUser(userId: String): Flow<List<Message>>
    /**
     * Persist a durable on-disk copy (populating `localUri`) of every
     * not-yet-downloaded image/video/document in [chatId], **bypassing** the
     * auto-download preference. Called when the user explicitly opens a media
     * browse in in-chat search: that grid already fetches these files over the network to
     * render them, so saving a local copy stops the same (often large, old,
     * remote-only) images being re-downloaded on every re-entry. Best-effort and
     * idempotent — rows that already have a local file are skipped, and a single
     * failed download never aborts the rest.
     */
    suspend fun ensureLocalCopiesForChat(chatId: String)

    /**
     * A readable local file holding [message]'s document, as an absolute path
     * another app can be granted: its kept copy when there is one, else a
     * download, remembered as the row's `localUri`. Fails when there is neither
     * — a document still being picked up by the outbox and not yet uploaded.
     */
    suspend fun ensureLocalFile(message: Message): Result<String>

    /**
     * Downloads (and decrypts, when encrypted) [message]'s media — and its
     * encrypted video thumbnail if missing — persisting `localUri` (and
     * `localThumbUri`) in Room so UI surfaces recompose with a readable file.
     *
     * When [forceRestart] is true (explicit manual retry), a stalled in-flight
     * transfer with no recent byte progress is cancelled and restarted.
     */
    suspend fun downloadMedia(message: Message, forceRestart: Boolean = false): Result<String>
    // Phase 5.5: broadcast
    suspend fun sendBroadcastMessage(broadcastChatId: String, content: String, recipientIds: List<String>): Result<Message>
    // Lists
    suspend fun sendListMessage(chatId: String, listId: String, listTitle: String, listDiff: ListDiff? = null): Result<Message>
    // Generic message pinning
    suspend fun pinMessage(chatId: String, messageId: String, pinned: Boolean): Result<Unit>
    // Call log
    fun getCallLog(): Flow<List<Message>>
    // Location sharing
    suspend fun sendLocationMessage(chatId: String, latitude: Double, longitude: Double, comment: String = ""): Result<Message>
    // Background sync
    suspend fun syncAllChatMessages(chatIds: List<String>)
    /**
     * Pulls the one message a push notification names into the local store —
     * decrypted, and with its media downloaded per the auto-download preference —
     * so a photo received while the app was closed is on the phone before the
     * chat is ever opened. Returns [PushReconcileResult.Reconciled] when written
     * or already present, [PushReconcileResult.Suppressed] when the chat is open
     * or the sender is blocked, and [PushReconcileResult.Unavailable] on fetch
     * failure or missing document. Best-effort: never throws.
     */
    suspend fun reconcileFromPush(chatId: String, messageId: String): PushReconcileResult
    /**
     * Where a deep-linked message stands, for deciding whether a jump to it can
     * still land. Read-only: it never writes the message into the local store —
     * the chat asking is open, and its listener owns that write (a second,
     * concurrent decrypt of the same Signal message would fail). Never throws.
     */
    suspend fun checkMessageAvailability(chatId: String, messageId: String): MessageAvailability
    // Timers (.timer.set)
    suspend fun sendTimerMessage(
        chatId: String,
        durationMs: Long,
        caption: String?,
        style: TimerAlarmStyle = TimerAlarmStyle.DEFAULT,
        sound: TimerAlarmSound = TimerAlarmSound.DEFAULT,
    ): Result<Message>
    suspend fun cancelTimer(chatId: String, messageId: String): Result<Unit>
    suspend fun markTimerCompleted(chatId: String, messageId: String): Result<Unit>
    /** Freeze a running timer; [remainingMs] is snapshotted from the live countdown. */
    suspend fun pauseTimer(chatId: String, messageId: String, remainingMs: Long): Result<Unit>
    /** Resume a paused timer from its frozen [timerRemainingMs]. */
    suspend fun resumeTimer(chatId: String, messageId: String): Result<Unit>
}
