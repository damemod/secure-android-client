# Pitfalls and how they were found

Notes from building this client. Each entry records the symptom, the real
cause, and the fix, so the same class of bug is not reintroduced.

## Persistence

**Symptom**: "Save settings failed", "Import failed", and plugins/settings
vanishing after restart; the site allowlist stayed empty so every request was
refused.

**Cause**: `storage::confined_path` compared an un-normalized target path
against a canonicalized root. Android's `getFilesDir()` returns
`/data/user/0/<pkg>/files`, whose canonical form is `/data/data/<pkg>/files`.
On a first write the target file does not exist, so `canonicalize()` failed and
fell back to the un-normalized path — which did not share the canonical root
prefix. Every first write returned `Storage("path escaped root")`, so settings,
plugins, favorites, history and downloads never reached disk.

**Fix**: `confined_path` now rejects absolute/`..` paths lexically, then for an
existing root canonicalizes the nearest existing ancestor (using
`symlink_metadata` to detect a dangling symlink) and checks `starts_with` before
rebuilding the suffix. Red/green tests cover a symlinked root with a new file
and an escaping symlink.

**Lesson**: treat "path escaped root" on a first write as a normalization bug,
not a real traversal attempt. Verify with a symlinked root, not just plain paths.

## Concurrency and persistence

**Symptom**: rapid setting/plugin edits could lose updates or write a corrupt
JSON after a restart.

**Cause**: `writeIo` launched each write in its own coroutine with no ordering,
so two writes could interleave.

**Fix**: `writeDispatcher = Dispatchers.IO.limitedParallelism(1)` serializes all
persistence writes through one thread. Import/replace save synchronously inside
that dispatcher before updating state, so the UI never shows a success that is
not yet on disk.

## Network and relay

**Symptom**: configuring the relay address produced an empty page with no
error.

**Cause**: the preset relay URL already contained `?url=`, and
`build_relay_url` appended another `&url=<target>`, producing two `url`
parameters. The relay read the first (empty) one.

**Fix**: `build_relay_url` replaces any existing `url` parameter instead of
appending, so exactly one target is sent.

**Symptom**: detail pages returned HTTP 403 while the listing worked.

**Cause**: the error text `GET failed:` (direct) versus `relay GET failed:`
distinguishes the two paths; details were fetched directly and were blocked at
the edge. Media hosts themselves allow direct Range requests.

**Lesson**: read the error prefix to tell which transport produced a failure
before changing configuration.

## Streaming throughput

**Symptom**: playback barely moved on a high-latency link.

**Cause**: `SecureMediaDataSource.read()` issued one native Range request per
ExoPlayer read (tens of KB), so a second of playback meant dozens of round trips.
Downloads used a 1 MiB chunk, so a 30 MiB file needed ~33 sequential requests.

**Fix**: the data source prefetches 2 MiB per request and serves the rest from a
local buffer; downloads use an 8 MiB chunk (below the 16 MiB read cap).

## UI state

**Symptom**: switching tab/page blanked the list into a spinner, which read as
"the page was discarded".

**Cause**: `CardList` rendered a full-screen spinner whenever `isLoading` was
true, hiding existing cards.

**Fix**: keep the previous cards visible and show a thin top progress bar;
empty state is shown only when the list is empty and no load is in progress.

**Symptom**: a slow earlier response overwrote a newer list after the user
switched source or page.

**Fix**: `loadGeneration` / `thumbGeneration` counters; a response whose
generation no longer matches the current one is discarded.

## Rotation

**Symptom**: rotating the device interrupted playback and returned to the home
tab.

**Cause**: no `configChanges` in the manifest, so rotation recreated the
Activity and the Compose state holding the player.

**Fix**: declare `configChanges="orientation|screenSize|screenLayout|keyboardHidden|uiMode"`
so the Activity is not recreated; the player adds a fullscreen toggle that
changes `requestedOrientation` and restores `SCREEN_ORIENTATION_USER` on exit.

## Build and CI

- `build-mode: none` is invalid for compiled Kotlin in CodeQL; a manual build
  step (JDK + Android SDK + cargo-ndk + `assembleDebug`) is required before
  `analyze`.
- `cargo audit --deny warnings` failed on `fxhash` (RUSTSEC-2025-0057,
  unmaintained, no fixed release, transitive via html5ever). It is accepted with
  an explicit `--ignore` and a documented reason.
- Private repositories without GitHub Advanced Security reject CodeQL SARIF
  uploads; the repository must be public (or have GHAS) for code scanning.
- Local `cargo` from apt is too old for current dependencies (edition 2024); use
  rustup stable. The Android NDK is not available locally, so APK builds happen
  in CI.
- Kotlin compilation reports all unresolved references at once (it does not
  stop at the first), so a short error list means a short fix list.

## Tooling

- TLS to the git host is flaky in this environment (`GnuTLS recv error (-110)`,
  connection timeouts). Pushes use `http.version=HTTP/1.1` and retry up to
  eight times. Background push jobs can be killed with their parent shell, so
  foreground retry is more reliable.
- `git add -A` once staged a `core/target/` file that a background build removed
  mid-stage; build outputs are excluded via `.gitignore` and specific files are
  staged instead.
