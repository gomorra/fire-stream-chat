// region: AGENT-NOTE
// Responsibility: Message CRUD across all message types — text / image / voice /
//   document / poll / location / list / call / sticker / GIF. A queued send (text,
//   media, voice, location, sticker, GIF, forward) is validate → resolve who it is
//   for from the chat's local
//   row (sendTargetFor) → optimistic insert → block check → stage the input →
//   OutboxScheduler.enqueue; the row returns SENDING at once and OutboxWorker
//   delivers it (docs/PATTERNS.md "Sends are idempotent by client id and drained
//   by OutboxWorker"). Also media download with in-flight dedup,
//   per-chat backfill scan, block-state filtering and Signal decryption on
//   receive — serialized per message id via `receiveLocks` (`KeyedMutex`) over
//   all three receive paths: the open chat's listener, the chat-list sync, and
//   the one message a push names (`reconcileFromPush`). The chat-list sync asks
//   each chat for what Room lacks (MessageSyncPlan): the whole chat once, then
//   the tail after the chat's cursor.
// Owns: MessageEntity rows. The message_sync_state rows: only the chat-list
//   sync writes them, after a server answer reached Room (docs/PATTERNS.md
//   "A sync cursor lives beside the rows it describes"). The one read that addresses a send
//   (sendTargetFor); FAILED marking of what fails before the enqueue
//   (failSendOnError); the split between a definite block (refused) and an
//   unanswerable block check (queued — the worker asks again online); the
//   tombstone path of a message deleted while queued; the decision to hand a
//   failed media download to MediaBackfillScheduler.retryDownloads; the receipt
//   fan-out (forEachReceipt) and its forward-only local mark — a delivery
//   receipt never takes a row back from READ (MessageDao.markDeliveredBatch).
// Collaborators: MessageDao, ChatDao, FirestoreMessageSource, FirestoreUserSource,
//   SendTarget (forChat: the rule that turns a chat row into a target),
//   BlockCheck (the cached block-list read, shared with OutboxWorker),
//   OutboxScheduler (enqueue / retryNow), OutboxFiles (staging), OutboxSender
//   (uploadProgress only), MessageWriter (the broadcast fan-out's direct write),
//   SendClock (every send's timestamp), SignalManager (decrypt path),
//   VideoTranscoder (pre-insert limit guard), PreferencesDataStore (ImageQuality,
//   includePhotoMetadata, AutoDownloadOption), MediaFileManager, ConnectivityManager (WiFi-only download check),
//   ActiveChatTracker (a push reconcile yields to the open chat's listener),
//   MediaBackfillScheduler (the failed-download retry), StickerDao and
//   StickerFiles (the library row and file a sticker send points at; a received
//   sticker's download goes through MediaFileManager like any other media).
// Don't put here: a send target built from a caller's recipient id. A send is
//   addressed from the chat's row (sendTargetFor). The broadcast fan-out, which
//   addresses each list member, is the one exception. Nor poll vote/close
//   (PollRepositoryImpl), list mutations (ListRepositoryImpl), call signalling
//   (CallRepositoryImpl), the upload / write
//   / resume steps of a send (OutboxSender), the attempt's error policy
//   (OutboxWorker). See docs/PATTERNS.md for the AppError-wrap convention.
// Sections (jump directly before reading):
//   sendTargetFor / enqueueSend ................ ~340–410
//   getMessages / reconcileRawMessage .......... ~412–718
//   sendMessage / delete / edit / media / fwd .. ~720–1140
//   star / search / receipts / broadcast / list  ~1142–1455
//   location / timer / call log ................ ~1457–1569
//   syncAllChatMessages / reconcileFromPush .... ~1570–1710
//   availability / ensureLocalFile / download .. ~1711–end
// endregion

package com.firestream.chat.data.repository

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import com.firestream.chat.data.crypto.EncryptedMessage
import com.firestream.chat.data.crypto.MediaEncryptionParams
import com.firestream.chat.data.crypto.MessageEnvelope
import com.firestream.chat.data.crypto.SignalManager
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.ChatDao
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.local.dao.MessageSyncStateDao
import com.firestream.chat.data.local.dao.StickerDao
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.local.entity.MessageRecord
import com.firestream.chat.data.local.entity.StickerEntity
import com.firestream.chat.data.outbox.BlockCheck
import com.firestream.chat.data.outbox.MessageWriter
import com.firestream.chat.data.outbox.OutboxFiles
import com.firestream.chat.data.outbox.OutboxScheduler
import com.firestream.chat.data.outbox.OutboxSender
import com.firestream.chat.data.outbox.SendClock
import com.firestream.chat.data.outbox.SendTarget
import com.firestream.chat.data.outbox.isUnacknowledged
import com.firestream.chat.data.outbox.needsUpload
import com.firestream.chat.data.remote.fcm.ActiveChatTracker
import com.firestream.chat.data.remote.source.AuthSource
import com.firestream.chat.data.remote.source.MessageSource
import com.firestream.chat.data.remote.source.RawMessage
import com.firestream.chat.data.remote.source.UserSource
import com.firestream.chat.data.sticker.StickerFiles
import com.firestream.chat.data.util.DocumentFiles
import com.firestream.chat.data.util.KeyedMutex
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.data.util.VideoTranscoder
import com.firestream.chat.data.util.parseMessageStatus
import com.firestream.chat.data.util.parseMessageType
import com.firestream.chat.data.util.parseStickerFormat
import com.firestream.chat.data.util.resolveTimerAlarmSound
import com.firestream.chat.data.util.resolveTimerAlarmStyle
import com.firestream.chat.data.util.parseTimerState
import com.firestream.chat.data.util.resultOf
import com.firestream.chat.data.util.rethrowIfCancellation
import com.firestream.chat.data.worker.MediaBackfillScheduler
import com.firestream.chat.domain.model.ChatNotReadyException
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.model.ListDiff
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.MediaLimitException
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageAvailability
import com.firestream.chat.domain.model.MessageFilterType
import com.firestream.chat.domain.model.MessageSearchFilter
import com.firestream.chat.domain.model.MessageSearchLimits
import com.firestream.chat.domain.model.MessageSearchResults
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.model.OnlineMedia
import com.firestream.chat.domain.model.OnlineMediaKind
import com.firestream.chat.domain.model.PushReconcileResult
import com.firestream.chat.domain.model.RecipientBlockedException
import com.firestream.chat.domain.model.StickerPackKind
import com.firestream.chat.domain.model.TimerAlarmSound
import com.firestream.chat.domain.model.TimerAlarmStyle
import com.firestream.chat.domain.model.TimerState
import com.firestream.chat.domain.repository.ChatRepository
import com.firestream.chat.domain.repository.ListRepository
import com.firestream.chat.domain.repository.MessageRepository
import com.firestream.chat.domain.util.MAX_DOCUMENT_BYTES
import com.firestream.chat.domain.util.GIF_MIME_TYPE
import com.firestream.chat.domain.util.KlipyUrls
import com.firestream.chat.domain.util.MAX_GIF_BYTES
import com.firestream.chat.domain.util.MessageSyncPlan
import com.firestream.chat.domain.util.formatFileSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Keep in step with `LOCAL_MEDIA_TYPES` in `MessageDao`, which the chat-open scan and the backfill select by. */
private val AUTO_DOWNLOAD_TYPES = setOf(
    MessageType.IMAGE, MessageType.VIDEO, MessageType.DOCUMENT, MessageType.STICKER, MessageType.GIF,
)

/**
 * The types the auto-download preference holds back. A sticker is not one: it
 * is at most 1 MB, its bubble would fetch it from the url anyway, and only the
 * local copy is checked against the id the message claims. A sticker this
 * device already holds costs no download at all.
 */
private val PREFERENCE_GATED_TYPES = AUTO_DOWNLOAD_TYPES - MessageType.STICKER

/** The largest file each type sends as it is, and what the refusal calls it. Nothing shrinks a document or a GIF. */
private val SIZE_LIMITS = mapOf(
    MessageType.DOCUMENT to (MAX_DOCUMENT_BYTES to "Files"),
    MessageType.GIF to (MAX_GIF_BYTES to "GIFs"),
)

/** Pack kinds whose id a sticker message may carry. The favourites and the loose stickers stay the user's own. */
private val SHAREABLE_PACK_KINDS = setOf(StickerPackKind.USER.name, StickerPackKind.INSTALLED.name)
private const val ERR_NOT_AUTHENTICATED = "Not authenticated"
private const val VOICE_MESSAGE_CONTENT = "Voice message"
private const val LOCATION_DEFAULT_CONTENT = "Shared location"
private const val TAG = "MessageRepo"

// How long a block-state read stays good for. Blocking is a human-speed action,
// so this trades a few seconds of staleness for removing a backend round trip
// from in front of every snapshot reconcile and every send.
private const val BLOCK_CACHE_TTL_MS = 30_000L

// Receipt writes for a chat's unread backlog go out concurrently; the cap keeps
// a large backlog from opening an unbounded number of connections at once.
private const val RECEIPT_WRITE_CONCURRENCY = 8

// Bounded concurrency for per-chat pending media scans so one slow older video
// cannot head-of-line block a newly arrived photo.
private const val PENDING_MEDIA_DOWNLOAD_CONCURRENCY = 2

// A push reconcile's read of its message: how many times a *thrown* read is
// tried and how long between tries. Three tries over four seconds sit well
// inside the background window a high-priority push grants the process.
private const val PUSH_FETCH_ATTEMPTS = 3
private const val PUSH_FETCH_RETRY_DELAY_MS = 2_000L

// How long a list-update bubble stays "open" for further merging. Once the gap
// between the previous list update and the next one exceeds this window, the
// next update starts a fresh bubble instead of silently extending the old one.
private const val LIST_MESSAGE_MERGE_WINDOW_MS = 10L * 60L * 1000L

// From this many characters up, a search query matches *parts* of words: the
// DAO's `LIKE '%…%'` is taken as the answer and the whole-word narrowing pass
// is skipped. Two is the floor because a single letter as a substring matches
// very nearly every message in the database — the cap would hand back the
// newest rows regardless of what was typed — while two letters already carry
// enough intent to answer mid-word, which is what makes search useful while it
// is still being typed and what finds "Geschenk" inside "Geburtstagsgeschenk".
private const val PARTIAL_MATCH_MIN_LENGTH = 2
internal const val DECRYPT_ERROR_PLACEHOLDER = "[Encrypted message — unable to decrypt]"
private const val MAX_INLINE_THUMB_RECEIVE_BYTES = 8 * 1024
private const val MAX_INLINE_THUMB_B64_CHARS = 16 * 1024

