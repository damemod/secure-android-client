package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.usecase.DownloadAuthorization

/** An action initiated under one specific remote player overlay. */
internal class PlayerPlaybackAction(
    private val source: InstalledPlugin,
    private val originId: String,
    val authorization: DownloadAuthorization,
    private val stillOpen: () -> Boolean,
) {
    fun isCurrent(state: AppState, detail: Detail): Boolean =
        authorization.isCurrent && state.activePlugin === source && state.detail === detail &&
            state.detailOriginId == originId && stillOpen()

    /** Commit a small local UI effect while the original grant is current. */
    fun publishIfCurrent(state: () -> AppState, detail: Detail, publish: () -> Unit): Boolean {
        var published = false
        val accepted = authorization.publishIfCurrent {
            if (isCurrent(state(), detail)) {
                publish()
                published = true
            }
        }
        return accepted && published
    }
}
