package com.a7c.watermark

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class LivePhotoTest {

    private fun app1(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xE1)
        val len = payload.size + 2
        out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun exifFake(): ByteArray = app1("Exif\u0000\u0000II*\u0000\u0008\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII))

    private fun dqtFake(): ByteArray = byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43, 0x00, 0x01, 0x02)

    private fun bodyFake(): ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0xFF.toByte(), 0xD9.toByte())

    private fun mp4Fake(size: Int): ByteArray {
        val b = ByteArray(size) { (it and 0x7F).toByte() }
        b[4] = 'f'.code.toByte(); b[5] = 't'.code.toByte(); b[6] = 'y'.code.toByte(); b[7] = 'p'.code.toByte()
        return b
    }

    @Test
    fun xmpSegmentRoundTrips() {
        val seg = LivePhoto.buildXmpSegment(1234567L)
        assertEquals(0xFF, seg[0].toInt() and 0xFF)
        assertEquals(0xE1, seg[1].toInt() and 0xFF)
        val len = ((seg[2].toInt() and 0xFF) shl 8) or (seg[3].toInt() and 0xFF)
        assertEquals(seg.size - 2, len)
        assertEquals(1234567L, LivePhoto.parseMp4Size(seg))
        val xml = String(seg, Charsets.ISO_8859_1)
        assertTrue(xml.contains("GCamera:MicroVideo=\"1\""))
        assertTrue(xml.contains("http://ns.adobe.com/xap/1.0/\u0000"))
    }

    @Test
    fun parseHeadReadsOffsetAndKeepsExifOnly() {
        val xmp = LivePhoto.buildXmpSegment(600L)
        val exif = exifFake()
        val dqt = dqtFake()
        val body = bodyFake()
        val mp4 = mp4Fake(600)
        val lv = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8)
            write(xmp); write(exif)
            write(dqt); write(body); write(mp4)
        }.toByteArray()
        val head = lv.copyOfRange(0, minOf(4096, lv.size))
        val layout = LivePhoto.parseHead(head, lv.size.toLong())
        assertNotNull(layout)
        layout!!
        assertEquals(600L, layout.mp4Size)
        assertEquals((lv.size - 600).toLong(), layout.jpegLen)
        assertEquals(2 + xmp.size + exif.size, layout.bodyStart)
        assertArrayEquals(exif, layout.keptLeadingSegments)
    }

    @Test
    fun parseHeadRejectsNonLive() {
        val plain = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8); write(exifFake()); write(dqtFake()); write(bodyFake())
        }.toByteArray()
        assertNull(LivePhoto.parseHead(plain, plain.size.toLong()))
        assertNull(LivePhoto.parseHead(byteArrayOf(1, 2, 3), 3))
    }

    @Test
    fun rebuildWithNewMp4UpdatesOffset() {
        val xmpOld = LivePhoto.buildXmpSegment(6_000_000L)
        val exif = exifFake()
        val body = bodyFake()
        val oldMp4 = mp4Fake(6_000_000)
        val lv = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8); write(xmpOld); write(exif); write(dqtFake()); write(body); write(oldMp4)
        }.toByteArray()
        val layout = LivePhoto.parseHead(lv, lv.size.toLong())!!
        val newMp4 = mp4Fake(2_400_000)

        // same order as exportLiveEntry(): SOI + new XMP + kept segments + body + new MP4
        val rebuilt = ByteArrayOutputStream().apply {
            write(0xFF); write(0xD8)
            write(LivePhoto.buildXmpSegment(newMp4.size.toLong()))
            write(layout.keptLeadingSegments)
            write(dqtFake())
            write(body)
            write(newMp4)
        }.toByteArray()

        val layout2 = LivePhoto.parseHead(rebuilt, rebuilt.size.toLong())
        assertNotNull(layout2)
        assertEquals(newMp4.size.toLong(), layout2!!.mp4Size)
        assertEquals(2 + LivePhoto.buildXmpSegment(newMp4.size.toLong()).size + exif.size, layout2.bodyStart)
        // the JPEG body (DQT onward) must be byte-identical to the source
        assertArrayEquals(
            lv.copyOfRange(layout.bodyStart, layout.jpegLen.toInt()),
            rebuilt.copyOfRange(layout2.bodyStart, layout2.jpegLen.toInt())
        )
        // and the MP4 tail is exactly the new clip
        assertArrayEquals(newMp4, rebuilt.copyOfRange(rebuilt.size - newMp4.size, rebuilt.size))
    }

    @Test
    fun copyRangeStreamsExactSlice() {
        val src = ByteArray(100_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val n = LivePhoto.copyRange(src.inputStream(), 12_345L, 20_000L, out)
        assertEquals(20_000L, n)
        assertArrayEquals(src.copyOfRange(12_345, 32_345), out.toByteArray())
    }
}
