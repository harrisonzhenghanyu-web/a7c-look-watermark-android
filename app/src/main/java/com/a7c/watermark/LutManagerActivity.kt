package com.a7c.watermark

import android.content.Intent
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
import com.a7c.watermark.databinding.ActivityLutManagerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LutManagerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLutManagerBinding
    private var sdRootUri: Uri? = null
    private var zvcDir: DocumentFile? = null
    private val packs = mutableListOf<DocumentFile>()

    private val openSdTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            sdRootUri = uri
            refreshPacks()
        }
    }

    private val importBinPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importBinFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLutManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        intent.getStringExtra("sd_tree_uri")?.let { sdRootUri = Uri.parse(it) }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnChooseSd.setOnClickListener { openSdTree.launch(null) }
        binding.btnNewPack.setOnClickListener { showNewPackDialog() }
        binding.btnImportBin.setOnClickListener {
            if (zvcDir == null) {
                Toast.makeText(this, "请先选择 SD 卡根目录", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            importBinPicker.launch(arrayOf("*/*"))
        }

        if (sdRootUri != null) refreshPacks()
    }

    override fun onResume() {
        super.onResume()
        if (sdRootUri != null) refreshPacks()
    }

    private fun refreshPacks() {
        val rootUri = sdRootUri ?: return
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@LutManagerActivity, rootUri) ?: return@withContext null
                val zvc = root.listFiles().firstOrNull {
                    it.isDirectory && it.name.equals("ZVC", ignoreCase = true)
                } ?: root.createDirectory("ZVC")
                zvcDir = zvc
                val bins = zvc?.listFiles()
                    ?.filter { it.isFile && (it.name?.endsWith(".bin", ignoreCase = true) == true) }
                    ?.sortedBy { it.name?.lowercase() }
                    .orEmpty()
                bins
            }
            packs.clear()
            if (loaded != null) packs.addAll(loaded)
            renderPackList()
        }
    }

    private fun renderPackList() {
        binding.llPackList.removeAllViews()
        val count = packs.size
        val left = (LutBundle.MAX_PACKS - count).coerceAtLeast(0)
        binding.tvCapacity.text = "目录：/ZVC/   ·   已装 $count / ${LutBundle.MAX_PACKS} 个包（剩 $left 个空位）"
        binding.pbCapacity.progress = count.coerceAtMost(LutBundle.MAX_PACKS)

        if (packs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "当前 /ZVC/ 下没有 .bin 滤镜包\n可点右上角「+ 新建包」或底部「导入 .bin 包」"
                setTextColor(Color.parseColor("#68665F"))
                gravity = Gravity.CENTER
                setPadding(24, 96, 24, 24)
            }
            binding.llPackList.addView(empty)
            return
        }

        for (file in packs) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_white_16)
                setPadding(28, 26, 24, 26)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = 16
                layoutParams = lp
            }

            val badge = TextView(this).apply {
                text = "BIN"
                textSize = 11f
                setTextColor(Color.parseColor("#11A358"))
                setBackgroundResource(R.drawable.bg_pill_green_soft)
                setPadding(16, 12, 16, 12)
            }
            card.addView(badge)

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(22, 0, 12, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(this).apply {
                text = file.name ?: "unknown.bin"
                textSize = 15f
                setTextColor(Color.parseColor("#161614"))
            }
            val kb = (file.length() / 1024L).coerceAtLeast(1L)
            val slotEstimate = ((file.length() - 24L).coerceAtLeast(0L) / LutBundle.REC_SIZE.toLong())
            val tvMeta = TextView(this).apply {
                text = "$slotEstimate / 18 款  ·  $kb KB"
                textSize = 12f
                setTextColor(Color.parseColor("#68665F"))
            }
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)
            card.addView(infoCol)

            val btnManage = Button(this).apply {
                text = "管理"
                textSize = 12f
                setOnClickListener {
                    val i = Intent(this@LutManagerActivity, LutPackActivity::class.java)
                    i.putExtra("pack_uri", file.uri.toString())
                    i.putExtra("pack_name", file.name ?: "pack.bin")
                    startActivity(i)
                }
            }
            card.addView(btnManage)

            val btnDel = Button(this).apply {
                text = "删"
                textSize = 12f
                setTextColor(Color.parseColor("#D64844"))
                setOnClickListener {
                    AlertDialog.Builder(this@LutManagerActivity)
                        .setTitle("删除滤镜包")
                        .setMessage("确定从 SD 卡删除「${file.name}」吗？")
                        .setPositiveButton("删除") { _, _ ->
                            file.delete()
                            refreshPacks()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            card.addView(btnDel)

            binding.llPackList.addView(card)
        }
    }

    private fun showNewPackDialog() {
        val dir = zvcDir
        if (dir == null) {
            Toast.makeText(this, "请先选择 SD 卡根目录", Toast.LENGTH_SHORT).show()
            return
        }
        val et = EditText(this).apply {
            hint = "例如：我的胶片包"
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("新建 .bin 滤镜包")
            .setMessage("会自动创建一个包含 1 个默认中性槽位的 ZVLOOK01 包，之后可自由添加 .cube 或删除。")
            .setView(et)
            .setPositiveButton("创建") { _, _ ->
                var nm = et.text.toString().trim()
                if (nm.isEmpty()) nm = "新建滤镜包"
                if (!nm.endsWith(".bin", ignoreCase = true)) nm += ".bin"
                lifecycleScope.launch {
                    val created = withContext(Dispatchers.IO) {
                        val defaultLook = LutLookRecord(id = "stock-base", name = "默认中性")
                        val blob = LutBundle.packBundle(listOf(defaultLook))
                        val f = dir.createFile("application/octet-stream", nm) ?: return@withContext null
                        contentResolver.openOutputStream(f.uri, "wt")?.use { it.write(blob) }
                        f
                    }
                    if (created != null) {
                        refreshPacks()
                        val i = Intent(this@LutManagerActivity, LutPackActivity::class.java)
                        i.putExtra("pack_uri", created.uri.toString())
                        i.putExtra("pack_name", created.name ?: nm)
                        startActivity(i)
                    } else {
                        Toast.makeText(this@LutManagerActivity, "创建失败，请检查 SD 卡写入权限", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importBinFile(srcUri: Uri) {
        val dir = zvcDir ?: return
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val bytes = contentResolver.openInputStream(srcUri)?.use { it.readBytes() }
                        ?: return@withContext "无法读取所选文件"
                    // 严格校验 ZVLOOK01 包
                    val looks = LutBundle.parseBundle(bytes)
                    val srcDoc = DocumentFile.fromSingleUri(this@LutManagerActivity, srcUri)
                    var nm = srcDoc?.name ?: "imported.bin"
                    if (!nm.endsWith(".bin", ignoreCase = true)) nm += ".bin"
                    dir.findFile(nm)?.delete()
                    val dst = dir.createFile("application/octet-stream", nm)
                        ?: return@withContext "无法在 SD 卡 /ZVC/ 创建文件"
                    contentResolver.openOutputStream(dst.uri, "wt")?.use { it.write(bytes) }
                    "已导入 $nm（${looks.size} 款滤镜）"
                } catch (e: Exception) {
                    "导入失败：${e.message}"
                }
            }
            Toast.makeText(this@LutManagerActivity, msg, Toast.LENGTH_LONG).show()
            refreshPacks()
        }
    }
}
