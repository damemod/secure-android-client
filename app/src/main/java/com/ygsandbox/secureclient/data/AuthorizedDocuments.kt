package com.ygsandbox.secureclient.data
import com.ygsandbox.secureclient.domain.model.DocumentReceipt
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.store.DocumentCacheStore

internal sealed interface CacheOnlyDocument {
    data class Loaded(val body: String) : CacheOnlyDocument
    data object NotLoaded : CacheOnlyDocument
}

/** Temporary browsing does not even compute a persistent key; a native grant
 * is required for either a cache hit or an actual network read. */
internal class AuthorizedDocuments(private val store: DocumentCacheStore?,
    private val fetch: (String, FetchOptions) -> DocumentReceipt) {
    /** A miss never enters the fetch path and never reserves a write. */
    fun readCached(
        url: String,
        allowed: List<String>,
        options: FetchOptions,
        parserId: String,
        maxAgeSeconds: Int?,
    ): CacheOnlyDocument {
        requireCurrent(allowed, options)
        val cached = store.takeUnless { options.temporary || options.installationId.isBlank() || maxAgeSeconds == 0 }
            ?.findFresh(url, allowed, options, parserId, maxAgeSeconds)
        requireCurrent(allowed, options)
        return if (cached == null) CacheOnlyDocument.NotLoaded else CacheOnlyDocument.Loaded(cached)
    }

    fun load(
        url: String,
        allowed: List<String>,
        options: FetchOptions,
        parserId: String,
        bypassCache: Boolean = false,
        maxAgeSeconds: Int?,
    ): String = loadParsed(url, allowed, options, parserId, bypassCache, maxAgeSeconds) { it }

    /** Validate a typed document before committing its raw response to disk. */
    fun <T> loadParsed(
        url: String,
        allowed: List<String>,
        options: FetchOptions,
        parserId: String,
        bypassCache: Boolean,
        maxAgeSeconds: Int?,
        parse: (String) -> T,
    ): T {
        val authorization = requireCurrent(allowed, options)
        val cache = store.takeUnless { options.temporary || options.installationId.isBlank() }
        val lookup = cache?.begin(url, allowed, options, parserId, bypassCache, maxAgeSeconds)
        lookup?.hit?.let {
            check(options.isCurrent) { "source authorization ended" }
            return parse(it).also { check(options.isCurrent) { "document authorization ended" } }
        }
        val tickets = lookup?.tickets.orEmpty()
        try {
            check(options.isCurrent) { "document authorization ended" }
            val receipt = fetch(url, options)
            check(receipt.route in DocumentPartitions.writable(options)) { "unexpected document transport" }
            check(options.isCurrent) { "document authorization ended" }
            val parsed = parse(receipt.body)
            val ticket = tickets[receipt.route]
            synchronized(options.transportRevoked) {
                synchronized(authorization.revoked) {
                    check(options.isCurrent) { "document authorization ended" }
                    // A request that expired while parsing must not publish
                    // its body as fresh cache. `put` stamps its own write time,
                    // so a slow parse would otherwise make stale markup look
                    // freshly fetched and extend its lifetime past the grant.
                    check(options.remainingMillis() > 0) { "document authorization ended" }
                    // The cache re-checks this after staging but before rename,
                    // closing the window where the deadline expires mid-write.
                    if (ticket != null) cache?.put(ticket, receipt.body) { options.isCurrent }
                }
            }
            return parsed
        } finally {
            tickets.values.forEach { cache?.finish(it) }
        }
    }
    private fun requireCurrent(allowed: List<String>, options: FetchOptions) =
        requireNotNull(options.authorization).also {
            check(options.isCurrent && it.allowedHosts == allowed) { "source authorization ended" }
        }
}
