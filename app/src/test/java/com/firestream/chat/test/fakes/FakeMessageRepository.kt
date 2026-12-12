package com.firestream.chat.test.fakes

import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.model.ListDiff
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageAvailability
import com.firestream.chat.domain.model.MessageFilterType
import com.firestream.chat.domain.model.MessageSearchFilter
import com.firestream.chat.domain.model.MessageSearchResults
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.model.OnlineMedia
import com.firestream.chat.domain.model.OnlineMediaKind
import com.firestream.chat.domain.model.PushReconcileResult
import com.firestream.chat.domain.repository.MessageRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import java.util.UUID

internal class FakeMessageRepository : MessageRepository {

    private val messagesByChat = MutableStateFlow<Map<String, List<Message>>>(emptyMap())
    private val starred = MutableStateFlow<Set<String>>(emptySet())

    private val _uploadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    override val uploadProgress: StateFlow<Map<String, Float>> = _uploadProgress.asStateFlow()

    private val _downloadStates = MutableStateFlow<Map<String, MediaDownloadState>>(emptyMap())
    override val downloadStates: StateFlow<Map<String, MediaDownloadState>> = _downloadStates.asStateFlow()

    fun emitDownloadState(messageId: String, state: MediaDownloadState?) {
        _downloadStates.value = if (state == null) {
            _downloadStates.value - messageId
        } else {
            _downloadStates.value + (messageId to state)
        }
    }

    var nextFailure: Throwable? = null

    val markAsReadCalls: MutableList<Pair<String, List<String>>> = mutableListOf()
    val markAsDeliveredCalls: MutableList<Pair<String, List<String>>> = mutableListOf()
    /** The message id of every retry that reached the repository. */
    val retryCalls: MutableList<String> = mutableListOf()
    val ensureLocalCopiesCalls: MutableList<String> = mutableListOf()
    data class DownloadMediaCall(val message: Message, val forceRestart: Boolean)
    val downloadMediaCalls: MutableList<DownloadMediaCall> = mutableListOf()
    var downloadMediaHandler: (suspend (Message, Boolean) -> Result<String>)? = null
    var lastSentMessage: Message? = null
    var lastSentMimeType: String? = null

    /** The filter the last in-chat search was issued with — lets a test assert it reached the repo unchanged. */
    var lastSearchFilter: MessageSearchFilter? = null

    /** Forces the truncation flag on every search result, to exercise the "200+" rendering. */
    var searchTruncated: Boolean = false

    /** Every media send, in call order — lets a test assert batch order and completeness. */
    data class SentMedia(
        val chatId: String,
        val uri: String,
        val mimeType: String,
        val caption: String,
        /** null = "follow the global preference"; see MessageRepository.sendMediaMessage. */
        val imageQuality: ImageQuality? = null,
        val fileName: String? = null,
    )

    val sentMedia: MutableList<SentMedia> = mutableListOf()

    fun emit(chatId: String, messages: List<Message>) {
        messagesByChat.value = messagesByChat.value + (chatId to messages)
    }

    fun reset() {
        sentMedia.clear()
        messagesByChat.value = emptyMap()
        starred.value = emptySet()
        _uploadProgress.value = emptyMap()
        _downloadStates.value = emptyMap()
        nextFailure = null
        markAsReadCalls.clear()
        markAsDeliveredCalls.clear()
        retryCalls.clear()
        ensureLocalCopiesCalls.clear()
        downloadMediaCalls.clear()
        downloadMediaHandler = null
        lastSentMessage = null
        lastSentMimeType = null
        lastSearchFilter = null
        searchTruncated = false
    }

    private fun consumeFailure(): Result<Nothing>? =
        nextFailure?.also { nextFailure = null }?.let { Result.failure(it) }

    private fun throwIfNextFailure() {
        nextFailure?.also { nextFailure = null }?.let { throw it }
    }

    // ── Core flows ────────────────────────────────────────────────────────────

    override fun getMessages(chatId: String): Flow<List<Message>> =
        messagesByChat.map { it[chatId].orEmpty() }

    override fun getStarredMessages(): Flow<List<Message>> =
        messagesByChat.map { byChat ->
            byChat.values.flatten().filter { it.isStarred || it.id in starred.value }
        }

    override fun getSharedMediaForUser(userId: String): Flow<List<Message>> =
        messagesByChat.map { byChat ->
            byChat.values.flatten().filter { it.senderId == userId && it.mediaUrl != null }
        }

    override suspend fun ensureLocalCopiesForChat(chatId: String) {
        ensureLocalCopiesCalls.add(chatId)
    }

    /** What [ensureLocalFile] answers; the default fails like a document not uploaded yet. */
    var ensureLocalFileResult: (Message) -> Result<String> = { Result.failure(IllegalStateException("not uploaded")) }

    override suspend fun ensureLocalFile(message: Message): Result<String> = ensureLocalFileResult(message)

