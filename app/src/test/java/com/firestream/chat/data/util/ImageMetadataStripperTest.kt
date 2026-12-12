package com.firestream.chat.data.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

class ImageMetadataStripperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ── JPEG helpers ────────────────────────────────────────────────────────

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(marker)
        val len = payload.size + 2
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    /**
     * Builds an EXIF APP1 payload carrying Make ("SecretCam"), GPS IFD marker
     * ("GPS_SECRET_COORD"), and [orientation], in either little-endian ("II") or
     * big-endian ("MM") byte order.
     */
    private fun buildExifApp1Payload(orientation: Int, littleEndian: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            if (littleEndian) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            } else {
                out.write((v ushr 8) and 0xFF)
                out.write(v and 0xFF)
            }
        }
        fun writeU32(v: Long) {
            if (littleEndian) {
                out.write((v and 0xFF).toInt())
                out.write(((v ushr 8) and 0xFF).toInt())
                out.write(((v ushr 16) and 0xFF).toInt())
                out.write(((v ushr 24) and 0xFF).toInt())
            } else {
                out.write(((v ushr 24) and 0xFF).toInt())
                out.write(((v ushr 16) and 0xFF).toInt())
                out.write(((v ushr 8) and 0xFF).toInt())
                out.write((v and 0xFF).toInt())
            }
        }

        val makeBytes = "SecretCam\u0000GPS_SECRET_COORD\u0000".toByteArray(Charsets.US_ASCII)
        // "Exif\0\0"
        out.write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
        // TIFF header (8 bytes): endian + 0x002A + ifd0Offset(8)
        out.write(if (littleEndian) byteArrayOf(0x49, 0x49) else byteArrayOf(0x4D, 0x4D))
        writeU16(0x002A)
        writeU32(8L)

        // IFD0: 2 entries (Make 0x010F, Orientation 0x0112)
        // IFD0 size = 2 + 2*12 + 4 = 30 bytes -> value data starts at TIFF offset 8 + 30 = 38
        writeU16(2)
        // Entry 1: Tag 0x010F (Make), ASCII (2), count = makeBytes.size, offset = 38
        writeU16(0x010F)
        writeU16(2)
        writeU32(makeBytes.size.toLong())
        writeU32(38L)
        // Entry 2: Tag 0x0112 (Orientation), SHORT (3), count = 1, value = orientation
        writeU16(0x0112)
        writeU16(3)
        writeU32(1L)
        writeU16(orientation)
        writeU16(0)
        // Next IFD = 0
        writeU32(0L)
        // Make/GPS string data
        out.write(makeBytes)
        return out.toByteArray()
    }

    private fun parseJpegSegments(bytes: ByteArray): Pair<List<Pair<Int, ByteArray>>, ByteArray> {
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, bytes[1].toInt() and 0xFF)
        val segments = mutableListOf<Pair<Int, ByteArray>>()
        var pos = 2
        while (pos < bytes.size) {
            assertEquals(0xFF, bytes[pos].toInt() and 0xFF)
            pos++
            while (bytes[pos] == 0xFF.toByte()) pos++
            val marker = bytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD9) {
                return segments to ByteArray(0)
            }
            val len = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            pos += 2
            val payload = bytes.copyOfRange(pos, pos + len - 2)
            pos += len - 2
            segments += marker to payload
            if (marker == 0xDA) {
                // Remainder up to trailing FF D9 is the entropy scan
                val eoiPos = bytes.size - 2
                assertEquals(0xFF, bytes[eoiPos].toInt() and 0xFF)
                assertEquals(0xD9, bytes[eoiPos + 1].toInt() and 0xFF)
                return segments to bytes.copyOfRange(pos, eoiPos)
            }
        }
        error("No EOI found")
    }

    // ── PNG helpers ─────────────────────────────────────────────────────────

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value
        val out = ByteArrayOutputStream()
        fun writeU32(v: Long) {
            out.write(((v ushr 24) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write((v and 0xFF).toInt())
        }
        writeU32(data.size.toLong())
        out.write(typeBytes)
        out.write(data)
        writeU32(crc)
        return out.toByteArray()
    }

    private fun parsePngChunkTypes(bytes: ByteArray): List<String> {
        val types = mutableListOf<String>()
        var pos = 8
        while (pos < bytes.size) {
            val len = (((bytes[pos].toInt() and 0xFF) shl 24) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF))
            val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
            types += type
            pos += 12 + len
        }
        return types
    }

    // ── JPEG tests ──────────────────────────────────────────────────────────

    @Test
    fun `stripJpeg drops EXIF GPS Make Model XMP IPTC COM, keeps ICC and Orientation 90, and keeps SOS byte-identical`() {
        val app0 = "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val exifApp1 = buildExifApp1Payload(orientation = 6, littleEndian = true)
        val xmpApp1 = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>CAMERA_SERIAL_999</x:xmpmeta>".toByteArray(Charsets.US_ASCII)
        val iccApp2 = "ICC_PROFILE\u0000\u0001\u0001TEST_ICC_DATA".toByteArray(Charsets.US_ASCII)
        val iptcApp13 = "Photoshop 3.0\u0000IPTC_AUTHOR".toByteArray(Charsets.US_ASCII)
        val comment = "Taken at home GPS 52.52,13.40".toByteArray(Charsets.US_ASCII)
        val dqt = ByteArray(65) { it.toByte() }
        val sof0 = byteArrayOf(8, 0, 10, 0, 20, 1, 1, 0x11, 0)
        val sosHeader = byteArrayOf(1, 1, 0, 0, 63, 0)
        // Entropy scan with byte stuffing (FF 00) and RST0 (FF D0)
        val entropyScan = byteArrayOf(0x12, 0x34, 0xFF.toByte(), 0x00, 0x56, 0xFF.toByte(), 0xD0.toByte(), 0x78, 0x9A.toByte())

        val input = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8)
            write(segment(0xE0, app0))
            write(segment(0xE1, exifApp1))
            write(segment(0xE1, xmpApp1))
            write(segment(0xE2, iccApp2))
            write(segment(0xED, iptcApp13))
            write(segment(0xFE, comment))
            write(segment(0xDB, dqt))
            write(segment(0xC0, sof0))
            write(segment(0xDA, sosHeader))
            write(entropyScan)
            write(0xFF); write(0xD9)
        }.toByteArray()

        val outFile = File(tempFolder.root, "stripped.jpg")
        val result = ImageMetadataStripper.strip(ByteArrayInputStream(input), outFile)

        assertTrue(result is StrippedResult.Lossless)
        assertEquals("image/jpeg", (result as StrippedResult.Lossless).mimeType)

        val outBytes = outFile.readBytes()
        val outAscii = String(outBytes, Charsets.ISO_8859_1)
        assertFalse("Make must be gone", outAscii.contains("SecretCam"))
        assertFalse("GPS must be gone", outAscii.contains("GPS_SECRET_COORD"))
        assertFalse("XMP must be gone", outAscii.contains("CAMERA_SERIAL_999"))
        assertFalse("IPTC must be gone", outAscii.contains("IPTC_AUTHOR"))
        assertFalse("COM must be gone", outAscii.contains("Taken at home"))
        assertTrue("ICC profile must be preserved", outAscii.contains("TEST_ICC_DATA"))

        val (segments, outScan) = parseJpegSegments(outBytes)
        assertArrayEquals("Entropy scan must be byte-for-byte identical", entropyScan, outScan)

        val app1Segments = segments.filter { it.first == 0xE1 }
        assertEquals("Only minimal 1-tag Orientation APP1 should remain", 1, app1Segments.size)
        assertEquals(6, ImageMetadataStripper.parseExifOrientation(app1Segments.single().second))
        assertTrue("APP0 preserved", segments.any { it.first == 0xE0 && it.second.contentEquals(app0) })
        assertTrue("APP2 preserved", segments.any { it.first == 0xE2 && it.second.contentEquals(iccApp2) })
        assertTrue("DQT preserved", segments.any { it.first == 0xDB && it.second.contentEquals(dqt) })
        assertTrue("SOF0 preserved", segments.any { it.first == 0xC0 && it.second.contentEquals(sof0) })
        assertFalse("APP13 dropped", segments.any { it.first == 0xED })
        assertFalse("COM dropped", segments.any { it.first == 0xFE })
    }

    @Test
    fun `stripJpeg omits APP1 completely when Orientation is normal and handles big-endian EXIF`() {
        val exifNormal = buildExifApp1Payload(orientation = 1, littleEndian = false)
        val exifRotated = buildExifApp1Payload(orientation = 8, littleEndian = false)
        val sof0 = byteArrayOf(8, 0, 10, 0, 20, 1, 1, 0x11, 0)
        val sosHeader = byteArrayOf(1, 1, 0, 0, 63, 0)
        val scan = byteArrayOf(0x01, 0x02, 0x03)

        fun buildJpeg(app1: ByteArray): ByteArray = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8)
            write(segment(0xE1, app1))
            write(segment(0xC0, sof0))
            write(segment(0xDA, sosHeader))
            write(scan)
            write(0xFF); write(0xD9)
        }.toByteArray()

        val outNormal = File(tempFolder.root, "normal.jpg")
        assertTrue(ImageMetadataStripper.strip(ByteArrayInputStream(buildJpeg(exifNormal)), outNormal) is StrippedResult.Lossless)
        val (segsNormal, _) = parseJpegSegments(outNormal.readBytes())
        assertTrue("Normal orientation emits zero APP1", segsNormal.none { it.first == 0xE1 })

        val outRotated = File(tempFolder.root, "rotated.jpg")
        assertTrue(ImageMetadataStripper.strip(ByteArrayInputStream(buildJpeg(exifRotated)), outRotated) is StrippedResult.Lossless)
        val (segsRotated, _) = parseJpegSegments(outRotated.readBytes())
        val app1 = segsRotated.single { it.first == 0xE1 }.second
        assertEquals(8, ImageMetadataStripper.parseExifOrientation(app1))
    }

    @Test
    fun `stripJpeg drops APP12 APP4 APP11 non-ICC APP2 non-JFIF APP0 and non-Adobe APP14 while keeping JFIF APP0 ICC APP2 and Adobe APP14`() {
        val jfifApp0 = "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.US_ASCII)
        val jfxxApp0 = "JFXX\u0000\u0010SECRET_JFXX_THUMB".toByteArray(Charsets.US_ASCII)
        val iccApp2 = "ICC_PROFILE\u0000\u0001\u0001KEEP_THIS_ICC".toByteArray(Charsets.US_ASCII)
        val mpfApp2 = "MPF\u0000SECRET_MPF_DATA".toByteArray(Charsets.US_ASCII)
        val app4 = "SCALADO_SECRET_APP4".toByteArray(Charsets.US_ASCII)
        val app11 = "JP\u0000\u0001SECRET_JUMBF_APP11".toByteArray(Charsets.US_ASCII)
        val app12 = "Ducky\u0000SECRET_APP12".toByteArray(Charsets.US_ASCII)
        val adobeApp14 = "Adobe\u0000\u0064\u0000\u0000\u0000\u0000\u0001".toByteArray(Charsets.US_ASCII)
        val nonAdobeApp14 = "Vendor14\u0000SECRET_NON_ADOBE_APP14".toByteArray(Charsets.US_ASCII)
        val dqt = ByteArray(65) { it.toByte() }
        val sof0 = byteArrayOf(8, 0, 10, 0, 20, 1, 1, 0x11, 0)
        val sosHeader = byteArrayOf(1, 1, 0, 0, 63, 0)
        val entropyScan = byteArrayOf(0x12, 0x34, 0x56, 0x78)

        val input = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8)
            write(segment(0xE0, jfifApp0))
            write(segment(0xE0, jfxxApp0))
            write(segment(0xE2, iccApp2))
            write(segment(0xE2, mpfApp2))
            write(segment(0xE4, app4))
            write(segment(0xEB, app11))
            write(segment(0xEC, app12))
            write(segment(0xEE, adobeApp14))
            write(segment(0xEE, nonAdobeApp14))
            write(segment(0xDB, dqt))
            write(segment(0xC0, sof0))
            write(segment(0xDA, sosHeader))
            write(entropyScan)
            write(0xFF); write(0xD9)
        }.toByteArray()

        val outFile = File(tempFolder.root, "filtered_appn.jpg")
        val result = ImageMetadataStripper.strip(ByteArrayInputStream(input), outFile)

        assertTrue(result is StrippedResult.Lossless)
        assertEquals("image/jpeg", (result as StrippedResult.Lossless).mimeType)

        val outBytes = outFile.readBytes()
        val outAscii = String(outBytes, Charsets.ISO_8859_1)
        assertFalse("JFXX APP0 must be dropped", outAscii.contains("SECRET_JFXX_THUMB"))
        assertFalse("MPF APP2 must be dropped", outAscii.contains("SECRET_MPF_DATA"))
        assertFalse("APP4 must be dropped", outAscii.contains("SECRET_APP4"))
        assertFalse("APP11 must be dropped", outAscii.contains("SECRET_JUMBF_APP11"))
        assertFalse("APP12 must be dropped", outAscii.contains("SECRET_APP12"))
        assertFalse("Non-Adobe APP14 must be dropped", outAscii.contains("SECRET_NON_ADOBE_APP14"))

        val (segments, outScan) = parseJpegSegments(outBytes)
        assertArrayEquals("Entropy scan must be byte-for-byte identical", entropyScan, outScan)

        val app0Segments = segments.filter { it.first == 0xE0 }
        assertEquals(1, app0Segments.size)
        assertArrayEquals(jfifApp0, app0Segments.single().second)

        val app2Segments = segments.filter { it.first == 0xE2 }
        assertEquals(1, app2Segments.size)
        assertArrayEquals(iccApp2, app2Segments.single().second)

        val app14Segments = segments.filter { it.first == 0xEE }
        assertEquals(1, app14Segments.size)
        assertArrayEquals(adobeApp14, app14Segments.single().second)

        assertTrue("APP4 must not remain", segments.none { it.first == 0xE4 })
        assertTrue("APP11 must not remain", segments.none { it.first == 0xEB })
        assertTrue("APP12 must not remain", segments.none { it.first == 0xEC })
    }

    // ── PNG tests ───────────────────────────────────────────────────────────

    @Test
    fun `stripPng removes eXIf tEXt zTXt iTXt tIME and keeps IHDR color chunks IDAT IEND intact`() {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdrData = ByteArray(13).apply { this[3] = 10; this[7] = 10; this[8] = 8; this[9] = 2 }
        val idatData = byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01)

        val input = ByteArrayOutputStream().apply {
            write(sig)
            write(pngChunk("IHDR", ihdrData))
            write(pngChunk("sRGB", byteArrayOf(0)))
            write(pngChunk("iCCP", "sRGB\u0000\u0000ICC".toByteArray()))
            write(pngChunk("pHYs", ByteArray(9)))
            write(pngChunk("eXIf", "MM_SECRET_EXIF_GPS".toByteArray()))
            write(pngChunk("tEXt", "Author\u0000Alice".toByteArray()))
            write(pngChunk("zTXt", "Comment\u0000\u0000zipped".toByteArray()))
            write(pngChunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000XMP".toByteArray()))
            write(pngChunk("tIME", ByteArray(7)))
            write(pngChunk("IDAT", idatData))
            write(pngChunk("IEND", ByteArray(0)))
        }.toByteArray()

        val outFile = File(tempFolder.root, "stripped.png")
        val result = ImageMetadataStripper.strip(ByteArrayInputStream(input), outFile)

        assertTrue(result is StrippedResult.Lossless)
        assertEquals("image/png", (result as StrippedResult.Lossless).mimeType)

        val outBytes = outFile.readBytes()
        val types = parsePngChunkTypes(outBytes)
        assertEquals(listOf("IHDR", "sRGB", "iCCP", "pHYs", "IDAT", "IEND"), types)

        val outAscii = String(outBytes, Charsets.ISO_8859_1)
        assertFalse(outAscii.contains("SECRET_EXIF_GPS"))
        assertFalse(outAscii.contains("Alice"))
        assertFalse(outAscii.contains("XMP"))
    }

    // ── Unsupported / malformed tests ───────────────────────────────────────

    @Test
    fun `unsupported container or malformed stream returns Unsupported and removes output file`() {
        val webp = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)
        val outWebp = File(tempFolder.root, "out.webp")
        assertEquals(StrippedResult.Unsupported, ImageMetadataStripper.strip(ByteArrayInputStream(webp), outWebp))
        assertFalse(outWebp.exists())

        // Truncated JPEG (missing EOI)
        val truncatedJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0x00, 0x03, 0x01, 0x11, 0x22)
        val outTrunc = File(tempFolder.root, "trunc.jpg")
        assertEquals(StrippedResult.Unsupported, ImageMetadataStripper.strip(ByteArrayInputStream(truncatedJpeg), outTrunc))
        assertFalse(outTrunc.exists())

        // PNG with corrupt CRC
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val badPng = ByteArrayOutputStream().apply {
            write(sig)
            val ihdr = pngChunk("IHDR", ByteArray(13))
            ihdr[ihdr.size - 1] = (ihdr[ihdr.size - 1].toInt() xor 0xFF).toByte()
            write(ihdr)
            write(pngChunk("IDAT", byteArrayOf(1, 2)))
            write(pngChunk("IEND", ByteArray(0)))
        }.toByteArray()
        val outBadPng = File(tempFolder.root, "bad.png")
        assertEquals(StrippedResult.Unsupported, ImageMetadataStripper.strip(ByteArrayInputStream(badPng), outBadPng))
        assertFalse(outBadPng.exists())

        assertNull(ImageMetadataStripper.parseExifOrientation(byteArrayOf(1, 2, 3)))
    }
}
