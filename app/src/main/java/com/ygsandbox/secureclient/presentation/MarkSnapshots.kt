package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.LocalMarks
import com.ygsandbox.secureclient.domain.model.MarkChange
import com.ygsandbox.secureclient.domain.model.MarkKind

/** Disk edits, readback after an uncertain sync, and publication use one lock per library. */
internal class MarkSnapshots {
    private val slot = LibrarySlot<LocalMarks>()
    val snapshots = slot.snapshots

    @Synchronized fun load(
        read: (MarkChange) -> LocalMarks?,
        legacy: () -> Map<String, String>,
        refresh: Boolean = false,
    ) = slot.read(refresh) {
        // Only the native migration sentinel permits accessing the legacy preferences.
        read(MarkChange("read")) ?: requireNotNull(read(MarkChange("read", legacy = legacy())))
    }

    @Synchronized fun edit(change: MarkChange, access: (MarkChange) -> LocalMarks?) {
        slot.edit({ requireNotNull(access(MarkChange("read"))) }) { requireNotNull(access(change)) }
    }

    companion object {
        private val stores = MarkKind.entries.associateWith { MarkSnapshots() }
        fun forKind(kind: MarkKind) = stores.getValue(kind)
    }
}
