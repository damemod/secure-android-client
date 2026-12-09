package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Favorites
import kotlinx.coroutines.CancellationException

internal data class FavoriteWrite(val visible: Favorites?, val confirmed: Boolean)

// A directory sync error can follow publication. Read back once, never replay the toggle.
internal fun reconcileFavoriteWrite(save: () -> Favorites, read: () -> Favorites): FavoriteWrite =
    try {
        FavoriteWrite(save(), true)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        val observed = try { read() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        FavoriteWrite(observed, false)
    }
