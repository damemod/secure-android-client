package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.usecase.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class IndependentDocumentRequestsTest {
    @Test
    fun detailAndMetadataHaveIndependentJobsAndPublication() = runBlocking {
        val settings = SettingsStore({ Settings() }, {})
        val detail = WindowRequest()
        val metadata = WindowRequest()
        val detailToken = detail.invalidate()
        val metadataToken = metadata.invalidate()
        val detailJob = Job()
        val metadataJob = Job()
        detail.track(detailToken, detailJob)
        metadata.track(metadataToken, metadataJob)

        // Closing the metadata window must leave an unrelated detail job running.
        metadata.invalidate()
        assertTrue(metadataJob.isCancelled)
        assertFalse(detailJob.isCancelled)
        val visible = mutableListOf<String>()
        settleDocument(settings, { metadata.isCurrent(metadataToken) }, { Unit }) { _, _ ->
            visible += "closed metadata"
        }
        settleDocument(settings, { detail.isCurrent(detailToken) }, { Unit }) { _, _ ->
            visible += "detail"
        }
        assertEquals(listOf("detail"), visible)
    }

    @Test
    fun independentWindowsDoNotAcceptAnotherWindowOrAnOldResponse() = runBlocking {
        val settings = SettingsStore({ Settings() }, {})
        val firstWindow = WindowRequest()
        val secondWindow = WindowRequest()
        val firstToken = firstWindow.invalidate()
        val secondToken = secondWindow.invalidate()
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val visible = mutableListOf<String>()

        val first = async {
            settleDocument(settings, { firstWindow.isCurrent(firstToken) }, {
                held.complete(Unit)
                release.await()
            }) { _, _ -> visible += "stale first window" }
        }
        withTimeout(5_000) { held.await() }
        firstWindow.invalidate()
        val reopened = WindowRequest()
        val reopenedToken = reopened.invalidate()
        settleDocument(settings, { secondWindow.isCurrent(secondToken) }, { Unit }) { _, _ ->
            visible += "second window"
        }
        settleDocument(settings, { reopened.isCurrent(reopenedToken) }, { Unit }) { _, _ ->
            visible += "reopened window"
        }
        release.complete(Unit)
        withTimeout(5_000) { first.await() }
        assertEquals(listOf("second window", "reopened window"), visible)
    }
}
