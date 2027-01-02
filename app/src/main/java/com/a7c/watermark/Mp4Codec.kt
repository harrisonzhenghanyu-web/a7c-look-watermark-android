package com.a7c.watermark

import java.io.File
import java.io.RandomAccessFile

/**
 * Tiny MP4 box walker used to tell what video codec a LivePhoto MP4 really carries, so the
 * exporter can skip the HEVC re-encode when the camera already wrote HEVC (in-camera HEVC
 * recording) and only remux/compress the container instead.
 */
object Mp4Codec {
    const val HEVC = "HEVC"
    const val AVC = "H.264"

    /** Video sample-entry fourcc (hvc1 / hev1 / avc1 / avc3 ...), or null when no video trak. */
    fun videoFourcc(src: File): String? {
        val raf = try {
            RandomAccessFile(src, "r")
        } catch (_: Exception) {
            return null
        }
        try {
            val moov = readMoov(raf) ?: return null
            var res: String? = null
            forEachChild(moov, 0, moov.size) { type, ps, pe ->
                if (res == null && type == "trak") res = parseTrak(moov, ps, pe)
            }
            return res
        } catch (_: Exception) {
            return null
        } finally {
            try {
                raf.close()
            } catch (_: Exception) {
            }
        }
    }

    /** "HEVC" for hvc1/hev1, "H.264" for avc1/avc3, the raw fourcc otherwise; null if unknown. */
    fun videoCodec(src: File): String? = codecOf(videoFourcc(src))

    fun codecOf(fourcc: String?): String? = when (fourcc) {
        null -> null
        "hvc1", "hev1" -> HEVC
        "avc1", "avc2", "avc3", "avc4" -> AVC
        else -> fourcc.trim().uppercase()
    }

    fun isHevcFourcc(fourcc: String?): Boolean = fourcc == "hvc1" || fourcc == "hev1"

    private fun parseTrak(d: ByteArray, start: Int, end: Int): String? {
        val mdia = findChild(d, start, end, "mdia") ?: return null
        val hdlr = findChild(d, mdia.first, mdia.second, "hdlr") ?: return null
        if (hdlr.second - hdlr.first < 12) return null
        val handler = String(d, hdlr.first + 8, 4, Charsets.ISO_8859_1)
        if (handler != "vide") return null
        val minf = findChild(d, mdia.first, mdia.second, "minf") ?: return null
        val stbl = findChild(d, minf.first, minf.second, "stbl") ?: return null
        val stsd = findChild(d, stbl.first, stbl.second, "stsd") ?: return null
        // stsd payload: version/flags(4) + entry_count(4) + first SampleEntry: size(4) + fourcc(4)
        val pos = stsd.first + 8
        if (pos + 8 > stsd.second) return null
        return String(d, pos + 4, 4, Charsets.ISO_8859_1)
    }

    private fun readMoov(raf: RandomAccessFile): ByteArray? {
        val fileLen = raf.length()
        var off = 0L
        val hdr = ByteArray(16)
        while (off + 8 <= fileLen) {
            raf.seek(off)
            if (raf.read(hdr, 0, 8) < 8) return null
            var size = u32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var hlen = 8L
            if (size == 1L) {
                if (raf.read(hdr, 8, 8) < 8) return null
                size = u64(hdr, 8)
                hlen = 16L
            } else if (size == 0L) {
                size = fileLen - off
            }
            if (size < hlen) return null
            if (type == "moov") {
                val plen = size - hlen
                if (plen <= 0 || plen > 16L * 1024 * 1024) return null
                val buf = ByteArray(plen.toInt())
                raf.seek(off + hlen)
                var got = 0
                while (got < buf.size) {
                    val r = raf.read(buf, got, buf.size - got)
                    if (r < 0) return null
                    got += r
                }
                return buf
            }
            off += size
        }
        return null
    }

    private fun forEachChild(d: ByteArray, start: Int, end: Int, cb: (String, Int, Int) -> Unit) {
        var off = start
        while (off + 8 <= end) {
            var size = u32(d, off)
            val type = String(d, off + 4, 4, Charsets.ISO_8859_1)
            var hlen = 8L
            if (size == 1L) {
                if (off + 16 > end) break
                size = u64(d, off + 8)
                hlen = 16L
            } else if (size == 0L) {
                size = (end - off).toLong()
            }
            if (size < hlen || off + size > end) break
            cb(type, off + hlen.toInt(), (off + size).toInt())
            off += size.toInt()
        }
    }

    private fun findChild(d: ByteArray, start: Int, end: Int, type: String): Pair<Int, Int>? {
        var res: Pair<Int, Int>? = null
        forEachChild(d, start, end) { t, ps, pe ->
            if (res == null && t == type) res = ps to pe
        }
        return res
    }

    private fun u32(d: ByteArray, o: Int): Long =
        ((d[o].toLong() and 0xFF) shl 24) or
            ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or
            (d[o + 3].toLong() and 0xFF)

    private fun u64(d: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (d[o + i].toLong() and 0xFF)
        return v
    }
}
