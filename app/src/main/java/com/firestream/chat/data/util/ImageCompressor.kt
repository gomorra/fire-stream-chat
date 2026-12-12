package com.firestream.chat.data.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.util.ImageEditGeometry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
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
        /** Long-edge cap for a Standard send. `internal` so [ImageEditRasterizer]
         * can quote the same number in the quality sheet's estimate. */
        internal const val MAX_DIMENSION = 1600
        internal const val HIGH_MAX_DIMENSION = ImageEditGeometry.WORKING_MAX_DIMENSION
        private const val STANDARD_JPEG_QUALITY = 80
        private const val HIGH_JPEG_QUALITY = 90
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
                    val source = createDecoderSource(uri)
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.isMutableRequired = false
                        val srcW = info.size.width
                        val srcH = info.size.height
                        if (srcW > 0 && srcH > 0) {
                            val (targetW, targetH) = ImageEditGeometry.cappedSize(
                                srcW,
                                srcH,
                                INLINE_PREVIEW_MAX_DIMENSION,
                            )
                            if (targetW != srcW || targetH != srcH) {
                                decoder.setTargetSize(targetW, targetH)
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
     * Processes [uri] according to [quality] and [includeMetadata]:
     * - [ImageQuality.STANDARD]: <= 1600 px long edge, JPEG q80 via [ImageDecoder].
     * - [ImageQuality.HIGH]: <= 4096 px long edge, JPEG q90 via [ImageDecoder].
     * - [ImageQuality.ORIGINAL]:
     *   - When [includeMetadata] is `true`, copies the original bytes verbatim.
     *   - When [includeMetadata] is `false`, losslessly strips metadata via
     *     [ImageMetadataStripper] (JPEG/PNG) or falls back safely to [ImageQuality.HIGH]
     *     when the container lacks lossless stripping (e.g. HEIC/WebP).
     *
     * Holds a [MediaProcessingLimiter] permit for the duration so multi-image
     * batches stay memory-bounded.
     */
    suspend fun processImage(
        uri: Uri,
        quality: ImageQuality,
        includeMetadata: Boolean = false,
    ): ImageResult = processingLimiter.withPermit {
        withContext(Dispatchers.IO) {
            when (quality) {
                ImageQuality.STANDARD -> decodeAndEncodeJpeg(uri, MAX_DIMENSION, STANDARD_JPEG_QUALITY)
                ImageQuality.HIGH -> decodeAndEncodeJpeg(uri, HIGH_MAX_DIMENSION, HIGH_JPEG_QUALITY)
                ImageQuality.ORIGINAL -> processOriginal(uri, includeMetadata)
            }
        }
    }

    private fun decodeAndEncodeJpeg(
        uri: Uri,
        maxDimension: Int,
        jpegQuality: Int,
    ): ImageResult {
        val source = createDecoderSource(uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            val srcW = info.size.width
            val srcH = info.size.height
            if (srcW > 0 && srcH > 0) {
                val (targetW, targetH) = ImageEditGeometry.cappedSize(srcW, srcH, maxDimension)
                if (targetW != srcW || targetH != srcH) {
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        }
        val outWidth = bitmap.width
        val outHeight = bitmap.height
        val outputFile = createTempFile(".jpg")
        try {
            outputFile.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            }
        } catch (t: Throwable) {
            outputFile.delete()
            throw t
        } finally {
            bitmap.recycle()
        }
        return ImageResult(outputFile, outWidth, outHeight, "image/jpeg")
    }

    private fun processOriginal(uri: Uri, includeMetadata: Boolean): ImageResult {
        if (includeMetadata) {
            val copied = createTempFile(".orig")
            try {
                openInputStream(uri).use { input ->
                    copied.outputStream().use { output -> input.copyTo(output) }
                }
                val mimeType = sniffImageMimeType(copied, uri)
                val ext = extensionForMime(mimeType)
                val target = if (ext != "orig") {
                    createTempFile(".$ext").also { renamed ->
                        if (!copied.renameTo(renamed)) {
                            copied.inputStream().use { i -> renamed.outputStream().use { o -> i.copyTo(o) } }
                            copied.delete()
                        }
                    }
                } else {
                    copied
                }
                val (width, height) = readOrientedBounds(target)
                if (width > 0 && height > 0) {
                    return ImageResult(target, width, height, mimeType)
                }
                target.delete()
            } catch (t: Throwable) {
                copied.delete()
                if (t is CancellationException) throw t
                throw t
            }
            return decodeAndEncodeJpeg(uri, HIGH_MAX_DIMENSION, HIGH_JPEG_QUALITY)
        }

        val strippedCandidate = createTempFile(".strip")
        val stripped = try {
            openInputStream(uri).use { input ->
                ImageMetadataStripper.strip(input, strippedCandidate)
            }
        } catch (t: Throwable) {
            strippedCandidate.delete()
            if (t is CancellationException) throw t
            StrippedResult.Unsupported
        }

        if (stripped is StrippedResult.Lossless) {
            val ext = extensionForMime(stripped.mimeType)
            val finalFile = createTempFile(".$ext")
            if (!stripped.file.renameTo(finalFile)) {
                stripped.file.inputStream().use { i -> finalFile.outputStream().use { o -> i.copyTo(o) } }
                stripped.file.delete()
            }
            val (width, height) = readOrientedBounds(finalFile)
            if (width > 0 && height > 0) {
                return ImageResult(finalFile, width, height, stripped.mimeType)
            }
            finalFile.delete()
        } else {
            strippedCandidate.delete()
        }

        // Unsupported container (HEIC, WebP, AVIF) or malformed stream: fall back
        // safely to HIGH re-encode so metadata never leaks when OFF.
        return decodeAndEncodeJpeg(uri, HIGH_MAX_DIMENSION, HIGH_JPEG_QUALITY)
    }

    private fun createDecoderSource(uri: Uri): ImageDecoder.Source =
        if ((uri.scheme == "file" || uri.scheme == null) && uri.path != null) {
            ImageDecoder.createSource(File(uri.path!!))
        } else {
            ImageDecoder.createSource(context.contentResolver, uri)
        }

    private fun openInputStream(uri: Uri): InputStream {
        if ((uri.scheme == "file" || uri.scheme == null) && uri.path != null) {
            return File(uri.path!!).inputStream()
        }
        return context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open URI: $uri")
    }

    private fun readOrientedBounds(file: File): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val w = options.outWidth
        val h = options.outHeight
        if (w <= 0 || h <= 0) return 0 to 0
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val rotated = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
        return if (rotated) h to w else w to h
    }

    private fun sniffImageMimeType(file: File, uri: Uri): String {
        val header = ByteArray(16)
        val read = runCatching {
            file.inputStream().use { input ->
                var total = 0
                while (total < header.size) {
                    val n = input.read(header, total, header.size - total)
                    if (n <= 0) break
                    total += n
                }
                total
            }
        }.getOrDefault(0)

        if (read >= 2 && (header[0].toInt() and 0xFF) == 0xFF && (header[1].toInt() and 0xFF) == 0xD8) {
            return "image/jpeg"
        }
        if (read >= 8 &&
            header[0] == 0x89.toByte() && header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() && header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() && header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() && header[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (read >= 12 &&
            header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        if (read >= 12 &&
            header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) {
            val brand = String(header, 8, 4, Charsets.US_ASCII)
            when (brand) {
                "heic", "heix", "hevc", "hevx" -> return "image/heic"
                "mif1", "msf1" -> return "image/heif"
            }
        }
        if (read >= 6) {
            val sig = String(header, 0, 6, Charsets.US_ASCII)
            if (sig == "GIF87a" || sig == "GIF89a") return "image/gif"
        }

        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val fromBounds = options.outMimeType?.lowercase()?.takeIf { it.startsWith("image/") }
        if (fromBounds != null) return if (fromBounds == "image/jpg") "image/jpeg" else fromBounds

        val fromResolver = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.lowercase()?.takeIf { it.startsWith("image/") }
        if (fromResolver != null) return if (fromResolver == "image/jpg") "image/jpeg" else fromResolver

        return "image/jpeg"
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/gif" -> "gif"
        else -> "jpg"
    }

    private fun createTempFile(suffix: String): File {
        val dir = File(context.cacheDir, "compressed").also { it.mkdirs() }
        return File.createTempFile("img_", suffix, dir)
    }
}
