package com.ygsandbox.secureclient.data

import org.junit.Assert.*
import org.junit.Test

class DocumentWritesTest {
    @Test fun lateCompletionCannotUndoRefreshOrPurge() {
        val writes = DocumentWrites()
        val old = writes.begin("a")
        val other = writes.begin("b")
        val refresh = writes.begin("a")
        writes.finish(old)
        assertFalse(writes.current(old))
        assertTrue(writes.current(refresh))
        assertTrue(writes.current(other))
        writes.clear()
        assertFalse(writes.current(refresh))
        assertFalse(writes.current(other))
    }

    @Test fun ageUsesFetchTimeAndRejectsBackwardsClock() {
        assertTrue(DocumentWrites.fresh(1000, 1999, 1))
        assertFalse(DocumentWrites.fresh(1000, 2000, 1))
        assertTrue(DocumentWrites.fresh(1000, 999, null))
        assertFalse(DocumentWrites.fresh(1000, 999, 1))
        assertFalse(DocumentWrites.fresh(1000, 1000, 0))
        assertTrue(DocumentWrites.fresh(1000, 10000000, null))
    }
}
