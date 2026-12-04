package com.ygsandbox.secureclient.domain.store

import com.ygsandbox.secureclient.domain.model.FetchOptions

/**
 * App-private cache of raw document responses, keyed by the exact request that
 * produced them. A hit avoids a network round-trip entirely, so a page already
 * fetched (over direct or relay transport) can be reopened offline.
 *
 * Security: only responses obtained through the confirmed allowlist are ever
 * stored, and the key binds url + allowlist + parser checksum + relay endpoint.
 * By default the connection mode is bound in too, so relay markup is isolated
 * from Direct and stops being reused the moment the user switches transport or
 * replaces the relay. The user may opt in to sharing relay pages with Direct;
 * the relay endpoint stays in the key in both cases, so replacing it still
 * isolates entries. This is a trust choice, never a capability widening —
 * playback/download are unaffected and every native range request re-checks
 * the allowlist.
 */
interface DocumentCacheStore {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)

    /** User-controlled trust policy: may markup fetched through a relay be
     * served as a cache hit after switching to Direct? Default false keeps each
     * transport isolated. Enabling it makes the key relay-endpoint-bound but
     * mode-independent; changing the relay still isolates, so withdrawing trust
     * from an endpoint takes effect. This never widens the host allowlist —
     * every network fetch still re-checks confirmed domains in the native core. */
    fun isRelayCacheShared(): Boolean
    fun setRelayCacheShared(value: Boolean)

    /** [parserId] binds the cached HTML to the manifest that parses it: a
     * re-imported source with different selectors cannot replay stale markup. */
    fun key(url: String, allowed: List<String>, options: FetchOptions, parserId: String): String
    fun get(key: String): String?
    /** Monotonic purge boundary. A fetch captures this before starting; if a
     * clear or disable advances it meanwhile, that fetch's later [put] is
     * dropped so stale markup cannot be re-published after a purge. */
    fun currentGeneration(): Long
    fun put(key: String, html: String, requestGeneration: Long)
    fun clear()
}
