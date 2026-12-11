package com.firestream.chat.data.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [31], application = android.app.Application::class)
class ImageCompressorTest {

    private lateinit var context: Context
    private lateinit var compressor: ImageCompressor

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        compressor = ImageCompressor(context, MediaProcessingLimiter())
    }

    @Test
    fun `generateInlinePreview caps dimensions at 64 px and output bytes at 3 KiB`() = runTest {
        val srcFile = File(context.cacheDir, "inline_src.jpg").apply { deleteOnExit() }
        val bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        val paint = Paint().apply { color = Color.YELLOW }
        canvas.drawCircle(400f, 300f, 180f, paint)
        srcFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()

        val previewBytes = compressor.generateInlinePreview(Uri.fromFile(srcFile))

        assertNotNull(previewBytes)
        previewBytes!!
        assertTrue("Inline preview must be non-empty", previewBytes.isNotEmpty())
        assertTrue(
            "Inline preview must be <= 3 KiB, got ${previewBytes.size}",
            previewBytes.size <= ImageCompressor.INLINE_PREVIEW_MAX_BYTES,
        )
        val decoded = BitmapFactory.decodeByteArray(previewBytes, 0, previewBytes.size)
        assertNotNull(decoded)
        assertTrue(
            "Longest edge must be <= 64 px, got ${decoded.width}x${decoded.height}",
            maxOf(decoded.width, decoded.height) <= ImageCompressor.INLINE_PREVIEW_MAX_DIMENSION,
        )
        decoded.recycle()
    }

    @Test
    fun `generateInlinePreview returns null for unreadable or corrupt URI`() = runTest {
        val missing = File(context.cacheDir, "does_not_exist.jpg")
        assertNull(compressor.generateInlinePreview(Uri.fromFile(missing)))

        val corrupt = File(context.cacheDir, "corrupt_inline.jpg").apply {
            writeText("not an image")
            deleteOnExit()
        }
        assertNull(compressor.generateInlinePreview(Uri.fromFile(corrupt)))
    }
}
