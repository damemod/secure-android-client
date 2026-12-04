<!-- coderabbit-ai-generated:v1 -->

# Architecture and security design

Baseline: GitHub main at `c0d9ce0` (merged PR #2). This design keeps the existing security and privacy guarantees in [README](../README.md#security-model), [plugin runtime guarantees](PLUGIN_SPEC.md#runtime-guarantees) and [local identity rules](LOCAL_IDENTITY.md).

## Module interfaces

| Module | Interface and ownership | Verification at the seam |
| --- | --- | --- |
| Compose and ViewModel | User actions and UI state. Display the selected manifest and obtain confirmation; local rules, saved items and playback progress stay local. | Test state transitions, source changes and offline actions without hitting the network. |
| Source operations (repository and domain) | Browse, search, open detail and request media for the intended source. Derive the allowed hosts from the confirmed source and bind cached results to manifest identity and transport. | Test current source, permission, replacement and cache decisions through their outcomes. |
| JNI adapter | Convert data and errors between Kotlin and Rust. Preserve the existing request and response formats. | Test result encoding, range conversion and failure handling without a device. |
| Native transport | Execute allowlisted document, image and media requests. Own exact host checks, destination resolution, TLS, route, response size and I/O budgets. | Test the shared transport policy and each response contract. |
| Native parsing and storage | Return bounded plain data from declarative rules. Persist it under app-private paths and publish complete downloads atomically. | Test accepted and rejected data, path confinement and resume integrity through public operations. |

## First implementation: put transport policy in one place

Both network routes need the same proxy, redirect and connection policy. Keep separate connection pools and resolvers: direct connections are HTTPS only; an explicitly configured relay can use HTTP only on loopback, and remote relay DNS must still resolve to public addresses. Keep TLS verification enabled. Before route selection, validate the target even when the selected route is a relay. Third-party relays can see the target, and the client cannot enforce the relay's own upstream behavior.

Use a shared agent builder for the common settings and explicit request deadlines for each workload. Documents, thumbnails and metadata have a 20-second I/O budget per attempt; playback and download ranges have 60 seconds to allow larger chunks on slower links. The TCP connection timeout stays at 10 seconds. The client cannot interrupt blocking system DNS; fallback in Auto can start a second attempt. A timed-out document must not be cached, and a timed-out download range must not be saved as complete. A slow range can now time out even if it is still making progress; the existing download checkpoint and retry rules remain in effect.

Use safe error reasons at the transport seam. Keep the request operation and HTTP status, but do not return request URLs, query strings, or arbitrary transport messages across JNI. Keep the existing localized network-failure categories.

## Next architecture steps

1. Consolidate source authorization in one module. Today the repository, ViewModel, card lookup and shortcut actions each read parts of the approval state. An operation should take the source ID, manifest checksum and intended action, and get only the hosts it can use. Test two sources sharing a host, replacement under the same ID, source removal and stale UI actions. Design persisted grant changes and migration before altering existing approvals.
2. Make cancellation explicit across JNI. Existing coroutine cancellation suppresses stale UI updates, but blocking native I/O and long-running downloads can outlive those jobs. Define when revocation prevents further ranges and how playback/download cancellation keeps verified local state. Test behavior before changing the JNI interface.
3. Keep list presentation as an in-process module. Group blocking, feature rules and sorting behind one list interface; keep it independent of source authorization and network/cache policy. Do not add an adapter until there is a second caller or implementation with distinct needs.