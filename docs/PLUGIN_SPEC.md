



# Plugin specification

All four plugin kinds are declarative JSON and reject unknown structural fields. Schema `"1"` defines network-capable site providers and host-defined local features. Schema `"2"` defines presentation and theme packages for the content area. No package executes scripts.





### Visual packages and local page attachments





A presentation package may optionally declare `detail_layout`: a native metadata tree of `row`, `column`, `field`, and `when_present` nodes. Its field vocabulary is `description`, `author`, and `tags`. Rows and columns require 1–8 children; a condition has exactly one `child`. The importer counts every node, including branches that will be hidden: maximum 64 nodes, depth 8. Unknown fields and node types are rejected. `detail_layout` and `detail_fields` are alternatives. Structural JSON Schema cannot enforce the full tree budget.





Use `{"type":"when_present","field":"author","child":{"type":"field","field":"description"}}` to show the description only when the current detail has a nonblank author. See `examples/plugins/detail-layout-conditional.json`. A condition reads only current metadata. The host prunes a false branch before it allocates display space or installs click handlers. A valid conditional layout can leave the metadata area empty; the built-in metadata must not bring hidden fields back. Invalid layouts and an all-empty layout without conditions select the previous fallback. Narrow rows stack vertically. Visible author and tag actions use existing host callbacks; the layout cannot request documents, alter authorization, or control the player.

The bound presentation package may instead target the one public optional slot, `detail_metadata_slot_v1`. Use `{"type":"remove"}` to hide the metadata area, or `{"type":"replace","layout":{...}}` to place a bounded metadata tree there. A replacement that projects to no visible data leaves the area empty. This declaration cannot coexist with `detail_fields` or `detail_layout`. Other slot names, additional keys, and unsupported operations are rejected. The existing presentation binding still selects the pack; no package stacking or implicit binding is introduced. The title, playback, recommendations, and system navigation are outside this slot.







A presentation pack describes listing layout and the metadata action. For example:

```json
{"schema":"2","id":"example.compact","name":"Compact list","version":"1.0.0","kind":"presentation","permissions":[],"presentation":{"layout":"list","metadata":"sheet"}}
```









Layouts: `grid`, `list`, `table`; metadata: `sheet`, `dialog`, `menu`. A theme pack instead uses `"kind":"theme","theme":{"palette":"forest"}`; palettes are indigo, ocean, forest, rose, amber and slate. A visual pack has exactly one descriptor and no permissions. The plugin manager previews synthetic content. Outside temporary sessions, the host configuration screen saves the user’s selection globally or for a confirmed source. A source override takes precedence; removing it restores inheritance. A source can explicitly select the host default to suppress an inherited pack. Pausing a visual pack suspends its bindings without deleting them. Selections refer to the installed pack and, where applicable, the source installation and checksum. At most one pack per visual kind is selected. Host navigation, permissions, security notices and eye comfort settings retain their normal controls. This selection grants no request or file capability.









A schema 1 feature may attach `sort`, `filter`, `duration_range` or `category_map` to `"mount":"home"`, `"search"` or `"listing"` (both). A mounted feature requests no permissions and needs an explicit global or source binding. A category map accepts exactly two literal labels, e.g. `{"from":"SF","to":"Science fiction"}`. It changes the label the user sees; it cannot relabel identity or evade blocking against original metadata. Bindings are user settings shared across windows. A pack replacement cannot inherit the replaced installation’s binding; a source replacement cannot inherit its predecessor’s source override. Global preferences can apply to separately approved sources. Temporary sessions ignore persistent bindings and cannot edit them. More than one mounted feature may apply in installation order. The host form exposes only recognized presentation or feature choices; a selection never modifies the manifest or grants network access.























### Detail body fields

A presentation package may declare `"detail_fields":["tags","description","author"]`. The list contains one to three distinct values from `description`, `author`, and `tags`; ordering controls the host-rendered detail body, and omitted fields are hidden. Only existing detail data is used. If the field is absent, null, or all selected fields have no data, the original host body is shown. An invalid list is rejected during import. Binding, pause, temporary-session and source identity rules are the same as other presentation packs. The title, favorite, playback, download, episodes and recommendations remain host-controlled. Changing layout makes no request.

See [detail-fields.json](../examples/plugins/detail-fields.json). This addition requires an importer that understands `detail_fields`; earlier versions reject that field.

### Content-page layout overrides







