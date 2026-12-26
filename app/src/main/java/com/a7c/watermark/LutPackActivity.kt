package com.a7c.watermark

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityLutPackBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class LutPackActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLutPackBinding
    private var wifiMode: Boolean = false
    private var packUri: Uri? = null
    private var packName: String = "pack.bin"
    private val looks = mutableListOf<LutLookRecord>()

    private val pickCube = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) addCubeFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLutPackBinding.inflate(layoutInflater)
        setContentView(binding.root)

        wifiMode = intent.getBooleanExtra("wifi_mode", false)
        packUri = intent.getStringExtra("pack_uri")?.let { Uri.parse(it) }
        packName = intent.getStringExtra("pack_name") ?: "pack.bin"
        binding.tvPackTitle.text = packName
        binding.btnSavePack.text = if (wifiMode) "保存写回相机" else "保存写回 .bin"

        binding.tvPackTitle.setOnClickListener {
            Haptics.tap(it)
            showRenameCurrentPackDialog()
        }
        binding.btnBack.setOnClickListener { Haptics.tap(it); finish() }
        binding.btnAddCube.setOnClickListener {
            Haptics.tap(it)
            if (looks.size >= LutBundle.MAX_SLOTS) {
                Toast.makeText(this, "单包已达上限 18 款，请先删掉一款再添加", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickCube.launch(arrayOf("*/*"))
        }
        binding.btnSavePack.setOnClickListener { Haptics.confirm(it); savePack() }

        loadPack()
    }

    private fun encName(name: String): String = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    private fun showRenameCurrentPackDialog() {
        val base = packName.removeSuffix(".bin").removeSuffix(".BIN")
        val et = EditText(this).apply {
            setText(base)
            setSelection(base.length)
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名 .bin 滤镜包")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                var nn = et.text.toString().trim()
                if (nn.isEmpty()) return@setPositiveButton
                if (!nn.endsWith(".bin", ignoreCase = true)) nn += ".bin"
                if (nn == packName) return@setPositiveButton
                val oldName = packName
                val host = AppState.getWifiHost(this)
                lifecycleScope.launch {
                    val (ok, msg) = withContext(Dispatchers.IO) {
                        try {
                            if (wifiMode) {
                                val blob = LutBundle.packBundle(looks)
                                val uc = (URL("$host/api/pack?name=${encName(nn)}").openConnection() as HttpURLConnection).apply {
                                    requestMethod = "POST"
                                    doOutput = true
                                    connectTimeout = 5000
                                    readTimeout = 15000
                                    setFixedLengthStreamingMode(blob.size)
                                    setRequestProperty("Content-Type", "application/octet-stream")
                                }
                                uc.outputStream.use { it.write(blob) }
                                val code = uc.responseCode
                                uc.disconnect()
                                if (code != 200) return@withContext false to "写入新包失败 HTTP $code"
                                val dc = (URL("$host/api/pack?name=${encName(oldName)}").openConnection() as HttpURLConnection).apply {
                                    requestMethod = "DELETE"
                                    connectTimeout = 4000
                                    readTimeout = 6000
                                }
                                dc.responseCode
                                dc.disconnect()
                                true to "已重命名为 $nn"
                            } else {
                                val uri = packUri ?: return@withContext false to "未指定文件"
                                val doc = DocumentFile.fromSingleUri(this@LutPackActivity, uri)
                                if (doc?.renameTo(nn) == true) true to "已重命名为 $nn" else false to "重命名失败"
                            }
                        } catch (e: Exception) {
                            false to "重命名失败：${e.message}"
                        }
                    }
                    if (ok) {
                        packName = nn
                        binding.tvPackTitle.text = nn
                    }
                    Toast.makeText(this@LutPackActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun loadPack() {
        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val bytes = if (wifiMode) {
                        val enc = encName(packName)
                        val conn = (URL("$host/api/pack?name=$enc").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 10000
                        }
                        if (conn.responseCode != 200) {
                            val code = conn.responseCode
                            conn.disconnect()
                            return@withContext null to "读取失败 HTTP $code"
                        }
                        conn.inputStream.use { it.readBytes() }.also { conn.disconnect() }
                    } else {
                        val uri = packUri ?: return@withContext null to "未指定 .bin 文件"
                        contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: return@withContext null to "无法读取 .bin 文件"
                    }
                    LutBundle.parseBundle(bytes) to null
                } catch (e: Exception) {
                    null to "解析失败：${e.message}"
                }
            }
            if (res.first != null) {
                looks.clear()
                looks.addAll(res.first!!)
                renderLookList()
            } else {
                Toast.makeText(this@LutPackActivity, res.second ?: "未知错误", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showRenameLookDialog(lk: LutLookRecord) {
        val et = EditText(this).apply {
            setText(lk.name)
            setSelection(lk.name.length)
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名滤镜")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                val nn = et.text.toString().trim()
                if (nn.isNotEmpty()) {
                    lk.name = nn
                    renderLookList()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun makeActionPill(label: String, bgRes: Int, textColor: String, enabled: Boolean = true, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (enabled) textColor else "#B8B4AA"))
            setBackgroundResource(bgRes)
            setPadding(0, 18, 0, 18)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 10
            }
            isEnabled = enabled
            setOnClickListener {
                Haptics.tap(this)
                onClick()
            }
        }
    }

    private fun renderLookList() {
        binding.llLookList.removeAllViews()
        binding.tvSlotCount.text = "${looks.size} / ${LutBundle.MAX_SLOTS}"

        for ((idx, lk) in looks.withIndex()) {
            // Spacious 2-row card so every button is big, clear, and easy to tap
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card_white_16)
                setPadding(24, 22, 24, 20)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }

            // Row 1: Slot badge + Full bold look name (tap name to rename!)
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvSlot = TextView(this).apply {
                text = "#%02d".format(idx + 1)
                textSize = 12f
                setTextColor(Color.parseColor("#68665F"))
                setBackgroundResource(R.drawable.bg_pill_alt)
                setPadding(16, 8, 16, 8)
            }
            topRow.addView(tvSlot)

            val tvName = TextView(this).apply {
                text = lk.name
                textSize = 17f
                setTextColor(Color.parseColor("#161614"))
                setPadding(20, 4, 8, 4)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    Haptics.tap(this)
                    showRenameLookDialog(lk)
                }
            }
            topRow.addView(tvName)
            card.addView(topRow)

            // Row 2: 4 spacious action pills
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 18 }
            }
            btnRow.addView(makeActionPill("↑ 上移", R.drawable.bg_pill_alt, "#161614", idx > 0) {
                val tmp = looks[idx - 1]; looks[idx - 1] = looks[idx]; looks[idx] = tmp
                renderLookList()
            })
            btnRow.addView(makeActionPill("↓ 下移", R.drawable.bg_pill_alt, "#161614", idx < looks.size - 1) {
                val tmp = looks[idx + 1]; looks[idx + 1] = looks[idx]; looks[idx] = tmp
                renderLookList()
            })
            btnRow.addView(makeActionPill("改名", R.drawable.bg_pill_green_soft, "#11A358", true) {
                showRenameLookDialog(lk)
            })
            val delPill = makeActionPill("删除", R.drawable.bg_pill_alt, "#D64844", true) {
                if (looks.size <= 1) {
                    Toast.makeText(this@LutPackActivity, "至少保留 1 款滤镜；删除整包请返回上一页", Toast.LENGTH_SHORT).show()
                    return@makeActionPill
                }
                looks.removeAt(idx)
                renderLookList()
            }
            (delPill.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            btnRow.addView(delPill)

            card.addView(btnRow)
            binding.llLookList.addView(card)
        }

        val left = LutBundle.MAX_SLOTS - looks.size
        if (left > 0) {
            val addCard = TextView(this).apply {
                text = "+ 从手机选择 .cube 文件添加\n（自动转为 ZVLOOK01 · 还剩 $left 个空位）"
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(Color.parseColor("#11A358"))
                setBackgroundResource(R.drawable.bg_pill_green_soft)
                setPadding(24, 40, 24, 40)
                setOnClickListener {
                    Haptics.tap(this)
                    pickCube.launch(arrayOf("*/*"))
                }
            }
            binding.llLookList.addView(addCard)
        }
    }

    private fun addCubeFile(uri: Uri) {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val txt = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: return@withContext null to "无法读取 .cube 文件"
                    val doc = DocumentFile.fromSingleUri(this@LutPackActivity, uri)
                    val base = (doc?.name ?: "CubeLook").substringBeforeLast('.')
                    LutBundle.convertCubeToLook(txt, base) to null
                } catch (e: Exception) {
                    null to "转换失败：${e.message}"
                }
            }
            if (res.first != null) {
                looks.add(res.first!!)
                renderLookList()
                Toast.makeText(this@LutPackActivity, "已添加「${res.first!!.name}」，记得点底部「保存」", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@LutPackActivity, res.second ?: "转换失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun savePack() {
        if (looks.isEmpty()) {
            Toast.makeText(this, "单包至少需要 1 款滤镜", Toast.LENGTH_SHORT).show()
            return
        }
        val host = AppState.getWifiHost(this)
        binding.btnSavePack.isEnabled = false
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val blob = LutBundle.packBundle(looks)
                    if (wifiMode) {
                        val enc = encName(packName)
                        val conn = (URL("$host/api/pack?name=$enc").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 5000
                            readTimeout = 15000
                            setFixedLengthStreamingMode(blob.size)
                            setRequestProperty("Content-Type", "application/octet-stream")
                        }
                        conn.outputStream.use { it.write(blob) }
                        val code = conn.responseCode
                        conn.disconnect()
                        if (code == 200) {
                            "已无线写回相机！共 ${looks.size} 款滤镜（${blob.size / 1024} KB）"
                        } else {
                            "写回失败 HTTP $code"
                        }
                    } else {
                        val uri = packUri ?: return@withContext "未指定 .bin 文件"
                        contentResolver.openOutputStream(uri, "wt")?.use { out ->
                            out.write(blob)
                        } ?: return@withContext "无法写入文件"
                        "保存成功！共 ${looks.size} 款滤镜（${blob.size / 1024} KB，CRC32 已校验）"
                    }
                } catch (e: Exception) {
                    "保存失败：${e.message}"
                }
            }
            binding.btnSavePack.isEnabled = true
            Toast.makeText(this@LutPackActivity, msg, Toast.LENGTH_LONG).show()
        }
    }
}
