# Secure Android Client

A local-first Android client for browsing and playing media from user-supplied
sources. The design priority order is **security → privacy → features → polish**.
There is no telemetry, no account, no advertising SDK, and no WebView or
JavaScript execution anywhere in the app.

## Architecture

```
app/ (Kotlin, Jetpack Compose)      presentation / domain / data / core bridge
  ├─ presentation/                  AppState, ViewModel, screens, theme
  ├─ domain/                        models, repository interfaces, use cases
  ├─ data/                          repository implementation, settings codec
  └─ core/                          JNI bridge, media data source, storage access
core/ (Rust, cdylib + JNI)          the only component that opens a socket
  ├─ net.rs                         allowlisted HTTP, public-IP resolver, relay
  ├─ parse.rs                       zero-injection whitelist parser (scraper)
  ├─ plugin.rs                      manifest validation, checksum
  ├─ storage.rs                     confined local persistence
  ├─ download.rs                    resumable range downloader
  └─ jni.rs                         exported JNI surface
```

Kotlin owns UI and state; Rust owns all network I/O, parsing, persistence, and
path checks. The two meet through a narrow JNI surface (`NativeBridge.kt`).

## Security model

- **Domain allowlist**: every request is checked against hosts the user
  explicitly confirmed for the active source. The native core re-checks on
  every request, including every media byte range.
- **Zero-injection parsing**: HTML is parsed only through a fixed set of CSS
  selectors declared by the source manifest. No site script is ever executed.
- **Path confinement**: all local paths are resolved under `filesDir`; absolute
  paths, `..` segments, and symlinks escaping the root are rejected.
- **Transport**: TLS only (cleartext disabled except the loopback relay), a
  resolver that pins connections to public IPs (DNS-rebinding defense), and
  redirects disabled so an upstream cannot bounce to an unapproved origin.
- **Minimal permissions**: only `INTERNET` and `ACCESS_NETWORK_STATE`.
- **No telemetry**: no analytics, crash upload, or background reporting. All
  data stays in app-private storage.

## Features

- Home search, saved items, history and offline library. Home has local filters
  for title, category and duration; keyword blocking is managed in Settings.
- Source (plugin) import from a local file, with domain confirmation and
  checksum-protected re-import. [Example plugins](docs/PLUGIN_SPEC.md#try-the-examples)
  include local sorting and filtering rules.
- Detail view with preferred-quality ordering, related items, favorite and
  watched state.
- Streaming playback through an allowlist-checked data source, with speed,
  volume, brightness, lock, fullscreen/rotation, and a sleep timer.
  Optional local playback position saving is off by default and can be cleared
  in player options. Portrait playback can show related titles from the source.
- Resumable offline downloads into app-private storage. Saved cards and
  downloads use [source-aware local identities](docs/LOCAL_IDENTITY.md).
- Material 3 theming: system/light/dark, seven accent palettes (wallpaper
  dynamic color preserved on Android 12+), and an eye-comfort warm variant.





## Extending plugins

Start with the [plugin specification](docs/PLUGIN_SPEC.md). The [metadata discovery sample](examples/plugins/metadata-discovery.json) shows how to map tags and authors to approved source listings; its response fixtures run locally with `plugin-check`. See [current progress and validation](docs/PROJECT_STATUS.md) for the delivery scope, historical notes, and outstanding device checks.

## Building

The native library is built with `cargo-ndk` and consumed by the Android app.
CI on Ubuntu builds both variants and publishes them as the `apks` workflow
artifact. The release variant is the distributed one: full-mode R8 and resource
shrinking trim dexes and resources, while the native library uses Thin LTO and
symbol stripping. Its size is printed in the CI log on every run.

```
# CI-equivalent native build (run from the repository root)
rustup target add aarch64-linux-android
cargo install cargo-ndk --locked
(cd core && cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release --features jni-bridge)

# APKs; JDK 17 and Android SDK platform 35 are required
./gradlew assembleDebug assembleRelease
```

The debug variant keeps preview tooling and no signing requirement. The release
variant is minified, shrinks resources and only signs when the signing
environment variables (`RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`,
`RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`) are present; otherwise the CI
build produces an unsigned but fully optimized APK for verification.

Beyond the APK build, CI performs Rust fmt/clippy/test, the relay matrix,
plugin-example checks, CodeQL (java-kotlin), cargo-audit, and a MobSF static
scan. No local Android NDK is required to produce an APK; the hosted runner
supplies the SDK and NDK.

Plugin manifest format and selector keys: see [docs/PLUGIN_SPEC.md](docs/PLUGIN_SPEC.md).
Caching and eviction rules: see [docs/CACHING.md](docs/CACHING.md).
Security review: see [docs/SECURITY_AUDIT.md](docs/SECURITY_AUDIT.md).
AI/agent boundaries: see [docs/AI_AGENTS_ASSESSMENT.md](docs/AI_AGENTS_ASSESSMENT.md).
Milestone status: see [docs/DELIVERY_SCHEDULE.md](docs/DELIVERY_SCHEDULE.md).
Deferred work: see [docs/ROADMAP.md](docs/ROADMAP.md).
Known pitfalls and handoff notes: see [docs/PITFALLS.md](docs/PITFALLS.md) and
[docs/HANDOFF.md](docs/HANDOFF.md).
