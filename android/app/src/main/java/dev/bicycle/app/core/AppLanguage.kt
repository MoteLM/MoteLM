package dev.bicycle.app.core

import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.bicycle.app.R

/**
 * Per-app display language.
 *
 * [System] uses an empty locale list so Android follows the device language;
 * explicit choices persist through AppCompat on Android 12 and lower and are
 * delegated to the framework LocaleManager on Android 13+.
 */
enum class AppLanguage(val languageTag: String?, @param:StringRes val labelRes: Int) {
    System(null, R.string.language_system),
    Chinese("zh-CN", R.string.language_chinese),
    English("en", R.string.language_english);

    companion object {
        fun current(): AppLanguage {
            val locales = AppCompatDelegate.getApplicationLocales()
            if (locales.isEmpty) return System
            return when (locales.get(0)?.language?.lowercase()) {
                "zh" -> Chinese
                "en" -> English
                else -> System
            }
        }

        fun apply(language: AppLanguage) {
            val locales = if (language.languageTag == null) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(language.languageTag)
            }
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }
}
