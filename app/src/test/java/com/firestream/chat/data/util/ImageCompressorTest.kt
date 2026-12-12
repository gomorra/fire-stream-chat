package com.firestream.chat.data.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.firestream.chat.domain.model.ImageQuality
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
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

    private fun writeNoisyJpeg(file: File, width: Int, height: Int, quality: Int = 92) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30, 80, 140))
        val paint = Paint()
        for (i in 0 until 40) {
            paint.color = Color.rgb((i * 37) % 255, (i * 73) % 255, (i * 19) % 255)
            canvas.drawCircle(
                ((i * 113) % width).toFloat(),
                ((i * 97) % height).toFloat(),
                (maxOf(width, height) / 16f),
                paint,
            )
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        bitmap.recycle()
    }

    @Test
    fun `generateInlinePreview caps dimensions at 64 px and output bytes at 3 KiB`() = runTest {
        val srcFile = File(context.cacheDir, "inline_src.jpg").apply { deleteOnExit() }
        writeNoisyJpeg(srcFile, 800, 600, quality = 90)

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

    @Test
    fun `STANDARD caps long edge at 1600 px and encodes JPEG`() = runTest {
        val srcFile = File(context.cacheDir, "std_src.jpg").apply { deleteOnExit() }
        writeNoisyJpeg(srcFile, 3200, 2400)

        val result = compressor.processImage(Uri.fromFile(srcFile), ImageQuality.STANDARD)
        try {
            assertEquals("image/jpeg", result.mimeType)
            assertEquals(1600, result.width)
            assertEquals(1200, result.height)
            assertTrue(result.file.length() > 0L)
        } finally {
            result.file.delete()
        }
    }

    @Test
    fun `HIGH caps at 4096 px without upscaling and stays smaller than q100`() = runTest {
        val srcFile = File(context.cacheDir, "high_src.jpg").apply { deleteOnExit() }
        writeNoisyJpeg(srcFile, 2400, 1800, quality = 95)

        val q100Bytes = ByteArrayOutputStream().use { out ->
            val bmp = BitmapFactory.decodeFile(srcFile.absolutePath)
            bmp.compress(Bitmap.CompressFormat.JPEG, 100, out)
            bmp.recycle()
            out.size().toLong()
        }

        val result = compressor.processImage(Uri.fromFile(srcFile), ImageQuality.HIGH)
        try {
            assertEquals("image/jpeg", result.mimeType)
            assertEquals(2400, result.width)
            assertEquals(1800, result.height)
            assertTrue(
                "HIGH q90 (${result.file.length()}) must be smaller than q100 ($q100Bytes)",
                result.file.length() < q100Bytes,
            )
        } finally {
            result.file.delete()
        }
    }

    @Test
    fun `ORIGINAL with includeMetadata false strips EXIF without bloating and preserves orientation`() = runTest {
        val srcFile = File(context.cacheDir, "orig_exif.jpg").apply { deleteOnExit() }
        writeNoisyJpeg(srcFile, 1200, 800)
        ExifInterface(srcFile.absolutePath).apply {
            setAttribute(ExifInterface.TAG_MAKE, "TestCamera")
            setAttribute(ExifInterface.TAG_MODEL, "ModelX")
            setLatLong(52.52, 13.40)
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val originalLength = srcFile.length()

        val result = compressor.processImage(
            Uri.fromFile(srcFile),
            ImageQuality.ORIGINAL,
            includeMetadata = false,
        )
        try {
            assertEquals("image/jpeg", result.mimeType)
            // Orientation 90° swaps 1200x800 to 800x1200
            assertEquals(800, result.width)
            assertEquals(1200, result.height)
            assertTrue(
                "Stripped original (${result.file.length()}) must not exceed original ($originalLength)",
                result.file.length() <= originalLength,
            )
            val strippedExif = ExifInterface(result.file.absolutePath)
            assertNull(strippedExif.getAttribute(ExifInterface.TAG_MAKE))
            assertNull(strippedExif.getAttribute(ExifInterface.TAG_MODEL))
            assertNull(strippedExif.latLong)
            assertEquals(
                ExifInterface.ORIENTATION_ROTATE_90,
                strippedExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
            )
        } finally {
            result.file.delete()
        }
    }

    @Test
    fun `ORIGINAL with includeMetadata false falls back to HIGH on unsupported WebP container`() = runTest {
        val srcFile = File(context.cacheDir, "orig_fallback.webp").apply { deleteOnExit() }
        val bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.GREEN)
        srcFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, it) }
        bitmap.recycle()

        val result = compressor.processImage(
            Uri.fromFile(srcFile),
            ImageQuality.ORIGINAL,
            includeMetadata = false,
        )
        try {
            assertEquals("image/jpeg", result.mimeType)
            assertEquals(800, result.width)
            assertEquals(600, result.height)
        } finally {
            result.file.delete()
        }
    }

    @Test
    fun `ORIGINAL with includeMetadata true preserves exact bytes and mimeType`() = runTest {
        val pngFile = File(context.cacheDir, "orig_keep.png").apply { deleteOnExit() }
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.RED)
        pngFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val expectedBytes = pngFile.readBytes()

        val result = compressor.processImage(
            Uri.fromFile(pngFile),
            ImageQuality.ORIGINAL,
            includeMetadata = true,
        )
        try {
            assertEquals("image/png", result.mimeType)
            assertEquals(640, result.width)
            assertEquals(480, result.height)
            assertArrayEquals(expectedBytes, result.file.readBytes())
        } finally {
            result.file.delete()
        }
    }
}
