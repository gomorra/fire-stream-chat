package com.firestream.chat.data.util

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.firestream.chat.data.backup.LegacyMediaBackupFetcher
import com.firestream.chat.data.crypto.MediaCrypto
import com.firestream.chat.data.crypto.MediaEncryptionParams
import com.firestream.chat.data.sticker.StickerDownloads
import com.firestream.chat.domain.model.MediaDownloadState
import com.firestream.chat.domain.model.Message
import com.firestream.chat.domain.model.MessageStatus
import com.firestream.chat.domain.model.MessageType
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// Robolectric so ContentValues/MediaStore resolve to real Android stubs.
// ContentResolver is spied to capture insert/update/delete without a real provider.
// Stub Application — FireStreamApp is @HiltAndroidApp and crashes Firebase init on JVM.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE, application = android.app.Application::class)
class MediaFileManagerTest {

    private val realContext: Context = ApplicationProvider.getApplicationContext()
    private val resolver: ContentResolver = spyk(realContext.contentResolver)
    private val context = spyk(realContext) {
        every { contentResolver } returns resolver
    }
    private val httpClient = mockk<OkHttpClient>(relaxed = true)
    private val stickerDownloads = mockk<StickerDownloads>()
    private val legacyMediaBackupFetcher = mockk<LegacyMediaBackupFetcher>(relaxed = true)

    private val rowUri: Uri = Uri.parse("content://media/external_primary/downloads/1")

    private lateinit var manager: MediaFileManager
    private lateinit var sourceFile: File

