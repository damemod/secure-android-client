package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin

/** The displayed Home page, bound to its window and exact source installation. */
internal class HomeRefreshIntent private constructor(
    private val window: Any,
    val source: InstalledPlugin,
    val page: Int,
    private val sessionEpoch: Long,
    private val navigationGeneration: Int,
) {
    fun matches(window: Any, state: AppState, navigationGeneration: Int): Boolean =
        this.window === window && this.navigationGeneration == navigationGeneration && state.tab == Tab.Home && state.detail == null &&
            state.activePlugin === source && state.homePage == page && state.sessionEpoch == sessionEpoch

    companion object {
        fun capture(window: Any, displayed: AppState, navigationGeneration: Int): HomeRefreshIntent? {
            if (displayed.tab != Tab.Home || displayed.detail != null) return null
            val source = displayed.activePlugin?.takeIf { it.canOpenAsSource() } ?: return null
            if (source.manifest.site?.endpoints?.containsKey("home") != true) return null
            return HomeRefreshIntent(window, source, displayed.homePage, displayed.sessionEpoch, navigationGeneration)
        }
    }
}

/** Reselecting an already visible Home resets filters without cancelling its own read. */
internal fun isPlainHomeReselection(state: AppState, target: Tab): Boolean =
    target == Tab.Home && state.tab == Tab.Home && state.detail == null &&
        !state.detailLoading && state.detailFailure == null && !state.episodeLoading &&
        state.pendingPlayer == null

/** Recovery must still publish when a pending gesture loses its visible target. */
internal suspend fun <T> recoverBeforeHomeRefresh(
    isCurrent: () -> Boolean,
    readRegistry: suspend () -> T,
    publishRegistry: (T, Boolean) -> Unit,
    startRefresh: () -> Unit,
) {
    if (!isCurrent()) return
    val recovered = readRegistry()
    val stillCurrent = isCurrent()
    publishRegistry(recovered, stillCurrent)
    if (stillCurrent && isCurrent()) startRefresh()
}
