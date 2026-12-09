package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Settings
import com.ygsandbox.secureclient.domain.usecase.SettingsStore
import kotlinx.coroutines.CancellationException

/** An optional grant can suspend. Recheck ownership under the settings lock
 * where the caller checks the current transport and source grant and commits. */
internal suspend fun <Media> settleDocument(
    settingsStore: SettingsStore,
    ownsRequest: () -> Boolean,
    prepareMedia: suspend () -> Media,
    syncSettings: (Settings) -> Unit = {},
    publish: (Settings?, Media) -> Unit,
) {
    if (!ownsRequest()) return
    val media = prepareMedia()
    settingsStore.publishDocument { settings ->
        if (ownsRequest()) {
            settings?.let(syncSettings)
            publish(settings, media)
        }
    }
}

/** A failed optional media grant must not abort a valid document settlement. */
internal suspend fun <Media> optionalMediaGrant(prepare: suspend () -> Media?): Media? =
    try {
        prepare()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
