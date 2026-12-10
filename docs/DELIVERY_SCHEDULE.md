# Delivery schedule

A milestone-based plan for work already in the repository plus the remaining
follow-up. Ordered by the project priority: security > privacy > features >
polish. Dates are avoided deliberately; each milestone is gated by evidence, so
it can be replanned without changing its acceptance criteria. Status reflects
this tree only.

## Milestones

| # | Milestone | Status | Gate / evidence |
|---|---|---|---|
| M0 | Stop the credential leak | Done | Remote has no embedded token; single author identity in full history; tracked-file secret scan has no match. Recorded in [security audit](SECURITY_AUDIT.md). |
| M1 | Security audit report | Done | [Security audit](SECURITY_AUDIT.md) covers transport, parsing, storage, JNI, supply chain and accepted risk. |
| M2 | Core transport hardening | Done | ureq 3.6.0; fail-closed chunked decoding; public-IP resolver; bounded DNS slots; redirects and environment proxies disabled. Verified by `net::` tests (39 passed). |
| M3 | Host-free diagnostics | Done | Kotlin load path logs the exception code through logcat; native diagnostics keep only categories and status codes. |
| M4 | Release size and build flow | Done | Thin LTO + symbol stripping for the native library; preview tooling moved to debug; CI builds both variants and reports APK sizes. Profile syntax, fmt, clippy and workflow YAML verified locally. |
| M5 | Independent security gates | Enforced in CI | CodeQL (java-kotlin, manual build), `cargo audit --deny warnings --ignore RUSTSEC-2025-0057`, MobSF score gate, merged-manifest invariant check. |
| M6 | AI/agents boundary design | Done | [Assessment](AI_AGENTS_ASSESSMENT.md) defines constraints, opportunities, rejected proposals and staged introduction. No runtime capability is enabled. |
| M7 | Offline authoring assistant prototype | Next | Generates declarative manifests only; output must pass `plugin-check` unchanged; no host or network integration. |
| M8 | Device acceptance | Blocked on device | Lifecycle, multi-window, relay revocation, media continuation and real-source validation. See [roadmap](ROADMAP.md). |
| M9 | Durability and power-loss test | Blocked on device | Interrupted-write and restart behaviour for downloads and persistence. |
| M10 | Optional on-device suggestions | Deferred | Only after M7 and M8; bounded worker, opt-in, no remote call, measured memory and cancellation. |

## Gate policy

A milestone is complete only when its gate is met. CI passing proves build and
static properties; it does not prove on-device behaviour. Device-dependent
milestones remain open until a matching build is tested on a real device.

- **Code gates:** `cargo fmt --all -- --check`, `cargo clippy --all-targets
  --features jni-bridge -- -D warnings`, `cargo test`, the relay matrix and
  plugin-example checks, both APK assemblies, both manifest checks.
- **Security gates:** CodeQL, cargo-audit with the single documented advisory
  ignored, MobSF with a numeric score check.
- **Evidence:** each completed milestone points to a document or a gate in this
  table; no completion is claimed from narration alone.

## Sequencing and dependencies

```
M0 ── M1 ── M2 ── M3 ── M4 ── M5
                          │
                          └── M6 ── M7 ── M10
                                   │
M8 ── M9 ─────────────────────────┘
```

- M0–M6 are complete in this tree.
- M7 depends only on the completed offline authoring flow and can start without
  a device.
- M8/M9 require a device and a matching build; they gate M10 because any
  background/on-device work must be measured under real lifecycle conditions.
- M10 must not borrow the relay or become an automatic fallback for local rules.

## Next actions

1. Implement M7 as an offline tool with no host integration and add tests that
   feed generated manifests through `plugin-check`.
2. Update [project status](PROJECT_STATUS.md) with the evidence from each
   closed milestone; keep historical dates out of the current-state table.
3. Schedule device acceptance (M8/M9) when a device and a matching build are
   available; record results separately from static verification.