A presentation package may add `"page_layouts":{"search":"table"}` to its presentation descriptor. Only Home and Search (`home`, `search`) can be named. The normal layout remains the fallback; the same three layout tokens apply. The preview lets the user switch between synthetic Home and Search cards. This decision reads only the host page; it cannot access a query, history, or other application state.





The presentation package selects Home and Search layouts. Grid density is a host preference; the available width decides how many columns fit. A site provider decides the requested page size by using a fixed parameter in its endpoint template when supported by that provider, e.g. `"home":"https://{domain}/videos?pn={page}&ps=20"`. The actual number of visible cards can be lower after parsing, deduplication and local filters.

A presentation package may also declare `"home_category_placement":"top"` or `"home_category_placement":"rail"`. See the [category rail example](../examples/plugins/home-categories-rail.json). This only controls where Home category chips appear; card shape and Search stay independent. The rail becomes a top row below 600 dp, above font scale 1.3, or with one category. With no categories, neither quick control appears. When both positions fit, a visible Home button lets the user change placement for the current page without reloading or resetting the filter. Omitting the field or using null preserves the host default. This package acquires no new data access or permissions.




Home and Search independently expose numbered navigation only when their own endpoint contains the literal `{page}` placeholder. The host sends a one-based page number as written in the template and commits the displayed page only after a successful listing response. Entering Home checks the document cache without opening a network connection, including for thumbnails. If there is no eligible cache entry, **Load content** explicitly requests that page. Pull-to-refresh bypasses the cache for the page already displayed. A fixed URL is a single-page listing; a cursor, numeric offset, or a provider that ignores the page parameter is not automatically paginated by the host.







### Named groups on a JSON Home page

A JSON site with a public Home endpoint can optionally declare `"home_groups":{"categories":"/category_labels","announcements":"/notices"}`. The host decodes the response once. The existing multiple `card` selector identifies the video array; the category pointer selects an array of `id` and `label` objects for IDs already present in `site.categories.labels`. Response labels do not change IDs or category membership. A bound category map takes precedence. The announcement pointer selects an array of plain text strings; it cannot open links, launch actions or start requests.

A configured group must be present with the expected array shape. An explicit empty array is valid; absent, malformed or over-budget groups reject the whole grouped Home response. Omitting the entire recipe retains the previous listing contract. Search does not consume Home groups. An authorized cache hit and a live Home response use the same decoder; malformed newly fetched groups are not written back to the document cache.

### Alternative JSON display paths





For a declared display selector a JSON site can supply up to three ordered alternative JSON pointers. For example, `"field_aliases":{"cardTitle":["/display/name","/legacy/title"]}` checks the original card title first and then the alternatives in the same card. Only missing object properties allow fallback. A present null, empty value, or invalid parent shape stops selection. Allowed fields: card title, duration, badge and author; detail title, description, author and tag. IDs, endpoints, image and playback URLs cannot use this facility.

### Explicit HTML listing identity



A site can use `"card_id_attribute":"data-item"` to read a real ID directly from each HTML listing row. Only `id` or a validated `data-*` attribute is allowed. In this mode, `cardLink` is optional and is never used for identity. Rows with missing or invalid IDs are skipped; IDs must be 1–128 ASCII letters, digits, underscores or hyphens. IDs are never truncated.



Existing HTML recipes without this field still support watch links and the legacy title fallback when no watch marker is found. A recognized `watch?v=` with a malformed or overlong value is skipped, not shortened or changed into a title ID. The accepted watch value is 1–64 ASCII letters, digits, underscores or hyphens; literal query and fragment delimiters end the value. JSON recipes continue to use `cardId`.



### Source categories



A site may declare `"categories":{"field":"data-category","labels":{"sf":"Science fiction"}}`. In HTML the field is a card-local data attribute with up to four whitespace-separated IDs; in JSON use a pointer relative to the card, to a string or the first four entries of an array. At most 64 IDs can be declared. Unknown IDs are ignored. With a recipe, missing IDs leave the card uncategorized. Without a recipe the existing badge filters remain available. A bound category map changes the displayed label for an ID, while filters match the exact source ID; original badges remain available for content blocking.

### Offline fixture diagnostic











Use the [field reference](../examples/plugin-manifest.reference.txt) to find a descriptor and its fields. Start with one of the [five generated examples](../examples/plugin-manifest.samples.json) and configure your editor with the [structural JSON Schema](../examples/plugin-manifest.schema.json). The schema covers structure; the importer also checks duplicate keys, permissions, host policy and selector semantics. Write versions with ASCII digits for compatibility with the schema.





From the repository root, regenerate authoring files after a model change with:

