package com.a7c.watermark

import android.content.Context
import android.net.Uri

object AppState {
    private const val PREFS = "a7c_look_picker_prefs"
    private const val KEY_SD_URI = "sd_tree_uri"
    private const val KEY_WIFI_HOST = "wifi_host"
    private const val KEY_SAVED = "saved_names"
    private const val KEY_MARKET_URL = "market_catalog_url"
    private const val KEY_LIVE_TRANSCODE = "live_transcode"

    const val DEFAULT_MARKET_CATALOG_URL =
        "https://raw.githubusercontent.com/harrisonzhenghanyu-web/a7c-look-market/main/catalog.json"

    // Transient handoff list from GalleryPickerActivity -> MainActivity
    var handoffPhotos: List<PhotoItem>? = null
    var handoffThumbs: Map<String, java.io.File> = emptyMap()

    fun getSdTreeUri(ctx: Context): Uri? {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SD_URI, null)
        return raw?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
    }

    fun setSdTreeUri(ctx: Context, uri: Uri?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SD_URI, uri?.toString())
            .apply()
    }

    fun getWifiHost(ctx: Context): String {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_WIFI_HOST, "http://192.168.122.1:7790")
            ?: "http://192.168.122.1:7790"
    }

    fun setWifiHost(ctx: Context, host: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_WIFI_HOST, host.trimEnd('/'))
            .apply()
    }

    fun getSavedNames(ctx: Context): MutableSet<String> {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_SAVED, emptySet())
        return s?.toMutableSet() ?: mutableSetOf()
    }

    fun markSaved(ctx: Context, names: Collection<String>) {
        if (names.isEmpty()) return
        val cur = getSavedNames(ctx)
        cur.addAll(names)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_SAVED, cur)
            .apply()
    }

    fun getLiveTranscode(ctx: Context): Boolean {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_TRANSCODE, true)
    }

    fun setLiveTranscode(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LIVE_TRANSCODE, enabled)
            .apply()
    }

    fun getMarketCatalogUrl(ctx: Context): String {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MARKET_URL, DEFAULT_MARKET_CATALOG_URL)
        return raw?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_MARKET_CATALOG_URL
    }

    fun setMarketCatalogUrl(ctx: Context, url: String) {
        val cleaned = url.trim().ifBlank { DEFAULT_MARKET_CATALOG_URL }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MARKET_URL, cleaned)
            .apply()
    }
}
