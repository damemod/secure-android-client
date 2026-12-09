# Host actions, data, and distribution boundaries

This document is the review surface for plugin rules, caching, networking, and
later distribution changes. Every new action must first register its initiator,
input, recipient, authorization, revocation, and failure behaviour. Merely
categorizing an item on a management screen grants no capability.

| Action | Who proposes, who executes | What may be read and sent | User control and failure semantics |
|---|---|---|---|
| Browse, search, detail | The site manifest supplies templates; the host builds the request and Rust validates it | The confirmed document domain of the current site; only this operation's query, page number, or item ID; a relay sees the target URL | Rejected sources, timeouts, or a transport generation switch do not publish stale results. Automatic fallback still checks strict mode; response scripts are never executed |
| Episodes, recommendations, queue | The source supplies stable in-site references; the host resolves clicks and continuation mode | Current detail, real item ID, current selection, content-blocking rules; opening a new item still goes through the same document or media gateway | Stop when a reference is missing, the source is invalid, or the item is blocked. A title cannot serve as playback or cross-source authorization |
| Playback, download | Executed by the host player or a download task | Only media hosts declared and confirmed by the source; the remote end sees media requests and timing. Offline playback borrows a verified read-only descriptor | Download admission and playback ranges each check permission independently. Cancellation cannot recall requests already sent or frames already decoded |
| Sort, filter, category mapping | A feature plugin supplies bounded configuration; the host computes against the current list | Display fields already provided; no network request | Toggles, installed instances, the page, and mount conditions decide whether it applies; original identifiers must not be changed and metadata must not be masked |
| Theme, layout, and configuration | The author declares known contributions; the host supplies validated native options, previews, and forms | Host styles and current page fields; no network or private file access | The user decides global/site selection. Manifest replacement does not inherit the replaced instance's binding; exit, permission, and privacy controls must not be obscured |
| Save, restore, or rebind | An explicit user action, executed by host-local storage | Favorites, legacy-library backups, identifiable installation identity | Restore cannot recreate old authorizations; unknown identities are never sent automatically to another site |

## Tag and author discovery

A site manifest may declare dedicated list endpoints for tags and authors. The
host only lets the user click fields already parsed from the current work, and
uses the confirmed site and transport authorization to request one page; when no
dedicated endpoint is declared the site's search is used. The target site
receives the selected name. Results are subject to content-blocking rules and
this lookup does not write search history. See the
[plugin specification](PLUGIN_SPEC.md#metadata-discovery-endpoints) for the full
field and compatibility contract.

## Sensitive-data inventory and observers

| Actual data | Location and observers | Residue and boundaries |
|---|---|---|
| Search terms, favorites, history, watched records, favorite tags, subscriptions | App-private JSON, SharedPreferences, or memory; the target site sees the keywords during a search | Records can infer browsing interests. Document requests in temporary sessions bypass the persistent cache; no claim is made that the process, device, or site cannot observe them |
| Documents, images, offline media, resume points, and indexes | Private directories; cache names are digests, while the original document and media remain readable bytes | Directory, capacity, and retention time determine exposure; a cache digest is not content encryption. Index cleanup must preserve already-open readers and in-use files |
| Installed manifests, domains, selectors, installation IDs, bindings, and recovery backups | App-private settings and the source registry; once exported by the user, data leaves that boundary | A successful restore keeps the original backup, which may contain old site information. A checksum matches content only; it cannot verify a publisher |
| Target URLs, query parameters, source, and relay address | The application and target server; with a relay, the relay can read the full target URL and content | HTTPS protects the transport link, but endpoints still see plaintext; relay upstream, logs, and retention are controlled by its operator. Automatic downgrade is refused |
| Errors and diagnostics | The CLI returns a restricted error code and allowed field paths; Android presents localized errors to the user | Status errors for documents, media probes, ranges, and image GETs keep only the HTTP status code; connection failures keep an operation category and strip the original URL, signature parameters, and server-provided status text. Raw errors, URLs, or response bodies must never enter logs, crash reports, or the UI; this static review is not proof that every on-device component logs nothing |

The threat model distinguishes other ordinary apps on the same device, passive
listeners, relay operators, and principals that can take over the app process or
read unlocked device data. Private directories and backup restrictions limit
casual reading; they do not defend against a principal that controls the
process. The current generic plugin interface accepts no account cookies,
signing private keys, or arbitrary authorization headers. AES, signature, and
key interfaces are not added at present; Base64 is used for encoding only. If
long-lived credentials are introduced later, first establish which fields must
be persisted, whether they are readable while locked, how to clear or re-login
when a Keystore key is invalidated, and the uninstall/reinstall and
backup/restore boundaries; only then decide the encryption scope.

## Future distribution design (manual import only is open)

Before automatic updates are enabled, the host must pin a trusted publisher and
channel and verify the full package digest, manifest version, monotonically
increasing release sequence, target platform, and expiry time. Installed
instances and user authorizations remain host-produced; an update package may
not declare them itself. Key rotation must be proven by the existing trust
chain; key loss follows a separate manual recovery. Revocation metadata must be
rollback-resistant: when offline or expired, keep the last approved version but
do not update silently. A new package must pass static import validation,
capability-difference confirmation, and atomic replacement; it must not reuse
old permissions or discard the original package on failure. Acceptance covers
tampering, old-version replay, key revocation, offline expiry, permission
expansion, storage write failure, and explicit recovery. Automatic rule
distribution is not enabled.

## Device release gate

App-level validation must cover the production UI, two-window behaviour,
background/rotation, real HTTPS sources and relays, media continuation,
permission revocation, and physical power loss. Parsing work limits cannot be
used to infer real-device memory peaks. Standalone JS/VM and cloud JS are
separate experiments: they may not borrow the relay and may not act as an
automatic fallback for local rules; if any execution exit, isolation, or
resource limit cannot be proven, the feature is not released.
