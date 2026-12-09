package com.ygsandbox.secureclient.data

import android.content.Context
import kotlinx.coroutines.flow.asStateFlow
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.store.DocumentCacheStore
import com.ygsandbox.secureclient.domain.store.DocumentTicket
import com.ygsandbox.secureclient.domain.store.DocumentLookup
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Raw HTML documents cached in an app-private directory. The file name is a
 * digest of the request identity, so no user-supplied string ever becomes a
 * path component. Only the native core's confirmed-allowlist responses reach
 * [put] through the repository; a cached hit is replayed only for the exact
 * same url + allowlist combination.
 */
class DocumentCacheStoreImpl internal constructor(private val root: File, private val prefs: android.content.SharedPreferences) : DocumentCacheStore {
    private constructor(context: Context) : this(File(context.filesDir, DIR),
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    init { root.mkdirs() }

    private class PairTicket(key: String, val pair: RoutePair, val route: String,
                             val shared: Boolean, val competitor: DocumentTicket?) : DocumentTicket(key)
    private val canonicalRoot = runCatching { root.canonicalPath }.getOrNull().orEmpty()
    private val lock = ReentrantLock()
    private val writes = DocumentWrites()

    private val policyState = kotlinx.coroutines.flow.MutableStateFlow(
        com.ygsandbox.secureclient.domain.store.DocumentCachePolicy(isEnabled(), isRelayCacheShared()))
    override val policy = policyState.asStateFlow()

    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    override fun setEnabled(value: Boolean) = lock.withLock {
        if (!value) clear()
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        policyState.value = policyState.value.copy(enabled = value)
    }

    override fun isRelayCacheShared(): Boolean = prefs.getBoolean(KEY_RELAY_SHARED, DEFAULT_RELAY_SHARED)

    override fun setRelayCacheShared(value: Boolean) = lock.withLock {
        // Key identity changes with this policy; purge before committing it.
        clear()
        prefs.edit().putBoolean(KEY_RELAY_SHARED, value).apply()
        policyState.value = policyState.value.copy(shareRelay = value)
    }

    /** Cache identity follows the user's relay-sharing policy:
     *  - shared OFF (default): transport is bound in, so relay bytes are only
     *    hit under the same relay+mode; switching to Direct or replacing the
     *    relay fetches again rather than replaying bytes from a withdrawn source.
     *  - shared ON: the mode is dropped from identity but the relay endpoint is
     *    still bound. The user has chosen to trust that relay's markup across
     *    transports, yet replacing the relay still isolates entries.
     * The url carries the confirmed domain, the allowlist is bound in, and the
     * manifest checksum binds markup to the parser that produced it. */
    private fun key(url: String, allowed: List<String>, options: FetchOptions, parserId: String, route: String): String {
        val identity = buildString {
            // Retire entries written before native fetches rejected incomplete
            // document responses. They expire through normal cache eviction.
            append("dated-document-v4").append('\n')
            append(url).append('\n')
            allowed.toSortedSet().joinToString(",").let { append(it).append('\n') }
            append(options.installationId).append('\n')
            append(route).append('\n')
            append(parserId).append('\n')
            if (!isRelayCacheShared()) append(options.connectionMode).append('\n')
            // relayUrl stays in identity in both modes: replacing the relay
            // must never reuse pages an earlier endpoint supplied.
            append(options.relayUrl).append('\n')
            // A strict request must never replay markup obtained over a
            // potentially cleartext relay, even with relay sharing enabled.
            if (options.relayHttpsOnly) append("https-only\n")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        // Byte is signed; mask to 0..255 so each digest byte renders exactly
        // two hex digits (a negative byte would otherwise widen to 8 digits
        // and break the 64-char key invariant enforced by fileFor).
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun fileFor(key: String, pair: Boolean = false): File? {
        // The key is a hex digest we generated, but validate anyway so no
        // future caller can turn a key into a path outside app-private storage.
        if (key.length != 64 || key.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val file = File(root, if (pair) "$key.pair" else "$key.html")
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (canonicalRoot.isEmpty() || !canonical.startsWith(canonicalRoot + File.separator)) return null
        return file
    }

    override fun findFresh(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
                           maxAgeSeconds: Int?): String? = lock.withLock {
        if (!cacheUsable(options, maxAgeSeconds)) return null
        findFreshLocked(url, allowed, options, parserId, maxAgeSeconds, DocumentPartitions.writable(options))
    }

    override fun begin(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
                       bypass: Boolean, maxAgeSeconds: Int?): DocumentLookup = lock.withLock {
        if (!cacheUsable(options, maxAgeSeconds)) return DocumentLookup()
        val writable = DocumentPartitions.writable(options)
        if (!bypass) findFreshLocked(url, allowed, options, parserId, maxAgeSeconds, writable)?.let {
            return DocumentLookup(hit = it)
        }
        val pair = pairFile(url, allowed, options, parserId)?.let { file ->
            RoutePair(file, listOf("direct", "relay").map { route ->
                checkNotNull(fileFor(key(url, allowed, options, parserId, route)))
            })
        }
        val tickets = mutableMapOf<String, DocumentTicket>()
        for (route in writable) {
            val id = key(url, allowed, options, parserId, route)
            val competitor = if (bypass && options.connectionMode == "auto" && route == "relay")
                tickets.getValue("direct") else null
            val ticket = if (pair == null) DocumentTicket(id)
                else PairTicket(id, pair, route, isRelayCacheShared(), competitor)
            tickets[route] = writes.begin(ticket)
        }
        DocumentLookup(tickets = tickets)
    }

    private fun pairFile(url: String, allowed: List<String>, options: FetchOptions, parserId: String): File? {
        if (options.relayUrl.isBlank() || (!isRelayCacheShared() && options.connectionMode != "auto")) return null
        return checkNotNull(fileFor(key(url, allowed, options, parserId, "route-pair-v1"), pair = true))
    }

    private fun cacheUsable(options: FetchOptions, maxAgeSeconds: Int?): Boolean =
        isEnabled() && maxAgeSeconds != 0 && options.installationId.isNotBlank()

    private fun findFreshLocked(url: String, allowed: List<String>, options: FetchOptions, parserId: String,
                                maxAgeSeconds: Int?, writable: List<String>): String? {
        val readable = if (isRelayCacheShared() && options.relayUrl.isNotBlank()) {
            (writable + listOf("direct", "relay")).distinct()
        } else writable
        pairFile(url, allowed, options, parserId)?.takeUnless { java.nio.file.Files.notExists(it.toPath()) }?.let { pair ->
            return try { RoutePair(pair).read(readable, options.connectionMode == "auto", maxAgeSeconds) }
            catch (_: java.io.IOException) { null }
        }
        for (route in readable) {
            val key = key(url, allowed, options, parserId, route)
            val file = fileFor(key)
            if (file != null && file.length() in 1..MAX_FILE_BYTES) {
                val text = runCatching {
                    file.bufferedReader(Charsets.UTF_8).use { reader ->
                        // Fixed-width time header. Never scan an unbounded first line.
                        val stamp = CharArray(14)
                        for (i in stamp.indices) {
                            val c = reader.read()
                            if (c < 0) return@use null
                            stamp[i] = c.toChar()
                        }
                        val written = String(stamp, 0, 13).toLongOrNull() ?: return@use null
                        if (stamp.last() != '\n' || !DocumentWrites.fresh(written, System.currentTimeMillis(), maxAgeSeconds)) return@use null
                        reader.readText()
                    }
                }.getOrNull()
                if (text != null) {
                    file.setLastModified(System.currentTimeMillis())
                    return text
                }
            }
        }
        return null
    }

    override fun finish(ticket: DocumentTicket) = lock.withLock { writes.finish(ticket) }

    override fun put(ticket: DocumentTicket, html: String, canPublish: () -> Boolean) = lock.withLock {
        if (!writes.current(ticket) || !isEnabled()) return@withLock
        if (ticket is PairTicket) {
            if (ticket.competitor != null && !writes.current(ticket.competitor)) return@withLock
            try {
                // RoutePair writes to a temp file internally; gate the final
                // rename on the deadline so an expired request cannot publish
                // markup that the dispatcher has already rejected.
                ticket.pair.write(ticket.route, html, ticket.competitor != null, ticket.shared, canPublish)
                if (canPublish()) evictIfNeeded()
            } catch (_: java.io.IOException) { /* Optional cache. Never undo a published rename. */ }
            return@withLock
        }
        val file = fileFor(ticket.key) ?: return@withLock
        val tmp = File(root, "${ticket.key}.tmp")
        try {
            tmp.bufferedWriter().use {
                it.write(System.currentTimeMillis().toString().padStart(13, '0')); it.newLine(); it.write(html)
            }
            // Staging is complete. Recheck before the atomic rename; an expired
            // request only drops its temp file, keeping the previous cache.
            if (canPublish() && tmp.length() <= MAX_FILE_BYTES && tmp.renameTo(file)) evictIfNeeded()
        } catch (_: java.io.IOException) {
            // Cache I/O is optional; an authorized response remains usable.
        } finally { tmp.delete() }
        Unit
    }

    override fun clear() = lock.withLock {
        // Advance the boundary before deleting so any in-flight fetch's later
        // put is rejected, even if its delete races with ours.
        writes.clear()
        if (!root.exists()) return@withLock
        val files = root.listFiles() ?: throw java.io.IOException("Cannot list document cache")
        for (file in files) {
            if (!file.delete() && file.exists()) {
                throw java.io.IOException("Cannot clear document cache")
            }
        }
    }

    private fun evictIfNeeded() {
        val files = root.listFiles()?.filter { it.isFile } ?: return
        // Each transport slot is a cached document even when both slots
        // share one atomic record. Count malformed pairs conservatively.
        fun weight(file: File): Int =
            if (file.name.endsWith(".pair")) RoutePair(file).slotCount() else 1
        var count = files.sumOf(::weight)
        var bytes = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (count <= MAX_ENTRIES && bytes <= MAX_TOTAL_BYTES) break
            val size = file.length()
            val entries = weight(file)
            if (file.delete()) { count -= entries; bytes -= size }
        }
    }

    companion object {
        @Volatile private var instance: DocumentCacheStoreImpl? = null
        fun forApp(context: Context): DocumentCacheStoreImpl = instance ?: synchronized(this) {
            instance ?: DocumentCacheStoreImpl(context.applicationContext).also { instance = it }
        }
        private const val MAX_FILE_BYTES = 8L * 1024 * 1024 + 14
        private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
        const val PREFS_NAME = "document_cache"
        const val KEY_ENABLED = "enabled"
        const val DEFAULT_ENABLED = true
        const val KEY_RELAY_SHARED = "relay_shared"
        const val DEFAULT_RELAY_SHARED = false
        const val DIR = "doc_cache"
        const val MAX_ENTRIES = 200
    }
}
