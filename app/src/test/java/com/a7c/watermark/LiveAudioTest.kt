package com.a7c.watermark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

class LiveAudioTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun be32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        val payload = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(be32(8 + payload.size))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun audioSampleEntry(fourcc: String, channels: Int, bits: Int, rate: Int): ByteArray {
        val e = ByteArray(36)
        ByteBuffer.wrap(e).putInt(36).put(fourcc.toByteArray(Charsets.US_ASCII))
        // 6 reserved + 2 data_reference_index
        e[14] = 0; e[15] = 1
        // version/revision/vendor = 0 (bytes 16..23)
        ByteBuffer.wrap(e, 24, 2).putShort(channels.toShort())
        ByteBuffer.wrap(e, 26, 2).putShort(bits.toShort())
        ByteBuffer.wrap(e, 32, 4).putInt(rate shl 16)
        return e
    }

    /** Builds a minimal MP4 with one 'soun' trak: twos PCM (or [fourcc]), 2 chunks x 2 samples x 4 bytes. */
    private fun buildMp4(rate: Int = 48000, fourcc: String = "twos"): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(), be32(0), "mp42".toByteArray())
        val data = ByteArray(16) { (0x10 + it).toByte() }
        val mdat = box("mdat", data)
        val chunk1 = ftyp.size + 8L          // payload starts right after ftyp + mdat header
        val chunk2 = chunk1 + 8L

        val hdlrPayload = ByteArray(4 + 4 + 4 + 12)
        "soun".toByteArray().copyInto(hdlrPayload, 8)
        val hdlr = box("hdlr", hdlrPayload)

        val stsdPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(be32(1))
            write(audioSampleEntry(fourcc, 2, 16, rate))
        }.toByteArray()
        val stsd = box("stsd", stsdPayload)

        val stscPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(be32(1))
            write(be32(1))   // first_chunk
            write(be32(2))   // samples_per_chunk
            write(be32(1))   // sample_description_index
        }.toByteArray()
        val stsc = box("stsc", stscPayload)

        val stszPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(be32(4))   // fixed sample size
            write(be32(4))   // sample count
        }.toByteArray()
        val stsz = box("stsz", stszPayload)

        val stcoPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(be32(2))
            write(be32(chunk1.toInt()))
            write(be32(chunk2.toInt()))
        }.toByteArray()
        val stco = box("stco", stcoPayload)

        val stbl = box("stbl", stsd, stsc, stsz, stco)
        val minf = box("minf", stbl)
        val mdia = box("mdia", hdlr, minf)
        val trak = box("trak", mdia)
        val moov = box("moov", trak)

        val out = ByteArrayOutputStream()
        out.write(ftyp)
        out.write(mdat)
        out.write(moov)
        return out.toByteArray()
    }

    @Test
    fun parsesTwosPcmChunkTable() {
        val f = tmp.newFile("a.mp4")
        val bytes = buildMp4()
        f.writeBytes(bytes)
        val layout = LiveAudioTranscoder.pcmLayoutForTest(f)
        assertNotNull(layout)
        assertEquals("twos", layout!!.first)
        // chunk offsets: ftyp(20 bytes: 8+12) + mdat header(8) = 28, then +8
        val ftypLen = box("ftyp", "isom".toByteArray(), be32(0), "mp42".toByteArray()).size
        val expect1 = (ftypLen + 8).toLong()
        assertEquals(listOf(expect1 to 8L, expect1 + 8L to 8L), layout.second)
    }

    @Test
    fun noAudioTrackReturnsNull() {
        val f = tmp.newFile("b.mp4")
        f.writeBytes(box("ftyp", "isom".toByteArray(), be32(0)))
        assertNull(LiveAudioTranscoder.pcmLayoutForTest(f))
    }

    @Test
    fun nonPcmAudioEntryIsIgnored() {
        // An AAC sample entry ('mp4a') must never be fed to the PCM->AAC path as if it were raw PCM.
        val f = tmp.newFile("c.mp4")
        f.writeBytes(buildMp4(fourcc = "mp4a"))
        assertNull(LiveAudioTranscoder.pcmLayoutForTest(f))
    }

    private fun visualSampleEntry(fourcc: String): ByteArray {
        val e = ByteArray(86)
        ByteBuffer.wrap(e).putInt(86).put(fourcc.toByteArray(Charsets.US_ASCII))
        return e
    }

    /** Minimal MP4 with one 'vide' trak whose stsd sample entry uses [fourcc]. */
    private fun buildVideoMp4(fourcc: String): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(), be32(0), "mp42".toByteArray())
        val hdlrPayload = ByteArray(28)
        "vide".toByteArray().copyInto(hdlrPayload, 8)
        val hdlr = box("hdlr", hdlrPayload)
        val stsdPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(be32(1))
            write(visualSampleEntry(fourcc))
        }.toByteArray()
        val stsd = box("stsd", stsdPayload)
        val stbl = box("stbl", stsd)
        val mdia = box("mdia", hdlr, box("minf", stbl))
        val trak = box("trak", mdia)
        val moov = box("moov", trak)
        return ByteArrayOutputStream().apply {
            write(ftyp)
            write(moov)
        }.toByteArray()
    }

    @Test
    fun detectsHevcVideoFourcc() {
        val f = tmp.newFile("v1.mp4")
        f.writeBytes(buildVideoMp4("hvc1"))
        assertEquals("hvc1", Mp4Codec.videoFourcc(f))
        assertEquals("HEVC", Mp4Codec.videoCodec(f))
    }

    @Test
    fun detectsHev1AsHevcAndAvc1AsH264() {
        val f1 = tmp.newFile("v2.mp4")
        f1.writeBytes(buildVideoMp4("hev1"))
        assertEquals("HEVC", Mp4Codec.videoCodec(f1))
        val f2 = tmp.newFile("v3.mp4")
        f2.writeBytes(buildVideoMp4("avc1"))
        assertEquals("H.264", Mp4Codec.videoCodec(f2))
    }

    @Test
    fun audioOnlyMp4HasNoVideoCodec() {
        val f = tmp.newFile("v4.mp4")
        f.writeBytes(buildMp4())
        assertNull(Mp4Codec.videoCodec(f))
    }
}
