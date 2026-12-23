package com.a7c.watermark

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val items = mutableListOf<PhotoItem>()
    private val events = mutableListOf<LookEvent>()
    private val packCatalog = mutableMapOf<String, List<String>>()
    private var currentIndex = -1
    private var cachedPreviewSrc: Bitmap? = null
    private var cachedPreviewUri: Uri? = null

    private val openSdTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            loadSdCard(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupControls()
    }

    private fun setupControls() {
        val posLabels = arrayOf("右下角", "左下角", "右上角", "左上角")
        binding.spPosition.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, posLabels)

        binding.btnOpenSd.setOnClickListener { openSdTree.launch(null) }
        binding.btnPrev.setOnClickListener {
            if (items.isNotEmpty() && currentIndex > 0) {
                currentIndex--
                renderCurrentPreview()
            }
        }
        binding.btnNext.setOnClickListener {
            if (items.isNotEmpty() && currentIndex < items.size - 1) {
                currentIndex++
                renderCurrentPreview()
            }
        }
        binding.btnEditTag.setOnClickListener { showEditDialog() }
        binding.btnExportSingle.setOnClickListener { exportSingle() }
        binding.btnExportAll.setOnClickListener { exportAll() }

        val reRender = { renderCurrentPreview(reuseSource = true) }
        binding.rgStyle.setOnCheckedChangeListener { _, _ -> reRender() }
        binding.swLightTheme.setOnCheckedChangeListener { _, _ -> reRender() }
        listOf(
            binding.cbLogo, binding.cbPack, binding.cbSlot,
            binding.cbStrength, binding.cbTweaks, binding.cbExif, binding.cbTime
        ).forEach { it.setOnCheckedChangeListener { _, _ -> reRender() } }

        binding.spPosition.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = reRender()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.sbScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) reRender()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun currentConfig(): WatermarkConfig {
        val style = when (binding.rgStyle.checkedRadioButtonId) {
            R.id.rbFrame -> WatermarkStyle.FRAME
            R.id.rbMinimal -> WatermarkStyle.MINIMAL
            else -> WatermarkStyle.PILL
        }
        val pos = when (binding.spPosition.selectedItemPosition) {
            1 -> WatermarkPos.BL
            2 -> WatermarkPos.TR
            3 -> WatermarkPos.TL
            else -> WatermarkPos.BR
        }
        val scale = 0.6f + binding.sbScale.progress / 100f
        return WatermarkConfig(
            style = style,
            position = pos,
            lightTheme = binding.swLightTheme.isChecked,
            scale = scale,
            showLogo = binding.cbLogo.isChecked,
            showPack = binding.cbPack.isChecked,
            showSlot = binding.cbSlot.isChecked,
            showStrength = binding.cbStrength.isChecked,
            showTweaks = binding.cbTweaks.isChecked,
            showExif = binding.cbExif.isChecked,
            showTime = binding.cbTime.isChecked
        )
    }

    private fun loadSdCard(treeUri: Uri) {
        binding.tvStatus.text = "正在扫描 SD 卡（LOOK_LOG.TSV 与照片）…"
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                    ?: return@withContext Triple(emptyList<LookEvent>(), emptyList<PhotoItem>(), "无法读取所选目录")

                // 查找 ZVC 目录
                val zvcDir = root.listFiles().firstOrNull {
                    it.isDirectory && it.name.equals("ZVC", ignoreCase = true)
                }

                val logUris = mutableListOf<Uri>()
                val foundPacks = mutableMapOf<String, List<String>>()

                if (zvcDir != null) {
                    for (f in zvcDir.listFiles()) {
                        val n = f.name ?: continue
                        if (f.isFile && (n.startsWith("LOOK_LOG", ignoreCase = true))) {
                            logUris += f.uri
                        } else if (f.isFile && n.endsWith(".bin", ignoreCase = true)) {
                            val (pk, looks) = LookParser.parseBinPack(contentResolver, f)
                            if (looks.isNotEmpty()) foundPacks[pk] = looks
                        }
                    }
                }
                // 如果用户直接选了子目录，也检查根目录下的 LOOK_LOG.TSV
                if (logUris.isEmpty()) {
                    root.listFiles().firstOrNull {
                        it.isFile && it.name?.startsWith("LOOK_LOG", ignoreCase = true) == true
                    }?.let { logUris += it.uri }
                }

                val (parsedEvents, skipped) = LookParser.parseLookLog(contentResolver, logUris)

                // 收集图片（优先 DCIM，否则当前目录）
                val dcimDir = root.listFiles().firstOrNull {
                    it.isDirectory && it.name.equals("DCIM", ignoreCase = true)
                } ?: root

                val photoFiles = mutableListOf<DocumentFile>()
                fun walk(dir: DocumentFile, depth: Int) {
                    if (depth > 3) return
                    for (f in dir.listFiles()) {
                        val n = f.name?.lowercase() ?: continue
                        if (f.isDirectory) {
                            if (n != "zvc" && n != "mods" && n != "system volume information") walk(f, depth + 1)
                        } else if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")) {
                            photoFiles += f
                        }
                    }
                }
                walk(dcimDir, 0)
                photoFiles.sortBy { it.name }

                val matchedItems = photoFiles.map { f ->
                    val meta = LookParser.readPhotoMeta(contentResolver, f)
                    val (ev, st) = LookParser.matchPhoto(meta, parsedEvents)
                    PhotoItem(meta, ev, st)
                }

                packCatalog.clear()
                packCatalog.putAll(foundPacks)

                val matchedCount = matchedItems.count { it.status == "已匹配" }
                val summary = "日志 ${parsedEvents.size} 条（跳过 $skipped） | 照片 ${matchedItems.size} 张（已匹配 $matchedCount） | 滤镜包 ${foundPacks.size} 个"
                Triple(parsedEvents, matchedItems, summary)
            }

            binding.progressBar.isIndeterminate = false
            binding.progressBar.visibility = View.GONE
            events.clear()
            events.addAll(result.first)
            items.clear()
            items.addAll(result.second)
            binding.tvStatus.text = result.third

            if (items.isNotEmpty()) {
                // 默认跳到最后一张（通常是最新的、有日志匹配的照片）
                val lastMatched = items.indexOfLast { it.status == "已匹配" }
                currentIndex = if (lastMatched >= 0) lastMatched else items.size - 1
                binding.tvEmptyHint.visibility = View.GONE
                renderCurrentPreview()
            } else {
                currentIndex = -1
                binding.tvEmptyHint.visibility = View.VISIBLE
                binding.ivPreview.setImageBitmap(null)
            }
        }
    }

    private fun renderCurrentPreview(reuseSource: Boolean = false) {
        if (currentIndex !in items.indices) return
        val item = items[currentIndex]
        val cfg = currentConfig()

        val label = item.entry?.let {
            if (it.isOff) "原片" else "${it.pack} · ${it.lookName}"
        } ?: "未匹配"
        binding.tvCurrentInfo.text = "[${currentIndex + 1}/${items.size}] ${item.meta.filename}\n${item.status} · $label"

        lifecycleScope.launch {
            val preview = withContext(Dispatchers.IO) {
                val src = if (reuseSource && cachedPreviewUri == item.meta.uri && cachedPreviewSrc != null) {
                    cachedPreviewSrc!!
                } else {
                    val bmp = WatermarkRenderer.decodeOrientedBitmap(contentResolver, item.meta, maxSide = 1440)
                    cachedPreviewSrc?.recycle()
                    cachedPreviewSrc = bmp
                    cachedPreviewUri = item.meta.uri
                    bmp
                }
                WatermarkRenderer.render(src, item.entry, item.meta, cfg)
            }
            binding.ivPreview.setImageBitmap(preview)
        }
    }

    private fun showEditDialog() {
        if (currentIndex !in items.indices) {
            Toast.makeText(this, "请先加载照片", Toast.LENGTH_SHORT).show()
            return
        }
        val item = items[currentIndex]
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_tag, null)
        val etPack = view.findViewById<AutoCompleteTextView>(R.id.etPack)
        val etLook = view.findViewById<AutoCompleteTextView>(R.id.etLook)
        val etStrength = view.findViewById<EditText>(R.id.etStrength)

        val packs = (packCatalog.keys + events.map { it.pack }).filter { it.isNotBlank() }.distinct().sorted()
        etPack.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, packs))
        item.entry?.let {
            etPack.setText(it.pack)
            etLook.setText(it.lookName)
            etStrength.setText(it.strength.toString())
        }

        val refreshLooks = {
            val pk = etPack.text.toString().trim()
            val looks = (packCatalog[pk].orEmpty() + events.filter { it.pack == pk }.map { it.lookName }).distinct()
            etLook.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, looks))
        }
        refreshLooks()
        etPack.setOnItemClickListener { _, _, _, _ -> refreshLooks() }

        AlertDialog.Builder(this)
            .setTitle("修改滤镜标注")
            .setView(view)
            .setPositiveButton("应用") { _, _ ->
                val pk = etPack.text.toString().trim()
                val lk = etLook.text.toString().trim().ifEmpty { "未知滤镜" }
                val st = etStrength.text.toString().trim().toIntOrNull()?.coerceIn(0, 100) ?: 100
                item.entry = LookEvent(item.meta.captureTime, "", "MANUAL", pk, 0, lk, st)
                item.status = "手动"
                renderCurrentPreview(reuseSource = true)
            }
            .setNeutralButton("标为原片") { _, _ ->
                item.entry = LookEvent(item.meta.captureTime, "", "OFF", "", 0, "Stock", 0)
                item.status = "原片"
                renderCurrentPreview(reuseSource = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveToGallery(item: PhotoItem, cfg: WatermarkConfig): Boolean {
        return try {
            val fullSrc = WatermarkRenderer.decodeOrientedBitmap(contentResolver, item.meta, maxSide = null)
            val result = WatermarkRenderer.render(fullSrc, item.entry, item.meta, cfg)
            fullSrc.recycle()

            val baseName = item.meta.filename.substringBeforeLast('.')
            val outName = "${baseName}_wm.jpg"

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, outName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/A7C水印")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            contentResolver.openOutputStream(uri)?.use { out ->
                result.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            result.recycle()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun exportSingle() {
        if (currentIndex !in items.indices) {
            Toast.makeText(this, "请先打开 SD 卡加载照片", Toast.LENGTH_SHORT).show()
            return
        }
        val item = items[currentIndex]
        val cfg = currentConfig()
        binding.btnExportSingle.isEnabled = false
        binding.tvStatus.text = "正在导出 ${item.meta.filename} …"

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { saveToGallery(item, cfg) }
            binding.btnExportSingle.isEnabled = true
            binding.tvStatus.text = if (ok) "已导出到相册：Pictures/A7C水印" else "导出失败"
            Toast.makeText(
                this@MainActivity,
                if (ok) "已保存到相册 Pictures/A7C水印" else "导出失败，请重试",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun exportAll() {
        if (items.isEmpty()) {
            Toast.makeText(this, "请先打开 SD 卡加载照片", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = currentConfig()
        binding.btnExportAll.isEnabled = false
        binding.btnExportSingle.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = false
        binding.progressBar.max = items.size
        binding.progressBar.progress = 0

        lifecycleScope.launch {
            var okCount = 0
            for ((idx, item) in items.withIndex()) {
                val ok = withContext(Dispatchers.IO) { saveToGallery(item, cfg) }
                if (ok) okCount++
                binding.progressBar.progress = idx + 1
                binding.tvStatus.text = "正在导出 ${idx + 1}/${items.size} …"
            }
            binding.btnExportAll.isEnabled = true
            binding.btnExportSingle.isEnabled = true
            binding.progressBar.visibility = View.GONE
            binding.tvStatus.text = "批量导出完成：$okCount/${items.size} 张 -> 相册 Pictures/A7C水印"
            Toast.makeText(this@MainActivity, "完成！已导出 $okCount/${items.size} 张到相册", Toast.LENGTH_LONG).show()
        }
    }
}
