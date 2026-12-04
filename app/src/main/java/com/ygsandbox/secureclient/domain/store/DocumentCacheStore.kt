package com.ygsandbox.secureclient.domain.store

import com.ygsandbox.secureclient.domain.model.FetchOptions

/**
 * App-private cache of raw document responses, keyed by the exact request that
 * produced them. A hit avoids a network round-trip entirely, so a page already
 * fetched (over direct or relay transport) can be reopened offline.
 *
 * Security: only responses obtained through the confirmed allowlist are ever
 * stored, and the key binds url + allowlist + parser checksum, so a cache entry
 * can never be replayed for a different host set or a different manifest.
 * Transport is intentionally excluded: a page fetched over relay reopens over
 * direct or offline. Playback/download are unaffected — they keep re-checking
 * the allowlist on every native range request.
 */
interface DocumentCacheStore {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)
    /** [parserId] binds the cached HTML to the manifest that parses it: a
     * re-imported source with different selectors cannot replay stale markup. */
    fun key(url: String, allowed: List<String>, options: FetchOptions, parserId: String): String
    fun get(key: String): String?
    fun put(key: String, html: String)
    fun clear()
}
