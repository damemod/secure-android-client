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

    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    override fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        if (!value) clear()
    }

    /** Connection mode and relay are transports, not document identity: a page
     * fetched over relay must be reopenable over direct and offline. The url
     * carries the confirmed domain, the allowlist is bound in, and the manifest
     * checksum binds the markup to the parser that produced it — a re-imported
     * source with new selectors cannot replay stale HTML. */
    override fun key(url: String, allowed: List<String>, options: FetchOptions, parserId: String): String {
        val identity = buildString {
            append(url).append('\n')
            allowed.toSortedSet().joinToString(",").let { append(it).append('\n') }
            append(parserId).append('\n')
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

    override fun put(key: String, html: String) = lock.withLock {
        val file = fileFor(key) ?: return
        runCatching {
            file.writeText(html, Charsets.UTF_8)
            evictIfNeeded()
        }
        Unit
    }

    override fun clear() = lock.withLock {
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
        const val DIR = "doc_cache"
        const val MAX_ENTRIES = 200
    }
}