```sh
cargo build --locked --manifest-path core/Cargo.toml --features authoring-schema --bin plugin-check
python3 .github/check_plugin_examples.py core/target/debug/plugin-check --write
```





For a local sort or filter, you can also compile a small intent file. Start with [sort by title](../examples/intents/sort.json) or [filter by badge](../examples/intents/filter.json). Supply an ID, name, version and exactly one action. Sort requires both `by` and `order`; filter requires `key`, `mode` and literal `contains` text. Use lowercase choices: sort by `title`, `duration` or `author` with order `asc` or `desc`. Filters accept the same fields plus `badges`, with mode `include` or `exclude`. Extra fields and unknown choices are rejected.



After building the authoring CLI above, run:

```sh
core/target/debug/plugin-check compile-intent examples/intents/sort.json > /tmp/title-sort.json &&
  core/target/debug/plugin-check validate /tmp/title-sort.json
```

Review the generated JSON before importing it through the normal plugin screen. Compilation uses no network, requests no permissions and does not install or enable the feature.















From `core/`, run `cargo run --locked --bin plugin-check -- validate MANIFEST` to check any supported plugin without installing it. It reads the original bytes with the same Rust importer as the app and prints one JSON object. Success returns exit status 0 and `{"ok":true}`; rejected files return status 2 with an error category and, where available, a line and column. The output does not include manifest field values. The CLI and Android use the same failure envelope for submitted manifests: `code` is the broad category, `rule` identifies the rejected constraint, and `path` is a JSON Pointer to a schema field. For example, an unsupported local extension reports `unknown_extension` at `/feature/extension_point`. The empty pointer denotes the whole document. Unknown or repeated input names are never inserted into pointers. The CLI can also return `input_error` before validation if it cannot read the file.

A source can opt into a single named Home item destination with `site.catalog_detail_v1: {"id":"work_details","title":"Work details"}`. See `examples/plugins/catalog-detail.json`. IDs use lowercase ASCII letters, digits, and underscore, starting with a letter, and cannot reuse a reserved or local page ID. An existing Home endpoint and a detail template that resolves distinct item references are required. HTML sources must declare `card_id_attribute` so a missing ID cannot fall back to a display title. The host accepts only the actual current Home card from the active installation and limits this entry to 1–128 ASCII letters, digits, underscore, or hyphen in its item ID. An expired offer is ignored.





The destination uses the existing native detail and authorization flow. Its heading does not change the item identity, media permissions, or target URL. Only a user click can open it. Returning reuses Home's saved list position and in-memory filters; no title filter is newly saved to disk. The existing `local_pages` contract still describes load-free pages. Legacy manifests that omit this field keep their original card behavior.





A source may opt into a separate host `Play` control on eligible Home cards using `"direct_play":true` in `catalog_detail_v1`. Omission keeps it off. The card's normal details action is unchanged. On a user click, the host resolves the current card using the same detail endpoint and request limits, applies content blocking, and checks the existing media authorization before opening the player. A preparation or authorization failure leaves Home open. Closing this player returns to Home. It does not skip detail retrieval, enable automatic playback on page entry, or grant a network capability. See `examples/plugins/catalog-direct-play.json`.

### Read-only article details

A site with a named catalog detail destination may add `site.article_body_v1`: write `{"format":"article_html1","body_id":"entry"}` for one visible HTML element with that exact ID, or `{"format":"article_json1","blocks":"/article/blocks"}` for a JSON block array. The declaration matches the site's document format. The original source, catalog item ID and detail endpoint remain the authority for retrieval; no URL in the returned body can start a request.

Article sites cannot declare direct play, media hosts or permissions, player selectors, episodes or related operations. They reuse Home and Search listing identity checks, existing detail authorization and explicit cache rules. The raw detail response is parsed once; the article consumes the same decoded document. The parser rejects inputs over 512 KiB, duplicate or hidden article roots, unknown JSON block fields, empty bodies and over-budget content. The renderer accepts up to 128 heading, paragraph, quote or list-item blocks, each at most 1,800 normalized characters and at most 32,000 total. Native text contains no interactive links, media, markup or remote artwork. Missing or malformed bodies use the existing detail failure/retry flow and cannot replace the article cache. Opened articles use the normal local history policy and can be saved explicitly.

Use `examples/plugins/article-html.json`, `examples/plugins/article-json.json` and `examples/fixtures/article/` to inspect both formats locally.



The standalone authoring recipe remains non-installable by itself.

### Optional RSS 2.0 or Atom 1.0 Home catalog

