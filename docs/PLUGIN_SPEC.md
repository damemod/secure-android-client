# Plugin Specification (schema 1)

Plugins are declarative JSON rule packs. They contain no executable code. The
host loads only the fields defined here and ignores everything else. A plugin
extends the client in two ways:

- `site` plugin: adds a content provider (domain allowlist, URL templates, and
  extraction rules). A site plugin is inert until the user confirms its domain.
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
| `id` | string | yes | Reverse-DNS style identifier, `^[a-z0-9._-]{3,80}$`. Unique; re-import replaces. |
| `name` | string | yes | Display name, 1..80 chars. |
| `version` | string | yes | Semver-like `MAJOR.MINOR.PATCH`. |
| `kind` | string | yes | `site` or `feature`. |
| `description` | string | no | Plain text, truncated to 300 chars. |
| `permissions` | string[] | no | Capability declarations of the form `network:<domain>` or `storage:local`. |
| `site` | object | if kind=`site` | Provider definition. |
| `feature` | object | if kind=`feature` | Extension declaration. |

### site

- `domains`: lowercase hostnames, no scheme, no path, no wildcard. Max 8.
  Each must also appear as a `network:` permission.
- `endpoints`: map of `home|search|detail` to a URL template. Allowed
  placeholders: `{domain}`, `{query}`, `{page}`, `{id}`. Template must be
  `https://` only. Every literal host in the template must be in `domains`.
- `selectors`: map of logical key to a rule. Required keys for listing:
  `card`, `cardTitle`, `cardLink`. Required keys for detail:
  `detailTitle`, `playerSource`. Optional: `cardThumb`, `cardDuration`,
  `cardBadge`, `detailDescription`, `relatedCard`. `cardBadge` may use
  `multiple: true` (up to 4 values); the client aggregates declared badges into
  local category chips — no extra network request and no host capability.
  `cardDuration` (`MM:SS` / `HH:MM:SS`) drives adaptive duration filter chips;
  `cardThumb` values may be relative (`/x.jpg`) and are resolved against a
  confirmed domain before the native host check.

### selector rule

- `selector`: restricted CSS subset. Allowed: tag names, `.class`, `#id`,
  and `[attr]` / `[attr="value"]`. Rejected: `*`, combinators (` `, `>`, `+`,
  `~`), pseudo classes (`:`), attribute operators (`~=`, `^=`, `$=`, `*=`,
  `|=`), commas, and scripting. Max length 160.
- `extract`: `text` or `attr:<name>`. Attribute names match `^[a-z][a-z0-9-]*$`.
- `multiple`: boolean. When false, only the first match is used.

### feature

- `extensionPoint`: one of `sort`, `filter`, `theme`, `metadata`.
- `label`: display label, 1..40 chars.
- `config`: string-to-string map, max 16 entries, values truncated to 200.

## Validation and import

1. Manifest input is limited to 256 KiB. JSON must parse, and unknown fields at any object level are rejected.
2. Every field passes the type and length limits above.
3. Selector subset validator passes for every rule.
4. A SHA-256 checksum is computed over the canonical manifest bytes and stored
   locally; re-import with the same id but different checksum requires user
   confirmation.
5. For a `site` plugin, the host shows the declared domains and asks for
   explicit confirmation. Only confirmed domains enter the runtime allowlist.
6. Nothing in a plugin is executed. Invalid fields are rejected, not ignored
   at runtime, so a plugin cannot smuggle behaviour through unused fields.

## Runtime guarantees

- Network layer validates the URL host against the confirmed allowlist
  before connecting; redirects to non-allowlisted hosts are rejected.
  IP literals are rejected so a confirmed domain cannot become an SSRF target.
- Extracted strings are sanitized to plain text before reaching the UI. No
  plugin field is ever rendered as HTML or passed to a script engine.
- Domain confirmation, enabled state, checksum, and plugin metadata are stored
  in app-private storage. No telemetry leaves the device.
