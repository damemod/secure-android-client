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





- A document key binds the exact URL, sorted allowlist, installed source instance, manifest checksum, relay endpoint, HTTPS-only flag, and actual transport reported by the native fetch. By default the selected mode is also bound. Auto checks its direct partition first and, when a relay is configured, its relay partition second; a successful response writes only to its actual partition. Explicit relay sharing permits reads across these partitions for the same endpoint and strictness. Empty installation identity and temporary sessions bypass persistent caching.



The new format cannot reopen entries from the earlier ambiguous Auto partition.

For a new network request, Auto tries the relay only after a single validated origin address refuses the TCP connection or is unreachable before TLS. HTTP, DNS, TLS, and response validation failures stop on the direct path, as do failures for multi-address origins. The selected relay can see the full target URL. This restriction does not remove already cached, authorized relay documents.




- Filenames are generated hex digests only; `fileFor` re-validates the 64-hex
  shape and the canonical path prefix, so no user string becomes a path and
  nothing escapes `filesDir`.




- Bounds: **200 entries and 64 MiB** after successful eviction; order by last access. A separate fetch timestamp drives per-operation freshness. All activities share the cache lock. A clear or a newer fetch of the same key invalidates the old write ticket. The host keeps at most 64 pending write tickets; losing a ticket does not discard the authorized response shown to its requester.


- Toggle: the "Offline cache" switch in Settings stores its flag in app-private
  SharedPreferences (on by default). Turning it off clears all cached pages.
- Security: only HTML returned by `native.fetchDocumentDecoded` — which has
  already passed the confirmed allowlist — is ever written. A cache hit starts
  no request, so there is no new host to authorize. Playback and download never
  consult this cache; they keep re-checking the allowlist per native range.





### 4. Favorites and history snapshots (disk)









The current favorite store, `favorite_library_v2.json`, atomically publishes tagged membership, display cards and unresolved legacy keys under one writer. If this file is absent the host reads the former combined library, then the legacy membership and snapshot pair when the combined library is absent. The first successful edit creates v2. A malformed v2 file stops the read; the host does not overwrite it by falling back to older data. The 200-entry cap counts unresolved keys and only denies additions; an existing over-cap library remains accessible. See [local media identities](LOCAL_IDENTITY.md) for recovery and downgrade behavior. History remains a separately bounded card store.

### Source registry recovery archives





Recovery saves the complete input before it publishes the selected sources. Before replacing the registry, it durably records the digests of the first archive and proposed registry. If recovery is interrupted after registry publication, the next load or save can finish the receipt only when both exact byte sequences match. This never reconstructs the registry or restores authorization. Once the receipt is durable, the pending record is disposable.

The first archive is `source-registry-recovery-backup.json`; its receipt is `source-registry-recovery-backup.sha256`. A later incident with different input can use `source-registry-recovery-backup-2.json` only after the first archive matches its receipt. Neither archive is overwritten, and byte-identical retries can reuse a slot. The two archives use at most 16 MiB. A third distinct input or a different first archive without a verified receipt requires manual assistance. Preserve the active registry, both archives, the pending record and any receipt before moving files. An old archive with no matching transaction record cannot be used to infer publication.



The active registry and recovery preview each accept at most 12 MiB, allowing an 8 MiB legacy registry to gain persistent installation IDs. Every record written by the app occupies at least 128 bytes, including its checksum. The preview also allows up to 4,096 shorter malformed rows, so a large array of tiny values cannot expand into an unbounded preview. The number 4,096 is not a limit on valid installed sources.







### 5. Downloads (disk)





New managed downloads are staged under `filesDir/offline-media` using the host storage key. After a complete response is verified they are renamed to unique generation names and published via the index. Legacy entries may still refer to title-based paths under `filesDir`. A retry never replaces an existing complete copy before publication.

 A partial (`.part`) download resumes with a Range request; a
`.resume` sidecar records the URL digest, verified byte length, a strong
ETag, and the full length when the server reports it. A retry continues only
when the server confirms that ETag before appending or completing the partial
file. Older checkpoints without the total-length field restart from zero;




