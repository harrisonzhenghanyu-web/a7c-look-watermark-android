package com.a7c.watermark

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File

/**
 * On-device MP4 transcoder for LivePhoto clips: decode the camera's H.264 track straight into a
 * hardware HEVC (or H.264 fallback) encoder input surface and mux the result to a new MP4.
 *
 * No ffmpeg needed. The camera's LPCM ('twos', 16-bit big-endian) audio track is re-encoded to
 * AAC-LC (see LiveAudioTranscoder) and interleaved into the same MP4, so the clip keeps its sound.
 */
object LivePhotoTranscoder {
    data class Outcome(
        val ok: Boolean,
        val codec: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val rotation: Int = 0,
        val inBytes: Long = 0,
        val outBytes: Long = 0,
        val message: String = "",
        val audio: Boolean = false
    )

    private const val TIMEOUT_US = 10_000L
    private const val MAX_WALL_MS = 180_000L

    /**
     * @param src MP4 file extracted from an LV container
     * @param dst output MP4 file (overwritten)
     * @param preferHevc try HEVC first (falls back to AVC when no HEVC encoder is usable)
     * @param onProgress optional 0..100 progress (called from the worker thread)
     */
    fun transcode(
        src: File,
        dst: File,
        preferHevc: Boolean = true,
        onProgress: ((Int) -> Unit)? = null
    ): Outcome {
        val inBytes = src.length()
        val probe = try {
            probe(src)
        } catch (e: Exception) {
            return Outcome(ok = false, inBytes = inBytes, message = "无法解析源视频: ${e.message}")
        }
        val bitrate = ((probe.width.toLong() * probe.height * 115 / 100) / 100_000L * 100_000L)
            .coerceIn(1_200_000L, 20_000_000L).toInt()

        val fpsCandidates = LinkedHashSet<Int>()
        fpsCandidates += probe.fps.coerceIn(1, 240)
        if (probe.fps > 60) fpsCandidates += 60
        if (probe.fps > 30) fpsCandidates += 30

        val mimes = if (preferHevc) {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        }
        // Encode the audio track once; it is identical for every codec/fps retry below.
        val audio = try {
            LiveAudioTranscoder.encodeToAac(src)
        } catch (_: Exception) {
            null
        }
        var lastErr = ""
        for (mime in mimes) {
            for (fps in fpsCandidates) {
                try {
                    val oc = runPipeline(src, dst, probe, mime, fps, bitrate, audio, onProgress)
                    if (oc.ok) {
                        try {
                            onProgress?.invoke(100)
                        } catch (_: Exception) {
                        }
                        return oc
                    }
                    lastErr = oc.message
                } catch (e: Exception) {
                    lastErr = e.message ?: e.javaClass.simpleName
                }
                if (dst.exists()) dst.delete()
            }
        }
        return Outcome(ok = false, width = probe.width, height = probe.height, inBytes = inBytes, message = lastErr)
    }

    private data class Probe(
        val width: Int,
        val height: Int,
        val fps: Int,
        val rotation: Int,
        val durationUs: Long
    )

