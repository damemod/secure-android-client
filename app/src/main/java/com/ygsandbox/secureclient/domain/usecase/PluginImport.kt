package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

internal sealed interface PluginImportResult {
    data class Installed(val plugins: List<InstalledPlugin>) : PluginImportResult
    data object AlreadyInstalled : PluginImportResult
    data class Replacement(val candidate: InstalledPlugin) : PluginImportResult
}

/** A duplicate is never allowed to overwrite an approved manifest implicitly. */
internal object PluginImport {
    fun install(
        current: List<InstalledPlugin>, candidate: InstalledPlugin, save: (List<InstalledPlugin>) -> Unit,
    ): PluginImportResult {
        val existing = current.firstOrNull { it.manifest.id == candidate.manifest.id }
        if (existing != null) {
            return if (existing.checksum == candidate.checksum) PluginImportResult.AlreadyInstalled
            else PluginImportResult.Replacement(candidate)
        }
        val updated = current + candidate
        save(updated)
        return PluginImportResult.Installed(updated)
    }
}
