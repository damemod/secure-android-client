# Handoff

State of the project and how to continue it. Written to survive a session
restart; read this together with [README.md](../README.md),
[docs/ROADMAP.md](ROADMAP.md), [docs/CACHING.md](CACHING.md), and
[docs/PLUGIN_SPEC.md](PLUGIN_SPEC.md).

## Repository and delivery

- Remote: `damemod/secure-android-client` (public). Work branch:
  `fix/network-hardening-and-kotlin-build`. PR #2 targets `main` (PR #1 was
  already merged to `main`).
- Commit identity: `damemod` / `damemod@users.noreply.github.com`, set with
  `git -c` per command (never written to global config).
- The credential for git push is read at push time by `/tmp/.dsh_askpass.sh`
  from a local notes file. It is never echoed or committed. On a fresh session
  this helper must be recreated; do not persist the token in the repo.
- Debug APK is a CI artifact (`debug-apk`) from the `core` workflow. It is
  downloaded with the GitHub API `/zip` endpoint; a raw
  `archive_download_url` request must drop the `Authorization` header on the
  Azure blob redirect or it returns 401. Delivered copies live under
  `/sdcard/Download/DSH-Go/`.
- Source plugins are delivered as plain-text manifests under the same folder;
  the user imports them from the app's plugin screen.

## Build notes

- One-shot push helper: `bash /root/workspace/.git-dsh-push.sh "<message>"` at
  the workspace level. It checks Rust fmt/clippy when Rust files changed,
  checks Kotlin brace balance, commits with the fixed identity, and retries
  push on TLS errors. Given flaky TLS, foreground retry is more reliable than
  a backgrounded job.
- Local machine has no Android NDK and cannot assemble an APK; CI is the source
  of truth for Kotlin/native compilation. `cargo fmt/clippy/test` can run
  locally with rustup stable.
- Never stage build outputs: `core/target/`, `.gradle/`, `app/build/` are
  ignored; stage changed files explicitly.

## What is done

- Rust core: domain allowlist with public-IP resolver, redirect disabled,
  TLS-only transport; zero-injection selector-based parser; confined local
  storage; resumable range downloader; bounded thumbnail cache with disk
  eviction; JNI surface. 45 unit tests + integration tests pass.
- Kotlin UI: Compose Clean Architecture (presentation/domain/data/core),
  home/search/saved/history/offline tabs, pull-to-refresh, detail with
  preferred-quality ordering, plugin import with domain confirmation and
  checksum re-import prompt, feature-plugin sort/filter, streaming and offline
  playback with rotation + fullscreen + speed/volume/brightness/lock controls,
  seven palettes plus dynamic color and eye-comfort mode.
- Localization: manual `LocaleHelper` (SharedPreferences-backed, applied in
  `attachBaseContext`, `Activity.recreate` on change), English + Simplified
  Chinese string resources, language selector in settings. No appcompat added.
  Pull-to-refresh uses a dedicated `isRefreshing` flag so detail/navigation
  loads do not trigger it; local-only tabs suppress the shared loading bar;
  player controls sit top-center to avoid overlapping the native controller.
- Persistence: all writes serialized on a single dispatcher; generation
  counters discard stale async results; first-write path normalization fixed.
- CI gates: `core` (fmt, clippy, test, cargo-ndk, assembleDebug), `security`
  (CodeQL java-kotlin with manual build + cargo-audit), and a MobSF workflow.
  All green on the current branch head; the repository is public so CodeQL
  uploads to code scanning.

## Architecture layout (current)

- `presentation/AppViewModel.kt` is now an orchestrator. Display snapshots and
  load/thumbnail generation counters live in `ListingStateHolder`; request
  policy is built by `BuildFetchOptions`; the confirmed-media-host intersection
  is the pure `ResolveAllowedHosts` function. Every network/media action still
  recomputes the allowlist per call, and the native core re-checks it per request.
- `presentation/UserMessage.kt` carries user-facing messages across the VM/UI
  boundary as resource ids (+ optional native detail); locale resolution
  happens only in the UI. The state/VM layer never embeds a language.
- Local-only features, no native/JNI surface change:
  `presentation/CardPresentation.kt` aggregates badge categories from the
  site-declared `cardBadge` selector (no title-initial fallback — that was text
  formatting, not content) and provides adaptive duration FILTER buckets
  (`CardDurationFilter`: <10 / 10–30 / ≥30 min) surfaced only when the current
  list actually has items in them; duration is a filter, never a category or
  an ordering. The detail screen shows an explicit empty state when a source
  declares no `relatedCard` selector (so an empty list is not mistaken for a
  broken view). Thumbnail `src` values from the parser are normalized against
  a confirmed domain before the native host check (relative URLs used to be
  rejected), without widening the allowlist.
