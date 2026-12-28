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
    private const val SONY_ASPECT = 5.6f // viewport 560 x 100
    private var cachedLogoBmp: Bitmap? = null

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

    private fun getA7CLogo(context: Context): Bitmap? {
        cachedLogoBmp?.let { if (!it.isRecycled) return it }
        return try {
            BitmapFactory.decodeResource(context.resources, R.drawable.logo_a7c)?.also {
                cachedLogoBmp = it
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun a7cLogoWidth(context: Context, height: Float): Float {
        val bmp = getA7CLogo(context) ?: return 0f
        return height * (bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f))
    }

    private fun drawA7CLogo(context: Context, c: Canvas, left: Float, top: Float, height: Float, color: Int): Float {
        val bmp = getA7CLogo(context) ?: return 0f
        val w = height * (bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
        }
        val dst = RectF(left, top, left + w, top + height)
        c.drawBitmap(bmp, null, dst, paint)
        return w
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

    /** 1. 滤镜名称（主视觉） */
    private fun buildLookOnly(entry: LookEvent?, cfg: WatermarkConfig): String {
        if (entry == null) return "未标注滤镜"
        if (entry.isOff) return "Standard 原片"
        val base = entry.lookName.ifBlank { "未知滤镜" }
        return if (cfg.showSlot && entry.slot > 0) "#%02d %s".format(entry.slot, base) else base
    }

    /** 2. 滤镜包（次视觉） */
    private fun buildPackOnly(entry: LookEvent?, cfg: WatermarkConfig): String {
        if (entry == null || entry.isOff || !cfg.showPack) return ""
        return entry.pack.trim()
    }

    /** 3. 各项参数（光圈/快门/ISO/焦段 + 可选强度/微调/时间） */
    private fun buildParamsLine(entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig): String {
        val subs = mutableListOf<String>()
        if (cfg.showExif) meta.exifLine().takeIf { it.isNotBlank() }?.let { subs += it }
        if (entry != null && !entry.isOff) {
            if (cfg.showStrength && entry.strength > 0 && entry.strength != 100) subs += "强度 ${entry.strength}%"
            if (cfg.showTweaks) entry.tweakText().takeIf { it.isNotBlank() }?.let { subs += it }
        }
        if (cfg.showTime && meta.captureTime != null) subs += meta.captureTime.format(TIME_FMT)
        return subs.joinToString("   ")
    }

    /** 4. 精致落款测量：SONY | A7C Look Picker 艺术字 */
    private fun measureBrandRow(context: Context, base: Float, cfg: WatermarkConfig): Triple<Float, Float, Float> {
        val sonyH = base * 0.36f
        val sonyW = if (cfg.showLogo) sonyH * SONY_ASPECT else 0f
        val artH = base * 1.15f
        val artW = if (cfg.showPrefix) a7cLogoWidth(context, artH) else 0f
        val gap = if (cfg.showLogo && cfg.showPrefix && artW > 0f) base * 0.28f else 0f
        val divW = if (gap > 0f) max(1.5f, base * 0.045f) else 0f
        val totalW = sonyW + (if (gap > 0f) gap * 2f + divW else 0f) + artW
        val totalH = max(if (cfg.showLogo) sonyH else 0f, if (cfg.showPrefix && artW > 0f) artH else 0f)
        return Triple(totalW, totalH, sonyH)
    }

    private fun drawBrandRow(
        context: Context,
        c: Canvas,
        left: Float,
        centerY: Float,
        base: Float,
        cfg: WatermarkConfig,
        color: Int,
        divColor: Int
    ) {
        val sonyH = base * 0.36f
        val sonyW = if (cfg.showLogo) sonyH * SONY_ASPECT else 0f
        val artH = base * 1.15f
        val artW = if (cfg.showPrefix) a7cLogoWidth(context, artH) else 0f
        val gap = if (cfg.showLogo && cfg.showPrefix && artW > 0f) base * 0.28f else 0f
        val divW = if (gap > 0f) max(1.5f, base * 0.045f) else 0f

        var x = left
        if (cfg.showLogo) {
            drawSonyLogo(context, c, x, centerY - sonyH / 2f, sonyH, color)
            x += sonyW
            if (gap > 0f) {
                val dx = x + gap
                c.drawRect(dx, centerY - sonyH * 0.7f, dx + divW, centerY + sonyH * 0.7f, Paint().apply { this.color = divColor })
                x = dx + divW + gap
            }
        }
        if (cfg.showPrefix && artW > 0f) {
            drawA7CLogo(context, c, x, centerY - artH / 2f, artH, color)
        }
    }

    fun render(context: Context, src: Bitmap, entry: LookEvent?, meta: PhotoMeta, cfg: WatermarkConfig): Bitmap {
        if (cfg.style == WatermarkStyle.NONE) {
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }

        val W = src.width
        val H = src.height
        val shortSide = min(W, H).toFloat()
        val base = max(14f, shortSide * 0.025f * cfg.scale)

        val lookName = buildLookOnly(entry, cfg)
        val packName = buildPackOnly(entry, cfg)
        val paramsLine = buildParamsLine(entry, meta, cfg)

        // 1. 滤镜名称（最大主视觉）
        val lookPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 1.48f
            letterSpacing = 0.01f
        }
        // 2. 滤镜包（次视觉）
        val packPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = base * 0.62f
            letterSpacing = 0.02f
        }
        // 3. 各项参数
        val paramPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = base * 0.58f
            letterSpacing = 0.02f
        }

        val isLight = cfg.lightTheme
        val bgCol = if (isLight) Color.rgb(252, 251, 248) else Color.rgb(20, 20, 18)
        val fgMain = if (isLight) Color.rgb(22, 22, 20) else Color.rgb(245, 243, 238)
        val fgSub = if (isLight) Color.rgb(104, 102, 95) else Color.rgb(176, 172, 162)
        val fgBrand = if (isLight) Color.rgb(122, 118, 110) else Color.rgb(196, 192, 182)
        val green = Color.rgb(17, 163, 88)
        val greenSoft = if (isLight) Color.rgb(224, 242, 231) else Color.argb(46, 17, 163, 88)
        val hairline = if (isLight) Color.argb(30, 22, 22, 20) else Color.argb(42, 255, 255, 255)

        val lFm = lookPaint.fontMetrics
        val lh = lFm.descent - lFm.ascent
        val lw = lookPaint.measureText(lookName)

        val pFm = packPaint.fontMetrics
        val ph = pFm.descent - pFm.ascent
        val pw = if (packName.isNotEmpty()) packPaint.measureText(packName) else 0f

        val mFm = paramPaint.fontMetrics
        val mh = mFm.descent - mFm.ascent
        val mw = if (paramsLine.isNotEmpty()) paramPaint.measureText(paramsLine) else 0f

        val (brandW, brandH, _) = measureBrandRow(context, base, cfg)
        val hasBrand = brandW > 0f

        // ============================================================
        // 1) POLAROID — 方案 B · 拍立得居中收藏卡（1 → 2 → 3 → 4 竖排）
        // ============================================================
        if (cfg.style == WatermarkStyle.POLAROID) {
            val side = (shortSide * 0.044f).roundToInt()
            val gap1 = base * 0.34f
            val gap2 = base * 0.34f
            val gap3 = base * 0.36f
            val totalH = lh +
                (if (packName.isNotEmpty()) gap1 + ph else 0f) +
                (if (paramsLine.isNotEmpty()) gap2 + mh else 0f) +
                (if (hasBrand) gap3 + brandH else 0f)
            val bottom = max((shortSide * 0.21f).roundToInt(), (totalH + base * 2.1f).roundToInt())

            val cw = W + side * 2
            val ch = H + side + bottom
            val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, side.toFloat(), side.toFloat(), null)
            c.drawRect(
                side - 1f, side - 1f, (side + W).toFloat(), (side + H).toFloat(),
                Paint().apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = hairline }
            )

            lookPaint.color = fgMain
            packPaint.color = green
            paramPaint.color = fgSub

            var y = side + H + (bottom - totalH) / 2f
            c.drawText(lookName, (cw - lw) / 2f, y - lFm.ascent, lookPaint)
            y += lh

            if (packName.isNotEmpty()) {
                y += gap1
                val packDecor = "—  $packName  —"
                val pdw = packPaint.measureText(packDecor)
                c.drawText(packDecor, (cw - pdw) / 2f, y - pFm.ascent, packPaint)
                y += ph
            }
            if (paramsLine.isNotEmpty()) {
                y += gap2
                c.drawText(paramsLine, (cw - mw) / 2f, y - mFm.ascent, paramPaint)
                y += mh
            }
            if (hasBrand) {
                y += gap3
                drawBrandRow(context, c, (cw - brandW) / 2f, y + brandH / 2f, base, cfg, fgBrand, hairline)
            }
            return out
        }

        // ============================================================
        // 2) CENTERED — 极简居中白框/黑框（1 → 2 → 3 → 4 竖排）
        // ============================================================
        if (cfg.style == WatermarkStyle.CENTERED) {
            val gap1 = base * 0.30f
            val gap2 = base * 0.28f
            val gap3 = base * 0.32f
            val padY = base * 1.05f
            val totalH = lh +
                (if (packName.isNotEmpty()) gap1 + ph else 0f) +
                (if (paramsLine.isNotEmpty()) gap2 + mh else 0f) +
                (if (hasBrand) gap3 + brandH else 0f)
            val barH = (totalH + padY * 2f).roundToInt()

            val out = Bitmap.createBitmap(W, H + barH, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, 0f, 0f, null)
            c.drawRect(0f, H.toFloat(), W.toFloat(), H + max(1f, base * 0.04f), Paint().apply { color = hairline })

            lookPaint.color = fgMain
            packPaint.color = green
            paramPaint.color = fgSub

            var y = H + (barH - totalH) / 2f
            c.drawText(lookName, (W - lw) / 2f, y - lFm.ascent, lookPaint)
            y += lh
            if (packName.isNotEmpty()) {
                y += gap1
                c.drawText(packName, (W - pw) / 2f, y - pFm.ascent, packPaint)
                y += ph
            }
            if (paramsLine.isNotEmpty()) {
                y += gap2
                c.drawText(paramsLine, (W - mw) / 2f, y - mFm.ascent, paramPaint)
                y += mh
            }
            if (hasBrand) {
                y += gap3
                drawBrandRow(context, c, (W - brandW) / 2f, y + brandH / 2f, base, cfg, fgBrand, hairline)
            }
            return out
        }

        // ============================================================
        // 3) FRAME — 方案 A（浅色：经典白底画廊栏） / 方案 C（深色：暗夜电影边栏）
        // ============================================================
        if (cfg.style == WatermarkStyle.FRAME) {
            val side = if (isLight) 0 else (shortSide * 0.022f).roundToInt()
            val padX = base * 1.45f
            val padY = base * 0.95f
            val pillPadX = base * 0.55f
            val pillPadY = base * 0.22f
            val pillH = if (packName.isNotEmpty()) ph + pillPadY * 2f else 0f
            val pillW = if (packName.isNotEmpty()) pw + pillPadX * 2f else 0f
            val leftGap = base * 0.30f
            val leftH = lh + (if (pillH > 0f) leftGap + pillH else 0f)

            val rightGap = base * 0.32f
            val rightH = (if (paramsLine.isNotEmpty()) mh else 0f) +
                (if (paramsLine.isNotEmpty() && hasBrand) rightGap else 0f) +
                (if (hasBrand) brandH else 0f)

            val contentH = max(leftH, rightH)
            val barH = max(base * 3.8f, contentH + padY * 2f).roundToInt()
            val cw = W + side * 2
            val ch = H + side + barH

            val out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.drawColor(bgCol)
            c.drawBitmap(src, side.toFloat(), side.toFloat(), null)
            if (isLight) {
                c.drawRect(0f, H.toFloat(), cw.toFloat(), H + max(1f, base * 0.04f), Paint().apply { color = hairline })
            }

            val cy = side + H + barH / 2f
            val tx = side + padX

            // Left column: 1. 滤镜名 + 2. 滤镜包（浅色用柔和绿胶囊，深色用绿点+副字）
            lookPaint.color = fgMain
            var ly = cy - leftH / 2f
            var nameX = tx
            if (!isLight) {
                val dotR = base * 0.20f
                c.drawCircle(tx + dotR, ly + lh * 0.54f, dotR, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green })
                nameX = tx + dotR * 2f + base * 0.38f
            }
            c.drawText(lookName, nameX, ly - lFm.ascent, lookPaint)
            ly += lh + leftGap

            if (packName.isNotEmpty()) {
                if (isLight) {
                    val pr = RectF(tx, ly, tx + pillW, ly + pillH)
                    c.drawRoundRect(pr, pillH / 2f, pillH / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = greenSoft })
                    packPaint.color = green
                    c.drawText(packName, tx + pillPadX, ly + pillPadY - pFm.ascent, packPaint)
                } else {
                    packPaint.color = fgSub
                    c.drawText(packName, nameX, ly + pillPadY - pFm.ascent, packPaint)
                }
            }

            // Right column: 3. 拍摄参数 + 4. SONY | A7C Look Picker 艺术字
            val rightEdge = cw - side - padX
            val fitsTwoCol = (nameX + lw + max(mw, brandW) + padX * 1.4f) < rightEdge

            if (fitsTwoCol) {
                var ry = cy - rightH / 2f
                if (paramsLine.isNotEmpty()) {
                    paramPaint.color = if (isLight) fgMain else Color.rgb(235, 232, 224)
                    c.drawText(paramsLine, rightEdge - mw, ry - mFm.ascent, paramPaint)
                    ry += mh + rightGap * 0.5f
                    if (hasBrand) {
                        c.drawLine(
                            rightEdge - max(mw, brandW),
                            ry,
                            rightEdge,
                            ry,
                            Paint().apply { color = hairline; strokeWidth = max(1f, base * 0.035f) }
                        )
                        ry += rightGap * 0.5f
                    }
                }
                if (hasBrand) {
                    drawBrandRow(context, c, rightEdge - brandW, ry + brandH / 2f, base, cfg, fgBrand, hairline)
                }
            } else {
                // Narrow photo fallback: keep logo neat on the bottom right without overlapping
                if (hasBrand) {
                    drawBrandRow(context, c, rightEdge - brandW, cy + leftH * 0.25f, base * 0.9f, cfg, fgBrand, hairline)
                }
            }
            return out
        }

        // ============================================================
        // 4) PILL / MINIMAL — 角标叠加 & 极简印章（1 → 2 → 3 → 4）
        // ============================================================
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val margin = shortSide * 0.034f

        val fgO = if (isLight) Color.argb(246, 22, 22, 20) else Color.argb(248, 248, 249, 252)
        val fgSubO = if (isLight) Color.argb(215, 72, 76, 86) else Color.argb(212, 218, 222, 232)
        val divCol = if (isLight) Color.argb(72, 22, 22, 20) else Color.argb(90, 255, 255, 255)

        val rowGap = base * 0.22f
        val contentW = max(max(lw, pw), max(mw, brandW))
        val contentH = lh +
            (if (packName.isNotEmpty()) rowGap + ph else 0f) +
            (if (paramsLine.isNotEmpty()) rowGap + mh else 0f) +
            (if (hasBrand) rowGap + brandH else 0f)

        if (cfg.style == WatermarkStyle.PILL) {
            val padX = base * 0.92f
            val padY = base * 0.68f
            val boxW = contentW + padX * 2f
            val boxH = contentH + padY * 2f
            val x0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR) W - margin - boxW else margin
            val y0 = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - boxH else margin
            val pBg = if (isLight) Color.argb(212, 252, 251, 248) else Color.argb(176, 18, 18, 16)
            val pBd = if (isLight) Color.argb(34, 22, 22, 20) else Color.argb(46, 255, 255, 255)
            val radius = base * 0.44f

            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pBg })
            c.drawRoundRect(x0, y0, x0 + boxW, y0 + boxH, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = max(1f, base * 0.04f); color = pBd
            })

            lookPaint.color = fgO
            packPaint.color = green
            paramPaint.color = fgSubO

            val tx = x0 + padX
            var cy = y0 + padY
            c.drawText(lookName, tx, cy - lFm.ascent, lookPaint)
            cy += lh
            if (packName.isNotEmpty()) {
                cy += rowGap
                c.drawText(packName, tx, cy - pFm.ascent, packPaint)
                cy += ph
            }
            if (paramsLine.isNotEmpty()) {
                cy += rowGap
                c.drawText(paramsLine, tx, cy - mFm.ascent, paramPaint)
                cy += mh
            }
            if (hasBrand) {
                cy += rowGap
                drawBrandRow(context, c, tx, cy + brandH / 2f, base * 0.9f, cfg, fgSubO, divCol)
            }
        } else {
            val alignRight = cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.TR
            val yTop = if (cfg.position == WatermarkPos.BR || cfg.position == WatermarkPos.BL) H - margin - contentH else margin
            val shadowCol = if (isLight) Color.argb(150, 255, 255, 255) else Color.argb(165, 0, 0, 0)

            lookPaint.color = fgO
            lookPaint.setShadowLayer(base * 0.16f, 0f, base * 0.05f, shadowCol)
            packPaint.color = if (isLight) green else Color.rgb(110, 224, 158)
            packPaint.setShadowLayer(base * 0.12f, 0f, base * 0.04f, shadowCol)
            paramPaint.color = fgSubO
            paramPaint.setShadowLayer(base * 0.12f, 0f, base * 0.04f, shadowCol)

            var cy = yTop
            c.drawText(lookName, if (alignRight) W - margin - lw else margin, cy - lFm.ascent, lookPaint)
            cy += lh
            if (packName.isNotEmpty()) {
                cy += rowGap
                c.drawText(packName, if (alignRight) W - margin - pw else margin, cy - pFm.ascent, packPaint)
                cy += ph
            }
            if (paramsLine.isNotEmpty()) {
                cy += rowGap
                c.drawText(paramsLine, if (alignRight) W - margin - mw else margin, cy - mFm.ascent, paramPaint)
                cy += mh
            }
            if (hasBrand) {
                cy += rowGap
                drawBrandRow(context, c, if (alignRight) W - margin - brandW else margin, cy + brandH / 2f, base * 0.9f, cfg, fgSubO, divCol)
            }
        }
        return out
    }
}
