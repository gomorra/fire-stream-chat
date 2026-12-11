package com.firestream.chat.data.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class ImageResult(
    val file: File,
    val width: Int,
    val height: Int,
    val mimeType: String
)

@Singleton
class ImageCompressor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val processingLimiter: MediaProcessingLimiter,
) {
    companion object {
        /** Long-edge cap for a standard (non-HD) send. `internal` so [ImageEditRasterizer]
         * can quote the same number in the HD sheet's estimate instead of restating it. */
        internal const val MAX_DIMENSION = 1600
        private const val JPEG_QUALITY = 80
        internal const val INLINE_PREVIEW_MAX_DIMENSION = 64
        internal const val INLINE_PREVIEW_MAX_BYTES = 3 * 1024
        private const val INLINE_PREVIEW_QUALITY = 40
        private const val INLINE_PREVIEW_FALLBACK_QUALITY = 20
    }

    /**
     * Generates a tiny (<= 64 px, <= 3 KiB) EXIF-oriented lossy WebP preview
     * suitable for embedding inline inside a 1:1 E2EE `MessageEnvelope`.
     * Returns `null` if decoding fails or even reduced-quality output exceeds 3 KiB.
     */
    suspend fun generateInlinePreview(uri: Uri): ByteArray? =
        processingLimiter.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    val source = if (uri.scheme == "file" && uri.path != null) {
                        ImageDecoder.createSource(File(uri.path!!))
                    } else {
                        ImageDecoder.createSource(context.contentResolver, uri)
                    }
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.isMutableRequired = false
                        val srcW = info.size.width
                        val srcH = info.size.height
                        if (srcW > 0 && srcH > 0) {
                            val longest = maxOf(srcW, srcH)
                            if (longest > INLINE_PREVIEW_MAX_DIMENSION) {
                                val scale = INLINE_PREVIEW_MAX_DIMENSION.toFloat() / longest
                                decoder.setTargetSize(
                                    (srcW * scale).toInt().coerceAtLeast(1),
                                    (srcH * scale).toInt().coerceAtLeast(1),
                                )
                            }
                        }
                    }
                    try {
                        encodeInlinePreviewWithinCap(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
        }

    private fun encodeInlinePreviewWithinCap(bitmap: Bitmap): ByteArray? {
        for (quality in listOf(INLINE_PREVIEW_QUALITY, INLINE_PREVIEW_FALLBACK_QUALITY)) {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, out)
            if (ok) {
                val bytes = out.toByteArray()
                if (bytes.isNotEmpty() && bytes.size <= INLINE_PREVIEW_MAX_BYTES) return bytes
            }
        }
        return null
    }

    /**
     * Decodes, rotates and re-encodes [uri]. Holds a full bitmap while it runs, so
     * it takes a [MediaProcessingLimiter] permit for the duration — that is the
     * only thing standing between a large multi-image batch and an OOM.
     */
    suspend fun processImage(uri: Uri, fullQuality: Boolean): ImageResult =
        processingLimiter.withPermit { compressImage(uri, fullQuality) }

    private suspend fun compressImage(uri: Uri, fullQuality: Boolean): ImageResult = withContext(Dispatchers.IO) {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open URI: $uri")

        // Step 1: Read dimensions without loading full bitmap
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        inputStream.use { BitmapFactory.decodeStream(it, null, options) }
        val originalWidth = options.outWidth
        val originalHeight = options.outHeight

        // Step 2: Read EXIF orientation
        val exifRotation = readExifRotation(uri)

        // Step 3: Calculate dimensions after rotation
        val isRotated = exifRotation == 90 || exifRotation == 270
        val sourceWidth = if (isRotated) originalHeight else originalWidth
        val sourceHeight = if (isRotated) originalWidth else originalHeight

        if (fullQuality) {
            // Full quality: decode full bitmap, apply rotation if needed, re-encode at 100
            val bitmap = decodeBitmap(uri, sampleSize = 1)
            val rotated = applyRotation(bitmap, exifRotation)
            val outputFile = createTempFile()
            outputFile.outputStream().use { out ->
                rotated.compress(Bitmap.CompressFormat.JPEG, 100, out)
            }
            if (rotated !== bitmap) bitmap.recycle()
            rotated.recycle()
            ImageResult(outputFile, sourceWidth, sourceHeight, "image/jpeg")
        } else {
            // Compressed: resize to MAX_DIMENSION on longest edge, JPEG_QUALITY
            val longestEdge = maxOf(sourceWidth, sourceHeight)
            val scale = if (longestEdge > MAX_DIMENSION) MAX_DIMENSION.toFloat() / longestEdge else 1f
            val targetWidth = (sourceWidth * scale).toInt().coerceAtLeast(1)
            val targetHeight = (sourceHeight * scale).toInt().coerceAtLeast(1)

            // Use inSampleSize for memory-safe initial decode
            val sampleSize = calculateInSampleSize(
                originalWidth, originalHeight,
                if (isRotated) targetHeight else targetWidth,
                if (isRotated) targetWidth else targetHeight
            )
            val sampled = decodeBitmap(uri, sampleSize)
            val rotated = applyRotation(sampled, exifRotation)

            // Fine-scale to exact target dimensions
            val scaled = if (rotated.width != targetWidth || rotated.height != targetHeight) {
                Bitmap.createScaledBitmap(rotated, targetWidth, targetHeight, true).also {
                    if (it !== rotated) rotated.recycle()
                }
            } else {
                rotated
            }
            if (sampled !== rotated && sampled !== scaled) sampled.recycle()

            val outputFile = createTempFile()
            outputFile.outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            scaled.recycle()
            ImageResult(outputFile, targetWidth, targetHeight, "image/jpeg")
        }
    }

    private fun readExifRotation(uri: Uri): Int {
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return 0
            val exif = ExifInterface(input)
            input.close()
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun applyRotation(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun decodeBitmap(uri: Uri, sampleSize: Int): Bitmap {
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open URI: $uri")
        return input.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalArgumentException("Cannot decode image: $uri")
    }

    private fun calculateInSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        var sampleSize = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfHeight = srcHeight / 2
            val halfWidth = srcWidth / 2
            while (halfHeight / sampleSize >= reqHeight && halfWidth / sampleSize >= reqWidth) {
                sampleSize *= 2
            }
        }
        return sampleSize
    }

    private fun createTempFile(): File {
        val dir = File(context.cacheDir, "compressed").also { it.mkdirs() }
        return File.createTempFile("img_", ".jpg", dir)
    }
}
