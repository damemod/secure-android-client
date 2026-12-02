# Plugin specification (schema 1)

Plugins are declarative data, never executable code. The host validates a manifest before import; a rejected manifest never reaches the runtime.

## Common fields

| field | type | rules |
| --- | --- | --- |
| schema | string | must be `"1"` |
| id | string | `^[a-z0-9][a-z0-9._-]{2,79}$` |
| name | string | 1..80 characters |
| version | string | `N.N.N`, each part 1..5 digits |
| kind | enum | `site` or `feature` |
| description | string | optional, sanitized to plain text |
| permissions | string[] | `network:<host>` or `storage:local` only |

## Site plugin

```json
{
  "schema": "1",
  "id": "com.example.provider.v1",
  "name": "Example",
  "version": "1.0.0",
  "kind": "site",
  "permissions": ["network:example.invalid"],
  "site": {
    "domains": ["example.invalid"],
    "endpoints": { "home": "https://{domain}/" },
    "selectors": {
      "card": { "selector": ".video-item", "extract": "text", "multiple": true },
      "cardTitle": { "selector": ".title", "extract": "text", "multiple": false },
      "cardLink": { "selector": "a", "extract": "attr:href", "multiple": false },
      "detailTitle": { "selector": "h1", "extract": "text", "multiple": false },
      "playerSource": { "selector": "source", "extract": "attr:src", "multiple": true }
    }
  }
}
```

Required selectors: `card`, `cardTitle`, `cardLink`, `detailTitle`, `playerSource`.
Optional selectors: `cardThumb`, `cardDuration`, `cardBadge`, `detailPoster`, `detailDescription`, `detailTag`, `relatedCard`.

### Selector grammar

Allowed: tag names, `.class`, `#id`, `[attr]`, `[attr="value"]`, and compound forms without whitespace.
Rejected: `*` combinators (`>`, `+`, `~`), commas, pseudo-classes (`:`), attribute operators (`^=`, `$=`, `*=`, `~=`, `|=`), whitespace, quotes and backslashes.
`extract` is `"text"` or `"attr:<lowercase-name>"`.

### Endpoints

Only `https://` templates. Placeholders: `{domain}`, `{query}`, `{page}`, `{id}`. The concrete host must equal one of `site.domains`, and every domain must also appear in `permissions` as `network:<host>`. UI confirmation is required before a domain enters the runtime allowlist.

## Feature plugin

```json
{
  "schema": "1",
  "id": "com.example.sort.v1",
  "name": "Sort",
  "version": "1.0.0",
  "kind": "feature",
  "feature": {
    "extension_point": "sort",
    "label": "By date"
  }
}
```

`extension_point` is one of `sort`, `filter`, `theme`, `metadata`.

## Import and runtime guarantees

1. JSON parses into the schema; unknown permissions are rejected.
2. Selectors are validated against the restricted grammar.
3. All declared domains and endpoint hosts are exact and https-only.
4. A SHA-256 checksum is stored with the plugin to detect edits on re-import.
5. Domains stay inactive until the user confirms them in the UI.
6. Extracted text is reduced to plain text; no markup or script crosses to UI.
7. Network access is limited to confirmed hosts with redirects disabled.
8. No telemetry: the host sends nothing except user-initiated requests.
