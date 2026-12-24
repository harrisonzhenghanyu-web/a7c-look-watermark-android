package com.a7c.watermark

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 严格兼容 Sony ILCE-7C ZVLOOK01 v1 (.bin) 滤镜包的解析 / 打包 / .cube 转换器。
 */
data class LutLookRecord(
    var id: String,
    var name: String,
    var revision: Int = 1,
    var gridEnabled: Boolean = false,
    var matrix: IntArray = intArrayOf(1024, 0, 0, 0, 1024, 0, 0, 0, 1024),
    var coef: IntArray = intArrayOf(0, 0, 0, 0, 128, 128, 128, 128),
    var gamma96: IntArray = LutBundle.STOCK_GAMMA96.copyOf(),
    var grid405: IntArray = IntArray(405)
)

object LutBundle {
    private val MAGIC = "ZVLOOK01".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1
    const val HDR_SIZE = 20
    const val REC_SIZE = 2156
    const val MIN_SLOTS = 1
    const val MAX_SLOTS = 18
    const val MAX_PACKS = 12

    val STOCK_GAMMA96 = intArrayOf(
        15, 30, 47, 63, 80, 97, 113, 129, 145, 160, 174, 188, 201, 214, 226, 239,
        250, 262, 273, 285, 296, 307, 318, 329, 340, 351, 361, 372, 383, 393, 403, 413,
        431, 448, 464, 479, 493, 506, 518, 531, 542, 554, 565, 577, 588, 599, 609, 620,
        640, 658, 675, 691, 706, 720, 734, 746, 758, 769, 779, 788, 797, 806, 814, 821,
        850, 877, 898, 914, 929, 942, 953, 961, 972, 982, 989, 996, 1003, 1009, 1016, 1023,
        1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023, 1023
    )

    private fun crc32(bytes: ByteArray, offset: Int, len: Int): Long {
        val c = CRC32()
        c.update(bytes, offset, len)
        return c.value and 0xFFFFFFFFL
    }

