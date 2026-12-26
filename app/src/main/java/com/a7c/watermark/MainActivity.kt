package com.a7c.watermark

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.a7c.watermark.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val items = mutableListOf<PhotoItem>()
    private val events = mutableListOf<LookEvent>()
    private val packCatalog = mutableMapOf<String, List<String>>()
    private val thumbCache = mutableMapOf<Uri, Bitmap>()
    private var handoffThumbFiles: Map<String, java.io.File> = emptyMap()
    private var previewJob: Job? = null
    private var currentIndex = -1
    private var cachedPreviewSrc: Bitmap? = null
    private var cachedPreviewUri: Uri? = null
    private lateinit var filmAdapter: FilmstripAdapter

    private val importAlbumPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
            importFromAlbumUris(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupControls()

        val handoff = AppState.handoffPhotos
        handoffThumbFiles = AppState.handoffThumbs
        AppState.handoffPhotos = null
        AppState.handoffThumbs = emptyMap()
        if (!handoff.isNullOrEmpty()) {
            items.clear()
            items.addAll(handoff)
            currentIndex = 0
            binding.tvEmptyHint.visibility = View.GONE
            binding.tvStatus.text = "已从导图带入 ${items.size} 张照片"
            filmAdapter.notifyDataSetChanged()
            renderCurrentPreview()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        val posLabels = arrayOf("右下角", "左下角", "右上角", "左上角")
        binding.spPosition.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, posLabels)

        filmAdapter = FilmstripAdapter()
        binding.rvFilmstrip.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvFilmstrip.adapter = filmAdapter

        binding.btnBack.setOnClickListener { Haptics.tap(it); finish() }
        binding.btnImportAlbum.setOnClickListener {
            Haptics.tap(it)
            importAlbumPicker.launch(arrayOf("image/jpeg", "image/jpg"))
        }
        binding.btnEditTag.setOnClickListener { Haptics.tap(it); showEditDialog() }
        binding.btnExportSingle.setOnClickListener { Haptics.confirm(it); exportSingle() }
        binding.btnExportAll.setOnClickListener { Haptics.confirm(it); exportAll() }

        // Swipe left / right on preview to switch photos
        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null || items.size <= 1) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > 90 && abs(dx) > abs(dy) && abs(velocityX) > 200) {
                    if (dx < 0 && currentIndex < items.size - 1) {
                        selectPhoto(currentIndex + 1)
                        return true
                    } else if (dx > 0 && currentIndex > 0) {
                        selectPhoto(currentIndex - 1)
                        return true
                    }
                }
                return false
            }
        })
        binding.previewContainer.setOnTouchListener { _, event -> gesture.onTouchEvent(event) }

        val reRender = { renderCurrentPreview(reuseSource = true) }
        binding.rgStyle.setOnCheckedChangeListener { rg, checkedId ->
            Haptics.tap(rg)
            updateStylePills(checkedId)
            reRender()
        }
        updateStylePills(binding.rgStyle.checkedRadioButtonId)

        binding.swLightTheme.setOnCheckedChangeListener { _, _ -> reRender() }
        listOf(
            binding.cbPrefix, binding.cbLogo, binding.cbPack, binding.cbSlot,
            binding.cbStrength, binding.cbTweaks, binding.cbExif, binding.cbTime
        ).forEach { it.setOnCheckedChangeListener { _, _ -> reRender() } }

        binding.spPosition.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = reRender()
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        binding.sbScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) reRender()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun updateStylePills(checkedId: Int) {
        val all = listOf<RadioButton>(
            binding.rbPolaroid, binding.rbCentered, binding.rbFrame,
            binding.rbPill, binding.rbMinimal, binding.rbNone
        )
        for (rb in all) {
            val active = rb.id == checkedId
            rb.setBackgroundResource(if (active) R.drawable.bg_pill_ink else R.drawable.bg_pill_white)
            rb.setTextColor(getColor(if (active) R.color.surface_white else R.color.ink_primary))
        }
    }

    private fun selectPhoto(index: Int) {
        if (index !in items.indices) return
        currentIndex = index
        filmAdapter.notifyDataSetChanged()
        binding.rvFilmstrip.smoothScrollToPosition(index)
        renderCurrentPreview()
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "photo.jpg"
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "photo.jpg"
    }

    private fun readMetaFromUri(uri: Uri): PhotoMeta {
        val name = queryDisplayName(uri)
        var captureTime: LocalDateTime? = null
        var camera = ""
        var focal = ""
        var aperture = ""
        var shutter = ""
        var iso = ""
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var artistRaw = ""
        try {
            contentResolver.openInputStream(uri)?.use { ins ->
                val exif = ExifInterface(ins)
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
                    focal = "${it.roundToInt()}mm"
                }
                exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0).takeIf { it > 0 }?.let {
                    aperture = "f/${"%.1f".format(it).replace(".0", "")}"
                }
                exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0).takeIf { it > 0 }?.let {
                    shutter = if (it < 1.0) "1/${(1.0 / it).roundToInt()}s" else "${"%.1f".format(it).replace(".0", "")}s"
                }
                val isoStr = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                    ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
                if (!isoStr.isNullOrBlank()) iso = "ISO ${isoStr.trim()}"
            }
        } catch (_: Exception) {
        }
        return PhotoMeta(uri, name, captureTime, camera, focal, aperture, shutter, iso, orientation, artistRaw)
    }

    private fun importFromAlbumUris(uris: List<Uri>) {
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "正在从相册读取 ${uris.size} 张原图与 EXIF …"

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {
                    }
                    val meta = readMetaFromUri(uri)
                    val (ev, st) = LookParser.matchPhoto(meta, emptyList())
                    PhotoItem(meta, ev, st)
                }
            }
            binding.progressBar.visibility = View.GONE
            binding.progressBar.isIndeterminate = false
            items.clear()
            items.addAll(loaded)
            thumbCache.clear()
            currentIndex = if (items.isNotEmpty()) 0 else -1
            binding.tvEmptyHint.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            val hits = items.count { it.status == "EXIF直读" }
            binding.tvStatus.text = "已导入 ${items.size} 张（EXIF直读 $hits 张）"
            filmAdapter.notifyDataSetChanged()
            renderCurrentPreview()
        }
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

    private fun renderCurrentPreview(reuseSource: Boolean = false) {
        if (currentIndex !in items.indices) {
            binding.tvCounter.text = "0 / 0"
            binding.btnExportAll.text = "批量导出"
            return
        }
        val item = items[currentIndex]
        val cfg = currentConfig()
        binding.tvCounter.text = "${currentIndex + 1} / ${items.size}"
        binding.btnExportAll.text = if (items.size > 1) "批量导出 (${items.size})" else "批量导出"
        val label = item.entry?.let {
            if (it.isOff) "原片" else "${it.pack} · ${it.lookName}"
        } ?: "未匹配"
        binding.tvStatus.text = "${item.meta.filename}  ·  ${item.status}  ·  $label"

        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            val preview = withContext(Dispatchers.IO) {
                try {
                    val src = if (reuseSource && cachedPreviewUri == item.meta.uri && cachedPreviewSrc != null && !cachedPreviewSrc!!.isRecycled) {
                        cachedPreviewSrc!!
                    } else {
                        val bmp = WatermarkRenderer.decodeOrientedBitmap(contentResolver, item.meta, maxSide = 1280)
                        cachedPreviewSrc = bmp
                        cachedPreviewUri = item.meta.uri
                        bmp
                    }
                    WatermarkRenderer.render(this@MainActivity, src, item.entry, item.meta, cfg)
                } catch (_: Throwable) {
                    null
                }
            }
            if (preview != null) {
                binding.ivPreview.setImageBitmap(preview)
            } else {
                binding.tvStatus.text = "预览解码失败，可尝试直接导出"
            }
        }
    }

    private fun showEditDialog() {
        if (currentIndex !in items.indices) {
            Toast.makeText(this, "请先导入照片", Toast.LENGTH_SHORT).show()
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
                contentResolver.openInputStream(item.meta.uri)?.use { ins ->
                    contentResolver.openOutputStream(uri)?.use { out -> ins.copyTo(out) }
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
            Toast.makeText(this, "请先导入照片", Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this, "请先导入照片", Toast.LENGTH_SHORT).show()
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
            binding.tvStatus.text = "批量导出完成：$okCount/${items.size} 张 -> Pictures/A7C水印"
            Toast.makeText(this@MainActivity, "完成！已导出 $okCount/${items.size} 张到相册", Toast.LENGTH_LONG).show()
        }
    }

    private inner class FilmstripAdapter : RecyclerView.Adapter<FilmstripAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val iv: ImageView = v.findViewById(R.id.ivFilmThumb)
            val border: View = v.findViewById(R.id.vFilmBorder)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_filmstrip, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val item = items[position]
            val selected = position == currentIndex
            h.iv.alpha = if (selected) 1.0f else 0.55f
            if (selected) {
                h.border.visibility = View.VISIBLE
                h.border.background = GradientDrawable().apply {
                    setColor(0x00000000)
                    setStroke(6, getColor(R.color.ink_primary))
                }
            } else {
                h.border.visibility = View.GONE
            }

            val cached = thumbCache[item.meta.uri]
            if (cached != null && !cached.isRecycled) {
                h.iv.setImageBitmap(cached)
            } else {
                h.iv.setImageDrawable(null)
                val uri = item.meta.uri
                val preThumb = handoffThumbFiles[item.meta.filename]
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        try {
                            if (preThumb != null && preThumb.exists()) {
                                BitmapFactory.decodeFile(preThumb.absolutePath)
                            } else {
                                WatermarkRenderer.decodeOrientedBitmap(contentResolver, item.meta, maxSide = 140)
                            }
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (bmp != null) {
                        thumbCache[uri] = bmp
                        if (h.adapterPosition == position) h.iv.setImageBitmap(bmp)
                    }
                }
            }

            h.itemView.setOnClickListener {
                Haptics.tap(it)
                selectPhoto(position)
            }
        }
    }
}
