package dev.remote.phone

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * App language. On Android 13+ it is the system per-app language (also shown in
 * Settings -> Apps -> Phone Remote -> Language); on older versions it is kept in
 * the app's preferences and applied to each screen and the service.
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

    /** Chosen language tag, or "" for the system language. */
    fun current(c: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val l = c.getSystemService(LocaleManager::class.java).applicationLocales
            return if (l.isEmpty) "" else l[0].language
        }
        return Prefs.get(c).getString(PREF, "") ?: ""
    }

    fun currentName(c: Context): String {
        val tag = current(c)
        return ALL.firstOrNull { it.first == tag }?.second ?: c.getString(R.string.lang_system)
    }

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
