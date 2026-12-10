# Security audit

Static review of the current source tree, build configuration and CI gates.
This is a point-in-time assessment of the shipped code paths, not a claim about
a specific device or a specific published binary. See
[host actions and privacy](HOST_ACTIONS_AND_PRIVACY.md) for the data-flow and
threat-model companion, and [known issues](PITFALLS.md) for accepted findings.

## Scope and method

| Surface | Evidence reviewed |
|---|---|
| Native transport | `core/src/net.rs`, `core/src/net/document_budget.rs`, `core/Cargo.toml` |
| Parsing and plugins | `core/src/parse.rs`, `core/src/plugin.rs`, `docs/PLUGIN_SPEC.md` |
| Local storage and downloads | `core/src/storage.rs`, `core/src/download.rs`, `core/src/offline.rs` |
| JNI boundary | `core/src/jni.rs`, `app/src/main/java/.../core/NativeBridge.kt` |
| Android surface | `app/src/main/AndroidManifest.xml`, `app/src/main/java/.../presentation/` |
| Supply chain and CI | `core/Cargo.lock`, `.github/workflows/*.yml`, `gradle.properties` |
| Repository hygiene | git remote configuration, full history author set, tracked-file secret scan |

Method: source review plus the same static gates CI runs. Runtime behaviour on
a real device and the security of third-party relay operators are outside this
review and are tracked as [device acceptance items](ROADMAP.md).

## Trust boundaries

1. **Host app ↔ native core.** The only crossing is a narrow JNI string API.
   Every entry is wrapped in `catch_unwind`; a panic is converted to a stable
   error string and never unwinds into the JVM.
2. **Native core ↔ network.** The core is the only socket owner. Every request
   re-checks the confirmed-host allowlist, including each media byte range.
   A cache hit never grants a capability.
3. **User data ↔ storage.** All records live under app-private directories;
   absolute paths, `..` segments and symlinks escaping the root are rejected.
4. **Plugin package ↔ host.** Manifests are validated and checksummed; a
   package declares selectors and layouts, never code. Re-import requires an
   explicit confirmation bound to the installation.

## Findings by area

### Transport — hardened

- HTTPS only; cleartext is refused except for the explicit loopback relay.
- Redirects are disabled so an upstream cannot bounce to an unapproved origin.
- Environment proxies are ignored; a relay must be an explicit user choice.
- The resolver keeps only public addresses, which bounds DNS-rebinding against
  loopback, link-local and private ranges. Document fetches use bounded DNS
  slots and a total time budget; a stuck lookup holds its slot until it returns,
  so a slow resolver degrades by capacity rather than silently widening access.
- Chunked document decoding is fail-closed: multiple gzip members without
  decoded output and incomplete fixed-length responses are rejected rather than
  partially accepted.

### Parsing and plugin execution — hardened

- HTML is parsed only through the fixed selector set declared by the manifest;
  site scripts are never executed and no WebView is present.
- Selector results are bounded, and oversized or malformed fields are dropped.
- No account cookies, signing keys or arbitrary authorization headers are
  accepted from a plugin.

### Local data and diagnostics — hardened

- Minimal permissions: `INTERNET` and `ACCESS_NETWORK_STATE` only.
- No telemetry, analytics, crash upload or advertising SDK.
- Diagnostics are host-free: status failures keep only the HTTP status code;
  connection failures keep an operation category and strip the original URL,
  signature parameters and server-provided status text. Raw errors, URLs and
  response bodies do not enter logs, crash reports or the UI.
- Native release builds strip symbol tables; public `#[no_mangle]` JNI exports
  remain resolvable. Panic strategy stays `unwind` because the JNI guard relies
  on it; changing it to `abort` would break the containment contract.

### Supply chain and repository — hardened

- The git remote contains no embedded credential. The full history has a single
  author identity, and a tracked-file scan for common token and private-key
  formats returned no match.
- Only download caches are restored in CI; compiled artifacts and executables
  are never restored, so a poisoned cache cannot execute code or hide a source
  change.
- Actions are pinned to immutable commit SHAs. Checkout uses
  `persist-credentials: false`.
- Release signing is opt-in through environment variables; CI without them
  produces an unsigned, fully optimized APK for verification rather than a
  partially signed one.

## Accepted risk

`fxhash 0.2.1` is flagged unmaintained by `RUSTSEC-2025-0057` with no fixed
release. It arrives transitively through `html5ever` via `selectors`. This is a
maintenance finding, not a known exploitable vulnerability in the parsing path.
The audit gate ignores this single advisory by ID with a documented reason; all
other warnings remain fatal (`cargo audit --deny warnings`). Re-evaluate if an
upstream fix appears or if the parsing dependency is replaced.

## Verification evidence

| Gate | Status |
|---|---|
| `cargo fmt --all -- --check` | pass |
| `cargo clippy --all-targets --features jni-bridge -- -D warnings` | pass |
| `cargo test --lib net::` | 39 passed, 0 failed |
| `cargo metadata` (profile + manifest parse) | pass |
| Workflow YAML parse | pass |
| `cargo audit --deny warnings --ignore RUSTSEC-2025-0057` | enforced in CI |
| CodeQL (java-kotlin, manual build) | enforced in CI |
| MobSF static scan with numeric score gate | enforced in CI |
| Merged-manifest invariant check (debug + release) | enforced in CI |
| Token / private-key pattern scan of tracked files | no match |

## Residual work

- Device acceptance: lifecycle, multi-window, relay revocation and media
  continuation are still open; static review cannot prove on-device behaviour.
- Independent durability test for downloads and persistence under power loss.
- Any future credential, scripting or remote-update feature requires a new
  review before release; the current boundaries do not automatically extend to
  them.
