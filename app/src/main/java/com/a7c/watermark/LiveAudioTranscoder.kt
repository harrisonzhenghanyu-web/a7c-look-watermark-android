package com.a7c.watermark

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Re-encodes the camera's raw PCM audio track to AAC-LC so the transcoded MP4 keeps its sound.
 *
 * Sony writes the audio track as 16-bit BIG-endian PCM ('twos' sample entry). Whether Android's
 * MediaExtractor hands the bytes back as stored or already byte-swapped depends on the extractor
 * implementation, so we do not use it: the audio chunks are read straight from the MP4's sample
 * table (stbl) exactly as they sit in mdat, byte-swapped to little-endian here when the sample
 * entry is 'twos', and then fed to the AAC encoder. The whole 10 s clip is a few hundred KB of
 * AAC, so all encoded samples are buffered in memory and later interleaved into the muxer by the
 * video pass in LivePhotoTranscoder.
 */
object LiveAudioTranscoder {
    class Sample(val ptsUs: Long, val flags: Int, val data: ByteArray)

    class Encoded(val format: MediaFormat, val samples: List<Sample>)

    private const val TIMEOUT_US = 10_000L
    private const val MAX_WALL_MS = 30_000L
    private const val MAX_SAMPLES = 8_000_000

    /** Sample-entry fourccs that really are uncompressed PCM; anything else (mp4a, ...) is skipped. */
    private val PCM_FOURCCS = setOf("twos", "sowt", "raw ", "lpcm", "in24", "in32", "fl32", "fl64")

    private class Chunk(val offset: Long, val size: Long)

    private class PcmTrack(
        val fourcc: String,
        val channels: Int,
        val bitsPerSample: Int,
        val sampleRate: Int,
        val bigEndian: Boolean,
        val chunks: List<Chunk>
    )

