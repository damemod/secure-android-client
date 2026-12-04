package com.ygsandbox.secureclient.domain.store

/**
 * Local history of recent search queries. Query strings are opaque values:
 * they are never used as file names, paths, network parameters or capability
 * grants. Only the UI reads them to prefill a search box.
 */
interface SearchHistoryStore {
    fun all(): List<String>
    /** Returns the updated, bounded, most-recent-first list so callers have a
     * single source of truth for the visible history. */
    fun record(query: String): List<String>
    fun clear()
}
