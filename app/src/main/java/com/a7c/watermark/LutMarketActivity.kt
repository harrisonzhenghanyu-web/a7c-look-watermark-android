package com.a7c.watermark

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityLutMarketBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class LutMarketActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLutMarketBinding
    private var sdRootUri: Uri? = null
    private var allPacks: List<MarketPack> = emptyList()
    private var selectedCategory: String = "全部"
    private var searchQuery: String = ""
    private var pendingSdPack: MarketPack? = null
    private val downloadingIds = mutableSetOf<String>()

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
            AppState.setSdTreeUri(this, uri)
            val pack = pendingSdPack
            pendingSdPack = null
            if (pack != null) {
                writePackToSd(pack)
            }
        } else {
            pendingSdPack = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLutMarketBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sdRootUri = intent.getStringExtra("sd_tree_uri")?.let { Uri.parse(it) } ?: AppState.getSdTreeUri(this)

        binding.btnBack.setOnClickListener { Haptics.tap(it); finish() }
        binding.btnRefresh.setOnClickListener { Haptics.tap(it); loadCatalog(forceRefresh = true) }
        binding.btnSource.setOnClickListener { Haptics.tap(it); showSourceDialog() }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadCatalog(forceRefresh = false)
    }

    private fun showSourceDialog() {
        val cur = AppState.getMarketCatalogUrl(this)
        val et = EditText(this).apply {
            setText(cur)
            setSelection(cur.length)
            setPadding(48, 32, 48, 24)
            textSize = 13f
        }
        AlertDialog.Builder(this)
            .setTitle("市场清单地址 (catalog.json)")
            .setMessage("默认指向官方 GitHub 静态仓库，你也可以填入自定义镜像 / CDN 地址。")
            .setView(et)
            .setPositiveButton("保存并刷新") { _, _ ->
                AppState.setMarketCatalogUrl(this, et.text.toString())
                loadCatalog(forceRefresh = true)
            }
            .setNeutralButton("恢复默认") { _, _ ->
                AppState.setMarketCatalogUrl(this, AppState.DEFAULT_MARKET_CATALOG_URL)
                loadCatalog(forceRefresh = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun loadCatalog(forceRefresh: Boolean) {
        val url = AppState.getMarketCatalogUrl(this)
        if (!forceRefresh) {
            val cached = MarketRepository.readCachedCatalog(this)
            if (cached != null) {
                allPacks = cached.packs
                binding.tvStatus.text = "已加载本地缓存（${allPacks.size} 个包），正在同步最新清单…"
                renderCategories()
                renderList()
            } else {
                binding.tvStatus.text = "正在连接市场仓库…"
            }
        } else {
            binding.tvStatus.text = "正在刷新市场清单…"
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                MarketRepository.fetchCatalog(this@LutMarketActivity, url)
            }
            result.onSuccess { catalog ->
                allPacks = catalog.packs
                val datePart = catalog.updatedAt.take(10)
                val suffix = if (datePart.isNotBlank()) " · 更新于 $datePart" else ""
                binding.tvStatus.text = "在线已同步 ${allPacks.size} 个滤镜包$suffix"
                renderCategories()
                renderList()
            }.onFailure { err ->
                if (allPacks.isNotEmpty()) {
                    binding.tvStatus.text = "离线模式（${allPacks.size} 个缓存包）· 无法连接清单"
                } else {
                    binding.tvStatus.text = "加载失败：${err.message ?: "请检查网络或源地址"}"
                    renderCategories()
                    renderList()
                }
            }
        }
    }

    private fun renderCategories() {
        binding.llCategories.removeAllViews()
        val cats = linkedSetOf("全部", "已下载")
        for (p in allPacks) {
            for (c in p.categories) cats.add(c)
        }
        if (selectedCategory !in cats) selectedCategory = "全部"

        for (cat in cats) {
            val active = cat == selectedCategory
            val chip = TextView(this).apply {
                text = cat
                textSize = 12f
                setPadding(28, 12, 28, 12)
                if (active) {
                    setBackgroundResource(R.drawable.bg_pill_ink)
                    setTextColor(Color.parseColor("#FFFFFF"))
                } else {
                    setBackgroundResource(R.drawable.bg_pill_alt)
                    setTextColor(Color.parseColor("#161614"))
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.rightMargin = 12
                layoutParams = lp
                setOnClickListener {
                    Haptics.tap(this)
                    selectedCategory = cat
                    renderCategories()
                    renderList()
                }
            }
            binding.llCategories.addView(chip)
        }
    }

    private fun filteredPacks(): List<MarketPack> {
        val q = searchQuery.lowercase()
        return allPacks.filter { p ->
            val catOk = when (selectedCategory) {
                "全部" -> true
                "已下载" -> MarketRepository.isDownloaded(this, p)
                else -> p.categories.any { it.equals(selectedCategory, ignoreCase = true) }
            }
            val qOk = q.isEmpty() ||
                p.name.lowercase().contains(q) ||
                p.author.lowercase().contains(q) ||
                p.description.lowercase().contains(q) ||
                p.categories.any { it.lowercase().contains(q) } ||
                p.looks.any { it.lowercase().contains(q) }
            catOk && qOk
        }
    }

    private fun renderList() {
        binding.llMarketList.removeAllViews()
        val list = filteredPacks()
        if (list.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (allPacks.isEmpty()) {
                    "暂未获取到滤镜包\n\n请确认联网后点「刷新」，或在右上角「源地址」配置你的 catalog.json 仓库地址。\n连上相机 Wi-Fi 时仅展示已下载缓存。"
                } else {
                    "没有符合条件的滤镜包"
                }
                setTextColor(Color.parseColor("#68665F"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(36, 120, 36, 48)
            }
            binding.llMarketList.addView(empty)
            return
        }

        for (pack in list) {
            val downloaded = MarketRepository.isDownloaded(this, pack)
            val updatable = MarketRepository.hasUpdate(this, pack)
            val isDownloading = pack.id in downloadingIds

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card_white_16)
                setPadding(24, 22, 24, 20)
                elevation = 2f
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 16
                layoutParams = lp
                setOnClickListener {
                    Haptics.tap(this)
                    showDetailDialog(pack)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val thumbSize = (64 * resources.displayMetrics.density).toInt()
            val thumbWrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize)
                setBackgroundResource(R.drawable.bg_pill_green_soft)
            }
            val tvFallback = TextView(this).apply {
                text = "LUT"
                textSize = 12f
                setTextColor(Color.parseColor("#11A358"))
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val ivThumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                visibility = View.GONE
            }
            thumbWrap.addView(tvFallback)
            thumbWrap.addView(ivThumb)
            topRow.addView(thumbWrap)

            val coverUrl = pack.coverAfterUrl.ifBlank { pack.coverBeforeUrl }
            if (coverUrl.isNotBlank()) {
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        MarketRepository.loadImage(this@LutMarketActivity, coverUrl)
                    }
                    if (bmp != null) {
                        ivThumb.setImageBitmap(bmp)
                        ivThumb.visibility = View.VISIBLE
                        tvFallback.visibility = View.GONE
                    }
                }
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(22, 0, 12, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this).apply {
                text = pack.name
                textSize = 15f
                setTextColor(Color.parseColor("#161614"))
            }
            val lookCount = if (pack.looks.isNotEmpty()) "${pack.looks.size} 款" else "滤镜包"
            val sizeKb = if (pack.sizeBytes > 0) " · ${(pack.sizeBytes / 1024L).coerceAtLeast(1L)} KB" else ""
            val tvMeta = TextView(this).apply {
                text = "${pack.author} · v${pack.version} · $lookCount$sizeKb"
                textSize = 12f
                setTextColor(Color.parseColor("#68665F"))
            }
            infoCol.addView(tvTitle)
            infoCol.addView(tvMeta)
            if (pack.categories.isNotEmpty()) {
                val tvCats = TextView(this).apply {
                    text = pack.categories.joinToString(" / ")
                    textSize = 11f
                    setTextColor(Color.parseColor("#11A358"))
                    setPadding(0, 4, 0, 0)
                }
                infoCol.addView(tvCats)
            }
            topRow.addView(infoCol)

            val statusPill = TextView(this).apply {
                textSize = 11f
                setPadding(18, 8, 18, 8)
                when {
                    isDownloading -> {
                        text = "下载中…"
                        setTextColor(Color.parseColor("#68665F"))
                        setBackgroundResource(R.drawable.bg_pill_alt)
                    }
                    updatable -> {
                        text = "有更新"
                        setTextColor(Color.parseColor("#161614"))
                        setBackgroundResource(R.drawable.bg_pill_amber)
                    }
                    downloaded -> {
                        text = "已缓存"
                        setTextColor(Color.parseColor("#11A358"))
                        setBackgroundResource(R.drawable.bg_pill_green_soft)
                    }
                    else -> {
                        text = "云端"
                        setTextColor(Color.parseColor("#68665F"))
                        setBackgroundResource(R.drawable.bg_pill_alt)
                    }
                }
            }
            topRow.addView(statusPill)
            card.addView(topRow)

            if (pack.description.isNotBlank()) {
                val tvDesc = TextView(this).apply {
                    text = pack.description
                    textSize = 12f
                    setTextColor(Color.parseColor("#68665F"))
                    maxLines = 2
                    setPadding(0, 12, 0, 0)
                }
                card.addView(tvDesc)
            }

            // 底部按钮行
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, 16, 0, 0)
            }

            if (!downloaded || updatable) {
                val btnDl = TextView(this).apply {
                    text = when {
                        isDownloading -> "正在校验…"
                        updatable -> "更新到本地"
                        else -> "下载到缓存"
                    }
                    textSize = 12f
                    setTextColor(Color.parseColor("#FFFFFF"))
                    setBackgroundResource(if (isDownloading) R.drawable.bg_pill_ink else R.drawable.bg_pill_green)
                    setPadding(26, 12, 26, 12)
                    isEnabled = !isDownloading
                    setOnClickListener {
                        Haptics.tap(this)
                        downloadPack(pack)
                    }
                }
                btnRow.addView(btnDl)
            }

            if (downloaded) {
                val btnSd = TextView(this).apply {
                    text = "写入 SD"
                    textSize = 12f
                    setTextColor(Color.parseColor("#161614"))
                    setBackgroundResource(R.drawable.bg_pill_alt)
                    setPadding(24, 12, 24, 12)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.leftMargin = 10
                    layoutParams = lp
                    setOnClickListener {
                        Haptics.tap(this)
                        writePackToSd(pack)
                    }
                }
                val btnWifi = TextView(this).apply {
                    text = "推送相机"
                    textSize = 12f
                    setTextColor(Color.parseColor("#FFFFFF"))
                    setBackgroundResource(R.drawable.bg_pill_ink)
                    setPadding(24, 12, 24, 12)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.leftMargin = 10
                    layoutParams = lp
                    setOnClickListener {
                        Haptics.tap(this)
                        pushPackToCamera(pack)
                    }
                }
                btnRow.addView(btnSd)
                btnRow.addView(btnWifi)
            }

            card.addView(btnRow)
            binding.llMarketList.addView(card)
        }
    }

    private fun showDetailDialog(pack: MarketPack) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_market_detail, null)
        val flPreview = view.findViewById<FrameLayout>(R.id.flPreview)
        val ivPreview = view.findViewById<ImageView>(R.id.ivPreview)
        val tvToggle = view.findViewById<TextView>(R.id.tvPreviewToggle)
        val tvTitle = view.findViewById<TextView>(R.id.tvDetailTitle)
        val tvMeta = view.findViewById<TextView>(R.id.tvDetailMeta)
        val tvDesc = view.findViewById<TextView>(R.id.tvDetailDesc)
        val tvLooks = view.findViewById<TextView>(R.id.tvDetailLooks)

        tvTitle.text = pack.name
        val camStr = if (pack.cameras.isNotEmpty()) " · 适用 ${pack.cameras.joinToString("/")}" else ""
        tvMeta.text = "作者：${pack.author} · v${pack.version} · ${pack.fileName}$camStr"
        tvDesc.text = pack.description.ifBlank { "暂无简介" }
        tvLooks.text = if (pack.looks.isNotEmpty()) {
            "包含滤镜（${pack.looks.size} 款）：\n" + pack.looks.joinToString("  ·  ")
        } else {
            "包含滤镜：下载后可在「滤镜管理」中查看全部槽位"
        }

        val hasBefore = pack.coverBeforeUrl.isNotBlank()
        val hasAfter = pack.coverAfterUrl.isNotBlank()
        if (hasBefore || hasAfter) {
            flPreview.visibility = View.VISIBLE
            var showingAfter = hasAfter
            var bmpBefore: Bitmap? = null
            var bmpAfter: Bitmap? = null

            fun applyPreview() {
                val bmp = if (showingAfter) bmpAfter ?: bmpBefore else bmpBefore ?: bmpAfter
                if (bmp != null) ivPreview.setImageBitmap(bmp)
                tvToggle.text = when {
                    hasBefore && hasAfter && showingAfter -> "套用效果 · 点按看原图"
                    hasBefore && hasAfter && !showingAfter -> "原图 · 点按看效果"
                    showingAfter -> "套用效果"
                    else -> "原图"
                }
            }

            flPreview.setOnClickListener {
                if (hasBefore && hasAfter) {
                    showingAfter = !showingAfter
                    applyPreview()
                }
            }

            lifecycleScope.launch {
                val (b, a) = withContext(Dispatchers.IO) {
                    val bBmp = if (hasBefore) MarketRepository.loadImage(this@LutMarketActivity, pack.coverBeforeUrl) else null
                    val aBmp = if (hasAfter) MarketRepository.loadImage(this@LutMarketActivity, pack.coverAfterUrl) else null
                    bBmp to aBmp
                }
                bmpBefore = b
                bmpAfter = a
                if (bmpBefore == null && bmpAfter == null) {
                    flPreview.visibility = View.GONE
                } else {
                    applyPreview()
                }
            }
        }

        val downloaded = MarketRepository.isDownloaded(this, pack)
        val updatable = MarketRepository.hasUpdate(this, pack)

        val builder = AlertDialog.Builder(this)
            .setView(view)
            .setNegativeButton("关闭", null)

        if (!downloaded || updatable) {
            builder.setPositiveButton(if (updatable) "更新缓存" else "下载缓存") { _, _ ->
                downloadPack(pack)
            }
        } else {
            builder.setPositiveButton("推送相机") { _, _ ->
                pushPackToCamera(pack)
            }
            builder.setNeutralButton("写入 SD 卡") { _, _ ->
                writePackToSd(pack)
            }
        }

        builder.show()
    }

    private fun downloadPack(pack: MarketPack) {
        if (pack.id in downloadingIds) return
        downloadingIds.add(pack.id)
        renderList()

        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                MarketRepository.downloadPack(this@LutMarketActivity, pack)
            }
            downloadingIds.remove(pack.id)
            res.onSuccess { file ->
                Toast.makeText(
                    this@LutMarketActivity,
                    "已下载并通过校验：${file.name}（可写入 SD 或推送相机）",
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@LutMarketActivity,
                    "下载失败：${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
            renderList()
        }
    }

    private data class ExistingPackSlot(
        val name: String,
        val sizeBytes: Long,
        val doc: DocumentFile? = null
    ) {
        fun usedSlots(): Int = ((sizeBytes - LutBundle.HDR_SIZE - 4L).coerceAtLeast(0L) / LutBundle.REC_SIZE.toLong()).toInt()
        fun freeSlots(): Int = (LutBundle.MAX_SLOTS - usedSlots()).coerceAtLeast(0)
    }

    private fun writePackToSd(pack: MarketPack) {
        val file = MarketRepository.getCachedPackFile(this, pack)
        if (!file.exists()) {
            Toast.makeText(this, "请先下载该滤镜包", Toast.LENGTH_SHORT).show()
            return
        }
        val rootUri = sdRootUri
        if (rootUri == null) {
            pendingSdPack = pack
            Toast.makeText(this, "请先选择 SD 卡根目录", Toast.LENGTH_SHORT).show()
            openSdTree.launch(null)
            return
        }

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val bytes = file.readBytes()
                    val looks = LutBundle.parseBundle(bytes)
                    val root = DocumentFile.fromTreeUri(this@LutMarketActivity, rootUri)
                        ?: return@withContext Triple(false, "无法访问 SD 卡根目录", null)
                    val zvc = root.listFiles().firstOrNull {
                        it.isDirectory && it.name.equals("ZVC", ignoreCase = true)
                    } ?: root.createDirectory("ZVC")
                        ?: return@withContext Triple(false, "无法创建 /ZVC/ 目录", null)

                    val targetName = MarketRepository.safeFileName(pack.fileName)
                    val existing = zvc.listFiles()
                        .filter { it.isFile && it.name?.endsWith(".bin", ignoreCase = true) == true }
                        .map { ExistingPackSlot(it.name ?: "pack.bin", it.length(), it) }
                        .sortedBy { it.name.lowercase() }
                    val alreadyExists = existing.any { it.name.equals(targetName, ignoreCase = true) }

                    if (!alreadyExists && existing.size >= LutBundle.MAX_PACKS) {
                        return@withContext Triple(false, "", Pair(looks, existing))
                    }

                    zvc.findFile(targetName)?.delete()
                    val dst = zvc.createFile("application/octet-stream", targetName)
                        ?: return@withContext Triple(false, "无法写入 /ZVC/$targetName", null)
                    contentResolver.openOutputStream(dst.uri, "wt")?.use { it.write(bytes) }
                        ?: return@withContext Triple(false, "打开输出流失败", null)
                    Triple(true, "已写入 SD 卡 /ZVC/$targetName（${looks.size} 款滤镜）", null)
                } catch (e: Exception) {
                    Triple(false, "写入 SD 失败：${e.message}", null)
                }
            }
            val fullInfo = outcome.third
            if (fullInfo != null) {
                showPackFullDialog(isWifi = false, pack = pack, incomingLooks = fullInfo.first, existing = fullInfo.second)
            } else {
                Toast.makeText(this@LutMarketActivity, outcome.second, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun pushPackToCamera(pack: MarketPack) {
        val file: File = MarketRepository.getCachedPackFile(this, pack)
        if (!file.exists()) {
            Toast.makeText(this, "请先下载该滤镜包", Toast.LENGTH_SHORT).show()
            return
        }
        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val blob = file.readBytes()
                    val looks = LutBundle.parseBundle(blob)
                    val targetName = MarketRepository.safeFileName(pack.fileName)

                    // 推送前检查相机是否已装满 12 个 .bin 包
                    val existing = try {
                        val lc = (URL("$host/api/packs").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 3500
                            readTimeout = 6000
                        }
                        val body = lc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        lc.disconnect()
                        val arr = JSONObject(body).optJSONArray("packs")
                        val list = mutableListOf<ExistingPackSlot>()
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val nm = o.optString("name", "")
                                val sz = o.optLong("size", 0L)
                                if (nm.isNotBlank()) list += ExistingPackSlot(nm, sz)
                            }
                        }
                        list.sortedBy { it.name.lowercase() }
                    } catch (_: Exception) {
                        emptyList()
                    }

                    val alreadyExists = existing.any { it.name.equals(targetName, ignoreCase = true) }
                    if (!alreadyExists && existing.size >= LutBundle.MAX_PACKS) {
                        return@withContext Triple(false, "", Pair(looks, existing))
                    }

                    val (ok, msg) = uploadBlobToWifi(host, targetName, blob, looks.size)
                    Triple(ok, msg, null)
                } catch (e: Exception) {
                    Triple(false, "推送失败：请确认已连接相机热点（${e.message}）", null)
                }
            }
            val fullInfo = outcome.third
            if (fullInfo != null) {
                showPackFullDialog(isWifi = true, pack = pack, incomingLooks = fullInfo.first, existing = fullInfo.second)
            } else {
                Toast.makeText(this@LutMarketActivity, outcome.second, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun uploadBlobToWifi(host: String, targetName: String, blob: ByteArray, lookCount: Int): Pair<Boolean, String> {
        val enc = URLEncoder.encode(targetName, "UTF-8").replace("+", "%20")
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
        val errBody = if (code != 200) {
            try { conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().trim() }.orEmpty() } catch (_: Exception) { "" }
        } else ""
        conn.disconnect()
        return if (code == 200) {
            true to "已无线推送 $targetName（$lookCount 款滤镜）"
        } else {
            val detail = if (errBody.isNotBlank()) "：$errBody" else ""
            false to "推送失败 HTTP $code$detail"
        }
    }

    private fun showPackFullDialog(
        isWifi: Boolean,
        pack: MarketPack,
        incomingLooks: List<LutLookRecord>,
        existing: List<ExistingPackSlot>
    ) {
        val where = if (isWifi) "相机" else "SD 卡"
        val mergeable = existing.filter { it.freeSlots() > 0 }
        val builder = AlertDialog.Builder(this)
            .setTitle("${where}滤镜包已满（${existing.size} / ${LutBundle.MAX_PACKS}）")
            .setMessage(
                "当前已有 ${existing.size} 个 .bin 包（上限 ${LutBundle.MAX_PACKS} 个）。\n" +
                    "本次「${pack.name}」包含 ${incomingLooks.size} 款滤镜。\n\n" +
                    (if (mergeable.isNotEmpty())
                        "你可以将新滤镜合并到还有空槽位的现有包中（每包最多 18 款），或返回删除旧包。"
                    else
                        "当前所有包的 18 个槽位也已全部装满，请返回删除部分旧包后再试。")
            )
            .setNeutralButton("去管理旧包") { _, _ -> finish() }
            .setNegativeButton("取消", null)

        if (mergeable.isNotEmpty()) {
            builder.setPositiveButton("合并到现有包") { _, _ ->
                showMergeTargetDialog(isWifi, pack, incomingLooks, mergeable)
            }
        }
        builder.show()
    }

    private fun showMergeTargetDialog(
        isWifi: Boolean,
        pack: MarketPack,
        incomingLooks: List<LutLookRecord>,
        candidates: List<ExistingPackSlot>
    ) {
        val sorted = candidates.sortedByDescending { it.freeSlots() }
        val labels = sorted.map {
            "${it.name}  ·  已用 ${it.usedSlots()}/18（剩 ${it.freeSlots()} 位）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择要合并进去的滤镜包（新增 ${incomingLooks.size} 款）")
            .setItems(labels) { _, which ->
                mergeIntoExistingPack(isWifi, incomingLooks, sorted[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun mergeIntoExistingPack(
        isWifi: Boolean,
        incomingLooks: List<LutLookRecord>,
        target: ExistingPackSlot
    ) {
        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val (_, msg) = withContext(Dispatchers.IO) {
                try {
                    val oldBytes = if (isWifi) {
                        val enc = URLEncoder.encode(target.name, "UTF-8").replace("+", "%20")
                        val gc = (URL("$host/api/pack?name=$enc").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 10000
                        }
                        if (gc.responseCode != 200) {
                            val code = gc.responseCode
                            gc.disconnect()
                            return@withContext false to "读取原包失败 HTTP $code"
                        }
                        val b = gc.inputStream.use { it.readBytes() }
                        gc.disconnect()
                        b
                    } else {
                        val doc = target.doc ?: return@withContext false to "无法访问目标文件"
                        contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }
                            ?: return@withContext false to "读取目标文件失败"
                    }

                    val existingLooks = LutBundle.parseBundle(oldBytes)
                    val free = (LutBundle.MAX_SLOTS - existingLooks.size).coerceAtLeast(0)
                    if (free == 0) {
                        return@withContext false to "${target.name} 已满 18 款，无法继续合并"
                    }
                    val toAdd = incomingLooks.take(free)
                    val merged = existingLooks + toAdd
                    val packed = LutBundle.packBundle(merged)
                    val skipped = incomingLooks.size - toAdd.size
                    val tail = if (skipped > 0) "（因 18 槽上限跳过 $skipped 款）" else ""

                    if (isWifi) {
                        val (ok, m) = uploadBlobToWifi(host, target.name, packed, merged.size)
                        if (ok) true to "已合并 ${toAdd.size} 款到 ${target.name}，共 ${merged.size}/18 款$tail" else false to m
                    } else {
                        val doc = target.doc ?: return@withContext false to "无法写入目标文件"
                        contentResolver.openOutputStream(doc.uri, "wt")?.use { it.write(packed) }
                            ?: return@withContext false to "打开输出流失败"
                        true to "已合并 ${toAdd.size} 款到 SD 卡 ${target.name}，共 ${merged.size}/18 款$tail"
                    }
                } catch (e: Exception) {
                    false to "合并失败：${e.message}"
                }
            }
            Toast.makeText(this@LutMarketActivity, msg, Toast.LENGTH_LONG).show()
        }
    }
}