    /**
     * Returns null when the source has no readable 16-bit PCM audio track (or anything unusable)
     * — the caller then muxes a video-only MP4, exactly like before audio support was added.
     */
    fun encodeToAac(src: File, bitRate: Int = 128_000): Encoded? {
        val raf = RandomAccessFile(src, "r")
        var encoder: MediaCodec? = null
        try {
            val track = parsePcmTrack(raf) ?: return null
            if (track.channels <= 0 || track.sampleRate <= 0 || track.bitsPerSample != 16) return null
            val bytesPerSec = track.sampleRate.toLong() * track.channels * 2L

            val encFmt = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, track.sampleRate, track.channels
            )
            encFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            encFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            encFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = enc
            enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            val samples = ArrayList<Sample>()
            var outFormat: MediaFormat? = null
            val info = MediaCodec.BufferInfo()
            val raw = ByteArray(32_768)
            val source = PcmSource(raf, track)
            var pending: ByteArray? = null
            var pendingOff = 0
            var pendingPts = 0L
            var bytesFed = 0L
            var inputDone = false
            var outputDone = false
            var lastPts = -1L
            val wall0 = SystemClock.elapsedRealtime()

            while (!outputDone) {
                if (SystemClock.elapsedRealtime() - wall0 > MAX_WALL_MS) {
                    return null
                }
                // 1) feed PCM (byte-swapped to LE when 'twos') into the AAC encoder
                if (!inputDone) {
                    val inIdx = enc.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val ib = enc.getInputBuffer(inIdx)
                        if (ib == null) {
                            enc.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            ib.clear()
                            if (pending == null) {
                                val n = source.read(raw, raw.size)
                                if (n <= 0) {
                                    enc.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    if (track.bigEndian) swap16(raw, n)
                                    val chunk = raw.copyOf(n)
                                    pending = chunk
                                    pendingOff = 0
                                    pendingPts = bytesFed * 1_000_000L / bytesPerSec
                                    bytesFed += n
                                }
                            }
                            val p = pending
                            if (p != null) {
                                val remaining = p.size - pendingOff
                                val room = minOf(remaining, ib.capacity())
                                ib.put(p, pendingOff, room)
                                val pts = pendingPts + pendingOff * 1_000_000L / bytesPerSec
                                enc.queueInputBuffer(inIdx, 0, room, pts, 0)
                                pendingOff += room
                                if (pendingOff >= p.size) {
                                    pending = null
                                    pendingOff = 0
                                }
                            }
                        }
                    }
                }
                // 2) drain encoded AAC samples
                val outIdx = enc.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFormat = enc.outputFormat
                } else if (outIdx >= 0) {
                    val flags = info.flags
                    val isConfig = (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && info.size > 0) {
                        val ob = enc.getOutputBuffer(outIdx)
                        if (ob != null) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            ob.get(data)
                            // keep pts strictly increasing (encoder priming can yield <= previous)
                            val pts = if (info.presentationTimeUs > lastPts) info.presentationTimeUs else lastPts + 1
                            lastPts = pts
                            samples += Sample(
                                ptsUs = pts,
                                flags = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
                                data = data
                            )
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                    if ((flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
            val outFmt = outFormat ?: return null
            if (samples.isEmpty()) return null
            return Encoded(outFmt, samples)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                encoder?.stop()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            try {
                raf.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Audio for the muxer: PCM ('twos' etc.) is re-encoded to AAC-LC; if the camera already wrote
     * an AAC track (in-camera HEVC clips may), its samples are copied through untouched so no
     * sound is lost. Returns null when there is no usable audio at all.
     */
    fun encodeAudio(src: File, bitRate: Int = 128_000): Encoded? {
        encodeToAac(src, bitRate)?.let { return it }
        return copyCompressedAudio(src)
    }

    /** Copy-through of an already compressed (AAC) audio track, used by the HEVC remux path. */
    private fun copyCompressedAudio(src: File): Encoded? {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(src.absolutePath)
            val idx = (0 until ex.trackCount).firstOrNull { i ->
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
                m == MediaFormat.MIMETYPE_AUDIO_AAC || m == "audio/mp4a-latm"
            } ?: return null
            val fmt = ex.getTrackFormat(idx)
            val capHint = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
            val cap = capHint.coerceIn(64 * 1024, 8 * 1024 * 1024)
            val buf = ByteBuffer.allocateDirect(cap)
            ex.selectTrack(idx)
            val samples = ArrayList<Sample>()
            var lastPts = -1L
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n <= 0) break
                buf.position(0)
                buf.limit(n)
                val data = ByteArray(n)
                buf.get(data)
                val pts = ex.sampleTime.coerceAtLeast(0L).let { if (it > lastPts) it else lastPts + 1 }
                lastPts = pts
                val flags = if ((ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                samples += Sample(pts, flags, data)
                ex.advance()
            }
            if (samples.isEmpty()) return null
            return Encoded(fmt, samples)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                ex.release()
            } catch (_: Exception) {
            }
        }
    }

    /** Visible for unit tests: sample-entry fourcc + ordered PCM chunks (offset, size). */
    internal fun pcmLayoutForTest(src: File): Pair<String, List<Pair<Long, Long>>>? {
        val raf = RandomAccessFile(src, "r")
        return try {
            val t = parsePcmTrack(raf) ?: return null
            t.fourcc to t.chunks.map { it.offset to it.size }
        } finally {
            try {
                raf.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun swap16(buf: ByteArray, len: Int) {
        var i = 0
        val n = len and 1.inv()
        while (i < n) {
            val t = buf[i]
            buf[i] = buf[i + 1]
            buf[i + 1] = t
            i += 2
        }
    }

    /** Sequential PCM byte reader over the MP4 chunk table (in stream order). */
    private class PcmSource(private val raf: RandomAccessFile, private val track: PcmTrack) {
        private var chunkIdx = 0
        private var chunkPos = 0L

        /** Fills [buf] with up to [max] bytes (an even count); returns -1 at EOF. */
        fun read(buf: ByteArray, max: Int): Int {
            val want = max and 1.inv()
            while (chunkIdx < track.chunks.size) {
                val c = track.chunks[chunkIdx]
                val remain = c.size - chunkPos
                if (remain <= 0) {
                    chunkIdx++
                    chunkPos = 0
                    continue
                }
                val n = minOf(want.toLong(), remain).toInt() and 1.inv()
                if (n <= 0) {
                    chunkIdx++
                    chunkPos = 0
                    continue
                }
                raf.seek(c.offset + chunkPos)
                var got = 0
                while (got < n) {
                    val r = raf.read(buf, got, n - got)
                    if (r < 0) break
                    got += r
                }
                val use = got and 1.inv()
                if (use <= 0) return -1
                chunkPos += use
                return use
            }
            return -1
        }
    }

    // ---------------------------------------------------------------- MP4 parsing

    private fun parsePcmTrack(raf: RandomAccessFile): PcmTrack? {
        val moov = readMoov(raf) ?: return null
        var res: PcmTrack? = null
        forEachChild(moov, 0, moov.size) { type, ps, pe ->
            if (res == null && type == "trak") {
                res = parseTrak(moov, ps, pe)
            }
        }
        return res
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

    private fun parseTrak(d: ByteArray, start: Int, end: Int): PcmTrack? {
        val mdia = findChild(d, start, end, "mdia") ?: return null
        val hdlr = findChild(d, mdia.first, mdia.second, "hdlr") ?: return null
        if (hdlr.second - hdlr.first < 12) return null
        val handler = String(d, hdlr.first + 8, 4, Charsets.ISO_8859_1)
        if (handler != "soun") return null
        val minf = findChild(d, mdia.first, mdia.second, "minf") ?: return null
        val stbl = findChild(d, minf.first, minf.second, "stbl") ?: return null
        val stsd = findChild(d, stbl.first, stbl.second, "stsd") ?: return null
        val stsc = findChild(d, stbl.first, stbl.second, "stsc") ?: return null
        val stsz = findChild(d, stbl.first, stbl.second, "stsz") ?: return null
        val stco = findChild(d, stbl.first, stbl.second, "stco")
        val co64 = findChild(d, stbl.first, stbl.second, "co64")

        // stsd -> first AudioSampleEntry
        val pos = stsd.first + 8
        if (pos + 36 > stsd.second) return null
        val fourcc = String(d, pos + 4, 4, Charsets.ISO_8859_1)
        if (fourcc !in PCM_FOURCCS) return null
        val channels = u16(d, pos + 24)
        val bits = u16(d, pos + 26)
        val sampleRate = (u32(d, pos + 32) ushr 16).toInt()
        if (channels <= 0 || sampleRate <= 0) return null

        // stsz
        if (stsz.second - stsz.first < 12) return null
        val fixedSize = u32(d, stsz.first + 4)
        val sampleCount = u32(d, stsz.first + 8)
        if (sampleCount <= 0 || sampleCount > MAX_SAMPLES) return null
        val sizes: IntArray? = if (fixedSize != 0L) null else {
            val avail = (stsz.second - stsz.first - 12) / 4
            val n = minOf(sampleCount, avail.toLong()).toInt()
            IntArray(n) { u32(d, stsz.first + 12 + it * 4).toInt() }
        }

        // stsc
        if (stsc.second - stsc.first < 8) return null
        val scCount = u32(d, stsc.first + 4).toInt()
        if (scCount <= 0 || scCount > 1_000_000) return null
        val scFirst = IntArray(scCount)
        val scSpc = IntArray(scCount)
        for (i in 0 until scCount) {
            val o = stsc.first + 8 + i * 12
            if (o + 12 > stsc.second) return null
            scFirst[i] = u32(d, o).toInt()
            scSpc[i] = u32(d, o + 4).toInt()
        }

        // chunk offsets
        val offsets: LongArray
        if (stco != null) {
            if (stco.second - stco.first < 8) return null
            val n = u32(d, stco.first + 4).toInt()
            if (n <= 0 || n > 4_000_000 || stco.first + 8 + n * 4 > stco.second) return null
            offsets = LongArray(n) { u32(d, stco.first + 8 + it * 4) }
        } else if (co64 != null) {
            if (co64.second - co64.first < 8) return null
            val n = u32(d, co64.first + 4).toInt()
            if (n <= 0 || n > 4_000_000 || co64.first + 8 + n * 8 > co64.second) return null
            offsets = LongArray(n) { u64(d, co64.first + 8 + it * 8) }
        } else return null

        // walk chunks in order
        val chunks = ArrayList<Chunk>(offsets.size)
        var sampleIdx = 0L
        var entryIdx = 0
        for (ci in offsets.indices) {
            val chunkNo = ci + 1
            while (entryIdx + 1 < scCount && scFirst[entryIdx + 1] <= chunkNo) entryIdx++
            val spc = if (scFirst[0] <= chunkNo) scSpc[entryIdx] else 0
            var csize = 0L
            if (spc > 0) {
                if (sizes == null) {
                    csize = spc.toLong() * fixedSize
                    sampleIdx += spc
                } else {
                    var k = 0
                    while (k < spc && sampleIdx < sizes.size) {
                        csize += sizes[sampleIdx.toInt()]
                        sampleIdx++
                        k++
                    }
                }
            }
            if (csize > 0) chunks.add(Chunk(offsets[ci], csize))
        }
        if (chunks.isEmpty()) return null
        return PcmTrack(
            fourcc = fourcc,
            channels = channels,
            bitsPerSample = bits,
            sampleRate = sampleRate,
            bigEndian = fourcc == "twos",
            chunks = chunks
        )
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

    private fun u16(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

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
