package com.ygsandbox.secureclient.domain.usecase

import kotlinx.serialization.Serializable

@Serializable data class RecoverySnapshot(val kind: String, val digest: String)
@Serializable data class RecoveryRow(val label: String, val status: String)
@Serializable data class RecoveryPreview(val snapshot: RecoverySnapshot, val rows: List<RecoveryRow>)
@Serializable data class AuthorEdit(val row: Int, val selector: String)
@Serializable data class RecoverySelection(val snapshot: RecoverySnapshot, val indices: List<Int>, val removeInvalidBadges: List<Int> = emptyList(), val authorEdits: List<AuthorEdit> = emptyList(), val removeInvalidPosters: List<Int> = emptyList())

interface RegistryRecovery {
    fun preview(): RecoveryPreview
    fun restore(selection: RecoverySelection)
}
