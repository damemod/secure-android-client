package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DetailField
import com.ygsandbox.secureclient.domain.model.DetailLayoutNode
import com.ygsandbox.secureclient.domain.model.DetailMetadataSlotPatch

/** Null selects the built-in page. Invalid or entirely unavailable fields fall back. */
internal fun detailPresentationFields(fields: List<DetailField>?, detail: Detail): List<DetailField>? {
    if (fields.isNullOrEmpty() || fields.size > 3 || fields.distinct().size != fields.size) return null
    return fields.filter { detail.hasMetadata(it) }.ifEmpty { null }
}

private fun Detail.hasMetadata(field: DetailField): Boolean = when (field) {
    DetailField.Description -> description.isNotBlank()
    DetailField.Author -> author.isNotBlank()
    DetailField.Tags -> tags.isNotEmpty()
}

/** Absent/invalid plans select host defaults; a conditional plan can explicitly render nothing. */
internal data class DetailLayoutProjection(val root: DetailLayoutNode?)

internal fun detailSlotProjection(
    patch: DetailMetadataSlotPatch?,
    legacy: DetailLayoutNode?,
    detail: Detail,
): DetailLayoutProjection? = when (patch) {
    null -> detailLayoutProjection(legacy, detail)
    DetailMetadataSlotPatch.Remove -> DetailLayoutProjection(null)
    is DetailMetadataSlotPatch.Replace -> detailLayoutProjection(patch.layout, detail, allowEmpty = true)
}

internal fun detailLayoutProjection(
    root: DetailLayoutNode?,
    detail: Detail,
    allowEmpty: Boolean = false,
): DetailLayoutProjection? {
    if (root == null) return null
    val pending = ArrayDeque<Pair<DetailLayoutNode, Int>>()
    pending.add(root to 1)
    var count = 0
    var hasCondition = false
    while (pending.isNotEmpty()) {
        val (node, depth) = pending.removeLast()
        if (++count > 64 || depth > 8) return null
        val children = when (node) {
            is DetailLayoutNode.Column -> node.children
            is DetailLayoutNode.Row -> node.children
            is DetailLayoutNode.WhenPresent -> {
                hasCondition = true
                pending.add(node.child to depth + 1)
                continue
            }
            is DetailLayoutNode.Field -> continue
        }
        if (children.isEmpty() || children.size > 8) return null
        children.forEach { pending.add(it to depth + 1) }
    }
    fun project(node: DetailLayoutNode): DetailLayoutNode? = when (node) {
        is DetailLayoutNode.Field -> node.takeIf { detail.hasMetadata(node.field) }
        is DetailLayoutNode.WhenPresent -> if (detail.hasMetadata(node.field)) project(node.child) else null
        is DetailLayoutNode.Column -> node.children.mapNotNull(::project).takeIf { it.isNotEmpty() }?.let { node.copy(children = it) }
        is DetailLayoutNode.Row -> node.children.mapNotNull(::project).takeIf { it.isNotEmpty() }?.let { node.copy(children = it) }
    }
    val visible = project(root)
    return if (visible != null || hasCondition || allowEmpty) DetailLayoutProjection(visible) else null
}
