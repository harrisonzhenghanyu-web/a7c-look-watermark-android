package com.a7c.watermark

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/**
 * Re-encodes the camera's raw PCM audio track (Sony writes 16-bit big-endian 'twos' inside the
 * LP/MP4 tail) to AAC-LC so the transcoded MP4 keeps its sound.
 *
 * Android's MP4 extractor exposes the 'twos' track as audio/raw and flags 'pcm-big-endian'=1
 * (it does NOT byte-swap for us), so we swap every 16-bit pair to little-endian before feeding
 * the AAC encoder. The whole 10 s clip is a few hundred KB of AAC, so all encoded samples are
 * buffered in memory and later interleaved into the muxer by the video pass.
 */
object LiveAudioTranscoder {
    class Sample(val ptsUs: Long, val flags: Int, val data: ByteArray)

    class Encoded(val format: MediaFormat, val samples: List<Sample>)

    private const val TIMEOUT_US = 10_000L
    private const val MAX_WALL_MS = 30_000L
    private const val PCM_BIG_ENDIAN_KEY = "pcm-big-endian"
    private const val BITS_PER_SAMPLE_KEY = "bits-per-sample"

    /**
     * Returns null when the source has no raw PCM audio track (or anything unusable) — the caller
     * then muxes a video-only MP4, exactly like before audio support was added.
     */
    fun encodeToAac(src: File, bitRate: Int = 128_000): Encoded? {
        val ex = MediaExtractor()
        var encoder: MediaCodec? = null
        try {
            ex.setDataSource(src.absolutePath)
            var aTrack = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime == "audio/raw") {
                    aTrack = i
                    aFmt = f
                    break
                }
            }
            val fmt = aFmt ?: return null
            val sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48_000
            val channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2
            val bits = if (fmt.containsKey(BITS_PER_SAMPLE_KEY)) {
                fmt.getInteger(BITS_PER_SAMPLE_KEY)
            } else 16
            if (sampleRate <= 0 || channels <= 0 || bits != 16) return null
            val bigEndian = fmt.containsKey(PCM_BIG_ENDIAN_KEY) && fmt.getInteger(PCM_BIG_ENDIAN_KEY) != 0
            val bytesPerSec = sampleRate.toLong() * channels * 2L

            val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
            encFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            encFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            encFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = enc
            enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()

            ex.selectTrack(aTrack)

            val samples = ArrayList<Sample>()
            var outFormat: MediaFormat? = null
            val info = MediaCodec.BufferInfo()
            val raw = ByteArray(65536)
            var pending: ByteArray? = null
            var pendingOff = 0
            var pendingPts = 0L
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
                                val size = ex.readSampleData(ByteBuffer.wrap(raw), 0)
                                if (size < 0) {
                                    enc.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val pts = ex.sampleTime
                                    ex.advance()
                                    val chunk = raw.copyOf(size)
                                    if (bigEndian) swap16(chunk)
                                    pending = chunk
                                    pendingOff = 0
                                    pendingPts = if (pts >= 0) pts else 0L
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
                ex.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun swap16(buf: ByteArray) {
        var i = 0
        val n = buf.size and 1.inv()
        while (i < n) {
            val t = buf[i]
            buf[i] = buf[i + 1]
            buf[i + 1] = t
            i += 2
        }
    }
}
