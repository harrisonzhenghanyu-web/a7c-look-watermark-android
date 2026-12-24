package com.a7c.watermark

import android.content.ContentResolver
import android.content.Context
import android.graphics.*
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.exifinterface.media.ExifInterface
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object WatermarkRenderer {

    private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy.MM.dd  HH:mm")
    private const val PREFIX_TEXT = "A7C Look Picker"
    private const val SONY_ASPECT = 5.6f // viewport 560 x 100

    fun decodeOrientedBitmap(resolver: ContentResolver, meta: PhotoMeta, maxSide: Int? = null): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(meta.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }

        var sampleSize = 1
        if (maxSide != null && maxSide > 0) {
            val longest = max(bounds.outWidth, bounds.outHeight)
            while (longest / sampleSize > maxSide * 2) {
                sampleSize *= 2
            }
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = resolver.openInputStream(meta.uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalStateException("无法解码图片: ${meta.filename}")

        val matrix = Matrix()
        when (meta.orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        }
        var oriented = if (!matrix.isIdentity) {
            val rot = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rot != raw) raw.recycle()
            rot
        } else {
            raw
        }

        if (maxSide != null && maxSide > 0) {
            val longest = max(oriented.width, oriented.height)
            if (longest > maxSide) {
                val r = maxSide.toFloat() / longest.toFloat()
                val nw = max(1, (oriented.width * r).roundToInt())
                val nh = max(1, (oriented.height * r).roundToInt())
                val scaled = Bitmap.createScaledBitmap(oriented, nw, nh, true)
                if (scaled != oriented) oriented.recycle()
                oriented = scaled
            }
        }
        return oriented
    }

    private fun drawSonyLogo(context: Context, c: Canvas, left: Float, top: Float, height: Float, color: Int) {
        val raw = ContextCompat.getDrawable(context, R.drawable.ic_sony_wordmark) ?: return
        val drawable = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(drawable, color)
        val w = (height * SONY_ASPECT).roundToInt()
        val h = height.roundToInt()
        drawable.setBounds(left.roundToInt(), top.roundToInt(), left.roundToInt() + w, top.roundToInt() + h)
        drawable.draw(c)
    }

    private fun buildLookTitle(entry: LookEvent?, cfg: WatermarkConfig): String {
        if (entry == null) return "未标注滤镜"
        if (entry.isOff) return "原片 · Standard"
        val parts = mutableListOf<String>()
        if (cfg.showPack && entry.pack.isNotBlank()) parts += entry.pack
        val look = if (cfg.showSlot && entry.slot > 0) {
            "#%02d %s".format(entry.slot, entry.lookName)
        } else {
            entry.lookName.ifBlank { "未知滤镜" }
        }
        parts += look
        return parts.joinToString("  ·  ")
    }

    private fun buildMetaSub(entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig, includeExif: Boolean): String {
        val subs = mutableListOf<String>()
        if (entry != null && !entry.isOff) {
            if (cfg.showStrength && entry.strength > 0) subs += "强度 ${entry.strength}%"
            if (cfg.showTweaks) entry.tweakText().takeIf { it.isNotBlank() }?.let { subs += it }
        }
        if (includeExif && cfg.showExif) {
            meta.exifLine().takeIf { it.isNotBlank() }?.let { subs += it }
        }
        if (includeExif && cfg.showTime && meta.captureTime != null) {
            subs += meta.captureTime.format(TIME_FMT)
        }
        return subs.joinToString("   |   ")
    }

    fun render(context: Context, src: Bitmap, entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig): Bitmap {
        if (cfg.style == WatermarkStyle.NONE) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        val W = src.width
        val H = src.height
        val shortSide = min(W, H).toFloat()
        val base = max(14f, shortSide * 0.025f * cfg.scale)

        val title = buildLookTitle(entry, cfg)
        val prefixTxt = if (cfg.showPrefix) PREFIX_TEXT.uppercase() else ""

        val prefixPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 0.44f
            letterSpacing = 0.16f
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 1.02f
            letterSpacing = 0.02f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = base * 0.56f
            letterSpacing = 0.04f
        }

        val pFm = prefixPaint.fontMetrics
        val ph = if (prefixTxt.isNotEmpty()) pFm.descent - pFm.ascent else 0f
        val pw = if (prefixTxt.isNotEmpty()) prefixPaint.measureText(prefixTxt) else 0f

        val tFm = titlePaint.fontMetrics
        val th = tFm.descent - tFm.ascent
        val tw = titlePaint.measureText(title)

        val sFm = subPaint.fontMetrics
        val sh = sFm.descent - sFm.ascent

        val logoH = base * 0.68f
        val logoW = if (cfg.showLogo) logoH * SONY_ASPECT else 0f

        // ============================================================
        // 1) FRAME — 精致画廊底部相框（美术主推）
        // ============================================================
        if (cfg.style == WatermarkStyle.FRAME) {
            val isLight = cfg.lightTheme
            val bgCol = if (isLight) Color.rgb(252, 251, 249) else Color.rgb(16, 17, 21)
            val fgMain = if (isLight) Color.rgb(22, 23, 27) else Color.rgb(245, 246, 250)
            val fgSub = if (isLight) Color.rgb(112, 116, 126) else Color.rgb(168, 173, 184)
            val accent = if (isLight) Color.rgb(196, 108, 42) else Color.rgb(232, 168, 72)
            val hairline = if (isLight) Color.argb(26, 22, 23, 27) else Color.argb(38, 255, 255, 255)

            val padX = base * 1.55f
            val padY = base * 0.95f
            val leftSub = buildMetaSub(entry, meta, cfg, includeExif = false)
            val rowGap = base * 0.22f
            val leftH = (if (prefixTxt.isNotEmpty()) ph + rowGap else 0f) + th + (if (leftSub.isNotEmpty()) rowGap + sh else 0f)
            val barH = max((base * 3.1f), leftH + padY * 2f).roundToInt()

            val out = Bitmap.createBitmap(W, H + barH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, 0f, 0f, null)

            // 细分隔线
            c.drawRect(0f, H.toFloat(), W.toFloat(), H + max(1f, base * 0.04f), Paint().apply { color = hairline })

            val cy = H + barH / 2f

            // 左侧品牌竖条（琥珀色）
            val barW = max(3f, base * 0.14f)
            val barHalfH = min(barH * 0.3f, leftH * 0.44f)
            c.drawRoundRect(
                padX, cy - barHalfH, padX + barW, cy + barHalfH,
                barW / 2f, barW / 2f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
            )
            val tx = padX + barW + base * 0.62f

            // 右侧拍摄参数 + SONY Logo
            val rightParts = mutableListOf<String>()
            if (cfg.showExif) meta.exifLine().takeIf { it.isNotBlank() }?.let { rightParts += it }
            if (cfg.showTime && meta.captureTime != null) rightParts += meta.captureTime.format(TIME_FMT)
            val rightTxt = rightParts.joinToString("   |   ")
            val rw = if (rightTxt.isNotEmpty()) subPaint.measureText(rightTxt) else 0f
            val rightH = (if (cfg.showLogo) logoH else 0f) +
                (if (cfg.showLogo && rightTxt.isNotEmpty()) base * 0.36f else 0f) +
                (if (rightTxt.isNotEmpty()) sh else 0f)

            val rightMaxW = max(logoW, rw)
            val fitsTwoCol = (tx + max(tw, pw) + rightMaxW + padX * 2.4f) < W

            // 绘制左侧块
            prefixPaint.color = accent
            titlePaint.color = fgMain
            subPaint.color = fgSub

            var ly = cy - leftH / 2f
            if (prefixTxt.isNotEmpty()) {
                c.drawText(prefixTxt, tx, ly - pFm.ascent, prefixPaint)
                ly += ph + rowGap
            }
            c.drawText(title, tx, ly - tFm.ascent, titlePaint)
            ly += th + rowGap
            if (fitsTwoCol) {
                if (leftSub.isNotEmpty()) c.drawText(leftSub, tx, ly - sFm.ascent, subPaint)
            } else {
                val combined = buildMetaSub(entry, meta, cfg, includeExif = true)
                if (combined.isNotEmpty()) c.drawText(combined, tx, ly - sFm.ascent, subPaint)
            }

            // 绘制右侧块：上方正统 SONY slab-serif 字标，下方齐整参数
            if (fitsTwoCol) {
                var ry = cy - rightH / 2f
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, W - padX - logoW, ry, logoH, fgMain)
                    ry += logoH + base * 0.36f
                }
                if (rightTxt.isNotEmpty()) {
                    c.drawText(rightTxt, W - padX - rw, ry - sFm.ascent, subPaint)
                }
            } else if (cfg.showLogo && tx + max(tw, pw) + logoW + padX * 2f < W) {
                drawSonyLogo(context, c, W - padX - logoW, cy - logoH / 2f, logoH, fgMain)
            }
            return out
        }

        // ============================================================
        // 2) PILL / MINIMAL — 精致毛玻璃卡片 & 极简胶片印章
        // ============================================================
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val margin = shortSide * 0.034f
        val subTxt = buildMetaSub(entry, meta, cfg, includeExif = true)
        val sw = if (subTxt.isNotEmpty()) subPaint.measureText(subTxt) else 0f

        val topRowGap = base * 0.36f
        val hasTop = cfg.showLogo || prefixTxt.isNotEmpty()
        val topH = if (hasTop) max(if (cfg.showLogo) logoH * 0.85f else 0f, ph) else 0f
        val topLogoH = logoH * 0.85f
        val topLogoW = if (cfg.showLogo) topLogoH * SONY_ASPECT else 0f
        val divW = max(1.5f, base * 0.055f)
        val topW = (if (cfg.showLogo) topLogoW else 0f) +
            (if (cfg.showLogo && prefixTxt.isNotEmpty()) topRowGap * 2f + divW else 0f) +
            (if (prefixTxt.isNotEmpty()) pw else 0f)

        val rowGap = base * 0.24f
        val contentW = max(max(topW, tw), sw)
        val contentH = (if (hasTop) topH + rowGap else 0f) + th + (if (subTxt.isNotEmpty()) rowGap + sh else 0f)

        val isLight = cfg.lightTheme
        val fgMain = if (isLight) Color.argb(246, 22, 24, 30) else Color.argb(248, 248, 249, 252)
        val fgSub = if (isLight) Color.argb(215, 72, 76, 86) else Color.argb(212, 218, 222, 232)
        val accent = if (isLight) Color.rgb(196, 108, 42) else Color.rgb(232, 168, 72)
        val divCol = if (isLight) Color.argb(72, 22, 24, 30) else Color.argb(90, 255, 255, 255)

        if (cfg.style == WatermarkStyle.PILL) {
            val padX = base * 0.92f
            val padY = base * 0.64f
            val boxW = contentW + padX * 2f
            val boxH = contentH + padY * 2f
            val x0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - boxW else margin
            val y0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - boxH else margin

            val bgCol = if (isLight) Color.argb(206, 252, 251, 249) else Color.argb(168, 15, 17, 22)
            val borderCol = if (isLight) Color.argb(34, 22, 24, 30) else Color.argb(46, 255, 255, 255)
            val radius = base * 0.42f

            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgCol })
            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1f, base * 0.04f)
                color = borderCol
            })

            prefixPaint.color = accent
            titlePaint.color = fgMain
            subPaint.color = fgSub

            val tx = x0 + padX
            var cy = y0 + padY
            if (hasTop) {
                var hx = tx
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, hx, cy + (topH - topLogoH) / 2f, topLogoH, fgMain)
                    hx += topLogoW
                    if (prefixTxt.isNotEmpty()) {
                        val dx = hx + topRowGap
                        c.drawRect(dx, cy + topH * 0.14f, dx + divW, cy + topH * 0.86f, Paint().apply { color = divCol })
                        hx = dx + divW + topRowGap
                    }
                }
                if (prefixTxt.isNotEmpty()) {
                    c.drawText(prefixTxt, hx, cy + (topH - ph) / 2f - pFm.ascent, prefixPaint)
                }
                cy += topH + rowGap
            }
            c.drawText(title, tx, cy - tFm.ascent, titlePaint)
            if (subTxt.isNotEmpty()) {
                c.drawText(subTxt, tx, cy + th + rowGap - sFm.ascent, subPaint)
            }
        } else {
            // MINIMAL — 极简胶片印章
            val alignRight = cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR
            val yTop = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - contentH else margin
            val shadowCol = if (isLight) Color.argb(150, 255, 255, 255) else Color.argb(165, 0, 0, 0)

            prefixPaint.color = if (isLight) fgMain else Color.argb(235, 232, 168, 72)
            prefixPaint.setShadowLayer(base * 0.14f, 0f, base * 0.04f, shadowCol)
            titlePaint.color = fgMain
            titlePaint.setShadowLayer(base * 0.16f, 0f, base * 0.05f, shadowCol)
            subPaint.color = fgSub
            subPaint.setShadowLayer(base * 0.12f, 0f, base * 0.04f, shadowCol)

            var cy = yTop
            if (hasTop) {
                var hx = if (alignRight) W - margin - topW else margin
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, hx, cy + (topH - topLogoH) / 2f, topLogoH, fgMain)
                    hx += topLogoW
                    if (prefixTxt.isNotEmpty()) {
                        val dx = hx + topRowGap
                        c.drawRect(dx, cy + topH * 0.14f, dx + divW, cy + topH * 0.86f, Paint().apply { color = divCol })
                        hx = dx + divW + topRowGap
                    }
                }
                if (prefixTxt.isNotEmpty()) {
                    c.drawText(prefixTxt, hx, cy + (topH - ph) / 2f - pFm.ascent, prefixPaint)
                }
                cy += topH + rowGap
            }
            val tx = if (alignRight) W - margin - tw else margin
            c.drawText(title, tx, cy - tFm.ascent, titlePaint)
            if (subTxt.isNotEmpty()) {
                val sx = if (alignRight) W - margin - sw else margin
                c.drawText(subTxt, sx, cy + th + rowGap - sFm.ascent, subPaint)
            }
        }
        return out
    }
}
