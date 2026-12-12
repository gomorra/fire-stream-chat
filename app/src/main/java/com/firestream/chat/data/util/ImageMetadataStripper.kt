package com.firestream.chat.data.util

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32

sealed interface StrippedResult {
    data class Lossless(val file: File, val mimeType: String) : StrippedResult
    data object Unsupported : StrippedResult
}

/**
 * Losslessly strips metadata (EXIF, XMP, IPTC/Photoshop, comments, vendor APPn
 * extensions) from JPEG and PNG streams without decoding or re-encoding pixel
 * data.
 *
 * - **JPEG:** Applies a strict marker allowlist to both pre-SOS and inter-scan
 *   markers: keeps structural/decode markers (`SOF*`, `DHT`, `DAC`, `DQT`,
 *   `DNL`, `DRI`, `DHP`, `EXP`, `TEM`, `RST0..RST7`), `APP0` only when the
 *   payload starts with `"JFIF\u0000"`, `APP2` only when the payload starts
 *   with `"ICC_PROFILE\u0000"`, `APP14` only when the payload starts with
 *   `"Adobe\u0000"`, and the compressed entropy scan byte-for-byte intact. Drops
 *   all other markers (`APP1` EXIF/XMP/etc., `APP3..APP13`, `APP15`, non-JFIF
 *   `APP0`, non-ICC `APP2` such as `MPF\0`/`FPXR\0`, non-Adobe `APP14`, `COM`,
 *   `JPGn`, etc.). When the source carried an EXIF `Orientation` in `2..8`,
 *   injects a minimal 36-byte 1-tag `APP1` segment containing only
 *   `TAG_ORIENTATION` (`0x0112`).
 * - **PNG:** Copies critical chunks (`IHDR`, `PLTE`, `IDAT`, `IEND`) and
 *   color/rendering chunks (`iCCP`, `sRGB`, `gAMA`, `cHRM`, `tRNS`, `pHYs`),
 *   dropping metadata chunks (`eXIf`, `tEXt`, `zTXt`, `iTXt`, `tIME`) and
 *   unknown ancillary chunks while verifying every chunk's CRC-32.
 *
 * Returns [StrippedResult.Unsupported] for unsupported containers (HEIC, AVIF,
 * WebP, etc.) or malformed/truncated streams so callers fall back to safe
 * re-encoding when metadata must not leak.
 */
object ImageMetadataStripper {

    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_PRE_SOS_BYTES = 16 * 1024 * 1024
    private const val MAX_PNG_CHUNK_BYTES = 64L * 1024 * 1024

    private const val JPEG_MARKER_PREFIX = 0xFF
    private const val MARKER_TEM = 0x01
    private const val MARKER_DHT = 0xC4
    private const val MARKER_DAC = 0xCC
    private const val MARKER_RST0 = 0xD0
    private const val MARKER_RST7 = 0xD7
    private const val MARKER_SOI = 0xD8
    private const val MARKER_EOI = 0xD9
    private const val MARKER_SOS = 0xDA
    private const val MARKER_DQT = 0xDB
    private const val MARKER_DNL = 0xDC
    private const val MARKER_DRI = 0xDD
    private const val MARKER_DHP = 0xDE
    private const val MARKER_EXP = 0xDF
    private const val MARKER_APP0 = 0xE0
    private const val MARKER_APP1 = 0xE1
    private const val MARKER_APP2 = 0xE2
    private const val MARKER_APP14 = 0xEE

