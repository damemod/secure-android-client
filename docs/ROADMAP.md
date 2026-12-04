# Roadmap

Deferred work tracked here so it survives session restarts. Order reflects priority
(security > privacy > features > polish) unless an item is explicitly blocked.

## Pending

- Merge PR #2 and address review feedback (CodeRabbit is enabled on the PR);
  PR #1 is already merged to `main`.

## Done
- Localization (i18n): all user-facing literals in `presentation/` are resource
  backed through `stringResource(...)`; interpolations are parameterized. Both
  `res/values/strings.xml` and `res/values-zh/strings.xml` carry the same key set.
  The Settings language switcher (`system` / `English` / `简体中文`) persists to
  app-private storage and applies via `LocaleHelper` in `attachBaseContext` plus
  Activity recreation; no AppCompat dependency was added. ViewModel messages
  cross the UI boundary as `UserMessage` resource ids and resolve only in UI.
- First-run onboarding (4 steps): welcome -> import hint -> domain confirmation
  -> done, with horizontal slide/fade page transitions. The completion flag is
  stored in app-private SharedPreferences and shown only on first launch.
- ViewModel decomposition: `AppViewModel` is an orchestrator; display snapshots
  and generation counters moved to `ListingStateHolder`, request policy to
  `BuildFetchOptions`, and the confirmed-media-host intersection to the pure
  `ResolveAllowedHosts` function. Native core still re-checks every request.
- Local-only card categories (badge aggregation, no network), adaptive duration
  filters (<10 / 10–30 / ≥30 min, chips shown only for buckets present in the
  list), and per-item collection status (watching / planned / finished / shelved,
  app-private SharedPreferences) on the saved list. Status/category/duration
  filters are cleared on tab change so a hidden filter cannot silently narrow
  another list.
- Adaptive navigation: the offline library is a primary destination. A side
  rail replaces the bottom bar on wide screens. Search starts from Home's
  toolbar and submits only when the user acts. Returning from Search retains
  Home's page. Only the active destination is composed.
- Offline download loop, domain/download hardening, persistence refactor.
- Plugin lifecycle: file import, serialised writes, checksum re-import confirm,
  feature-plugin enable, re-import dialog.
- Visual redesign: palettes (dynamic preserved), tactile buttons, card grid.
- Security gates: CodeQL (java-kotlin, manual build) + cargo-audit + MobSF workflows.
- CI build fixes: unsized write_json, download cap test, Theme.kt syntax,
  missing Compose imports, build-mode:none for compiled Kotlin.
- First-batch design items: removed coil-network-okhttp; detail screen orders
  sources by preferred quality; home has PullToRefreshBox.
- Player controls: speed, volume, brightness, lock, fullscreen/rotation; rotation
  no longer recreates the Activity.
- Usability: refresh keeps the previous list visible with a thin progress bar;
  prefetch 2 MiB per read and 8 MiB download chunks for high-latency links.
- Caching: bounded memory/disk caches with eviction and staleness guards; see
  [docs/CACHING.md](CACHING.md).
