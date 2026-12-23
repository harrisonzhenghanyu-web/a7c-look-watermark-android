package com.a7c.watermark

import android.content.ContentResolver
import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object WatermarkRenderer {

    private val TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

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

    private fun buildLines(entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig): Pair<String, String> {
        val title: String
        val subs = mutableListOf<String>()
        if (entry == null) {
            title = "未标注滤镜"
        } else if (entry.isOff) {
            title = "原片 / 未开启滤镜"
        } else {
            val pieces = mutableListOf<String>()
            if (cfg.showPack && entry.pack.isNotBlank()) pieces += entry.pack
            val look = if (cfg.showSlot && entry.slot > 0) {
                "#%02d %s".format(entry.slot, entry.lookName)
            } else {
                entry.lookName.ifBlank { "未知滤镜" }
            }
            pieces += look
            title = pieces.joinToString(" · ")

            if (cfg.showStrength && entry.strength > 0) subs += "强度 ${entry.strength}%"
            if (cfg.showTweaks) {
                val tw = entry.tweakText()
                if (tw.isNotBlank()) subs += tw
            }
        }
        if (cfg.showExif) {
            val ex = meta.exifLine()
            if (ex.isNotBlank()) subs += ex
        }
        if (cfg.showTime && meta.captureTime != null) {
            subs += meta.captureTime.format(TIME_FMT)
        }
        return title to subs.joinToString("  |  ")
    }

    fun render(src: Bitmap, entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig): Bitmap {
        val W = src.width
        val H = src.height
        val shortSide = min(W, H).toFloat()
        val base = max(14f, shortSide * 0.028f * cfg.scale)
        val (title, subtitle) = buildLines(entry, meta, cfg)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = base * 0.64f
        }
        val sonyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            textSize = base * 0.96f
            letterSpacing = 0.16f
        }

        val tw = titlePaint.measureText(title)
        val tFm = titlePaint.fontMetrics
        val th = tFm.descent - tFm.ascent

        val sw = if (subtitle.isNotBlank()) subPaint.measureText(subtitle) else 0f
        val sFm = subPaint.fontMetrics
        val sh = if (subtitle.isNotBlank()) sFm.descent - sFm.ascent else 0f

        val sonyW = if (cfg.showLogo) sonyPaint.measureText("SONY") else 0f
        val divGap = if (cfg.showLogo) base * 0.42f else 0f
        val divW = if (cfg.showLogo) max(2f, base * 0.07f) else 0f

        if (cfg.style == WatermarkStyle.FRAME) {
            val padX = base * 1.4f
            val barH = (if (subtitle.isNotBlank()) base * 3.1f else base * 2.4f).roundToInt()
            val bgCol = if (cfg.lightTheme) Color.rgb(250, 249, 246) else Color.rgb(18, 18, 22)
            val fgMain = if (cfg.lightTheme) Color.rgb(24, 24, 28) else Color.rgb(245, 245, 248)
            val fgSub = if (cfg.lightTheme) Color.rgb(105, 108, 118) else Color.rgb(175, 178, 188)
            val accent = if (cfg.lightTheme) Color.rgb(200, 110, 42) else Color.rgb(232, 168, 72)
            val divCol = if (cfg.lightTheme) Color.argb(45, 24, 24, 28) else Color.argb(55, 255, 255, 255)

            val out = Bitmap.createBitmap(W, H + barH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, 0f, 0f, null)

            val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
            val barW = max(3f, base * 0.16f)
            val cy = H + barH / 2f
            c.drawRoundRect(padX, cy - base * 0.6f, padX + barW, cy + base * 0.6f, barW / 2f, barW / 2f, barPaint)
            val tx = padX + barW + base * 0.55f

            val rightParts = mutableListOf<String>()
            if (cfg.showExif) meta.exifLine().takeIf { it.isNotBlank() }?.let { rightParts += it }
            if (cfg.showTime && meta.captureTime != null) rightParts += meta.captureTime.format(TIME_FMT)
            val rightTxt = rightParts.joinToString("  |  ")
            val rw = if (rightTxt.isNotBlank()) subPaint.measureText(rightTxt) else 0f

            val leftSubParts = mutableListOf<String>()
            if (entry != null && !entry.isOff) {
                if (cfg.showStrength && entry.strength > 0) leftSubParts += "强度 ${entry.strength}%"
                if (cfg.showTweaks) entry.tweakText().takeIf { it.isNotBlank() }?.let { leftSubParts += it }
            }
            val leftSub = leftSubParts.joinToString("  ·  ")

            val rightLogoBlock = if (cfg.showLogo && rightTxt.isNotBlank()) sonyW + divGap * 2f + divW else if (cfg.showLogo) sonyW else 0f
            val rightTotal = rw + rightLogoBlock

            titlePaint.color = fgMain
            subPaint.color = fgSub
            sonyPaint.color = fgMain

            if (tx + tw + rightTotal + padX * 2f < W) {
                if (leftSub.isNotBlank()) {
                    val gap = base * 0.2f
                    val topY = H + (barH - (th + gap + sh)) / 2f
                    c.drawText(title, tx, topY - tFm.ascent, titlePaint)
                    c.drawText(leftSub, tx, topY + th + gap - sFm.ascent, subPaint)
                } else {
                    c.drawText(title, tx, cy - (tFm.ascent + tFm.descent) / 2f, titlePaint)
                }

                var rx = W - padX - rightTotal
                if (cfg.showLogo) {
                    val sy = cy - (sonyPaint.fontMetrics.ascent + sonyPaint.fontMetrics.descent) / 2f
                    c.drawText("SONY", rx, sy, sonyPaint)
                    rx += sonyW
                    if (rightTxt.isNotBlank()) {
                        val dx = rx + divGap
                        val divPaint = Paint().apply { color = divCol }
                        c.drawRect(dx, cy - base * 0.48f, dx + divW, cy + base * 0.48f, divPaint)
                        rx = dx + divW + divGap
                    }
                }
                if (rightTxt.isNotBlank()) {
                    c.drawText(rightTxt, rx, cy - (sFm.ascent + sFm.descent) / 2f, subPaint)
                }
            } else {
                // 竖屏紧凑排版
                if (cfg.showLogo && tx + tw + sonyW + padX * 2f < W) {
                    val sy = cy - (sonyPaint.fontMetrics.ascent + sonyPaint.fontMetrics.descent) / 2f
                    c.drawText("SONY", W - padX - sonyW, sy, sonyPaint)
                }
                if (subtitle.isNotBlank()) {
                    val gap = base * 0.22f
                    val topY = H + (barH - (th + gap + sh)) / 2f
                    c.drawText(title, tx, topY - tFm.ascent, titlePaint)
                    c.drawText(subtitle, tx, topY + th + gap - sFm.ascent, subPaint)
                } else {
                    c.drawText(title, tx, cy - (tFm.ascent + tFm.descent) / 2f, titlePaint)
                }
            }
            return out
        }

        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val margin = shortSide * 0.032f
        val padX = base * 0.85f
        val padY = base * 0.55f
        val gap = if (subtitle.isNotBlank()) base * 0.24f else 0f
        val headerLogoExtra = if (cfg.showLogo) sonyW + divGap * 2f + divW else 0f
        val headerW = headerLogoExtra + tw
        val contentW = max(headerW, sw)
        val contentH = th + gap + sh

        if (cfg.style == WatermarkStyle.PILL) {
            val boxW = contentW + padX * 2f
            val boxH = contentH + padY * 2f
            val x0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - boxW else margin
            val y0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - boxH else margin

            val bgCol = if (cfg.lightTheme) Color.argb(200, 252, 252, 250) else Color.argb(180, 16, 18, 24)
            val borderCol = if (cfg.lightTheme) Color.argb(38, 20, 22, 28) else Color.argb(52, 255, 255, 255)
            val fgMain = if (cfg.lightTheme) Color.argb(248, 22, 24, 30) else Color.argb(248, 255, 255, 255)
            val fgSub = if (cfg.lightTheme) Color.argb(230, 68, 72, 82) else Color.argb(220, 225, 228, 236)
            val divCol = if (cfg.lightTheme) Color.argb(75, 22, 24, 30) else Color.argb(95, 255, 255, 255)

            val radius = base * 0.55f
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgCol }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1f, base * 0.04f)
                color = borderCol
            }
            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, bgPaint)
            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, strokePaint)

            var hx = x0 + padX
            val hy = y0 + padY
            val baseLine = hy - tFm.ascent
            titlePaint.color = fgMain
            subPaint.color = fgSub
            sonyPaint.color = fgMain

            if (cfg.showLogo) {
                val hCy = hy + th / 2f
                c.drawText("SONY", hx, hCy - (sonyPaint.fontMetrics.ascent + sonyPaint.fontMetrics.descent) / 2f, sonyPaint)
                val dx = hx + sonyW + divGap
                val divPaint = Paint().apply { color = divCol }
                c.drawRect(dx, hy + th * 0.14f, dx + divW, hy + th * 0.86f, divPaint)
                hx = dx + divW + divGap
            }
            c.drawText(title, hx, baseLine, titlePaint)
            if (subtitle.isNotBlank()) {
                c.drawText(subtitle, x0 + padX, hy + th + gap - sFm.ascent, subPaint)
            }
        } else {
            // MINIMAL
            val hx0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - headerW else margin
            val sx0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - sw else margin
            val hy = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - contentH else margin

            val fgMain = if (cfg.lightTheme) Color.argb(245, 20, 20, 24) else Color.argb(245, 255, 255, 255)
            val fgSub = if (cfg.lightTheme) Color.argb(225, 48, 50, 58) else Color.argb(225, 238, 240, 245)
            val shadowCol = if (cfg.lightTheme) Color.argb(170, 255, 255, 255) else Color.argb(170, 0, 0, 0)
            val divCol = if (cfg.lightTheme) Color.argb(110, 20, 20, 24) else Color.argb(135, 255, 255, 255)

            titlePaint.color = fgMain
            titlePaint.setShadowLayer(base * 0.16f, base * 0.05f, base * 0.05f, shadowCol)
            subPaint.color = fgSub
            subPaint.setShadowLayer(base * 0.12f, base * 0.04f, base * 0.04f, shadowCol)
            sonyPaint.color = fgMain
            sonyPaint.setShadowLayer(base * 0.16f, base * 0.05f, base * 0.05f, shadowCol)

            var hx = hx0
            if (cfg.showLogo) {
                val hCy = hy + th / 2f
                c.drawText("SONY", hx, hCy - (sonyPaint.fontMetrics.ascent + sonyPaint.fontMetrics.descent) / 2f, sonyPaint)
                val dx = hx + sonyW + divGap
                val divPaint = Paint().apply { color = divCol }
                c.drawRect(dx, hy + th * 0.14f, dx + divW, hy + th * 0.86f, divPaint)
                hx = dx + divW + divGap
            }
            c.drawText(title, hx, hy - tFm.ascent, titlePaint)
            if (subtitle.isNotBlank()) {
                c.drawText(subtitle, sx0, hy + th + gap - sFm.ascent, subPaint)
            }
        }
        return out
    }
}
