package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.model.FetchOptions
import com.ygsandbox.secureclient.domain.store.DocumentCacheStore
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
class DocumentCacheStoreImpl(context: Context) : DocumentCacheStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val root = File(context.applicationContext.filesDir, DIR).also { it.mkdirs() }
    private val canonicalRoot = runCatching { root.canonicalPath }.getOrNull().orEmpty()
    private val lock = ReentrantLock()
    // Advanced by every clear/disable. A fetch that began before the boundary
    // carries the old value and its result is discarded instead of reviving a
    // page the user just purged.
    @Volatile
    private var purgeGeneration = 0L

    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    override fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        if (!value) clear()
    }

    override fun isRelayCacheShared(): Boolean = prefs.getBoolean(KEY_RELAY_SHARED, DEFAULT_RELAY_SHARED)

    override fun setRelayCacheShared(value: Boolean) {
        prefs.edit().putBoolean(KEY_RELAY_SHARED, value).apply()
        // Key identity changes with this policy; purge so old-scheme entries
        // cannot be replayed under the new semantics.
        clear()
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
    override fun key(url: String, allowed: List<String>, options: FetchOptions, parserId: String): String {
        val identity = buildString {
            append(url).append('\n')
            allowed.toSortedSet().joinToString(",").let { append(it).append('\n') }
            append(parserId).append('\n')
            if (!isRelayCacheShared()) append(options.connectionMode).append('\n')
            // relayUrl stays in identity in both modes: replacing the relay
            // must never reuse pages an earlier endpoint supplied.
            append(options.relayUrl).append('\n')
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        // Byte is signed; mask to 0..255 so each digest byte renders exactly
        // two hex digits (a negative byte would otherwise widen to 8 digits
        // and break the 64-char key invariant enforced by fileFor).
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun fileFor(key: String): File? {
        // The key is a hex digest we generated, but validate anyway so no
        // future caller can turn a key into a path outside app-private storage.
        if (key.length != 64 || key.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val file = File(root, "$key.html")
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (canonicalRoot.isEmpty() || !canonical.startsWith(canonicalRoot + File.separator)) return null
        return file
    }

    override fun get(key: String): String? = lock.withLock {
        val file = fileFor(key) ?: return null
        if (!file.exists()) return null
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            // Refresh mtime on read so eviction approximates LRU and a page the
            // user is actively revisiting is not the one we drop first.
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            text
        }.getOrNull()
    }

    override fun currentGeneration(): Long = purgeGeneration

    override fun put(key: String, html: String, requestGeneration: Long) = lock.withLock {
        // A clear/disable that happened after this fetch captured its
        // generation advances the counter; discard the result instead of
        // re-publishing a page the user just purged.
        if (requestGeneration != purgeGeneration) return@withLock Unit
        val file = fileFor(key) ?: return@withLock Unit
        runCatching {
            // Publish atomically: a reader never sees a partially written
            // document as a cache hit, even if a write was interrupted.
            val tmp = File(root, "$key.tmp")
            tmp.writeText(html, Charsets.UTF_8)
            if (!tmp.renameTo(file)) tmp.delete()
            evictIfNeeded()
        }
        Unit
    }

    override fun clear() = lock.withLock {
        // Advance the boundary before deleting so any in-flight fetch's later
        // put is rejected, even if its delete races with ours.
        purgeGeneration++
        root.listFiles()?.forEach { runCatching { it.delete() } }
        Unit
    }

    private fun evictIfNeeded() {
        val files = root.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_ENTRIES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_ENTRIES)
            .forEach { runCatching { it.delete() } }
    }

    private companion object {
        const val PREFS_NAME = "document_cache"
        const val KEY_ENABLED = "enabled"
        const val DEFAULT_ENABLED = true
        const val KEY_RELAY_SHARED = "relay_shared"
        const val DEFAULT_RELAY_SHARED = false
        const val DIR = "doc_cache"
        const val MAX_ENTRIES = 200
    }
}