An article source with exactly one domain and no `home_groups` may declare `site.feed_catalog_v1: {"path_prefix":"/story/"}`. This changes only Home. The existing Search and detail operations retain the source's HTML or JSON format. Use `examples/plugins/article-feed.json` with the RSS or Atom fixtures in `examples/fixtures/article/`.

Start with a source-controlled feed endpoint and explicit detail template. A usable RSS item needs a title and link; an Atom entry needs a text title and a single alternate link. The host accepts only absolute HTTPS links to the declared source domain under the exact configured path prefix. The final path segment must be a valid content ID. The original link, query and fragment are not returned as actions. Choosing a card still calls only the existing approved article detail template; the plugin cannot grant or forward permissions. HTTPS same-host selection, path prefix and source consent do not establish that a real site's link-to-detail ID mapping is correct; confirm it with source fixtures.

Empty, well-formed feeds display as empty. Ambiguous links, duplicate IDs, unsupported structures, documents over 256 KiB, depth over 16 or more than 96 entries fail the entire load. DTD, processing instructions and unknown entity references are refused; only text reaches the list. Fetching titles does not fetch article pages, images or enclosures. Home cache writes follow successful typed parsing and the existing revocation checks. No background refresh is added.


















For a presentation manifest you maintain, `plugin-check expand-detail-layout MANIFEST PATCH` applies an offline authoring draft to the manifest's own `detail_layout` or `detail_metadata_slot_v1` replacement tree and writes a validated, ordinary manifest to stdout. Build the tool with the `authoring-schema` feature. `plugin-check detail-layout-patch-schema` exports the draft schema; see `examples/authoring/detail-layout.patch.json`.

The offline `check-article ARTICLE_DRAFT DOCUMENT` command projects a bounded local HTML or JSON document to plain heading, paragraph, quote and list-item roles. It reports only block counts and a stable rejection code. The draft schema is available through `article-draft-schema`; `examples/authoring/article/` contains paired fixtures. Drafts are not accepted by the plugin installer. Select a unique HTML body ID or a bounded JSON Pointer. The pilot does not follow links, import images, parse feeds, install a runtime source, or execute a script.





A `wrap` operation groups the node at a zero-based path; an `insert` places a child in a row or column. The empty path names the root and index 0 selects a condition's child. Each edit is relative to the result of the preceding edit. The importer checks every intermediate tree under the same budgets. A failed edit returns a zero-based edit index and no partial manifest. Editing produces no action, does not affect other packs or public host slots, and does not install or activate the file.











Run `cargo run --locked --bin plugin-check -- MANIFEST listing DOCUMENT` (or use `detail`) to run the production parser with a local fixture. Inputs must be regular local files: at most 256 KiB for the manifest and 8 MiB for the response. Neither command fetches documents or modifies the registry. The fixture command reports counts without printing content or URLs. Sample files are under `core/tests/fixtures/local-inspect/`. Counts check shape, not live service availability or grants.

For an independent related endpoint, run `plugin-check MANIFEST related DOCUMENT ORIGIN_ID`. The manifest must declare that endpoint and the origin must use the same bounded ID format as the host. It reports the parsed listing count, invalid IDs, current-work entries, and eligible count after filtering. These counts do not include user block rules, authorization or UI state, and never print IDs or document content.







## Manifest

```json
{
  "schema": "1",
  "id": "com.example.provider.v1",
  "name": "Example Provider",
  "version": "1.0.0",
  "kind": "site",
  "description": "Optional human readable summary",
  "permissions": ["network:example.invalid", "media:media.example.invalid"],
  "site": {
    "domains": ["example.invalid"],
    "media_hosts": ["media.example.invalid"],
    "endpoints": {
      "home": "https://{domain}/",
      "search": "https://{domain}/search?q={query}&page={page}",
      "detail": "https://{domain}/watch?v={id}"
    },
    "selectors": {
      "card": { "selector": ".video-item", "extract": "text", "multiple": true },
      "cardTitle": { "selector": ".title", "extract": "text", "multiple": false },
      "cardLink": { "selector": "a", "extract": "attr:href", "multiple": false },
      "cardBadge": { "selector": ".tag", "extract": "text", "multiple": true },
      "detailTitle": { "selector": "h1", "extract": "text", "multiple": false },
      "playerSource": { "selector": "source", "extract": "attr:src", "multiple": true }
    }
  }
}
```

`example.invalid` is a reserved documentation domain (RFC 2606) and is not a
real endpoint. Replace it with a provider you control before importing.

## Fields





