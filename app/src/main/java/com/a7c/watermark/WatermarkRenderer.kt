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
    private const val PREFIX_LABEL = "A7C  ·  LOOK PICKER"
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

    /** 方案 B：取景器四角 L 标框 ⌈ A7C · LOOK PICKER ⌋ */
    private fun measureViewfinderBadge(paint: Paint, base: Float): Pair<Float, Float> {
        val tw = paint.measureText(PREFIX_LABEL)
        val fm = paint.fontMetrics
        val th = fm.descent - fm.ascent
        val px = base * 0.42f
        val py = base * 0.18f
        return (tw + px * 2f) to (th + py * 2f)
    }

    private fun drawViewfinderBadge(
        c: Canvas,
        left: Float,
        top: Float,
        paint: Paint,
        textColor: Int,
        bracketColor: Int,
        base: Float
    ) {
        val tw = paint.measureText(PREFIX_LABEL)
        val fm = paint.fontMetrics
        val th = fm.descent - fm.ascent
        val px = base * 0.42f
        val py = base * 0.18f
        val w = tw + px * 2f
        val h = th + py * 2f
        val x0 = left
        val y0 = top
        val x1 = left + w
        val y1 = top + h
        val arm = max(5f, h * 0.34f)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bracketColor
            strokeWidth = max(1.6f, base * 0.068f)
            strokeCap = Paint.Cap.SQUARE
            style = Paint.Style.STROKE
        }
        // 4 corner L brackets
        c.drawLine(x0, y0 + arm, x0, y0, stroke)
        c.drawLine(x0, y0, x0 + arm, y0, stroke)
        c.drawLine(x1 - arm, y0, x1, y0, stroke)
        c.drawLine(x1, y0, x1, y0 + arm, stroke)
        c.drawLine(x0, y1 - arm, x0, y1, stroke)
        c.drawLine(x0, y1, x0 + arm, y1, stroke)
        c.drawLine(x1 - arm, y1, x1, y1, stroke)
        c.drawLine(x1, y1, x1, y1 - arm, stroke)

        paint.color = textColor
        c.drawText(PREFIX_LABEL, x0 + px, y0 + py - fm.ascent, paint)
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
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 0.44f
            letterSpacing = 0.08f
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 1.00f
            letterSpacing = 0.02f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = base * 0.54f
            letterSpacing = 0.03f
        }

        val (bw, bh) = if (cfg.showPrefix) measureViewfinderBadge(badgePaint, base) else 0f to 0f
        val tFm = titlePaint.fontMetrics
        val th = tFm.descent - tFm.ascent
        val tw = titlePaint.measureText(title)
        val sFm = subPaint.fontMetrics
        val sh = sFm.descent - sFm.ascent

        val isLight = cfg.lightTheme
        val bgCol = if (isLight) Color.rgb(252, 251, 248) else Color.rgb(16, 17, 21)
        val fgMain = if (isLight) Color.rgb(22, 23, 27) else Color.rgb(245, 246, 250)
        val fgSub = if (isLight) Color.rgb(116, 120, 130) else Color.rgb(168, 173, 184)
        val accent = if (isLight) Color.rgb(196, 108, 42) else Color.rgb(232, 168, 72)
        val hairline = if (isLight) Color.argb(28, 22, 23, 27) else Color.argb(38, 255, 255, 255)

        // ============================================================
        // 1) POLAROID — 四角拍立得白边/黑边 + 方案 B 取景器角标
        // ============================================================
        if (cfg.style == WatermarkStyle.POLAROID) {
            val side = (shortSide * 0.042f).roundToInt()
            val chinBase = (shortSide * 0.175f).roundToInt()
            val logoH = base * 0.58f
            val logoW = if (cfg.showLogo) logoH * SONY_ASPECT else 0f
            val metaTxt = buildMetaSub(entry, meta, cfg, includeExif = true)
            val mw = if (metaTxt.isNotEmpty()) subPaint.measureText(metaTxt) else 0f
            val divW = max(1.5f, base * 0.05f)
            val divGap = base * 0.36f
            val bottomRowW = (if (cfg.showLogo) logoW else 0f) +
                (if (cfg.showLogo && metaTxt.isNotEmpty()) divGap * 2f + divW else 0f) +
                mw
            val bottomRowH = max(if (cfg.showLogo) logoH else 0f, if (metaTxt.isNotEmpty()) sh else 0f)

            val gap1 = base * 0.30f
            val gap2 = base * 0.40f
            val totalH = (if (cfg.showPrefix) bh + gap1 else 0f) + th + (if (bottomRowH > 0f) gap2 + bottomRowH else 0f)
            val bottom = max(chinBase, (totalH + base * 1.9f).roundToInt())

            val cw = W + side * 2
            val ch = H + side + bottom
            val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, side.toFloat(), side.toFloat(), null)
            // 细内框线
            c.drawRect(
                side - 1f, side - 1f, (side + W).toFloat(), (side + H).toFloat(),
                Paint().apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = hairline }
            )

            titlePaint.color = fgMain
            subPaint.color = fgSub

            var y = side + H + (bottom - totalH) / 2f
            if (cfg.showPrefix) {
                drawViewfinderBadge(c, (cw - bw) / 2f, y, badgePaint, fgMain, accent, base)
                y += bh + gap1
            }
            c.drawText(title, (cw - tw) / 2f, y - tFm.ascent, titlePaint)
            y += th + gap2
            if (bottomRowW > 0f) {
                if (bottomRowW + side * 2f < cw) {
                    var bx = (cw - bottomRowW) / 2f
                    if (cfg.showLogo) {
                        drawSonyLogo(context, c, bx, y + (bottomRowH - logoH) / 2f, logoH, fgMain)
                        bx += logoW
                        if (metaTxt.isNotEmpty()) {
                            val dx = bx + divGap
                            c.drawRect(dx, y + bottomRowH * 0.16f, dx + divW, y + bottomRowH * 0.84f, Paint().apply { color = hairline })
                            bx = dx + divW + divGap
                        }
                    }
                    if (metaTxt.isNotEmpty()) {
                        c.drawText(metaTxt, bx, y + (bottomRowH - sh) / 2f - sFm.ascent, subPaint)
                    }
                } else {
                    if (cfg.showLogo) drawSonyLogo(context, c, (cw - logoW) / 2f, y, logoH, fgMain)
                }
            }
            return out
        }

        // ============================================================
        // 2) CENTERED — 居中画廊底部框
        // ============================================================
        if (cfg.style == WatermarkStyle.CENTERED) {
            val logoH = base * 0.62f
            val logoW = if (cfg.showLogo) logoH * SONY_ASPECT else 0f
            val metaTxt = buildMetaSub(entry, meta, cfg, includeExif = true)
            val mw = if (metaTxt.isNotEmpty()) subPaint.measureText(metaTxt) else 0f

            val gap1 = base * 0.36f
            val gap2 = base * 0.28f
            val gap3 = base * 0.28f
            val padY = base * 1.00f
            val totalH = (if (cfg.showLogo) logoH + gap1 else 0f) +
                (if (cfg.showPrefix) bh + gap2 else 0f) +
                th +
                (if (metaTxt.isNotEmpty()) gap3 + sh else 0f)
            val barH = (totalH + padY * 2f).roundToInt()

            val out = Bitmap.createBitmap(W, H + barH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, 0f, 0f, null)
            c.drawRect(0f, H.toFloat(), W.toFloat(), H + max(1f, base * 0.04f), Paint().apply { color = hairline })

            titlePaint.color = fgMain
            subPaint.color = fgSub

            var y = H + (barH - totalH) / 2f
            if (cfg.showLogo) {
                drawSonyLogo(context, c, (W - logoW) / 2f, y, logoH, fgMain)
                y += logoH + gap1
            }
            if (cfg.showPrefix) {
                drawViewfinderBadge(c, (W - bw) / 2f, y, badgePaint, fgMain, accent, base)
                y += bh + gap2
            }
            c.drawText(title, (W - tw) / 2f, y - tFm.ascent, titlePaint)
            if (metaTxt.isNotEmpty()) {
                y += th + gap3
                c.drawText(metaTxt, (W - mw) / 2f, y - sFm.ascent, subPaint)
            }
            return out
        }

        // ============================================================
        // 3) FRAME — 左右分栏画廊框
        // ============================================================
        if (cfg.style == WatermarkStyle.FRAME) {
            val logoH = base * 0.68f
            val logoW = if (cfg.showLogo) logoH * SONY_ASPECT else 0f
            val padX = base * 1.55f
            val padY = base * 0.95f
            val leftSub = buildMetaSub(entry, meta, cfg, includeExif = false)
            val rowGap = base * 0.24f
            val leftH = (if (cfg.showPrefix) bh + rowGap else 0f) + th + (if (leftSub.isNotEmpty()) rowGap + sh else 0f)
            val barH = max(base * 3.1f, leftH + padY * 2f).roundToInt()

            val out = Bitmap.createBitmap(W, H + barH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, 0f, 0f, null)
            c.drawRect(0f, H.toFloat(), W.toFloat(), H + max(1f, base * 0.04f), Paint().apply { color = hairline })

            val cy = H + barH / 2f
            val tx = padX

            val rightParts = mutableListOf<String>()
            if (cfg.showExif) meta.exifLine().takeIf { it.isNotBlank() }?.let { rightParts += it }
            if (cfg.showTime && meta.captureTime != null) rightParts += meta.captureTime.format(TIME_FMT)
            val rightTxt = rightParts.joinToString("   |   ")
            val rw = if (rightTxt.isNotEmpty()) subPaint.measureText(rightTxt) else 0f
            val rightH = (if (cfg.showLogo) logoH else 0f) +
                (if (cfg.showLogo && rightTxt.isNotEmpty()) base * 0.36f else 0f) +
                (if (rightTxt.isNotEmpty()) sh else 0f)
            val fitsTwoCol = (tx + max(tw, bw) + max(logoW, rw) + padX * 2.4f) < W

            titlePaint.color = fgMain
            subPaint.color = fgSub

            var ly = cy - leftH / 2f
            if (cfg.showPrefix) {
                drawViewfinderBadge(c, tx, ly, badgePaint, fgMain, accent, base)
                ly += bh + rowGap
            }
            c.drawText(title, tx, ly - tFm.ascent, titlePaint)
            ly += th + rowGap
            if (fitsTwoCol) {
                if (leftSub.isNotEmpty()) c.drawText(leftSub, tx, ly - sFm.ascent, subPaint)
                var ry = cy - rightH / 2f
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, W - padX - logoW, ry, logoH, fgMain)
                    ry += logoH + base * 0.36f
                }
                if (rightTxt.isNotEmpty()) c.drawText(rightTxt, W - padX - rw, ry - sFm.ascent, subPaint)
            } else {
                val combined = buildMetaSub(entry, meta, cfg, includeExif = true)
                if (combined.isNotEmpty()) c.drawText(combined, tx, ly - sFm.ascent, subPaint)
                if (cfg.showLogo && tx + max(tw, bw) + logoW + padX * 2f < W) {
                    drawSonyLogo(context, c, W - padX - logoW, cy - logoH / 2f, logoH, fgMain)
                }
            }
            return out
        }

        // ============================================================
        // 4) PILL / MINIMAL — 精致毛玻璃卡片 & 极简胶片印章
        // ============================================================
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val margin = shortSide * 0.034f
        val subTxt = buildMetaSub(entry, meta, cfg, includeExif = true)
        val sw = if (subTxt.isNotEmpty()) subPaint.measureText(subTxt) else 0f

        val topRowGap = base * 0.36f
        val topLogoH = base * 0.54f
        val topLogoW = if (cfg.showLogo) topLogoH * SONY_ASPECT else 0f
        val hasTop = cfg.showLogo || cfg.showPrefix
        val topH = if (hasTop) max(if (cfg.showLogo) topLogoH else 0f, bh) else 0f
        val divW = max(1.5f, base * 0.05f)
        val topW = (if (cfg.showLogo) topLogoW else 0f) +
            (if (cfg.showLogo && cfg.showPrefix) topRowGap * 2f + divW else 0f) +
            (if (cfg.showPrefix) bw else 0f)

        val rowGap = base * 0.24f
        val contentW = max(max(topW, tw), sw)
        val contentH = (if (hasTop) topH + rowGap else 0f) + th + (if (subTxt.isNotEmpty()) rowGap + sh else 0f)

        val fgO = if (isLight) Color.argb(246, 22, 24, 30) else Color.argb(248, 248, 249, 252)
        val fgSubO = if (isLight) Color.argb(215, 72, 76, 86) else Color.argb(212, 218, 222, 232)
        val divCol = if (isLight) Color.argb(72, 22, 24, 30) else Color.argb(90, 255, 255, 255)

        if (cfg.style == WatermarkStyle.PILL) {
            val padX = base * 0.92f
            val padY = base * 0.64f
            val boxW = contentW + padX * 2f
            val boxH = contentH + padY * 2f
            val x0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - boxW else margin
            val y0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - boxH else margin
            val pBg = if (isLight) Color.argb(206, 252, 251, 249) else Color.argb(168, 15, 17, 22)
            val pBd = if (isLight) Color.argb(34, 22, 24, 30) else Color.argb(46, 255, 255, 255)
            val radius = base * 0.42f

            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pBg })
            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = max(1f, base * 0.04f); color = pBd
            })

            titlePaint.color = fgO
            subPaint.color = fgSubO

            val tx = x0 + padX
            var cy = y0 + padY
            if (hasTop) {
                var hx = tx
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, hx, cy + (topH - topLogoH) / 2f, topLogoH, fgO)
                    hx += topLogoW
                    if (cfg.showPrefix) {
                        val dx = hx + topRowGap
                        c.drawRect(dx, cy + topH * 0.14f, dx + divW, cy + topH * 0.86f, Paint().apply { color = divCol })
                        hx = dx + divW + topRowGap
                    }
                }
                if (cfg.showPrefix) {
                    drawViewfinderBadge(c, hx, cy + (topH - bh) / 2f, badgePaint, fgO, accent, base)
                }
                cy += topH + rowGap
            }
            c.drawText(title, tx, cy - tFm.ascent, titlePaint)
            if (subTxt.isNotEmpty()) c.drawText(subTxt, tx, cy + th + rowGap - sFm.ascent, subPaint)
        } else {
            val alignRight = cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR
            val yTop = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - contentH else margin
            val shadowCol = if (isLight) Color.argb(150, 255, 255, 255) else Color.argb(165, 0, 0, 0)

            titlePaint.color = fgO
            titlePaint.setShadowLayer(base * 0.16f, 0f, base * 0.05f, shadowCol)
            subPaint.color = fgSubO
            subPaint.setShadowLayer(base * 0.12f, 0f, base * 0.04f, shadowCol)

            var cy = yTop
            if (hasTop) {
                var hx = if (alignRight) W - margin - topW else margin
                if (cfg.showLogo) {
                    drawSonyLogo(context, c, hx, cy + (topH - topLogoH) / 2f, topLogoH, fgO)
                    hx += topLogoW
                    if (cfg.showPrefix) {
                        val dx = hx + topRowGap
                        c.drawRect(dx, cy + topH * 0.14f, dx + divW, cy + topH * 0.86f, Paint().apply { color = divCol })
                        hx = dx + divW + topRowGap
                    }
                }
                if (cfg.showPrefix) {
                    drawViewfinderBadge(c, hx, cy + (topH - bh) / 2f, badgePaint, fgO, accent, base)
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
