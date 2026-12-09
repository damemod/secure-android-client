package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.store.LayoutPrefsStore

/** UI preferences in app-private SharedPreferences. */
class SharedPrefLayoutPrefsStore(context: Context) : LayoutPrefsStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun density(): String = prefs.getString(KEY_DENSITY, DEFAULT).orEmpty().ifEmpty { DEFAULT }

    override fun setDensity(value: String) {
        prefs.edit().putString(KEY_DENSITY, value).apply()
    }

    override fun selectedSource(): PackIdentity? {
        val snapshot = prefs.all
        val id = snapshot[KEY_SOURCE_ID] as? String ?: return null
        val installation = snapshot[KEY_INSTALLATION] as? String ?: return null
        val checksum = snapshot[KEY_CHECKSUM] as? String ?: return null
        return PackIdentity(id, installation, checksum)
    }

    override fun setSelectedSource(source: PackIdentity) {
        prefs.edit()
            .putString(KEY_SOURCE_ID, source.id)
            .putString(KEY_INSTALLATION, source.installationId)
            .putString(KEY_CHECKSUM, source.checksum)
            .apply()
    }

    private companion object {
        const val KEY_SOURCE_ID = "selected_source"
        const val KEY_INSTALLATION = "selected_source_installation"
        const val KEY_CHECKSUM = "selected_source_checksum"
        const val PREFS_NAME = "layout_prefs"
        const val KEY_DENSITY = "card_density"
        const val DEFAULT = "cozy"
    }
}
