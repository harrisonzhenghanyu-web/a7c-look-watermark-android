package com.a7c.watermark

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.a7c.watermark.databinding.ActivityHomeBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.cardTransfer.setOnClickListener {
            Haptics.tap(it)
            startActivity(Intent(this, GalleryPickerActivity::class.java))
        }
        binding.cardWatermark.setOnClickListener {
            Haptics.tap(it)
            startActivity(Intent(this, MainActivity::class.java))
        }
        binding.cardLut.setOnClickListener {
            Haptics.tap(it)
            val i = Intent(this, LutManagerActivity::class.java)
            AppState.getSdTreeUri(this)?.let { uri -> i.putExtra("sd_tree_uri", uri.toString()) }
            startActivity(i)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    private fun refreshStatuses() {
        val sdUri = AppState.getSdTreeUri(this)
        if (sdUri != null) {
            binding.dotSd.setBackgroundResource(R.drawable.bg_dot_green)
            binding.tvSdStatus.text = "SD 卡已授权"
        } else {
            binding.dotSd.setBackgroundResource(R.drawable.bg_dot_amber)
            binding.tvSdStatus.text = "SD 卡未授权"
        }

        val host = AppState.getWifiHost(this)
        lifecycleScope.launch {
            val (online, fwVer) = withContext(Dispatchers.IO) {
                try {
                    val conn = (URL("$host/api/status").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 1200
                        readTimeout = 1500
                    }
                    val code = conn.responseCode
                    val body = if (code == 200) {
                        try {
                            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        } catch (_: Exception) {
                            ""
                        }
                    } else ""
                    conn.disconnect()
                    if (code == 200) {
                        val fw = try {
                            JSONObject(body).optString("fw", "").trim()
                        } catch (_: Exception) {
                            ""
                        }
                        true to fw
                    } else {
                        false to ""
                    }
                } catch (_: Exception) {
                    false to ""
                }
            }
            if (online) {
                binding.dotWifi.setBackgroundResource(R.drawable.bg_dot_green)
                binding.tvWifiStatus.text = if (fwVer.isNotBlank()) {
                    "相机 Wi-Fi 已连接 · FW $fwVer"
                } else {
                    "相机 Wi-Fi 已连接"
                }
            } else {
                binding.dotWifi.setBackgroundResource(R.drawable.bg_dot_amber)
                binding.tvWifiStatus.text = "相机 Wi-Fi 未连接"
            }
        }
    }
}
