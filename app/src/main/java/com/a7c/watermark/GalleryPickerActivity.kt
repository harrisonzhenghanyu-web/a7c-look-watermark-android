package com.a7c.watermark

import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.a7c.watermark.databinding.ActivityGalleryPickerBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GalleryEntry(
    val key: String,
    val name: String,
    val sizeBytes: Long,
    val isWifi: Boolean,
    val wifiDir: String = "100MSDCF",
    val sdUri: Uri? = null,
    var isLive: Boolean = false,
    var thumbFile: File? = null,
    var meta: PhotoMeta? = null,
    var lookEvent: LookEvent? = null,
    var status: String = "",
    var selected: Boolean = false
) {
    fun filterLabel(): String {
        val ev = lookEvent ?: return "未标注"
        val pk = ev.pack.ifBlank { "内置默认包" }
        return "$pk · ${ev.lookName}"
    }

    fun shortBadge(): String {
        val ev = lookEvent ?: return ""
        return ev.lookName.take(10)
    }
}

class GalleryPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryPickerBinding
    private val allEntries = mutableListOf<GalleryEntry>()
    private val shownEntries = mutableListOf<GalleryEntry>()
    private val selectedFilterKeys = mutableSetOf<String>()
    private var unsavedOnly = false
    private var isWifiMode = true
    private var headJob: Job? = null
    private lateinit var adapter: ThumbAdapter
    private var savedNames = mutableSetOf<String>()
    private var exporting = false
    private var progressDialog: ExportProgressDialog? = null
    private var fallbackEvents = listOf<LookEvent>()

    private val openSdTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            AppState.setSdTreeUri(this, uri)
            loadSdGallery(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        savedNames = AppState.getSavedNames(this)
        adapter = ThumbAdapter()
        binding.rvPhotos.layoutManager = GridLayoutManager(this, 3)
        binding.rvPhotos.adapter = adapter

        binding.btnBack.setOnClickListener { Haptics.tap(it); finish() }
        binding.tabWifi.setOnClickListener { Haptics.tap(it); switchMode(true) }
        binding.tabSd.setOnClickListener { Haptics.tap(it); switchMode(false) }
        binding.btnRefresh.setOnClickListener { Haptics.tap(it); reloadCurrent() }
        binding.btnEmptyAction.setOnClickListener { Haptics.tap(it); reloadCurrent() }
        binding.btnFilterDropdown.setOnClickListener { Haptics.tap(it); showFilterSheet() }

        binding.btnSelectAll.setOnClickListener {
            Haptics.tap(it)
            shownEntries.forEach { e -> e.selected = true }
            adapter.notifyDataSetChanged()
            updateBottomBar()
        }
        binding.btnInvertSelect.setOnClickListener {
            Haptics.tap(it)
            shownEntries.forEach { e -> e.selected = !e.selected }
            adapter.notifyDataSetChanged()
            updateBottomBar()
        }
        binding.btnSaveRaw.setOnClickListener { Haptics.confirm(it); saveSelectedOriginals() }
        binding.btnGoWatermark.setOnClickListener { Haptics.confirm(it); sendSelectedToWatermark() }

        switchMode(true)
    }

    private fun switchMode(wifi: Boolean) {
        isWifiMode = wifi
        if (wifi) {
            binding.tabWifi.setBackgroundResource(R.drawable.bg_pill_ink)
            binding.tabWifi.setTextColor(getColor(R.color.surface_white))
            binding.tabSd.background = null
            binding.tabSd.setTextColor(getColor(R.color.text_secondary))
        } else {
            binding.tabSd.setBackgroundResource(R.drawable.bg_pill_ink)
            binding.tabSd.setTextColor(getColor(R.color.surface_white))
            binding.tabWifi.background = null
            binding.tabWifi.setTextColor(getColor(R.color.text_secondary))
        }
        selectedFilterKeys.clear()
        unsavedOnly = false
        reloadCurrent()
    }

    private fun reloadCurrent() {
        headJob?.cancel()
        savedNames = AppState.getSavedNames(this)
        if (isWifiMode) {
            loadWifiGallery()
        } else {
            val uri = AppState.getSdTreeUri(this)
            if (uri == null) {
                allEntries.clear()
                applyFilter()
                binding.emptyState.visibility = View.VISIBLE
                binding.tvEmptyText.text = "请选择相机 SD 卡根目录以浏览缩略图"
                binding.btnEmptyAction.text = "选择 SD 卡"
                binding.btnEmptyAction.setOnClickListener { openSdTree.launch(null) }
            } else {
                loadSdGallery(uri)
            }
        }
    }

    private fun loadWifiGallery() {
        val host = AppState.getWifiHost(this)
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.emptyState.visibility = View.GONE

        lifecycleScope.launch {
            val (entries, err) = withContext(Dispatchers.IO) {
                try {
                    val list = mutableListOf<GalleryEntry>()
                    val seenKeys = HashSet<String>()
                    var offset = 0
                    val pageSize = 300
                    var page = 0
                    var hasMore = true
                    while (hasMore && page < 50) {
                        page++
                        val conn = (URL("$host/api/photos?offset=$offset&limit=$pageSize").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 10000
                        }
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        conn.disconnect()
                        val obj = JSONObject(body)
                        val arr = obj.optJSONArray("photos")
                        var pageCount = 0
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val nm = o.optString("name", "")
                                val sz = o.optLong("size", 0L)
                                val dir = o.optString("dir", "100MSDCF").ifBlank { "100MSDCF" }
                                if (nm.isNotBlank()) {
                                    pageCount++
                                    val key = "wifi:$dir/$nm"
                                    if (seenKeys.add(key)) {
                                        val thumb = File(cacheDir, "wifi_thumbs/${dir}_$nm.jpg")
                                        list += GalleryEntry(
                                            key = key,
                                            name = nm,
                                            sizeBytes = sz,
                                            isWifi = true,
                                            wifiDir = dir,
                                            isLive = LivePhoto.isLiveName(nm) || LivePhoto.isLiveDir(dir),
                                            thumbFile = thumb.takeIf { it.exists() && it.length() > 0 }
                                        )
                                    }
                                }
                            }
                        }
                        hasMore = obj.optBoolean("hasMore", false) && pageCount > 0
                        val nextOffset = obj.optInt("nextOffset", offset + pageCount)
                        if (nextOffset <= offset) {
                            hasMore = false
                        } else {
                            offset = nextOffset
                        }
                    }
                    list.sortWith(compareByDescending<GalleryEntry> { it.wifiDir }.thenByDescending { it.name })
                    list to null
                } catch (e: Exception) {
                    emptyList<GalleryEntry>() to (e.message ?: "连接失败")
                }
            }

            binding.progressBar.visibility = View.GONE
            binding.progressBar.isIndeterminate = false

            if (err != null) {
                allEntries.clear()
                applyFilter()
                binding.emptyState.visibility = View.VISIBLE
                binding.tvEmptyText.text = "无法连接相机 Wi-Fi（$host）\n请先连接相机热点 DIRECT-xxxx:ILCE-7C"
                binding.btnEmptyAction.text = "重试连接"
                binding.btnEmptyAction.setOnClickListener { reloadCurrent() }
                return@launch
            }

            allEntries.clear()
            allEntries.addAll(entries)
            applyFilter()
            startLazyHeadLoader(host)
        }
    }

    private fun loadSdGallery(treeUri: Uri) {
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.emptyState.visibility = View.GONE

        lifecycleScope.launch {
            val (entries, events) = withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@GalleryPickerActivity, treeUri)
                    ?: return@withContext emptyList<GalleryEntry>() to emptyList<LookEvent>()

                val logUris = mutableListOf<Uri>()
                val zvcDir = root.listFiles().firstOrNull { it.isDirectory && it.name.equals("ZVC", ignoreCase = true) }
                zvcDir?.listFiles()?.forEach { f ->
                    if (f.isFile && f.name?.startsWith("LOOK_LOG", ignoreCase = true) == true) logUris += f.uri
                }
                val parsedEvents = if (logUris.isNotEmpty()) LookParser.parseLookLog(contentResolver, logUris).first else emptyList()

                val jpgs = mutableListOf<Pair<String, DocumentFile>>()
                val dcim = if (root.name.equals("DCIM", ignoreCase = true)) {
                    root
                } else {
                    root.listFiles().firstOrNull { it.isDirectory && it.name.equals("DCIM", ignoreCase = true) }
                }
                if (dcim != null) {
                    for (sub in dcim.listFiles()) {
                        if (sub.isDirectory) {
                            val subName = sub.name?.ifBlank { "DCIM" } ?: "DCIM"
                            for (f in sub.listFiles()) {
                                val nm = f.name ?: continue
                                if (f.isFile && (nm.endsWith(".jpg", true) || nm.endsWith(".jpeg", true))) {
                                    jpgs += subName to f
                                }
                            }
                        }
                    }
                }
                // LivePhoto containers live at the card root: LIVPHOTO/LVxxxxx.JPG (8.3 name, see LivePhoto.mod)
                for (d in root.listFiles()) {
                    if (d.isDirectory && LivePhoto.isLiveDir(d.name)) {
                        val subName = d.name ?: "LIVPHOTO"
                        for (f in d.listFiles()) {
                            val nm = f.name ?: continue
                            if (f.isFile && (nm.endsWith(".jpg", true) || nm.endsWith(".jpeg", true))) {
                                jpgs += subName to f
                            }
                        }
                    }
                }
                val list = jpgs.map { (subName, f) ->
                    val nm = f.name ?: "photo.jpg"
                    val thumb = File(cacheDir, "sd_thumbs/${subName}_${nm}_${f.length()}.jpg")
                    GalleryEntry(
                        key = "sd:${f.uri}",
                        name = nm,
                        sizeBytes = f.length(),
                        isWifi = false,
                        wifiDir = subName,
                        sdUri = f.uri,
                        isLive = LivePhoto.isLiveDir(subName) || LivePhoto.isLiveName(nm),
                        thumbFile = thumb.takeIf { it.exists() && it.length() > 0 }
                    )
                }.sortedWith(compareByDescending<GalleryEntry> { it.wifiDir }.thenByDescending { it.name })
                list to parsedEvents
            }

            fallbackEvents = events
            binding.progressBar.visibility = View.GONE
            binding.progressBar.isIndeterminate = false
            allEntries.clear()
            allEntries.addAll(entries)
            applyFilter()
            startLazyHeadLoader(AppState.getWifiHost(this@GalleryPickerActivity))
        }
    }

    private fun startLazyHeadLoader(host: String) {
        headJob?.cancel()
        val snapshot = allEntries.toList()
        var reportedErr = false
        headJob = lifecycleScope.launch(Dispatchers.IO) {
            for (entry in snapshot) {
                if (!isActive) break
                if (entry.meta != null && entry.thumbFile?.exists() == true) continue
                try {
                    var lastErr: String? = null
                    val headBytes = if (entry.isWifi) {
                        val encName = URLEncoder.encode(entry.name, "UTF-8")
                        val encDir = URLEncoder.encode(entry.wifiDir, "UTF-8")
                        val conn = (URL("$host/api/head?name=$encName&dir=$encDir").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 8000
                        }
                        val code = conn.responseCode
                        if (code == 200) {
                            conn.inputStream.use { it.readBytes() }.also { conn.disconnect() }
                        } else {
                            lastErr = "HTTP $code"
                            conn.disconnect()
                            null
                        }
                    } else {
                        entry.sdUri?.let { readFirstBytes(it, 98304) }
                    }
                    if (headBytes != null && headBytes.isNotEmpty()) {
                        val outFile = if (entry.isWifi) {
                            File(cacheDir, "wifi_thumbs/${entry.wifiDir}_${entry.name}.jpg")
                        } else {
                            File(cacheDir, "sd_thumbs/${entry.wifiDir}_${entry.name}_${entry.sizeBytes}.jpg")
                        }
                        val info = ExifHeadParser.parseAndCacheThumb(headBytes, entry.name, outFile)
                        if (!entry.isLive && LivePhoto.headLooksLive(headBytes)) entry.isLive = true
                        val fixedMeta = info.meta.copy(uri = entry.sdUri ?: Uri.EMPTY)
                        var ev = info.lookEvent
                        var st = info.status
                        if (ev == null && fallbackEvents.isNotEmpty()) {
                            val m = LookParser.matchPhoto(fixedMeta, fallbackEvents)
                            ev = m.first
                            st = m.second
                        }
                        entry.meta = fixedMeta
                        entry.lookEvent = ev
                        entry.status = st
                        if (info.thumbFile != null) {
                            entry.thumbFile = info.thumbFile
                        } else if (!entry.isWifi && entry.sdUri != null) {
                            // Reliable SD fallback: decode downsampled bitmap directly
                            try {
                                val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
                                contentResolver.openInputStream(entry.sdUri)?.use { ins ->
                                    val bmp = BitmapFactory.decodeStream(ins, null, opts)
                                    if (bmp != null) {
                                        val rot = ExifHeadParser.rotateBitmap(bmp, fixedMeta.orientation)
                                        if (rot !== bmp) bmp.recycle()
                                        outFile.parentFile?.mkdirs()
                                        FileOutputStream(outFile).use { fos ->
                                            rot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos)
                                        }
                                        rot.recycle()
                                        entry.thumbFile = outFile
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        } else if (entry.isWifi) {
                            // Wi-Fi fallback (live containers / JPEGs without an EXIF thumbnail):
                            // decode the JPEG prefix already fetched by /api/head (truncated JPEGs
                            // decode partially, which is plenty for a grid thumbnail).
                            try {
                                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                val bmp = BitmapFactory.decodeByteArray(headBytes, 0, headBytes.size, opts)
                                if (bmp != null) {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos ->
                                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, fos)
                                    }
                                    bmp.recycle()
                                    entry.thumbFile = outFile
                                }
                            } catch (_: Exception) {
                            }
                        }
                        withContext(Dispatchers.Main) {
                            val pos = shownEntries.indexOf(entry)
                            if (pos >= 0) adapter.notifyItemChanged(pos)
                            updateFilterSummary()
                        }
                    } else if (lastErr != null && !reportedErr) {
                        reportedErr = true
                        withContext(Dispatchers.Main) {
                            binding.tvHint.text = "缩略图接口异常（$lastErr）· 长按查看原图与滤镜信息"
                        }
                    }
                } catch (e: Exception) {
                    if (!reportedErr && entry.isWifi) {
                        reportedErr = true
                        withContext(Dispatchers.Main) {
                            binding.tvHint.text = "缩略图加载异常：${e.message}"
                        }
                    }
                }
            }
        }
    }

    private fun readFirstBytes(uri: Uri, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(maxBytes)
        val buf = ByteArray(8192)
        contentResolver.openInputStream(uri)?.use { ins ->
            while (out.size() < maxBytes) {
                val want = minOf(buf.size, maxBytes - out.size())
                val n = ins.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun applyFilter() {
        shownEntries.clear()
        for (e in allEntries) {
            if (unsavedOnly && savedNames.contains(e.name)) continue
            if (selectedFilterKeys.isNotEmpty() && !selectedFilterKeys.contains(e.filterLabel())) continue
            shownEntries += e
        }
        binding.tvCount.text = "${shownEntries.size} 张"
        binding.emptyState.visibility = if (shownEntries.isEmpty() && allEntries.isNotEmpty()) View.VISIBLE else View.GONE
        if (shownEntries.isEmpty() && allEntries.isNotEmpty()) {
            binding.tvEmptyText.text = "当前筛选下没有照片"
            binding.btnEmptyAction.text = "清除筛选"
            binding.btnEmptyAction.setOnClickListener {
                selectedFilterKeys.clear()
                unsavedOnly = false
                applyFilter()
            }
        }
        updateFilterSummary()
        adapter.notifyDataSetChanged()
        updateBottomBar()
    }

    private fun updateFilterSummary() {
        binding.tvFilterSummary.text = when {
            selectedFilterKeys.isEmpty() && !unsavedOnly -> "滤镜：全部"
            selectedFilterKeys.isEmpty() && unsavedOnly -> "仅看未保存"
            selectedFilterKeys.size == 1 -> "滤镜：${selectedFilterKeys.first()}"
            else -> "滤镜：${selectedFilterKeys.first()} 等 ${selectedFilterKeys.size} 项"
        }
    }

    private fun showFilterSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_filter_looks, null)
        dialog.setContentView(view)

        val swUnsaved = view.findViewById<SwitchCompat>(R.id.swUnsavedOnly)
        val swLive = view.findViewById<SwitchCompat>(R.id.swLiveTranscode)
        swLive.isChecked = AppState.getLiveTranscode(this)
        swLive.setOnCheckedChangeListener { _, checked -> AppState.setLiveTranscode(this, checked) }
        val llOpts = view.findViewById<LinearLayout>(R.id.llFilterOptions)
        val btnReset = view.findViewById<TextView>(R.id.btnSheetReset)
        val btnApply = view.findViewById<TextView>(R.id.btnSheetApply)

        swUnsaved.isChecked = unsavedOnly
        val tempSel = selectedFilterKeys.toMutableSet()

        val counts = mutableMapOf<String, Int>()
        for (e in allEntries) {
            val k = e.filterLabel()
            counts[k] = (counts[k] ?: 0) + 1
        }
        val sortedKeys = counts.keys.sortedByDescending { counts[it] ?: 0 }

        fun refreshApplyLabel() {
            btnApply.text = if (tempSel.isEmpty()) "应用筛选" else "应用筛选（已选 ${tempSel.size} 项）"
        }

        for (k in sortedKeys) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(if (tempSel.contains(k)) R.drawable.bg_pill_green_soft else R.drawable.bg_card_white_16)
                setPadding(24, 16, 28, 16)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 14 }
            }
            val cb = CheckBox(this).apply {
                isChecked = tempSel.contains(k)
                text = k
                textSize = 14f
                setTextColor(getColor(R.color.ink_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvCnt = TextView(this).apply {
                text = "${counts[k]} 张"
                textSize = 12f
                setTextColor(getColor(R.color.text_secondary))
            }
            cb.setOnCheckedChangeListener { _, checked ->
                if (checked) tempSel.add(k) else tempSel.remove(k)
                row.setBackgroundResource(if (checked) R.drawable.bg_pill_green_soft else R.drawable.bg_card_white_16)
                refreshApplyLabel()
            }
            row.setOnClickListener { cb.isChecked = !cb.isChecked }
            row.addView(cb)
            row.addView(tvCnt)
            llOpts.addView(row)
        }

        refreshApplyLabel()
        btnReset.setOnClickListener {
            tempSel.clear()
            swUnsaved.isChecked = false
            unsavedOnly = false
            selectedFilterKeys.clear()
            applyFilter()
            dialog.dismiss()
        }
        btnApply.setOnClickListener {
            unsavedOnly = swUnsaved.isChecked
            selectedFilterKeys.clear()
            selectedFilterKeys.addAll(tempSel)
            applyFilter()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun updateBottomBar() {
        val sel = shownEntries.filter { it.selected }
        val mb = sel.sumOf { it.sizeBytes } / (1024.0 * 1024.0)
        binding.tvSelectedInfo.text = if (sel.isEmpty()) "已选 0 张" else "已选 ${sel.size} 张 · ${"%.1f".format(mb)} MB"
        binding.btnSaveRaw.text = if (sel.isEmpty()) "保存原图" else "保存原图 (${sel.size})"
        binding.btnGoWatermark.text = if (sel.isEmpty()) "去加水印" else "去加水印 (${sel.size})"
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun showPreviewDialog(startEntry: GalleryEntry) {
        val list = shownEntries.toList()
        var idx = list.indexOf(startEntry).coerceAtLeast(0)
        if (list.isEmpty()) return

        val dlg = Dialog(this, R.style.Theme_A7CWatermark_DarkViewer)
        dlg.setContentView(R.layout.dialog_photo_preview)
        val btnClose = dlg.findViewById<ImageButton>(R.id.btnPrevClose)
        val tvTitle = dlg.findViewById<TextView>(R.id.tvPrevTitle)
        val tvBadge = dlg.findViewById<TextView>(R.id.tvPrevSelectBadge)
        val ivPhoto = dlg.findViewById<ImageView>(R.id.ivPrevPhoto)
        val vBorder = dlg.findViewById<View>(R.id.vPrevBorder)
        val tvSource = dlg.findViewById<TextView>(R.id.tvPrevSource)
        val tvLook = dlg.findViewById<TextView>(R.id.tvPrevLook)
        val tvSub = dlg.findViewById<TextView>(R.id.tvPrevSub)
        val tvExif = dlg.findViewById<TextView>(R.id.tvPrevExif)
        val btnToggle = dlg.findViewById<TextView>(R.id.btnPrevToggle)
        val btnWm = dlg.findViewById<TextView>(R.id.btnPrevWatermark)

        val host = AppState.getWifiHost(this)
        var loadJob: Job? = null

        fun updateSelectionUi(entry: GalleryEntry) {
            tvBadge.text = if (entry.selected) "已选" else "未选"
            tvBadge.setBackgroundResource(if (entry.selected) R.drawable.bg_pill_green else R.drawable.bg_pill_alt)
            tvBadge.setTextColor(getColor(if (entry.selected) R.color.surface_white else R.color.ink_primary))
            btnToggle.text = if (entry.selected) "取消勾选" else "勾选"
            if (entry.selected) {
                vBorder.visibility = View.VISIBLE
                vBorder.background = GradientDrawable().apply {
                    setColor(0x00000000)
                    cornerRadius = 18f
                    setStroke(10, getColor(R.color.accent_green))
                }
            } else {
                vBorder.visibility = View.GONE
            }
            val selCount = list.count { it.selected }
            btnWm.text = if (selCount > 1) "批量加水印 ($selCount)" else "单张加水印"
        }

        fun toggleCurrent() {
            Haptics.tap(ivPhoto)
            val entry = list[idx]
            entry.selected = !entry.selected
            updateSelectionUi(entry)
            val pos = shownEntries.indexOf(entry)
            if (pos >= 0) adapter.notifyItemChanged(pos) else adapter.notifyDataSetChanged()
            updateBottomBar()
        }

        fun showAt(newIdx: Int) {
            if (newIdx !in list.indices) return
            idx = newIdx
            val entry = list[idx]
            loadJob?.cancel()

            tvTitle.text = if (entry.isLive) "${entry.name} · LIVE  (${idx + 1}/${list.size})" else "${entry.name}  (${idx + 1}/${list.size})"
            updateSelectionUi(entry)
            ivPhoto.setImageBitmap(null)
            entry.thumbFile?.takeIf { it.exists() }?.let {
                ivPhoto.setImageBitmap(BitmapFactory.decodeFile(it.absolutePath))
            }
            tvSource.text = entry.status.ifBlank { "EXIF 读取中" }
            tvLook.text = if (entry.isLive) "LivePhoto · 导出时压缩" else entry.filterLabel()
            val ev = entry.lookEvent
            tvSub.text = if (ev != null) "强度 ${ev.strength}%  ·  槽位 #${ev.slot}" else ""
            val m = entry.meta
            tvExif.text = listOfNotNull(m?.camera, m?.focalLength, m?.aperture, m?.shutter, m?.iso)
                .filter { it.isNotBlank() }.joinToString("  ·  ")

            loadJob = lifecycleScope.launch {
                val origBmp = withContext(Dispatchers.IO) {
                    try {
                        if (!entry.isWifi && entry.sdUri != null) {
                            val pm = (entry.meta ?: PhotoMeta(entry.sdUri, entry.name)).copy(uri = entry.sdUri)
                            WatermarkRenderer.decodeOrientedBitmap(contentResolver, pm, maxSide = 1800)
                        } else if (entry.isWifi) {
                            val f = downloadWifiOriginal(host, entry)
                            if (f != null && f.exists()) {
                                val pm = (entry.meta ?: PhotoMeta(Uri.fromFile(f), entry.name)).copy(uri = Uri.fromFile(f))
                                WatermarkRenderer.decodeOrientedBitmap(contentResolver, pm, maxSide = 1800)
                            } else null
                        } else null
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (origBmp != null && dlg.isShowing && list[idx] === entry) {
                    ivPhoto.setImageBitmap(origBmp)
                    tvSource.text = "${entry.status.ifBlank { "EXIF 直读" }} · 高清原图"
                }
            }
        }

        val gd = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                toggleCurrent()
                return true
            }
            override fun onFling(
                e1: android.view.MotionEvent?,
                e2: android.view.MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null || list.size <= 1) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (kotlin.math.abs(dx) > 80 && kotlin.math.abs(dx) > kotlin.math.abs(dy) && kotlin.math.abs(velocityX) > 200) {
                    if (dx < 0 && idx < list.size - 1) {
                        showAt(idx + 1)
                        return true
                    } else if (dx > 0 && idx > 0) {
                        showAt(idx - 1)
                        return true
                    }
                }
                return false
            }
        })
        ivPhoto.setOnTouchListener { _, ev -> gd.onTouchEvent(ev) }
        tvBadge.setOnClickListener { toggleCurrent() }
        btnToggle.setOnClickListener { toggleCurrent() }
        btnClose.setOnClickListener { dlg.dismiss() }
        btnWm.setOnClickListener {
            Haptics.confirm(it)
            dlg.dismiss()
            val selList = list.filter { e -> e.selected }
            val targets = if (selList.size > 1) selList else listOf(list[idx])
            sendEntriesToWatermark(targets)
        }
        dlg.setOnDismissListener { loadJob?.cancel() }

        showAt(idx)
        dlg.show()
    }

    private val originalLock = kotlinx.coroutines.sync.Mutex()
    private val originalSession = java.util.UUID.randomUUID().toString()
    private val verifiedLengths = mutableMapOf<File, Long>()

    private fun isSafeSingleName(name: String): Boolean {
        return name.isNotBlank() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains("..") &&
            name != "."
    }

    private fun completeOriginal(file: File, bytes: Long, live: Boolean = false): Boolean {
        if (bytes < 4 || !file.isFile || file.length() != bytes) return false
        return try {
            java.io.RandomAccessFile(file, "r").use {
                if (it.readUnsignedShort() != 0xffd8) return false
                // Live containers are  FFD8 ... FFD9 | MP4  — they do not end with FFD9, so only
                // the JPEG SOI marker + exact length can be verified for them.
                if (live) return true
                it.seek(bytes - 2)
                it.readUnsignedShort() == 0xffd9
            }
        } catch (_: java.io.IOException) {
            false
        }
    }

    private suspend fun downloadWifiOriginal(host: String, entry: GalleryEntry): File? {
        if (!isSafeSingleName(entry.name) || !isSafeSingleName(entry.wifiDir)) return null
        originalLock.lock()
        try {
            val dir = File(cacheDir, "wifi_photos_v3/$originalSession/${entry.wifiDir}/${entry.sizeBytes}")
            if (!dir.mkdirs() && !dir.isDirectory) return null
            val dst = File(dir, entry.name)
            verifiedLengths[dst]?.let { if (completeOriginal(dst, it, entry.isLive)) return dst }
            val encName = URLEncoder.encode(entry.name, "UTF-8")
            val encDir = URLEncoder.encode(entry.wifiDir, "UTF-8")
            val url = URL("$host/api/photo?name=$encName&dir=$encDir")
            repeat(2) { attempt ->
                try {
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000
                        readTimeout = 30000
                        setRequestProperty("Accept-Encoding", "identity")
                    }
                    try {
                        if (conn.responseCode != 200) return@repeat
                        val expected = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: entry.sizeBytes
                        if (expected < 4 || (entry.sizeBytes > 0L && expected < entry.sizeBytes)) return@repeat
                        val tmp = File.createTempFile("wifi", ".part", dir)
                        try {
                            val bytes = conn.inputStream.use { input ->
                                FileOutputStream(tmp).use { out -> input.copyTo(out) }
                            }
                            if (bytes != expected || !completeOriginal(tmp, expected, entry.isLive)) return@repeat
                            if (dst.exists()) dst.delete()
                            if (!tmp.renameTo(dst)) return null
                            verifiedLengths[dst] = bytes
                            return dst
                        } finally {
                            if (tmp.exists()) tmp.delete()
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: java.io.IOException) {
                    if (attempt == 1) return null
                }
            }
            return null
        } finally {
            originalLock.unlock()
        }
    }

    private data class LiveExportSummary(
        val ok: Boolean,
        val inBytes: Long,
        val outBytes: Long,
        val note: String,
        val remuxed: Boolean = false
    )

    private fun fmtMb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)

    /**
     * Rebuild an LVxxxxx.JPG into [outUri]: the cover JPEG stays byte-for-byte, the appended MP4
     * is replaced by its optimized version (when it got smaller) and the XMP MicroVideoOffset is
     * rewritten to the new MP4 size. Already-HEVC clips are remuxed bit-exact (audio PCM→AAC,
     * rtmd dropped); H.264 clips are transcoded to HEVC by LivePhotoTranscoder. Everything is
     * streamed; the 40-80 MB source is never loaded into memory.
     */
    private fun readFileHead(file: File, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(maxBytes)
        val buf = ByteArray(8192)
        file.inputStream().use { ins ->
            while (out.size() < maxBytes) {
                val want = minOf(buf.size, maxBytes - out.size())
                val n = ins.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun exportLiveEntry(
        e: GalleryEntry,
        outUri: Uri,
        transcode: Boolean,
        localSrc: File? = null,
        onProgress: ((Int) -> Unit)? = null
    ): LiveExportSummary {
        val uri = e.sdUri
        if (uri == null && localSrc == null) return LiveExportSummary(false, 0, 0, "no uri")
        val totalSize = if (localSrc != null) localSrc.length() else e.sizeBytes
        fun openSrc(): java.io.InputStream? =
            if (localSrc != null) localSrc.inputStream() else uri?.let { contentResolver.openInputStream(it) }
        val head = if (localSrc != null) readFileHead(localSrc, 65536) else readFirstBytes(uri!!, 65536)
        val layout = LivePhoto.parseHead(head, totalSize)
            ?: return LiveExportSummary(false, 0, 0, "非 Live 结构")
        val tmpDir = File(cacheDir, "live_tmp").apply { mkdirs() }
        val srcMp4 = File(tmpDir, "src_${System.nanoTime()}.mp4")
        val outMp4 = File(tmpDir, "out_${System.nanoTime()}.mp4")
        try {
            openSrc()?.use { ins ->
                FileOutputStream(srcMp4).use { fos ->
                    LivePhoto.copyRange(ins, layout.jpegLen, layout.mp4Size, fos)
                }
            } ?: return LiveExportSummary(false, 0, 0, "无法读取源文件")

            var mp4File = srcMp4
            var note = "原视频"
            var remuxed = false
            if (transcode) {
                val oc = LivePhotoTranscoder.transcode(srcMp4, outMp4, onProgress = onProgress)
                if (oc.ok && outMp4.length() > 0 && outMp4.length() < srcMp4.length()) {
                    mp4File = outMp4
                    remuxed = oc.remuxed
                    note = (if (oc.remuxed) "HEVC 直拷 ${oc.fps}fps" else "${oc.codec} ${oc.fps}fps") +
                        if (oc.audio) "+AAC" else "（无音轨）"
                } else {
                    note = "压缩未生效: ${oc.message}"
                }
            }
            val newMp4Size = mp4File.length()
            val xmp = LivePhoto.buildXmpSegment(newMp4Size)
            val bodyLen = layout.jpegLen - layout.bodyStart
            val expected = 2L + xmp.size + layout.keptLeadingSegments.size + bodyLen + newMp4Size

            var written = 0L
            contentResolver.openOutputStream(outUri)?.use { out ->
                out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                out.write(xmp)
                out.write(layout.keptLeadingSegments)
                written += 2L + xmp.size + layout.keptLeadingSegments.size
                openSrc()?.use { ins ->
                    written += LivePhoto.copyRange(ins, layout.bodyStart.toLong(), bodyLen, out)
                } ?: return LiveExportSummary(false, 0, 0, "无法读取源文件")
                written += mp4File.inputStream().use { it.copyTo(out, 1 shl 16) }
                out.flush()
            } ?: return LiveExportSummary(false, 0, 0, "无法打开相册输出流")
            if (written != expected) {
                return LiveExportSummary(false, totalSize, written, "回封大小不符 $written/$expected")
            }
            return LiveExportSummary(true, totalSize, expected, note, remuxed)
        } finally {
            srcMp4.delete()
            outMp4.delete()
        }
    }

    private fun saveSelectedOriginals() {
        val sel = shownEntries.filter { it.selected }
        if (sel.isEmpty()) {
            Toast.makeText(this, "请先勾选要保存的照片", Toast.LENGTH_SHORT).show()
            return
        }
        if (exporting) {
            Toast.makeText(this, "正在导出，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        val liveSel = sel.filter { it.isLive }
        if (liveSel.isEmpty()) {
            startSaveOriginals(sel, AppState.getLiveTranscode(this))
            return
        }
        val liveMb = liveSel.sumOf { it.sizeBytes }
        AlertDialog.Builder(this)
            .setTitle("检测到 ${liveSel.size} 张 Live 图")
            .setMessage(
                "是否在导出时压缩内嵌视频？（自动识别编码）\n\n" +
                    "· 机内已是 HEVC：仅压缩，不重新编码视频（画质无损），丢多余元数据轨、声音转 AAC。\n" +
                    "· 机内是 H.264：转码为 HEVC，体积约缩小 80–95%，画质略有损失、声音转 AAC 保留。\n\n" +
                    "原 ${fmtMb(liveMb)}。\n" +
                    "「原样保存」：保持相机原始文件大小。"
            )
            .setPositiveButton("压缩导出") { _, _ ->
                AppState.setLiveTranscode(this, true)
                startSaveOriginals(sel, true)
            }
            .setNeutralButton("原样保存") { _, _ ->
                AppState.setLiveTranscode(this, false)
                startSaveOriginals(sel, false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun isDuplicateNameError(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            if (t is android.database.sqlite.SQLiteConstraintException) return true
            val m = t.message ?: ""
            if (m.contains("UNIQUE constraint failed", true) || m.contains("SQLITE_CONSTRAINT", true)) return true
            t = t.cause
        }
        return false
    }

    private fun withNumberSuffix(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    /**
     * Insert a new MediaStore image row. Some ROMs (HyperOS) throw
     * SQLiteConstraintException: UNIQUE constraint failed: files._data when a file with the same
     * name already exists in Pictures/A7C原图 instead of auto-renaming, so retry with "name (1).ext"
     * style suffixes and return the name that actually got accepted.
     */
    private fun insertPhotoRow(desiredName: String): Pair<Uri?, String> {
        var candidate = desiredName
        var n = 0
        while (true) {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, candidate)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/A7C原图")
                    // keep the row hidden from Gallery until the full LV (JPEG+MP4) is written
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            try {
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) return uri to candidate
                if (n >= 200) return null to candidate
            } catch (e: Exception) {
                if (!isDuplicateNameError(e)) throw e
            }
            n++
            candidate = withNumberSuffix(desiredName, n)
        }
    }

    /**
     * Flip IS_PENDING 1 -> 0 so MediaProvider rescans the finished file (size / dimensions / date
     * taken) and Gallery can list it. Without this the freshly inserted row keeps its insert-time
     * metadata (0 bytes) and the photo never shows up in the album. Also pokes MediaScanner as a
     * belt-and-braces refresh for ROMs that skip the scan on pending-clear.
     */
    private fun finalizePhotoRow(uri: Uri, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            var ok = false
            for (attempt in 0 until 3) {
                try {
                    val cv = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    val n = contentResolver.update(uri, cv, null, null)
                    if (n >= 1) {
                        ok = true
                        break
                    }
                } catch (_: Exception) {
                }
            }
            if (!ok) return false
        }
        try {
            val path = File(
                Environment.getExternalStorageDirectory(),
                "${Environment.DIRECTORY_PICTURES}/A7C原图/$displayName"
            ).absolutePath
            MediaScannerConnection.scanFile(applicationContext, arrayOf(path), arrayOf("image/jpeg"), null)
        } catch (_: Exception) {
        }
        return true
    }

    private fun startSaveOriginals(sel: List<GalleryEntry>, liveTranscode: Boolean) {
        val host = AppState.getWifiHost(this)
        exporting = true
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = false
        binding.progressBar.max = sel.size
        binding.progressBar.progress = 0
        val pd = ExportProgressDialog(this)
        progressDialog = pd
        pd.show()
        pd.update(0, sel.size, sel.first().name, "准备中…", 0f)

        lifecycleScope.launch {
            val savedList = mutableListOf<String>()
            val failures = mutableListOf<String>()
            val renames = mutableListOf<String>()
            var liveDone = 0
            var liveRemux = 0
            var liveReenc = 0
            var liveFail = 0
            var liveIn = 0L
            var liveOut = 0L
            try {
                withContext(Dispatchers.IO) {
                    for ((i, e) in sel.withIndex()) {
                        runOnUiThread { pd.update(i, sel.size, e.name, "准备中…", 0f) }
                        var liveSummary: LiveExportSummary? = null
                        var failReason = ""
                        var outUri: Uri? = null
                        var savedAsName: String? = null
                        var ok = false
                        ok = try {
                            val (rowUri, rowName) = insertPhotoRow(e.name)
                            outUri = rowUri
                            savedAsName = rowName
                            val uriNow = outUri
                            if (uriNow != null) {
                                var wrote = false
                                if (e.isLive && liveTranscode) {
                                    runOnUiThread {
                                        pd.update(
                                            i, sel.size, e.name,
                                            if (e.isWifi) "下载原图（Wi-Fi）" else "压缩视频", 0f
                                        )
                                    }
                                    try {
                                        val localSrc: File? = if (e.isWifi) {
                                            downloadWifiOriginal(host, e)
                                                ?: throw java.io.IOException("Wi-Fi 下载失败")
                                        } else null
                                        runOnUiThread { pd.update(i, sel.size, e.name, "压缩视频", 0f) }
                                        val r = exportLiveEntry(e, uriNow, true, localSrc) { pct ->
                                            runOnUiThread { pd.update(i, sel.size, e.name, "压缩视频", pct / 100f) }
                                        }
                                        if (r.ok) {
                                            liveSummary = r
                                            wrote = true
                                        } else {
                                            failReason = "压缩导出失败: ${r.note}"
                                        }
                                    } catch (ex: Exception) {
                                        failReason = "压缩导出异常: ${ex.javaClass.simpleName}: ${ex.message}"
                                    }
                                }
                                if (!wrote) {
                                    // plain byte-for-byte copy (non-live originals, or Live fallback)
                                    runOnUiThread {
                                        pd.update(
                                            i, sel.size, e.name,
                                            if (e.isLive) "写入相册（原样保存）" else "写入相册", 0.35f
                                        )
                                    }
                                    var copied = 0L
                                    contentResolver.openOutputStream(uriNow)?.use { out ->
                                        if (e.isWifi) {
                                            val f = downloadWifiOriginal(host, e)
                                                ?: throw java.io.IOException("Wi-Fi 下载失败")
                                            f.inputStream().use { copied = it.copyTo(out) }
                                        } else {
                                            val su = e.sdUri ?: throw java.io.IOException("缺少来源 URI")
                                            val ins = contentResolver.openInputStream(su)
                                                ?: throw java.io.IOException("无法打开来源文件")
                                            ins.use { copied = it.copyTo(out) }
                                        }
                                        out.flush()
                                    } ?: throw java.io.IOException("无法打开相册输出流")
                                    if (copied <= 0L) throw java.io.IOException("写入 0 字节")
                                    if (!e.isWifi && e.sizeBytes > 0 && copied != e.sizeBytes) {
                                        throw java.io.IOException("写入不完整 $copied/${e.sizeBytes}")
                                    }
                                    runOnUiThread { pd.update(i, sel.size, e.name, "写入相册", 0.9f) }
                                }
                                true
                            } else {
                                failReason = "无法在相册创建条目"
                                false
                            }
                        } catch (ex: Exception) {
                            if (failReason.isBlank()) {
                                failReason = "${ex.javaClass.simpleName}: ${ex.message}"
                            }
                            false
                        }
                        // clear IS_PENDING so MediaProvider rescans the finished file and Gallery
                        // actually lists it; if that fails the row would stay invisible -> fail
                        if (ok) {
                            val fu = outUri
                            val fn = savedAsName
                            if (fu != null && fn != null && !finalizePhotoRow(fu, fn)) {
                                ok = false
                                failReason = "相册条目落盘失败（无法清除 IS_PENDING）"
                            }
                        }
                        if (!ok) {
                            failures += "${e.name}：$failReason"
                            // drop the empty MediaStore row left behind by the failed write
                            outUri?.let { u ->
                                try {
                                    contentResolver.delete(u, null, null)
                                } catch (_: Exception) {
                                }
                            }
                        } else {
                            savedList += e.name
                            val sn = savedAsName
                            if (sn != null && sn != e.name) renames += "${e.name} → $sn"
                        }
                        liveSummary?.let {
                            liveDone++
                            liveIn += it.inBytes
                            liveOut += it.outBytes
                            if (it.remuxed) liveRemux++ else liveReenc++
                        }
                        if (ok && e.isLive && liveTranscode && liveSummary == null) liveFail++
                        runOnUiThread { pd.update(i + 1, sel.size, e.name, if (ok) "完成" else "失败，已跳过", 1f) }
                        withContext(Dispatchers.Main) {
                            binding.progressBar.progress = i + 1
                        }
                    }
                }
                AppState.markSaved(this@GalleryPickerActivity, savedList)
                savedNames = AppState.getSavedNames(this@GalleryPickerActivity)
                adapter.notifyDataSetChanged()
                pd.dismiss()
                progressDialog = null
                binding.progressBar.visibility = View.GONE
                val liveNote = buildString {
                    if (liveDone > 0) {
                        val mix = buildString {
                            if (liveRemux > 0) append("HEVC 直拷 $liveRemux 张")
                            if (liveReenc > 0) {
                                if (isNotEmpty()) append("、")
                                append("转码 HEVC $liveReenc 张")
                            }
                        }
                        append("，其中 Live 压缩 $liveDone 张（$mix，${fmtMb(liveIn)}→${fmtMb(liveOut)}）")
                    }
                    if (liveFail > 0) append("，$liveFail 张 Live 压缩失败已原样保存")
                    if (renames.isNotEmpty()) append("，${renames.size} 张重名另存为（${renames.first()}${if (renames.size > 1) " 等" else ""}）")
                }
                Toast.makeText(
                    this@GalleryPickerActivity,
                    "已保存 ${savedList.size}/${sel.size} 张原图至 Pictures/A7C原图$liveNote",
                    Toast.LENGTH_LONG
                ).show()
                if (failures.isNotEmpty()) {
                    val msg = AlertDialog.Builder(this@GalleryPickerActivity)
                        .setTitle("导出失败 ${failures.size} 张")
                        .setMessage(failures.joinToString("\n\n"))
                        .setPositiveButton("知道了", null)
                        .create()
                    msg.show()
                    msg.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
                }
            } finally {
                pd.dismiss()
                progressDialog = null
                binding.progressBar.visibility = View.GONE
                exporting = false
            }
        }
    }

    override fun onDestroy() {
        progressDialog?.dismiss()
        progressDialog = null
        exporting = false
        super.onDestroy()
    }

    private fun sendSelectedToWatermark() {
        val sel = shownEntries.filter { it.selected }
        if (sel.isEmpty()) {
            Toast.makeText(this, "请先勾选要加水印的照片", Toast.LENGTH_SHORT).show()
            return
        }
        sendEntriesToWatermark(sel)
    }

    private fun sendEntriesToWatermark(all: List<GalleryEntry>) {
        val liveSkipped = all.count { it.isLive }
        val sel = all.filter { !it.isLive }
        if (liveSkipped > 0) {
            Toast.makeText(
                this,
                "Live 照片暂不支持加水印，已跳过 $liveSkipped 张（请用「保存原图」导出并自动转码）",
                Toast.LENGTH_LONG
            ).show()
        }
        if (sel.isEmpty()) return
        val host = AppState.getWifiHost(this)
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = false
        binding.progressBar.max = sel.size
        binding.progressBar.progress = 0

        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                val res = mutableListOf<PhotoItem>()
                for ((i, e) in sel.withIndex()) {
                    val downloadedFile = if (e.isWifi) downloadWifiOriginal(host, e) else null
                    val uri = if (e.isWifi) {
                        downloadedFile?.let { Uri.fromFile(it) }
                    } else {
                        e.sdUri
                    }
                    if (uri != null) {
                        var meta = (e.meta ?: PhotoMeta(uri, e.name, null, "", "", "", "", "", 1, "")).copy(uri = uri)
                        var ev = e.lookEvent
                        var st = e.status.ifBlank { "EXIF直读" }
                        if (ev == null && downloadedFile != null && downloadedFile.exists()) {
                            try {
                                val headBuf = ByteArray(minOf(98304L, downloadedFile.length()).toInt())
                                downloadedFile.inputStream().use { ins ->
                                    var off = 0
                                    while (off < headBuf.size) {
                                        val n = ins.read(headBuf, off, headBuf.size - off)
                                        if (n <= 0) break
                                        off += n
                                    }
                                }
                                val parsed = ExifHeadParser.parseAndCacheThumb(
                                    headBuf,
                                    e.name,
                                    File(cacheDir, "wifi_thumbs/${e.wifiDir}_${e.name}.jpg")
                                )
                                meta = parsed.meta.copy(uri = uri)
                                if (parsed.lookEvent != null) {
                                    ev = parsed.lookEvent
                                    st = parsed.status
                                }
                            } catch (_: Exception) {
                            }
                        }
                        res += PhotoItem(meta, ev, st)
                    }
                    withContext(Dispatchers.Main) {
                        binding.progressBar.progress = i + 1
                    }
                }
                res
            }
            binding.progressBar.visibility = View.GONE
            if (items.isEmpty()) {
                Toast.makeText(this@GalleryPickerActivity, "读取原图失败", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val thumbMap = mutableMapOf<String, File>()
            for (e in sel) {
                e.thumbFile?.takeIf { it.exists() }?.let { thumbMap[e.name] = it }
            }
            AppState.handoffPhotos = items
            AppState.handoffThumbs = thumbMap
            startActivity(Intent(this@GalleryPickerActivity, MainActivity::class.java))
        }
    }

    private inner class ThumbAdapter : RecyclerView.Adapter<ThumbAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivThumb: ImageView = v.findViewById(R.id.ivThumb)
            val vBorder: View = v.findViewById(R.id.vSelectBorder)
            val tvLook: TextView = v.findViewById(R.id.tvLookBadge)
            val flCheck: FrameLayout = v.findViewById(R.id.flCheck)
            val ivCheck: ImageView = v.findViewById(R.id.ivCheck)
            val tvSaved: TextView = v.findViewById(R.id.tvSavedBadge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_gallery_thumb, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = shownEntries.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val e = shownEntries[position]
            val f = e.thumbFile
            if (f != null && f.exists()) {
                h.ivThumb.setImageBitmap(BitmapFactory.decodeFile(f.absolutePath))
            } else {
                h.ivThumb.setImageDrawable(null)
            }

            val badge = if (e.isLive) "LIVE" else e.shortBadge()
            if (badge.isNotBlank()) {
                h.tvLook.visibility = View.VISIBLE
                h.tvLook.text = badge
            } else {
                h.tvLook.visibility = View.GONE
            }

            h.tvSaved.visibility = if (savedNames.contains(e.name)) View.VISIBLE else View.GONE

            if (e.selected) {
                h.vBorder.visibility = View.VISIBLE
                h.vBorder.background = GradientDrawable().apply {
                    setColor(0x00000000)
                    setStroke(8, getColor(R.color.accent_green))
                }
                h.flCheck.setBackgroundResource(R.drawable.bg_pill_green)
                h.ivCheck.visibility = View.VISIBLE
            } else {
                h.vBorder.visibility = View.GONE
                h.flCheck.setBackgroundResource(R.drawable.bg_pill_white)
                h.ivCheck.visibility = View.GONE
            }

            h.itemView.setOnClickListener {
                Haptics.tap(it)
                e.selected = !e.selected
                notifyItemChanged(position)
                updateBottomBar()
            }
            h.itemView.setOnLongClickListener {
                Haptics.confirm(it)
                showPreviewDialog(e)
                true
            }
        }
    }
}
