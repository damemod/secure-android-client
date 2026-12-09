package com.ygsandbox.secureclient.domain.model

import java.net.URLEncoder

private const val PAGE = "{page}"
private const val QUERY = "{query}"

internal fun SiteSpec.canListWithQuery(endpoint: String, query: String): Boolean {
    val template = endpoints[endpoint] ?: return false
    if (endpoint == "related") return isRelatedWorkIdentity(query)
    val boundary = template.indexOf('?').let { if (it < 0) template.length else it }
    // The URL rule rejects only dot segments in a path placeholder. Query values
    // are form-encoded, so '.' and '..' remain valid there.
    return !template.substring(0, boundary).contains(QUERY) || query != "." && query != ".."
}

internal fun SiteSpec.canListQueryPlaceholder(endpoint: String): Boolean =
    endpoints[endpoint]?.contains(QUERY) == true

internal fun SiteSpec.supportsListingPagination(endpoint: String): Boolean =
    endpoints[endpoint]?.contains(PAGE) == true

/** Expand the same validated endpoint the UI used to determine pagination. */
internal fun isRelatedWorkIdentity(id: String): Boolean =
    id.length in 1..128 && id.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
    }

internal fun relatedCards(cards: List<Card>, originId: String): List<Card> =
    cards.filter { isRelatedWorkIdentity(it.id) && it.id != originId }

internal fun SiteSpec.listingUrl(endpoint: String, domain: String, query: String, page: Int): String {
    val template = requireNotNull(endpoints[endpoint]) { "listing endpoint unavailable" }
    require(page > 0 && (page == 1 || supportsListingPagination(endpoint))) { "listing page unavailable" }
    if (endpoint == "related") {
        // Match the native ContentReference identity contract before expansion.
        require(page == 1 && isRelatedWorkIdentity(query)) { "invalid related work identity" }
        return template.replace("{domain}", domain).replace("{id}", query)
    }
    // Form encoding is correct in query values, but a path's literal plus is
    // not a space. Encode each placeholder according to its URL component.
    val expanded = template.replace("{domain}", domain)
    val boundary = expanded.indexOf('?').let { if (it < 0) expanded.length else it }
    val path = expanded.substring(0, boundary)
    require(canListWithQuery(endpoint, query)) { "invalid path query" }
    val form = URLEncoder.encode(query, "UTF-8")
    return (path.replace(QUERY, form.replace("+", "%20")) +
        expanded.substring(boundary).replace(QUERY, form))
        .replace(PAGE, page.toString())
        .replace("{id}", "")
}