    private fun utf8Cstr(bytes: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        while (end < offset + maxLen && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun putUtf8Trunc(dst: ByteArray, offset: Int, slotLen: Int, text: String) {
        val maxBytes = slotLen - 1
        val out = ByteArray(maxBytes)
        var pos = 0
        for (ch in text) {
            val b = ch.toString().toByteArray(Charsets.UTF_8)
            if (pos + b.size > maxBytes) break
            System.arraycopy(b, 0, out, pos, b.size)
            pos += b.size
        }
        System.arraycopy(out, 0, dst, offset, maxBytes)
        dst[offset + maxBytes] = 0
    }

    fun parseBundle(blob: ByteArray): MutableList<LutLookRecord> {
        require(blob.size >= HDR_SIZE + REC_SIZE + 4) { "文件过小，不是有效的 ZVLOOK01 包" }
        val hdr = ByteBuffer.wrap(blob, 0, HDR_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val m = ByteArray(8)
        hdr.get(m)
        require(m.contentEquals(MAGIC)) { "文件头魔数不是 ZVLOOK01" }
        val ver = hdr.int
        val count = hdr.int
        val rsz = hdr.int
        require(ver == VERSION && rsz == REC_SIZE) { "不支持的版本 v$ver / 记录长度 $rsz" }
        require(count in MIN_SLOTS..MAX_SLOTS) { "槽位数量 $count 超出 1..18" }
        val bodyLen = HDR_SIZE + count * REC_SIZE
        require(blob.size == bodyLen + 4) { "文件长度不匹配（${blob.size} != ${bodyLen + 4}）" }

        val storedFcrc = ByteBuffer.wrap(blob, bodyLen, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val calcFcrc = crc32(blob, 0, bodyLen)
        require(storedFcrc == calcFcrc) { "文件 CRC32 校验失败" }

        val list = mutableListOf<LutLookRecord>()
        for (i in 0 until count) {
            val off = HDR_SIZE + i * REC_SIZE
            val id = utf8Cstr(blob, off, 32)
            val name = utf8Cstr(blob, off + 32, 64)
            val bb = ByteBuffer.wrap(blob, off + 96, REC_SIZE - 96).order(ByteOrder.LITTLE_ENDIAN)
            val rev = bb.int
            val hasGrid = bb.int != 0
            bb.int // pad
            bb.int // 0xA00

            val mat = IntArray(9) { bb.short.toInt() }
            bb.short // 2-byte pad
            val coef = IntArray(8) { bb.short.toInt() }
            val gamma = IntArray(96) { bb.int }
            val grid = IntArray(405) { bb.int }
            list += LutLookRecord(id.ifBlank { "look-${i + 1}" }, name.ifBlank { "Look ${i + 1}" }, rev, hasGrid, mat, coef, gamma, grid)
        }
        return list
    }

    fun packBundle(looks: List<LutLookRecord>): ByteArray {
        require(looks.size in MIN_SLOTS..MAX_SLOTS) { "单包滤镜数量必须在 1～18 款之间（当前 ${looks.size}）" }
        val bodyLen = HDR_SIZE + looks.size * REC_SIZE
        val out = ByteArray(bodyLen + 4)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(MAGIC)
        bb.putInt(VERSION)
        bb.putInt(looks.size)
        bb.putInt(REC_SIZE)

        val usedIds = HashSet<String>()
        for ((idx, rec) in looks.withIndex()) {
            var uid = rec.id.replace(Regex("[^A-Za-z0-9_-]"), "-").trim('-').take(28).ifBlank { "look-${idx + 1}" }
            var suffix = 1
            while (!usedIds.add(uid)) {
                uid = "${uid.take(24)}-$suffix"
                suffix++
            }
            val off = HDR_SIZE + idx * REC_SIZE
            putUtf8Trunc(out, off, 32, uid)
            putUtf8Trunc(out, off + 32, 64, rec.name.trim().ifBlank { "Look ${idx + 1}" })

            val rb = ByteBuffer.wrap(out, off + 96, REC_SIZE - 96).order(ByteOrder.LITTLE_ENDIAN)
            rb.putInt(if (rec.revision > 0) rec.revision else 1)
            rb.putInt(if (rec.gridEnabled) 1 else 0)
            rb.putInt(0)
            rb.putInt(0xA00)
            for (v in 0 until 9) rb.putShort(rec.matrix[v].coerceIn(-4096, 4096).toShort())
            rb.putShort(0)
            for (v in 0 until 8) {
                val lo = if (v < 4) -256 else 0
                rb.putShort(rec.coef[v].coerceIn(lo, 255).toShort())
            }
            var prev = 0
            for (v in 0 until 96) {
                val gv = rec.gamma96[v].coerceIn(prev, 1023)
                rb.putInt(gv)
                prev = gv
            }
            for (v in 0 until 405) rb.putInt(rec.grid405[v] and 0x007F7F7F)

            val rcrc = crc32(out, off, REC_SIZE - 4)
            rb.putInt(rcrc.toInt())
        }
        val fcrc = crc32(out, 0, bodyLen)
        ByteBuffer.wrap(out, bodyLen, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(fcrc.toInt())
        return out
    }

    /** 解析 3D .cube 文件并快速拟合生成机内 LutLookRecord。 */
    fun convertCubeToLook(cubeText: String, displayName: String): LutLookRecord {
        var size = 0
        val dmin = doubleArrayOf(0.0, 0.0, 0.0)
        val dmax = doubleArrayOf(1.0, 1.0, 1.0)
        val entries = ArrayList<DoubleArray>()

        for (raw in cubeText.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val toks = line.split(Regex("\\s+"))
            when (toks[0].uppercase()) {
                "TITLE" -> continue
                "LUT_3D_SIZE" -> size = toks.getOrNull(1)?.toIntOrNull() ?: 0
                "LUT_1D_SIZE" -> throw IllegalArgumentException("暂不支持 1D .cube，请导入 3D .cube LUT")
                "DOMAIN_MIN" -> if (toks.size == 4) for (i in 0..2) dmin[i] = toks[i + 1].toDoubleOrNull() ?: 0.0
                "DOMAIN_MAX" -> if (toks.size == 4) for (i in 0..2) dmax[i] = toks[i + 1].toDoubleOrNull() ?: 1.0
                else -> if (toks.size == 3) {
                    val r = toks[0].toDoubleOrNull()
                    val g = toks[1].toDoubleOrNull()
                    val b = toks[2].toDoubleOrNull()
                    if (r != null && g != null && b != null) entries += doubleArrayOf(r, g, b)
                }
            }
        }
        require(size >= 2) { "未找到有效的 LUT_3D_SIZE" }
        require(entries.size == size * size * size) { ".cube 条目数 (${entries.size}) 与 ${size}^3 不符" }

        fun evalCube(r: Double, g: Double, b: Double): DoubleArray {
            fun norm(v: Double, lo: Double, hi: Double): Double {
                val span = if (abs(hi - lo) > 1e-9) hi - lo else 1.0
                return ((v - lo) / span).coerceIn(0.0, 1.0) * (size - 1)
            }
            val fr = norm(r, dmin[0], dmax[0])
            val fg = norm(g, dmin[1], dmax[1])
            val fb = norm(b, dmin[2], dmax[2])
            val r0 = fr.toInt().coerceAtMost(size - 2)
            val g0 = fg.toInt().coerceAtMost(size - 2)
            val b0 = fb.toInt().coerceAtMost(size - 2)
            val dr = fr - r0; val dg = fg - g0; val db = fb - b0
            fun at(ri: Int, gi: Int, bi: Int) = entries[(bi * size + gi) * size + ri]
            val out = DoubleArray(3)
            for (c in 0..2) {
                val c00 = at(r0, g0, b0)[c] * (1 - dr) + at(r0 + 1, g0, b0)[c] * dr
                val c10 = at(r0, g0 + 1, b0)[c] * (1 - dr) + at(r0 + 1, g0 + 1, b0)[c] * dr
                val c01 = at(r0, g0, b0 + 1)[c] * (1 - dr) + at(r0 + 1, g0, b0 + 1)[c] * dr
                val c11 = at(r0, g0 + 1, b0 + 1)[c] * (1 - dr) + at(r0 + 1, g0 + 1, b0 + 1)[c] * dr
                val c0 = c00 * (1 - dg) + c10 * dg
                val c1 = c01 * (1 - dg) + c11 * dg
                out[c] = (c0 * (1 - db) + c1 * db).coerceIn(0.0, 1.0)
            }
            return out
        }

        // 1. 拟合单调 96 点中性灰阶曲线
        val gamma = IntArray(96)
        var prev = 0
        for (i in 0 until 96) {
            val t = STOCK_GAMMA96[i] / 1023.0
            val o = evalCube(t, t, t)
            val luma = 0.2126 * o[0] + 0.7152 * o[1] + 0.0722 * o[2]
            val gv = (luma * 1023.0).roundToInt().coerceIn(prev, 1023)
            gamma[i] = gv
            prev = gv
        }

        // 2. 岭回归最小二乘拟合 3x3 色彩矩阵
        val xtx = Array(3) { DoubleArray(3) }
        val xty = Array(3) { DoubleArray(3) }
        val pts = doubleArrayOf(0.15, 0.38, 0.62, 0.85)
        for (r in pts) for (g in pts) for (b in pts) {
            val vec = doubleArrayOf(r, g, b)
            val o = evalCube(r, g, b)
            for (i in 0..2) {
                for (j in 0..2) {
                    xtx[i][j] += vec[i] * vec[j]
                    xty[i][j] += vec[i] * o[j]
                }
            }
        }
        val ridge = 0.05
        for (i in 0..2) {
            xtx[i][i] += ridge
            xty[i][i] += ridge
        }

        fun solve3(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
            val m = Array(3) { r -> doubleArrayOf(a[r][0], a[r][1], a[r][2], b[r]) }
            for (col in 0..2) {
                var piv = col
                for (r in col + 1..2) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
                val tmp = m[col]; m[col] = m[piv]; m[piv] = tmp
                if (abs(m[col][col]) < 1e-12) return DoubleArray(3) { if (it == col) 1.0 else 0.0 }
                val inv = 1.0 / m[col][col]
                for (j in col..3) m[col][j] *= inv
                for (r in 0..2) {
                    if (r == col) continue
                    val f = m[r][col]
                    for (j in col..3) m[r][j] -= f * m[col][j]
                }
            }
            return doubleArrayOf(m[0][3], m[1][3], m[2][3])
        }

        val mat = IntArray(9)
        for (row in 0..2) {
            val col = doubleArrayOf(xty[0][row], xty[1][row], xty[2][row])
            val w = solve3(xtx, col)
            for (k in 0..2) mat[row * 3 + k] = (w[k] * 1024.0).roundToInt().coerceIn(-4096, 4096)
        }

        val slug = displayName.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').take(28).ifBlank { "cube-look" }
        return LutLookRecord(
            id = slug,
            name = displayName.trim().take(31).ifBlank { "Cube Look" },
            revision = 1,
            gridEnabled = false,
            matrix = mat,
            coef = intArrayOf(0, 0, 0, 0, 128, 128, 128, 128),
            gamma96 = gamma,
            grid405 = IntArray(405)
        )
    }
}
