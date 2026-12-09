package com.ygsandbox.secureclient.domain.model

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A host-owned read-only media session. Positional reads do not share offsets.
 * Closing rejects new readers; the last in-flight reader closes the owner.
 */
class LocalMediaSession internal constructor(
    val length: Long,
    private val owner: Closeable,
    private val ownerIsOpen: () -> Boolean,
    private val readAt: (position: Long, buffer: ByteArray, offset: Int, count: Int) -> Int,
) : Closeable {
    internal constructor(channel: FileChannel, owner: Closeable = channel) : this(
        channel.size(), owner, { channel.isOpen },
        { position, buffer, offset, count ->
            channel.read(ByteBuffer.wrap(buffer, offset, count), position)
        },
    )
    private val lock = Any()
    private var closed = false
    private var readers = 0

    @Throws(IOException::class)
    fun ensureOpen() = synchronized(lock) {
        if (closed || !ownerIsOpen()) throw IOException("Local media session closed")
    }

    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (position < 0 || offset < 0 || count < 0 || offset > buffer.size - count) {
            throw IOException("Invalid local media range")
        }
        synchronized(lock) {
            if (closed || !ownerIsOpen()) throw IOException("Local media session closed")
            readers++
        }
        try {
            if (count == 0) return 0
            if (position >= length) return -1
            val bounded = minOf(count.toLong(), length - position).toInt()
            return readAt(position, buffer, offset, bounded)
        } finally {
            val release = synchronized(lock) {
                readers--
                closed && readers == 0
            }
            if (release) owner.close()
        }
    }

    override fun close() {
        val release = synchronized(lock) {
            if (closed) false else {
                closed = true
                readers == 0
            }
        }
        if (release) owner.close()
    }
}
