package com.ygsandbox.secureclient.domain.usecase

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

sealed interface PluginImportResult {
    data class Installed(val plugins: List<InstalledPlugin>) : PluginImportResult
    data object AlreadyInstalled : PluginImportResult
    data class Replacement(val original: InstalledPlugin, val candidate: InstalledPlugin) : PluginImportResult {
        fun isCurrent(plugins: List<InstalledPlugin>): Boolean = plugins.any { it === original }

        fun confirmedPlugins(plugins: List<InstalledPlugin>): List<InstalledPlugin>? =
            if (isCurrent(plugins)) plugins.filterNot { it === original } + candidate else null
    }
}

/** A duplicate is never allowed to overwrite an approved manifest implicitly. */
internal object PluginImport {
    fun install(
        current: List<InstalledPlugin>, candidate: InstalledPlugin,
    ): PluginImportResult {
        val existing = current.firstOrNull { it.manifest.id == candidate.manifest.id }
        if (existing != null) {
            return if (existing.checksum == candidate.checksum) PluginImportResult.AlreadyInstalled
            else PluginImportResult.Replacement(existing, candidate)
        }
        val updated = current + candidate
        return PluginImportResult.Installed(updated)
    }
}
