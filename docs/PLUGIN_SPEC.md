# Plugin Specification (schema 1)

Plugins are declarative JSON rule packs. They contain no executable code. The
host rejects unknown structural fields. A plugin
extends the client in two ways:

- `site` plugin: adds a content provider (domain allowlist, URL templates, and
  extraction rules). A site plugin requires explicit confirmation of its browsing and media hosts.
- `feature` plugin: declares an extension point and a label; the host decides
  which extension points exist and what configuration keys mean.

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
| `schema` | string | yes | Must be `"1"`. |
| `id` | string | yes | Reverse-DNS style identifier, `^[a-z0-9][a-z0-9._-]{2,79}$`. Unique; changed content requires confirmation. |
| `name` | string | yes | Display name, 1..80 chars. |
| `version` | string | yes | Semver-like `MAJOR.MINOR.PATCH`. |
| `kind` | string | yes | `site` or `feature`. |
| `description` | string | no | Plain text, truncated to 300 chars. |
| `permissions` | string[] | no | Exact site hosts as `network:<domain>` or `media:<domain>`. Feature examples use `[]`. The legacy `storage:local` declaration grants no file access. |
| `site` | object | if kind=`site` | Provider definition. |
| `feature` | object | if kind=`feature` | Extension declaration. |

<!-- coderabbit-ai-generated:v1 -->

<!-- coderabbit-ai-generated-section:v1:59e31863c88c51461ad568493d17bed3a26c7c1a498958c2dcf967f5b6f27e70 -->

### site

- `document_format`: `html` (default) or `json`. It selects a local parser;
  requests still use the existing HTTPS GET transport, user-confirmed host
  allowlist, redirect policy, cache policy, and 8 MiB response limit.
- `domains`: lowercase hostnames, no scheme, path, port, or wildcard. At most
  eight; each must also appear as a `network:` permission.
- `endpoints`: `home|search|detail` URL templates with `{domain}`, `{query}`,
  `{page}`, and `{id}` placeholders. HTTPS and exact declared hosts are
  required. Credentials, fragments, non-default ports and unknown placeholders
  are rejected.
- `media_hosts`: exact video hosts, each also declared as `media:<host>`.
  Confirming a listing host does not grant media access.
- `selectors`: logical field names mapped to extraction rules. Authors, tags,
  durations, thumbnails, descriptions and related titles are optional. The
  related titles are plain labels; tapping one searches the current source only
  when it supports search.

### HTML selector rules

HTML requires `card`, `cardTitle`, `cardLink`, `detailTitle`, and
`playerSource`. Optional keys include `cardThumb`, `cardDuration`, `cardBadge`,
`cardAuthor`, `detailPoster`, `detailDescription`, `detailAuthor`, `detailTag`,
and `relatedCard`. A listing card contributes at most four badges; detail
metadata contributes at most twelve tags or related titles. Relative thumbnails
are resolved against a confirmed domain before the native host check.

HTML `selector` uses only tag names, `.class`, `#id`, `[attr]` and
`[attr=value]`. Wildcards, combinators, pseudo classes, attribute operators,
commas and scripting are rejected. Maximum length: 160 bytes. `extract` is
`text` or `attr:<name>`. For ordinary text and attribute fields, a single-match
rule stops at the first match; a multiple-match rule keeps up to the field's
limit of nonempty values.

The media source quality label remains plain text. Numeric quality outside
Android's signed integer range is treated as unknown, as for JSON.

### JSON selector rules

JSON requires `card`, `cardId`, `cardTitle`, `detailTitle`, `playerSource`,
and `playerUrl`; optional keys include `cardThumb`, `cardDuration`, `cardBadge`,
`cardAuthor`, `detailPoster`, `detailDescription`, `detailAuthor`, `detailTag`,
`relatedCard`, and `playerQuality`. Selectors use JSON Pointer: the empty
string selects the current value, `/data/items` selects nested properties,
and `~0` / `~1` represent `~` / `/` in a property name. A pointer is limited
to 160 bytes and 16 segments; controls and invalid escapes are rejected.
There are no expressions, scripts, recursive searches, or arbitrary requests.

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


<!-- /coderabbit-ai-generated:v1 -->
<!-- coderabbit-ai-generated:v1 -->

<!-- coderabbit-ai-generated-section:v1:e451d2367b95f61a03242adb9441d286d4296ec7811d5437c8beac02870c7482 -->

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
plugin-provided UI entry currently supported.

These rule values are supported by this version of the client; older builds
may reject them.


<!-- /coderabbit-ai-generated:v1 -->
<!-- coderabbit-ai-generated:v1 -->

<!-- coderabbit-ai-generated-section:v1:9af6163dd3d6fc258054c970e161941fc44f065437fec630ec0a625555f98b03 -->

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


<!-- /coderabbit-ai-generated:v1 -->
## Validation and import

1. Manifest input is limited to 256 KiB. JSON must parse, and unknown fields at any object level are rejected.
2. Every field passes the type and length limits above.
3. Selector subset validator passes for every rule.
4. A SHA-256 checksum is computed over the canonical manifest bytes and stored
   locally; re-import with the same id but different checksum requires user
   confirmation. Identical content keeps its existing enabled and confirmation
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
name, type, and source ID on the device. Opening it runs a normal search on its
original enabled, confirmed source; it is a search shortcut, not a background
feed or notification. Search results depend on the source search endpoint.
The subscription screen can filter its local list by name, source, or type
without sending a request. A subscription can be removed from that screen or
directly from the tag or author action panel.

Block actions match normalized tag or author names exactly and can be removed
under Settings → Content blocking. List blocking uses `cardBadge` and
`cardAuthor`; detail blocking uses `detailTag` and `detailAuthor`.
Missing metadata cannot be matched, and saved records and downloads do not
necessarily contain that metadata. Existing keyword rules remain available.
