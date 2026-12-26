package com.a7c.watermark

import android.content.Context
import android.net.Uri

object AppState {
    private const val PREFS = "a7c_look_picker_prefs"
    private const val KEY_SD_URI = "sd_tree_uri"
    private const val KEY_WIFI_HOST = "wifi_host"
    private const val KEY_SAVED = "saved_names"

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
}
