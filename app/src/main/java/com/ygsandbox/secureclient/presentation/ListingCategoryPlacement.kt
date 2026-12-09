package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.HomeCategoryPlacement

internal enum class ListingCategoryPlacement { Filters, Top, Rail }

internal fun listingCategoryPlacement(
    tab: Tab,
    requested: HomeCategoryPlacement?,
    showCategories: Boolean,
    count: Int,
    widthDp: Float,
    fontScale: Float,
): ListingCategoryPlacement {
    if (!showCategories || count == 0) return ListingCategoryPlacement.Filters
    val wide = widthDp >= 600f && count >= 2
    // The Search and undeclared Home layouts keep their existing adaptive behavior.
    if (tab != Tab.Home || requested == null) {
        return if (wide) ListingCategoryPlacement.Rail else ListingCategoryPlacement.Filters
    }
    return when (requested) {
        HomeCategoryPlacement.Top -> ListingCategoryPlacement.Top
        HomeCategoryPlacement.Rail ->
            if (wide && fontScale <= 1.3f) ListingCategoryPlacement.Rail else ListingCategoryPlacement.Top
    }
}
