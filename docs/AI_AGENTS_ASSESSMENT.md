# AI and agent capability assessment

A design evaluation, not an enabled feature. The current release contains no
model client, no remote inference call, no telemetry and no code-execution
surface. This document records where bounded assistance could fit without
changing the security model, and which proposals are rejected.

## Design constraints

Any capability must preserve the invariants in
[host actions and privacy](HOST_ACTIONS_AND_PRIVACY.md):

- The native core remains the only socket owner and re-checks every request
  against the confirmed-host allowlist.
- No site JavaScript, WebView or arbitrary plugin code runs in the host.
- User records stay in app-private storage; no telemetry leaves the device.
- Diagnostics are host-free. A model-facing error must not carry URLs, paths,
  signatures or server text.
- A feature is not released unless its isolation, exit and resource limits can
  be proven.

## Opportunities

### 1. Local plugin authoring assistant (recommended first)

**What:** an offline tool, not an app feature, that helps an author draft and
validate a declarative manifest from sample HTML/JSON. It emits a candidate
manifest plus a validation report from `plugin-check`; the host never consumes
its output directly.

**Why it fits:** it operates on files the author already owns, uses the same
offline validator as the documented authoring flow, and adds no runtime network
or code-execution surface. Model output is untrusted input and must pass the
existing schema, checksum and selector checks before it is usable.

**Boundary:** no host credentials, no live site fetch, no automatic install.
The tool runs on the author's machine; its suggestions are reviewable text.

### 2. On-device label and category suggestions (conditional)

**What:** suggest local-only labels for saved cards from existing titles and
the local category set, using an on-device model. No remote call.

**Why it fits:** output affects only local organization fields. The input is
already stored in app-private data, and the result would pass the same bounds
and sanitization as user-entered labels.

**Boundary:** must be opt-in, must run under a bounded worker with a fixed
memory ceiling and a cancel path, and must degrade to no suggestion if the
model is unavailable. It cannot drive network requests or change source grants.
Model inputs and outputs must not enter logs or diagnostics.

### 3. Diagnostic summarizer for maintainers (conditional)

**What:** turn host-free diagnostic codes into a human-readable explanation in
maintainer tooling, never in the app's telemetry path.

**Why it fits:** the app already produces only operation categories and status
codes; summarizing those codes preserves the host-free property.

**Boundary:** runs offline on exported, sanitized diagnostic codes. It must not
receive raw errors, URLs, response bodies or user records. No upload path.

## Rejected proposals

- **Remote inference from the app.** Adds a network destination outside the
  confirmed-host model and can leak user data. Rejected under the current
  transport and privacy contract.
- **Model-generated selectors executed against live pages.** Equivalent to
  untrusted code driving the network and parser; the declarative, bounded
  manifest contract exists precisely to avoid this. Rejected.
- **General-purpose agent with tool access inside the app.** Would require new
  capabilities (shell, file, network, plugin install) and new isolation proof.
  Rejected until a narrow, demonstrated gap exists and a separate review is
  completed.
- **Cloud JS / standalone VM as a fallback for local rules.** The existing
  release gate explicitly forbids borrowing the relay or acting as an automatic
  fallback when isolation or limits are unproven.

## Staged introduction

| Stage | Change | Exit criterion |
|---|---|---|
| 0 | Document boundaries (this file) | Review agrees on rejected proposals |
| 1 | Offline authoring assistant prototype | Generates only manifests that pass `plugin-check` unchanged; no host integration |
| 2 | Optional on-device label suggestions | Bounded worker, opt-in, no remote call, no logging of inputs/outputs |
| 3 | Maintainer diagnostic summarizer | Consumes only host-free codes; no new data leaves the device |

Each stage requires its own threat-model update before release. Stage 2 requires
device measurement of memory and cancellation; Stage 1 does not ship in the APK
and is therefore the lowest-risk starting point.
