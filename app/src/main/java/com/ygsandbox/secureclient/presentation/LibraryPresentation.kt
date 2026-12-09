package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.Favorites
import com.ygsandbox.secureclient.domain.model.LocalMarks
import com.ygsandbox.secureclient.domain.model.MarkKind
import com.ygsandbox.secureclient.domain.model.MediaIdentity

private fun AppState.availability(store: LibraryStore, snapshot: LibrarySnapshot<*>) =
    if (snapshot is LibrarySnapshot.Unavailable) unavailableLibraries + store else unavailableLibraries - store

internal fun AppState.withFavorites(snapshot: LibrarySnapshot<Favorites>): AppState {
    val visible = snapshot.visible
    val ids = visible?.ids.orEmpty()
    return copy(
        unavailableLibraries = availability(LibraryStore.Favorites, snapshot),
        favoriteIds = ids,
        favorites = visible?.cards.orEmpty().filter { MediaIdentity.favoriteKey(it) in ids },
        unresolvedFavorites = visible?.unresolved?.keys.orEmpty(),
    )
}

internal fun AppState.withMarks(kind: MarkKind, snapshot: LibrarySnapshot<LocalMarks>): AppState {
    val visible = snapshot.visible
    return when (kind) {
        MarkKind.Watched -> copy(
            unavailableLibraries = availability(LibraryStore.Watched, snapshot),
            watchedIds = visible?.active?.keys.orEmpty(),
            unresolvedWatched = visible?.unresolved.orEmpty(),
        )
        MarkKind.Status -> copy(
            unavailableLibraries = availability(LibraryStore.Status, snapshot),
            favoriteStatuses = visible?.active.orEmpty(),
            unresolvedStatuses = visible?.unresolved.orEmpty(),
        )
    }
}

internal fun AppState.withHistory(snapshot: LibrarySnapshot<List<Card>>) =
    copy(unavailableLibraries = availability(LibraryStore.History, snapshot), history = snapshot.visible.orEmpty())

internal fun AppState.withDownloads(snapshot: LibrarySnapshot<List<DownloadRecord>>) =
    copy(unavailableLibraries = availability(LibraryStore.Downloads, snapshot), downloads = snapshot.visible.orEmpty())
