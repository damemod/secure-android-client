# Page composition: current capabilities and future contracts

This document separates data found in site responses, content regions rendered
by the host, and source actions that can be triggered. Actual support is defined
by the [plugin specification](PLUGIN_SPEC.md).

| Scenario | Current support | Boundary in this project |
| --- | --- | --- |
| Organizing one video list by category | Supported | `site.categories` reads one or more in-site category IDs from each card and the host filters by those IDs. One video may appear in several categories. `home_groups` may add category names and notices; it does not create multiple video lists and does not automatically visit different pages by category. |
| Embedding site recommendations in the current player | Supported | `site.recommendations` parses ordered, addressable items from the same detail response. A click resolves the target through the same site's detail template, then switches the player only after media authorization. The legacy title-only `relatedCard` has no playback-address identity. |
| Tag and author results in the same window as playback | Supported for fixed scenarios | The host may show results in a next-level content region during portrait playback; dedicated tag/author entries and ordinary search use the same list contract. This is a defined region and action; a manifest cannot arbitrarily choose an embed position on any page. |
| Fetching several pages from one site and composing columns on one screen | Portrait sample awaits device acceptance | A source may declare an optional same-site `related` endpoint. It loads only after the user opens independent recommendations from the player; viewing details does not switch playback, and explicit playback requires host media authorization. Column details are kept in memory only. There is no general declaration for composing arbitrary pages. |
| Embedding another site's recommendations in the current player | Not provided | The host already keeps local per-source details and can switch sources. Recommendation IDs currently resolve only within the installed manifest of the current site; they have no cross-source identity and cannot accept arbitrary target addresses from a web page. |

## Suggested next phase

1. Add host-approved same-site columns such as "site collection" or "related
   works". Each column declares a fixed result type, request trigger, item cap,
   and empty state. Start with a read-only single page, limit concurrency and
   budget, and never allow a page to recursively load other regions.
2. Declare target actions as "view detail", "play this item", and "open results
   page", resolved by the host from verified item identity. Detail, list, and
   media each keep their existing authorization rules.
3. If cross-site columns are needed later, define them as a second source that
   the user explicitly binds. Items carry the source installation identity and
   in-site ID; fetching, caching, images, and playback all use that source's
   authorization. Pausing or replacing the second source stops its column from
   loading. The primary source may not choose or authorize another source for
   the user.

Prioritize same-site multi-column composition: it covers several real page
combination scenarios and provides evidence on whether cross-source capability
is needed at all.