- `presentation/FavoriteStatuses.kt` + `domain/store/FavoriteStatusStore` +
  `data/FavoriteStatusStore.kt` hold per-item collection status in app-private
  SharedPreferences; `domain/store/OnboardingStore` +
  `data/OnboardingStoreImpl.kt` hold the first-run flag;
  `domain/store/LayoutPrefsStore` + `data/LayoutPrefsStoreImpl.kt` hold the
  card-density UI preference.
- `presentation/OnboardingScreen.kt` is the four-page first-run flow; it is
  shown from `AppScreen` when `state.showOnboarding` is set.
- Offline document cache: `domain/store/DocumentCacheStore` +
  `data/DocumentCacheStoreImpl.kt` cache raw listing/detail HTML in
  `filesDir/doc_cache`, keyed by url + confirmed allowlist + plugin checksum.
  Transport is excluded so a relay fetch reopens over direct/offline. Wired in
  `data/ClientRepositoryImpl.loadHtml`; playback/download never use it. See
  [docs/CACHING.md](CACHING.md). Toggle and clear live in Settings.
- Detail navigation is optimistic: `AppViewModel.openDetail` renders a
  placeholder from the tapped card immediately and a `detailToken` discards a
  result after the view was closed or superseded. Card taps now feel instant.
- Tab switches use a directional `AnimatedContent` (short slide + fade); Home
  exposes a top-right density shortcut in addition to the Settings control.

## Open work / candidates

1. Merge PR #2 to `main` only after CI is green on the branch head. CodeRabbit
   is enabled on the PR; address its review findings before merging.
2. Further UI polish informed by reference apps remains subjective; security
   and privacy constraints must not be relaxed for it.

## Latest unverified change (next session: verify in CI, then APK)

Commit `7574eaf` (branch `fix/network-hardening-and-kotlin-build`) hardens the
resumable downloader and serializes ViewModel writes. Key decisions:

- `core/src/download.rs`: downloads now build into a sibling `.part` file and
  `rename` onto the final path only on success, so retrying a completed item can
  never delete the good copy before the replacement is fully written. The
  `.resume` sidecar now carries the first response's `ETag` alongside URL digest
  and byte length (`net::fetch_range` returns the ETag), so an origin swapping
  the resource under an unchanged URL/length restarts instead of being blessed
  as complete. A transport error after verified bytes saves the resume boundary
  before propagating, so a flaky origin no longer forces a restart from zero.
  `verify_file`/library records still target the final path and are unchanged.
- `AppViewModel.kt`: all local writes go through a single `write { }` helper that
  holds a `Mutex` across thread hops (including `withContext(Main)`). A
  `limitedParallelism(1)` dispatcher alone released its permit at `withContext`,
  letting a second writer overwrite a just-committed setting; the Mutex makes
  read → store → publish atomic. It is intentionally non-reentrant (no write
  body starts another write).

Static checks pass: balanced braces on every changed/new `.kt`; every
`R.string.*` reference is defined in both locales with identical key sets (189
keys each); `cargo fmt/clippy --features jni-bridge -D warnings` and `cargo test`
are green (52 + 4 + 4 tests); `footgun-scan` has no actionable hit. Kotlin
compilation has NOT been verified locally (no Android SDK/NDK); CI `core`
workflow is authoritative. After CI is green, download the `debug-apk` artifact
and deliver to `/sdcard/Download/DSH-Go/`.

Delivered example plugins (under `/sdcard/Download/DSH-Go/`):
`feature-sort-title.json` (sort extension point) and `feature-filter-tag.json`
(filter extension point). Both are declarative, execute no code, and touch no
network.

## Invariants to preserve

- Caches never grant capability: every network request re-checks the confirmed
  host allowlist in the native core.
- No WebView, no site JavaScript, no telemetry, no advertising/analytics SDK.
- Minimal permissions (`INTERNET`, `ACCESS_NETWORK_STATE`) and TLS-only
  transport except the loopback relay.
- All user data stays in app-private storage; no path may escape `filesDir`.
- Code, docs, and commit messages stay technology-neutral: no site names,
  URLs, or adult terms.
