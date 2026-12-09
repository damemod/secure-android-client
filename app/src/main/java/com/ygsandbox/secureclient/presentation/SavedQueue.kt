package com.ygsandbox.secureclient.presentation

import android.content.Context
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A saved queue contains only opaque identities from one installation, never grants or titles. */
internal object SavedQueue {
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private val digest = Regex("[0-9a-f]{64}")

    fun binding(plugin: InstalledPlugin?): String? = plugin?.takeIf {
        it.enabled && it.domainConfirmed && uuid.matches(it.installationId) && digest.matches(it.checksum)
    }?.let { PlaybackProgressPolicy.hash(listOf(it.installationId, it.manifest.id, it.checksum).joinToString("\u0000")) }

    private fun key(binding: String, row: QueueRef) =
        PlaybackProgressPolicy.hash("$binding\u0000${row.kind.name}\u0000${row.id}")

    fun encode(binding: String, entries: List<QueueRef>): String =
        (listOf(binding) + entries.take(32).map { key(binding, it) }).joinToString("\n")

    fun restore(binding: String, raw: String?, visible: List<QueueRef>): PlaybackQueue? {
        if (raw == null || raw.length !in 1..2144) return null
        val fields = raw.split('\n')
        if (fields.size !in 2..33 || fields.first() != binding) return null
        val saved = fields.drop(1)
        if (saved.distinct().size != saved.size || saved.any { !digest.matches(it) }) return null
        val byId = visible.associateBy { key(binding, it) }
        return PlaybackQueue(entries = saved.map { byId[it] ?: return null })
    }

    fun owns(binding: String, raw: String): Boolean =
        digest.matches(binding) && raw.length in 1..2144 &&
            raw.substringBefore('\n') == binding

    @Volatile private var process: SavedQueueSnapshots? = null

    fun store(context: Context): SavedQueueSnapshots = process ?: synchronized(this) {
        process ?: context.applicationContext.getSharedPreferences("saved_queue", Context.MODE_PRIVATE).let { prefs ->
            SavedQueueSnapshots(prefs.getString("snapshot", null)) { value ->
                prefs.edit().putString("snapshot", value).apply()
            }.also { process = it }
        }
    }
}

/** One process-owned slot. A new save is a new identity even when its bytes match the old one. */
internal class SavedQueueSnapshots(raw: String?, private val write: (String?) -> Unit) {
    class Entry internal constructor(internal val raw: String) {
        fun belongsTo(binding: String) = SavedQueue.owns(binding, raw)
    }

    private val lock = Any()
    private val mutable = MutableStateFlow(raw?.let(::Entry))
    val current = mutable.asStateFlow()

    fun save(binding: String, entries: List<QueueRef>) {
        if (entries.isEmpty()) return
        val next = Entry(SavedQueue.encode(binding, entries))
        synchronized(lock) {
            write(next.raw)
            mutable.value = next
        }
    }

    fun restore(binding: String, visible: List<QueueRef>): PlaybackQueue? =
        SavedQueue.restore(binding, current.value?.raw, visible)

    fun forget(binding: String, expected: Entry): Boolean = synchronized(lock) {
        if (mutable.value !== expected || !expected.belongsTo(binding)) return@synchronized false
        write(null)
        mutable.value = null
        true
    }
}
