# Roadmap

Deferred work tracked here so it survives session restarts. Order reflects priority
(security > privacy > features > polish) unless an item is explicitly blocked.





## Pending





### Declarative plugin rollout

The cumulative implementation now includes a user-selected HTTPS-only document relay, shared source/policy revocation, bounded document DNS and I/O, actual-route cache partitioning, opt-in global/source presentation bindings, host-rendered configuration for supported contributions, offline manifest tools with generated examples, and an in-app recovery preview for invalid plugin registries. The host action and data boundaries are catalogued in [HOST_ACTIONS_AND_PRIVACY.md](HOST_ACTIONS_AND_PRIVACY.md). Managed offline downloads have a named-payload ceiling and a minimum remaining free-space check. On-device verification still requires a matching app build, approved source and relay, real system lifecycle transitions, and an independent durability test.



- [x] M0/M1 media safety: bounded Range requests, complete response detection, and verified resume checkpoints.




- [x] P0 host implementation: the process registry issues and revokes grants for a specific installation. Reimported legacy sources require consent. Device recovery and multi-window acceptance remain below.


- [ ] P0 / device verification: restart and interrupted-write behavior on Android; concurrent UI owners cannot issue a stale permit.




- [x] P1 host implementation: atomic favorite membership and cards, bounded document cache, resource-scoped download queue, generation-based publication, player file leases and typed media failures.










- [x] Source category IDs, page-scoped local features, previewable layout/theme packages, temporary browsing and the offline fixture diagnostic are implemented.
- [ ] M5: measure device rendering, app restarts, concurrent playback and power loss; verify the intended release signature and distribution build.


- [x] Q2a: opt-in manual episode selection in HTML and JSON detail and playback.




- [x] Q2b–Q4 host implementation: typed recommendations, episode groups, bounded continuation rules, draggable queues and explicit save/restore bound to the installation.
- [ ] Validate real listing/detail pairs before enabling cross-page media reuse; the sample evaluation and memory cache prototype do not enable it in the app. Isolated script execution remains conditional on a demonstrated gap in declarative extraction.











- PR #2 is merged into the baseline; validate and deliver changes on the current task branch.







- [x] Metadata discovery template: optional site tag/author endpoints, fallback to search, bounded native results and a reproducible sample manifest and fixtures. See [Plugin specification](PLUGIN_SPEC.md#metadata-discovery-endpoints).
- [ ] Device acceptance: verify detail and portrait player discovery with an approved live source, including back navigation, player continuity, request denial after source changes, and search fallback.
- [ ] Generalize only demonstrated, bounded actions. Custom workflows, pagination of the discovery view and author IDs beyond the existing display fields are separate design work.





### Cumulative delivery follow-up verification

- [ ] Measure system-bar contrast in API 35 light mode on device; handle the
      existing debug lint for Media3 opt-in and Compose resource access separately.
- [ ] Add lossless recovery and migration cases for legacy source save order,
      legacy selectors, and over-limit watched data.
- [ ] Evaluate large-file and chunked-playback compatibility while keeping full
      response validation.
- [ ] For page composition, verify same-site multi-column layouts first, then
      assess cross-source columns explicitly bound by the user. See
      [page composition](PAGE_COMPOSITION.md).

## Done

- Security audit: static review of transport, parsing, storage, JNI, supply
  chain and repository hygiene, with accepted risk and verification evidence;
  see [security audit](SECURITY_AUDIT.md).
- AI/agents boundary design: constraints, opportunities, rejected proposals and
  staged introduction, with no runtime capability enabled; see
  [AI/agents assessment](AI_AGENTS_ASSESSMENT.md).
- Milestone-based delivery plan with evidence gates; see
  [delivery schedule](DELIVERY_SCHEDULE.md).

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
