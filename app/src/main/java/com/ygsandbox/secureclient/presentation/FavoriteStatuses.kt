package com.ygsandbox.secureclient.presentation

import androidx.annotation.StringRes
import com.ygsandbox.secureclient.R

/** Opaque local collection-status ids and their display labels. No network. */
object FavoriteStatuses {
    const val WATCHING = "watching"
    const val PLANNED = "planned"
    const val FINISHED = "finished"
    const val SHELVED = "shelved"

    data class Option(val id: String, @StringRes val label: Int)

    /** ids are the empty "all" marker plus the four statuses. */
    val options = listOf(
        Option("", R.string.status_all),
        Option(WATCHING, R.string.status_watching),
        Option(PLANNED, R.string.status_planned),
        Option(FINISHED, R.string.status_finished),
        Option(SHELVED, R.string.status_shelved),
    )

}
