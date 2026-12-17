package dev.remote.phone

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("remote", Context.MODE_PRIVATE)
    fun url(c: Context): String = sp(c).getString("url", null) ?: BuildConfig.RELAY_URL
    fun key(c: Context): String = sp(c).getString("key", null) ?: BuildConfig.RELAY_KEY
    fun save(c: Context, url: String, key: String) {
        sp(c).edit().putString("url", url.trim()).putString("key", key.trim()).apply()
    }
}
