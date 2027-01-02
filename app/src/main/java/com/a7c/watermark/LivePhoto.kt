package com.a7c.watermark

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Helpers for the in-camera LivePhoto containers written by LivePhoto.mod:
 *
 *     FFD8 | APP1 XMP (GCamera:MicroVideoOffset=<mp4 bytes>) | JPEG .. FFD9 | MP4
 *
 * MicroVideoOffset counts BACKWARD from EOF (it is the size of the appended MP4), so the
 * MP4 tail can be replaced with a transcoded clip while the cover JPEG stays byte-for-byte
 * identical; only the leading XMP segment has to be rewritten with the new MP4 size.
 */
object LivePhoto {
    private val OFFSET_RE = Regex("MicroVideoOffset=\"(\\d+)\"")
    private val LIVE_DIRS = setOf("LIVPHOTO", "LIVEPHOTO", "LIVEPHO")
    private val LIVE_NAME_RE = Regex("^LV\\d{5}\\.jpe?g$", RegexOption.IGNORE_CASE)
    private val XMP_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private const val MAX_OFFSET_SEARCH = 65536

    class Layout(
        val jpegLen: Long,
        val mp4Size: Long,
        /** APPn/COM segments kept from the original JPEG head (everything but the old XMP). */
        val keptLeadingSegments: ByteArray,
        /** Offset in the JPEG where the non-APP body (DQT/SOF/SOS/entropy data) begins. */
        val bodyStart: Int
    )

    fun isLiveDir(name: String?): Boolean =
        name != null && LIVE_DIRS.contains(name.trim().uppercase())

    /**
     * LivePhoto.mod names its containers LVxxxxx.JPG (8.3 safe). Newer mod builds write them into
     * the camera's standard /DCIM/100MSDCF folder (so the camera's Wi-Fi photo server lists them),
     * hence detection by file name in addition to the legacy LIVPHOTO folder name.
     */
    fun isLiveName(name: String?): Boolean = name != null && LIVE_NAME_RE.matches(name.trim())

    /** True when the first bytes of a JPEG carry the MotionPhoto / MicroVideo XMP markers. */
    fun headLooksLive(head: ByteArray): Boolean {
        val n = minOf(head.size, MAX_OFFSET_SEARCH)
        if (n < 16) return false
        val text = String(head, 0, n, Charsets.ISO_8859_1)
        return text.contains("GCamera:MicroVideo") ||
            text.contains("MicroVideoOffset=") ||
            text.contains("GCamera:MotionPhoto") ||
            text.contains("Container:Directory")
    }

    fun parseMp4Size(head: ByteArray): Long? {
        val n = minOf(head.size, MAX_OFFSET_SEARCH)
        if (n <= 0) return null
        val text = String(head, 0, n, Charsets.ISO_8859_1)
        val m = OFFSET_RE.find(text) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    /**
     * Parse the head of an LVxxxxx.JPG (first ~64 KiB is plenty: XMP + EXIF live there).
     * Returns null when the bytes are not a LivePhoto container.
     */
    fun parseHead(head: ByteArray, totalSize: Long): Layout? {
        if (head.size < 8 || totalSize <= 4) return null
        if ((head[0].toInt() and 0xFF) != 0xFF || (head[1].toInt() and 0xFF) != 0xD8) return null
        val mp4Size = parseMp4Size(head) ?: return null
        if (mp4Size <= 0 || mp4Size >= totalSize) return null
        val jpegLen = totalSize - mp4Size
        if (jpegLen < 4) return null

        val keep = ByteArrayOutputStream()
        var i = 2
        while (i + 4 <= head.size) {
            if ((head[i].toInt() and 0xFF) != 0xFF) return null
            val mk = head[i + 1].toInt() and 0xFF
            if (mk == 0xD8 || mk == 0xD9) break
            if (mk !in 0xE0..0xEF && mk != 0xFE) break // reached DQT / SOF / SOS ...
            val len = ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
            if (len < 2) return null
            val segEnd = i + 2 + len
            if (segEnd > head.size || segEnd > jpegLen) return null
            val payloadStart = i + 4
            val isXmp = mk == 0xE1 && segEnd - payloadStart >= XMP_PREFIX.size &&
                regionEquals(head, payloadStart, XMP_PREFIX)
            if (!isXmp) keep.write(head, i, segEnd - i)
            i = segEnd
        }
        if (i <= 2) return null
        return Layout(jpegLen, mp4Size, keep.toByteArray(), i)
    }

    /** Same XMP packet + APP1 framing as lp_mod.c lp_build_xmp_seg(). */
    fun buildXmpSegment(mp4Size: Long): ByteArray {
        val xml = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
            "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            "    <rdf:Description rdf:about=\"\"\n" +
            "      xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n" +
            "      GCamera:MicroVideoVersion=\"1\"\n" +
            "      GCamera:MicroVideo=\"1\"\n" +
            "      GCamera:MicroVideoOffset=\"$mp4Size\"\n" +
            "      GCamera:MicroVideoPresentationTimestampUs=\"0\">\n" +
            "    </rdf:Description>\n" +
            "  </rdf:RDF>\n" +
            "</x:xmpmeta>\n"
        val xmlBytes = xml.toByteArray(Charsets.US_ASCII)
        val payloadLen = XMP_PREFIX.size + xmlBytes.size
        val lenField = payloadLen + 2
        val out = ByteArray(4 + payloadLen)
        out[0] = 0xFF.toByte()
        out[1] = 0xE1.toByte()
        out[2] = (lenField ushr 8).toByte()
        out[3] = (lenField and 0xFF).toByte()
        System.arraycopy(XMP_PREFIX, 0, out, 4, XMP_PREFIX.size)
        System.arraycopy(xmlBytes, 0, out, 4 + XMP_PREFIX.size, xmlBytes.size)
        return out
    }

    /**
     * Stream copy: skip [skip] bytes of [input], then copy exactly [length] bytes to [out].
     * Returns the number of bytes copied. Never loads the whole stream into memory.
     */
    fun copyRange(input: InputStream, skip: Long, length: Long, out: OutputStream, bufSize: Int = 1 shl 16): Long {
        var skipped = 0L
        val discard = ByteArray(1 shl 16)
        while (skipped < skip) {
            val want = minOf(discard.size.toLong(), skip - skipped).toInt()
            val n = input.read(discard, 0, want)
            if (n < 0) throw EOFException("unexpected EOF after $skipped/${skip} bytes")
            skipped += n
        }
        var remaining = length
        var copied = 0L
        val buf = ByteArray(bufSize)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) throw EOFException("unexpected EOF after $copied/${length} bytes")
            if (n > 0) {
                out.write(buf, 0, n)
                remaining -= n
                copied += n
            }
        }
        return copied
    }

    private fun regionEquals(a: ByteArray, off: Int, b: ByteArray): Boolean {
        if (off < 0 || off + b.size > a.size) return false
        for (k in b.indices) if (a[off + k] != b[k]) return false
        return true
    }
}
