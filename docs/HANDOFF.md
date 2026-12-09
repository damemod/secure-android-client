# Handoff

State of the project and how to continue it. Written to survive a session
restart; read this together with [README.md](../README.md),
[docs/ROADMAP.md](ROADMAP.md), [docs/CACHING.md](CACHING.md), and
[docs/PLUGIN_SPEC.md](PLUGIN_SPEC.md).





## Current baseline and handoff

- PR #2 is merged in base commit `c0d9ce0066e8dea62e21504ee1e9c7ebf72cc8b3`. This delivery uses the working tree on the task branch `secure-plugin-architecture`. Consult [project status](PROJECT_STATUS.md) for implementation and observed validation. The local delivery archive is not evidence of GitHub publication.
- Android builds use JDK 17, Gradle 8.14, SDK 35 and an ARM64 JNI library built from the matching Rust sources. See README and the workflow for clean setup. Test APK signing and on-device acceptance are separate checks.
- Plugin contract, examples and policy are in [PLUGIN_SPEC.md](PLUGIN_SPEC.md), [examples](../examples/) and [HOST_ACTIONS_AND_PRIVACY.md](HOST_ACTIONS_AND_PRIVACY.md). Validate a manifest offline before using it against an approved source.
- Continue from [ROADMAP.md](ROADMAP.md), [CACHING.md](CACHING.md) and [LOCAL_IDENTITY.md](LOCAL_IDENTITY.md). Earlier experiment and delivery reports describe their own snapshots; the status document supersedes their dates, test counts and next steps.



## Invariants to preserve

- Caches never grant capability: every network request re-checks the confirmed
  host allowlist in the native core.
- No WebView, no site JavaScript, no telemetry, no advertising/analytics SDK.
- Minimal permissions (`INTERNET`, `ACCESS_NETWORK_STATE`) and TLS-only
  transport except the loopback relay.
- All user data stays in app-private storage; no path may escape `filesDir`.
- Code, docs, and commit messages stay technology-neutral: no site names,
  URLs, or adult terms.
