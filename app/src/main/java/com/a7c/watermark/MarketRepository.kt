package com.a7c.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class MarketPack(
    val id: String,
    val name: String,
    val fileName: String,
    val author: String,
    val version: String,
    val categories: List<String>,
    val description: String,
    val looks: List<String>,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
    val coverBeforeUrl: String,
    val coverAfterUrl: String,
    val cameras: List<String>
)

data class MarketCatalog(
    val schemaVersion: Int,
    val updatedAt: String,
    val packs: List<MarketPack>,
    val fromCache: Boolean = false
)

object MarketRepository {

    private const val CACHE_DIR = "lut_market"
    private const val PACKS_DIR = "packs"
    private const val IMAGES_DIR = "images"
    private const val CATALOG_FILE = "catalog.json"
    private const val META_FILE = "downloaded_meta.json"

    private fun rootDir(ctx: Context): File = File(ctx.filesDir, CACHE_DIR).apply { mkdirs() }
    private fun packsDir(ctx: Context): File = File(rootDir(ctx), PACKS_DIR).apply { mkdirs() }
    private fun imagesDir(ctx: Context): File = File(rootDir(ctx), IMAGES_DIR).apply { mkdirs() }
    private fun catalogFile(ctx: Context): File = File(rootDir(ctx), CATALOG_FILE)
    private fun metaFile(ctx: Context): File = File(rootDir(ctx), META_FILE)

    fun safeFileName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val withExt = if (cleaned.endsWith(".bin", ignoreCase = true)) cleaned else "$cleaned.bin"
        return withExt.ifBlank { "market_pack.bin" }
    }

    fun getCachedPackFile(ctx: Context, pack: MarketPack): File {
        return File(packsDir(ctx), safeFileName(pack.fileName))
    }

    fun isDownloaded(ctx: Context, pack: MarketPack): Boolean {
        val f = getCachedPackFile(ctx, pack)
        return f.exists() && f.length() > LutBundle.HDR_SIZE + LutBundle.REC_SIZE
    }

    fun getDownloadedVersion(ctx: Context, packId: String): String? {
        return try {
            val f = metaFile(ctx)
            if (!f.exists()) return null
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            obj.optJSONObject(packId)?.optString("version")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveDownloadedMeta(ctx: Context, pack: MarketPack) {
        try {
            val f = metaFile(ctx)
            val obj = if (f.exists()) {
                try { JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
            } else {
                JSONObject()
            }
            obj.put(
                pack.id,
                JSONObject()
                    .put("version", pack.version)
                    .put("sha256", pack.sha256)
                    .put("fileName", safeFileName(pack.fileName))
                    .put("downloadedAt", System.currentTimeMillis())
            )
            f.writeText(obj.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun hasUpdate(ctx: Context, pack: MarketPack): Boolean {
        if (!isDownloaded(ctx, pack)) return false
        val localVer = getDownloadedVersion(ctx, pack.id) ?: return false
        return localVer != pack.version && pack.version.isNotBlank()
    }

    fun deleteCachedPack(ctx: Context, pack: MarketPack): Boolean {
        val deleted = getCachedPackFile(ctx, pack).delete()
        try {
            val f = metaFile(ctx)
            if (f.exists()) {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                obj.remove(pack.id)
                f.writeText(obj.toString(), Charsets.UTF_8)
            }
        } catch (_: Exception) {
        }
        return deleted
    }

    fun readCachedCatalog(ctx: Context): MarketCatalog? {
        return try {
            val f = catalogFile(ctx)
            if (!f.exists()) return null
            parseCatalog(f.readText(Charsets.UTF_8), fromCache = true)
        } catch (_: Exception) {
            null
        }
    }

    fun fetchCatalog(ctx: Context, catalogUrl: String): Result<MarketCatalog> {
        val trimmed = catalogUrl.trim()
        if (trimmed.isBlank()) {
            return Result.failure(IllegalArgumentException("市场清单地址为空"))
        }
        return try {
            val conn = (URL(trimmed).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 10000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                return Result.failure(IllegalStateException("请求清单失败 HTTP $code"))
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val catalog = parseCatalog(text, fromCache = false)
            catalogFile(ctx).writeText(text, Charsets.UTF_8)
            Result.success(catalog)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    fun parseCatalog(raw: String, fromCache: Boolean): MarketCatalog {
        val root = JSONObject(raw)
        val schemaVersion = root.optInt("schemaVersion", 1)
        val updatedAt = root.optString("updatedAt", "")
        val arr = root.optJSONArray("packs") ?: JSONArray()
        val packs = mutableListOf<MarketPack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            val name = o.optString("name", "").trim()
            val dl = o.optString("downloadUrl", "").trim()
            if (id.isEmpty() || name.isEmpty() || dl.isEmpty()) continue
            val fn = safeFileName(o.optString("fileName", "$id.bin"))
            packs += MarketPack(
                id = id,
                name = name,
                fileName = fn,
                author = o.optString("author", "匿名").ifBlank { "匿名" },
                version = o.optString("version", "1.0.0").ifBlank { "1.0.0" },
                categories = parseStringList(o.optJSONArray("category")),
                description = o.optString("description", ""),
                looks = parseStringList(o.optJSONArray("looks")),
                sizeBytes = o.optLong("sizeBytes", 0L),
                sha256 = o.optString("sha256", "").trim().lowercase(),
                downloadUrl = dl,
                coverBeforeUrl = o.optString("coverBeforeUrl", "").trim(),
                coverAfterUrl = o.optString("coverAfterUrl", "").trim(),
                cameras = parseStringList(o.optJSONArray("camera"))
            )
        }
        return MarketCatalog(
            schemaVersion = schemaVersion,
            updatedAt = updatedAt,
            packs = packs,
            fromCache = fromCache
        )
    }

    fun downloadPack(ctx: Context, pack: MarketPack): Result<File> {
        return try {
            val conn = (URL(pack.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 20000
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                return Result.failure(IllegalStateException("下载失败 HTTP $code"))
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()

            if (pack.sha256.isNotBlank()) {
                val actual = sha256Hex(bytes)
                if (!actual.equals(pack.sha256, ignoreCase = true)) {
                    return Result.failure(IllegalStateException("SHA-256 校验未通过，文件可能已损坏"))
                }
            }

            // 严格验证 ZVLOOK01 v1 包头与 CRC32
            LutBundle.parseBundle(bytes)

            val dst = getCachedPackFile(ctx, pack)
            val tmp = File(dst.parentFile, "${dst.name}.tmp")
            tmp.writeBytes(bytes)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(bytes)
                tmp.delete()
            }
            saveDownloadedMeta(ctx, pack)
            Result.success(dst)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun loadImage(ctx: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        val key = sha256Hex(url.toByteArray(Charsets.UTF_8)).take(24) + ".img"
        val cached = File(imagesDir(ctx), key)
        if (cached.exists() && cached.length() > 0) {
            return decodeScaled(cached)
        }
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 10000
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            cached.writeBytes(bytes)
            decodeScaled(cached)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeScaled(file: File): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var sample = 1
            while (opts.outWidth / sample > 960 || opts.outHeight / sample > 960) {
                sample *= 2
            }
            val real = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, real)
        } catch (_: Exception) {
            null
        }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
