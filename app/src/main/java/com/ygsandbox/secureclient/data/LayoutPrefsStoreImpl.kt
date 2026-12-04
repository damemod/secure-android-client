package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.store.LayoutPrefsStore

/** Card-grid density in app-private SharedPreferences; one opaque string key. */
class SharedPrefLayoutPrefsStore(context: Context) : LayoutPrefsStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun density(): String = prefs.getString(KEY_DENSITY, DEFAULT).orEmpty().ifEmpty { DEFAULT }

    override fun setDensity(value: String) {
        prefs.edit().putString(KEY_DENSITY, value).apply()
    }

    private companion object {
        const val PREFS_NAME = "layout_prefs"
        const val KEY_DENSITY = "card_density"
        const val DEFAULT = "cozy"
    }
}
