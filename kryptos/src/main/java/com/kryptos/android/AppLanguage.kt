package com.kryptos.android

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.text.TextUtils
import android.view.View
import com.kryptos.android.signal.AppSettingsStore
import java.util.Locale

object AppLanguage {
    val supported = listOf("de", "en", "es", "pt", "ru", "fa", "zh")

    fun systemLocale(): Locale = Resources.getSystem().configuration.locales[0]

    fun selected(): Locale {
        val code = runCatching { AppSettingsStore.storedLanguage() }.getOrDefault("auto")
        return if (code in supported) Locale.forLanguageTag(code) else systemLocale()
    }

    /**
     * No-op in the merged HeliBoard + Kryptos build: the process also hosts the keyboard, whose
     * default [Locale] must not be changed by the language chosen for the Kryptos screens.
     */
    fun applyProcessLocale() = Unit

    fun wrap(base: Context): Context = localized(base, keepRtl = true)

    fun wrapLtr(base: Context): Context = localized(base, keepRtl = false)

    private fun localized(base: Context, keepRtl: Boolean): Context {
        val locale = selected()
        val current = base.resources.configuration
        val changeLocale = locale != current.locales[0]
        val direction =
            if (changeLocale) TextUtils.getLayoutDirectionFromLocale(locale) else current.layoutDirection
        val forceLtr = !keepRtl && direction != View.LAYOUT_DIRECTION_LTR
        if (!changeLocale && !forceLtr) return base
        val config = Configuration()
        if (changeLocale) config.setLocale(locale)
        if (forceLtr) config.setLayoutDirection(Locale.ENGLISH)
        return base.createConfigurationContext(config)
    }
}