| Field | Type | Required | Meaning |
| --- | --- | --- | --- |
| `schema` | string | yes | `"1"` for site/feature; `"2"` for presentation/theme. |
| `id` | string | yes | Reverse-DNS style identifier, `^[a-z0-9][a-z0-9._-]{2,79}$`. Unique; changed content requires confirmation. |
| `name` | string | yes | Display name, 1..80 chars. |
| `version` | string | yes | Semver-like `MAJOR.MINOR.PATCH`. |
| `kind` | string | yes | `site`, `feature`, `presentation`, or `theme`. |
| `description` | string | no | Plain text, truncated to 300 chars. |
| `permissions` | string[] | no | Exact site hosts as `network:<domain>` or `media:<domain>`. Feature examples use `[]`. The legacy `storage:local` declaration grants no file access. |
| `site` | object | if kind=`site` | Provider definition. |
| `feature` | object | if kind=`feature` | Extension declaration. |







### site

- `document_format`: `html` (default) or `json`. It selects a local parser;
  requests still use the existing HTTPS GET transport, user-confirmed host
  allowlist, redirect policy, cache policy, and 8 MiB response limit.
- `domains`: lowercase hostnames, no scheme, path, port, or wildcard. At most
  eight; each must also appear as a `network:` permission.








- `endpoints`: `home|search|detail|tag|author|related` URL templates with `{domain}`, `{query}`,


  `{page}`, and `{id}` placeholders. HTTPS and exact declared hosts are
  required. Credentials, fragments, non-default ports and unknown placeholders
  are rejected.




  The optional [metadata discovery endpoints](#metadata-discovery-endpoints), tag and author, have a narrower template grammar.




- `media_hosts`: exact video hosts, each also declared as `media:<host>`.
  Confirming a listing host does not grant media access.
- `selectors`: logical field names mapped to extraction rules. Authors, tags,
  durations, thumbnails, descriptions and related titles are optional. The
  related titles are plain labels; tapping one searches the current source only
  when it supports search.









### Independent same-source related endpoint

A schema 1 source may declare an optional `endpoints.related` such as
`https://{domain}/related?work={id}`. It must use HTTPS and a declared host,
contain exactly one `{id}` as a complete query parameter value, and contain
neither `{query}` nor `{page}`. The source also requires a detail endpoint
that distinguishes different IDs. HTML sources must declare `card_id_attribute`;
JSON sources use the existing `cardId` pointer. This prevents title-derived
fallback identifiers from becoming related actions.

The host supplies the current work's same-source ID (1–128 ASCII letters,
digits, `_` or `-`). The response uses the existing source listing selectors;
invalid IDs and the current work are omitted. The host checks current source,
document authorization, cancellation and detail/media authorization separately.
The optional endpoint does not issue requests merely by being declared. A
failed response does not fall back to a title search. A malformed response is
not committed to the document cache. Existing `site.recommendations` continues
to describe references in the detail response independently.

### Metadata discovery endpoints



A schema 1 site can declare optional `endpoints.tag` and `endpoints.author`. The full [manifest](../examples/plugins/metadata-discovery.json) and its [local fixtures](../examples/fixtures/metadata-discovery/) show the same capability as the preview.

| Trigger | Dedicated endpoint | Value from the current work |
| --- | --- | --- |
| Tag | `tag` | A value parsed by `detailTag` |
| Author | `author` | The value parsed by `detailAuthor` |

Use HTTPS, a declared host, and exactly one `{query}` as the complete value of a query parameter, for example `https://{domain}/works/by-tag?name={query}`. The host encodes the selected value. Path substitutions, other dynamic parameters, and document-supplied URLs are not accepted. A dedicated endpoint returns the same listing shape as Home/Search and shows the first page. Optional `max_age_seconds.tag` and `max_age_seconds.author` follow the existing document cache rules.

If the corresponding dedicated endpoint is absent, the host uses page 1 of `search`. A failed dedicated request shows a retry action; it does not silently make a second request. With neither endpoint, the related-works action is unavailable. No request runs until the user opens results. Requests and result details use the same confirmed installation, document limits, consent, blocking and privacy rules as ordinary browsing; the lookup does not add to search history. Existing subscriptions continue to use ordinary search.

The Android app owns the controls and result view, including back navigation. Portrait playback stays mounted while the result view is open. Opening a different work leaves the player for that work's details. Presentation packages do not control network routes. Older app builds do not recognize the new endpoint keys; manifests omitting them keep the existing author/tag behavior.

### HTML selector rules



