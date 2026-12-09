package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.usecase.ReferenceKind
import org.junit.Assert.*
import org.junit.Test

class SavedQueueSnapshotsTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val rows = listOf(QueueRef("episode", "Episode", ReferenceKind.Episode))

    @Test fun anotherSourceCannotForgetTheCurrentSnapshot() {
        val writes = mutableListOf<String?>()
        val store = SavedQueueSnapshots(null, writes::add)
        store.save(a, rows)
        val first = requireNotNull(store.current.value)
        assertFalse(first.belongsTo(b))
        assertNull(store.restore(b, rows))
        assertFalse(store.forget(b, first))
        assertEquals(1, writes.size)
        assertEquals(rows, store.restore(a, rows)?.entries)
        assertTrue(store.forget(a, first))
        assertEquals(null, writes.last())
    }

    @Test fun staleButtonsDoNotClearNewSavesEvenWhenThePayloadRepeats() {
        val saved = SavedQueue.encode(a, rows)
        var onDisk: String? = saved
        val store = SavedQueueSnapshots(onDisk) { onDisk = it }
        val oldWindow = requireNotNull(store.current.value)
        store.save(b, rows)
        assertFalse(store.forget(a, oldWindow))
        store.save(a, rows)
        assertEquals(saved, onDisk)
        assertFalse(store.forget(a, oldWindow))
        val reopened = SavedQueueSnapshots(onDisk) { onDisk = it }
        assertEquals(rows, reopened.restore(a, rows)?.entries)
        assertTrue(reopened.forget(a, requireNotNull(reopened.current.value)))
        assertNull(onDisk)
    }
}
