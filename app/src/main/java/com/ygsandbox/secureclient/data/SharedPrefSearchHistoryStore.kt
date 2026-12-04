package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.store.SearchHistoryStore
import org.json.JSONArray

/**
 * Search history kept in app-private SharedPreferences as one bounded,
 * most-recent-first list. Queries are stored as list values under a single
 * fixed key — never as preference keys or path segments — so arbitrary query
 * text cannot escape the app sandbox or influence a file path.
 *
 * The list is encoded as a JSON array string: each query becomes one JSON
 * value, so separators inside a query cannot corrupt the list as a naive
 * delimiter-based encoding would. org.json is part of the platform.
 */
class SharedPrefSearchHistoryStore(context: Context) : SearchHistoryStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun all(): List<String> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        }.getOrDefault(emptyList())
    }

    override fun record(query: String): List<String> {
        val trimmed = query.trim()
        val next = if (trimmed.isEmpty()) {
            all()
        } else {
            (listOf(trimmed) + all().filterNot { it.equals(trimmed, ignoreCase = true) }).take(MAX_ENTRIES)
        }
        val arr = JSONArray()
        next.forEach(arr::put)
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
        return next
    }

    override fun clear() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    private companion object {
        const val PREFS_NAME = "search_history"
        const val KEY_HISTORY = "queries"
        const val MAX_ENTRIES = 10
    }
}
