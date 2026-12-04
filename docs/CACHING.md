# Caching and eviction

This client keeps every byte of user data on the device. Caches exist only to
make browsing responsive and to survive process restarts; none of them is a
network or capability source. This document records the current caches, their
bounds, and the eviction rules, so behavior is predictable instead of implicit.

## Layers

### 1. Parsed card cache (memory)

The parsed card cache is an access-ordered `LinkedHashMap<String, Card>` inside
`presentation/ListingStateHolder.kt`.

- Capacity: **500 cards**, evicting the least-recently-used entry when `size > 500`.
- Lifetime: process lifetime. Cleared when the process dies.
- Purpose: supply `Card` payloads for favorites, history, and detail navigation
  without re-parsing a page. It is keyed by card id and never used to authorize
  a request.

### 2. Thumbnail cache (memory + app-private files)

`AppState.thumbnails` maps card id to an app-private relative path; the fetch
logic is scheduled by `AppViewModel.loadThumbnails` and runs through
`ThumbnailLoader`.

- Per listing: at most **200** cards with thumbnail URLs are considered.
  Repeated URLs share one fetch; results are published in batches.
- Stored map capacity: **200** entries. References for cards outside the
  selected batch of candidates are dropped before loading the new listing.
- Files live under `filesDir/thumbs`, loaded by Coil from disk only — no network
  image request is issued by the UI.
- Concurrency: a shared dispatcher caps simultaneous native thumbnail fetches
  at **4**, including calls from the previous batch that have already entered
  JNI. When a listing is superseded or thumbnails are disabled, queued work
  is cancelled.
- **Disk eviction**: after each new thumbnail write, `core/src/image.rs`
  `evict_old_thumbnails` counts files in `thumbs/` and, when it exceeds
  **300**, deletes the oldest by modification time until back at the cap. This
  bounds the on-disk cache independently of the UI, so browsing many different
  listings cannot grow the directory without limit. Turning "Show thumbnails"
  off clears the whole directory explicitly and prevents an in-flight fetch
  from republishing an image that started before the clear.

### 3. Document cache (disk, user-configurable)

`data/DocumentCacheStoreImpl.kt` caches raw HTML for listings and details in
`filesDir/doc_cache`, so an already-opened page (including detail) reopens with
no network round-trip and works offline.

- Key: `SHA-256(cache format + url + sorted allowlist + plugin checksum + connection mode +
  relay url)`. The transport is bound in on purpose: markup supplied by a relay
  is replayed only while that same relay and mode are still selected. Switching
  to Direct or replacing the relay produces a new key, so bytes from an endpoint
  whose trust the user withdrew are fetched again instead of replayed. The
  manifest checksum binds markup to the parser that produced it, so re-importing
  a source with new selectors cannot replay stale HTML.
- Filenames are generated hex digests only; `fileFor` re-validates the 64-hex
  shape and the canonical path prefix, so no user string becomes a path and
  nothing escapes `filesDir`.
- Bound: **200 entries**, evicting the least-recently-modified file (mtime is
  refreshed on read, approximating LRU).
- Toggle: the "Offline cache" switch in Settings stores its flag in app-private
  SharedPreferences (on by default). Turning it off clears all cached pages.
- Security: only HTML returned by `native.fetchDocumentDecoded` — which has
  already passed the confirmed allowlist — is ever written. A cache hit starts
  no request, so there is no new host to authorize. Playback and download never
  consult this cache; they keep re-checking the allowlist per native range.

### 4. Favorites and history snapshots (disk)

`core/src/storage.rs:152-180` persists display payloads in
`favorite_cards.json` / `history_cards.json`.

- Capacity: **200 cards each**, keeping the most recent tail
  (`cards[len-200..]`).
- Lifetime: until removed by the user or overwritten by a newer save.
- Authority: the id sets (`favorites.json`, `watched.json`) remain the source of
  truth; these snapshot files are display data only.
- JSON writes are made to a unique app-private temporary file, synced and
  renamed into place. A write that fails before the rename leaves the
  previously published file intact. An abrupt power failure and directory metadata durability have
  not been tested; a process killed before cleanup can leave a temporary file.

### 5. Downloads (disk)

Completed media files are stored as `<safe-title>.mp4` under `filesDir` via
`core/src/download.rs`. Names are sanitized and path-checked by
`storage::confined_path`. Downloads build into a sibling `<safe-title>.mp4.part`
and are renamed onto the final name only on success, so a retry never destroys
a complete copy. A partial (`.part`) download resumes with a Range request; a
`.resume` sidecar records the URL digest, verified byte length, a strong
ETag, and the full length when the server reports it. A retry continues only
when the server confirms that ETag before appending or completing the partial
file. Older checkpoints without the total-length field restart from zero;
completed files remain available. A source without a strong ETag can
still be downloaded in one call; after an interruption it restarts at zero.
Every partial response must match the requested offset and the received byte
count. Removing a download also removes its partial file and checkpoint.
Since no server-side expiry applies, files persist until the user removes them.
Downloaded media links are direct and need no relay.

### 6. Request generation guards (staleness, not storage)

`loadGeneration` and `thumbGeneration` live in
`presentation/ListingStateHolder.kt` (`nextLoadGeneration`/`nextThumbGeneration`)
and are integer counters incremented on every new request. A response whose
generation no longer matches the current one is discarded. This prevents a slow earlier
response from overwriting newer list or thumbnail state after the user switched
tab, source, or page. This is a staleness rule rather than a size-bounded cache.

## Eviction summary

| Cache | Bound | Trigger | Lifetime |
| --- | --- | --- | --- |
| cardCache (memory) | 500 | LRU on insert | process |
| thumbnails (memory map) | 200 | retain only current candidates | until next list update |
| thumbnails (disk files) | 300 | evict oldest by mtime on write; clear on toggle-off | persistent until evicted |
| thumbnail fetch work | 200 candidates, 4 concurrent | deduplicate URLs and cancel superseded work | per listing |
| documents (disk, configurable) | 200 | LRU by mtime; clear on toggle-off | persistent until evicted |
| favorites/history (disk) | 200 each | keep most recent tail | until user removes |
| downloads (disk) | user-controlled | user removes | persistent |

## Design rules

1. Caches never grant capability. Every network request re-checks the confirmed
   host allowlist in the native core, regardless of cached state.
2. Bounds are fixed except the document cache, which the user may disable
   (clearing it); even then a long-lived install cannot grow without limit.
3. A refresh keeps the previous list visible and shows a thin progress bar; the
   view is not blanked while new data loads.
4. Stale asynchronous results are dropped by generation counters, so a slow
   response cannot resurrect an old tab or page.