    private val JFIF_PREFIX = "JFIF\u0000".toByteArray(Charsets.US_ASCII)
    private val ICC_PROFILE_PREFIX = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
    private val ADOBE_PREFIX = "Adobe\u0000".toByteArray(Charsets.US_ASCII)
    private val EXIF_PREFIX = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)

    private const val EXIF_TAG_ORIENTATION = 0x0112
    private const val TIFF_TYPE_SHORT = 3

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    private val KEPT_PNG_CHUNKS = setOf(
        "IHDR", "PLTE", "IDAT", "IEND",
        "iCCP", "sRGB", "gAMA", "cHRM", "tRNS", "pHYs",
    )

    fun strip(input: InputStream, outputFile: File): StrippedResult {
        val bufferedIn = BufferedInputStream(input, BUFFER_SIZE)
        bufferedIn.mark(16)
        val header = ByteArray(8)
        val headerRead = readUpTo(bufferedIn, header, 8)
        bufferedIn.reset()

        val format = when {
            headerRead >= 2 &&
                (header[0].toInt() and 0xFF) == JPEG_MARKER_PREFIX &&
                (header[1].toInt() and 0xFF) == MARKER_SOI -> "image/jpeg"

            headerRead == 8 && header.contentEquals(PNG_SIGNATURE) -> "image/png"

            else -> return StrippedResult.Unsupported
        }

        return try {
            val ok = BufferedOutputStream(outputFile.outputStream(), BUFFER_SIZE).use { out ->
                val result = when (format) {
                    "image/jpeg" -> stripJpeg(bufferedIn, out)
                    "image/png" -> stripPng(bufferedIn, out)
                    else -> false
                }
                if (result) out.flush()
                result
            }
            if (ok) {
                StrippedResult.Lossless(outputFile, format)
            } else {
                outputFile.delete()
                StrippedResult.Unsupported
            }
        } catch (_: Throwable) {
            outputFile.delete()
            StrippedResult.Unsupported
        }
    }

    internal fun stripJpeg(input: InputStream, output: OutputStream): Boolean {
        val b0 = input.read()
        val b1 = input.read()
        if (b0 != JPEG_MARKER_PREFIX || b1 != MARKER_SOI) return false

        output.write(JPEG_MARKER_PREFIX)
        output.write(MARKER_SOI)

        var orientation = 1
        var orientationFound = false
        var sawSos = false
        var sawEoi = false
        var totalPreSosBytes = 0
        val preSosSegments = mutableListOf<Pair<Int, ByteArray>>()
        var pendingMarker = -1

        while (true) {
            val marker = if (pendingMarker >= 0) {
                pendingMarker.also { pendingMarker = -1 }
            } else {
                readNextMarker(input)
            }
            if (marker < 0) return false

            when (marker) {
                MARKER_EOI -> {
                    if (!sawSos) return false
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(MARKER_EOI)
                    sawEoi = true
                    break
                }

                MARKER_SOI -> return false

                MARKER_TEM, in MARKER_RST0..MARKER_RST7 -> {
                    if (sawSos) {
                        output.write(JPEG_MARKER_PREFIX)
                        output.write(marker)
                    } else {
                        preSosSegments += marker to ByteArray(0)
                    }
                }

                MARKER_SOS -> {
                    val length = readU16BE(input)
                    if (length < 2) return false
                    val sosHeader = readExact(input, length - 2) ?: return false

                    if (!sawSos) {
                        flushPreSosSegments(output, preSosSegments, orientation)
                        preSosSegments.clear()
                        sawSos = true
                    }

                    output.write(JPEG_MARKER_PREFIX)
                    output.write(MARKER_SOS)
                    writeU16BE(output, length)
                    output.write(sosHeader)

                    val nextMarker = copyEntropyScan(input, output)
                    if (nextMarker < 0) return false
                    pendingMarker = nextMarker
                }

                else -> {
                    val length = readU16BE(input)
                    if (length < 2) return false
                    val payloadLen = length - 2
                    val payload = readExact(input, payloadLen) ?: return false

                    if (marker == MARKER_APP1) {
                        if (!orientationFound && isExifPayload(payload)) {
                            parseExifOrientation(payload)?.let { parsed ->
                                orientation = parsed
                                orientationFound = true
                            }
                        }
                        // Drop APP1 (EXIF, XMP, etc.)
                    } else if (isAllowedJpegSegment(marker, payload)) {
                        if (!sawSos) {
                            totalPreSosBytes += length
                            if (totalPreSosBytes > MAX_PRE_SOS_BYTES) return false
                            preSosSegments += marker to payload
                        } else {
                            output.write(JPEG_MARKER_PREFIX)
                            output.write(marker)
                            writeU16BE(output, length)
                            output.write(payload)
                        }
                    }
                }
            }
        }

        return sawSos && sawEoi
    }

    private fun flushPreSosSegments(
        output: OutputStream,
        segments: List<Pair<Int, ByteArray>>,
        orientation: Int,
    ) {
        // Emit APP0 (JFIF) first if present, matching canonical JPEG layout.
        for ((marker, payload) in segments) {
            if (marker == MARKER_APP0) {
                writeSegment(output, marker, payload)
            }
        }
        if (orientation in 2..8) {
            writeMinimalOrientationApp1(output, orientation)
        }
        for ((marker, payload) in segments) {
            if (marker != MARKER_APP0) {
                if (marker == MARKER_TEM || marker in MARKER_RST0..MARKER_RST7) {
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(marker)
                } else {
                    writeSegment(output, marker, payload)
                }
            }
        }
    }

    private fun writeSegment(output: OutputStream, marker: Int, payload: ByteArray) {
        output.write(JPEG_MARKER_PREFIX)
        output.write(marker)
        writeU16BE(output, payload.size + 2)
        output.write(payload)
    }

    private fun writeMinimalOrientationApp1(output: OutputStream, orientation: Int) {
        // 36 bytes total: FF E1 | 00 22 (len=34) | "Exif\0\0" | "MM" 00 2A 00000008 |
        // IFD0: 0001 | 0112 0003 00000001 00<orientation> 0000 | 00000000
        output.write(
            byteArrayOf(
                JPEG_MARKER_PREFIX.toByte(), MARKER_APP1.toByte(),
                0x00, 0x22,
                0x45, 0x78, 0x69, 0x66, 0x00, 0x00, // "Exif\0\0"
                0x4D, 0x4D, 0x00, 0x2A,             // Big-endian TIFF + magic 42
                0x00, 0x00, 0x00, 0x08,             // Offset to IFD0
                0x00, 0x01,                         // 1 directory entry
                0x01, 0x12,                         // TAG_ORIENTATION (0x0112)
                0x00, 0x03,                         // Type SHORT (3)
                0x00, 0x00, 0x00, 0x01,             // Count = 1
                0x00, orientation.toByte(), 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00,             // Next IFD = 0
            )
        )
    }

    /**
     * Copies entropy-coded scan bytes verbatim until the next non-RST/non-stuffed
     * JPEG marker, returning that marker byte or `-1` on EOF/malformed stream.
     */
    private fun copyEntropyScan(input: InputStream, output: OutputStream): Int {
        while (true) {
            val b = input.read()
            if (b == -1) return -1
            if (b != JPEG_MARKER_PREFIX) {
                output.write(b)
                continue
            }

            var ffCount = 1
            var next = input.read()
            if (next == -1) return -1
            while (next == JPEG_MARKER_PREFIX) {
                ffCount++
                next = input.read()
                if (next == -1) return -1
            }

            when {
                next == 0x00 -> {
                    if (ffCount > 1) return -1
                    output.write(JPEG_MARKER_PREFIX)
                    output.write(0x00)
                }

                next in MARKER_RST0..MARKER_RST7 -> {
                    repeat(ffCount) { output.write(JPEG_MARKER_PREFIX) }
                    output.write(next)
                }

                else -> return next
            }
        }
    }

    private fun readNextMarker(input: InputStream): Int {
        val first = input.read()
        if (first != JPEG_MARKER_PREFIX) return -1
        var b = input.read()
        while (b == JPEG_MARKER_PREFIX) {
            b = input.read()
        }
        if (b <= 0) return -1
        return b
    }

    private fun isAllowedJpegSegment(marker: Int, payload: ByteArray): Boolean = when (marker) {
        in 0xC0..0xC3,
        MARKER_DHT,
        in 0xC5..0xC7,
        in 0xC9..0xCB,
        MARKER_DAC,
        in 0xCD..0xCF,
        MARKER_DQT,
        MARKER_DNL,
        MARKER_DRI,
        MARKER_DHP,
        MARKER_EXP -> true

        MARKER_APP0 -> payload.startsWith(JFIF_PREFIX)
        MARKER_APP2 -> payload.startsWith(ICC_PROFILE_PREFIX)
        MARKER_APP14 -> payload.startsWith(ADOBE_PREFIX)
        else -> false
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if (this[i] != prefix[i]) return false
        }
        return true
    }

    private fun isExifPayload(payload: ByteArray): Boolean = payload.startsWith(EXIF_PREFIX)

    internal fun parseExifOrientation(payload: ByteArray): Int? {
        val tiffStart = 6
        if (payload.size < tiffStart + 8) return null

        val littleEndian = when {
            payload[tiffStart] == 0x49.toByte() && payload[tiffStart + 1] == 0x49.toByte() -> true
            payload[tiffStart] == 0x4D.toByte() && payload[tiffStart + 1] == 0x4D.toByte() -> false
            else -> return null
        }

        if (readTiffU16(payload, tiffStart + 2, littleEndian) != 0x002A) return null
        val ifd0Rel = readTiffU32(payload, tiffStart + 4, littleEndian)
        if (ifd0Rel < 8L || tiffStart + ifd0Rel + 2L > payload.size) return null

        val ifd0Pos = (tiffStart + ifd0Rel).toInt()
        val entryCount = readTiffU16(payload, ifd0Pos, littleEndian)
        for (i in 0 until entryCount) {
            val entryPos = ifd0Pos + 2 + i * 12
            if (entryPos + 12 > payload.size) return null
            val tag = readTiffU16(payload, entryPos, littleEndian)
            if (tag == EXIF_TAG_ORIENTATION) {
                val type = readTiffU16(payload, entryPos + 2, littleEndian)
                val count = readTiffU32(payload, entryPos + 4, littleEndian)
                if (type == TIFF_TYPE_SHORT && count == 1L) {
                    val value = readTiffU16(payload, entryPos + 8, littleEndian)
                    return value.takeIf { it in 1..8 }
                }
            }
        }
        return null
    }

    internal fun stripPng(input: InputStream, output: OutputStream): Boolean {
        val sig = readExact(input, 8) ?: return false
        if (!sig.contentEquals(PNG_SIGNATURE)) return false
        output.write(sig)

        var sawIhdr = false
        var sawIdat = false
        var sawIend = false
        val lenBytes = ByteArray(4)
        val typeBytes = ByteArray(4)
        val crcBytes = ByteArray(4)
        val copyBuf = ByteArray(BUFFER_SIZE)

        while (true) {
            val lenRead = readUpTo(input, lenBytes, 4)
            if (lenRead == 0) break
            if (lenRead != 4) return false

            val length = bytesToU32BE(lenBytes)
            if (length < 0L || length > MAX_PNG_CHUNK_BYTES) return false

            if (readUpTo(input, typeBytes, 4) != 4) return false
            if (!isAsciiLetters(typeBytes)) return false

            val type = String(typeBytes, Charsets.US_ASCII)
            if (!sawIhdr && type != "IHDR") return false
            if (type == "IHDR") {
                if (sawIhdr || length != 13L) return false
                sawIhdr = true
            }
            if (type == "IDAT") sawIdat = true

            val keep = type in KEPT_PNG_CHUNKS
            val isCritical = (typeBytes[0].toInt() and 0x20) == 0
            if (!keep && isCritical) return false

            val crc = CRC32()
            crc.update(typeBytes)

            if (keep) {
                output.write(lenBytes)
                output.write(typeBytes)
            }

            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(remaining, copyBuf.size.toLong()).toInt()
                val n = input.read(copyBuf, 0, toRead)
                if (n <= 0) return false
                crc.update(copyBuf, 0, n)
                if (keep) output.write(copyBuf, 0, n)
                remaining -= n
            }

            if (readUpTo(input, crcBytes, 4) != 4) return false
            val expectedCrc = bytesToU32BE(crcBytes)
            if (crc.value != expectedCrc) return false

            if (keep) output.write(crcBytes)

            if (type == "IEND") {
                if (length != 0L) return false
                sawIend = true
                break
            }
        }

        return sawIhdr && sawIdat && sawIend
    }

    private fun readU16BE(input: InputStream): Int {
        val hi = input.read()
        val lo = input.read()
        if (hi < 0 || lo < 0) return -1
        return (hi shl 8) or lo
    }

    private fun writeU16BE(output: OutputStream, value: Int) {
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
    }

    private fun readExact(input: InputStream, size: Int): ByteArray? {
        if (size == 0) return ByteArray(0)
        val out = ByteArray(size)
        return if (readUpTo(input, out, size) == size) out else null
    }

    private fun readUpTo(input: InputStream, dest: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val n = input.read(dest, total, count - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun readTiffU16(bytes: ByteArray, offset: Int, littleEndian: Boolean): Int {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return if (littleEndian) b0 or (b1 shl 8) else (b0 shl 8) or b1
    }

    private fun readTiffU32(bytes: ByteArray, offset: Int, littleEndian: Boolean): Long {
        val b0 = (bytes[offset].toInt() and 0xFF).toLong()
        val b1 = (bytes[offset + 1].toInt() and 0xFF).toLong()
        val b2 = (bytes[offset + 2].toInt() and 0xFF).toLong()
        val b3 = (bytes[offset + 3].toInt() and 0xFF).toLong()
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }

    private fun bytesToU32BE(bytes: ByteArray): Long =
        ((bytes[0].toInt() and 0xFF).toLong() shl 24) or
            ((bytes[1].toInt() and 0xFF).toLong() shl 16) or
            ((bytes[2].toInt() and 0xFF).toLong() shl 8) or
            (bytes[3].toInt() and 0xFF).toLong()

    private fun isAsciiLetters(bytes: ByteArray): Boolean =
        bytes.all { b ->
            val c = b.toInt() and 0xFF
            c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code
        }
}
