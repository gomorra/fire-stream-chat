package com.firestream.chat.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.firestream.chat.data.call.CallStateHolder
import com.firestream.chat.data.local.DictationLanguage
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.ScrollPos
import com.firestream.chat.data.timer.ScheduleResult
import com.firestream.chat.data.timer.TimerAlarmScheduler
import com.firestream.chat.di.ApplicationScope
import com.firestream.chat.domain.command.CommandPayload
import com.firestream.chat.domain.command.CommandRegistry
import com.firestream.chat.domain.model.AppError
import com.firestream.chat.domain.model.Chat
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.data.remote.LinkPreviewSource
import com.firestream.chat.data.remote.fcm.ActiveChatTracker
import com.firestream.chat.domain.model.ListType
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageAvailability
import com.firestream.chat.domain.model.MessageFilterType
import com.firestream.chat.domain.model.MessageSearchFilter
import com.firestream.chat.domain.model.ReminderScheduleOutcome
import com.firestream.chat.domain.model.User
import com.firestream.chat.domain.reminder.DateTimeDetector
import com.firestream.chat.data.util.ImageEditRasterizer
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.data.util.SpeechRecognizerManager
import com.firestream.chat.domain.repository.AuthRepository
import com.firestream.chat.domain.repository.ChatRepository
import com.firestream.chat.domain.repository.ListRepository
import com.firestream.chat.domain.repository.MessageRepository
import com.firestream.chat.domain.repository.PollRepository
import com.firestream.chat.domain.repository.ReminderRepository
import com.firestream.chat.domain.model.OnlineMedia
import com.firestream.chat.domain.repository.StickerRepository
import com.firestream.chat.domain.repository.UserRepository
import com.firestream.chat.domain.usecase.chat.CheckGroupPermissionUseCase
import com.firestream.chat.domain.usecase.message.SearchMessagesUseCase
import com.firestream.chat.domain.util.ConnectivityObserver
import com.firestream.chat.domain.util.FileKind
import com.firestream.chat.domain.util.FilePreviewSource
import com.firestream.chat.domain.util.RasterOp
import com.firestream.chat.domain.util.SizeEstimate
import com.firestream.chat.domain.util.SourceImage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.firestream.chat.ui.chat.imageedit.PendingCrop
import java.io.File
import javax.inject.Inject

/** Resolution state of the cross-process persisted scroll position (DataStore). */
internal sealed interface PersistedScrollState {
    data object Loading : PersistedScrollState
    /** [pos] is null when nothing is persisted for this chat. */
    data class Ready(val pos: ScrollPos?) : PersistedScrollState
}

internal data class SnackbarEvent(
    val message: String,
    val actionLabel: String? = null,
    val actionUri: Uri? = null,
)

