package com.ygsandbox.secureclient.core

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

/** Manual locale selection without AppCompat. "system" follows the device;
 * "en" and "zh" override it. The choice is kept in app-private preferences and
 * applied in attachBaseContext so both resources and Compose see it. */
object LocaleHelper {
    private const val PREFS = "locale"
    private const val KEY = "language"

    fun saved(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "system") ?: "system"

    fun save(context: Context, language: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, language).apply()
    }

    fun apply(context: Context): Context {
        val language = saved(context)
        if (language == "system") return context
        val locale = Locale(language)
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createConfigurationContext(config)
        } else {
            @Suppress("DEPRECATION")
            context.resources.updateConfiguration(config, context.resources.displayMetrics)
            context
        }
    }
}
