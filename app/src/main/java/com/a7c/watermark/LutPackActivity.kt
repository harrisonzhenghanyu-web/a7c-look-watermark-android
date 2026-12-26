package com.a7c.watermark

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityLutPackBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LutPackActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLutPackBinding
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

        packUri = intent.getStringExtra("pack_uri")?.let { Uri.parse(it) }
        packName = intent.getStringExtra("pack_name") ?: "pack.bin"
        binding.tvPackTitle.text = packName

        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddCube.setOnClickListener {
            if (looks.size >= LutBundle.MAX_SLOTS) {
                Toast.makeText(this, "单包已达上限 18 款，请先删掉一款再添加", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickCube.launch(arrayOf("*/*"))
        }
        binding.btnSavePack.setOnClickListener { savePack() }

        loadPack()
    }

    private fun loadPack() {
        val uri = packUri ?: return
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@withContext null to "无法读取 .bin 文件"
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

    private fun renderLookList() {
        binding.llLookList.removeAllViews()
        binding.tvSlotCount.text = "${looks.size} / ${LutBundle.MAX_SLOTS}"

        for ((idx, lk) in looks.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_white_16)
                setPadding(22, 20, 16, 20)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = 14
                layoutParams = lp
            }

            val tvSlot = TextView(this).apply {
                text = "#%02d".format(idx + 1)
                textSize = 13f
                setTextColor(Color.parseColor("#68665F"))
                setBackgroundResource(R.drawable.bg_pill_alt)
                setPadding(14, 10, 14, 10)
            }
            row.addView(tvSlot)

            val tvName = TextView(this).apply {
                text = lk.name
                textSize = 15f
                setTextColor(Color.parseColor("#161614"))
                setPadding(20, 0, 8, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(tvName)

            val btnUp = Button(this).apply {
                text = "↑"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(14, 0, 14, 0)
                isEnabled = idx > 0
                setOnClickListener {
                    val tmp = looks[idx - 1]; looks[idx - 1] = looks[idx]; looks[idx] = tmp
                    renderLookList()
                }
            }
            row.addView(btnUp)

            val btnDown = Button(this).apply {
                text = "↓"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(14, 0, 14, 0)
                isEnabled = idx < looks.size - 1
                setOnClickListener {
                    val tmp = looks[idx + 1]; looks[idx + 1] = looks[idx]; looks[idx] = tmp
                    renderLookList()
                }
            }
            row.addView(btnDown)

            val btnRename = Button(this).apply {
                text = "改名"
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding(14, 0, 14, 0)
                setOnClickListener {
                    val et = EditText(this@LutPackActivity).apply { setText(lk.name) }
                    AlertDialog.Builder(this@LutPackActivity)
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
            }
            row.addView(btnRename)

            val btnDel = Button(this).apply {
                text = "删"
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding(14, 0, 14, 0)
                setTextColor(Color.parseColor("#D64844"))
                setOnClickListener {
                    if (looks.size <= 1) {
                        Toast.makeText(this@LutPackActivity, "至少需要保留 1 款滤镜；如需删除整包请返回上一页", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    looks.removeAt(idx)
                    renderLookList()
                }
            }
            row.addView(btnDel)

            binding.llLookList.addView(row)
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
                setOnClickListener { pickCube.launch(arrayOf("*/*")) }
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
                Toast.makeText(this@LutPackActivity, "已添加「${res.first!!.name}」，记得点「保存写回 SD 卡」", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@LutPackActivity, res.second ?: "转换失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun savePack() {
        val uri = packUri ?: return
        if (looks.isEmpty()) {
            Toast.makeText(this, "单包至少需要 1 款滤镜", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnSavePack.isEnabled = false
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val blob = LutBundle.packBundle(looks)
                    contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(blob)
                    } ?: return@withContext "无法写入文件"
                    "保存成功！共 ${looks.size} 款滤镜（${blob.size / 1024} KB，CRC32 已校验）"
                } catch (e: Exception) {
                    "保存失败：${e.message}"
                }
            }
            binding.btnSavePack.isEnabled = true
            Toast.makeText(this@LutPackActivity, msg, Toast.LENGTH_LONG).show()
        }
    }
}