internal data class ChatUiState(
    val messages: MessagesState = MessagesState(),
    val composer: ComposerState = ComposerState(),
    val overlays: OverlaysState = OverlaysState(),
    val session: SessionState = SessionState(),
    val dictation: DictationState = DictationState(),
    val commands: CommandsState = CommandsState(),
) {
    val broadcastRecipientCount: Int get() = session.broadcastRecipientIds.size
    val avatarUrl: String? get() = session.recipientAvatarUrl ?: session.chatAvatarUrl
    val localAvatarPath: String? get() = session.recipientLocalAvatarPath ?: session.chatLocalAvatarPath
    val displayNameToUserId: Map<String, String> get() = session.participantNameMap.entries.associate { (k, v) -> v to k }
}

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val checkGroupPermissionUseCase: CheckGroupPermissionUseCase,
    private val searchMessagesUseCase: SearchMessagesUseCase,
    private val linkPreviewSource: LinkPreviewSource,
    private val authRepository: AuthRepository,
    private val chatRepository: ChatRepository,
    private val listRepository: ListRepository,
    private val messageRepository: MessageRepository,
    private val reminderRepository: ReminderRepository,
    private val dateTimeDetector: DateTimeDetector,
    private val pollRepository: PollRepository,
    private val userRepository: UserRepository,
    private val stickerRepository: StickerRepository,
    private val preferencesDataStore: PreferencesDataStore,
    private val mediaFileManager: MediaFileManager,
    private val imageEditRasterizer: ImageEditRasterizer,
    private val activeChatTracker: ActiveChatTracker,
    private val speechRecognizerManager: SpeechRecognizerManager,
    private val callStateHolder: CallStateHolder,
    private val commandRegistry: CommandRegistry,
    private val connectivityObserver: ConnectivityObserver,
    private val timerAlarmScheduler: TimerAlarmScheduler,
    /** Handed to the bubbles as-is: a DOCUMENT's preview is the file's, not this chat's state. */
    internal val filePreviews: FilePreviewSource,
    @ApplicationScope private val appScope: CoroutineScope,
    @ApplicationContext private val context: Context
) : ViewModel() {

    val chatId: String = checkNotNull(savedStateHandle["chatId"])
    /**
     * The 1:1 partner the chat was opened with. Display and navigation only,
     * `""` for a non-1:1 chat, never an addressing input: the repository
     * decides who a send is for.
     */
    val partnerIdHint: String = checkNotNull(savedStateHandle["partnerIdHint"])

    // Set when the chat is opened from a reminder/message notification deep link
    // (see Routes.chat(targetMessageId = …)). ChatScreen consumes it once to
    // scroll to and flash that message; null for an ordinary open. The route
    // always carries the query key (empty when absent), so blank ⇒ null (mapped
    // in ChatScreen). Exposed as a StateFlow, not a one-shot read: a warm
    // notification tap for a chat that is already on top re-navigates
    // launchSingleTop, which reuses this ViewModel — a plain `val` read at init
    // would keep the stale target and the jump would never fire.
    val targetMessageId: StateFlow<String?> =
        savedStateHandle.getStateFlow("targetMessageId", null)

    val savedScrollIndex: Int get() = savedStateHandle["scrollIndex"] ?: -1
    val savedScrollOffset: Int get() = savedStateHandle["scrollOffset"] ?: 0

    fun saveScrollPosition(index: Int, offset: Int) {
        savedStateHandle["scrollIndex"] = index
        savedStateHandle["scrollOffset"] = offset
    }

    // Persist cross-process. @ApplicationScope (not viewModelScope) because writes
    // need to outlive onDispose when the user navigates away — viewModelScope is
    // cancelled before the DataStore edit lands.
    fun persistScrollPosition(index: Int, offset: Int) {
        appScope.launch {
            preferencesDataStore.setLastChatScroll(chatId, index, offset)
        }
    }

    // Prefetched in init so the value is already resolved by the time Room's
    // first message emission reaches the screen — the initial scroll position
    // must be known BEFORE the list first composes with data (jump-free first
    // frame; see the SideEffect in ChatScreen).
    private val _persistedScrollState =
        MutableStateFlow<PersistedScrollState>(PersistedScrollState.Loading)
    internal val persistedScrollState: StateFlow<PersistedScrollState> = _persistedScrollState.asStateFlow()

    // Shared mutable state. Handed to every Chat*Manager below — each manager owns a
    // conceptual slice of ChatUiState (messages, composer, overlays, session) and
    // mutates its own slice via `_uiState.update {}`. Managers never read or write
    // each other's slices and never call each other directly; coordination happens
    // only through this one StateFlow.
    private val _uiState = MutableStateFlow(ChatUiState())
    internal val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    val uploadProgress: StateFlow<Map<String, Float>> = messageRepository.uploadProgress
    val downloadStates: StateFlow<Map<String, MediaDownloadState>> = messageRepository.downloadStates

    private val _snackbarEvent = MutableSharedFlow<SnackbarEvent>()
    internal val snackbarEvent: SharedFlow<SnackbarEvent> = _snackbarEvent.asSharedFlow()

    // Managers
    private val pollManager = ChatPollManager(chatId, pollRepository, _uiState, viewModelScope)
    private val searchManager = ChatSearchManager(
        chatId, searchMessagesUseCase, linkPreviewSource, _uiState, viewModelScope
    )
    private val messageActions = ChatMessageActions(
        chatId, partnerIdHint, messageRepository, reminderRepository, stickerRepository, dateTimeDetector,
        _uiState, viewModelScope,
        onReminderScheduled = { outcome ->
            if (outcome == ReminderScheduleOutcome.INEXACT_FALLBACK) {
                commandsManager.setExactAlarmBannerVisible(true)
            }
        },
    )
    private val messageSender = ChatMessageSender(
        chatId, chatRepository, messageRepository, stickerRepository, _uiState, viewModelScope
    )
    private val messageLoader = ChatMessageLoader(
        chatId, listRepository, linkPreviewSource, chatRepository, messageRepository, reminderRepository,
        context, _uiState, viewModelScope
    )
    private val infoManager = ChatInfoManager(
        chatId, partnerIdHint, chatRepository, listRepository, userRepository, stickerRepository, preferencesDataStore,
        checkGroupPermissionUseCase, connectivityObserver, _uiState, viewModelScope
    )
    private val dictationManager = ChatDictationManager(
        speechRecognizerManager, callStateHolder, context, _uiState, viewModelScope
    )
    private val commandsManager = ChatCommandsManager(commandRegistry, _uiState)
    private val timerReactor = ChatTimerReactor(
        chatId = chatId,
        partnerIdHint = partnerIdHint,
        scheduler = timerAlarmScheduler,
        _uiState = _uiState,
        scope = viewModelScope,
        onScheduleResult = { result ->
            if (result == ScheduleResult.INEXACT_FALLBACK) {
                commandsManager.setExactAlarmBannerVisible(true)
            }
        },
    )

    private val fileActions = ChatFileActions(
        messageRepository = messageRepository,
        scope = viewModelScope,
        saveToDownloads = { file ->
            // The type its own extension names: MediaStore appends the extension of
            // a disagreeing type ("notes.md" as text/plain → "notes.md.txt"), and
            // refuses a wildcard. A file of unknown type is bytes.
            val type = FileKind.extensionOf(file.displayName)?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                ?: file.mimeType.takeUnless { '*' in it }
                ?: "application/octet-stream"
            val uri = mediaFileManager.saveToDownloads(Uri.fromFile(File(file.path)), type, file.displayName)
            _snackbarEvent.emit(SnackbarEvent("${file.displayName} saved to Downloads", actionLabel = "Open", actionUri = uri))
        },
        notify = { _snackbarEvent.emit(SnackbarEvent(it)) },
    )

    /** Ids of file messages being fetched for Open / Share / Save — their bubbles show a spinner. */
    internal val preparingFiles: StateFlow<Set<String>> = fileActions.preparing

    /** Files ready to hand to another app; the screen launches the intent. */
    internal val fileLaunches: Flow<FileLaunch> = fileActions.launches

    internal fun openFile(message: Message) = fileActions.request(message, FileAction.OPEN)
    internal fun shareFile(message: Message) = fileActions.request(message, FileAction.SHARE)
    internal fun saveFileToDownloads(message: Message) = fileActions.request(message, FileAction.SAVE)

    // Latest persisted dictation language. Updated via collect of dictationLanguageFlow
    // so startDictation() can synchronously read it from the IconButton onClick path.
    @Volatile
    private var dictationLanguageTag: String = DictationLanguage.GERMAN.tag

    init {
        _uiState.update { it.copy(session = it.session.copy(currentUserId = authRepository.currentUserId ?: "")) }
        viewModelScope.launch {
            val pos = preferencesDataStore.lastChatScrollFlow.first()?.takeIf { it.chatId == chatId }
            _persistedScrollState.value = PersistedScrollState.Ready(pos)
        }
        messageLoader.start()
        infoManager.start()
        dictationManager.init()
        timerReactor.start()
        // Single authoritative "last location" write: every entry path into a
        // chat (list click, notification tap, restore, share, forward) makes
        // this chat the restore target. NavGraph clears it when the user rests
        // on the chat list. @ApplicationScope so the write survives immediate
        // process death after entry.
        appScope.launch {
            preferencesDataStore.setLastOpenChat(chatId, partnerIdHint)
        }
        viewModelScope.launch {
            preferencesDataStore.dictationLanguageFlow.collect { language ->
                dictationLanguageTag = language.tag
            }
        }
    }

    // ── Message loading & visibility ──
    fun setScreenVisible(visible: Boolean) {
        if (visible) activeChatTracker.setActive(chatId)
        else activeChatTracker.clearActive(chatId)
        messageLoader.setScreenVisible(visible)
    }
    fun setAtBottom(atBottom: Boolean) = messageLoader.setAtBottom(atBottom)

    /**
     * Clears `messages.newIncomingReaction` once ChatScreen has turned it into a cue
     * (bubble flash or jump-to-reaction FAB), so the next reaction fires a fresh one.
     */
    internal fun consumeReactionCue() = messageLoader.consumeReactionCue()

    // ── Block state ──
    fun refreshBlockState() = infoManager.refreshBlockState()

    // ── Message sending ──
    fun onTyping(text: String) = messageSender.onTyping(text)
    fun sendMessage(content: String, emojiSizes: Map<Int, Float> = emptyMap()) = messageSender.sendMessage(content, emojiSizes)
    fun sendMediaMessage(uri: Uri, mimeType: String, caption: String = "") = messageSender.sendMediaMessage(uri, mimeType, caption)

    internal fun sendMediaMessages(items: List<PendingMedia>) = messageSender.sendMediaMessages(items)

    /**
     * The global "Image Quality" preference, for the send preview's quality pill.
     *
     * Exposed directly rather than folded into a [ChatUiState] slice: it is a
     * read-only preference belonging to no manager's slice, and it is the
     * *fallback* the preview renders when a `PendingMedia.imageQuality` is still null —
     * the per-item override lives on the item, never here. Eager so the pill has
     * the real value the first time the preview opens rather than flashing the
     * default.
     */
    val defaultImageQuality: StateFlow<ImageQuality> =
        preferencesDataStore.imageQualityFlow
            .stateIn(viewModelScope, SharingStarted.Eagerly, ImageQuality.STANDARD)
    fun sendVoiceMessage(uri: Uri, durationSeconds: Int) = messageSender.sendVoiceMessage(uri, durationSeconds)
    fun sendLocationMessage(latitude: Double, longitude: Double, comment: String = "") = messageSender.sendLocationMessage(latitude, longitude, comment)
    fun retrySend(message: Message) = messageSender.retrySend(message)

    // ── Message actions ──
    fun deleteMessage(messageId: String) = messageActions.deleteMessage(messageId)
    fun startEdit(message: Message) = messageActions.startEdit(message)
    fun cancelEdit() = messageActions.cancelEdit()
    fun confirmEdit(newContent: String, emojiSizes: Map<Int, Float> = emptyMap()) = messageActions.confirmEdit(newContent, emojiSizes)
    fun setReplyTo(message: Message) = messageActions.setReplyTo(message)
    fun clearReplyTo() = messageActions.clearReplyTo()
    fun toggleReaction(messageId: String, emoji: String) = messageActions.toggleReaction(messageId, emoji)
    fun forwardMessage(message: Message, targets: List<Chat>) =
        messageActions.forwardMessage(message, targets) { destination ->
            viewModelScope.launch { _snackbarEvent.emit(SnackbarEvent("Forwarded to $destination")) }
        }
    fun toggleStar(message: Message) = messageActions.toggleStar(message)
    fun togglePin(messageId: String, pinned: Boolean) = messageActions.togglePin(messageId, pinned)
    fun snoozeMessage(message: Message, fireAtMs: Long) = messageActions.snoozeMessage(message, fireAtMs)
    fun cancelReminder(messageId: String) = messageActions.cancelReminder(messageId)
    suspend fun detectSnoozeTime(text: String): Long? = messageActions.detectSnoozeTime(text)

    // ── Search ──
    fun onSearchQueryChange(query: String) = searchManager.onSearchQueryChange(query)

    fun onSearchFilterChange(filter: MessageSearchFilter) {
        ensureLocalCopiesIfBrowsingMedia(filter)
        searchManager.onFilterChange(filter)
    }

    /**
     * The "Shared Media" overflow item: opens search already browsing photos.
     * There is no separate media screen — two per-chat media browsers with
     * different data sources would drift apart.
     */
    fun openSharedMedia() {
        val photos = MessageSearchFilter(type = MessageFilterType.PHOTOS)
        ensureLocalCopiesIfBrowsingMedia(photos)
        searchManager.openSearchWithFilter(photos)
    }

    suspend fun checkMessageAvailability(messageId: String): MessageAvailability =
        messageRepository.checkMessageAvailability(chatId, messageId)

    fun onSearchLinkVisible(message: Message) = searchManager.onLinkResultVisible(message)
    fun toggleSearch() = searchManager.toggleSearch()
    fun clearSearch() = searchManager.clearSearch()

    /**
     * The outcome of travelling to a tapped search result.
     *
     * On success the overlay closes, as it always has. On failure it stays
     * open — the user's results took a query to produce and are worth more than
     * a tidy screen — and a snackbar says why nothing happened, so the tap
     * isn't silently inert.
     *
     * This can only bite once the search query and the message list disagree
     * about what is loaded; see the call site in ChatScreen.
     */
    fun onSearchResultOpened(reached: Boolean) {
        if (reached) {
            clearSearch()
        } else {
            viewModelScope.launch {
                _snackbarEvent.emit(SnackbarEvent(message = "Message no longer available"))
            }
        }
    }

    // Guarantees a durable local copy of the chat's media the first time a media
    // browse opens: the grid is about to fetch these files over the network to
    // render them anyway, so saving them stops the same (often large, old,
    // remote-only) files being re-downloaded on every re-entry. Carried over
    // from the deleted SharedMediaViewModel.
    //
    // Stays on @ApplicationScope, and stays here rather than moving into
    // ChatSearchManager: that manager is constructed with viewModelScope, so
    // homing this there would silently downgrade the guarantee the scope choice
    // exists for — the saves must finish when the user backs straight out.
    private var localCopiesEnsured = false

    private fun ensureLocalCopiesIfBrowsingMedia(filter: MessageSearchFilter) {
        val browsingMedia = filter.type == MessageFilterType.PHOTOS ||
            filter.type == MessageFilterType.VIDEOS
        if (!browsingMedia || localCopiesEnsured) return
        localCopiesEnsured = true
        appScope.launch { messageRepository.ensureLocalCopiesForChat(chatId) }
    }

    // ── Polls ──
    fun sendPoll(question: String, options: List<String>, isMultipleChoice: Boolean, isAnonymous: Boolean) =
        pollManager.sendPoll(question, options, isMultipleChoice, isAnonymous)
    fun votePoll(messageId: String, optionIds: List<String>) = pollManager.votePoll(messageId, optionIds)
    fun closePoll(messageId: String) = pollManager.closePoll(messageId)

    // ── Mentions ──
    fun onTypingWithMentions(text: String) {
        messageSender.onTyping(text)
        infoManager.updateMentionCandidates(text)
    }
    fun selectMention(user: User, currentText: String): String = infoManager.selectMention(user, currentText)

    // ── Lists ──
    fun createAndSendList(title: String, type: ListType) = infoManager.createAndSendList(title, type)

    // ── Emoji ──
    fun addRecentEmoji(emoji: String) = infoManager.addRecentEmoji(emoji)

    // ── Stickers ──
    fun sendSticker(stickerId: String, packId: String?) = messageSender.sendSticker(stickerId, packId)

    fun sendKeyboardContent(uri: Uri, mimeType: String, onHandled: () -> Unit) =
        messageSender.sendKeyboardContent(uri, mimeType, onHandled)

    /** Sends a pick from the GIFs tab or the online stickers. [onSent] runs once it is queued. */
    fun sendOnlineMedia(media: OnlineMedia, onSent: () -> Unit) = messageSender.sendOnlineMedia(media, onSent)

    /** Flips a sticker's favourite state. [message] is the bubble it was tapped in, null for a pick from the library. */
    fun toggleStickerFavourite(stickerId: String, message: Message? = null) =
        messageActions.toggleStickerFavourite(stickerId, message) { line ->
            viewModelScope.launch { _snackbarEvent.emit(SnackbarEvent(line)) }
        }

    /** Saves the emojis and names a library sticker was given in the sticker sheet's edit. */
    fun saveStickerWords(stickerId: String, emojis: List<String>, names: List<String>, stopAutoNaming: Boolean) =
        messageActions.saveStickerWords(stickerId, emojis, names, stopAutoNaming) { line ->
            viewModelScope.launch { _snackbarEvent.emit(SnackbarEvent(line)) }
        }

    // ── Image editing ──

    /**
     * Approximate output dimensions and byte size for sending [uri] at
     * [quality] — what the quality sheet's three rows are labelled with.
     *
     * The rasterizer is injected here rather than into the sheet so no editor
     * composable touches Hilt (`docs/plans/image-editor.md` §2.2): every one
     * of them takes plain lambdas and is constructible in a Robolectric test
     * with a fake.
     */
    internal suspend fun estimateSendSize(uri: Uri, quality: ImageQuality): SizeEstimate? =
        imageEditRasterizer.estimateSize(uri, quality)

    /** The source's true dimensions and file size — what a resize preset is labelled from. */
    internal suspend fun probeEditSource(uri: Uri): SourceImage? =
        imageEditRasterizer.probeSource(uri)

    /**
     * [ops] applied at screen resolution, for an editor screen to display while
     * the user is still deciding. Nothing is written to disk.
     */
    internal suspend fun renderEditPreview(
        uri: Uri,
        ops: List<RasterOp>,
        maxDimension: Int,
    ): Bitmap? = imageEditRasterizer.preview(uri, ops, maxDimension)

    /**
     * The downscaled copy a blur stroke reveals on the draw screen.
     *
     * Routed through the rasterizer rather than computed on the screen so the
     * mosaic the user checks a redaction against is the same one the flatten
     * writes — the difference between a preview that promises and a file that
     * delivers (`docs/plans/image-editor.md` §3, Phase 4).
     */
    internal suspend fun pixelateForEditor(bitmap: Bitmap): Bitmap? =
        withContext(Dispatchers.Default) {
            runCatching { imageEditRasterizer.pixelate(bitmap) }.getOrNull()
        }

    /**
     * Flattens [ops] into a new JPEG and returns its URI, or null when the
     * source could not be read — which an editor surfaces as a failure to apply
     * rather than by closing over a lost edit.
     *
     * [liveSteps] is every batch item's *current* step and is exempt from the
     * cache's byte-budget eviction. It is not defaulted anywhere on the way down
     * from here: eviction is globally oldest-first, so a forgotten argument
     * would not fail to compile, it would delete the crop the user made on
     * another page of the batch (`docs/plans/image-editor.md` §3).
     */
    internal suspend fun rasterizeEdit(
        source: Uri,
        ops: List<RasterOp>,
        liveSteps: Set<Uri>,
    ): Uri? = runCatching { imageEditRasterizer.rasterize(source, ops, liveSteps) }.getOrNull()

    /**
     * Whether a rasterized edit step is still on disk.
     *
     * `cacheDir` can be reclaimed under storage pressure at any moment, and the
     * rasterizer's own byte budget evicts deliberately, so the preview screen
     * checks before it renders or sends a history entry rather than trusting the
     * cursor (§4).
     */
    internal fun editStepExists(uri: Uri): Boolean = imageEditRasterizer.exists(uri)

    /**
     * Deletes rasterized steps nothing can reach any more — the tail abandoned
     * by an edit landing on top of an undo, or a whole batch's chain once it is
     * sent or thrown away.
     *
     * On @ApplicationScope, not viewModelScope: dismissing the preview is often
     * the last thing that happens before leaving the chat, and a cache cleanup
     * cancelled halfway is a leak that survives until the next app start.
     */
    internal fun discardEditSteps(uris: List<String>) {
        if (uris.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            imageEditRasterizer.discard(uris.map(Uri::parse))
        }
    }

    // ── Edit from the fullscreen viewer ──

    private var viewerEditJob: Job? = null

    /**
     * Bumped by every start and every cancel, so a fetch can tell whether the
     * spinner on screen is still its own. Not a comparison against
     * [viewerEditJob]: on the immediate main dispatcher a fetch that fails at
     * once finishes before `launch` has even returned the job to assign.
     */
    private var viewerEditGeneration = 0

    /**
     * "Edit" on a photo in a fullscreen viewer: fetches it if it has no readable
     * local file yet, copies it into the edit cache, and publishes the copy as
     * [ViewerEdit.Ready] for the screen to open the send preview on.
     *
     * The result is a *new* message (`docs/plans/image-editor.md` §2.6) — the
     * sent one is immutable — which is why the copy, not the message's own file,
     * becomes the batch's original: see [ImageEditRasterizer.importSource].
     *
     * On viewModelScope, unlike the saves above that outlive the screen: an edit
     * nobody is left to see open is not worth finishing. A second tap while one
     * is in flight is ignored rather than racing it.
     *
     * Only a download earns the [ViewerEdit.Preparing] scrim. A photo already on
     * this device is copied in milliseconds, too short for a spinner to do
     * anything but flash over the photo, which the first hardware pass saw as a
     * glitch. That leaves one narrow edge: a back press inside those
     * milliseconds closes the viewer, and the preview opens over the chat anyway.
     */
    internal fun editFromViewer(item: FullscreenMediaItem, crop: PendingCrop = PendingCrop.None) {
        if (viewerEditJob?.isActive == true) return
        val generation = ++viewerEditGeneration
        // What the viewer has on screen — so the preview can draw the same bitmap
        // on its first frame instead of black while its own copy decodes.
        val shown = fullscreenImageModel(item.imageUrl, item.localUri)
        if (shown !is File) setViewerEdit(ViewerEdit.Preparing)
        viewerEditJob = viewModelScope.launch {
            try {
                val file = shown as? File
                    ?: readableSentImage(item.localUri, item.imageUrl, downloadId = item.messageId)
                setViewerEdit(
                    ViewerEdit.Ready(
                        source = imageEditRasterizer.importSource(file),
                        placeholderKey = shown?.let(::fullscreenImageCacheKey),
                        crop = crop,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setViewerEdit(null)
                _snackbarEvent.emit(SnackbarEvent("Couldn't open the photo for editing"))
            } finally {
                // A CancellationException that is not a back press — thrown by a
                // callee on its own — would otherwise leave the touch-blocking
                // scrim up with only back to escape it. Guarded by generation so
                // a cancelled fetch finishing late never takes down the spinner
                // of the one that replaced it.
                if (generation == viewerEditGeneration &&
                    _uiState.value.overlays.viewerEdit == ViewerEdit.Preparing
                ) {
                    setViewerEdit(null)
                }
            }
        }
    }

    /** Back pressed over the spinner: abandon the fetch and stay in the viewer. */
    internal fun cancelViewerEdit() {
        viewerEditGeneration++
        viewerEditJob?.cancel()
        viewerEditJob = null
        setViewerEdit(null)
    }

    /** The screen has opened the send preview on a [ViewerEdit.Ready]; forget it. */
    internal fun consumeViewerEdit() {
        _uiState.update { state ->
            if (state.overlays.viewerEdit is ViewerEdit.Ready) {
                state.copy(overlays = state.overlays.copy(viewerEdit = null))
            } else {
                state
            }
        }
    }

    private fun setViewerEdit(edit: ViewerEdit?) {
        _uiState.update { it.copy(overlays = it.overlays.copy(viewerEdit = edit)) }
    }

    /**
     * A readable file holding a sent image's bytes: its local copy when there is
     * one, else a download — shared by Edit and Save to Downloads.
     *
     * Edit passes the message's id as [downloadId], so the download is the file
     * the media backfill would have written: an in-flight backfill of the same
     * message is joined rather than duplicated, and the user's Pictures folder
     * does not collect a second copy. A null id downloads under a fresh name.
     *
     * `canRead()`, not just `exists()`: a previous install's MediaStore file can
     * exist and still EACCES on open (docs/GOTCHAS.md). `downloadAndSave` hands
     * such a file back rather than overwriting it, so it is fetched once more
     * under a fresh name.
     */
    private suspend fun readableSentImage(localUri: String?, mediaUrl: String?, downloadId: String?): File {
        localUri?.let(::File)?.takeIf { it.isFile && it.canRead() }?.let { return it }
        val message = _uiState.value.messages.messages.firstOrNull {
            (downloadId != null && it.id == downloadId) || (mediaUrl != null && it.mediaUrl == mediaUrl)
        }
        if (message != null && message.isEncryptedMedia) {
            val file = mediaFileManager.downloadForMessage(message)
                ?: throw IllegalStateException("Failed to decrypt image ${message.id}")
            if (file.canRead()) return file
            return mediaFileManager.downloadForMessage(message, overrideId = freshDownloadId())
                ?: throw IllegalStateException("Failed to decrypt image ${message.id}")
        }
        val url = message?.mediaUrl ?: mediaUrl ?: throw IllegalStateException("No image source available")
        val downloaded = mediaFileManager.downloadAndSave(chatId, downloadId ?: freshDownloadId(), url)
        if (downloaded.canRead()) return downloaded
        return mediaFileManager.downloadAndSave(chatId, freshDownloadId(), url)
    }

    private fun freshDownloadId() = "download_${System.currentTimeMillis()}"

    // ── Save to downloads ──

    /**
     * Save a picked-but-unsent image straight from the send preview.
     *
     * Distinct from [saveImageToDownloads], which resolves a *sent* message's
     * local file or media URL: here the source is still the gallery provider's
     * (or the edit cache's) URI, so it streams through the resolver and gets a
     * generated name — the provider's own display name is often a bare id.
     */
    internal fun savePendingMediaToDownloads(item: PendingMedia) {
        val label = if (item.isVideo) "Video" else "Image"
        val extension = if (item.isVideo) "mp4" else "jpg"
        saveToDownloads(label) {
            mediaFileManager.saveToDownloads(
                sourceUri = item.uri,
                mimeType = item.mimeType,
                displayName = "FireStream_${System.currentTimeMillis()}.$extension",
            )
        }
    }

    fun saveImageToDownloads(
        localUri: String?,
        mediaUrl: String?,
        mimeType: String = "image/jpeg",
        messageId: String? = null,
    ) {
        saveToDownloads("Image") {
            val file = readableSentImage(localUri, mediaUrl, downloadId = messageId)
            mediaFileManager.saveToDownloads(file, mimeType)
        }
    }

    /** On-demand download-and-decrypt for an encrypted media message whose local file is missing. */
    fun downloadMedia(message: Message) {
        viewModelScope.launch(Dispatchers.IO) {
            messageRepository.downloadMedia(message, forceRestart = true)
                .onFailure { e ->
                    if (e !is CancellationException) {
                        _snackbarEvent.emit(SnackbarEvent(AppError.from(e).message))
                    }
                }
        }
    }

    /**
     * Runs a save off the main thread and reports it the one way this app
     * reports a save: a snackbar with an Open action, or the failure's message.
     * Only [resolve] — where the bytes come from — differs between callers.
     */
    private fun saveToDownloads(label: String, resolve: suspend () -> Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val uri = resolve()
                _snackbarEvent.emit(
                    SnackbarEvent("$label saved to Downloads", actionLabel = "Open", actionUri = uri)
                )
            } catch (e: Exception) {
                _snackbarEvent.emit(SnackbarEvent("Failed to save: ${e.message}"))
            }
        }
    }

    // ── Dictation ──
    // Defaults to the Settings → Chat → Dictation Language preference (de-DE / en-US).
    fun startDictation(languageTag: String = dictationLanguageTag) =
        dictationManager.start(languageTag)
    fun stopDictation() = dictationManager.stop()
    fun cancelDictation() = dictationManager.cancel()
    fun clearDictationError() = dictationManager.clearError()
    internal val dictationCommits: SharedFlow<DictationCommit> get() = dictationManager.commits
    internal val dictationAudioLevel: StateFlow<Float> get() = dictationManager.audioLevel

    // ── Commands (.command palette + widgets) ──
    fun onComposerTextChangedForCommands(text: String) = commandsManager.onComposerTextChanged(text)
    fun openCommandPalette() = commandsManager.openPalette()
    fun closeCommandPalette() = commandsManager.closePalette()
    fun navigateIntoCommand(commandId: String) = commandsManager.navigateInto(commandId)
    fun navigateBackInCommands() = commandsManager.navigateBack()
    fun updateCommandFilter(text: String) = commandsManager.updateFilter(text)
    fun dismissCommandWidget() = commandsManager.dismissWidget()
    fun dismissExactAlarmBanner() = commandsManager.setExactAlarmBannerVisible(false)

    fun onCommandSubmit(payload: CommandPayload) {
        commandsManager.dismissWidget()
        when (payload) {
            is CommandPayload.Timer -> sendTimerCommand(payload)
        }
    }

    private fun sendTimerCommand(payload: CommandPayload.Timer) {
        viewModelScope.launch {
            _uiState.update { it.copy(composer = it.composer.copy(isSending = true)) }
            messageRepository.sendTimerMessage(
                chatId,
                payload.durationMs,
                payload.caption,
                style = payload.style,
                sound = payload.sound,
            )
                .onFailure { e ->
                    _uiState.update {
                        it.copy(
                            composer = it.composer.copy(isSending = false),
                            session = it.session.copy(error = AppError.from(e)),
                        )
                    }
                }
                .onSuccess {
                    // ChatTimerReactor sees the new RUNNING TIMER message via the
                    // Room flow and schedules the alarm — no inline scheduling here.
                    _uiState.update {
                        it.copy(
                            composer = it.composer.copy(isSending = false),
                            messages = it.messages.copy(scrollToBottomTrigger = it.messages.scrollToBottomTrigger + 1),
                        )
                    }
                }
        }
    }

    fun cancelTimer(messageId: String) {
        viewModelScope.launch {
            messageRepository.cancelTimer(chatId, messageId)
                .onFailure { e ->
                    _uiState.update {
                        it.copy(session = it.session.copy(error = AppError.from(e)))
                    }
                }
            // ChatTimerReactor observes the resulting CANCELLED state and cancels
            // the local AlarmManager entry; the recipient's reactor does the same
            // when Firestore syncs the state change.
        }
    }

    /**
     * Pause a running timer. [remainingMs] is computed by the caller (the bubble's
     * live countdown) so the repo can snapshot the exact frozen value.
     */
    fun pauseTimer(messageId: String, remainingMs: Long) {
        viewModelScope.launch {
            messageRepository.pauseTimer(chatId, messageId, remainingMs)
                .onFailure { e ->
                    _uiState.update {
                        it.copy(session = it.session.copy(error = AppError.from(e)))
                    }
                }
        }
    }

    /** Resume a paused timer from its stored [timerRemainingMs]. */
    fun resumeTimer(messageId: String) {
        viewModelScope.launch {
            messageRepository.resumeTimer(chatId, messageId)
                .onFailure { e ->
                    _uiState.update {
                        it.copy(session = it.session.copy(error = AppError.from(e)))
                    }
                }
        }
    }

    // ── Error ──
    fun clearError() { _uiState.update { it.copy(session = it.session.copy(error = null)) } }

    // ── Fullscreen image viewer ──
    // ViewModel state (not screen-local compose state) so the open viewer
    // survives activity recreation on rotation. `internal` because the
    // FullscreenImage parameter type is internal (like `uiState` above).
    internal fun showFullscreenImage(image: FullscreenImage) {
        _uiState.update { it.copy(overlays = it.overlays.copy(fullscreenImage = image)) }
    }

    internal fun dismissFullscreenImage() {
        _uiState.update { it.copy(overlays = it.overlays.copy(fullscreenImage = null)) }
    }

    // ── Fullscreen video player ──
    // Mirrors the fullscreen-image pair above: ViewModel state so the open
    // player survives activity recreation on rotation.
    internal fun showFullscreenVideo(source: String) {
        _uiState.update { it.copy(overlays = it.overlays.copy(fullscreenVideo = FullscreenVideo(source = source))) }
    }

    internal fun dismissFullscreenVideo() {
        _uiState.update { it.copy(overlays = it.overlays.copy(fullscreenVideo = null)) }
    }

    override fun onCleared() {
        super.onCleared()
        messageSender.onCleared()
        dictationManager.cancel()
        activeChatTracker.clearActive(chatId)
    }
}
