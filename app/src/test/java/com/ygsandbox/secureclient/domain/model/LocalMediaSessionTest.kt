package com.ygsandbox.secureclient.domain.model

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class LocalMediaSessionTest {
    @Test fun interruptedReaderReleasesItsLeaseWithoutClosingTheSession() {
        var closes = 0
        var throwOnce = true
        val session = LocalMediaSession(1, java.io.Closeable { closes++ }, { closes == 0 }) {
                position, buffer, offset, _ ->
            assertEquals(0L, position)
            if (throwOnce) {
                throwOnce = false
                throw java.io.InterruptedIOException("test interruption")
            }
            buffer[offset] = 7
            1
        }
        val buffer = ByteArray(2)
        try {
            assertThrows(java.io.InterruptedIOException::class.java) { session.read(0, buffer, 1, 1) }
            assertEquals(0, closes)
            assertEquals(1, session.read(0, buffer, 1, 1))
            assertEquals(7, buffer[1].toInt())
        } finally { session.close() }
        assertEquals(1, closes)
    }

    @Test fun oldSessionsSurviveReplacementRemovalAndOtherSessionClose() {
        val dir = Files.createTempDirectory("local-media")
        val target = dir.resolve("media")
        val replacement = dir.resolve("new")
        Files.write(target, byteArrayOf(10, 11, 12))
        val first = LocalMediaSession(FileChannel.open(target, StandardOpenOption.READ))
        val second = LocalMediaSession(FileChannel.open(target, StandardOpenOption.READ))
        try {
            Files.write(replacement, byteArrayOf(70, 71, 72))
            Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING)
            val fresh = LocalMediaSession(FileChannel.open(target, StandardOpenOption.READ))
            try {
                val data = ByteArray(4)
                assertEquals(1, first.read(2, data, 0, 1))
                assertEquals(12, data[0].toInt())
                Files.delete(target)
                first.close()
                assertEquals(1, second.read(1, data, 0, 1))
                assertEquals(11, data[0].toInt())
                assertEquals(1, fresh.read(2, data, 0, 1))
                assertEquals(72, data[0].toInt())
                assertEquals(-1, second.read(3, data, 0, 1))
                assertEquals(0, second.read(3, data, 0, 0))
                assertEquals(3, second.read(0, data, 0, data.size))
                assertEquals(10, data[0].toInt())
            } finally { fresh.close() }
        } finally {
            first.close()
            second.close()
            Files.deleteIfExists(target)
            Files.deleteIfExists(replacement)
            Files.delete(dir)
        }
    }

    @Test fun closeRejectsNewReadersButLetsInflightReadFinish() {
        val path = Files.createTempFile("local-race", ".mp4")
        Files.write(path, byteArrayOf(3, 4))
        val underlying = FileChannel.open(path, StandardOpenOption.READ)
        val entered = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val channel = object : FileChannel() {
            override fun read(dst: java.nio.ByteBuffer, position: Long): Int {
                entered.countDown()
                check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return underlying.read(dst, position)
            }
            override fun size(): Long = underlying.size()
            override fun implCloseChannel() { underlying.close(); closed.countDown() }
            override fun read(dst: java.nio.ByteBuffer): Int = underlying.read(dst)
            override fun read(dsts: Array<out java.nio.ByteBuffer>, offset: Int, length: Int): Long = underlying.read(dsts, offset, length)
            override fun write(src: java.nio.ByteBuffer): Int = throw UnsupportedOperationException()
            override fun write(src: java.nio.ByteBuffer, position: Long): Int = throw UnsupportedOperationException()
            override fun write(srcs: Array<out java.nio.ByteBuffer>, offset: Int, length: Int): Long = throw UnsupportedOperationException()
            override fun position(): Long = underlying.position()
            override fun position(newPosition: Long): FileChannel = throw UnsupportedOperationException()
            override fun truncate(size: Long): FileChannel = throw UnsupportedOperationException()
            override fun force(metaData: Boolean) = throw UnsupportedOperationException()
            override fun transferTo(position: Long, count: Long, target: java.nio.channels.WritableByteChannel): Long = throw UnsupportedOperationException()
            override fun transferFrom(src: java.nio.channels.ReadableByteChannel, position: Long, count: Long): Long = throw UnsupportedOperationException()
            override fun map(mode: MapMode, position: Long, size: Long): java.nio.MappedByteBuffer = throw UnsupportedOperationException()
            override fun lock(position: Long, size: Long, shared: Boolean): java.nio.channels.FileLock = throw UnsupportedOperationException()
            override fun tryLock(position: Long, size: Long, shared: Boolean): java.nio.channels.FileLock = throw UnsupportedOperationException()
        }
        val session = LocalMediaSession(channel)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val reader = executor.submit<Int> { session.read(1, ByteArray(1), 0, 1) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            session.close()
            assertThrows(IOException::class.java) { session.read(0, ByteArray(1), 0, 1) }
            assertEquals(1L, closed.count)
            proceed.countDown()
            assertEquals(1, reader.get(5, java.util.concurrent.TimeUnit.SECONDS).toInt())
            assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            proceed.countDown()
            executor.shutdownNow()
            session.close()
            channel.close()
            Files.delete(path)
        }
    }

    @Test fun sessionClosesTheOwnerExactlyOnce() {
        val path = Files.createTempFile("local-owner", ".mp4")
        Files.write(path, byteArrayOf(1))
        val channel = FileChannel.open(path, StandardOpenOption.READ)
        var closes = 0
        val session = LocalMediaSession(channel, java.io.Closeable { closes++; channel.close() })
        try {
            session.close()
            session.close()
            assertEquals(1, closes)
            assertThrows(IOException::class.java) { session.read(0, ByteArray(1), 0, 1) }
            assertThrows(IOException::class.java) { session.ensureOpen() }
        } finally { channel.close(); Files.delete(path) }
    }

    @Test fun closedSessionCannotReadAndInvalidRangesAreRejected() {
        val path = Files.createTempFile("local-media", ".mp4")
        Files.write(path, byteArrayOf(1, 2))
        val session = LocalMediaSession(FileChannel.open(path, StandardOpenOption.READ))
        try {
            assertThrows(IOException::class.java) { session.read(-1, ByteArray(1), 0, 1) }
            assertThrows(IOException::class.java) { session.read(0, ByteArray(1), 1, 1) }
            session.close()
            assertThrows(IOException::class.java) { session.read(0, ByteArray(1), 0, 1) }
        } finally { session.close(); Files.delete(path) }
    }
}
