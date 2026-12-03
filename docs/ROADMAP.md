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

### First-batch design contract items (deferred from design docs)
1. Remove `io.coil-kt.coil3:coil-network-okhttp` dependency from
   `app/build.gradle.kts`: image loading only uses local `File`, so the network
   component is unnecessary attack surface.
2. Consume `settings.quality` in the detail screen: currently the quality
   buttons only set selection state; `playSource` never filters sources by it.
   Wire quality -> source selection.
3. Add `PullToRefreshBox` to the home screen; `AppViewModel.refreshHome()` exists.

### Player controls
ExoPlayer default `useController=true` currently. Add speed/volume/brightness/
lock/quality controls using pure ExoPlayer APIs (no new dependencies).

### First-run onboarding (4 steps)
Welcome -> import source -> confirm domains -> done. Reuse the existing file
import and domain-confirmation flows.

## Done
- Offline download loop, domain/download hardening, persistence refactor.
- Plugin lifecycle: file import, serialised writes, checksum re-import confirm,
  feature-plugin enable, re-import dialog.
- Visual redesign: palettes (dynamic preserved), tactile buttons, card grid.
- Security gates: CodeQL (java-kotlin) + cargo-audit + MobSF workflows.
- CI build fixes: unsized write_json, download cap test, Theme.kt syntax,
  missing Compose imports.
