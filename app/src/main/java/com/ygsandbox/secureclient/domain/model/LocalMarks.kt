package com.ygsandbox.secureclient.domain.model

import kotlinx.serialization.Serializable

enum class MarkKind(val token: String) { Watched("watched"), Status("status") }

@Serializable
data class LocalMarks(val active: Map<String,String>, val unresolved: Map<String,String>)

@Serializable
data class MarkChange(
    val operation: String, val key: String? = null, val value: String? = null,
    val legacy: Map<String,String>? = null,
)