HTML requires `card`, `cardTitle`, `cardLink`, `detailTitle`, and
`playerSource`. Optional keys include `cardThumb`, `cardDuration`, `cardBadge`,
`cardAuthor`, `detailPoster`, `detailDescription`, `detailAuthor`, `detailTag`,
and `relatedCard`. A listing card contributes at most four badges; detail




metadata contributes at most twelve tags or related titles. Relative image URLs are resolved against the requested document URL, including its path. Scheme-relative image URLs use HTTPS, and legacy HTTP image URLs without an explicit port are tried over HTTPS only. Every image still requires a confirmed host and must pass the native image checks. Listing layouts show available thumbnails, and the detail page can show a declared `detailPoster`, when local thumbnails are enabled and the session is not temporary.







HTML `selector` uses only tag names, `.class`, `#id`, `[attr]` and
`[attr=value]`. Wildcards, combinators, pseudo classes, attribute operators,
commas and scripting are rejected. Maximum length: 160 bytes. `extract` is
`text` or `attr:<name>`. For ordinary text and attribute fields, a single-match
rule stops at the first match; a multiple-match rule keeps up to the field's
limit of nonempty values.





The media source quality label remains plain text. Numeric quality outside
Android's signed integer range is treated as unknown, as for JSON.





Before building the document tree, HTML parsing rejects input above 8 MiB,
more than 20,000 raw `<` bytes, more than 128 potential attribute starts
on one tag, or more than 32,000 potential attribute starts across the page.
Tag-shaped text in comments, scripts or attributes can count toward the limits.




Extraction shares a separate 1,000,000-unit budget per page: visiting a node
costs one unit, and text or attribute input charged for cleaning costs one
per UTF-8 byte. A class selector also pays for scanning the class attribute.

 Exhaustion returns an error for the whole page, including
when it occurs in an optional field.







### JSON selector rules

JSON requires `card`, `cardId`, `cardTitle`, `detailTitle`, `playerSource`,
and `playerUrl`; optional keys include `cardThumb`, `cardDuration`, `cardBadge`,
`cardAuthor`, `detailPoster`, `detailDescription`, `detailAuthor`, `detailTag`,
`relatedCard`, and `playerQuality`. Selectors use JSON Pointer: the empty
string selects the current value, `/data/items` selects nested properties,
and `~0` / `~1` represent `~` / `/` in a property name. A pointer is limited
to 160 bytes and 16 segments; controls and invalid escapes are rejected.




There are no expressions, scripts, recursive searches, or arbitrary requests. Before constructing the JSON tree, the host rejects documents above 8 MiB, nesting deeper than 96, or more than 100,000 collection openers, commas and colons outside strings. The normal JSON parser still checks syntax.



`card` selects listing items, with each other `card` selector evaluated relative
to an item. `playerSource` selects source entries; `playerUrl` and optional
`playerQuality` are evaluated relative to each entry. Use an empty `playerUrl`
pointer for an array of URL strings. Arrays expand only when `multiple` is
true; otherwise the first item is used. `extract` must be `text`. Scalar
strings, numbers, and booleans are converted to sanitized plain text; objects
and nested arrays are not rendered as text. Missing fields yield empty values.

A JSON listing examines at most 500 entries; detail examines at most 32 media
entries and twelve tags or related titles. A card without a title or ID is
skipped. IDs must be nonempty, no longer than 256 Unicode characters, and
unchanged by text sanitization; they are never silently truncated. Duplicate
IDs are collapsed. Media URLs must be HTTPS on the declared media hosts and
are checked again against user-confirmed hosts before playback. Numeric quality
values outside Android's signed integer range become unknown quality.





The host sends its standard document request. JSON sources requiring POST,
custom headers, cookies, scripts, or multi-step authentication are not
supported. The [JSON source template](../examples/plugins/json-site-template.json)
uses reserved hosts and includes example field mappings.





### Optional manual episode selection

The optional episode recipe field `group` reads a row-local season label: an HTML `data-*` attribute or a JSON pointer to a string. Adjacent episodes with the same nonempty label share a heading in source order. Missing, non-string, or oversized (>256 bytes) labels are ignored. Labels are cleaned and limited to 64 characters; they do not form part of an ID, route, or grant.



A site opts in with `site.episodes` and a `detail` endpoint containing
`{id}`. Both the listing card and each episode must be addressable through that
same endpoint. Example declarations:

| Document format | `site.episodes` |
| --- | --- |
| HTML | `{"items":".episode","id":"data-episode-id","title":".episode-name"}` |
| JSON | `{"items":"/data/episodes","id":"/id","title":"/display/name"}` |

