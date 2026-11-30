package com.pulseloop.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import com.pulseloop.R
import com.pulseloop.util.L10n
import java.util.Locale

enum class AppLanguage(val tag: String, @StringRes val labelRes: Int) {
    SYSTEM("", R.string.language_system_default),
    ENGLISH("en", R.string.language_english),
    SIMPLIFIED_CHINESE("zh-CN", R.string.language_zh_cn),
    RUSSIAN("ru", R.string.language_russian);

    companion object {
        fun fromLanguageTag(tag: String?): AppLanguage {
            val normalized = tag?.trim()?.lowercase()?.replace('_', '-').orEmpty()
            if (normalized.isEmpty()) return SYSTEM
            return when {
                normalized == "zh" || normalized.startsWith("zh-cn") || normalized.startsWith("zh-hans") ->
                    SIMPLIFIED_CHINESE
                normalized == "ru" || normalized.startsWith("ru-") -> RUSSIAN
                normalized == "en" || normalized.startsWith("en-") -> ENGLISH
                else -> SYSTEM
            }
        }
    }
}

/**
 * Manages the in-app language selection across Android versions:
 *  - Android 13+ (API 33+): delegates to [LocaleManager.setApplicationLocales], which syncs with
 *    system per-app language settings (`locales_config.xml`), persists automatically, updates
 *    `Locale.getDefault()` / Application resources, and recreates the foreground Activity.
 *  - Android 8–12 (API 26–32): persists the BCP-47 tag in SharedPreferences and applies it via
 *    [wrapContext] + [L10n.init] + `Activity.recreate()`.
 */
object AppLanguageManager {
    private const val PREFS_NAME = "pulseloop_app_language"
    private const val KEY_LANGUAGE_TAG = "app_language_tag"

    fun currentLanguage(context: Context): AppLanguage {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lm = context.getSystemService(LocaleManager::class.java)
            val locales = lm?.applicationLocales
            if (locales != null && !locales.isEmpty) {
                return AppLanguage.fromLanguageTag(locales[0]?.toLanguageTag())
            }
            return AppLanguage.SYSTEM
        }
        val tag = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, "")
        return AppLanguage.fromLanguageTag(tag)
    }

    fun applyLanguage(context: Context, language: AppLanguage) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE_TAG, language.tag)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lm = context.getSystemService(LocaleManager::class.java)
            lm?.applicationLocales = if (language == AppLanguage.SYSTEM) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(language.tag)
            }
            return
        }

        val targetLocale = if (language == AppLanguage.SYSTEM) {
            Resources.getSystem().configuration.locales[0] ?: Locale.getDefault()
        } else {
            Locale.forLanguageTag(language.tag)
        }
        Locale.setDefault(targetLocale)
        val localized = applyLocaleToContext(context.applicationContext, targetLocale)
        L10n.init(localized)
        if (context is Activity) {
            context.recreate()
        }
    }

    fun wrapContext(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return base
        }
        val stored = base.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE_TAG, "")
        val language = AppLanguage.fromLanguageTag(stored)
        if (language == AppLanguage.SYSTEM) {
            return base
        }
        val locale = Locale.forLanguageTag(language.tag)
        Locale.setDefault(locale)
        return applyLocaleToContext(base, locale)
    }

    private fun applyLocaleToContext(context: Context, locale: Locale): Context {
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return context.createConfigurationContext(config)
    }
}
