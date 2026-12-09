package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.DownloadRecord
import com.ygsandbox.secureclient.domain.model.Favorites
import com.ygsandbox.secureclient.domain.model.FavoriteResolution
import com.ygsandbox.secureclient.domain.model.MediaIdentity
import com.ygsandbox.secureclient.domain.usecase.DownloadQueue
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Publish disk results under their writer so windows share one snapshot per library. */
internal class LibrarySnapshots(private val downloadsWriter: Mutex) {
    private val favoritesWriter = Mutex()
    private val favoriteSlot = LibrarySlot<Favorites>()
    val favorites = favoriteSlot.snapshots
    private val downloadSlot = LibrarySlot<List<DownloadRecord>>()
    val downloads = downloadSlot.snapshots
    private val historyWriter = Mutex()
    private val historySlot = LibrarySlot<List<Card>>()
    val history = historySlot.snapshots

    suspend fun loadFavorites(refresh: Boolean = false, read: () -> Favorites) =
        favoritesWriter.withLock { favoriteSlot.read(refresh, read) }

    suspend fun toggleFavorite(
        card: Card, read: () -> Favorites, save: (Card, Boolean) -> Favorites,
    ): FavoriteWrite = favoritesWriter.withLock {
        if (favorites.value !is LibrarySnapshot.Ready) return@withLock refreshUncertain(read)
        val wanted = MediaIdentity.favoriteKey(card) !in favoriteSlot.requireReady().ids
        recordFavorite(reconcileFavoriteWrite({ save(card, wanted) }, read))
    }

    suspend fun resolve(
        key: String, action: FavoriteResolution, read: () -> Favorites,
        save: (String, FavoriteResolution) -> Favorites,
    ): FavoriteWrite? = favoritesWriter.withLock {
        if (favorites.value !is LibrarySnapshot.Ready) return@withLock refreshUncertain(read)
        val before = favoriteSlot.requireReady()
        if (action == FavoriteResolution.RemoveMissing) {
            if (key !in before.ids || before.cards.any { MediaIdentity.favoriteKey(it) == key }) return@withLock null
        } else if (key !in before.unresolved) return@withLock null
        recordFavorite(reconcileFavoriteWrite({ save(key, action) }, read))
    }

    suspend fun removeUnavailableFavorites(
        read: () -> Favorites, save: () -> Favorites,
    ): FavoriteWrite = favoritesWriter.withLock {
        if (favorites.value !is LibrarySnapshot.Ready) return@withLock refreshUncertain(read)
        recordFavorite(reconcileFavoriteWrite(save, read))
    }

    private fun recordFavorite(result: FavoriteWrite): FavoriteWrite {
        if (result.visible == null) favoriteSlot.unavailable() else favoriteSlot.publish(result.visible)
        return result
    }

    // An edit based on an uncertain snapshot may refresh it without replaying the edit.
    private fun refreshUncertain(read: () -> Favorites): FavoriteWrite =
        FavoriteWrite((favoriteSlot.read(refresh = true, access = read) as? LibrarySnapshot.Ready)?.visible, false)

    suspend fun loadDownloads(read: () -> List<DownloadRecord>, refresh: Boolean = false): LibrarySnapshot<List<DownloadRecord>> {
        // A second window can use the committed snapshot while a download is in progress.
        if (!refresh) (downloads.value as? LibrarySnapshot.Ready)?.let { return it }
        return downloadsWriter.withLock { downloadSlot.read(refresh, read) }
    }

    /** The native index may have changed if cleanup or sync fails. */
    fun editDownloadsWhileLocked(read: () -> List<DownloadRecord>, edit: () -> List<DownloadRecord>) =
        downloadSlot.edit(read, edit)

    suspend fun loadHistory(refresh: Boolean = false, read: () -> List<Card>) =
        historyWriter.withLock { historySlot.read(refresh, read) }

    suspend fun appendHistory(
        card: Card, read: () -> List<Card>, mayWrite: () -> Boolean = { true }, save: (List<Card>) -> Unit,
    ) {
        historyWriter.withLock {
            if (!mayWrite()) return@withLock
            historySlot.read(access = read)
            if (!mayWrite()) return@withLock
            val next = MediaIdentity.appendHistory(historySlot.requireReady(), card)
            historySlot.edit(read) { next.also(save) }
        }
    }

    companion object { val process = LibrarySnapshots(DownloadQueue.process.writer) }
}
