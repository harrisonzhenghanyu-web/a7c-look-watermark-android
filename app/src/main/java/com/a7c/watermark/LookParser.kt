package com.a7c.watermark

import android.content.ContentResolver
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

object LookParser {

    private val DT_PATTERNS = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")
    )

    fun parseTimestamp(raw: String?): LocalDateTime? {
        val s = raw?.trim().orEmpty()
        if (s.length < 19 || s.startsWith("0000-00-00")) return null
        val sub = s.substring(0, 19)
        for (fmt in DT_PATTERNS) {
            try {
                return LocalDateTime.parse(sub, fmt)
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun parseLookLog(resolver: ContentResolver, uris: List<Uri>): Pair<List<LookEvent>, Int> {
        val events = mutableListOf<LookEvent>()
        val seen = HashSet<String>()
        var skipped = 0

        for (uri in uris) {
            val text = try {
                resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            } catch (_: Exception) {
                null
            } ?: continue

            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim().removePrefix("\uFEFF")
                if (line.isEmpty() || line.startsWith("#")) continue
                val cols = line.split('\t')
                if (cols.size < 5) continue
                val tsRaw = cols[0].trim()
                val ts = parseTimestamp(tsRaw)
                if (ts == null) {
                    skipped++
                    continue
                }
                val event = cols[1].trim().uppercase()
                var pack = cols[2].trim()
                pack = when {
                    pack.equals("builtin", ignoreCase = true) -> "内置默认包"
                    pack.lowercase().endsWith(".bin") -> pack.dropLast(4)
                    else -> pack
                }
                val slot = cols[3].trim().toIntOrNull() ?: 0
                val lookName = cols[4].trim()
                val strength = cols.getOrNull(5)?.trim()?.toIntOrNull() ?: 100
                val c = cols.getOrNull(6)?.trim()?.toIntOrNull() ?: 0
                val h = cols.getOrNull(7)?.trim()?.toIntOrNull() ?: 0
                val s = cols.getOrNull(8)?.trim()?.toIntOrNull() ?: 0
                val f = cols.getOrNull(9)?.trim()?.toIntOrNull() ?: 0
                val sat = cols.getOrNull(10)?.trim()?.toIntOrNull() ?: 0

                val key = "$ts|$event|$pack|$slot|$lookName|$strength|$c|$h|$s|$f|$sat"
                if (seen.add(key)) {
                    events += LookEvent(ts, tsRaw, event, pack, slot, lookName, strength, c, h, s, f, sat)
                }
            }
        }

        val order = mapOf("BOOT" to 0, "OFF" to 1, "APPLY" to 2)
        events.sortWith(compareBy({ it.ts }, { order[it.event] ?: 3 }))
        return events to skipped
    }

    fun parseBinPack(resolver: ContentResolver, file: DocumentFile): Pair<String, List<String>> {
        val packName = (file.name ?: "pack").removeSuffix(".bin").removeSuffix(".BIN")
        val looks = mutableListOf<String>()
        try {
            val bytes = resolver.openInputStream(file.uri)?.use { it.readBytes() } ?: return packName to looks
            if (bytes.size < 24) return packName to looks
            val magic = String(bytes, 0, 8, Charsets.US_ASCII)
            if (magic != "ZVLOOK01") return packName to looks
            val bb = ByteBuffer.wrap(bytes, 8, 12).order(ByteOrder.LITTLE_ENDIAN)
            bb.int // version
            val count = bb.int
            val recSize = bb.int
            if (recSize < 96) return packName to looks

            var offset = 20
            repeat(count) {
                if (offset + 96 > bytes.size) return@repeat
                val idEnd = (offset until offset + 32).firstOrNull { bytes[it] == 0.toByte() } ?: (offset + 32)
                val nmEnd = (offset + 32 until offset + 96).firstOrNull { bytes[it] == 0.toByte() } ?: (offset + 96)
                val name = String(bytes, offset + 32, nmEnd - (offset + 32), Charsets.UTF_8).trim()
                val fallback = String(bytes, offset, idEnd - offset, Charsets.UTF_8).trim()
                val finalName = if (name.isNotEmpty()) name else fallback
                if (finalName.isNotEmpty()) looks += finalName
                offset += recSize
            }
        } catch (_: Exception) {
        }
        return packName to looks
    }

    fun readPhotoMeta(resolver: ContentResolver, file: DocumentFile): PhotoMeta {
        val name = file.name ?: "photo.jpg"
        var captureTime: LocalDateTime? = null
        var camera = ""
        var focal = ""
        var aperture = ""
        var shutter = ""
        var iso = ""
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var artistRaw = ""

        try {
            resolver.openInputStream(file.uri)?.use { ins ->
                val exif = ExifInterface(ins)
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                camera = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
                // AndroidX ExifInterface.getAttribute(TAG_ARTIST) 会把 UTF-8 中文字节替换成 '?'，
                // 必须用 getAttributeBytes 读取原始字节再按 UTF-8 解码！
                val artistBytes = exif.getAttributeBytes(ExifInterface.TAG_ARTIST)
                artistRaw = if (artistBytes != null && artistBytes.isNotEmpty()) {
                    String(artistBytes, Charsets.UTF_8).trimEnd('\u0000').trim()
                } else {
                    exif.getAttribute(ExifInterface.TAG_ARTIST)?.trim().orEmpty()
                }
                captureTime = parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                    ?: parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
                    ?: parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME))

                exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0).takeIf { it > 0 }?.let {
                    focal = "${it.roundToInt()}mm"
                }
                exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0).takeIf { it > 0 }?.let {
                    val txt = "%.1f".format(it).replace(".0", "")
                    aperture = "f/$txt"
                }
                exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0).takeIf { it > 0 }?.let {
                    shutter = if (it < 1.0) {
                        val denom = (1.0 / it).roundToInt()
                        if (denom > 0) "1/${denom}s" else "%.3fs".format(it)
                    } else if (kotlin.math.abs(it - it.roundToInt()) < 0.05) {
                        "${it.roundToInt()}s"
                    } else {
                        "%.1fs".format(it)
                    }
                }
                val isoStr = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                    ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
                if (!isoStr.isNullOrBlank()) {
                    iso = "ISO ${isoStr.trim()}"
                }
            }
        } catch (_: Exception) {
        }

        if (captureTime == null && file.lastModified() > 0L) {
            captureTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(file.lastModified()), ZoneId.systemDefault())
                .withNano(0)
        }

        return PhotoMeta(file.uri, name, captureTime, camera, focal, aperture, shutter, iso, orientation, artistRaw)
    }

    fun parseArtistTag(raw: String, captureTime: LocalDateTime?): Pair<LookEvent, String>? {
        val s = raw.trim()
        if (!s.startsWith("A7C|")) return null
        val parts = s.split('|')
        if (parts.size < 2) return null
        if (parts[1].equals("OFF", ignoreCase = true) || parts[1].equals("STOCK", ignoreCase = true)) {
            return LookEvent(captureTime, "", "OFF", "", 0, "Stock", 0) to "原片"
        }
        if (parts.size < 4) return null
        var pk = parts[1].trim()
        pk = when {
            pk.equals("builtin", ignoreCase = true) -> "内置默认包"
            pk.lowercase().endsWith(".bin") -> pk.dropLast(4)
            else -> pk
        }
        val slot = parts[2].trim().toIntOrNull() ?: 0
        val look = parts[3].trim()
        val strength = parts.getOrNull(4)?.trim()?.toIntOrNull() ?: 100
        var c = 0; var h = 0; var sh = 0; var f = 0; var sat = 0
        parts.getOrNull(5)?.split(',')?.let { tw ->
            if (tw.size >= 5) {
                c = tw[0].trim().toIntOrNull() ?: 0
                h = tw[1].trim().toIntOrNull() ?: 0
                sh = tw[2].trim().toIntOrNull() ?: 0
                f = tw[3].trim().toIntOrNull() ?: 0
                sat = tw[4].trim().toIntOrNull() ?: 0
            }
        }
        return LookEvent(captureTime, "", "EXIF", pk, slot, look, strength, c, h, sh, f, sat) to "EXIF直读"
    }

    fun matchPhoto(meta: PhotoMeta, events: List<LookEvent>, offsetSeconds: Long = 0L): Pair<LookEvent?, String> {
        parseArtistTag(meta.artistRaw, meta.captureTime)?.let { return it }
        val cap = meta.captureTime ?: return null to "未匹配"
        if (events.isEmpty()) return null to "未匹配"
        val target = cap.plusSeconds(offsetSeconds)
        var lo = 0
        var hi = events.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val mts = events[mid].ts
            if (mts != null && !mts.isAfter(target)) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (ans < 0) return null to "未匹配"
        val ev = events[ans]
        if (ev.isOff) {
            // LookPicker v2.3.1 仅在「收起面板」时写入 APPLY：
            // 若照片落在同一次 BOOT(Stock) 与紧随其后的 APPLY 之间（10 分钟内），自动归入该滤镜。
            if (ev.event.equals("BOOT", ignoreCase = true)) {
                for (i in ans + 1 until events.size) {
                    val nxt = events[i]
                    if (nxt.event.equals("BOOT", ignoreCase = true) || nxt.event.equals("OFF", ignoreCase = true)) {
                        break
                    }
                    if (nxt.event.equals("APPLY", ignoreCase = true) && nxt.ts != null) {
                        val diffSec = java.time.Duration.between(target, nxt.ts).seconds
                        if (diffSec in 0..600) {
                            return nxt to "已匹配"
                        }
                        break
                    }
                }
            }
            return ev to "原片"
        }
        return ev to "已匹配"
    }
}
