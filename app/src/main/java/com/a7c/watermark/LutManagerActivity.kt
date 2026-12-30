package com.a7c.watermark

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityLutManagerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class PackItem(
    val name: String,
    val sizeBytes: Long,
    val uri: Uri? = null,
    val doc: DocumentFile? = null
)

class LutManagerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLutManagerBinding
    private var sdRootUri: Uri? = null
    private var zvcDir: DocumentFile? = null
    private val packs = mutableListOf<PackItem>()
    private var isWifiMode = true
    private var refreshJob: Job? = null
    private var loadGen = 0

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

        sdRootUri = intent.getStringExtra("sd_tree_uri")?.let { Uri.parse(it) } ?: AppState.getSdTreeUri(this)

        binding.btnBack.setOnClickListener { Haptics.tap(it); finish() }
        binding.tabLutWifi.setOnClickListener { Haptics.tap(it); switchMode(true) }
        binding.tabLutSd.setOnClickListener { Haptics.tap(it); switchMode(false) }
        binding.btnChooseSd.setOnClickListener {
            Haptics.tap(it)
            if (isWifiMode) refreshPacks() else openSdTree.launch(null)
        }
        binding.btnNewPack.setOnClickListener { Haptics.tap(it); showNewPackDialog() }
        binding.cardLutMarket.setOnClickListener {
            Haptics.tap(it)
            val i = Intent(this, LutMarketActivity::class.java)
            sdRootUri?.let { uri -> i.putExtra("sd_tree_uri", uri.toString()) }
            startActivity(i)
        }
        binding.btnImportBin.setOnClickListener {
            Haptics.tap(it)
            if (!isWifiMode && zvcDir == null) {
                Toast.makeText(this, "请先选择 SD 卡根目录", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            importBinPicker.launch(arrayOf("*/*"))
        }

        // Default to SD mode if SD URI is already authorized and passed in, else Wi-Fi
        switchMode(sdRootUri == null)
    }

    override fun onResume() {
        super.onResume()
        refreshPacks()
    }

    private fun switchMode(wifi: Boolean) {
        isWifiMode = wifi
        if (wifi) {
            binding.tabLutWifi.setBackgroundResource(R.drawable.bg_pill_ink)
            binding.tabLutWifi.setTextColor(getColor(R.color.surface_white))
            binding.tabLutSd.background = null
            binding.tabLutSd.setTextColor(getColor(R.color.text_secondary))
            binding.btnChooseSd.text = "刷新相机"
        } else {
            binding.tabLutSd.setBackgroundResource(R.drawable.bg_pill_ink)
            binding.tabLutSd.setTextColor(getColor(R.color.surface_white))
            binding.tabLutWifi.background = null
            binding.tabLutWifi.setTextColor(getColor(R.color.text_secondary))
            binding.btnChooseSd.text = "选择 SD 卡"
        }
        refreshPacks()
    }

    private fun refreshPacks() {
        refreshJob?.cancel()
        loadGen++
        if (isWifiMode) {
            refreshWifiPacks(loadGen)
        } else {
            refreshSdPacks(loadGen)
        }
    }

    private fun encName(name: String): String = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    private fun refreshWifiPacks(gen: Int) {
        val host = AppState.getWifiHost(this)
        refreshJob = lifecycleScope.launch {
            val (loaded, err) = withContext(Dispatchers.IO) {
                try {
                    val conn = (URL("$host/api/packs").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3000
                        readTimeout = 5000
                    }
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    conn.disconnect()
                    val arr = JSONObject(body).optJSONArray("packs")
                    val list = mutableListOf<PackItem>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val nm = o.optString("name", "")
                            val sz = o.optLong("size", 0L)
                            if (nm.isNotBlank()) list += PackItem(nm, sz)
                        }
                    }
                    list.sortBy { it.name.lowercase() }
                    list to null
                } catch (e: Exception) {
                    emptyList<PackItem>() to (e.message ?: "连接失败")
                }
            }
            if (gen != loadGen || !isWifiMode) return@launch
            packs.clear()
            packs.addAll(loaded)
            renderPackList(err)
        }
    }

    private fun refreshSdPacks(gen: Int) {
        val rootUri = sdRootUri
        if (rootUri == null) {
            packs.clear()
            renderPackList("请先选择 SD 卡根目录")
            return
        }
        refreshJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val root = DocumentFile.fromTreeUri(this@LutManagerActivity, rootUri) ?: return@withContext emptyList<PackItem>()
                val zvc = root.listFiles().firstOrNull {
                    it.isDirectory && it.name.equals("ZVC", ignoreCase = true)
                } ?: root.createDirectory("ZVC")
                zvcDir = zvc
                zvc?.listFiles()
                    ?.filter { it.isFile && (it.name?.endsWith(".bin", ignoreCase = true) == true) }
                    ?.sortedBy { it.name?.lowercase() }
                    ?.map { PackItem(it.name ?: "pack.bin", it.length(), it.uri, it) }
                    .orEmpty()
            }
            if (gen != loadGen || isWifiMode) return@launch
            packs.clear()
            packs.addAll(loaded)
            renderPackList(null)
        }
    }

    private fun renderPackList(errMsg: String?) {
        binding.llPackList.removeAllViews()
        val count = packs.size
        val left = (LutBundle.MAX_PACKS - count).coerceAtLeast(0)
        val srcLabel = if (isWifiMode) "Wi-Fi 相机 /ZVC/" else "SD 卡 /ZVC/"
        binding.tvCapacity.text = if (errMsg != null) {
            "$srcLabel  ·  $errMsg"
        } else {
            "$srcLabel  ·  已装 $count / ${LutBundle.MAX_PACKS} 个包（剩 $left 个空位）"
        }
        binding.pbCapacity.progress = count.coerceAtMost(LutBundle.MAX_PACKS)

        if (packs.isEmpty()) {
            val empty = TextView(this).apply {
                text = if (errMsg != null && isWifiMode) {
                    "未能连接相机 Wi-Fi\n请连接相机热点后点右下角「刷新相机」\n或切换到「SD 卡」模式"
                } else {
                    "当前 /ZVC/ 下没有 .bin 滤镜包\n可点右上角「+ 新建包」或底部「导入 .bin 包」"
                }
                setTextColor(Color.parseColor("#68665F"))
                gravity = Gravity.CENTER
                setPadding(24, 96, 24, 24)
            }
            binding.llPackList.addView(empty)
            return
        }

        for (item in packs) {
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
                text = if (isWifiMode) "WiFi" else "BIN"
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
                text = item.name
                textSize = 15f
                setTextColor(Color.parseColor("#161614"))
            }
            val kb = (item.sizeBytes / 1024L).coerceAtLeast(1L)
            val slotEstimate = ((item.sizeBytes - 24L).coerceAtLeast(0L) / LutBundle.REC_SIZE.toLong())
            val tvMeta = TextView(this).apply {
                text = "$slotEstimate / 18 款  ·  $kb KB"
                textSize = 12f
                setTextColor(Color.parseColor("#68665F"))
            }
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)
            card.addView(infoCol)

            val openPack = {
                Haptics.tap(card)
                val i = Intent(this@LutManagerActivity, LutPackActivity::class.java)
                i.putExtra("wifi_mode", isWifiMode)
                i.putExtra("pack_name", item.name)
                item.uri?.let { uri -> i.putExtra("pack_uri", uri.toString()) }
                startActivity(i)
            }
            card.setOnClickListener { openPack() }

            val btnRename = TextView(this).apply {
                text = "改名"
                textSize = 12f
                setTextColor(Color.parseColor("#161614"))
                setBackgroundResource(R.drawable.bg_pill_alt)
                setPadding(22, 14, 22, 14)
                val rlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                rlp.rightMargin = 10
                layoutParams = rlp
                setOnClickListener {
                    Haptics.tap(this)
                    showRenamePackDialog(item)
                }
            }
            card.addView(btnRename)

            val btnManage = TextView(this).apply {
                text = "管理"
                textSize = 12f
                setTextColor(Color.parseColor("#FFFFFF"))
                setBackgroundResource(R.drawable.bg_pill_ink)
                setPadding(28, 14, 28, 14)
                setOnClickListener { openPack() }
            }
            card.addView(btnManage)

            val btnDel = TextView(this).apply {
                text = "删"
                textSize = 12f
                setTextColor(Color.parseColor("#D64844"))
                setBackgroundResource(R.drawable.bg_pill_alt)
                setPadding(22, 14, 22, 14)
                val dlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                dlp.leftMargin = 10
                layoutParams = dlp
                setOnClickListener {
                    Haptics.tap(this)
                    AlertDialog.Builder(this@LutManagerActivity)
                        .setTitle("删除滤镜包")
                        .setMessage("确定删除「${item.name}」吗？")
                        .setPositiveButton("删除") { _, _ ->
                            if (isWifiMode) deleteWifiPack(item.name) else {
                                item.doc?.delete()
                                refreshPacks()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            card.addView(btnDel)

            binding.llPackList.addView(card)
        }
    }

    private fun showRenamePackDialog(item: PackItem) {
        val base = item.name.removeSuffix(".bin").removeSuffix(".BIN")
        val et = EditText(this).apply {
            setText(base)
            setSelection(base.length)
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名 .bin 滤镜包")
            .setMessage("当前：${item.name}")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                var nn = et.text.toString().trim()
                if (nn.isEmpty()) return@setPositiveButton
                if (!nn.endsWith(".bin", ignoreCase = true)) nn += ".bin"
                if (nn == item.name) return@setPositiveButton
                renamePack(item, nn)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renamePack(item: PackItem, newName: String) {
        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                try {
                    if (isWifiMode) {
                        val encOld = encName(item.name)
                        val gc = (URL("$host/api/pack?name=$encOld").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 10000
                        }
                        if (gc.responseCode != 200) {
                            val code = gc.responseCode
                            gc.disconnect()
                            return@withContext false to "读取原包失败 HTTP $code"
                        }
                        val bytes = gc.inputStream.use { it.readBytes() }
                        gc.disconnect()
                        val (upOk, upMsg) = uploadWifiPack(newName, bytes)
                        if (!upOk) return@withContext false to upMsg
                        val dc = (URL("$host/api/pack?name=$encOld").openConnection() as HttpURLConnection).apply {
                            requestMethod = "DELETE"
                            connectTimeout = 4000
                            readTimeout = 6000
                        }
                        val dcode = dc.responseCode
                        dc.disconnect()
                        if (dcode == 200) true to "已重命名为 $newName" else true to "已创建 $newName，请手动删除旧包 ${item.name}"
                    } else {
                        val renamed = item.doc?.renameTo(newName) == true
                        if (renamed) true to "已重命名为 $newName" else false to "重命名失败，请检查 SD 卡权限"
                    }
                } catch (e: Exception) {
                    false to "重命名失败：${e.message}"
                }
            }
            Toast.makeText(this@LutManagerActivity, msg, Toast.LENGTH_LONG).show()
            if (ok) refreshPacks()
        }
    }

    private fun deleteWifiPack(name: String) {
        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val enc = URLEncoder.encode(name, "UTF-8")
                    val conn = (URL("$host/api/pack?name=$enc").openConnection() as HttpURLConnection).apply {
                        requestMethod = "DELETE"
                        connectTimeout = 4000
                        readTimeout = 6000
                    }
                    val code = conn.responseCode
                    conn.disconnect()
                    code == 200
                } catch (_: Exception) {
                    false
                }
            }
            Toast.makeText(this@LutManagerActivity, if (ok) "已从相机删除 $name" else "删除失败（请确认相机已装对应固件的 WifiServer.mod，只读接口不支持写入）", Toast.LENGTH_LONG).show()
            refreshPacks()
        }
    }

    private suspend fun uploadWifiPack(name: String, blob: ByteArray): Pair<Boolean, String> {
        val host = AppState.getWifiHost(this)
        return try {
            val enc = URLEncoder.encode(name, "UTF-8")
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
            if (code == 200) true to "已无线推送 $name" else false to "HTTP $code（请确认相机已装对应固件的 WifiServer.mod，只读接口不支持写入）"
        } catch (e: Exception) {
            false to "推送失败：${e.message}"
        }
    }

    private fun showNewPackDialog() {
        if (!isWifiMode && zvcDir == null) {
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
                if (nm.isEmpty()) nm = "new_pack"
                if (!nm.endsWith(".bin", ignoreCase = true)) nm += ".bin"
                lifecycleScope.launch {
                    val defaultLook = LutLookRecord(id = "stock-base", name = "默认中性")
                    val blob = LutBundle.packBundle(listOf(defaultLook))
                    if (isWifiMode) {
                        val (ok, msg) = withContext(Dispatchers.IO) { uploadWifiPack(nm, blob) }
                        Toast.makeText(this@LutManagerActivity, msg, Toast.LENGTH_SHORT).show()
                        if (ok) {
                            refreshPacks()
                            val i = Intent(this@LutManagerActivity, LutPackActivity::class.java)
                            i.putExtra("wifi_mode", true)
                            i.putExtra("pack_name", nm)
                            startActivity(i)
                        }
                    } else {
                        val dir = zvcDir ?: return@launch
                        val created = withContext(Dispatchers.IO) {
                            val f = dir.createFile("application/octet-stream", nm) ?: return@withContext null
                            contentResolver.openOutputStream(f.uri, "wt")?.use { it.write(blob) }
                            f
                        }
                        if (created != null) {
                            refreshPacks()
                            val i = Intent(this@LutManagerActivity, LutPackActivity::class.java)
                            i.putExtra("wifi_mode", false)
                            i.putExtra("pack_uri", created.uri.toString())
                            i.putExtra("pack_name", created.name ?: nm)
                            startActivity(i)
                        } else {
                            Toast.makeText(this@LutManagerActivity, "创建失败，请检查 SD 卡写入权限", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importBinFile(srcUri: Uri) {
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val bytes = contentResolver.openInputStream(srcUri)?.use { it.readBytes() }
                        ?: return@withContext "无法读取所选文件"
                    val looks = LutBundle.parseBundle(bytes)
                    val srcDoc = DocumentFile.fromSingleUri(this@LutManagerActivity, srcUri)
                    var nm = srcDoc?.name ?: "imported.bin"
                    if (!nm.endsWith(".bin", ignoreCase = true)) nm += ".bin"
                    if (isWifiMode) {
                        val (ok, m) = uploadWifiPack(nm, bytes)
                        if (ok) "$m（${looks.size} 款滤镜）" else m
                    } else {
                        val dir = zvcDir ?: return@withContext "未选择 SD 卡目录"
                        dir.findFile(nm)?.delete()
                        val dst = dir.createFile("application/octet-stream", nm)
                            ?: return@withContext "无法在 SD 卡 /ZVC/ 创建文件"
                        contentResolver.openOutputStream(dst.uri, "wt")?.use { it.write(bytes) }
                        "已导入 $nm（${looks.size} 款滤镜）"
                    }
                } catch (e: Exception) {
                    "导入失败：${e.message}"
                }
            }
            Toast.makeText(this@LutManagerActivity, msg, Toast.LENGTH_LONG).show()
            refreshPacks()
        }
    }
}
