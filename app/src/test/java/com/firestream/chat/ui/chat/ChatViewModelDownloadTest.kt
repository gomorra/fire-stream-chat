package com.firestream.chat.ui.chat

import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.remote.LinkPreviewSource
import com.firestream.chat.data.remote.fcm.ActiveChatTracker
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.domain.model.AppError
import com.firestream.chat.domain.model.Chat
import com.firestream.chat.domain.model.ChatType
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.reminder.DateTimeDetector
import com.firestream.chat.domain.repository.AuthRepository
import com.firestream.chat.domain.repository.ListRepository
import com.firestream.chat.domain.repository.PollRepository
import com.firestream.chat.domain.repository.ReminderRepository
import com.firestream.chat.domain.usecase.chat.CheckGroupPermissionUseCase
import com.firestream.chat.domain.usecase.message.SearchMessagesUseCase
import com.firestream.chat.test.MainDispatcherRule
import com.firestream.chat.test.fakes.FakeChatRepository
import com.firestream.chat.test.fakes.FakeConnectivityObserver
import com.firestream.chat.test.fakes.FakeMessageRepository
import com.firestream.chat.test.fakes.FakeUserRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelDownloadTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val checkGroupPermissionUseCase = mockk<CheckGroupPermissionUseCase>(relaxed = true)
    private val searchMessagesUseCase = mockk<SearchMessagesUseCase>(relaxed = true)
    private val linkPreviewSource = mockk<LinkPreviewSource>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val listRepository = mockk<ListRepository>(relaxed = true)
    private val pollRepository = mockk<PollRepository>(relaxed = true)
    private val reminderRepository = mockk<ReminderRepository>(relaxed = true) {
        every { observePendingIdsForChat(any()) } returns flowOf(emptySet())
    }
    private val dateTimeDetector = mockk<DateTimeDetector>(relaxed = true) {
        coEvery { detect(any(), any()) } returns null
    }
    private val preferencesDataStore = mockk<PreferencesDataStore>(relaxed = true)
    private val mediaFileManager = mockk<MediaFileManager>(relaxed = true)
    private val activeChatTracker = mockk<ActiveChatTracker>(relaxed = true)
    private val speechRecognizerManager = mockk<com.firestream.chat.data.util.SpeechRecognizerManager>(relaxed = true)
    private val callStateHolder = com.firestream.chat.data.call.CallStateHolder()
    private val context = mockk<android.content.Context>(relaxed = true)

    private val chatRepository = FakeChatRepository()
    private val messageRepository = FakeMessageRepository()
    private val userRepository = FakeUserRepository()

    private val sampleMessage = Message(
        id = "msg1",
        chatId = "chat1",
        senderId = "recipient1",
        type = MessageType.IMAGE,
        mediaUrl = "https://cdn.example/encrypted.bin",
    )

    @Before
    fun setUp() {
        mockkStatic(NotificationManagerCompat::class)
        every { NotificationManagerCompat.from(any()) } returns mockk(relaxed = true)

        every { authRepository.currentUserId } returns "uid1"
        every { linkPreviewSource.extractUrl(any()) } returns null
        every { preferencesDataStore.readReceiptsFlow } returns flowOf(true)
        every { preferencesDataStore.recentEmojisFlow } returns flowOf(emptyList())
        every { preferencesDataStore.lastChatScrollFlow } returns flowOf(null)

        chatRepository.chatByIdResult = Result.success(Chat(id = "chat1", type = ChatType.INDIVIDUAL))
    }

    @After
    fun tearDown() {
        chatRepository.reset()
        messageRepository.reset()
        unmockkAll()
    }

    private fun buildViewModel() = ChatViewModel(
        savedStateHandle = SavedStateHandle(mapOf("chatId" to "chat1", "partnerIdHint" to "recipient1")),
        checkGroupPermissionUseCase = checkGroupPermissionUseCase,
        searchMessagesUseCase = searchMessagesUseCase,
        linkPreviewSource = linkPreviewSource,
        authRepository = authRepository,
        chatRepository = chatRepository,
        listRepository = listRepository,
        messageRepository = messageRepository,
        reminderRepository = reminderRepository,
        dateTimeDetector = dateTimeDetector,
        pollRepository = pollRepository,
        userRepository = userRepository,
        stickerRepository = com.firestream.chat.test.fakes.emptyStickerRepository(),
        preferencesDataStore = preferencesDataStore,
        mediaFileManager = mediaFileManager,
        imageEditRasterizer = mockk(relaxed = true),
        activeChatTracker = activeChatTracker,
        speechRecognizerManager = speechRecognizerManager,
        callStateHolder = callStateHolder,
        commandRegistry = com.firestream.chat.domain.command.CommandRegistry(emptySet()),
        timerAlarmScheduler = mockk(relaxed = true),
        filePreviews = mockk(relaxed = true),
        connectivityObserver = FakeConnectivityObserver(),
        appScope = TestScope(mainDispatcherRule.testDispatcher),
        context = context,
    )

    @Test
    fun `downloadMedia forwards forceRestart true to repository`() = runTest {
        val completed = CompletableDeferred<Unit>()
        messageRepository.downloadMediaHandler = { _, _ ->
            completed.complete(Unit)
            Result.success("/tmp/msg1.jpg")
        }
        val viewModel = buildViewModel()

        viewModel.downloadMedia(sampleMessage)
        completed.await()

        assertEquals(
            listOf(FakeMessageRepository.DownloadMediaCall(sampleMessage, forceRestart = true)),
            messageRepository.downloadMediaCalls,
        )
    }

    @Test
    fun `downloadMedia emits snackbar with AppError message on non-cancellation failure`() = runTest {
        val failure = IOException("socket closed")
        messageRepository.downloadMediaHandler = { _, _ -> Result.failure(failure) }
        val viewModel = buildViewModel()

        viewModel.snackbarEvent.test {
            viewModel.downloadMedia(sampleMessage)
            assertEquals(AppError.from(failure).message, awaitItem().message)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `downloadMedia does not emit snackbar on CancellationException`() = runTest {
        val called = CompletableDeferred<Unit>()
        messageRepository.downloadMediaHandler = { _, _ ->
            called.complete(Unit)
            Result.failure(CancellationException("cancelled"))
        }
        val viewModel = buildViewModel()

        viewModel.snackbarEvent.test {
            viewModel.downloadMedia(sampleMessage)
            called.await()
            withContext(Dispatchers.IO) { Thread.sleep(50) }
            runCurrent()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `downloadStates mirrors repository downloadStates`() = runTest {
        val viewModel = buildViewModel()

        viewModel.downloadStates.test {
            assertTrue(awaitItem().isEmpty())

            val downloading = MediaDownloadState.Downloading(progress = 0.5f)
            messageRepository.emitDownloadState("msg1", downloading)
            assertEquals(mapOf("msg1" to downloading), awaitItem())

            val failed = MediaDownloadState.Failed("timeout")
            messageRepository.emitDownloadState("msg1", failed)
            assertEquals(mapOf("msg1" to failed), awaitItem())

            messageRepository.emitDownloadState("msg1", null)
            assertTrue(awaitItem().isEmpty())

            cancelAndIgnoreRemainingEvents()
        }
    }
}
