package com.ygsandbox.secureclient.domain.model

import org.junit.Assert.*
import org.junit.Test

class DownloadIdentityTest {
    @Test fun distinctSourcesItemsAndUrlsCannotShareTheSameDerivedName() {
        val url = "https://media.example.invalid/file?token=secret"
        val key = DownloadIdentity.key("source-a", "id", url)
        assertEquals(key, DownloadIdentity.key("source-a", "id", url))
        assertNotEquals(key, DownloadIdentity.key("source-b", "id", url))
        assertNotEquals(key, DownloadIdentity.key("source-a", "another", url))
        assertNotEquals(key, DownloadIdentity.key("source-a", "id", "$url&quality=2"))
        assertTrue(key.matches(Regex("dl_[0-9a-f]{48}")))
        assertFalse(key.contains("secret"))
        assertNotEquals(DownloadIdentity.key("ab", "c", url), DownloadIdentity.key("a", "bc", url))
    }
}
