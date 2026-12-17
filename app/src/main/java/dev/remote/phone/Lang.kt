package dev.remote.phone

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * App language: English by default, the phone's language automatically when the
 * app has it, or the one chosen in the app. On Android 13+ the choice is the
 * system per-app language (also in Settings -> Apps -> Phone Remote -> Language);
 * on older versions it is kept in the app's preferences.
 */
object Lang {
    /** Language tag to its own name. */
    val ALL = listOf(
        "en" to "English",
        "es" to "Español",
        "pt" to "Português",
        "zh" to "中文",
        "hi" to "हिन्दी",
        "de" to "Deutsch",
        "fr" to "Français",
        "tr" to "Türkçe",
        "ru" to "Русский",
    )

    private const val PREF = "lang"

    /**
     * Language in use: the one chosen in the app; if none was chosen, the phone's
     * language when the app has it, otherwise English.
     */
    fun current(c: Context): String {
        val chosen = if (Build.VERSION.SDK_INT >= 33) {
            val l = c.getSystemService(LocaleManager::class.java).applicationLocales
            if (l.isEmpty) "" else l[0].language
        } else Prefs.get(c).getString(PREF, "") ?: ""
        if (chosen.isNotEmpty() && ALL.any { it.first == chosen }) return chosen
        val device = LocaleList.getDefault()
        for (i in 0 until device.size()) {
            val tag = device[i].language
            if (ALL.any { it.first == tag }) return tag
        }
        return "en"
    }

    fun currentName(c: Context): String = ALL.first { it.first == current(c) }.second

    fun set(c: Context, tag: String) {
        Prefs.get(c).edit().putString(PREF, tag).apply()
        if (Build.VERSION.SDK_INT >= 33) {
            c.getSystemService(LocaleManager::class.java).applicationLocales =
                if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
        }
    }

    /** Before Android 13: apply the stored language to a context. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val tag = Prefs.get(base).getString(PREF, "") ?: ""
        if (tag.isEmpty()) return base
        val conf = Configuration(base.resources.configuration)
        conf.setLocales(LocaleList(Locale.forLanguageTag(tag)))
        return base.createConfigurationContext(conf)
    }
}
