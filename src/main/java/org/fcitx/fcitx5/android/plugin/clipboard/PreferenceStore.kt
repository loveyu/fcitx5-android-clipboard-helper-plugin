package org.fcitx.fcitx5.android.plugin.clipboard

import android.content.Context
import android.content.SharedPreferences

object PreferenceStore {

    private const val PREFS_NAME = "clipboard_plugin_prefs"
    private const val KEY_URL = "post_url"
    private const val KEY_IGNORE_CERT = "ignore_cert"
    private const val KEY_LAST_CLIPBOARD = "last_clipboard"
    private const val KEY_ENABLED = "plugin_enabled"
    internal const val MAX_CLIPBOARD_PREVIEW_CHARS = 512

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getUrl(context: Context): String =
        prefs(context).getString(KEY_URL, "") ?: ""

    fun getIgnoreCert(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IGNORE_CERT, false)

    fun getLastClipboard(context: Context): String =
        prefs(context).getString(KEY_LAST_CLIPBOARD, "") ?: ""

    fun getEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun save(context: Context, url: String, ignoreCert: Boolean) {
        prefs(context).edit()
            .putString(KEY_URL, url.trim())
            .putBoolean(KEY_IGNORE_CERT, ignoreCert)
            .apply()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun saveLastClipboard(context: Context, text: String) {
        prefs(context).edit()
            .putString(KEY_LAST_CLIPBOARD, truncatePreview(text))
            .apply()
    }

    internal fun truncatePreview(text: String, maxChars: Int = MAX_CLIPBOARD_PREVIEW_CHARS): String {
        if (text.length <= maxChars) return text
        return text.substring(0, maxChars) + "…"
    }

    fun addOnChangeListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    }

    fun removeOnChangeListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
