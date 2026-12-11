package com.firestream.chat.data.repository

import android.net.ConnectivityManager
import com.firestream.chat.data.crypto.MessageEnvelope
import com.firestream.chat.data.crypto.SignalManager
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.dao.MessageDao
import com.firestream.chat.data.local.entity.MessageEntity
import com.firestream.chat.data.local.entity.MessageRecord
import com.firestream.chat.data.remote.fcm.ActiveChatTracker
import com.firestream.chat.data.remote.source.AuthSource
import com.firestream.chat.data.remote.source.MessageSource
import com.firestream.chat.data.remote.source.RawMessage
import com.firestream.chat.data.remote.source.UserSource
import com.firestream.chat.data.util.MediaFileManager
import com.firestream.chat.data.worker.MediaBackfillScheduler
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageAvailability
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import com.firestream.chat.domain.model.PushReconcileResult
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.signal.libsignal.protocol.message.CiphertextMessage
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * A push notification names one message; [MessageRepositoryImpl.reconcileFromPush]
 * pulls that message into Room through the listener's reconcile, so a photo
 * received while the app was closed is on the phone before the chat is opened
 * (offline outbox step 8, half 1). The download runs on the repository's own IO
 * scope, so the verifications that wait on it carry a timeout.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageRepositoryPushReconcileTest {

    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val messageSource = mockk<MessageSource>()
    private val authSource = mockk<AuthSource>()
    private val signalManager = mockk<SignalManager>(relaxed = true)
    private val mediaFileManager = mockk<MediaFileManager>()
    private val preferencesDataStore = mockk<PreferencesDataStore>()
    private val userSource = mockk<UserSource>()
    private val activeChatTracker = ActiveChatTracker()
    private val mediaBackfillScheduler = mockk<MediaBackfillScheduler>(relaxed = true)
    /** No active network at all — so "Wi-Fi only" reads as off Wi-Fi. */
    private val connectivityManager = mockk<ConnectivityManager> { every { activeNetwork } returns null }

    private lateinit var repository: MessageRepositoryImpl

    @Before
    fun setUp() {
        every { authSource.currentUserId } returns SELF
        coEvery { userSource.getBlockedUserIds(SELF) } returns emptySet()
        coEvery { messageDao.getMessageById(any()) } returns null
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.ALWAYS)
        repository = messageRepository(
            messageDao = messageDao,
            messageSource = messageSource,
            authSource = authSource,
            signalManager = signalManager,
            mediaFileManager = mediaFileManager,
            preferencesDataStore = preferencesDataStore,
            userSource = userSource,
            connectivityManager = connectivityManager,
            activeChatTracker = activeChatTracker,
            mediaBackfillScheduler = mediaBackfillScheduler,
        )
    }

    @Test
    fun `a pushed photo is written to Room and routes its download via MediaBackfillScheduler instead of in-process`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 1) { messageDao.upsertRecord(match { it.id == "m1" && it.mediaUrl == photoUrl("m1") }) }
        coVerify(exactly = 1) { mediaBackfillScheduler.enqueuePushDownload() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pushed sticker is written with what it points at and routes download via MediaBackfillScheduler`() = runTest {
        val stickerId = "e".repeat(64)
        val sticker = photo("m1").copy(type = MessageType.STICKER.name, content = "😺", stickerId = stickerId, stickerPackId = "pack1")
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns sticker

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 1) {
            messageDao.upsertRecord(match { it.type == "STICKER" && it.stickerId == stickerId && it.stickerPackId == "pack1" })
        }
        coVerify(exactly = 1) { mediaBackfillScheduler.enqueuePushDownload() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pushed Klipy GIF does not enqueue a push download`() = runTest {
        val klipy = photo("m1").copy(type = MessageType.GIF.name, mediaUrl = "https://static.klipy.com/ii/abc/cat.gif")
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns klipy

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 1) { messageDao.upsertRecord(match { it.id == "m1" }) }
        coVerify(exactly = 0) { mediaBackfillScheduler.enqueuePushDownload() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pushed text message does not enqueue a push download`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1").copy(mediaUrl = null, type = "TEXT")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 0) { mediaBackfillScheduler.enqueuePushDownload() }
    }

    @Test
    fun `a scheduler failure during push reconcile is swallowed and still returns Reconciled`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1")
        coEvery { mediaBackfillScheduler.enqueuePushDownload() } throws IllegalStateException("WorkManager unavailable")

        val result = repository.reconcileFromPush(CHAT, "m1")

        assertTrue(result is PushReconcileResult.Reconciled)
        coVerify(exactly = 1) { mediaBackfillScheduler.enqueuePushDownload() }
    }

    @Test
    fun `the open chat is left to its listener`() = runTest {
        activeChatTracker.setActive(CHAT)

        val result = repository.reconcileFromPush(CHAT, "m1")

        assertEquals(PushReconcileResult.Suppressed, result)
        coVerify(exactly = 0) { messageSource.fetchMessage(any(), any()) }
        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
    }

    @Test
    fun `another open chat does not stop the reconcile`() = runTest {
        activeChatTracker.setActive("other-chat")
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1").copy(mediaUrl = null, type = "TEXT")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 1) { messageDao.upsertRecord(match { it.id == "m1" }) }
    }

    @Test
    fun `a message from a blocked sender is not written`() = runTest {
        coEvery { userSource.getBlockedUserIds(SELF) } returns setOf(PEER)
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1")

        val result = repository.reconcileFromPush(CHAT, "m1")

        assertEquals(PushReconcileResult.Suppressed, result)
        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
    }

    @Test
    fun `a message the backend no longer holds writes nothing`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "gone") } returns null

        repository.reconcileFromPush(CHAT, "gone")

        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
    }

    @Test
    fun `a fetch that keeps failing is swallowed, not thrown at the push handler`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } throws IOException("no network yet")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 3) { messageSource.fetchMessage(CHAT, "m1") }
        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
    }

    // FCM's socket comes back before Firestore's: the first read on the
    // reconnect instant fails while the connection is seconds away.
    @Test
    fun `a fetch that fails on the reconnect instant is tried again`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } throws IOException("backend not connected yet") andThen
            photo("m1").copy(mediaUrl = null, type = "TEXT")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 2) { messageSource.fetchMessage(CHAT, "m1") }
        coVerify(exactly = 1) { messageDao.upsertRecord(match { it.id == "m1" }) }
    }

    @Test
    fun `a missing document is not tried again`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "gone") } returns null

        repository.reconcileFromPush(CHAT, "gone")

        coVerify(exactly = 1) { messageSource.fetchMessage(CHAT, "gone") }
    }

    // The push reconcile goes through the listener's reconcile, so it carries
    // the own-echo guard: a get() of an own queued send merges this client's
    // pending write, with the payload's SENT, and must not move the row.
    @Test
    fun `a pending echo of an own queued send does not move its status`() = runTest {
        coEvery { messageDao.getMessageById("own1") } returns ownRow("own1", MessageStatus.SENDING)
        coEvery { messageSource.fetchMessage(CHAT, "own1") } returns
            photo("own1").copy(senderId = SELF, hasPendingWrites = true)

        repository.reconcileFromPush(CHAT, "own1")

        coVerify(exactly = 0) { messageDao.acknowledge("own1", any()) }
        coVerify(exactly = 0) { messageDao.updateMessageStatus("own1", any()) }
        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
    }

    @Test
    fun `an encrypted message is decrypted under the initialised Signal store`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1").copy(
            content = null, ciphertext = "cipher-1", signalType = CiphertextMessage.WHISPER_TYPE,
            mediaUrl = null, type = "TEXT",
        )
        coEvery { signalManager.decrypt(PEER, any()) } returns "hello"

        val result = repository.reconcileFromPush(CHAT, "m1")

        assertEquals("hello", (result as PushReconcileResult.Reconciled).message.content)
        coVerify(exactly = 1) { signalManager.ensureInitialized() }
        coVerify(exactly = 1) { messageDao.upsertRecord(match { it.id == "m1" && it.content == "hello" }) }
    }

    // ── checkMessageAvailability: what a deep-link jump may conclude ──

    @Test
    fun `a message already in Room is local, without asking the backend`() = runTest {
        coEvery { messageDao.getMessageById("m1") } returns ownRow("m1", MessageStatus.SENT)

        assertEquals(MessageAvailability.LOCAL, repository.checkMessageAvailability(CHAT, "m1"))
        coVerify(exactly = 0) { messageSource.fetchMessage(any(), any()) }
    }

    // The bug: a cold start from a notification outlasted the fixed wait, and
    // the chat reported a message that was only still syncing as gone.
    @Test
    fun `a message the backend holds but Room lacks is pending, and is not written`() = runTest {
        activeChatTracker.setActive(CHAT)
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1")

        assertEquals(MessageAvailability.PENDING, repository.checkMessageAvailability(CHAT, "m1"))
        coVerify(exactly = 0) { messageDao.upsertRecord(any()) }
        coVerify(exactly = 0) { signalManager.decrypt(any(), any()) }
    }

    @Test
    fun `a message the backend does not hold is gone`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "gone") } returns null

        assertEquals(MessageAvailability.GONE, repository.checkMessageAvailability(CHAT, "gone"))
    }

    @Test
    fun `a message from a blocked sender is gone`() = runTest {
        coEvery { userSource.getBlockedUserIds(SELF) } returns setOf(PEER)
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1")

        assertEquals(MessageAvailability.GONE, repository.checkMessageAvailability(CHAT, "m1"))
    }

    @Test
    fun `an unreachable backend is unknown, not gone`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } throws IOException("offline")

        assertEquals(MessageAvailability.UNKNOWN, repository.checkMessageAvailability(CHAT, "m1"))
    }

    @Test
    fun `a plaintext message does not touch the Signal store`() = runTest {
        coEvery { messageSource.fetchMessage(CHAT, "m1") } returns photo("m1").copy(mediaUrl = null, type = "TEXT")

        repository.reconcileFromPush(CHAT, "m1")

        coVerify(exactly = 0) { signalManager.ensureInitialized() }
    }

    // ── Half 2: foreground listener in-process auto-download & retry handoff ─────

    @Test
    fun `a foreground listener failed auto-download queues the retry`() = runTest {
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(listOf(photo("m1")))
        coEvery { mediaFileManager.downloadFor(CHAT, "m1", any(), photoUrl("m1"), any(), any(), any()) } throws IOException("network went away")

        backgroundScope.launch { repository.getMessages(CHAT).collect() }
        runCurrent()

        coVerify(timeout = 2_000, exactly = 1) { mediaBackfillScheduler.retryDownloads() }
        coVerify(exactly = 0) { messageDao.updateLocalUri("m1", any()) }
    }

    @Test
    fun `a foreground listener successful auto-download queues nothing`() = runTest {
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(listOf(photo("m1")))
        coEvery { mediaFileManager.downloadFor(CHAT, "m1", any(), photoUrl("m1"), any(), any(), any()) } returns File("/tmp/m1.jpg")

        backgroundScope.launch { repository.getMessages(CHAT).collect() }
        runCurrent()

        coVerify(timeout = 2_000) { messageDao.updateLocalUri("m1", any()) }
        coVerify(exactly = 0) { mediaBackfillScheduler.retryDownloads() }
    }

    // A sticker whose bytes are not what its id claims gets no local file. The
    // message keeps its url, and nothing is queued to try again.
    @Test
    fun `a foreground sticker that is refused keeps rendering from its url`() = runTest {
        val sticker = photo("m1").copy(type = MessageType.STICKER.name, stickerId = "e".repeat(64))
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(listOf(sticker))
        coEvery { mediaFileManager.downloadFor(CHAT, "m1", any(), any(), any(), any(), any()) } returns null

        backgroundScope.launch { repository.getMessages(CHAT).collect() }
        runCurrent()

        coVerify(timeout = 2_000) { mediaFileManager.downloadFor(CHAT, "m1", any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { messageDao.updateLocalUri(any(), any()) }
        coVerify(exactly = 0) { mediaBackfillScheduler.retryDownloads() }
    }

    // A sticker's bubble would fetch it from the url anyway, and only the local
    // copy is checked against the id the message claims.
    @Test
    fun `a foreground sticker is fetched even when auto-download is off`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.NEVER)
        val sticker = photo("m1").copy(type = MessageType.STICKER.name, stickerId = "e".repeat(64))
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(listOf(sticker))
        val saved = File("/data/files/stickers/sticker.webp")
        coEvery { mediaFileManager.downloadFor(CHAT, "m1", any(), any(), any(), any(), any()) } returns saved

        backgroundScope.launch { repository.getMessages(CHAT).collect() }
        runCurrent()

        coVerify(timeout = 2_000) { messageDao.updateLocalUri("m1", saved.absolutePath) }
    }

    // "Wi-Fi only" off Wi-Fi is the case the UNMETERED constraint exists for:
    // declining the download now must still leave a run waiting for Wi-Fi.
    @Test
    fun `Wi-Fi only on mobile data queues the retry instead of downloading in foreground listener`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.WIFI_ONLY)
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(listOf(photo("m1")))

        backgroundScope.launch { repository.getMessages(CHAT).collect() }
        runCurrent()

        coVerify(timeout = 2_000, exactly = 1) { mediaBackfillScheduler.retryDownloads() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `savePendingMediaForChat bounds concurrent downloads to at most 2`() = runTest {
        val rows = (1..5).map { pendingRow("m$it") }
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns rows
        coEvery { messageDao.getMessagesWithoutLocalThumbForChat(CHAT) } returns emptyList()

        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val twoRunning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        coEvery { mediaFileManager.downloadFor(CHAT, any(), any(), any(), any(), any(), any()) } coAnswers {
            val id = secondArg<String>()
            val nowActive = active.incrementAndGet()
            maxActive.accumulateAndGet(nowActive, ::maxOf)
            if (nowActive == 2) twoRunning.complete(Unit)
            if (id == "m1" || id == "m2") {
                twoRunning.await()
                release.complete(Unit)
            } else {
                release.await()
            }
            active.decrementAndGet()
            File("/tmp/$id.jpg")
        }

        repository.ensureLocalCopiesForChat(CHAT)

        assertEquals(2, maxActive.get())
        coVerify(exactly = 5) { messageDao.updateLocalUri(any(), any()) }
    }

    @Test
    fun `opening a chat with missing media on Wi-Fi only off Wi-Fi queues the retry`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.WIFI_ONLY)
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns listOf(pendingRow("a"))
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(emptyList())

        repository.getMessages(CHAT).first()

        coVerify(timeout = 2_000, exactly = 1) { mediaBackfillScheduler.retryDownloads() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `opening a chat on Wi-Fi only off Wi-Fi still fetches its stickers, and leaves the photo for Wi-Fi`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.WIFI_ONLY)
        val sticker = pendingRow("s").let { it.copy(record = it.record.copy(type = "STICKER", stickerId = "e".repeat(64))) }
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns listOf(pendingRow("a"), sticker)
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(emptyList())
        val saved = File("/data/files/stickers/sticker.webp")
        coEvery { mediaFileManager.downloadFor(CHAT, "s", any(), any(), any(), any(), any()) } returns saved

        repository.getMessages(CHAT).first()

        coVerify(timeout = 2_000) { messageDao.updateLocalUri("s", saved.absolutePath) }
        coVerify(timeout = 2_000, exactly = 1) { mediaBackfillScheduler.retryDownloads() }
        coVerify(exactly = 0) { mediaFileManager.downloadFor(CHAT, "a", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `opening a chat with nothing missing queues no retry`() = runTest {
        every { preferencesDataStore.autoDownloadFlow } returns flowOf(AutoDownloadOption.WIFI_ONLY)
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns emptyList()
        every { messageDao.getMessagesByChatId(CHAT) } returns flowOf(emptyList())
        every { messageSource.observeMessages(CHAT) } returns flowOf(emptyList())

        repository.getMessages(CHAT).first()

        coVerify(exactly = 0) { mediaBackfillScheduler.retryDownloads() }
    }

    @Test
    fun `a per-chat scan with failures queues the retry once`() = runTest {
        val rows = listOf(pendingRow("a"), pendingRow("b"))
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns rows
        coEvery { mediaFileManager.downloadFor(CHAT, any(), any(), any(), any(), any(), any()) } throws IOException("network went away")
        coEvery { messageDao.updateLocalUri(any(), any()) } just Runs

        repository.ensureLocalCopiesForChat(CHAT)

        coVerify(exactly = 1) { mediaBackfillScheduler.retryDownloads() }
    }

    // ensureLocalCopiesForChat wraps the scan itself, so the observable part is
    // that the retry was asked for and the call still returned normally.
    @Test
    fun `a scheduler failure does not fail the scan`() = runTest {
        coEvery { messageDao.getMessagesWithoutLocalMediaForChat(CHAT) } returns listOf(pendingRow("a"))
        coEvery { mediaFileManager.downloadFor(CHAT, any(), any(), any(), any(), any(), any()) } throws IOException("network went away")
        coEvery { mediaBackfillScheduler.retryDownloads() } throws IllegalStateException("WorkManager not initialised")

        repository.ensureLocalCopiesForChat(CHAT)

        coVerify(exactly = 1) { mediaBackfillScheduler.retryDownloads() }
    }

    @Test
    fun `a pushed encrypted image persists inline preview bytes to localThumbUri`() = runTest {
        val previewBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x0A, 0x0B)
        val envelopeJson = MessageEnvelope.fromMessage(
            Message(
                id = "mInline",
                chatId = CHAT,
                senderId = PEER,
                type = MessageType.IMAGE,
                mediaUrl = "https://storage.example/mInline.enc",
                mediaKey = "k",
                mediaIv = "iv",
                mediaSha256 = "sha",
            ),
            inlineThumbB64 = Base64.getEncoder().encodeToString(previewBytes),
        ).encode()

        coEvery {
            messageSource.fetchMessage(CHAT, "mInline")
        } returns photo("mInline").copy(
            content = null,
            ciphertext = "cipher-inline",
            signalType = CiphertextMessage.WHISPER_TYPE,
            mediaUrl = null,
        )
        coEvery { signalManager.decrypt(PEER, any()) } returns envelopeJson
        val thumbFile = File("/files/thumbs/mInline.jpg")
        coEvery { mediaFileManager.saveLocalThumbnailBytes("mInline", any()) } returns thumbFile

        val result = repository.reconcileFromPush(CHAT, "mInline")

        assertTrue(result is PushReconcileResult.Reconciled)
        assertEquals(thumbFile.absolutePath, (result as PushReconcileResult.Reconciled).message.localThumbUri)
        coVerify(exactly = 1) { mediaFileManager.saveLocalThumbnailBytes("mInline", match { it.contentEquals(previewBytes) }) }
        coVerify(exactly = 1) { messageDao.updateLocalThumbUri("mInline", thumbFile.absolutePath) }
        coVerify(exactly = 1) { mediaBackfillScheduler.enqueuePushDownload() }
    }

    private fun pendingRow(id: String) = MessageEntity(
        MessageRecord(
            id = id, chatId = CHAT, senderId = PEER, content = "", type = "IMAGE",
            mediaUrl = photoUrl(id), mediaThumbnailUrl = null,
            status = "SENT", replyToId = null, timestamp = 1L, editedAt = null,
        )
    )

    private fun ownRow(id: String, status: MessageStatus) = MessageEntity.fromDomain(
        Message(id = id, chatId = CHAT, senderId = SELF, content = "hi", type = MessageType.TEXT, status = status, timestamp = 1L)
    )

    private fun photoUrl(id: String) = "https://firebasestorage.example/$id.jpg"

    private fun photo(id: String) = RawMessage(
        id = id,
        chatId = CHAT,
        senderId = PEER,
        content = "",
        ciphertext = null,
        signalType = null,
        type = MessageType.IMAGE.name,
        mediaUrl = photoUrl(id),
        mediaThumbnailUrl = null,
        status = MessageStatus.SENT.name,
        replyToId = null,
        timestamp = 1_000L,
        editedAt = null,
    )

    private companion object {
        const val CHAT = "chat1"
        const val SELF = "uid1"
        const val PEER = "peer1"
    }
}
