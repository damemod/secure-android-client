package com.ygsandbox.secureclient.domain.store

/**
 * Local collection-status store for saved items. Status values are opaque ids
 * chosen by the UI (e.g. watching / planned / finished); no site data, network
 * access, or path is derived from them.
 */
interface FavoriteStatusStore {
    fun all(): Map<String, String>
    fun status(id: String): String
    fun setStatus(id: String, status: String)
}