    @Before
    fun setUp() {
        coEvery { legacyMediaBackupFetcher.downloadAndDecrypt(any(), any()) } returns false
        manager = MediaFileManager(context, httpClient, DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher)

        // A real, readable temp file so the input stream copy works.
        sourceFile = File.createTempFile("mfm-test-", ".jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
            deleteOnExit()
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
        sourceFile.delete()
        File(realContext.cacheDir, MediaFileManager.DOWNLOADS_FOLDER).deleteRecursively()
    }

    // ── old-storage migration ──────────────────────────────────────────────

    @Test
    fun `migrateOldStorage leaves the avatar cache in Android media alone`() = runTest {
        // The old Android/media root also holds profile_pictures/, which is not a chat
        // folder. Migrating it moved every avatar into the public Pictures folder and
        // deleted the cache.
        val externalRoot = File.createTempFile("mfm-media-", "").apply { delete(); mkdirs() }
        val avatar = File(externalRoot, "profile_pictures/uid1.jpg").apply {
            parentFile!!.mkdirs()
            writeText("avatar")
        }
        every { context.externalMediaDirs } returns arrayOf(externalRoot)

        val moved = manager.migrateOldStorage()

        assertEquals(0, moved)
        assertTrue(avatar.exists())
        verify(exactly = 0) { resolver.insert(any(), any()) }
        externalRoot.deleteRecursively()
    }

    // ── documents: private file, never MediaStore ─────────────────────────

    // Regression: every DOCUMENT download went through MediaStore.Images, which
    // refuses a non-image mime type — so no document ever got a local copy.
    @Test
    fun `a document downloads into the private documents dir without touching MediaStore`() = runTest {
        val body = "hello, file".toByteArray()
        val call = mockk<Call> {
            every { execute() } returns Response.Builder()
                .request(Request.Builder().url("https://storage.example/o/doc1.txt").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody())
                .build()
        }
        every { httpClient.newCall(any()) } returns call

        val file = manager.downloadFor(
            "chat1", "doc1", MessageType.DOCUMENT, "https://storage.example/o/doc1.txt", "notes.txt", "text/plain", null,
        )!!

        assertEquals(File(realContext.filesDir, "documents/doc1.txt"), file)
        assertEquals("hello, file", file.readText())
        verify(exactly = 0) { resolver.insert(any(), any()) }
        file.delete()
    }

    // A GIF saved through MediaStore would show up in the gallery, beside the user's photos.
    @Test
    fun `a GIF downloads into the private documents dir without touching MediaStore`() = runTest {
        val body = "GIF89a".toByteArray()
        val call = mockk<Call> {
            every { execute() } returns Response.Builder()
                .request(Request.Builder().url("https://storage.example/o/gif1.gif").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody())
                .build()
        }
        every { httpClient.newCall(any()) } returns call

        val file = manager.downloadFor(
            "chat1", "gif1", MessageType.GIF, "https://storage.example/o/gif1.gif", null, "image/gif", null,
        )!!

        assertEquals(File(realContext.filesDir, "documents/gif1.gif"), file)
        assertEquals("GIF89a", file.readText())
        verify(exactly = 0) { resolver.insert(any(), any()) }
        file.delete()
    }

    @Test
    fun `a sticker goes to the sticker downloads with its id, and a refusal is no file`() = runTest {
        val sticker = File(realContext.filesDir, "stickers/abc.webp")
        coEvery { stickerDownloads.ensureLocal("abc", "https://storage.example/o/abc.webp") } returns sticker
        coEvery { stickerDownloads.ensureLocal("bad", any()) } returns null

        val kept = manager.downloadFor(
            "chat1", "m1", MessageType.STICKER, "https://storage.example/o/abc.webp", null, "image/webp", "abc",
        )
        val refused = manager.downloadFor(
            "chat1", "m2", MessageType.STICKER, "https://storage.example/o/abc.webp", null, "image/webp", "bad",
        )

        assertEquals(sticker, kept)
        assertNull(refused)
        verify(exactly = 0) { httpClient.newCall(any()) }
        verify(exactly = 0) { resolver.insert(any(), any()) }
    }

    // ── Klipy: shown from its url, never copied ───────────────────────────

    @Test
    fun `a Klipy url gets no local file, whatever the message type`() = runTest {
        val url = "https://static.klipy.com/ii/abc/cat.webp"

        val files = listOf(MessageType.GIF, MessageType.STICKER, MessageType.IMAGE, MessageType.DOCUMENT).map { type ->
            manager.downloadFor("chat1", "m-$type", type, url, null, "image/webp", "a".repeat(64))
        }

        assertEquals(listOf(null, null, null, null), files)
        verify(exactly = 0) { httpClient.newCall(any()) }
        verify(exactly = 0) { resolver.insert(any(), any()) }
        coVerify(exactly = 0) { stickerDownloads.ensureLocal(any(), any()) }
    }

    // The viewer's Save and Edit call downloadAndSave with a url straight from the screen.
    @Test
    fun `a direct download of a Klipy url is refused before any request`() = runTest {
        val result = runCatching { manager.downloadAndSave("chat1", "m1", "https://static1.klipy.com/ii/abc/cat.gif") }

        assertTrue(result.exceptionOrNull() is IllegalStateException)
        verify(exactly = 0) { httpClient.newCall(any()) }
        verify(exactly = 0) { resolver.insert(any(), any()) }
    }

    // ── happy path: insert + write + clear IS_PENDING ─────────────────────

    @Test
    fun `saveToDownloads inserts into MediaStore Downloads collection`() = runTest {
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns ByteArrayOutputStream()
        every { resolver.update(rowUri, any(), any(), any()) } returns 1

        val expectedCollection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        manager.saveToDownloads(sourceFile, "image/jpeg")

        verify(exactly = 1) { resolver.insert(expectedCollection, any()) }
    }

    @Test
    fun `saveToDownloads sets IS_PENDING to 1 on insert`() = runTest {
        val insertValues = slot<ContentValues>()
        every { resolver.insert(any(), capture(insertValues)) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns ByteArrayOutputStream()
        every { resolver.update(rowUri, any(), any(), any()) } returns 1

        manager.saveToDownloads(sourceFile, "image/jpeg")

        assertEquals(1, insertValues.captured.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(sourceFile.name, insertValues.captured.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("image/jpeg", insertValues.captured.getAsString(MediaStore.MediaColumns.MIME_TYPE))
    }

    @Test
    fun `saveToDownloads sets RELATIVE_PATH to Downloads`() = runTest {
        val insertValues = slot<ContentValues>()
        every { resolver.insert(any(), capture(insertValues)) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns ByteArrayOutputStream()
        every { resolver.update(rowUri, any(), any(), any()) } returns 1

        manager.saveToDownloads(sourceFile, "image/jpeg")

        // Environment.DIRECTORY_DOWNLOADS is the literal "Download" string —
        // the file appears in the user's Downloads folder.
        assertEquals(
            android.os.Environment.DIRECTORY_DOWNLOADS,
            insertValues.captured.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
        )
    }

    @Test
    fun `saveToDownloads clears IS_PENDING after write completes`() = runTest {
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns ByteArrayOutputStream()

        val updateValues = slot<ContentValues>()
        every { resolver.update(rowUri, capture(updateValues), any(), any()) } returns 1

        manager.saveToDownloads(sourceFile, "image/jpeg")

        assertEquals(0, updateValues.captured.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
    }

    // ── failure path: delete URI on write failure ─────────────────────────

    @Test
    fun `saveToDownloads deletes URI when openOutputStream returns null`() = runTest {
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns null
        every { resolver.delete(rowUri, any(), any()) } returns 1

        assertTrue(runCatching { manager.saveToDownloads(sourceFile, "image/jpeg") }.isFailure)
        verify(exactly = 1) { resolver.delete(rowUri, null, null) }
    }

    @Test
    fun `saveToDownloads throws when insert returns null URI`() = runTest {
        every { resolver.insert(any(), any()) } returns null

        assertTrue(runCatching { manager.saveToDownloads(sourceFile, "image/jpeg") }.isFailure)
    }

    // ── public surface coverage for normalization rules ────────────────────

    @Test
    fun `getLocalFile normalizes jpeg extension to jpg`() {
        // jpeg → jpg keeps Coil's content-type detection happy and matches
        // the convention enforced by ImageCompressor.
        val file = manager.getLocalFile("chat1", "msg1", "jpeg")
        assertEquals("msg1.jpg", file.name)
    }

    @Test
    fun `getLocalFile normalizes tiff extension to tif`() {
        val file = manager.getLocalFile("chat1", "msg1", "tiff")
        assertEquals("msg1.tif", file.name)
    }

    @Test
    fun `getLocalFile normalizes mpeg extension to mpg`() {
        val file = manager.getLocalFile("chat1", "msg1", "mpeg")
        assertEquals("msg1.mpg", file.name)
    }

    @Test
    fun `getLocalFile lowercases extension`() {
        val file = manager.getLocalFile("chat1", "msg1", "PNG")
        assertEquals("msg1.png", file.name)
    }

    @Test
    fun `getLocalFile leaves common extensions unchanged`() {
        assertEquals("msg.png", manager.getLocalFile("c", "msg", "png").name)
        assertEquals("msg.webp", manager.getLocalFile("c", "msg", "webp").name)
        assertEquals("msg.mp4", manager.getLocalFile("c", "msg", "mp4").name)
    }

    // ── encrypted downloads (Step 5) ──────────────────────────────────────

    @Test
    fun `encrypted document downloads, verifies SHA-256, decrypts, and uses mimeType extension rather than enc`() = runTest {
        val plain = "secret pdf bytes".toByteArray()
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val call = mockk<Call> {
            every { execute() } returns Response.Builder()
                .request(Request.Builder().url("https://storage.example/media/c1/docEnc1.enc").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(cipherBytes.toResponseBody())
                .build()
        }
        every { httpClient.newCall(any()) } returns call

        val file = manager.downloadFor(
            chatId = "c1",
            messageId = "docEnc1",
            type = MessageType.DOCUMENT,
            mediaUrl = "https://storage.example/media/c1/docEnc1.enc",
            fileName = "secret.pdf",
            mimeType = "application/pdf",
            stickerId = null,
            encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
        )!!

        assertEquals(File(realContext.filesDir, "documents/docEnc1.pdf"), file)
        assertEquals("secret pdf bytes", file.readText())
        file.delete()
    }

    @Test
    fun `encrypted thumbnail downloads and decrypts into thumbs dir, and rejects SHA-256 mismatch`() = runTest {
        val plain = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val call = mockk<Call> {
            every { execute() } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://storage.example/media/c1/v1_thumb.enc").build())
                    .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(cipherBytes.toResponseBody())
                    .build()
            }
        }
        every { httpClient.newCall(any()) } returns call

        val badResult = runCatching {
            manager.downloadEncryptedThumbnail(
                messageId = "vBad",
                thumbnailUrl = "https://storage.example/media/c1/vBad_thumb.enc",
                encryption = MediaEncryptionParams(info.keyB64, info.ivB64, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
            )
        }
        assertTrue(badResult.exceptionOrNull() is SecurityException)
        assertTrue(!manager.getLocalThumbFile("vBad").exists())

        val okFile = manager.downloadEncryptedThumbnail(
            messageId = "v1",
            thumbnailUrl = "https://storage.example/media/c1/v1_thumb.enc",
            encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
        )
        assertEquals(File(realContext.filesDir, "thumbs/v1.jpg"), okFile)
        assertTrue(okFile.readBytes().contentEquals(plain))
        okFile.delete()
    }

    @Test
    fun `downloadAndSave refuses raw enc URLs without decryption parameters`() = runTest {
        val result = runCatching {
            manager.downloadAndSave("c1", "m1", "https://storage.example/media/c1/m1.enc?alt=media")
        }
        assertTrue(result.exceptionOrNull() is SecurityException)
        verify(exactly = 0) { httpClient.newCall(any()) }
    }

    @Test
    fun `legacy document falls back to encrypted backup when remote URL returns 404`() = runTest {
        val call = mockk<Call> {
            every { execute() } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://storage.example/media/c1/legacyDoc1.pdf").build())
                    .protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
        }
        every { httpClient.newCall(any()) } returns call
        coEvery { legacyMediaBackupFetcher.downloadAndDecrypt("legacyDoc1", any()) } answers {
            secondArg<File>().writeText("restored pdf from backup")
            true
        }

        val file = manager.downloadFor(
            chatId = "c1",
            messageId = "legacyDoc1",
            type = MessageType.DOCUMENT,
            mediaUrl = "https://storage.example/media/c1/legacyDoc1.pdf",
            fileName = "old.pdf",
            mimeType = "application/pdf",
            stickerId = null,
            encryption = null,
        )!!

        assertEquals(File(realContext.filesDir, "documents/legacyDoc1.pdf"), file)
        assertEquals("restored pdf from backup", file.readText())
        file.delete()
    }

    @Test
    fun `legacy image falls back to encrypted backup when remote URL returns 404`() = runTest {
        val capturedBytes = ByteArrayOutputStream()
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns capturedBytes
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val call = mockk<Call> {
            every { execute() } answers {
                Response.Builder()
                    .request(Request.Builder().url("https://storage.example/media/c1/legacyImg1.jpg").build())
                    .protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
        }
        every { httpClient.newCall(any()) } returns call
        val expectedJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        coEvery { legacyMediaBackupFetcher.downloadAndDecrypt("legacyImg1", any()) } answers {
            secondArg<File>().writeBytes(expectedJpeg)
            true
        }

        val file = manager.downloadFor(
            chatId = "c1",
            messageId = "legacyImg1",
            type = MessageType.IMAGE,
            mediaUrl = "https://storage.example/media/c1/legacyImg1.jpg",
            fileName = null,
            mimeType = "image/jpeg",
            stickerId = null,
            encryption = null,
        )!!

        assertEquals("legacyImg1.jpg", file.name)
        assertTrue(capturedBytes.toByteArray().contentEquals(expectedJpeg))
    }

    // ── Phase 1: Resumable Range downloads, single-pass MediaStore decrypt, stale cancellation ──

    @Test
    fun `resumable encrypted image appends on 206 Partial Content and streams directly into MediaStore without decPart`() = runTest {
        val plain = ByteArray(100_000) { (it % 251).toByte() }
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()
        val splitAt = cipherBytes.size / 2

        val capturedMediaStoreBytes = ByteArrayOutputStream()
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns capturedMediaStoreBytes
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val realClient = OkHttpClient.Builder().build()
            val realManager = MediaFileManager(
                context, realClient, DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            // Seed partial ciphertext as if an earlier attempt dropped midway.
            val encPart = realManager.encPartFile("encResume206")
            encPart.parentFile!!.mkdirs()
            encPart.writeBytes(cipherBytes.copyOfRange(0, splitAt))

            val remaining = cipherBytes.copyOfRange(splitAt, cipherBytes.size)
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $splitAt-${cipherBytes.size - 1}/${cipherBytes.size}")
                    .setBody(Buffer().write(remaining))
            )

            val url = server.url("/media/c1/encResume206.enc").toString()
            val result = realManager.downloadFor(
                chatId = "c1",
                messageId = "encResume206",
                type = MessageType.IMAGE,
                mediaUrl = url,
                fileName = null,
                mimeType = "image/jpeg",
                stickerId = null,
                encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
            )!!

            val req = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("bytes=$splitAt-", req.getHeader("Range"))
            assertEquals("encResume206.jpg", result.name)
            assertArrayEquals(plain, capturedMediaStoreBytes.toByteArray())
            assertFalse("encPart must be deleted on success", encPart.exists())
            val leftoverDecParts = realContext.cacheDir.listFiles { f -> f.name.startsWith("media_dec_") }
            assertTrue("No intermediate decPart temp file should be created", leftoverDecParts.isNullOrEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `resumable download truncates and overwrites on 200 OK when server ignores Range`() = runTest {
        val plain = "full overwrite payload".toByteArray()
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val capturedBytes = ByteArrayOutputStream()
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns capturedBytes
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val encPart = realManager.encPartFile("enc200")
            encPart.parentFile!!.mkdirs()
            encPart.writeBytes(byteArrayOf(1, 2, 3, 4, 5))

            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes)))

            realManager.downloadFor(
                chatId = "c1",
                messageId = "enc200",
                type = MessageType.IMAGE,
                mediaUrl = server.url("/media/c1/enc200.enc").toString(),
                fileName = null,
                mimeType = "image/jpeg",
                stickerId = null,
                encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
            )

            assertEquals("bytes=5-", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
            assertArrayEquals(plain, capturedBytes.toByteArray())
            assertFalse(encPart.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `resumable download deletes encPart and retries from byte 0 on 416 Range Not Satisfiable`() = runTest {
        val plain = "recovered after 416".toByteArray()
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val capturedBytes = ByteArrayOutputStream()
        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } returns capturedBytes
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val encPart = realManager.encPartFile("enc416")
            encPart.parentFile!!.mkdirs()
            encPart.writeBytes(ByteArray(cipherBytes.size + 100) { 0x7F })

            server.enqueue(MockResponse().setResponseCode(416))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes)))

            realManager.downloadFor(
                chatId = "c1",
                messageId = "enc416",
                type = MessageType.IMAGE,
                mediaUrl = server.url("/media/c1/enc416.enc").toString(),
                fileName = null,
                mimeType = "image/jpeg",
                stickerId = null,
                encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
            )

            val req1 = server.takeRequest(2, TimeUnit.SECONDS)!!
            val req2 = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertTrue(req1.getHeader("Range")!!.startsWith("bytes="))
            assertNull("Retry after 416 must start from byte 0 with no Range header", req2.getHeader("Range"))
            assertArrayEquals(plain, capturedBytes.toByteArray())
            assertFalse(encPart.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `transient HTTP error preserves encPart while permanent HTTP error deletes encPart`() = runTest {
        val info = MediaCrypto.encryptStream("hello".toByteArray().inputStream(), ByteArrayOutputStream())
        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val encPartTransient = realManager.encPartFile("enc503")
            encPartTransient.parentFile!!.mkdirs()
            encPartTransient.writeBytes(byteArrayOf(1, 2, 3))
            server.enqueue(MockResponse().setResponseCode(503))

            val transientResult = runCatching {
                realManager.downloadFor(
                    chatId = "c1", messageId = "enc503", type = MessageType.IMAGE,
                    mediaUrl = server.url("/media/c1/enc503.enc").toString(),
                    fileName = null, mimeType = "image/jpeg", stickerId = null,
                    encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
                )
            }
            assertTrue(transientResult.exceptionOrNull() is MediaFileManager.HttpStatusException)
            assertTrue("Transient error must keep encPart for resume", encPartTransient.exists())

            val encPartPerm = realManager.encPartFile("enc404")
            encPartPerm.writeBytes(byteArrayOf(1, 2, 3))
            server.enqueue(MockResponse().setResponseCode(404))

            val permResult = runCatching {
                realManager.downloadFor(
                    chatId = "c1", messageId = "enc404", type = MessageType.IMAGE,
                    mediaUrl = server.url("/media/c1/enc404.enc").toString(),
                    fileName = null, mimeType = "image/jpeg", stickerId = null,
                    encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
                )
            }
            assertTrue((permResult.exceptionOrNull() as? MediaFileManager.HttpStatusException)?.isPermanent == true)
            assertFalse("Permanent 404 must delete encPart", encPartPerm.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `single-pass MediaStore decrypt deletes pending MediaStore row and encPart on GCM or SHA-256 failure`() = runTest {
        val plain = ByteArray(80_000) { it.toByte() }
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val validCipher = cipherOut.toByteArray()
        val tamperedCipher = validCipher.copyOf().also { it[20] = (it[20].toInt() xor 0xFF).toByte() }

        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } answers { ByteArrayOutputStream() }
        every { resolver.delete(rowUri, null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )

            // 1. GCM authentication failure
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tamperedCipher)))
            val gcmFailure = runCatching {
                realManager.downloadFor(
                    chatId = "c1", messageId = "badGcm", type = MessageType.IMAGE,
                    mediaUrl = server.url("/media/c1/badGcm.enc").toString(),
                    fileName = null, mimeType = "image/jpeg", stickerId = null,
                    encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
                )
            }
            assertTrue(gcmFailure.exceptionOrNull() is SecurityException)
            assertFalse(realManager.encPartFile("badGcm").exists())

            // 2. SHA-256 mismatch (valid GCM tags, wrong expected hash)
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(validCipher)))
            val shaFailure = runCatching {
                realManager.downloadFor(
                    chatId = "c1", messageId = "badSha", type = MessageType.IMAGE,
                    mediaUrl = server.url("/media/c1/badSha.enc").toString(),
                    fileName = null, mimeType = "image/jpeg", stickerId = null,
                    encryption = MediaEncryptionParams(
                        info.keyB64, info.ivB64, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                    ),
                )
            }
            assertTrue(shaFailure.exceptionOrNull() is SecurityException)
            assertFalse(realManager.encPartFile("badSha").exists())

            verify(exactly = 2) { resolver.delete(rowUri, null, null) }
            verify(exactly = 0) { resolver.update(rowUri, any(), any(), any()) }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `forceRestart cancels a stalled in-flight download after threshold and succeeds on retry`() = runTest {
        val plain = "fresh bytes after stall".toByteArray()
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requestCount.getAndIncrement() == 0) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes))
                } else {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes))
                }
            }
        }
        server.start()
        val now = AtomicLong(1_000L)
        try {
            val realManager = MediaFileManager(
                context = context,
                httpClient = OkHttpClient(),
                documentFiles = DocumentFiles(context),
                stickerDownloads = stickerDownloads,
                legacyMediaBackupFetcher = legacyMediaBackupFetcher,
                clock = now::get,
                staleDownloadThresholdMs = 10_000L,
            )
            val url = server.url("/media/c1/stalledDoc.enc").toString()
            val enc = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64)

            val firstJob = async(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "stalledDoc", MessageType.DOCUMENT, url, "a.txt", "text/plain", null,
                    encryption = enc,
                )
            }
            assertTrue("First request never reached server", firstStarted.await(3, TimeUnit.SECONDS))

            // Advance clock past the 10 s stale threshold so manual retry replaces the stalled flight.
            now.addAndGet(11_000L)
            val file = withContext(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "stalledDoc", MessageType.DOCUMENT, url, "a.txt", "text/plain", null,
                    encryption = enc, forceRestart = true,
                )
            }!!
            releaseFirst.countDown()
            val firstResult = firstJob.await()!!

            assertEquals("fresh bytes after stall", file.readText())
            assertEquals(file, firstResult)
            assertEquals(2, requestCount.get())
            file.delete()
        } finally {
            releaseFirst.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `cleanStaleDownloads deletes partial files older than 24h and keeps recent files`() {
        val downloadsDir = File(realContext.cacheDir, MediaFileManager.DOWNLOADS_FOLDER).apply { mkdirs() }
        val now = 100_000_000L
        val oldFile = File(downloadsDir, "old.enc.part").apply {
            writeText("stale")
            setLastModified(now - TimeUnit.HOURS.toMillis(25))
        }
        val freshFile = File(downloadsDir, "fresh.enc.part").apply {
            writeText("active")
            setLastModified(now - TimeUnit.HOURS.toMillis(1))
        }

        MediaFileManager.cleanStaleDownloads(realContext.cacheDir, nowMs = now)

        assertFalse(oldFile.exists())
        assertTrue(freshFile.exists())
    }

    @Test
    fun `first caller cancelling mid-transfer lets second waiter complete via fresh download without inheriting IOException`() = runTest {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requestCount.getAndIncrement() == 0) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody("stale-first-response")
                } else {
                    MockResponse().setResponseCode(200).setBody("fresh-waiter-response")
                }
            }
        }
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val msg = Message(
                id = "cancelWait1",
                chatId = "c1",
                senderId = "u1",
                content = "",
                type = MessageType.DOCUMENT,
                mediaUrl = server.url("/media/c1/cancelWait1.txt").toString(),
                fileName = "doc.txt",
                mimeType = "text/plain",
                status = MessageStatus.SENT,
                timestamp = 1L,
            )

            val firstJob = launch(Dispatchers.IO) { realManager.downloadForMessage(msg) }
            assertTrue("First request never reached server", firstStarted.await(3, TimeUnit.SECONDS))

            val secondJob = async(Dispatchers.IO) { realManager.downloadForMessage(msg) }
            withContext(Dispatchers.IO) { Thread.sleep(50) }
            assertEquals(1, requestCount.get())

            firstJob.cancelAndJoin()
            val file = withContext(Dispatchers.IO) {
                withTimeout(5_000L) { secondJob.await() }
            }!!

            assertEquals("fresh-waiter-response", file.readText())
            assertEquals(2, requestCount.get())
            file.delete()
        } finally {
            releaseFirst.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `forceRestart past 500ms cancel wait isolates Flight 2 temp file while Flight 1 is still unwinding`() = runTest {
        val plain = ByteArray(16_384) { (it % 199).toByte() }
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()

        val captured1 = ByteArrayOutputStream()
        val captured2 = ByteArrayOutputStream()
        val streamIndex = AtomicInteger(0)
        val flight1InDecrypt = CountDownLatch(1)
        val releaseFlight1 = CountDownLatch(1)
        val flight1StreamClosed = CountDownLatch(1)
        val flight1BlockedOnce = AtomicBoolean(false)

        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } answers {
            if (streamIndex.getAndIncrement() == 0) {
                object : FilterOutputStream(captured1) {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (flight1BlockedOnce.compareAndSet(false, true)) {
                            flight1InDecrypt.countDown()
                            releaseFlight1.await(5, TimeUnit.SECONDS)
                        }
                        out.write(b, off, len)
                    }

                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            flight1StreamClosed.countDown()
                        }
                    }
                }
            } else {
                captured2
            }
        }
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val flight2Requested = CountDownLatch(1)
        val allowFlight2Response = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requestCount.getAndIncrement() == 0) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes))
                } else {
                    flight2Requested.countDown()
                    allowFlight2Response.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody(Buffer().write(cipherBytes))
                }
            }
        }
        server.start()
        val now = AtomicLong(1_000L)
        try {
            val realManager = MediaFileManager(
                context = context,
                httpClient = OkHttpClient(),
                documentFiles = DocumentFiles(context),
                stickerDownloads = stickerDownloads,
                legacyMediaBackupFetcher = legacyMediaBackupFetcher,
                clock = now::get,
                staleDownloadThresholdMs = 10_000L,
            )
            val url = server.url("/media/c1/slowUnwind.enc").toString()
            val enc = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64)

            val firstJob = launch(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "slowUnwind", MessageType.IMAGE, url, null, "image/jpeg", null,
                    encryption = enc,
                )
            }
            assertTrue("Flight 1 never reached decrypt", flight1InDecrypt.await(3, TimeUnit.SECONDS))

            // Advance clock past stale threshold; Flight 1 is blocked > 500 ms inside decryptStream.
            now.addAndGet(11_000L)
            val secondJob = async(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "slowUnwind", MessageType.IMAGE, url, null, "image/jpeg", null,
                    encryption = enc, forceRestart = true,
                )
            }
            assertTrue("Flight 2 never started after 500ms timeout", flight2Requested.await(3, TimeUnit.SECONDS))

            // Unwind Flight 1 while Flight 2 is mid-transfer — must not corrupt or delete Flight 2's file.
            releaseFlight1.countDown()
            assertTrue("Flight 1 never finished unwinding", flight1StreamClosed.await(3, TimeUnit.SECONDS))

            allowFlight2Response.countDown()
            val result = withContext(Dispatchers.IO) { withTimeout(5_000L) { secondJob.await() } }!!
            withContext(Dispatchers.IO) { withTimeout(5_000L) { firstJob.join() } }

            assertEquals("slowUnwind.jpg", result.name)
            assertArrayEquals(plain, captured2.toByteArray())
            val downloadsDir = File(realContext.cacheDir, MediaFileManager.DOWNLOADS_FOLDER)
            val isolatedTempFiles = downloadsDir.listFiles { f -> f.name.startsWith("slowUnwind.") && f.name != "slowUnwind.enc.part" }
            assertTrue("Isolated enc.part temp file must be cleaned up", isolatedTempFiles.isNullOrEmpty())
        } finally {
            releaseFlight1.countDown()
            allowFlight2Response.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `cancelled downloadToFile does not fall back to legacyMediaBackupFetcher`() = runTest {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (requestCount.getAndIncrement() == 0) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(200).setBody("blocked")
                } else {
                    MockResponse().setResponseCode(200).setBody("replaced-ok")
                }
            }
        }
        server.start()
        val now = AtomicLong(1_000L)
        try {
            val realManager = MediaFileManager(
                context = context,
                httpClient = OkHttpClient(),
                documentFiles = DocumentFiles(context),
                stickerDownloads = stickerDownloads,
                legacyMediaBackupFetcher = legacyMediaBackupFetcher,
                clock = now::get,
                staleDownloadThresholdMs = 10_000L,
            )

            // 1. Caller cancellation mid-transfer
            val cancelUrl = server.url("/media/c1/cancelDoc.txt").toString()
            val cancelledJob = launch(Dispatchers.IO) {
                realManager.downloadFor("c1", "cancelDoc", MessageType.DOCUMENT, cancelUrl, "a.txt", "text/plain", null)
            }
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS))
            cancelledJob.cancelAndJoin()

            // 2. forceRestart replacement mid-transfer
            val stalledStarted = CountDownLatch(1)
            val releaseStalled = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                private val count = AtomicInteger(0)
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (count.getAndIncrement() == 0) {
                        stalledStarted.countDown()
                        releaseStalled.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody("stalled")
                    } else {
                        MockResponse().setResponseCode(200).setBody("replaced-ok")
                    }
                }
            }
            val replaceUrl = server.url("/media/c1/replacedDoc.txt").toString()
            val stalledJob = launch(Dispatchers.IO) {
                realManager.downloadFor("c1", "replacedDoc", MessageType.DOCUMENT, replaceUrl, "b.txt", "text/plain", null)
            }
            assertTrue(stalledStarted.await(3, TimeUnit.SECONDS))

            now.addAndGet(11_000L)
            val file = withContext(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "replacedDoc", MessageType.DOCUMENT, replaceUrl, "b.txt", "text/plain", null,
                    forceRestart = true,
                )
            }!!
            releaseStalled.countDown()
            stalledJob.join()

            assertEquals("replaced-ok", file.readText())
            coVerify(exactly = 0) { legacyMediaBackupFetcher.downloadAndDecrypt(any(), any()) }
            file.delete()
        } finally {
            releaseFirst.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `EOFException during decrypt deletes truncated encPart`() = runTest {
        val plain = ByteArray(1_024) { it.toByte() }
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val truncatedCipher = cipherOut.toByteArray().copyOfRange(0, 12)

        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } answers { ByteArrayOutputStream() }
        every { resolver.delete(rowUri, null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(truncatedCipher)))

            val result = runCatching {
                realManager.downloadFor(
                    chatId = "c1",
                    messageId = "truncEnc",
                    type = MessageType.IMAGE,
                    mediaUrl = server.url("/media/c1/truncEnc.enc").toString(),
                    fileName = null,
                    mimeType = "image/jpeg",
                    stickerId = null,
                    encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
                )
            }
            assertTrue(result.exceptionOrNull() is EOFException)
            assertFalse("Truncated encPart must be deleted on decrypt EOFException", realManager.encPartFile("truncEnc").exists())
        } finally {
            server.shutdown()
        }
    }

    // ── Phase 2: downloadStates progress/failure/cleanup & saveLocalThumbnailBytes ──

    @Test
    fun `downloadStates emits Downloading progress across Range resume and clears on completion`() = runTest {
        val plain = ByteArray(120_000) { (it % 251).toByte() }
        val cipherOut = ByteArrayOutputStream()
        val info = MediaCrypto.encryptStream(plain.inputStream(), cipherOut)
        val cipherBytes = cipherOut.toByteArray()
        val splitAt = cipherBytes.size / 2

        every { resolver.insert(any(), any()) } returns rowUri
        every { resolver.openOutputStream(rowUri) } answers { ByteArrayOutputStream() }
        every { resolver.update(rowUri, any(), null, null) } returns 1

        val server = MockWebServer()
        server.start()
        try {
            val clockMs = AtomicLong(1_000L)
            val realManager = MediaFileManager(
                context = context,
                httpClient = OkHttpClient(),
                documentFiles = DocumentFiles(context),
                stickerDownloads = stickerDownloads,
                legacyMediaBackupFetcher = legacyMediaBackupFetcher,
                clock = { clockMs.addAndGet(150L) },
                staleDownloadThresholdMs = 10_000L,
            )
            val encPart = realManager.encPartFile("progResume")
            encPart.parentFile!!.mkdirs()
            encPart.writeBytes(cipherBytes.copyOfRange(0, splitAt))

            val remaining = cipherBytes.copyOfRange(splitAt, cipherBytes.size)
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $splitAt-${cipherBytes.size - 1}/${cipherBytes.size}")
                    .setBody(Buffer().write(remaining))
            )

            val observed = mutableListOf<MediaDownloadState?>()
            val collector = launch(Dispatchers.Unconfined) {
                realManager.downloadStates.collect { map ->
                    observed += map["progResume"]
                }
            }

            realManager.downloadFor(
                chatId = "c1",
                messageId = "progResume",
                type = MessageType.IMAGE,
                mediaUrl = server.url("/media/c1/progResume.enc").toString(),
                fileName = null,
                mimeType = "image/jpeg",
                stickerId = null,
                encryption = MediaEncryptionParams(info.keyB64, info.ivB64, info.sha256B64),
            )
            collector.cancel()

            val downloadingStates = observed.filterIsInstance<MediaDownloadState.Downloading>()
            assertTrue("Expected Downloading(null) initial state", downloadingStates.any { it.progress == null })
            val numericProgress = downloadingStates.mapNotNull { it.progress }
            assertTrue("Expected numeric progress states", numericProgress.isNotEmpty())
            assertTrue(
                "Resumed progress must start near existingBytes/total (~0.5), got ${numericProgress.first()}",
                numericProgress.first() >= 0.45f,
            )
            assertNull("Completed download must clear downloadStates entry", realManager.downloadStates.value["progResume"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `downloadStates emits Failed on error and clears stale Failed when retry starts and succeeds`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val url = server.url("/media/c1/retryState.txt").toString()

            server.enqueue(MockResponse().setResponseCode(503))
            val failure = runCatching {
                realManager.downloadFor("c1", "retryState", MessageType.DOCUMENT, url, "r.txt", "text/plain", null)
            }
            assertTrue(failure.isFailure)
            assertTrue(realManager.downloadStates.value["retryState"] is MediaDownloadState.Failed)

            server.enqueue(MockResponse().setResponseCode(200).setBody("recovered"))
            val observedDuringRetry = mutableListOf<MediaDownloadState?>()
            val collector = launch(Dispatchers.Unconfined) {
                realManager.downloadStates.collect { observedDuringRetry += it["retryState"] }
            }
            val file = realManager.downloadFor("c1", "retryState", MessageType.DOCUMENT, url, "r.txt", "text/plain", null)!!
            collector.cancel()

            assertTrue(
                "Retry should transition to Downloading before clearing",
                observedDuringRetry.any { it is MediaDownloadState.Downloading },
            )
            assertNull(realManager.downloadStates.value["retryState"])
            file.delete()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `cancelled download and thumbnail download do not emit Failed or pollute downloadStates`() = runTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.contains("thumb") == true) {
                    return MockResponse().setResponseCode(500)
                }
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("cancelled")
            }
        }
        server.start()
        try {
            val realManager = MediaFileManager(
                context, OkHttpClient(), DocumentFiles(context), stickerDownloads, legacyMediaBackupFetcher,
            )
            val job = launch(Dispatchers.IO) {
                realManager.downloadFor(
                    "c1", "cancelNoFail", MessageType.DOCUMENT,
                    server.url("/media/c1/cancelNoFail.txt").toString(), "c.txt", "text/plain", null,
                )
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertNull("Cancelled download must not emit Failed", realManager.downloadStates.value["cancelNoFail"])

            // Thumbnail failure must not pollute downloadStates[messageId] or downloadStates["thumb:$messageId"].
            val thumbResult = runCatching {
                realManager.downloadEncryptedThumbnail(
                    messageId = "vidThumbOnly",
                    thumbnailUrl = server.url("/media/c1/thumb.enc").toString(),
                    encryption = MediaEncryptionParams("k", "iv", "sha"),
                )
            }
            assertTrue(thumbResult.isFailure)
            assertTrue(realManager.downloadStates.value.isEmpty())
        } finally {
            release.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `saveLocalThumbnailBytes writes atomically to thumbs dir without leftover part files`() = runTest {
        val bytes1 = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02)
        val bytes2 = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x03, 0x04, 0x05)

        val file1 = manager.saveLocalThumbnailBytes("inline1", bytes1)
        assertEquals(File(realContext.filesDir, "thumbs/inline1.jpg"), file1)
        assertArrayEquals(bytes1, file1.readBytes())

        val file2 = manager.saveLocalThumbnailBytes("inline1", bytes2)
        assertEquals(file1, file2)
        assertArrayEquals(bytes2, file2.readBytes())

        val leftoverParts = file1.parentFile?.listFiles { f -> f.name.endsWith(".part") }
        assertTrue("No .part files should remain after atomic save", leftoverParts.isNullOrEmpty())
        file2.delete()
    }
}
