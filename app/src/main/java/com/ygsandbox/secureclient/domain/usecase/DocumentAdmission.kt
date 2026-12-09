package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull

/** Caps running and admitted document work across all windows. An installation
 * ID is assigned by the host and preserved across state changes. A fresh
 * installation has a new ID even if it imports the same manifest. */
internal class DocumentAdmission(
    globalParallelism: Int = 4,
    private val sourceParallelism: Int = 2,
    private val maxAdmitted: Int = 16,
    private val maxSourceAdmitted: Int = 6,
    private val queueMillis: Long = 10_000,
) {
    internal class Busy : IllegalStateException("document admission exhausted")

    private class Source(parallelism: Int) {
        val slots = Semaphore(parallelism)
        var admitted = 0
    }

    private val slots = Semaphore(globalParallelism)
    private data class Key(val pluginId: String, val installationId: String)

    private val sources = mutableMapOf<Key, Source>()
    private var admitted = 0

    suspend fun <T> run(plugin: InstalledPlugin, block: suspend () -> T): T {
        val key = Key(plugin.manifest.id, plugin.installationId)
        val source = synchronized(sources) {
            if (admitted >= maxAdmitted || (sources[key]?.admitted ?: 0) >= maxSourceAdmitted) throw Busy()
            sources.getOrPut(key) { Source(sourceParallelism) }.also {
                it.admitted++
                admitted++
            }
        }
        var sourceHeld = false
        var globalHeld = false
        try {
            val ready = withTimeoutOrNull(queueMillis) {
                source.slots.acquire()
                sourceHeld = true
                slots.acquire()
                globalHeld = true
                true
            } ?: false
            if (!ready) throw Busy()
            return block()
        } finally {
            // The caller runs synchronous JNI in a structured withContext.
            // Cancelling its coroutine does not release a slot while JNI runs.
            if (globalHeld) slots.release()
            if (sourceHeld) source.slots.release()
            synchronized(sources) {
                if (--source.admitted == 0) sources.remove(key)
                admitted--
            }
        }
    }

    companion object {
        val process = DocumentAdmission()
    }
}
