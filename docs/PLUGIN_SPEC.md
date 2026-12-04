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
| `id` | string | yes | Reverse-DNS style identifier, `^[a-z0-9][a-z0-9._-]{2,79}$`. Unique; re-import replaces. |
| `name` | string | yes | Display name, 1..80 chars. |
| `version` | string | yes | Semver-like `MAJOR.MINOR.PATCH`. |
| `kind` | string | yes | `site` or `feature`. |
| `description` | string | no | Plain text, truncated to 300 chars. |
| `permissions` | string[] | no | Exact site hosts as `network:<domain>` or `media:<domain>`. Feature examples use `[]`. The legacy `storage:local` declaration grants no file access. |
| `site` | object | if kind=`site` | Provider definition. |
| `feature` | object | if kind=`feature` | Extension declaration. |

### site

- `domains`: lowercase hostnames, no scheme, no path, no wildcard. Max 8.
  Each must also appear as a `network:` permission.
- `endpoints`: map of `home|search|detail` to a URL template. Allowed
  placeholders: `{domain}`, `{query}`, `{page}`, `{id}`. Use HTTPS with an
  exact host from `domains`, or use `{domain}` as the entire authority. Put
  dynamic query, page and ID values in the path or query. Credentials,
  fragments, non-default ports and unknown placeholders are rejected.
- `media_hosts`: exact hosts serving video. Each must also appear as
  a `media:` permission. Listing host confirmation does not grant media access.
- `selectors`: map of logical key to a rule. Required keys for listing:
  `card`, `cardTitle`, `cardLink`. Required keys for detail:
  `detailTitle`, `playerSource`. Optional: `cardThumb`, `cardDuration`,
  `cardBadge`, `cardAuthor`, `detailDescription`, `detailAuthor`,
  `detailTag`, `relatedCard`. `cardAuthor` and `detailAuthor` extract a
  single author name as plain text. `detailTag` may return multiple values.
  Omit these selectors when the source does not provide the metadata. `cardBadge` may use
  `multiple: true` (up to 4 values); the client aggregates declared badges into
  local category chips — no extra network request and no host capability.
  `cardDuration` (seconds, `MM:SS`, or `HH:MM:SS`) drives adaptive duration filter chips;
  `cardThumb` values may be relative (`/x.jpg`) and are resolved against a
  confirmed domain before the native host check.
- `relatedCard` values are treated as plain title labels, not stable video
  identifiers. Tapping a related title searches the current source when it
  has a search endpoint. No lookup happens until the user taps.

### selector rule

- `selector`: restricted CSS subset. Allowed: tag names, `.class`, `#id`,
  and `[attr]` / `[attr=value]`. Rejected: `*`, combinators (` `, `>`, `+`,
  `~`), pseudo classes (`:`), attribute operators (`~=`, `^=`, `$=`, `*=`,
  `|=`), commas, and scripting. Max length 160.
- `extract`: `text` or `attr:<name>`. Attribute names match `^[a-z][a-z0-9-]*$`.
- `multiple`: boolean. When false, only the first match is used.

### feature

Use `extension_point`, `label` (1–40 characters), and a string-to-string
`config` map. Values are sanitized and limited to 200 characters. Feature
plugins only transform already loaded browse/search cards. They cannot
connect to hosts, replace sources, or change the user's content rules.

| Extension point | Required configuration | Optional configuration |
| --- | --- | --- |
| `sort` | `by`: `title` or `duration` | `order`: `asc` (default) or `desc`. Unknown durations stay last. |
| `filter` | `key`: `title`, `duration`, or `badges`; `contains`: nonempty literal text | `mode`: `include` (default) or `exclude`. Matching ignores case. |
| `theme`, `metadata` | Reserved | Declared but inactive. |

Rules apply in installed order. A later sort supplies the primary order;
explicit local sorting in the Home filter panel takes precedence on that
screen. A feature rule changes the visible list without deleting records.
The user's keyword blocking still applies to the result.

### Try the examples

Import a local JSON file under **Sources**. Newly imported plugins start
disabled. For a feature, turn it on in the installed plugin list and reopen
Home. Turn it off to restore the prior list behavior. These examples are
available in the repository:

- [Title order](../examples/plugins/title-sort.json)
- [Shortest videos first](../examples/plugins/duration-sort.json)
- [Hide cards tagged Behind the Scenes](../examples/plugins/hide-behind-the-scenes.json)
- [Site template](../examples/plugins/site-template.json): reserved hosts for
  offline import/parser testing. Replace both the permission declarations and
  the corresponding host lists before connecting to a provider you control.

## Validation and import

1. Manifest input is limited to 256 KiB. JSON must parse, and unknown fields at any object level are rejected.
2. Every field passes the type and length limits above.
3. Selector subset validator passes for every rule.
4. A SHA-256 checksum is computed over the canonical manifest bytes and stored
   locally; re-import with the same id but different checksum requires user
   confirmation.
5. For a `site` plugin, the host shows the declared domains and asks for
   explicit confirmation. Only confirmed domains enter the runtime allowlist.
6. Sort and filter options are validated at import. Previously stored
   malformed local rules do not execute. Existing manifests that declare
   network or media permissions for a feature, or contain invalid site
   endpoints, must be corrected and reimported.

## Runtime guarantees

- Network layer validates the URL host against the confirmed allowlist
  before connecting; redirects to non-allowlisted hosts are rejected.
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
