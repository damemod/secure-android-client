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
data class DocumentCachePolicy(val enabled: Boolean, val shareRelay: Boolean)

interface DocumentCacheStore {
    val policy: kotlinx.coroutines.flow.StateFlow<DocumentCachePolicy>? get() = null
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

    /** Inspect the same freshness and trust policy as [begin] without reserving a write. */
    fun findFresh(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
                  maxAgeSeconds: Int?): String?

    /** Resolve trust policy, inspect freshness and reserve a write under one lock. */
    fun begin(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
              bypass: Boolean, maxAgeSeconds: Int?): DocumentLookup
    /** Publish staged bytes only while [canPublish] still holds. It is checked
     * after staging but before any atomic rename, so an expired request can
     * discard its temp file without replacing an older cache entry. */
    fun put(ticket: DocumentTicket, html: String, canPublish: () -> Boolean = { true })
    fun finish(ticket: DocumentTicket)
    fun clear()
}

open class DocumentTicket(val key: String)
data class DocumentLookup(val hit: String? = null, val tickets: Map<String, DocumentTicket> = emptyMap())
