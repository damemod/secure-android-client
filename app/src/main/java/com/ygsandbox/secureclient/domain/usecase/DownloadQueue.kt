package com.ygsandbox.secureclient.domain.usecase

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex

/** Reserve before launching the coroutine. The reservation covers both waiting and writing. */
internal class DownloadQueue(private val capacity: Int = 32, val writer: Mutex = Mutex()) {
    private val keys = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val removing = mutableSetOf<String>()
    private var cleaning = false

    @Synchronized fun reserve(key: String): Boolean {
        if (cleaning || key in removing || key in keys || keys.size >= capacity) return false
        keys[key] = CompletableDeferred()
        return true
    }

    fun release(key: String) {
        val signal = synchronized(this) { keys.remove(key) }
        signal?.complete(Unit)
    }

    /** Wait outside the writer: the earlier download might still need it. */
    class Removal(val preceding: Deferred<Unit>?)
    @Synchronized fun reserveRemoval(key: String): Removal? =
        if (!cleaning && removing.add(key)) Removal(keys[key]) else null
    @Synchronized fun releaseRemoval(key: String) { removing.remove(key) }

    /** Reserve the entire managed staging area only while the queue is idle. */
    suspend fun <T : Any> tryCleanup(block: suspend () -> T): T? {
        synchronized(this) {
            if (cleaning || keys.isNotEmpty() || removing.isNotEmpty()) return null
            cleaning = true
        }
        return try {
            block()
        } finally {
            synchronized(this) { cleaning = false }
        }
    }

    companion object { val process = DownloadQueue() }
}
