package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class MarkSnapshotsTest {
    @OptIn(ExperimentalSerializationApi::class)
    @Test fun readAndSetRequestsOmitFieldsNotAcceptedByNativeOperation() {
        val json = Json { encodeDefaults = true; explicitNulls = false }
        assertEquals("""{"operation":"read"}""",json.encodeToString(MarkChange("read")))
        assertEquals("""{"operation":"set","key":"u:x","value":"planned"}""",json.encodeToString(MarkChange("set","u:x","planned")))
    }
    @Test fun onlyInitialStatusReadNeedsLegacyPreferencesAndFailedEditReadsBackDurableValue() {
        val shelf = MarkSnapshots()
        val old = LocalMarks(emptyMap(),mapOf("v1:1:a:1" to "planned"))
        val chosen = LocalMarks(mapOf("s:1:a:1" to "planned"),emptyMap())
        var calls=0
        assertEquals(LibrarySnapshot.Ready(old), shelf.load({ change ->
            if (change.legacy == null) null else old
        }, {calls++; old.unresolved}))
        assertEquals(1,calls)
        assertEquals(LibrarySnapshot.Ready(old),shelf.load({ error("reread") }, { error("reread legacy") }))
        try {
            shelf.edit(MarkChange("use_source",key="v1:1:a:1")) { change ->
                if(change.operation == "read") chosen else error("sync failed after publication")
            }
            fail("uncertain mutation must not be acknowledged")
        } catch (_: IllegalStateException) {}
        assertEquals(LibrarySnapshot.Ready(chosen),shelf.snapshots.value)
        val rebound = MarkSnapshots()
        assertEquals(LibrarySnapshot.Ready(chosen),rebound.load({chosen}, { error("must not overwrite current data") }))
    }

    @Test fun nativeReadFailureNeverFallsBackToLegacyOrAllowsAnEdit() {
        val shelf = MarkSnapshots()
        val failed = shelf.load({ error("v2 unreadable") }, {
            fail("native failure is not a migration sentinel")
            emptyMap()
        })
        assertEquals(LibrarySnapshot.Unavailable<LocalMarks>(null), failed)
        try {
            shelf.edit(MarkChange("set", key = "u:x", value = "1")) {
                fail("must not edit an unavailable store")
                null
            }
            fail("an edit requires a trusted read")
        } catch (_: IllegalStateException) {}
        val empty = LocalMarks(emptyMap(), emptyMap())
        assertEquals(LibrarySnapshot.Ready(empty), shelf.load({ empty }, { error("reread legacy") }, refresh = true))
    }
}
