package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PluginManifest
import com.ygsandbox.secureclient.domain.model.SiteSpec
import com.ygsandbox.secureclient.domain.usecase.DocumentAdmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRefreshIntentTest {
    private val source = InstalledPlugin(
        PluginManifest(id = "source", site = SiteSpec(endpoints = mapOf("home" to "https://example.invalid/{page}"))),
        checksum = "original", enabled = true, domainConfirmed = true, installationId = "installation",
    )
    private val home = AppState(activePluginId = "source", plugins = listOf(source), homePage = 2)
    private val window = Any()
    private val intent = requireNotNull(HomeRefreshIntent.capture(window, home, 0))

    @Test fun selectingVisibleHomeDoesNotInvalidateItsReadButClosingDetailDoes() {
        assertTrue(isPlainHomeReselection(home, Tab.Home))
        assertFalse(isPlainHomeReselection(home, Tab.Search))
        assertFalse(isPlainHomeReselection(home.copy(detailLoading = true), Tab.Home))
        assertFalse(isPlainHomeReselection(home.copy(detail = Detail(title = "Open")), Tab.Home))
        assertTrue(intent.matches(window, AppStateTransitions.destinationChanged(home, Tab.Home), 0))
    }

    @Test fun displayedTargetIsSpecificToPageInstallationChecksumWindowAndSession() {
        assertTrue(intent.matches(window, home, 0))
        assertFalse(intent.matches(Any(), home, 0))
        assertFalse(intent.matches(window, home.copy(homePage = 3), 0))
        assertFalse(intent.matches(window, home.copy(plugins = listOf(source.copy(installationId = "replacement"))), 0))
        assertFalse(intent.matches(window, home.copy(plugins = listOf(source.copy(checksum = "new-parser"))), 0))
        assertFalse(intent.matches(window, home.copy(sessionEpoch = 1), 0))
        assertFalse(intent.matches(window, home.copy(tab = Tab.Search), 0))
    }

    @Test fun returningToTheSameHomePageDoesNotRestoreAnOldIntent() {
        val covered = AppStateTransitions.detailOpened(home, Detail(id = "opened"), "opened")
        assertFalse(intent.matches(window, covered, 1))
        val visibleAgain = AppStateTransitions.detailClosed(covered)
        assertFalse(intent.matches(window, visibleAgain, 2))
        val newIntent = requireNotNull(HomeRefreshIntent.capture(window, visibleAgain, 2))
        assertTrue(newIntent.matches(window, visibleAgain, 2))
    }

    @Test fun openingDetailDuringRegistryReadPublishesRecoveryWithoutStartingRefresh() = runBlocking {
        var current = home
        val reading = CompletableDeferred<Unit>()
        val releaseRegistry = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val gesture = launch {
            recoverBeforeHomeRefresh(
                isCurrent = { intent.matches(window, current, 0) },
                readRegistry = { reading.complete(Unit); releaseRegistry.await(); "snapshot" },
                publishRegistry = { recovered, stillCurrent -> events += "$recovered:$stillCurrent" },
                startRefresh = { events += "refresh" },
            )
        }
        reading.await()
        current = home.copy(detail = Detail(id = "opened"))
        releaseRegistry.complete(Unit)
        gesture.join()
        assertEquals(listOf("snapshot:false"), events)
    }

    @Test fun recoveredReplacementCannotInheritTheGesture() = runBlocking {
        var current = home
        var starts = 0
        recoverBeforeHomeRefresh(
            isCurrent = { intent.matches(window, current, 0) },
            readRegistry = { source.copy(installationId = "recovered") },
            publishRegistry = { recovered, stillCurrent ->
                assertTrue(stillCurrent)
                current = home.copy(plugins = listOf(recovered))
            },
            startRefresh = { starts++ },
        )
        assertEquals(0, starts)
    }

    @Test fun homeCoverageWhileWaitingForDocumentAdmissionPreventsDispatch() = runBlocking {
        val admission = DocumentAdmission(globalParallelism = 1, sourceParallelism = 1)
        val roundTrip = CompletableDeferred<Unit>()
        val holding = CompletableDeferred<Unit>()
        val occupiesSlot = launch {
            admission.run(source) { holding.complete(Unit); roundTrip.await() }
        }
        holding.await()
        var current = home
        var dispatched = false
        val refreshQueued = CompletableDeferred<Unit>()
        val refresh = launch {
            assertTrue(intent.matches(window, current, 0))
            refreshQueued.complete(Unit)
            admission.run(source) { if (intent.matches(window, current, 0)) dispatched = true }
        }
        refreshQueued.await()
        current = home.copy(detail = Detail(id = "opened while queued"))
        roundTrip.complete(Unit)
        occupiesSlot.join()
        refresh.join()
        assertFalse(dispatched)
    }
}
