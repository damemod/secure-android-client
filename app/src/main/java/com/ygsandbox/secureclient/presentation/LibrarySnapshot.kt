package com.ygsandbox.secureclient.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface LibrarySnapshot<out T> {
    val visible: T?

    data object Pending : LibrarySnapshot<Nothing> {
        override val visible: Nothing? = null
    }

    data class Ready<T>(override val visible: T) : LibrarySnapshot<T>

    /** Last known rows may be shown, but do not authorize writes. */
    data class Unavailable<T>(override val visible: T?) : LibrarySnapshot<T>
}

/** The owning store calls these operations while holding its existing writer. */
internal class LibrarySlot<T : Any> {
    private val current = MutableStateFlow<LibrarySnapshot<T>>(LibrarySnapshot.Pending)
    val snapshots = current.asStateFlow()

    fun read(refresh: Boolean = false, access: () -> T): LibrarySnapshot<T> {
        val before = current.value
        if (!refresh && before is LibrarySnapshot.Ready) return before
        return try {
            publish(access())
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            unavailable()
        }
    }

    fun publish(value: T) = LibrarySnapshot.Ready(value).also { current.value = it }

    fun unavailable() = LibrarySnapshot.Unavailable(current.value.visible).also { current.value = it }

    fun requireReady(): T = (current.value as? LibrarySnapshot.Ready)?.visible
        ?: error("Local library data unavailable")

    /** A failed write may have reached disk. Read back under the same writer. */
    fun edit(read: () -> T, save: () -> T): T {
        requireReady()
        return try {
            save().also(::publish)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            unavailable()
            read(refresh = true, access = read)
            throw failure
        }
    }
}
