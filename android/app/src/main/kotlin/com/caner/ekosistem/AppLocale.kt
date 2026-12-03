package com.caner.ekosistem

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * Arayüz dili. Varsayılan İngilizce; Türkçe ya da "sistem varsayılanı" seçilebilir.
 * Seçim uygulama ayarında saklanır ve etkinlik/servis bağlamları bu dile sarılır.
 */
object AppLocale {
    /** Sistem dili (uygulama içinde ayrıca seçim yapılmamış sayılır). */
    const val SYSTEM = ""
    const val ENGLISH = "en"
    const val TURKISH = "tr"

    /** Seçim listesindeki sıra. */
    val options = listOf(ENGLISH, TURKISH, SYSTEM)

    private const val PREFS = "ekosistem"
    private const val KEY = "language"

    @Volatile
    private var cached: Pair<String, Context>? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context): String {
        val saved = prefs(context).getString(KEY, ENGLISH) ?: ENGLISH
        return if (saved in options) saved else ENGLISH
    }

    fun set(context: Context, language: String) {
        prefs(context).edit().putString(KEY, language).apply()
        cached = null
    }

    /** Seçili dilin uygulanmış hâli; etkinlik `attachBaseContext`inde kullanılır. */
    fun wrap(context: Context): Context {
        val language = get(context)
        if (language == SYSTEM) return context
        val config = Configuration(context.resources.configuration)
        config.setLocale(Locale.forLanguageTag(language))
        return context.createConfigurationContext(config)
    }

    /** Uygulama bağlamında seçili dil uygulanmış hâli; bildirim ve servis metinleri için. */
    fun localized(app: Context): Context {
        val language = get(app)
        cached?.let { (lang, ctx) -> if (lang == language) return ctx }
        return wrap(app).also { cached = language to it }
    }

    /** Seçeneğin kendi adıyla gösterilen etiketi; sistem varsayılanı için null (arayüz çevirir). */
    fun label(language: String): String? = when (language) {
        ENGLISH -> "English"
        TURKISH -> "Türkçe"
        else -> null
    }
}
