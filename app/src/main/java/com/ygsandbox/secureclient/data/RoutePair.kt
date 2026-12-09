package com.ygsandbox.secureclient.data

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** A private, versioned two-slot file. Never interpret v4 raw files as pairs. */
internal class RoutePair(private val file: File, private val legacy: List<File> = emptyList(),
                         private val publish: (File, File) -> Unit = ::publishPair) {
    private data class Slot(val time: Long, val bytes: ByteArray)
    private data class Record(var skipAutoDirect: Boolean = false, val slots: Array<Slot?> = arrayOfNulls(2))

    private class CorruptRecord : IOException("invalid cache record")

    private fun record(): Record {
        if (Files.notExists(file.toPath())) return Record()
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val result = Record(input.readBoolean())
                for (i in 0..1) {
                    val length = input.readInt()
                    if (length == -1) continue
                    if (length !in 0..MAX_BODY) throw CorruptRecord()
                    val time = input.readLong()
                    result.slots[i] = Slot(time, ByteArray(length).also(input::readFully))
                }
                if (input.read() != -1) throw CorruptRecord()
                result
            }
        } catch (_: EOFException) {
            throw CorruptRecord()
        }
    }

    /** Count records without allocating their bodies. Invalid files cost two slots. */
    fun slotCount(): Int = try {
        RandomAccessFile(file, "r").use { input ->
            input.readBoolean()
            var count = 0
            for (i in 0..1) {
                val length = input.readInt()
                if (length == -1) continue
                if (length !in 0..MAX_BODY) throw IOException("invalid slot")
                input.readLong()
                val end = input.filePointer + length
                if (end > input.length()) throw IOException("truncated slot")
                input.seek(end)
                count++
            }
            if (input.filePointer != input.length()) throw IOException("trailing slot data")
            count.coerceAtLeast(1)
        }
    } catch (_: IOException) { 2 }

    fun read(routes: List<String>, auto: Boolean, age: Int?): String? {
        val state = record()
        for (route in routes) {
            val direct = route == "direct"
            if (auto && direct && state.skipAutoDirect) continue
            val slot = state.slots[if (direct) 0 else 1] ?: continue
            if (DocumentWrites.fresh(slot.time, System.currentTimeMillis(), age)) {
                file.setLastModified(System.currentTimeMillis())
                return slot.bytes.toString(Charsets.UTF_8)
            }
        }
        return null
    }

    fun write(route: String, html: String, retireDirect: Boolean, shared: Boolean,
              canPublish: () -> Boolean = { true }) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY) return
        // v4 keys already bind this exact policy. Publish an equivalent baseline
        // before unlinking either raw slot. Never publish changed state until all
        // old names are gone, so eviction cannot resurrect an obsolete page.
        if (legacy.any { !Files.notExists(it.toPath()) }) {
            if (Files.notExists(file.toPath())) {
                val baseline = Record()
                legacy.forEachIndexed { i, raw -> baseline.slots[i] = legacySlot(raw) }
                save(baseline)
            }
            syncDirectory(file)
            legacy.forEach { Files.deleteIfExists(it.toPath()) }
            syncDirectory(file)
        }
        // A malformed cache is only a miss. An authorized fresh response may
        // replace it; I/O errors still fail without discarding any record.
        val state = try { record() } catch (_: CorruptRecord) { Record() }
        val direct = route == "direct"
        state.slots[if (direct) 0 else 1] = Slot(System.currentTimeMillis(), bytes)
        if (direct) state.skipAutoDirect = false
        if (retireDirect) {
            state.skipAutoDirect = true
            if (!shared) state.slots[0] = null
        }
        save(state, canPublish)
    }

    private fun legacySlot(raw: File): Slot? {
        if (Files.notExists(raw.toPath())) return null
        val size = Files.size(raw.toPath())
        if (size !in 14..MAX_BODY + 14L) return null
        return DataInputStream(raw.inputStream().buffered()).use { input ->
            val header = ByteArray(14).also(input::readFully)
            val time = String(header, 0, 13, Charsets.US_ASCII).toLongOrNull()
            if (time == null || header.last() != 10.toByte()) null
            else Slot(time, ByteArray(size.toInt() - 14).also(input::readFully))
        }
    }

    private fun save(state: Record, canPublish: () -> Boolean = { true }) {
        val tmp = File.createTempFile("pair-", ".tmp", file.parentFile)
        try {
            FileOutputStream(tmp).use { raw ->
                val out = DataOutputStream(raw.buffered())
                out.writeBoolean(state.skipAutoDirect)
                for (slot in state.slots) {
                    out.writeInt(slot?.bytes?.size ?: -1)
                    if (slot != null) { out.writeLong(slot.time); out.write(slot.bytes) }
                }
                out.flush()
                raw.fd.sync()
            }
            // Staged and synced. Only publish if the request deadline still
            // holds; otherwise drop the temp file and keep the old record.
            if (canPublish()) publish(tmp, file)
        } finally { tmp.delete() }
    }

    companion object { private const val MAX_BODY = 8 * 1024 * 1024 }
}

private fun publishPair(tmp: File, file: File) {
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    // Already visible; a directory-sync failure must never trigger rollback.
    syncDirectory(file)
}

private fun syncDirectory(file: File) {
    FileChannel.open(file.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
}
