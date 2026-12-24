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
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val items = mutableListOf<PhotoItem>()
    private val events = mutableListOf<LookEvent>()
    private val packCatalog = mutableMapOf<String, List<String>>()
    private var currentIndex = -1
    private var cachedPreviewSrc: Bitmap? = null
    private var cachedPreviewUri: Uri? = null
    private var lastWifiHost = "http://192.168.122.1:7790"
    private var lastSdTreeUri: Uri? = null

    private val openSdTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            lastSdTreeUri = uri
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
        binding.btnWifi.setOnClickListener { showWifiDialog() }
        binding.btnLutMgr.setOnClickListener {
            val i = Intent(this, LutManagerActivity::class.java)
            lastSdTreeUri?.let { i.putExtra("sd_tree_uri", it.toString()) }
            startActivity(i)
        }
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
            binding.cbPrefix, binding.cbLogo, binding.cbPack, binding.cbSlot,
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
            R.id.rbCentered -> WatermarkStyle.CENTERED
            R.id.rbFrame -> WatermarkStyle.FRAME
            R.id.rbPill -> WatermarkStyle.PILL
            R.id.rbMinimal -> WatermarkStyle.MINIMAL
            R.id.rbNone -> WatermarkStyle.NONE
            else -> WatermarkStyle.POLAROID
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
            showPrefix = binding.cbPrefix.isChecked,
            showLogo = binding.cbLogo.isChecked,
            showPack = binding.cbPack.isChecked,
            showSlot = binding.cbSlot.isChecked,
            showStrength = binding.cbStrength.isChecked,
            showTweaks = binding.cbTweaks.isChecked,
            showExif = binding.cbExif.isChecked,
            showTime = binding.cbTime.isChecked
        )
    }

    private fun showWifiDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 12)
        }
        val etUrl = EditText(this).apply {
            setText(lastWifiHost)
            hint = "http://192.168.122.1:7790"
        }
        val tvCount = TextView(this).apply {
            text = "\n拉取最新照片数量（留空 = 全部）："
            textSize = 12f
        }
        val etLimit = EditText(this).apply {
            setText("15")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(TextView(this).apply {
            text = "相机地址（连相机热点时保持默认即可）："
            textSize = 12f
        })
        box.addView(etUrl)
        box.addView(tvCount)
        box.addView(etLimit)

        AlertDialog.Builder(this)
            .setTitle("从相机 Wi-Fi 拉取原图")
            .setView(box)
            .setPositiveButton("开始拉取") { _, _ ->
                val url = etUrl.text.toString().trim().trimEnd('/')
                val limit = etLimit.text.toString().trim().toIntOrNull() ?: 0
                if (url.isNotEmpty()) {
                    lastWifiHost = url
                    pullFromWifi(url, limit)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun readPhotoMetaFromFile(file: File): PhotoMeta {
        var captureTime: LocalDateTime? = null
        var camera = ""
        var focal = ""
        var aperture = ""
        var shutter = ""
        var iso = ""
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var artistRaw = ""
        try {
            val exif = ExifInterface(file.absolutePath)
            orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            camera = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
            val artistBytes = exif.getAttributeBytes(ExifInterface.TAG_ARTIST)
            artistRaw = if (artistBytes != null && artistBytes.isNotEmpty()) {
                String(artistBytes, Charsets.UTF_8).trimEnd('\u0000').trim()
            } else {
                exif.getAttribute(ExifInterface.TAG_ARTIST)?.trim().orEmpty()
            }
            captureTime = LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                ?: LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
                ?: LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME))
            exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0).takeIf { it > 0 }?.let {
                focal = "${kotlin.math.round(it).toInt()}mm"
            }
            exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0).takeIf { it > 0 }?.let {
                aperture = "f/${"%.1f".format(it).replace(".0", "")}"
            }
            exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0).takeIf { it > 0 }?.let {
                shutter = if (it < 1.0) "1/${kotlin.math.round(1.0 / it).toInt()}s" else "${"%.1f".format(it).replace(".0", "")}s"
            }
            val isoStr = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
            if (!isoStr.isNullOrBlank()) iso = "ISO ${isoStr.trim()}"
        } catch (_: Exception) {
        }
        if (captureTime == null && file.lastModified() > 0L) {
            captureTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(file.lastModified()), ZoneId.systemDefault())
                .withNano(0)
        }
        return PhotoMeta(Uri.fromFile(file), file.name, captureTime, camera, focal, aperture, shutter, iso, orientation, artistRaw)
    }

    private fun pullFromWifi(baseUrl: String, limit: Int) {
        binding.btnWifi.isEnabled = false
        binding.btnOpenSd.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "正在连接 $baseUrl …"

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val conn = (URL("$baseUrl/api/photos").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 10000
                    }
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    conn.disconnect()

                    val arr = JSONObject(body).optJSONArray("photos")
                    val allNames = mutableListOf<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val nm = arr.getJSONObject(i).optString("name", "")
                            if (nm.isNotBlank()) allNames += nm
                        }
                    }
                    if (allNames.isEmpty()) {
                        return@withContext emptyList<PhotoItem>() to "相机未返回任何照片"
                    }
                    allNames.sort()
                    val selected = if (limit > 0 && allNames.size > limit) allNames.takeLast(limit) else allNames

                    val cacheDir = File(cacheDir, "wifi_photos").apply { mkdirs() }
                    val pulled = mutableListOf<PhotoItem>()
                    withContext(Dispatchers.Main) {
                        binding.progressBar.isIndeterminate = false
                        binding.progressBar.max = selected.size
                        binding.progressBar.progress = 0
                    }
                    for ((idx, nm) in selected.withIndex()) {
                        val enc = URLEncoder.encode(nm, "UTF-8")
                        val dst = File(cacheDir, nm)
                        if (!dst.exists() || dst.length() == 0L) {
                            val c = (URL("$baseUrl/api/photo?name=$enc").openConnection() as HttpURLConnection).apply {
                                connectTimeout = 6000
                                readTimeout = 30000
                            }
                            c.inputStream.use { ins ->
                                FileOutputStream(dst).use { out -> ins.copyTo(out) }
                            }
                            c.disconnect()
                        }
                        val meta = readPhotoMetaFromFile(dst)
                        val (ev, st) = LookParser.matchPhoto(meta, emptyList())
                        pulled += PhotoItem(meta, ev, st)
                        withContext(Dispatchers.Main) {
                            binding.progressBar.progress = idx + 1
                            binding.tvStatus.text = "Wi-Fi 拉取中 ${idx + 1}/${selected.size}: $nm"
                        }
                    }
                    val exifHits = pulled.count { it.status == "EXIF直读" }
                    pulled to "Wi-Fi 拉取完成：${pulled.size} 张（EXIF直读 $exifHits 张）"
                } catch (e: Exception) {
                    emptyList<PhotoItem>() to "Wi-Fi 连接失败：${e.message}"
                }
            }

            binding.btnWifi.isEnabled = true
            binding.btnOpenSd.isEnabled = true
            binding.progressBar.isIndeterminate = false
            binding.progressBar.visibility = View.GONE
            binding.tvStatus.text = res.second

            if (res.first.isNotEmpty()) {
                items.clear()
                items.addAll(res.first)
                currentIndex = items.size - 1
                binding.tvEmptyHint.visibility = View.GONE
                renderCurrentPreview()
            } else {
                Toast.makeText(this@MainActivity, res.second, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadSdCard(treeUri: Uri) {
        binding.tvStatus.text = "正在扫描 SD 卡（LOOK_LOG.TSV 与照片）…"
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                    ?: return@withContext Triple(emptyList<LookEvent>(), emptyList<PhotoItem>(), "无法读取所选目录")

                val zvcDir = root.listFiles().firstOrNull {
                    it.isDirectory && it.name.equals("ZVC", ignoreCase = true)
                }

                val logUris = mutableListOf<Uri>()
                val foundPacks = mutableMapOf<String, List<String>>()

                if (zvcDir != null) {
                    for (f in zvcDir.listFiles()) {
                        val n = f.name ?: continue
                        if (f.isFile && n.startsWith("LOOK_LOG", ignoreCase = true)) {
                            logUris += f.uri
                        } else if (f.isFile && n.endsWith(".bin", ignoreCase = true)) {
                            val (pk, looks) = LookParser.parseBinPack(contentResolver, f)
                            if (looks.isNotEmpty()) foundPacks[pk] = looks
                        }
                    }
                }
                if (logUris.isEmpty()) {
                    root.listFiles().firstOrNull {
                        it.isFile && it.name?.startsWith("LOOK_LOG", ignoreCase = true) == true
                    }?.let { logUris += it.uri }
                }

                val (parsedEvents, skipped) = LookParser.parseLookLog(contentResolver, logUris)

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

                val matchedCount = matchedItems.count { it.status == "已匹配" || it.status == "EXIF直读" }
                val summary = "日志 ${parsedEvents.size} 条（跳过 $skipped） | 照片 ${matchedItems.size} 张（已识别 $matchedCount） | 滤镜包 ${foundPacks.size} 个"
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
                val lastMatched = items.indexOfLast { it.status == "EXIF直读" || it.status == "已匹配" }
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
                WatermarkRenderer.render(this@MainActivity, src, item.entry, item.meta, cfg)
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
            val baseName = item.meta.filename.substringBeforeLast('.')
            val outName = if (cfg.style == WatermarkStyle.NONE) item.meta.filename else "${baseName}_wm.jpg"

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, outName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/A7C水印")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false

            if (cfg.style == WatermarkStyle.NONE) {
                // 无水印模式：直接无损拷贝原图字节，零重压缩、100% 保留完整 EXIF！
                contentResolver.openInputStream(item.meta.uri)?.use { ins ->
                    contentResolver.openOutputStream(uri)?.use { out ->
                        ins.copyTo(out)
                    }
                } ?: return false
            } else {
                val fullSrc = WatermarkRenderer.decodeOrientedBitmap(contentResolver, item.meta, maxSide = null)
                val result = WatermarkRenderer.render(this, fullSrc, item.entry, item.meta, cfg)
                fullSrc.recycle()
                contentResolver.openOutputStream(uri)?.use { out ->
                    result.compress(Bitmap.CompressFormat.JPEG, 96, out)
                }
                result.recycle()
            }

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
            Toast.makeText(this, "请先通过 Wi-Fi 或 SD 卡加载照片", Toast.LENGTH_SHORT).show()
            return
        }
        val item = items[currentIndex]
        val cfg = currentConfig()
        binding.btnExportSingle.isEnabled = false
        binding.tvStatus.text = "正在导出 ${item.meta.filename} …"

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { saveToGallery(item, cfg) }
            binding.btnExportSingle.isEnabled = true
            val mode = if (cfg.style == WatermarkStyle.NONE) "原图直出" else "水印成片"
            binding.tvStatus.text = if (ok) "已导出($mode)：Pictures/A7C水印" else "导出失败"
            Toast.makeText(
                this@MainActivity,
                if (ok) "已保存 $mode 到相册 Pictures/A7C水印" else "导出失败，请重试",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun exportAll() {
        if (items.isEmpty()) {
            Toast.makeText(this, "请先通过 Wi-Fi 或 SD 卡加载照片", Toast.LENGTH_SHORT).show()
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
