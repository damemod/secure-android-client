package com.ygsandbox.secureclient.domain.model

/** The UI may only request a value from the current work, for a known field. */
enum class MetadataKind(val endpoint: String) { Tag("tag"), Author("author") }

data class MetadataLookup(val kind: MetadataKind, val value: String) {
    internal fun resolve(site: SiteSpec?, detail: Detail): String? {
        if (site == null || value.isBlank()) return null
        val present = when (kind) {
            MetadataKind.Tag -> value in detail.tags
            MetadataKind.Author -> value == detail.author
        }
        if (!present) return null
        return kind.endpoint.takeIf { site.canListWithQuery(it, value) }
            ?: "search".takeIf { site.canListWithQuery(it, value) && site.canListQueryPlaceholder(it) }
    }
}
