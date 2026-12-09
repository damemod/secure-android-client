package com.ygsandbox.secureclient.core

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class HtmlWorkLimitNativeWireTest {
    @Test fun overBudgetHtmlReturnsAStableErrorWithoutDocumentText() {
        val fixture = System.getenv("HTML_LIMIT_MANIFEST")
        assumeTrue(!fixture.isNullOrBlank())
        val manifest = File(requireNotNull(fixture)).readText()
        val marker = "privileged-url-like-marker"
        val document = "<div>".repeat(20_001) + marker
        val load = listOf<() -> Any>(
            { NativeBridge.parseHomeDecoded(document, manifest) },
            { NativeBridge.parseDetailDecoded(document, manifest) },
        )
        for (operation in load) {
            val error = runCatching(operation).exceptionOrNull() as NativeBridge.CoreException
            assertEquals("html_work_limit", error.code)
            assertFalse(error.message.orEmpty().contains(marker))
        }
    }
}
