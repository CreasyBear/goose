package com.noop.domain

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import com.noop.prefs.NoopPrefs
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * App-owned UI language. Units and time zone remain independent, while locale-sensitive display
 * formatting follows this selection through [Locale.setDefault].
 */
enum class AppLanguage(val storageValue: String?, val autonym: String) {
    SYSTEM(null, ""),
    ENGLISH("en", "English"),
    GERMAN("de", "Deutsch"),
    SPANISH("es", "Español"),
    FRENCH("fr", "Français"),
    ITALIAN("it", "Italiano"),
    PORTUGUESE("pt-PT", "Português"),
    POLISH("pl", "Polski"),
    CHINESE("zh", "中文");

    companion object {
        fun fromStorage(raw: String?): AppLanguage =
            entries.firstOrNull { it.storageValue == raw } ?: SYSTEM
    }
}

/**
 * Process-wide locale owner. Both the Application and Activity wrap their base contexts through this
 * object, keeping non-UI services, notifications, widgets, and Compose on one locale.
 */
object AppLanguagePrefs {
    private const val KEY = "noop.appLanguage"

    private fun prefs(context: Context) = NoopPrefs.of(context)

    fun selected(context: Context): AppLanguage =
        AppLanguage.fromStorage(prefs(context).getString(KEY, null))

    fun wrap(context: Context): Context {
        val locales = localesFor(selected(context))
        if (context.resources.configuration.locales == locales) return context

        val configuration = Configuration(context.resources.configuration)
        configuration.setLocales(locales)
        return context.createConfigurationContext(configuration)
    }

    fun set(context: Context, language: AppLanguage) {
        prefs(context).edit().apply {
            if (language == AppLanguage.SYSTEM) remove(KEY)
            else putString(KEY, language.storageValue)
        }.apply()
        applyToApplication(context, language)
    }

    fun applyToApplication(context: Context, language: AppLanguage = selected(context)) {
        val appResources = context.applicationContext.resources
        val configuration = Configuration(appResources.configuration)
        val locales = localesFor(language)
        configuration.setLocales(locales)
        @Suppress("DEPRECATION")
        appResources.updateConfiguration(configuration, appResources.displayMetrics)
        com.noop.core.CoreShadowHost.applyLanguage(context)
    }

    /** The locales of [language], and the first of them as the one that formats dates and numbers: the resources and the text go by one. */
    private fun localesFor(language: AppLanguage): LocaleList {
        val system = Resources.getSystem().configuration.locales
        val chosen = language.storageValue?.let { listOf(Locale.forLanguageTag(it)) }
            ?: List(system.size()) { system[it] }.ifEmpty { listOf(Locale.ENGLISH) }
        val locales = chosen.map(::withLatinDigits).distinct()
        Locale.setDefault(locales.first())
        return LocaleList(*locales.toTypedArray())
    }

    /**
     * The tabular type has Latin digits only, so a language with digits of its own got two fonts in one date. Every other locale is left
     * as the phone gave it. One that cannot be built again stays too: this runs before the first page.
     */
    internal fun withLatinDigits(locale: Locale): Locale =
        if (DecimalFormatSymbols.getInstance(locale).zeroDigit == '0') locale
        else runCatching { Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build() }.getOrDefault(locale)
}
