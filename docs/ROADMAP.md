# Roadmap

Deferred work tracked here so it survives session restarts. Order reflects priority
(security > privacy > features > polish) unless an item is explicitly blocked.

## Pending

### Localization (i18n) — requested in session 2026-12-03
Current state: **not implemented**. `app/src/main/res` has only `values/` with no
`strings.xml`; every UI string is hard-coded English in Compose sources (e.g.
`Screens.kt`: `"Nothing here yet"`, `"Add source"`, `"Previous"`, `"Next"`,
`"Search titles"`, `"Saved"`, `"History"`, `"Offline library"`).

Scope:
1. Extract all user-facing literals from `presentation/Screens.kt`,
   `presentation/PlayerScreen.kt`, `presentation/AppScreen.kt`,
   `presentation/components/*`, and ViewModel message/effect strings into
   `res/values/strings.xml` via `stringResource(...)`; parameterize interpolations
   (`"Page $page"` -> `<string name="page">Page %1$d</string>`).
2. Add `res/values-zh/strings.xml` with the full Chinese translation.
3. Add an in-app language switcher in Settings (`系统 / 简体中文 / English`),
   persisted in `Settings`, applied with `AppCompatDelegate.setApplicationLocales`
   (or `LocaleManagerCompat`); recreate Activity on change.
4. Keep strings technology-neutral (no site names/URLs/adult terms), consistent
   with the repository's commit/docs policy.
5. Verify both locales render without truncation on narrow screens.

### First-run onboarding (4 steps)
Welcome -> import source -> confirm domains -> done. Reuse the existing file
import and domain-confirmation flows.

## Done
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
