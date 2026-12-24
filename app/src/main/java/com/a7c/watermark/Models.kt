package com.a7c.watermark

import android.net.Uri
import java.time.LocalDateTime

data class LookEvent(
    val ts: LocalDateTime?,
    val tsRaw: String,
    val event: String,
    val pack: String,
    val slot: Int,
    val lookName: String,
    val strength: Int,
    val c: Int = 0,
    val h: Int = 0,
    val s: Int = 0,
    val f: Int = 0,
    val sat: Int = 0
) {
    val isOff: Boolean
        get() {
            val ev = event.uppercase()
            val nm = lookName.trim().lowercase()
            return ev == "OFF" || nm in setOf("stock", "off", "原厂", "原片", "关闭") || (strength == 0 && nm == "stock")
        }

    fun tweakText(): String {
        val parts = mutableListOf<String>()
        if (c != 0) parts += "C${"%+d".format(c)}"
        if (h != 0) parts += "H${"%+d".format(h)}"
        if (s != 0) parts += "S${"%+d".format(s)}"
        if (f != 0) parts += "F${"%+d".format(f)}"
        if (sat != 0) parts += "Sat${"%+d".format(sat)}"
        return parts.joinToString(" ")
    }
}

data class PhotoMeta(
    val uri: Uri,
    val filename: String,
    val captureTime: LocalDateTime? = null,
    val camera: String = "",
    val focalLength: String = "",
    val aperture: String = "",
    val shutter: String = "",
    val iso: String = "",
    val orientation: Int = 1,
    val artistRaw: String = ""
) {
    fun exifLine(): String = listOf(camera, focalLength, aperture, shutter, iso)
        .filter { it.isNotBlank() }
        .joinToString("   ")
}

data class PhotoItem(
    val meta: PhotoMeta,
    var entry: LookEvent? = null,
    var status: String = "未匹配"
)

enum class WatermarkStyle { NONE, POLAROID, CENTERED, FRAME, PILL, MINIMAL }
enum class WatermarkPos { BR, BL, TR, TL }

data class WatermarkConfig(
    val style: WatermarkStyle = WatermarkStyle.POLAROID,
    val position: WatermarkPos = WatermarkPos.BR,
    val lightTheme: Boolean = true,
    val scale: Float = 1.0f,
    val showPrefix: Boolean = true,
    val showLogo: Boolean = true,
    val showPack: Boolean = true,
    val showSlot: Boolean = false,
    val showStrength: Boolean = true,
    val showTweaks: Boolean = true,
    val showExif: Boolean = true,
    val showTime: Boolean = false
)
