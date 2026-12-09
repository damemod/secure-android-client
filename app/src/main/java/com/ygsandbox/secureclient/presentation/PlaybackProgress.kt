package com.ygsandbox.secureclient.presentation

import android.content.Context
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

internal interface ProgressPreferences {
    fun enabled(): Boolean
    fun data(): String?
    /** Disabling also erases data atomically. */
    fun setEnabled(enabled: Boolean)
    fun setData(value: String?)
}

private class AndroidProgressPreferences(context: Context) : ProgressPreferences {
    private val prefs = context.applicationContext.getSharedPreferences("playback_progress", Context.MODE_PRIVATE)

    override fun enabled(): Boolean = prefs.getBoolean("enabled", false)
    override fun data(): String? = prefs.getString("positions", null)
    override fun setEnabled(enabled: Boolean) {
        val edit = prefs.edit().putBoolean("enabled", enabled)
        if (!enabled) edit.remove("positions")
        edit.apply()
    }
    override fun setData(value: String?) {
        val edit = prefs.edit()
        if (value == null) edit.remove("positions") else edit.putString("positions", value)
        edit.apply()
    }
}

@Serializable
private data class ProgressEntry(val key: String, val position: Long)

/** Only opaque digests and positions are stored in app-private preferences. */
internal class PlaybackProgressStore(private val prefs: ProgressPreferences) {
    constructor(context: Context) : this(AndroidProgressPreferences(context))

    fun enabled(): Boolean = prefs.enabled()
    fun setEnabled(enabled: Boolean) = prefs.setEnabled(enabled)
    fun clear() = prefs.setData(null)

    private fun entries(): List<ProgressEntry> = runCatching {
        val raw = prefs.data() ?: "[]"
        if (raw.length > 16_384) return emptyList()
        Json.decodeFromString<List<ProgressEntry>>(raw)
            .asSequence()
            .filter { it.key.matches(KEY_PATTERN) && it.position > 0 }
            .take(MAX_ENTRIES)
            .toList()
    }.getOrDefault(emptyList())

    fun load(identity: String): Long? {
        if (!enabled() || identity.isBlank()) return null
        val key = PlaybackProgressPolicy.hash(identity)
        return entries().firstOrNull { it.key == key }?.position
    }

    fun save(identity: String, position: Long?) {
        if (!enabled() || identity.isBlank()) return
        val key = PlaybackProgressPolicy.hash(identity)
        val next = entries().filterNot { it.key == key }.toMutableList()
        if (position != null) next.add(0, ProgressEntry(key, position))
        prefs.setData(Json.encodeToString(next.take(MAX_ENTRIES)))
    }

    companion object {
        const val MAX_ENTRIES = 100
        private val KEY_PATTERN = Regex("[0-9a-f]{64}")
    }
}

/** Null is a private epoch. Crossing a privacy boundary permanently retires this lease. */
internal fun playbackProgressPermission(epoch: Long?, current: () -> Long?): () -> Boolean =
    { epoch != null && current() == epoch }

internal object PlaybackProgressPolicy {
    private const val MIN_POSITION = 5_000L
    private const val END_MARGIN = 10_000L

    /** Keep legacy title-based progress while separating independently stored downloads. */
    fun localIdentity(record: DownloadRecord): String = if (record.storageKey.isEmpty()) {
        "local:" + record.title
    } else {
        "local-download:" + record.storageKey
    }

    fun resumable(position: Long, duration: Long, seekable: Boolean, live: Boolean): Long? {
        if (!seekable || live || duration <= END_MARGIN || position < MIN_POSITION) return null
        return position.takeIf { it < duration - END_MARGIN }
    }

    fun hash(identity: String): String = MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** A monotonic deadline stays correct across wall-clock changes. */
internal object PlaybackSleepTimer {
    fun deadline(now: Long, minutes: Int): Long? =
        if (minutes in listOf(15, 30, 60)) now + minutes * 60_000L else null

    fun remaining(deadline: Long, now: Long): Long = (deadline - now).coerceAtLeast(0L)
}