HTML uses the restricted selector subset. The ID is read directly from an
`id` or `data-*` attribute on each matching row; the title is read from the
first matching descendant within that row. JSON uses a JSON Pointer to one
array and two relative pointers inside each item. JSON accepts string IDs or
nonnegative integer IDs, and requires a string title. IDs may contain only
ASCII letters, digits, underscores or hyphens (1–128 bytes). Titles are
sanitized and limited to 120 characters. At most 200 rows are examined, and
only the first valid row per ID is kept, in document order.

The host looks up a tapped ID through the source's existing authorized
detail request. From detail, it opens that episode's detail. From playback,
it opens the selected episode's stream after rechecking media permission.
An unsuccessful selection leaves the previous detail or playback in place.
The host hides the picker when no valid alternative is visible. If an
episode response has no usable list, the current selection chain keeps the
previous list from the same installation. Episodes do not change existing




related titles and do not enable automatic playback of the next episode.

### Addressable recommendations and conditional detail sections

A source may declare `site.recommendations` independently of `episodes`. Both use the same validated detail route. Substituting different IDs must produce different canonical URLs. The host examines up to 32 recommendation rows, keeps unique valid IDs in order, and excludes the current ID from navigation. Legacy `relatedCard` titles have no navigation authority. When the structured recipe is present it owns the recommendation section, even if its result is empty.

HTML example: `{"items":".rec","id":"data-id","title":".name","thumb":"data-image"}`. JSON example: `{"items":"/data/related","id":"/id","title":"/name","thumb":"/image"}`. The optional thumbnail is a row attribute (HTML) or relative pointer (JSON); only the host's authorized image loader can fetch it, and only in illustrated mode with images enabled. A recommendation opens a peer detail or replaces the current player after the new media has been authorized. A failed switch leaves the current item open.

Optional `site.detail_sections` selects which **declared** sections are available for this item. For example: `{"rules":[{"content_id":"preview","show":"neither"},{"tag":"Series","show":"episodes"}],"otherwise":"recommendations"}`. At most 16 ordered rows; each requires a content ID, a tag, or both. Conditions are exact and conjunctive. The first match wins; the fallback is required. Choices: `episodes`, `recommendations`, `both`, `neither`. The ID is the host's requested detail ID, never a title or a media filename. A rule cannot enable an undeclared operation, read user preferences or obtain a grant.

Optional `site.max_age_seconds` sets freshness for declared document endpoints, e.g. `{"home":300,"detail":0}`. Zero disables cache reads and writes for the endpoint. On Home entry it therefore displays the page as not loaded; an explicit load requests fresh data. Values from 1 through 86400 are maximum ages measured from fetch time. Unspecified endpoints keep the normal offline cache policy. Expiry does not schedule a fetch; it takes effect when a user opens that operation. Manual refresh and explicit retry bypass a hit.














### feature

A feature plugin supplies an `extension_point`, a plain-text `label` (1–40
characters), and a string-to-string `config` map. Feature plugins have no
network or media permissions. List rules transform already loaded cards;
`home_shortcut` adds a host-rendered search entry. No feature runs code, chooses
a host, changes the user's content rules, or starts a request on its own.

| Extension point | Required configuration | Optional configuration |
| --- | --- | --- |
| `sort` | `by`: `title`, `duration`, or `author` | `order`: `asc` (default) or `desc`. Unknown durations and blank authors stay last. Author order ignores case. |
| `filter` | `key`: `title`, `duration`, `badges`, or `author`; `contains`: nonempty literal text | `mode`: `include` (default) or `exclude`. Matching ignores case. |
| `duration_range` | At least one of `min-seconds` or `max-seconds` | Bounds are inclusive decimal integers from 0 to 4294967295; `include-unknown` is `true` or `false` (default `false`). An absent bound has no limit on that side. |
| `home_shortcut` | `query`: nonempty plain text, at most 40 characters | None. |
| `theme`, `metadata` | Reserved | Declared but inactive. |

List rules apply in installed order. A later sort supplies the primary order;
explicit local sorting in the Home filter panel takes precedence on that
screen. A feature rule changes the visible list without deleting records.
The user's keyword, tag, and author blocking still applies to the result.
Malformed stored range rules have no effect.





Enabled and confirmed `home_shortcut` rules render at most five entries on
Home. Each entry shows its label and query. Tapping searches the selected,
confirmed source; without a confirmed searchable source it is disabled. The
host rechecks the feature checksum, source checksum, and current host grants
when the user taps. The shortcut adds no search-history entry, host grant,
background request, code execution, or custom layout. This is the only
UI entry supplied by a feature plugin. Site episode selection is rendered
separately by the host.