completed files remain available. Without a strong ETag, only a single
complete response can be published. If the first 206 does not cover the
whole file, the client discards those bytes and tries one GET without a Range




header. This fallback requires a complete 200 with one Content-Length and no
Transfer-Encoding. Managed offline downloads can stream up to the existing
4 GiB library quota while preserving the 64 MiB free-space floor; unmanaged
callers retain the 16 MiB cap. Its bytes are written in bounded buffers.
A managed download also retries a too-large 200 that ignored Range as a single
complete GET, after the verified prefix has been preserved as a resumable
checkpoint. When a prefix exists, the retry builds a separate temporary file;
both the new payload and the original partial count toward the 4 GiB
`named_bytes` limit (`.mp4` and `.mp4.part` files). The `.resume` checkpoint
uses volume space and affects the 64 MiB free-space check, but does not
count toward the payload limit. Both payloads remain on disk until the fresh download is published successfully, after which the
prefix and checkpoint are removed. A failed fallback retains the previous
playable copy and the retryable checkpoint. Every partial response must match
the requested offset and the received byte count.






Removing a download also removes its partial file and checkpoint.









Playback and download Range reads can consume a 200 response immediately only with exactly one valid Content-Length, no Transfer-Encoding, and a complete body within the 16 MiB range-read cap. For a larger fixed-length 200, a managed download can retry as one complete streamed GET under the quota above; playback remains capped. A full response framed by transfer coding or connection close is rejected.



As an interim integrity restriction, document responses and media 206 responses with Transfer-Encoding are rejected, including valid chunked responses: the current decoder cannot reliably distinguish a complete chunked body from a truncated one. Such sources may fail to load or play until a bounded strict decoder is available. A rejected document does not trigger an Auto relay fallback.














A published replacement or eviction retires its old generation only after the new index is durable. Each active local player owns an independently opened read-only file session, so reads and seeks still work after replacement or removal. Leaving the player closes its session. On a cold start the core also removes abandoned player links from earlier versions and orphan generations. A busy replacement rejects a concurrent delete before touching the previous playable copy.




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
| documents (disk, configurable) | 200 entries and 64 MiB | freshness by fetch time; eviction by last access; clear on disable | temporary sessions bypass reads and writes |
| favorites | 200 for new insertions | atomic membership and display record; reject new entry at capacity | until explicitly removed |
| detail history | 50 in the host navigation history | append on successful allowed navigation | temporary sessions suppress writes |




| downloads (managed payloads on disk) | 4 GiB aggregate named media/partials; keep 64 MiB available | check before growth, no automatic eviction of playable media | persistent until removed |









## Temporary session

Settings can start or end a temporary session in this window. Changing modes revokes the window’s outstanding permits before issuing fresh ones. Document reads bypass persistent cache, thumbnails are suppressed, and search/history and playback progress are not recorded. Explicit favorites and offline downloads remain user choices. Existing data and other windows are not cleared. This setting does not anonymize network traffic.

## Design rules



1. Caches never grant capability. Every network request re-checks the confirmed
   host allowlist in the native core, regardless of cached state.








2. Bounds are fixed except the document cache, which the user may disable
   (clearing it); even then a long-lived install cannot grow without limit.

   Offline download admission is separate from the document cache. New writes keep named media and partial payloads in the private `offline-media` directory within 4 GiB and leave at least 64 MiB available on the volume. The old generation and verified prefix still count during replacement. A known response length is checked before extending the partial; unknown lengths are checked a range at a time. Low space pauses the download without evicting existing items. Delete an unwanted download or free device space, then retry. Older libraries above the limit remain readable and removable.

   The byte ceiling excludes legacy media outside this directory, cache files, metadata and unlinked player descriptors. Actual filesystem availability reflects their allocated blocks. The free-space check is an admission check, not an OS reservation; another process can consume space between the check and the write.




3. A refresh keeps the previous list visible and shows a thin progress bar; the
   view is not blanked while new data loads.
4. Stale asynchronous results are dropped by generation counters, so a slow
   response cannot resurrect an old tab or page.