@Singleton
class MessageRepositoryImpl @Inject constructor(
    private val messageDao: MessageDao,
    private val chatDao: ChatDao,
    private val messageSource: MessageSource,
    private val authSource: AuthSource,
    private val signalManager: SignalManager,
    private val outboxSender: OutboxSender,
    private val outboxScheduler: OutboxScheduler,
    private val outboxFiles: OutboxFiles,
    private val blockCheck: BlockCheck,
    private val messageWriter: MessageWriter,
    private val chatRepository: dagger.Lazy<ChatRepository>,
    private val listRepository: dagger.Lazy<ListRepository>,
    private val mediaFileManager: MediaFileManager,
    private val videoTranscoder: VideoTranscoder,
    private val preferencesDataStore: PreferencesDataStore,
    private val connectivityManager: ConnectivityManager,
    private val userSource: UserSource,
    private val sendClock: SendClock,
    private val activeChatTracker: ActiveChatTracker,
    private val mediaBackfillScheduler: MediaBackfillScheduler,
    private val documentFiles: DocumentFiles,
    private val stickerDao: StickerDao,
    private val stickerFiles: StickerFiles,
    private val syncStateDao: MessageSyncStateDao,
) : MessageRepository {

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One lock per message id shared across all three receive paths (open-chat
    // listener, chat-list sync, and push reconcile) so two concurrent readers
    // never decrypt the same Signal ciphertext twice against an advancing ratchet.
    internal val receiveLocks = KeyedMutex<String>()

    override val uploadProgress: StateFlow<Map<String, Float>> = outboxSender.uploadProgress
    override val downloadStates: StateFlow<Map<String, MediaDownloadState>>
        get() = mediaFileManager.downloadStates

    // The block list is read once per backend snapshot on receive, and each
    // read was a round-trip to the backend. It goes through a short-lived cache:
    // the block list changes at human speed, so a few seconds of staleness costs
    // nothing while the round trip sat in front of the message the user is
    // waiting to see. The per-peer read in front of a send is BlockCheck's.
    private val blockCacheMutex = Mutex()
    private var blockedIdsCache: Set<String>? = null
    private var blockedIdsCacheUid: String? = null
    private var blockedIdsCachedAt = 0L

    /**
     * The set of users [userId] has blocked, cached for [BLOCK_CACHE_TTL_MS].
     * Fails open (empty set) on error: a transient fetch failure must not hide
     * every message, at the cost of blocked senders rendering until the next
     * successful refresh.
     */
    private suspend fun blockedUserIds(userId: String, chatId: String): Set<String> {
        if (userId.isEmpty()) return emptySet()
        blockCacheMutex.withLock {
            val cached = blockedIdsCache
            if (cached != null && blockedIdsCacheUid == userId &&
                System.currentTimeMillis() - blockedIdsCachedAt < BLOCK_CACHE_TTL_MS
            ) {
                return cached
            }
            return try {
                userSource.getBlockedUserIds(userId).also {
                    blockedIdsCache = it
                    blockedIdsCacheUid = userId
                    blockedIdsCachedAt = System.currentTimeMillis()
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Log.w(TAG, "observeMessages: block-list fetch failed for chat=$chatId — block filtering degraded", e)
                emptySet()
            }
        }
    }

    private sealed interface BlockVerdict {
        data object Clear : BlockVerdict
        data object Blocked : BlockVerdict
        class Unknown(val cause: Exception) : BlockVerdict
    }

    /** Whether [senderId] may send to [target]: the cached block-list read, with an unanswerable one as its own verdict. */
    private suspend fun blockVerdict(senderId: String, target: SendTarget?): BlockVerdict {
        val peer = target?.peerId ?: return BlockVerdict.Clear
        return try {
            if (blockCheck.isBlocked(senderId, peer)) BlockVerdict.Blocked else BlockVerdict.Clear
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            BlockVerdict.Unknown(e)
        }
    }

    /**
     * The strict rule, for a send written directly (a timer): a definite block and
     * an unanswerable check both refuse it — nothing would ask again later.
     */
    private suspend fun ensureNotBlocked(senderId: String, target: SendTarget) {
        when (val verdict = blockVerdict(senderId, target)) {
            BlockVerdict.Blocked -> throw RecipientBlockedException()
            is BlockVerdict.Unknown -> throw verdict.cause
            BlockVerdict.Clear -> Unit
        }
    }

    /**
     * The rule in front of a queued send. A definite block refuses it —
     * [RecipientBlockedException], the row lands FAILED, the banner shows as it
     * always has. A check that cannot be answered (offline, the block list not
     * cached) lets the row queue: `OutboxWorker` runs the authoritative check
     * once it is online, and a block there is a permanent failure.
     */
    private suspend fun refuseIfBlocked(senderId: String, target: SendTarget?) {
        when (val verdict = blockVerdict(senderId, target)) {
            BlockVerdict.Blocked -> throw RecipientBlockedException()
            is BlockVerdict.Unknown ->
                Log.w(TAG, "block check unanswerable for target=$target — queuing, the worker asks again online", verdict.cause)
            BlockVerdict.Clear -> Unit
        }
    }

    /**
     * Who a send by [senderId] into [chatId] is for, from the chat's local row.
     * Every send that writes a row gets its target here: once per send, before
     * the row is built, so a refusal ([ChatNotReadyException]) leaves nothing
     * behind. Read fresh every time, since a cached answer could outlive a change
     * of the chat. The broadcast fan-out writes no row and addresses each list
     * member itself.
     */
    private suspend fun sendTargetFor(chatId: String, senderId: String): SendTarget =
        try {
            SendTarget.forChat(chatId, chatDao.getChatById(chatId), senderId)
        } catch (e: ChatNotReadyException) {
            Log.w(TAG, "send refused — $e")
            throw e
        }

    /** Text, media, voice, location, sticker and GIF: resolve the target, record it on the row, queue. */
    private suspend fun queueSend(
        message: Message,
        mimeType: String? = null,
        outboxImageQuality: String? = null,
        outboxIncludeMetadata: Boolean? = null,
    ): Message {
        val row = MessageEntity.outbox(
            message = message,
            target = sendTargetFor(message.chatId, message.senderId),
            outboxImageQuality = outboxImageQuality,
            outboxIncludeMetadata = outboxIncludeMetadata,
        )
        messageDao.insertOutbox(row)
        return enqueueSend(row, mimeType)
    }

    /**
     * Copies a send's input to where the worker can read it after the process,
     * and with it a picker grant, are gone — unless the row has already uploaded
     * (a forward, a resumed row) or points at a file the app keeps. The row then
     * points at the copy. A DOCUMENT's [mimeType] travels as the copy's extension.
     */
    private suspend fun stageInput(row: MessageEntity, mimeType: String?) {
        val localUri = row.localUri ?: return
        if (row.mediaUrl != null) return
        val staged = outboxFiles.stage(row.id, localUri, mimeType)?.also { messageDao.updateLocalUri(row.id, it) }
        // A provider that reports no size got past the check before the insert; the
        // copy's real length is the last word. The row goes FAILED (failSendOnError).
        val type = parseMessageType(row.type)
        if (type in SIZE_LIMITS) {
            val copy = (staged ?: localUri).takeIf { it.startsWith("/") }?.let(::File)
            try {
                ensureWithinSizeLimit(type, copy?.length())
            } catch (e: MediaLimitException) {
                outboxFiles.delete(row.id)
                throw e
            }
        }
    }

    /** Refuses a file larger than its [type] accepts. An unknown [size] passes: the staged copy is measured later. */
    private fun ensureWithinSizeLimit(type: MessageType, size: Long?) {
        val (limit, what) = SIZE_LIMITS[type] ?: return
        if ((size ?: 0L) <= limit) return
        throw MediaLimitException("$what over ${formatFileSize(limit)} can't be sent")
    }

    /**
     * What follows an optimistic insert or a FAILED → SENDING flip: the block
     * check against [blockTarget] (`null`: none), the staged input, the worker.
     * Returns as soon as the work is enqueued — the row is SENDING and
     * `OutboxWorker` owns it from here. Anything that throws before that marks
     * the row FAILED ([failSendOnError]).
     *
     * Not cancellable: the caller runs in the chat's scope, and a user leaving
     * the chat between the insert and the enqueue would otherwise leave a
     * SENDING row no work owns until the next app start — when the picker's
     * grant is gone. The phase is short (a cached read, a file copy, an enqueue).
     */
    private suspend fun enqueueSend(
        row: MessageEntity,
        mimeType: String? = null,
        blockTarget: SendTarget? = row.sendTarget,
        retry: Boolean = false,
    ): Message = failSendOnError(row.id) {
        withContext(NonCancellable) {
            refuseIfBlocked(row.senderId, blockTarget)
            stageInput(row, mimeType)
            if (retry) outboxScheduler.retryNow(row.id, row.needsUpload) else outboxScheduler.enqueue(row.id, row.needsUpload)
            row.toDomain()
        }
    }

    override fun getMessages(chatId: String): Flow<List<Message>> {
        val currentUid = authSource.currentUserId ?: ""

        return channelFlow {
            // No SENDING → FAILED flip on chat entry any more: a SENDING row is a
            // live queued send that OutboxWorker owns, whether or not this chat is open.
            downloadPendingMediaForChat(chatId)
            launch {
                try {
                try {
                    signalManager.ensureInitialized()
                } catch (t: Throwable) {
                    t.rethrowIfCancellation()
                    Log.w(TAG, "observeMessages: Signal init failed — incoming encrypted messages may not decrypt", t)
                }
                // Every backend snapshot carries the *whole* message collection, so
                // reconciling it is O(chat length). Remember the exact RawMessage we
                // last reconciled for each id and skip the ones that did not change:
                // a receipt write on one message would otherwise re-walk (and hit Room
                // once per message for) the entire history. Scoped to this collection,
                // so re-entering the chat always does a full pass.
                val reconciled = HashMap<String, RawMessage>()
                messageSource.observeMessages(chatId)
                    // conflate(), not collectLatest(): a snapshot is complete state, so
                    // dropping intermediate ones is free — but *cancelling* a reconcile
                    // pass mid-list is not. A burst of receipt writes (one snapshot per
                    // write) used to restart the loop from index 0 every time, so the
                    // newest message at the tail could be cancelled before its Room
                    // insert on every pass and never appear until the burst stopped.
                    .conflate()
                    .collect { rawList ->
                        val blocked = blockedUserIds(currentUid, chatId)
                        for (raw in rawList) {
                            // Skip messages from users the current user has blocked.
                            // Log so "message isn't appearing" scenarios are diagnosable via logcat.
                            // Checked before the unchanged-skip so an unblock re-admits
                            // the message on the next snapshot instead of staying hidden.
                            if (raw.senderId != currentUid && raw.senderId in blocked) {
                                Log.d(TAG, "observeMessages: filtered blocked sender=${raw.senderId} msg=${raw.id} chat=$chatId")
                                continue
                            }
                            if (reconciled[raw.id] == raw) continue

                            reconcileRawMessage(raw, currentUid, chatId)
                            reconciled[raw.id] = raw
                        }
                    }
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                Log.e(TAG, "observeMessages: remote pipeline failed for chat=$chatId — serving cached messages only", t)
            }
            }

            messageDao.getMessagesByChatId(chatId)
                .conflate()
                .map { entities -> entities.map { it.toDomain() } }
                // Room re-emits on every write to the table, including the outbox
                // columns Message does not carry; an unchanged list stops here
                // instead of re-running the chat's whole message pipeline.
                .distinctUntilChanged()
                // toDomain() re-parses several JSON columns per row, for the whole
                // chat, on every emission. Collectors run on viewModelScope's main
                // dispatcher, so without this the mapping janks the frame that a
                // status write or a new message lands on.
                .flowOn(Dispatchers.Default)
                .collect { send(it) }
        }
    }

    private enum class AutoDownloadMode {
        NONE,
        IN_PROCESS,
        WORK_MANAGER,
    }

    /**
     * Reconciles one backend snapshot row into Room: soft-deletes, reaction and
     * status updates, the optimistic-echo guard for our own sends, and
     * decrypt-then-insert for incoming messages.
     *
     * Serialized per `raw.id` via [receiveLocks] across all three receive paths
     * (open-chat listener, chat-list sync, and push reconcile) so concurrent
     * arrivals never double-decrypt one Signal message.
     *
     * Returns the resulting domain [Message] when present in Room, or `null`
     * when skipped (e.g. an un-usable row or a pending optimistic own send).
     */
    private suspend fun reconcileRawMessage(
        raw: RawMessage,
        currentUid: String,
        chatId: String,
        autoDownloadMode: AutoDownloadMode = AutoDownloadMode.IN_PROCESS,
        syncLists: Boolean = true,
    ): Message? = receiveLocks.withLock(raw.id) {
        val existing = messageDao.getMessageById(raw.id)

        // Handle deletion update for any message (own or incoming)
        if (existing != null && existing.deletedAt == null && raw.deletedAt != null) {
            messageDao.softDeleteMessage(raw.id, raw.deletedAt!!)
            return@withLock existing.toDomain().copy(deletedAt = raw.deletedAt, content = "")
        }

        // Update reactions from remote even if message is already cached
        if (existing != null && existing.reactions != raw.reactions) {
            val reactionsJson = JSONObject().apply {
                raw.reactions.forEach { (k, v) -> put(k, v) }
            }.toString()
            messageDao.updateReactions(raw.id, reactionsJson)
        }

        if (raw.senderId == currentUid) {
            if (existing != null) {
                acknowledgeOwnEcho(raw, existing)
                return@withLock existing.toDomain()
            }
            // Skip if there's a pending optimistic message being replaced
            val pending = messageDao.getPendingSendingMessage(raw.chatId, raw.timestamp, raw.senderId)
            if (pending != null) return@withLock null
            val content = raw.content ?: "[Sent message]"
            val message = raw.toMessage(content)
            messageDao.upsertRecord(MessageRecord.fromDomain(message))
            return@withLock message
        }

        if (existing != null && existing.editedAt == raw.editedAt && existing.deletedAt == raw.deletedAt) {
            return@withLock existing.toDomain()
        }

        // Determine whether this message needs Signal decryption.
        val hasEncryptedEdit = raw.editCiphertext != null && raw.editSignalType != null
        val needsDecryption = raw.ciphertext != null && raw.signalType != null
                && !hasEncryptedEdit
                && !(raw.editedAt != null && raw.content != null)

        // Guard: skip messages with no usable content (unless deleted).
        if (raw.deletedAt == null && !needsDecryption && !hasEncryptedEdit && raw.content == null) {
            return@withLock existing?.toDomain()
        }

        // Wrap decrypt+save in NonCancellable so that cancelling the
        // collector (the user leaving the chat or a sync cancelling mid-flight)
        // cannot interrupt between Signal decryption (which advances the ratchet)
        // and the Room insert (which records that decryption happened).
        withContext(NonCancellable) {
            var inlineThumbB64: String? = null
            val message = when {
                raw.deletedAt != null -> raw.toMessage("")
                hasEncryptedEdit -> {
                    var baseHasValidContent = false
                    val base = when {
                        existing != null -> {
                            baseHasValidContent = existing.content != DECRYPT_ERROR_PLACEHOLDER && existing.deletedAt == null
                            existing.toDomain().copy(
                                status = parseMessageStatus(raw.status),
                                reactions = raw.reactions,
                                readBy = raw.readBy,
                                deliveredTo = raw.deliveredTo,
                                isPinned = raw.isPinned,
                            )
                        }
                        raw.ciphertext != null && raw.signalType != null -> try {
                            val origDecrypted = signalManager.decrypt(
                                raw.senderId,
                                EncryptedMessage(raw.ciphertext, raw.signalType)
                            )
                            val origEnv = MessageEnvelope.decode(origDecrypted)
                            inlineThumbB64 = origEnv.thumb?.inlineB64
                            baseHasValidContent = true
                            origEnv.applyTo(raw.toMessage(origEnv.body))
                        } catch (t: Throwable) {
                            Log.e(TAG, "reconcileRawMessage: original decrypt failed before edit for msg=${raw.id}", t)
                            raw.toMessage(DECRYPT_ERROR_PLACEHOLDER)
                        }
                        else -> {
                            baseHasValidContent = raw.content != null
                            raw.toMessage(raw.content.orEmpty())
                        }
                    }
                    try {
                        val editDecrypted = signalManager.decrypt(
                            raw.senderId,
                            EncryptedMessage(raw.editCiphertext!!, raw.editSignalType!!)
                        )
                        val editEnv = MessageEnvelope.decode(editDecrypted)
                        base.copy(
                            content = editEnv.body,
                            emojiSizes = editEnv.emojiSizes,
                            editedAt = raw.editedAt,
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "reconcileRawMessage: edit decrypt failed for msg=${raw.id} sender=${raw.senderId} chat=$chatId", t)
                        if (baseHasValidContent) {
                            // Preserve decrypted original body and keep prior editedAt so a later sync can retry editCiphertext.
                            base.copy(editedAt = existing?.editedAt)
                        } else {
                            base.copy(content = DECRYPT_ERROR_PLACEHOLDER, editedAt = raw.editedAt)
                        }
                    }
                }
                raw.editedAt != null && raw.content != null -> {
                    when {
                        // Plaintext doc (including LIST diff updates): reconstruct from raw so
                        // listDiff, timestamp, and all backend fields stay up to date.
                        raw.ciphertext == null -> raw.toMessage(raw.content)
                        // Already-decrypted encrypted doc with a legacy plaintext edit:
                        // preserve previously decrypted envelope metadata & media keys.
                        existing != null -> existing.toDomain().copy(
                            content = raw.content,
                            editedAt = raw.editedAt,
                            emojiSizes = raw.emojiSizes,
                            status = parseMessageStatus(raw.status),
                            reactions = raw.reactions,
                            readBy = raw.readBy,
                            deliveredTo = raw.deliveredTo,
                            isPinned = raw.isPinned,
                        )
                        // Unseen encrypted doc that received a legacy plaintext edit before sync:
                        // decrypt original envelope first to recover metadata, then apply edit.
                        raw.signalType != null -> {
                            val base = runCatching {
                                val decrypted = signalManager.decrypt(
                                    raw.senderId,
                                    EncryptedMessage(raw.ciphertext, raw.signalType)
                                )
                                val envelope = MessageEnvelope.decode(decrypted)
                                inlineThumbB64 = envelope.thumb?.inlineB64
                                envelope.applyTo(raw.toMessage(envelope.body))
                            }.getOrElse { raw.toMessage(raw.content) }
                            base.copy(
                                content = raw.content,
                                editedAt = raw.editedAt,
                                emojiSizes = raw.emojiSizes,
                            )
                        }
                        else -> raw.toMessage(raw.content)
                    }
                }
                needsDecryption -> try {
                    val decrypted = signalManager.decrypt(
                        raw.senderId,
                        EncryptedMessage(raw.ciphertext!!, raw.signalType!!)
                    )
                    val envelope = MessageEnvelope.decode(decrypted)
                    inlineThumbB64 = envelope.thumb?.inlineB64
                    envelope.applyTo(raw.toMessage(envelope.body))
                } catch (t: Throwable) {
                    Log.e(TAG, "reconcileRawMessage: decrypt failed for msg=${raw.id} sender=${raw.senderId} chat=$chatId", t)
                    // Never overwrite a previously decrypted message with an error placeholder.
                    if (existing != null && existing.content != DECRYPT_ERROR_PLACEHOLDER && existing.deletedAt == null) {
                        existing.toDomain().copy(
                            status = parseMessageStatus(raw.status),
                            reactions = raw.reactions,
                            readBy = raw.readBy,
                            deliveredTo = raw.deliveredTo,
                            isPinned = raw.isPinned,
                        )
                    } else {
                        raw.toMessage(DECRYPT_ERROR_PLACEHOLDER)
                    }
                }
                else -> raw.toMessage(raw.content!!)
            }

            // A record write: the row's localUri, localThumbUri, star and outbox columns are
            // not the backend's to overwrite, and the partial entity cannot.
            writeRecord(MessageRecord.fromDomain(message), existing)

            val savedThumbPath = persistInlineImagePreviewIfPresent(message, existing, inlineThumbB64)
            val persistedMessage = if (savedThumbPath != null) {
                message.copy(localThumbUri = savedThumbPath)
            } else {
                message
            }

            // Auto-download media for incoming messages: foreground chat listener runs
            // in-process on downloadScope; background push routes through WorkManager so
            // Android 12+ process freezing cannot leave dead sockets in inFlightDownloads.
            val needsMediaDownload = persistedMessage.mediaUrl != null &&
                !KlipyUrls.isMedia(persistedMessage.mediaUrl) &&
                existing?.localUri == null &&
                (persistedMessage.type in AUTO_DOWNLOAD_TYPES || (persistedMessage.type == MessageType.VOICE && persistedMessage.isEncryptedMedia))
            val needsThumbDownload = persistedMessage.thumbKey != null &&
                persistedMessage.mediaThumbnailUrl != null &&
                existing?.localThumbUri == null &&
                savedThumbPath == null
            when (autoDownloadMode) {
                AutoDownloadMode.NONE -> Unit
                AutoDownloadMode.IN_PROCESS -> {
                    if (needsMediaDownload) tryAutoDownload(persistedMessage)
                    if (needsThumbDownload) tryAutoDownloadThumbnail(persistedMessage)
                }
                AutoDownloadMode.WORK_MANAGER -> {
                    if (needsMediaDownload || needsThumbDownload) {
                        enqueuePushDownloadLater()
                    }
                }
            }

            // Sync shared/unshared list to Room so ListsScreen updates immediately.
            if (syncLists && persistedMessage.type == MessageType.LIST && persistedMessage.listId != null &&
                (persistedMessage.listDiff?.shared == true || persistedMessage.listDiff?.unshared == true)
            ) {
                listRepository.get().fetchAndCacheList(persistedMessage.listId!!)
            }
            persistedMessage
        }
    }

    private suspend fun persistInlineImagePreviewIfPresent(
        message: Message,
        existing: MessageEntity?,
        inlineB64: String?,
    ): String? {
        if (message.type != MessageType.IMAGE || existing?.localThumbUri != null || inlineB64.isNullOrBlank()) {
            return null
        }
        val trimmed = inlineB64.trim()
        if (trimmed.length > MAX_INLINE_THUMB_B64_CHARS) {
            Log.w(TAG, "persistInlineImagePreviewIfPresent: oversized base64 payload (${trimmed.length} chars) for msg=${message.id}")
            return null
        }
        return try {
            val bytes = Base64.getDecoder().decode(trimmed)
            if (bytes.isEmpty() || bytes.size > MAX_INLINE_THUMB_RECEIVE_BYTES) {
                Log.w(TAG, "persistInlineImagePreviewIfPresent: invalid decoded length (${bytes.size} B) for msg=${message.id}")
                return null
            }
            val file = mediaFileManager.saveLocalThumbnailBytes(message.id, bytes)
            messageDao.updateLocalThumbUri(message.id, file.absolutePath)
            file.absolutePath
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "persistInlineImagePreviewIfPresent: ignoring corrupt inline preview for msg=${message.id}", e)
            null
        }
    }

    /**
     * Wraps what runs between a send's optimistic insert and its enqueue (or, for
     * a timer, its direct write) so any failure flips the row at [messageId] to
     * FAILED — restoring the retry affordance — before rethrowing. Cancellation is
     * a control-flow signal — the user left the chat — so the row is left SENDING;
     * a queued row stays the worker's, and `OutboxScheduler.requeueAll` re-queues
     * it on the next start if the enqueue itself never happened.
     */
    private suspend fun <T> failSendOnError(messageId: String, block: suspend () -> T): T {
        try {
            return block()
        } catch (t: Throwable) {
            if (t !is CancellationException) {
                Log.w(TAG, "Send failed for msg=$messageId — marking FAILED", t)
                runCatching { messageDao.updateMessageStatus(messageId, MessageStatus.FAILED.name) }
                    .onFailure { Log.w(TAG, "Could not mark msg=$messageId as FAILED", it) }
            }
            throw t
        }
    }

    /**
     * Send a text message to a chat.
     *
     * Who it is for — the peer the block check asks about and Signal encrypts
     * for, or nobody for a group or broadcast chat — comes from the chat's local
     * row ([sendTargetFor]). A chat that row cannot address is refused with
     * [ChatNotReadyException] before anything is written.
     */
    override suspend fun sendMessage(
        chatId: String,
        content: String,
        replyToId: String?,
        mentions: List<String>,
        emojiSizes: Map<Int, Float>
    ): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()

        val optimisticMessage = Message(
            id = tempId,
            chatId = chatId,
            senderId = senderId,
            content = content,
            type = MessageType.TEXT,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            replyToId = replyToId,
            mentions = mentions,
            emojiSizes = emojiSizes
        )
        queueSend(optimisticMessage)
    }

    /**
     * An acknowledged message is tombstoned on the backend and soft-deleted here.
     *
     * An own message the backend has not acknowledged — queued, in flight or
     * given up on — takes the outbox's tombstone path instead (plan §2.5).
     * Cancelling its work is not enough: a first attempt's `set()` the SDK has
     * persisted still replays on reconnect, and a hard-deleted local row would be
     * re-inserted by its own echo. So the row stays, soft-deleted (the echo then
     * finds it, and `OutboxJob` reads it as a tombstone whether it was SENDING or
     * FAILED), its staged input goes, and a REPLACE run asks `OutboxSender` to
     * write the tombstone only if the document exists.
     */
    override suspend fun deleteMessage(chatId: String, messageId: String): Result<Unit> = resultOf {
        val deletedAt = System.currentTimeMillis()
        val row = messageDao.getMessageById(messageId)
        if (row != null && row.senderId == authSource.currentUserId && row.isUnacknowledged) {
            messageDao.softDeleteMessage(messageId, deletedAt)
            outboxFiles.delete(messageId)
            outboxScheduler.retryNow(messageId, uploads = false)
            return@resultOf
        }
        messageSource.deleteMessage(chatId, messageId)
        messageDao.softDeleteMessage(messageId, deletedAt)
    }

    override suspend fun updateMessageStatus(chatId: String, messageId: String, status: String): Result<Unit> = resultOf {
        messageSource.updateMessageStatus(chatId, messageId, status)
        messageDao.updateMessageStatus(messageId, status)
    }

    override suspend fun editMessage(chatId: String, messageId: String, newContent: String, emojiSizes: Map<Int, Float>): Result<Unit> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val target = sendTargetFor(chatId, senderId)
        val editedAt = System.currentTimeMillis()
        val encrypted = messageWriter.encodeEdit(newContent, emojiSizes, target)
        if (encrypted != null) {
            messageSource.editEncryptedMessage(
                chatId = chatId,
                messageId = messageId,
                ciphertext = encrypted.ciphertext,
                signalType = encrypted.signalType,
                editedAt = editedAt,
            )
        } else {
            messageSource.editMessage(chatId, messageId, newContent, editedAt, emojiSizes)
        }
        messageDao.editMessage(messageId, newContent, editedAt, emojiSizes)
    }

    /**
     * Send a media (image / video / document) message to a chat.
     *
     * @param imageQuality per-image override from the send preview; `null` falls
     *   back to the global preference, so a caller that never offers the choice —
     *   the share sheet, a retry — behaves consistently with Settings.
     *
     * An `image/gif` goes out as a `GIF` message, bytes untouched: the image
     * route would re-encode it to one still JPEG. That covers the gallery and
     * the share sheet. A caller whose GIF went through the editor passes the
     * type of what the editor wrote.
     */
    override suspend fun sendMediaMessage(
        chatId: String,
        uri: String,
        mimeType: String,
        caption: String,
        imageQuality: ImageQuality?,
        fileName: String?,
    ): Result<Message> = if (mimeType.equals(GIF_MIME_TYPE, ignoreCase = true)) {
        sendGifMessage(chatId, uri, GIF_MIME_TYPE, caption)
    } else resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()
        val isImage = mimeType.startsWith("image/")
        val isVideo = mimeType.startsWith("video/")
        val messageType = when {
            isImage -> MessageType.IMAGE
            isVideo -> MessageType.VIDEO
            else -> MessageType.DOCUMENT
        }
        // Resolved onto the row at compose time: `isHd` drives the HD badge and
        // `outboxImageQuality` / `outboxIncludeMetadata` survive offline queuing,
        // process death, and setting changes before retry.
        val resolvedQuality: ImageQuality?
        val includeMetadata: Boolean?
        if (isImage) {
            resolvedQuality = imageQuality ?: preferencesDataStore.imageQualityFlow.first()
            includeMetadata = preferencesDataStore.includePhotoMetadataFlow.first()
        } else {
            resolvedQuality = null
            includeMetadata = null
        }
        val sendAsHd = resolvedQuality?.isHdBadge ?: false

        // Guard BEFORE the optimistic insert: reject over-limit videos so no dead
        // SENDING row is left behind. MediaLimitException maps to AppError.Validation.
        if (isVideo) videoTranscoder.ensureWithinLimits(Uri.parse(uri))
        // A document's name, size and type travel with it — the bubble's card, the
        // receiver's file extension and the Open-with chooser all read them. Read
        // before the insert, like the video guard above: the row is written whole
        // (a later column update would race the worker), and the size is what the
        // document size limit checks. One provider metadata query, not the bytes.
        val document = if (messageType == MessageType.DOCUMENT) {
            documentFiles.describe(uri).let { info -> fileName?.let { info.copy(name = it) } ?: info }
        } else {
            null
        }
        // The send sheet refuses these already; this holds the share sheet to it too.
        ensureWithinSizeLimit(messageType, document?.size)

        // Insert the optimistic row BEFORE any IO so the bubble appears immediately
        // and survives a downstream failure (e.g. concurrent-compression OOM when
        // sending two images rapidly). Coil/AsyncImage renders content:// URIs, so
        // the original picked URI works as `localUri` until compression finishes.
        val placeholder = Message(
            id = tempId,
            chatId = chatId,
            senderId = senderId,
            content = caption,
            type = messageType,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            localUri = uri,
            mediaWidth = null,
            mediaHeight = null,
            isHd = sendAsHd,
            fileName = document?.name,
            fileSize = document?.size,
            mimeType = mimeType.takeIf { document != null },
        )
        queueSend(
            message = placeholder,
            mimeType = mimeType,
            outboxImageQuality = resolvedQuality?.name,
            outboxIncludeMetadata = includeMetadata,
        )
    }

    /**
     * A sticker message points at a library sticker and carries no bytes. The row
     * takes everything from the library: the file as `localUri`, the size, and the
     * url when the sticker was uploaded before. A row without a url gets one from
     * `OutboxSender`, which uploads the file only if the backend does not hold it.
     */
    override suspend fun sendStickerMessage(chatId: String, stickerId: String, packId: String?): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        // Before the insert: a sticker that cannot be sent leaves no bubble. Not an
        // IOException: AppError.from would report a missing file as a network error.
        val (sticker, file) = sendableSticker(stickerId)
            ?: throw NoSuchElementException("That sticker is not in the library")
        val sharedPackId = packId?.let { stickerDao.getPack(it) }?.takeIf { it.kind in SHAREABLE_PACK_KINDS }?.id

        queueSend(
            Message(
                id = UUID.randomUUID().toString(),
                chatId = chatId,
                senderId = senderId,
                // The first emoji stands for the sticker in a preview, and is what an older build shows.
                content = sticker.emojis.firstOrNull().orEmpty(),
                type = MessageType.STICKER,
                status = MessageStatus.SENDING,
                timestamp = sendClock.next(),
                localUri = file.absolutePath,
                mediaUrl = sticker.remoteUrl,
                mediaWidth = sticker.width,
                mediaHeight = sticker.height,
                mimeType = parseStickerFormat(sticker.format).mimeType,
                stickerId = stickerId,
                stickerPackId = sharedPackId,
            )
        )
    }

    override suspend fun sendGifMessage(chatId: String, uri: String, mimeType: String, caption: String): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        require(mimeType.startsWith("image/")) { "A GIF message needs an image type, not $mimeType" }
        // Before the insert, like the video guard: an over-limit GIF leaves no dead row.
        ensureWithinSizeLimit(MessageType.GIF, documentFiles.describe(uri).size)

        val placeholder = Message(
            id = UUID.randomUUID().toString(),
            chatId = chatId,
            senderId = senderId,
            content = caption,
            type = MessageType.GIF,
            status = MessageStatus.SENDING,
            timestamp = sendClock.next(),
            localUri = uri,
            // What the upload goes out under, and what names the receiver's file.
            mimeType = mimeType,
        )
        queueSend(placeholder, mimeType)
    }

    /**
     * A pick from Klipy is a message that points at Klipy. The row has the url
     * as returned and no local file, so the outbox stages, uploads and keeps
     * nothing: every step of `OutboxSender` that would is skipped for a row that
     * already has its `mediaUrl`. A sticker names no library sticker and no pack.
     */
    override suspend fun sendOnlineMedia(chatId: String, media: OnlineMedia): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val file = media.send
        // Before the insert: only Klipy's own media may be sent as a url nobody uploaded.
        // MediaLimitException is the send guard that AppError.from shows as a Validation.
        if (!KlipyUrls.isMedia(file.url) || !file.mimeType.startsWith("image/")) {
            throw MediaLimitException("This pick can't be sent")
        }

        queueSend(
            Message(
                id = UUID.randomUUID().toString(),
                chatId = chatId,
                senderId = senderId,
                content = "",
                type = when (media.kind) {
                    OnlineMediaKind.GIF -> MessageType.GIF
                    OnlineMediaKind.STICKER -> MessageType.STICKER
                },
                status = MessageStatus.SENDING,
                timestamp = sendClock.next(),
                mediaUrl = file.url,
                mediaWidth = file.width.takeIf { it > 0 },
                mediaHeight = file.height.takeIf { it > 0 },
                mimeType = file.mimeType,
            )
        )
    }

    override suspend fun retryFailedMessage(messageId: String): Result<Message> = resultOf {
        val entity = messageDao.getMessageById(messageId)
            ?: throw IllegalStateException("Cannot retry unknown message $messageId")
        if (entity.status != MessageStatus.FAILED.name) {
            throw IllegalStateException("Cannot retry message in state ${entity.status}")
        }
        // A retry reads no chat: the target is the one the row recorded at insert —
        // who enqueueSend's block check asks about and who OutboxSender encrypts
        // for. A row that recorded none is refused before the flip, so it stays
        // FAILED and nothing is requeued; the worker would refuse it too rather
        // than guess.
        checkNotNull(entity.sendTarget) { "Cannot retry message $messageId: no recorded target" }
        // Flip the row back to SENDING so the bubble updates immediately, and give
        // it a fresh budget of automatic attempts; failSendOnError reverts it to
        // FAILED if the enqueue itself fails. OutboxSender resumes past whatever the
        // earlier attempts persisted.
        messageDao.requeueForRetry(messageId)
        val queued = entity.copy(record = entity.record.copy(status = MessageStatus.SENDING.name))
        enqueueSend(queued, retry = true)
    }

    override suspend fun addReaction(chatId: String, messageId: String, userId: String, emoji: String): Result<Unit> = resultOf {
        val existing = messageDao.getMessageById(messageId)
        val updatedReactions = (existing?.reactions ?: emptyMap()).toMutableMap()
        updatedReactions[userId] = emoji
        val reactionsJson = JSONObject().apply {
            updatedReactions.forEach { (k, v) -> put(k, v) }
        }.toString()
        messageDao.updateReactions(messageId, reactionsJson)
        messageSource.updateReactions(chatId, messageId, updatedReactions)
    }

    override suspend fun removeReaction(chatId: String, messageId: String, userId: String): Result<Unit> = resultOf {
        val existing = messageDao.getMessageById(messageId)
        val updatedReactions = (existing?.reactions ?: emptyMap()).toMutableMap()
        updatedReactions.remove(userId)
        val reactionsJson = JSONObject().apply {
            updatedReactions.forEach { (k, v) -> put(k, v) }
        }.toString()
        messageDao.updateReactions(messageId, reactionsJson)
        messageSource.updateReactions(chatId, messageId, updatedReactions)
    }

    /**
     * A forward is a queued send like any other: the source message's row, re-stamped
     * for the target chat, goes through the outbox. Its media is already uploaded
     * (`mediaUrl` set), so the worker skips straight to the write. It is addressed
     * from the target chat's row, like every send.
     */
    override suspend fun forwardMessage(message: Message, targetChatId: String): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val target = sendTargetFor(targetChatId, senderId)
        // Before the insert: the source message stays in its chat, so a refusal
        // loses nothing and leaves no FAILED bubble in the target chat.
        refuseIfBlocked(senderId, target)
        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()

        var optimisticMessage = message.copy(
            id = tempId,
            chatId = targetChatId,
            senderId = senderId,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            isForwarded = true,
            replyToId = null,
            reactions = emptyMap(),
            // Mentions name members of the source chat, not of this one.
            mentions = emptyList(),
        ).withLibrarySticker()

        // Never share per-file AES-GCM keys across chats, and never forward an
        // unencrypted Storage blob into an E2EE 1:1 chat: re-stage the local
        // decrypted file and clear remote URLs & keys so OutboxSender uploads a
        // fresh blob under the target chat's encryption mode.
        val isReuploadableMedia = message.mediaUrl != null &&
            !KlipyUrls.isMedia(message.mediaUrl) &&
            message.type != MessageType.STICKER
        val needsFreshMediaUpload = (message.mediaKey != null || message.thumbKey != null) ||
            (isReuploadableMedia && messageWriter.willEncrypt(target))
        if (needsFreshMediaUpload) {
            val decryptedFile = resolveDecryptedLocalFile(message)
                ?: throw IllegalStateException("Cannot forward encrypted media ${message.id}: local file unavailable")
            val stageMime = message.mimeType ?: when (message.type) {
                MessageType.IMAGE -> "image/jpeg"
                MessageType.VIDEO -> "video/mp4"
                MessageType.VOICE -> "audio/aac"
                MessageType.GIF -> GIF_MIME_TYPE
                else -> "application/octet-stream"
            }
            val stagedPath = outboxFiles.stage(tempId, Uri.fromFile(decryptedFile).toString(), stageMime)
                ?: decryptedFile.absolutePath
            optimisticMessage = optimisticMessage.copy(
                localUri = stagedPath,
                localThumbUri = null,
                mediaUrl = null,
                mediaThumbnailUrl = null,
                mediaKey = null,
                mediaIv = null,
                mediaSha256 = null,
                thumbKey = null,
                thumbIv = null,
                thumbSha256 = null,
                // Clear dimensions on IMAGE/VIDEO so OutboxSender produces a fresh
                // durable local file and fresh encrypted video thumbnail for tempId.
                mediaWidth = if (message.type == MessageType.IMAGE || message.type == MessageType.VIDEO) null else message.mediaWidth,
                mediaHeight = if (message.type == MessageType.IMAGE || message.type == MessageType.VIDEO) null else message.mediaHeight,
            )
        }
        val row = MessageEntity.outbox(optimisticMessage, target)
        messageDao.insertOutbox(row)
        enqueueSend(row, blockTarget = null)
    }

    private suspend fun resolveDecryptedLocalFile(message: Message): File? {
        message.localUri?.takeIf { it.startsWith("/") }?.let(::File)?.takeIf { it.isFile && it.canRead() }
            ?.let { return it }
        val url = message.mediaUrl ?: return null
        val downloaded = mediaFileManager.downloadFor(
            chatId = message.chatId,
            messageId = message.id,
            type = message.type,
            mediaUrl = url,
            fileName = message.fileName,
            mimeType = message.mimeType,
            stickerId = message.stickerId,
            encryption = message.mediaEncryption(),
        ) ?: return null
        messageDao.updateLocalUri(message.id, downloaded.absolutePath)
        return downloaded
    }

    /**
     * A forwarded sticker this device holds goes out as the library's sticker: its
     * file, and the url the library row has or `OutboxSender` will ask for. The
     * url it was received with is the first sender's choice. The sticker on screen
     * here is the checked local file, so handing that url on could show the next
     * chat a different picture. A sticker the library does not hold, and any other
     * message, is forwarded as it is.
     */
    private suspend fun Message.withLibrarySticker(): Message {
        if (type != MessageType.STICKER) return this
        val (sticker, file) = sendableSticker(stickerId) ?: return this
        return copy(mediaUrl = sticker.remoteUrl, localUri = file.absolutePath)
    }

    /**
     * The library sticker [stickerId] with its file, when it can be sent: the
     * backend already holds its file, or this device does. `null` otherwise, and
     * for an id that is not a hash, which never reaches the database or a path.
     */
    private suspend fun sendableSticker(stickerId: String?): Pair<StickerEntity, File>? {
        val sticker = stickerId?.takeIf(StickerFiles::isValidId)?.let { stickerDao.getSticker(it) } ?: return null
        val file = stickerFiles.fileFor(sticker.id, parseStickerFormat(sticker.format))
        return (sticker to file).takeIf { sticker.remoteUrl != null || file.isFile }
    }

    override suspend fun sendVoiceMessage(chatId: String, uri: String, durationSeconds: Int): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()

        val optimisticMessage = Message(
            id = tempId,
            chatId = chatId,
            senderId = senderId,
            content = VOICE_MESSAGE_CONTENT,
            type = MessageType.VOICE,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            localUri = uri,
            duration = durationSeconds,
            mimeType = "audio/aac",
        )
        queueSend(optimisticMessage, mimeType = "audio/aac")
    }

    override suspend fun starMessage(messageId: String, starred: Boolean): Result<Unit> = resultOf {
        messageDao.setStarred(messageId, starred)
    }

    override fun getStarredMessages(): Flow<List<Message>> {
        return messageDao.getStarredMessages().map { entities -> entities.map { it.toDomain() } }
    }

    override suspend fun searchMessages(
        chatId: String?,
        query: String,
        filter: MessageSearchFilter,
    ): MessageSearchResults {
        return try {
            // Browse mode (blank query + an active filter) selects by chip, not
            // by text, so it takes the larger cap — see MessageSearchLimits.
            val limit = MessageSearchLimits.forScope(query, chatId)
            val rows = messageDao.searchMessages(
                chatId = chatId,
                query = query,
                // LINKS is a content property, not a MessageType, so it maps to
                // `requireLink` and leaves `type` unconstrained.
                type = filter.type?.toMessageTypeName(),
                requireLink = filter.type == MessageFilterType.LINKS,
                starredOnly = filter.isStarred,
                from = filter.fromMs,
                to = filter.toMs,
                limit = limit,
            )
            // From PARTIAL_MATCH_MIN_LENGTH characters up, LIKE's substring
            // match *is* the answer and every row it returned stands.
            val filtered = if (narrowsToWholeWord(query)) {
                val regex = wordBoundaryRegex(query)
                rows.filter { regex.containsMatchIn(it.content) }
            } else {
                rows
            }
            MessageSearchResults(
                messages = filtered.map { it.toDomain() },
                // Off the raw row count, not `filtered`: where the narrowing pass
                // does run, it runs after SQLite's LIMIT, so a page truncated by
                // the cap can still come back far shorter than it. See
                // MessageSearchResults.
                truncated = rows.size >= limit,
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "searchMessages failed for chat=${chatId ?: "*"} (query length=${query.length})", e)
            MessageSearchResults.EMPTY
        }
    }

    private fun MessageFilterType.toMessageTypeName(): String? = when (this) {
        MessageFilterType.PHOTOS -> MessageType.IMAGE.name
        MessageFilterType.VIDEOS -> MessageType.VIDEO.name
        MessageFilterType.DOCS -> MessageType.DOCUMENT.name
        MessageFilterType.VOICE -> MessageType.VOICE.name
        MessageFilterType.LINKS -> null
    }

    /**
     * Whether [query] still needs the whole-word pass on top of the DAO's
     * `LIKE '%…%'` — true for a single-letter query and nothing else.
     *
     * A single letter is the one query a substring match cannot serve: it hits
     * very nearly every message, so the page would be the newest `limit` rows
     * whatever was typed. Pinned to the whole word it spells, "a" or "I" still
     * means something. From [PARTIAL_MATCH_MIN_LENGTH] up the substring match
     * stands — see that constant.
     *
     * Browse mode (an empty query behind an active chip) has no query to bound,
     * and its media rows carry an empty `content` that no word regex would
     * match, so it must not narrow either.
     */
    private fun narrowsToWholeWord(query: String): Boolean =
        query.isNotEmpty() && query.length < PARTIAL_MATCH_MIN_LENGTH

    private fun wordBoundaryRegex(query: String) =
        Regex("\\b${Regex.escape(query)}\\b", RegexOption.IGNORE_CASE)

    /**
     * Fans [ids] out over [write] instead of awaiting one round trip per id.
     * Receipt writes are independent, so serialising them made opening a chat
     * with N unread messages cost N sequential round trips before the ticks
     * settled — and produced N snapshots for the reconcile loop to chew on.
     * A per-id failure is logged and skipped, matching the previous behaviour.
     */
    private suspend fun forEachReceipt(
        ids: List<String>,
        chatId: String,
        label: String,
        write: suspend (String) -> Unit
    ): Unit = coroutineScope {
        val permits = Semaphore(RECEIPT_WRITE_CONCURRENCY)
        ids.map { id ->
            async {
                try {
                    permits.withPermit { write(id) }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Log.w(TAG, "$label failed for msg=$id chat=$chatId", e)
                }
            }
        }.awaitAll()
    }

    override suspend fun markChatAsDelivered(chatId: String): Result<Unit> = resultOf {
        val userId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val now = System.currentTimeMillis()
        val undeliveredIds = messageSource.getUndeliveredMessageIds(chatId, userId)
        forEachReceipt(undeliveredIds, chatId, "markDelivered") {
            messageSource.markDelivered(chatId, it, userId, now)
        }
    }

    override suspend fun markMessagesAsDelivered(chatId: String, messageIds: List<String>): Result<Unit> = resultOf {
        val userId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val now = System.currentTimeMillis()
        forEachReceipt(messageIds, chatId, "markDelivered") {
            messageSource.markDelivered(chatId, it, userId, now)
        }
        // One Room write so the DAO flow emits once; forward-only, like the
        // backend write, so a receipt landing after the read leaves READ alone.
        messageDao.markDeliveredBatch(messageIds)
    }

    override suspend fun markMessagesAsRead(chatId: String, messageIds: List<String>): Result<Unit> = resultOf {
        val userId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val now = System.currentTimeMillis()
        forEachReceipt(messageIds, chatId, "markRead") {
            messageSource.markRead(chatId, it, userId, now)
        }
        // Batch-update Room in one shot so the DAO flow emits only once
        messageDao.updateMessageStatusBatch(messageIds, MessageStatus.READ.name)
    }

    override fun getSharedMediaForUser(userId: String): Flow<List<Message>> {
        return messageDao.getSharedMediaForUser(userId).map { entities -> entities.map { it.toDomain() } }
    }

    override suspend fun sendBroadcastMessage(
        broadcastChatId: String,
        content: String,
        recipientIds: List<String>
    ): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val timestamp = sendClock.next()

        // 1. Save message to broadcast chat (sender's record)
        val broadcastRemoteId = messageSource.sendPlainMessage(
            chatId = broadcastChatId,
            senderId = senderId,
            messageId = UUID.randomUUID().toString(),
            content = content,
            type = MessageType.TEXT,
            replyToId = null,
            timestamp = timestamp
        )
        val broadcastMessage = Message(
            id = broadcastRemoteId,
            chatId = broadcastChatId,
            senderId = senderId,
            content = content,
            type = MessageType.TEXT,
            status = MessageStatus.SENT,
            timestamp = timestamp
        )
        messageDao.upsertRecord(MessageRecord.fromDomain(broadcastMessage))
        chatDao.updateLastMessage(broadcastChatId, broadcastRemoteId, messageSource.lastContentFor(MessageType.TEXT, content), timestamp)

        // 2. Fan out to each recipient's individual chat
        val semaphore = kotlinx.coroutines.sync.Semaphore(5)
        kotlinx.coroutines.coroutineScope {
            recipientIds.map { recipientId ->
                async {
                    semaphore.acquire()
                    try {
                        // Get or create the 1:1 chat with each recipient
                        val chatResult = chatRepository.get().getOrCreateChat(recipientId)
                        val individualChat = chatResult.getOrThrow()
                        // Send as 1:1 message (encrypted in release, plain in debug).
                        // One fresh id per target chat — the broadcast's own id
                        // must not be reused across collections.
                        val fanOut = Message(
                            id = UUID.randomUUID().toString(),
                            chatId = individualChat.id,
                            senderId = senderId,
                            content = content,
                            type = MessageType.TEXT,
                            status = MessageStatus.SENDING,
                            timestamp = timestamp,
                        )
                        val fanOutRemoteId = messageWriter.send(fanOut, SendTarget.Peer(recipientId))
                        chatDao.updateLastMessage(individualChat.id, fanOutRemoteId, messageSource.lastContentFor(MessageType.TEXT, content), timestamp)
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        // Best-effort delivery to each recipient
                        Log.w(TAG, "sendBroadcastMessage: fan-out failed for recipient=$recipientId", e)
                    } finally {
                        semaphore.release()
                    }
                }
            }.awaitAll()
        }

        broadcastMessage
    }

    override suspend fun sendListMessage(
        chatId: String,
        listId: String,
        listTitle: String,
        listDiff: ListDiff?
    ): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val timestamp = sendClock.next()
        val content = when {
            listDiff?.shared == true -> "\uD83D\uDCCB Shared list: $listTitle"
            listDiff?.unshared == true -> "\uD83D\uDCCB Removed list: $listTitle"
            listDiff?.deleted == true -> "\uD83D\uDCCB Deleted list: $listTitle"
            else -> "\uD83D\uDCCB List updated: $listTitle"
        }

        // Merge into the last message if it's a diff bubble for the same list from this user,
        // but only while the previous update is still within the merge window. Once the gap
        // exceeds LIST_MESSAGE_MERGE_WINDOW_MS, a new bubble is started so later activity is
        // visible instead of silently extending a stale bubble.
        if (listDiff != null && !listDiff.deleted && !listDiff.unshared && !listDiff.shared) {
            val lastEntity = messageDao.getLastMessageByChatId(chatId)
            if (lastEntity != null) {
                val lastMessage = lastEntity.toDomain()
                if (lastMessage.type == MessageType.LIST
                    && lastMessage.listId == listId
                    && lastMessage.listDiff != null
                    && !lastMessage.listDiff.deleted
                    && !lastMessage.listDiff.unshared
                    && !lastMessage.listDiff.shared
                    && lastMessage.senderId == senderId
                    && (timestamp - lastMessage.timestamp) < LIST_MESSAGE_MERGE_WINDOW_MS
                ) {
                    val mergedDiff = ListDiff.accumulate(lastMessage.listDiff, listDiff)
                    messageSource.updateListMessageDiff(chatId, lastMessage.id, content, mergedDiff.toMap(), timestamp)
                    val updatedMessage = lastMessage.copy(
                        content = content,
                        listDiff = mergedDiff,
                        timestamp = timestamp,
                        editedAt = timestamp
                    )
                    messageDao.upsertRecord(MessageRecord.fromDomain(updatedMessage))
                    chatDao.updateLastMessage(chatId, lastMessage.id, messageSource.lastContentFor(MessageType.LIST, content), timestamp)
                    return@resultOf updatedMessage
                }
            }
        }

        val remoteId = messageSource.sendListMessage(
            chatId = chatId,
            senderId = senderId,
            listId = listId,
            content = content,
            timestamp = timestamp,
            listDiff = listDiff?.toMap()
        )

        val message = Message(
            id = remoteId,
            chatId = chatId,
            senderId = senderId,
            content = content,
            type = MessageType.LIST,
            status = MessageStatus.SENT,
            timestamp = timestamp,
            listId = listId,
            listDiff = listDiff
        )
        messageDao.upsertRecord(MessageRecord.fromDomain(message))
        chatDao.updateLastMessage(chatId, remoteId, messageSource.lastContentFor(MessageType.LIST, content), timestamp)
        message
    }

    override suspend fun pinMessage(
        chatId: String,
        messageId: String,
        pinned: Boolean
    ): Result<Unit> = resultOf {
        messageSource.pinMessage(chatId, messageId, pinned)
        // A column update: a whole-row replace would reset an unsent row's outbox columns.
        messageDao.setPinned(messageId, pinned)
    }

    override suspend fun sendLocationMessage(
        chatId: String,
        latitude: Double,
        longitude: Double,
        comment: String
    ): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()
        val content = comment.ifBlank { LOCATION_DEFAULT_CONTENT }

        val optimisticMessage = Message(
            id = tempId,
            chatId = chatId,
            senderId = senderId,
            content = content,
            type = MessageType.LOCATION,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            latitude = latitude,
            longitude = longitude
        )
        queueSend(optimisticMessage)
    }

    override suspend fun sendTimerMessage(
        chatId: String,
        durationMs: Long,
        caption: String?,
        style: TimerAlarmStyle,
        sound: TimerAlarmSound,
    ): Result<Message> = resultOf {
        val senderId = authSource.currentUserId ?: throw Exception(ERR_NOT_AUTHENTICATED)
        require(durationMs > 0L) { "Timer duration must be positive" }
        // Before the optimistic row: a timer into a chat that cannot be addressed
        // leaves no bubble. A timer is never encrypted, so its target only says
        // whose block list to ask.
        val target = sendTargetFor(chatId, senderId)

        val tempId = UUID.randomUUID().toString()
        val timestamp = sendClock.next()
        val content = caption.orEmpty()

        val optimistic = Message(
            id = tempId,
            chatId = chatId,
            senderId = senderId,
            content = content,
            type = MessageType.TIMER,
            status = MessageStatus.SENDING,
            timestamp = timestamp,
            timerDurationMs = durationMs,
            timerStartedAtMs = timestamp,
            timerState = TimerState.RUNNING,
            timerAlarmStyle = style,
            timerAlarmSound = sound,
        )
        messageDao.upsertRecord(MessageRecord.fromDomain(optimistic))

        failSendOnError(tempId) {
            ensureNotBlocked(senderId, target)
            val result = messageSource.sendTimerMessage(
                chatId = chatId,
                senderId = senderId,
                durationMs = durationMs,
                caption = caption,
                timestamp = timestamp,
                style = style,
                sound = sound,
            )

            val sent = optimistic.copy(
                id = result.messageId,
                status = MessageStatus.SENT,
                timerStartedAtMs = result.startedAtMs,
            )
            messageDao.markSent(tempId, MessageRecord.fromDomain(sent), sent.localUri)
            chatDao.updateLastMessage(
                chatId,
                result.messageId,
                messageSource.lastContentFor(MessageType.TIMER, content),
                timestamp,
            )
            sent
        }
    }

    override suspend fun cancelTimer(chatId: String, messageId: String): Result<Unit> = resultOf {
        messageSource.updateTimerState(chatId, messageId, TimerState.CANCELLED.name)
        messageDao.getMessageById(messageId)?.let { existing ->
            messageDao.upsertRecord(existing.record.copy(timerState = TimerState.CANCELLED.name))
        }
    }

    override suspend fun markTimerCompleted(chatId: String, messageId: String): Result<Unit> = resultOf {
        messageSource.updateTimerState(chatId, messageId, TimerState.COMPLETED.name)
        messageDao.getMessageById(messageId)?.let { existing ->
            messageDao.upsertRecord(existing.record.copy(timerState = TimerState.COMPLETED.name))
        }
    }

    override suspend fun pauseTimer(
        chatId: String,
        messageId: String,
        remainingMs: Long,
    ): Result<Unit> = resultOf {
        messageSource.pauseTimer(chatId, messageId, remainingMs)
        messageDao.getMessageById(messageId)?.let { existing ->
            messageDao.upsertRecord(
                existing.record.copy(
                    timerState = TimerState.PAUSED.name,
                    timerRemainingMs = remainingMs,
                )
            )
        }
    }

    override suspend fun resumeTimer(
        chatId: String,
        messageId: String,
    ): Result<Unit> = resultOf {
        val existing = messageDao.getMessageById(messageId) ?: return@resultOf
        val remaining = existing.timerRemainingMs
            ?: throw IllegalStateException("Cannot resume: timerRemainingMs is null for $messageId")
        val newStartedAtMs = messageSource.resumeTimer(chatId, messageId, remaining)
        messageDao.upsertRecord(
            existing.record.copy(
                timerState = TimerState.RUNNING.name,
                timerDurationMs = remaining,
                timerStartedAtMs = newStartedAtMs,
                timerRemainingMs = null,
            )
        )
    }

    override fun getCallLog(): Flow<List<Message>> =
        messageDao.getCallMessages().map { entities -> entities.map { it.toDomain() } }

    override suspend fun syncAllChatMessages(chatIds: List<String>) {
        val currentUid = authSource.currentUserId ?: return
        if (chatIds.isEmpty()) return

        try {
            signalManager.ensureInitialized()
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Log.w(TAG, "syncAllChatMessages: Signal init failed — incoming encrypted messages may not decrypt", t)
        }

        val blockedUserIds = try {
            userSource.getBlockedUserIds(currentUid)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            // Fail open: a transient fetch error must not hide every message,
            // but it means blocked senders may sync until the next pass.
            Log.w(TAG, "syncAllChatMessages: block-list fetch failed — block filtering degraded", e)
            emptySet()
        }

        val semaphore = Semaphore(3)
        val synced = coroutineScope {
            chatIds.map { chatId ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        try {
                            syncChatMessages(chatId, currentUid, blockedUserIds)
                        } catch (t: Throwable) {
                            t.rethrowIfCancellation()
                            Log.w(TAG, "syncAllChatMessages: sync failed for chat=$chatId", t)
                            null
                        }
                    }
                }
            }.awaitAll()
        }.filterNotNull()
        Log.i(
            TAG,
            "syncAllChatMessages: chats=${chatIds.size} failed=${chatIds.size - synced.size} " +
                "restored=${synced.count { it.restored }} documents=${synced.sumOf { it.documents }}"
        )
    }

    /** What one chat's sync did: whether it fetched the chat whole, and how many documents came back. */
    private data class ChatSyncResult(val restored: Boolean, val documents: Int)

    /**
     * One chat's sync: the fetch [MessageSyncPlan] names, the reconcile of what
     * came back, then the chat's state row. The row is written last, so a sync
     * that throws or is cancelled on the way leaves it as it was and the next
     * one repeats the fetch.
     *
     * The cursor comes only from the fetched documents, never from Room. A
     * message this phone queued is the newest row in Room, and a cursor read
     * there would pass a message of the other person that landed before it. A
     * document still waiting for this phone's own write is left out for the same
     * reason: the server does not hold it yet.
     */
    private suspend fun syncChatMessages(
        chatId: String,
        currentUid: String,
        blockedUserIds: Set<String>
    ): ChatSyncResult {
        val state = syncStateDao.getState(chatId)
        val fetch = MessageSyncPlan.fetchFor(state?.restoreGeneration, state?.cursorMs)
        val rawList = when (fetch) {
            MessageSyncPlan.Fetch.Everything -> messageSource.fetchMessages(chatId)
            is MessageSyncPlan.Fetch.After -> messageSource.fetchMessagesAfter(chatId, fetch.timestamp)
        }
        reconcileSynced(chatId, rawList, currentUid, blockedUserIds)
        // The last message's insert runs under NonCancellable and returns even
        // when the sync was cancelled meanwhile.
        currentCoroutineContext().ensureActive()

        val newest = MessageSyncPlan.cursorFrom(
            timestamps = rawList.filterNot { it.hasPendingWrites }.map { it.timestamp },
            nowMs = System.currentTimeMillis(),
        )
        val restored = fetch is MessageSyncPlan.Fetch.Everything
        if (restored) {
            syncStateDao.writeRestored(chatId, MessageSyncPlan.RESTORE_GENERATION, newest ?: 0L)
        } else if (newest != null) {
            syncStateDao.raiseCursor(chatId, MessageSyncPlan.RESTORE_GENERATION, newest)
        }
        return ChatSyncResult(restored, rawList.size)
    }

    private suspend fun reconcileSynced(
        chatId: String,
        rawList: List<RawMessage>,
        currentUid: String,
        blockedUserIds: Set<String>
    ) {
        for (raw in rawList) {
            currentCoroutineContext().ensureActive()
            if (raw.senderId != currentUid && raw.senderId in blockedUserIds) {
                Log.d(TAG, "syncChatMessages: filtered blocked sender=${raw.senderId} msg=${raw.id} chat=$chatId")
                continue
            }
            reconcileRawMessage(
                raw = raw,
                currentUid = currentUid,
                chatId = chatId,
                autoDownloadMode = AutoDownloadMode.NONE,
                syncLists = false,
            )
        }
    }

    /**
     * The one message a push names, through the same locked reconcile as the
     * listener — so it inherits the own-echo guard, the per-message decrypt
     * lock, and auto-download. Skipped for the open chat, whose listener owns
     * it; the blocked-sender filter is the listener's cached read. Returns the
     * reconciled [Message] so the push handler can build a decrypted local
     * notification preview without plaintext ever crossing FCM.
     */
    override suspend fun reconcileFromPush(chatId: String, messageId: String): PushReconcileResult {
        if (activeChatTracker.isActive(chatId)) return PushReconcileResult.Suppressed
        val currentUid = authSource.currentUserId ?: return PushReconcileResult.Unavailable
        return try {
            val raw = fetchMessageWithRetry(chatId, messageId) ?: return PushReconcileResult.Unavailable
            if (raw.senderId != currentUid && raw.senderId in blockedUserIds(currentUid, chatId)) {
                Log.d(TAG, "reconcileFromPush: filtered blocked sender=${raw.senderId} msg=$messageId chat=$chatId")
                return PushReconcileResult.Suppressed
            }
            if ((raw.ciphertext != null && raw.signalType != null) ||
                (raw.editCiphertext != null && raw.editSignalType != null)
            ) {
                signalManager.ensureInitialized()
            }
            val message = reconcileRawMessage(
                raw = raw,
                currentUid = currentUid,
                chatId = chatId,
                autoDownloadMode = AutoDownloadMode.WORK_MANAGER,
            )
            if (message != null) PushReconcileResult.Reconciled(message) else PushReconcileResult.Unavailable
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Log.w(TAG, "reconcileFromPush: failed for msg=$messageId chat=$chatId", t)
            PushReconcileResult.Unavailable
        }
    }

    override suspend fun checkMessageAvailability(chatId: String, messageId: String): MessageAvailability {
        return try {
            if (messageDao.getMessageById(messageId) != null) return MessageAvailability.LOCAL
            val currentUid = authSource.currentUserId ?: return MessageAvailability.UNKNOWN
            val raw = fetchMessageWithRetry(chatId, messageId) ?: return MessageAvailability.GONE
            // The listener drops a blocked sender's messages, so this one will never arrive.
            if (raw.senderId != currentUid && raw.senderId in blockedUserIds(currentUid, chatId)) {
                MessageAvailability.GONE
            } else {
                MessageAvailability.PENDING
            }
        } catch (t: Throwable) {
            t.rethrowIfCancellation()
            Log.w(TAG, "checkMessageAvailability: failed for msg=$messageId chat=$chatId", t)
            MessageAvailability.UNKNOWN
        }
    }

    /**
     * The push's socket tends to come back before the backend's, so the read
     * behind a push can fail on the reconnect instant while the connection is
     * seconds away. A thrown read is tried again a few times; a missing document
     * is an answer and is not.
     */
    private suspend fun fetchMessageWithRetry(chatId: String, messageId: String): RawMessage? {
        repeat(PUSH_FETCH_ATTEMPTS - 1) { attempt ->
            try {
                return messageSource.fetchMessage(chatId, messageId)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Log.d(TAG, "reconcileFromPush: fetch attempt ${attempt + 1} failed for msg=$messageId, retrying", e)
                delay(PUSH_FETCH_RETRY_DELAY_MS)
            }
        }
        return messageSource.fetchMessage(chatId, messageId)
    }

    /**
     * An own message's row against the backend's copy of it. Only an acknowledged
     * snapshot may move the status: with client-set ids the SDK echoes this
     * client's own write — the payload's SENT included — before the server has
     * it, to the listener and, merged into a `get()`, to the sync alike. The
     * acknowledged case also heals a row a send left SENDING or FAILED but whose
     * write landed, and `acknowledge` takes it out of the outbox.
     */
    private suspend fun acknowledgeOwnEcho(raw: RawMessage, existing: MessageEntity) {
        if (raw.hasPendingWrites) return
        // Deleted here, not there: a message deleted while queued whose write
        // landed anyway. Its tombstone is still owed (OutboxJob), and healing the
        // row to SENT would take it out of the queue with the message delivered.
        if (existing.deletedAt != null && raw.deletedAt == null) return
        val remoteStatus = parseMessageStatus(raw.status)
        if (existing.status != remoteStatus.name) {
            messageDao.acknowledge(raw.id, remoteStatus.name)
        }
    }

    /** Writes the backend's columns of a message, as an update when [existing] is in hand. */
    private suspend fun writeRecord(record: MessageRecord, existing: MessageEntity?) {
        if (existing == null) messageDao.upsertRecord(record) else messageDao.updateRecord(record)
    }

    /** The backend's copy of a message as a domain [Message], with [content] decrypted or defaulted by the caller. */
    private fun RawMessage.toMessage(content: String) = Message(
        id = id,
        chatId = chatId,
        senderId = senderId,
        content = content,
        type = parseMessageType(type),
        mediaUrl = mediaUrl,
        mediaThumbnailUrl = mediaThumbnailUrl,
        status = parseMessageStatus(status),
        replyToId = replyToId,
        timestamp = timestamp,
        editedAt = editedAt,
        reactions = reactions,
        isForwarded = isForwarded,
        duration = duration,
        readBy = readBy,
        deliveredTo = deliveredTo,
        pollData = pollData?.let { parsePollFromFirestore(it) },
        mentions = mentions,
        deletedAt = deletedAt,
        emojiSizes = emojiSizes,
        listId = listId,
        listDiff = listDiff?.let { ListDiff.fromMap(it) },
        isPinned = isPinned,
        mediaWidth = mediaWidth,
        mediaHeight = mediaHeight,
        latitude = latitude,
        longitude = longitude,
        isHd = isHd,
        timerDurationMs = timerDurationMs,
        timerStartedAtMs = timerStartedAtMs,
        timerState = timerState?.let { parseTimerState(it) },
        timerRemainingMs = timerRemainingMs,
        timerAlarmStyle = resolveTimerAlarmStyle(timerAlarmStyle, timerSilent),
        timerAlarmSound = resolveTimerAlarmSound(timerAlarmSound),
        fileName = fileName,
        fileSize = fileSize,
        mimeType = mimeType,
        isVideoCall = isVideoCall,
        stickerId = stickerId,
        stickerPackId = stickerPackId,
    )

    private fun downloadPendingMediaForChat(chatId: String) {
        downloadScope.launch {
            try {
                savePendingMediaForChat(chatId, heldBackBy = downloadsHeldBackBy())
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Log.w(TAG, "downloadPendingMediaForChat: scan failed for chat=$chatId", e)
            }
        }
    }

    override suspend fun ensureLocalFile(message: Message): Result<String> = resultOf {
        message.localUri
            ?.takeIf { it.startsWith("/") }
            ?.let(::File)
            // Only a file the FileProvider can grant: the kept copy, or a queued
            // send's staged input (tapping your own document while it uploads).
            ?.takeIf { it.isFile && it.canRead() && (documentFiles.owns(it) || outboxFiles.isStaged(it.path)) }
            ?.let { return@resultOf it.absolutePath }
        val url = message.mediaUrl ?: throw IllegalStateException("Document ${message.id} is not uploaded yet")
        val file = mediaFileManager.downloadFor(
            message.chatId, message.id, message.type, url, message.fileName, message.mimeType, message.stickerId,
            encryption = message.mediaEncryption(),
        ) ?: throw IllegalStateException("Message ${message.id} has no file this device can keep")
        messageDao.updateLocalUri(message.id, file.absolutePath)
        file.absolutePath
    }

    override suspend fun downloadMedia(message: Message, forceRestart: Boolean): Result<String> = resultOf {
        val thumbEnc = runCatching { message.thumbEncryption() }.getOrNull()
        if (thumbEnc != null && message.mediaThumbnailUrl != null && message.localThumbUri == null) {
            runCatching {
                val thumbFile = mediaFileManager.downloadEncryptedThumbnail(
                    message.id,
                    message.mediaThumbnailUrl,
                    thumbEnc,
                    forceRestart = forceRestart,
                )
                messageDao.updateLocalThumbUri(message.id, thumbFile.absolutePath)
            }
        }
        val existingReadable = message.localUri
            ?.takeIf { it.startsWith("/") }
            ?.let(::File)
            ?.takeIf { it.isFile && it.canRead() }
        if (existingReadable != null) {
            mediaFileManager.clearDownloadState(message.id)
            return@resultOf existingReadable.absolutePath
        }
        val file = mediaFileManager.downloadForMessage(message, forceRestart = forceRestart)
            ?: throw IllegalStateException("Message ${message.id} has no downloadable media")
        messageDao.updateLocalUri(message.id, file.absolutePath)
        file.absolutePath
    }

    override suspend fun ensureLocalCopiesForChat(chatId: String) {
        // Unconditional counterpart of downloadPendingMediaForChat: no
        // auto-download-preference gate, because the caller (a media browse in
        // in-chat search) is an explicit user view already fetching these files
        // to render them — persisting a local copy just stops the re-download
        // on every re-entry.
        try {
            savePendingMediaForChat(chatId)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "ensureLocalCopiesForChat: scan failed for chat=$chatId", e)
        }
    }

    /**
     * The preference when it holds downloads back right now: `NEVER`, or
     * `WIFI_ONLY` off Wi-Fi. `null` when media may download. It applies to
     * [PREFERENCE_GATED_TYPES] only.
     */
    private suspend fun downloadsHeldBackBy(): AutoDownloadOption? {
        val option = preferencesDataStore.autoDownloadFlow.first()
        return option.takeIf { it == AutoDownloadOption.NEVER || (it == AutoDownloadOption.WIFI_ONLY && !isOnWifi()) }
    }

    /**
     * Download and persist a local copy for every pending media row in [chatId].
     * [heldBackBy] is the preference when it holds downloads back right now
     * ([downloadsHeldBackBy]). Rows of a gated type then stay pending, and `null`
     * downloads everything. What "Wi-Fi only" left behind waits for Wi-Fi in the
     * queued run (its UNMETERED constraint), and so does whatever failed. The
     * per-row try/catch keeps one failed download from aborting the rest.
     */
    private suspend fun savePendingMediaForChat(chatId: String, heldBackBy: AutoDownloadOption? = null) {
        val (pending, left) = messageDao.getMessagesWithoutLocalMediaForChat(chatId)
            .partition { heldBackBy == null || parseMessageType(it.type) !in PREFERENCE_GATED_TYPES }
        val semaphore = Semaphore(PENDING_MEDIA_DOWNLOAD_CONCURRENCY)
        val failed = AtomicBoolean(false)
        if (pending.isNotEmpty()) {
            coroutineScope {
                pending.map { entity ->
                    async {
                        semaphore.withPermit {
                            try {
                                val url = entity.mediaUrl ?: return@withPermit
                                // null: a sticker that was refused. It keeps rendering from its url.
                                val file = mediaFileManager.downloadFor(
                                    chatId, entity.id, parseMessageType(entity.type), url, entity.fileName, entity.mimeType, entity.stickerId,
                                    encryption = entity.mediaEncryption(),
                                ) ?: return@withPermit
                                messageDao.updateLocalUri(entity.id, file.absolutePath)
                            } catch (e: Exception) {
                                e.rethrowIfCancellation()
                                Log.w(TAG, "savePendingMediaForChat: download failed for msg=${entity.id} chat=$chatId", e)
                                failed.set(true)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        // Encrypted video thumbnails are tiny JPEGs needed to render video bubbles
        // even when auto-download holds the full video back.
        val missingThumbs = messageDao.getMessagesWithoutLocalThumbForChat(chatId)
        if (missingThumbs.isNotEmpty()) {
            coroutineScope {
                missingThumbs.map { entity ->
                    async {
                        semaphore.withPermit {
                            val thumbUrl = entity.mediaThumbnailUrl ?: return@withPermit
                            val thumbEnc = entity.thumbEncryption() ?: return@withPermit
                            try {
                                val thumbFile = mediaFileManager.downloadEncryptedThumbnail(entity.id, thumbUrl, thumbEnc)
                                messageDao.updateLocalThumbUri(entity.id, thumbFile.absolutePath)
                            } catch (e: Exception) {
                                e.rethrowIfCancellation()
                                Log.w(TAG, "savePendingMediaForChat: thumb download failed for msg=${entity.id} chat=$chatId", e)
                                failed.set(true)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        if (failed.get() || (heldBackBy == AutoDownloadOption.WIFI_ONLY && left.isNotEmpty())) retryDownloadsLater()
    }

    private fun tryAutoDownload(message: Message) {
        // A pick from Klipy plays from its url and gets no file. Decided before the
        // preference is read, so "Wi-Fi only" queues no retry for it.
        if (KlipyUrls.isMedia(message.mediaUrl)) return
        downloadScope.launch {
            try {
                val heldBackBy = if (message.type in PREFERENCE_GATED_TYPES) downloadsHeldBackBy() else null
                if (heldBackBy != null) {
                    // Not now: the queued run's UNMETERED constraint is what
                    // "Wi-Fi only" waits on, so this message lands once Wi-Fi is back.
                    if (heldBackBy == AutoDownloadOption.WIFI_ONLY) retryDownloadsLater()
                    return@launch
                }

                val file = mediaFileManager.downloadFor(
                    message.chatId, message.id, message.type, message.mediaUrl!!, message.fileName, message.mimeType,
                    message.stickerId,
                    encryption = message.mediaEncryption(),
                ) ?: return@launch
                messageDao.updateLocalUri(message.id, file.absolutePath)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                // The user can still download manually from the bubble; the
                // queued run fetches it by itself once there is a network.
                Log.w(TAG, "tryAutoDownload: download failed for msg=${message.id} chat=${message.chatId}", e)
                retryDownloadsLater()
            }
        }
    }

    private fun tryAutoDownloadThumbnail(message: Message) {
        val thumbUrl = message.mediaThumbnailUrl ?: return
        val thumbEnc = runCatching { message.thumbEncryption() }.getOrNull() ?: return
        downloadScope.launch {
            try {
                val file = mediaFileManager.downloadEncryptedThumbnail(message.id, thumbUrl, thumbEnc)
                messageDao.updateLocalThumbUri(message.id, file.absolutePath)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Log.w(TAG, "tryAutoDownloadThumbnail: failed for msg=${message.id} chat=${message.chatId}", e)
                retryDownloadsLater()
            }
        }
    }

    private fun Message.mediaEncryption(): MediaEncryptionParams? =
        MediaEncryptionParams.resolve(mediaKey, mediaIv, mediaSha256)

    private fun Message.thumbEncryption(): MediaEncryptionParams? =
        MediaEncryptionParams.resolve(thumbKey, thumbIv, thumbSha256)

    private fun MessageEntity.mediaEncryption(): MediaEncryptionParams? =
        MediaEncryptionParams.resolve(mediaKey, mediaIv, mediaSha256)

    private fun MessageEntity.thumbEncryption(): MediaEncryptionParams? =
        MediaEncryptionParams.resolve(thumbKey, thumbIv, thumbSha256)

    /**
     * A download that failed — the network went away under it, typically — or
     * that "Wi-Fi only" declined is handed to a WorkManager run that waits for
     * the right network. Best-effort itself: the daily backfill and the next
     * chat open are the fallbacks.
     */
    private suspend fun retryDownloadsLater() {
        try {
            mediaBackfillScheduler.retryDownloads()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "retryDownloadsLater: could not queue the retry", e)
        }
    }

    private suspend fun enqueuePushDownloadLater() {
        try {
            mediaBackfillScheduler.enqueuePushDownload()
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "enqueuePushDownloadLater: could not queue push download", e)
        }
    }

    private fun isOnWifi(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}