These rule values are supported by this version of the client; older builds
may reject them.







### Try the examples

Import a local JSON file under **Sources**. Newly imported plugins start
disabled. For a feature, turn it on in the installed plugin list and reopen
Home. Turn it off to restore the prior list behavior. These examples are
available in the repository:

- [Title order](../examples/plugins/title-sort.json)
- [Shortest videos first](../examples/plugins/duration-sort.json)
- [Hide cards tagged Behind the Scenes](../examples/plugins/hide-behind-the-scenes.json)
- [Filter by author](../examples/plugins/author-filter.json)
- [Custom duration range](../examples/plugins/duration-range.json)
- [Home search shortcut](../examples/plugins/home-shortcut.json)
- [Site template](../examples/plugins/site-template.json): reserved hosts for
  offline import/parser testing. Replace both the permission declarations and
  the corresponding host lists before connecting to a provider you control.



## Validation and import





1. Manifest input is limited to 256 KiB. JSON must parse. Unknown structured fields and duplicate object keys are rejected, including duplicate keys inside `endpoints`, `selectors`, and `config`.
2. Every field passes the type and length limits above.
3. Selector subset validator passes for every rule.
4. A SHA-256 checksum is computed over the canonical manifest bytes and stored
   locally; re-import with the same id but different checksum requires user
   confirmation. The replacement preview shows version and browsing/media host changes. A confirmed replacement goes to the end of the list and starts disabled. Identical content keeps its existing enabled and confirmation
   state without another write.
5. For a `site` plugin, the host shows the declared domains and asks for
   explicit confirmation. Only confirmed domains enter the runtime allowlist.
6. Sort and filter options are validated at import. Previously stored
   malformed local rules do not execute. Existing manifests that declare
   network or media permissions for a feature, or contain invalid site
   endpoints, must be corrected and reimported.



## Runtime guarantees

- Network layer validates the URL host against the confirmed allowlist
  before connecting; redirects are disabled.
  IP literals are rejected so a confirmed domain cannot become an SSRF target.
- Extracted strings are sanitized to plain text before reaching the UI. No
  plugin field is ever rendered as HTML or passed to a script engine.
- Domain confirmation, enabled state, checksum, and plugin metadata are stored
  in app-private storage. No telemetry leaves the device.





### Consent persistence

Approval applies to the installed manifest as reviewed; browsing and media capabilities derive from separate declared host lists. One process registry owns all current installations and revokes their outstanding permits before attempting an update. A source write publishes the manifest and its approval together and syncs the containing directory. If the write reports an error, the affected source stays blocked until the registry can verify the on-disk result. A storage failure does not mean the action succeeded.





The unreleased legacy format can retain valid installed manifests, but all retained plugins start disabled and unconfirmed. Ordinary settings are no longer a source of consent. User preferences and local media/library records are independent of the registry. An invalid or unknown registry does not grant access or fall back to old approvals. Automatic migration stops before publishing a new registry if any legacy manifest checksum does not match. The original file stays available for explicit recovery; the offline exporter still exports only checksum-matched manifests. On Unix, the export creates a private directory and owner-only files.



## Local controls



Open **Filters** on Home or in search results to narrow the current page by
title, category, or duration, and choose the order. The title field does not
send another search to the provider. Manage keyword rules from **Filters**
or **Settings → Content blocking**. Rules match literal text in titles and
available tags, including tags on detail and related items. Download entries
have titles only. Removing a rule shows matching items again; applying a
rule does not delete records or cached files.


### Subscriptions and metadata blocking





Tapping a detail tag or author opens local actions. A subscription stores the
name, type, source ID, installation ID, and manifest checksum on the device.
Opening it runs a normal search only on that exact enabled and confirmed
installation; it is a search shortcut, not a background feed or notification.
Records missing installation identity, or whose source was replaced, remain
visible and removable but cannot send a search until the user explicitly
confirms binding them to the displayed current source and its domains.
Search results depend on the source search endpoint.


The subscription screen can filter its local list by name, source, or type
without sending a request. A subscription can be removed from that screen or
directly from the tag or author action panel.

Block actions match normalized tag or author names exactly and can be removed
under Settings → Content blocking. List blocking uses `cardBadge` and
`cardAuthor`; detail blocking uses `detailTag` and `detailAuthor`.
Missing metadata cannot be matched, and saved records and downloads do not
necessarily contain that metadata. Existing keyword rules remain available.
