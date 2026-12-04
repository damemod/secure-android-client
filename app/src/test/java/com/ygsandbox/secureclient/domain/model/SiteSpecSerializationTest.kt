package com.ygsandbox.secureclient.domain.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class SiteSpecSerializationTest {
    private val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase; encodeDefaults = true }

    @Test
    fun documentFormatSurvivesTheNativeManifestRoundTrip() {
        val site = json.decodeFromString<SiteSpec>("""{"document_format":"json","domains":["example.invalid"]}""")
        assertEquals("json", site.documentFormat)
        assertTrue(json.encodeToString(site).contains("\"document_format\":\"json\""))
        assertEquals("html", json.decodeFromString<SiteSpec>("{}").documentFormat)
    }
}
