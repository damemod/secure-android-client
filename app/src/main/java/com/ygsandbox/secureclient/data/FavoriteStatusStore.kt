package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.store.FavoriteStatusStore

/**
 * Local-only storage for per-item collection status (watching / planned / ...).
 * Uses SharedPreferences in app-private storage. Card ids are used strictly as
 * preference keys — never as file names or path segments — so no id can escape
 * the app sandbox. No network, JNI, or domain grant is involved.
 */
class SharedPrefFavoriteStatusStore(context: Context) : FavoriteStatusStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun all(): Map<String, String> = prefs.all
        .filterValues { it is String }
        .mapValues { it.value as String }

    override fun status(id: String): String = prefs.getString(id, "").orEmpty()

    override fun setStatus(id: String, status: String) {
        prefs.edit().apply {
            if (status.isEmpty()) remove(id) else putString(id, status)
            apply()
        }
    }

    private companion object {
        const val PREFS_NAME = "favorite_status"
    }
}