    override suspend fun downloadMedia(message: Message, forceRestart: Boolean): Result<String> {
        downloadMediaCalls += DownloadMediaCall(message, forceRestart)
        return downloadMediaHandler?.invoke(message, forceRestart) ?: ensureLocalFileResult(message)
    }

    override fun getCallLog(): Flow<List<Message>> = emptyFlow()

    // ── Send / mutate ─────────────────────────────────────────────────────────

    override suspend fun sendMessage(
        chatId: String,
        content: String,
        replyToId: String?,
        mentions: List<String>,
        emojiSizes: Map<Int, Float>,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            senderId = "me",
            content = content,
            replyToId = replyToId,
            mentions = mentions,
            emojiSizes = emojiSizes,
            status = MessageStatus.SENT,
        )
        lastSentMessage = msg
        messagesByChat.value = messagesByChat.value.toMutableMap().also { map ->
            map[chatId] = (map[chatId].orEmpty()) + msg
        }
        return Result.success(msg)
    }

    override suspend fun deleteMessage(chatId: String, messageId: String): Result<Unit> {
        consumeFailure()?.let { return it }
        messagesByChat.value = messagesByChat.value.toMutableMap().also { map ->
            map[chatId] = map[chatId].orEmpty().filter { it.id != messageId }
        }
        return Result.success(Unit)
    }

    override suspend fun updateMessageStatus(
        chatId: String,
        messageId: String,
        status: String,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        val newStatus = MessageStatus.entries.firstOrNull { it.name == status }
        if (newStatus != null) {
            messagesByChat.value = messagesByChat.value.toMutableMap().also { map ->
                map[chatId] = map[chatId].orEmpty().map { m ->
                    if (m.id == messageId) m.copy(status = newStatus) else m
                }
            }
        }
        return Result.success(Unit)
    }

    override suspend fun editMessage(
        chatId: String,
        messageId: String,
        newContent: String,
        emojiSizes: Map<Int, Float>,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        messagesByChat.value = messagesByChat.value.toMutableMap().also { map ->
            map[chatId] = map[chatId].orEmpty().map { m ->
                if (m.id == messageId) m.copy(content = newContent, emojiSizes = emojiSizes) else m
            }
        }
        return Result.success(Unit)
    }

    override suspend fun sendMediaMessage(
        chatId: String,
        uri: String,
        mimeType: String,
        caption: String,
        imageQuality: ImageQuality?,
        fileName: String?,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(id = UUID.randomUUID().toString(), chatId = chatId, content = caption)
        lastSentMessage = msg
        lastSentMimeType = mimeType
        sentMedia += SentMedia(chatId, uri, mimeType, caption, imageQuality, fileName)
        return Result.success(msg)
    }

    override suspend fun sendStickerMessage(chatId: String, stickerId: String, packId: String?): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(), chatId = chatId, type = MessageType.STICKER,
            stickerId = stickerId, stickerPackId = packId,
        )
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun sendOnlineMedia(chatId: String, media: OnlineMedia): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(), chatId = chatId, content = "",
            type = if (media.kind == OnlineMediaKind.GIF) MessageType.GIF else MessageType.STICKER,
            mediaUrl = media.send.url, mimeType = media.send.mimeType,
        )
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun sendGifMessage(chatId: String, uri: String, mimeType: String, caption: String): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(), chatId = chatId, content = caption, type = MessageType.GIF,
            localUri = uri, mimeType = mimeType,
        )
        lastSentMessage = msg
        lastSentMimeType = mimeType
        return Result.success(msg)
    }

    override suspend fun addReaction(
        chatId: String,
        messageId: String,
        userId: String,
        emoji: String,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun removeReaction(
        chatId: String,
        messageId: String,
        userId: String,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    /** The target chat id of every forward that reached the repository. */
    val forwardedTargets = mutableListOf<String>()

    override suspend fun forwardMessage(
        message: Message,
        targetChatId: String,
    ): Result<Message> {
        forwardedTargets += targetChatId
        consumeFailure()?.let { return it }
        val forwarded = message.copy(id = UUID.randomUUID().toString(), chatId = targetChatId, isForwarded = true)
        lastSentMessage = forwarded
        return Result.success(forwarded)
    }

    override suspend fun sendVoiceMessage(
        chatId: String,
        uri: String,
        durationSeconds: Int,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(id = UUID.randomUUID().toString(), chatId = chatId, duration = durationSeconds)
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun starMessage(messageId: String, starred: Boolean): Result<Unit> {
        consumeFailure()?.let { return it }
        this.starred.value = if (starred) this.starred.value + messageId else this.starred.value - messageId
        return Result.success(Unit)
    }

    /**
     * Mirrors the real query's shape closely enough for manager/use-case tests:
     * a null [chatId] spans every chat, tombstones drop out, a blank query is
     * browse mode (no content predicate), and the filter axes are ANDed.
     * Ordering is newest-first like the DAO's.
     */
    override suspend fun searchMessages(
        chatId: String?,
        query: String,
        filter: MessageSearchFilter,
    ): MessageSearchResults {
        throwIfNextFailure()
        lastSearchFilter = filter
        val scope = if (chatId == null) {
            messagesByChat.value.values.flatten()
        } else {
            messagesByChat.value[chatId].orEmpty()
        }
        val matches = scope
            .filter { it.deletedAt == null }
            .filter { query.isEmpty() || it.content.contains(query, ignoreCase = true) }
            .filter { m -> filter.type?.let { m.matchesFilterType(it) } ?: true }
            .filter { !filter.isStarred || it.isStarred || it.id in starred.value }
            .filter { m -> filter.fromMs?.let { m.timestamp >= it } ?: true }
            .filter { m -> filter.toMs?.let { m.timestamp <= it } ?: true }
            .sortedByDescending { it.timestamp }
        return MessageSearchResults(messages = matches, truncated = searchTruncated)
    }

    private fun Message.matchesFilterType(type: MessageFilterType): Boolean = when (type) {
        MessageFilterType.PHOTOS -> this.type == MessageType.IMAGE
        MessageFilterType.VIDEOS -> this.type == MessageType.VIDEO
        MessageFilterType.DOCS -> this.type == MessageType.DOCUMENT
        MessageFilterType.VOICE -> this.type == MessageType.VOICE
        MessageFilterType.LINKS -> content.contains("http")
    }

    override suspend fun markChatAsDelivered(chatId: String): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun markMessagesAsDelivered(
        chatId: String,
        messageIds: List<String>,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        markAsDeliveredCalls.add(chatId to messageIds)
        return Result.success(Unit)
    }

    override suspend fun markMessagesAsRead(
        chatId: String,
        messageIds: List<String>,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        markAsReadCalls.add(chatId to messageIds)
        return Result.success(Unit)
    }

    override suspend fun sendBroadcastMessage(
        broadcastChatId: String,
        content: String,
        recipientIds: List<String>,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(id = UUID.randomUUID().toString(), chatId = broadcastChatId, content = content)
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun sendListMessage(
        chatId: String,
        listId: String,
        listTitle: String,
        listDiff: ListDiff?,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(id = UUID.randomUUID().toString(), chatId = chatId, listId = listId)
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun pinMessage(chatId: String, messageId: String, pinned: Boolean): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun sendLocationMessage(
        chatId: String,
        latitude: Double,
        longitude: Double,
        comment: String,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            latitude = latitude,
            longitude = longitude,
            content = comment,
        )
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun syncAllChatMessages(chatIds: List<String>) = Unit

    var pushReconcileResult: PushReconcileResult = PushReconcileResult.Unavailable

    override suspend fun reconcileFromPush(chatId: String, messageId: String): PushReconcileResult =
        pushReconcileResult

    var messageAvailability: MessageAvailability =
        MessageAvailability.LOCAL

    override suspend fun checkMessageAvailability(chatId: String, messageId: String) = messageAvailability

    override suspend fun sendTimerMessage(
        chatId: String,
        durationMs: Long,
        caption: String?,
        style: com.firestream.chat.domain.model.TimerAlarmStyle,
        sound: com.firestream.chat.domain.model.TimerAlarmSound,
    ): Result<Message> {
        consumeFailure()?.let { return it }
        val msg = Message(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            type = com.firestream.chat.domain.model.MessageType.TIMER,
            content = caption.orEmpty(),
            timerDurationMs = durationMs,
            timerStartedAtMs = System.currentTimeMillis(),
            timerState = com.firestream.chat.domain.model.TimerState.RUNNING,
            timerAlarmStyle = style,
            timerAlarmSound = sound,
        )
        lastSentMessage = msg
        return Result.success(msg)
    }

    override suspend fun cancelTimer(chatId: String, messageId: String): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun markTimerCompleted(chatId: String, messageId: String): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun pauseTimer(
        chatId: String,
        messageId: String,
        remainingMs: Long,
    ): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun resumeTimer(chatId: String, messageId: String): Result<Unit> {
        consumeFailure()?.let { return it }
        return Result.success(Unit)
    }

    override suspend fun retryFailedMessage(messageId: String): Result<Message> {
        retryCalls.add(messageId)
        consumeFailure()?.let { return it }
        // Find the failed message across all chats; flip it to SENT in place.
        val matching = messagesByChat.value
            .asSequence()
            .flatMap { (cid, msgs) -> msgs.asSequence().map { cid to it } }
            .firstOrNull { (_, msg) -> msg.id == messageId }
            ?: return Result.failure(IllegalStateException("Cannot retry unknown message $messageId"))
        val (chatId, original) = matching
        if (original.status != MessageStatus.FAILED) {
            return Result.failure(IllegalStateException("Cannot retry message in state ${original.status}"))
        }
        val sent = original.copy(status = MessageStatus.SENT)
        messagesByChat.value = messagesByChat.value.toMutableMap().also { map ->
            map[chatId] = map[chatId].orEmpty().map { if (it.id == messageId) sent else it }
        }
        return Result.success(sent)
    }
}