    private fun probe(src: File): Probe {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(src.absolutePath)
            val idx = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("no video track")
            val f = ex.getTrackFormat(idx)
            val w = f.getInteger(MediaFormat.KEY_WIDTH)
            val h = f.getInteger(MediaFormat.KEY_HEIGHT)
            val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) f.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
            val rot = if (f.containsKey("rotation-degrees")) f.getInteger("rotation-degrees") else 0
            val dur = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            return Probe(w, h, fps, rot, dur)
        } finally {
            ex.release()
        }
    }

    private fun runPipeline(
        src: File,
        dst: File,
        probe: Probe,
        encMime: String,
        encFps: Int,
        bitrate: Int,
        audio: LiveAudioTranscoder.Encoded? = null,
        onProgress: ((Int) -> Unit)? = null
    ): Outcome {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var surface: android.view.Surface? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(src.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("no video track")
            extractor.selectTrack(track)
            val srcFormat = extractor.getTrackFormat(track)
            val srcMime = srcFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("no mime")

            val encFormat = MediaFormat.createVideoFormat(encMime, probe.width, probe.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, encFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                try {
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    )
                } catch (_: Exception) {
                }
            }
            val enc = MediaCodec.createEncoderByType(encMime)
            encoder = enc
            enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = enc.createInputSurface()
            surface = inputSurface
            enc.start()

            val dec = MediaCodec.createDecoderByType(srcMime)
            decoder = dec
            dec.configure(srcFormat, inputSurface, null, 0)
            dec.start()

            if (dst.exists()) dst.delete()
            val mx = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            if (probe.rotation != 0) mx.setOrientationHint(probe.rotation)

            val info = MediaCodec.BufferInfo()
            var muxTrack = -1
            var audioTrack = -1
            var audioNext = 0
            val audioCount = if (audio != null && audio.samples.isNotEmpty()) audio.samples.size else 0
            val audioInfo = MediaCodec.BufferInfo()

            fun writeAudioUpTo(limitUs: Long) {
                val a = audio ?: return
                if (!muxerStarted || audioTrack < 0) return
                while (audioNext < audioCount && a.samples[audioNext].ptsUs <= limitUs) {
                    val s = a.samples[audioNext]
                    audioInfo.set(0, s.data.size, s.ptsUs, s.flags)
                    mx.writeSampleData(audioTrack, java.nio.ByteBuffer.wrap(s.data), audioInfo)
                    audioNext++
                }
            }

            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            val wall0 = SystemClock.elapsedRealtime()
            var lastPct = -1
            var lastPctAt = 0L
            val durUs = probe.durationUs

            while (!encoderDone) {
                if (SystemClock.elapsedRealtime() - wall0 > MAX_WALL_MS) {
                    throw IllegalStateException("transcode timeout")
                }
                // 1) feed the decoder from the extractor
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val ib = dec.getInputBuffer(inIdx)
                        if (ib == null) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(ib, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val sampleUs = extractor.sampleTime
                                dec.queueInputBuffer(inIdx, 0, size, sampleUs, 0)
                                extractor.advance()
                                if (onProgress != null && durUs > 0 && sampleUs >= 0) {
                                    val pct = ((sampleUs * 100L) / durUs).toInt().coerceIn(0, 99)
                                    val now = SystemClock.elapsedRealtime()
                                    if (pct > lastPct && (pct - lastPct >= 2 || now - lastPctAt >= 120)) {
                                        lastPct = pct
                                        lastPctAt = now
                                        try {
                                            onProgress.invoke(pct)
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // 2) drain decoder straight onto the encoder input surface
                if (!decoderDone) {
                    val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        dec.releaseOutputBuffer(outIdx, true)
                        if (eos) {
                            decoderDone = true
                            enc.signalEndOfInputStream()
                        }
                    }
                }
                // 3) drain the encoder into the muxer
                val encIdx = enc.dequeueOutputBuffer(info, TIMEOUT_US)
                if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        if (audioCount > 0) {
                            try {
                                audioTrack = mx.addTrack(audio!!.format)
                            } catch (_: Exception) {
                                audioTrack = -1
                            }
                        }
                        muxTrack = mx.addTrack(enc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                } else if (encIdx >= 0) {
                    val ob = enc.getOutputBuffer(encIdx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (ob != null && !isConfig && info.size > 0 && muxerStarted) {
                        writeAudioUpTo(info.presentationTimeUs)
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        mx.writeSampleData(muxTrack, ob, info)
                    }
                    enc.releaseOutputBuffer(encIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true
                    }
                }
            }
            if (muxerStarted) {
                try {
                    // flush whatever audio frames were not requested by the last video pts
                    writeAudioUpTo(Long.MAX_VALUE)
                } catch (_: Exception) {
                }
                mx.stop()
                muxerStarted = false
            }
            val outBytes = dst.length()
            if (outBytes <= 0) throw IllegalStateException("empty output")
            return Outcome(
                ok = true,
                codec = if (encMime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264",
                width = probe.width,
                height = probe.height,
                fps = encFps,
                rotation = probe.rotation,
                inBytes = src.length(),
                outBytes = outBytes,
                audio = audioCount > 0 && audioNext > 0
            )
        } finally {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (_: Exception) {
                }
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                decoder?.stop()
            } catch (_: Exception) {
            }
            try {
                decoder?.release()
            } catch (_: Exception) {
            }
            try {
                encoder?.stop()
            } catch (_: Exception) {
            }
            try {
                encoder?.release()
            } catch (_: Exception) {
            }
            try {
                surface?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }
}
