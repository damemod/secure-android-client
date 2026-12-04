package com.ygsandbox.secureclient.presentation

import androidx.annotation.StringRes
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.DownloadRecord

/**
 * Pure view-side transform for the offline library. Search and sort are local
 * operations over already-saved records: no network, no filesystem and no
 * capability checks. Records hold no secrets beyond the app-private file names
 * already shown in the list.
 */
object DownloadPresentation {
    const val SORT_RECENT = "recent"
    const val SORT_TITLE = "title"
    const val SORT_QUALITY = "quality"

    data class Option(val id: String, @StringRes val label: Int)

    val sortOptions = listOf(
        Option(SORT_RECENT, R.string.offline_sort_recent),
        Option(SORT_TITLE, R.string.offline_sort_title),
        Option(SORT_QUALITY, R.string.offline_sort_quality),
    )

    fun transform(records: List<DownloadRecord>, query: String, sort: String): List<DownloadRecord> {
        val needle = query.trim()
        val filtered = if (needle.isEmpty()) {
            records
        } else {
            records.filter { it.title.contains(needle, ignoreCase = true) }
        }
        return when (sort) {
            SORT_TITLE -> filtered.sortedBy { it.title.lowercase() }
            SORT_QUALITY -> filtered.sortedByDescending { it.quality }
            else -> filtered.sortedByDescending { it.createdAt }
        }
    }
}
