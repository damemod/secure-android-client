# P0 same-site playback fixtures

## Baseline and boundaries

- Initial HEAD of the isolated sandbox:
  `c0d9ce0066e8dea62e21504ee1e9c7ebf72cc8b3`, matching the task's remote main;
  the initial worktree was clean. This commit is the baseline and no uncommitted
  content from the main task was assumed visible.
- Readable references: [plugin specification](../../../../docs/PLUGIN_SPEC.md),
  [caching specification](../../../../docs/CACHING.md),
  [Rust CI commands](../../../../.github/workflows/core.yml),
  [JSON example](../../../../examples/plugins/json-site-template.json), and the
  current Rust importer/parser. The repository has no `knowledge-base/`, and
  this sandbox had no readable connection knowledge file or separately supplied
  P1–P3 specification. Python was available at startup; Cargo/Rust and Java were
  not on PATH, so Rust host test tooling was installed for this task. There is
  no Android or end-to-end playback verification here.
- The current schema 1 accepts only `home`, `search`, and `detail`. Tags and
  authors currently run ordinary source search; dedicated endpoints do not
  exist. `current/manifest.json` is a manifest verifiable offline, disabled by
  default after import and with no domain authorization. `candidate/` and
  `scenarios.json` are test data and must not be imported as manifests.
  Candidate fields, request kinds, and test-gate names do not define a
  production protocol.
- There is one fictional source, `com.example.playback-fixture`. Documents and
  media use two reserved domains so browsing and media authorization can be
  simulated separately; neither domain is contacted. A cross-source marker is
  only invalid input and does not install a second source.

## Reusable inputs

P1 selects responses from [scenarios.json](scenarios.json) per case. Paths are
relative to this directory and `status` defaults to 200. Keys in the table below
are response-variant names; matching an actual request uses the current source
and `kind`, `workId`/`anchorId` or `query`, `page`, and the same parameters may
map to different variants by call index within a test. Work IDs for A/B come
from the listing and request paths; the current parser also derives a detail ID
from the media filename, so neither that value nor a title may be used as a work
reference.

| Work | Work ID | Title | Tag | Author |
| --- | --- | --- | --- | --- |
| A | `work-a` | Amber Skies | Clouds | Ada Vale |
| B | `work-b` | Blue Tides | Oceans | Bo Reed |

P1 binds A's context with the source ID and checksum obtained from the actual
import; it does not trust a source ID supplied by a response. A valid candidate's
`data.items[]` carries only the source ID, in-site work ID, and display title,
with no authorization information or playable address. The candidate adapter
accepts only in-site IDs belonging to A's source; B must be opened through the
same source's detail path. External URLs, same-host URLs, and paths are not
valid IDs in this fixture. Required fields in candidate missing-field samples
are the fixture's `sourceId`, `id`, and `title`.

## Scenarios and expectations

| Input / action | Expectation |
| --- | --- |
| `home` → `detail-a` / `detail-b` | The current parser leaves two cards; duplicate IDs are merged and rows missing required fields are dropped. Detail title, author, tag, and media path distinguish A from B. |
| `detail-a` → click the tag in the same response → `legacy-search` | The current parser obtains a "Blue Tides" title tag rather than a B reference; the existing same-site search uses that title to find B. The current player closes the playback target after successfully starting the legacy search; P3 tests the legacy button against the baseline and separately asserts that the independent recommendation entry keeps A. |
| No click while A plays; open explicitly, then select `rec-a` | No independent recommendation request before opening; after opening, exactly one recommendation request anchored on A, A keeps playing, and no automatic detail or playback call occurs. |
| `rec-empty` / `rec-failure` | Empty state and request failure respectively; keep A and do not backfill through search or legacy tags. |
| `rec-duplicate` / `rec-missing` / `rec-out-of-scope` | Duplicate B is shown at most once; missing fields or invalid references are not shown and trigger neither detail nor playback. |
| Click B → `detail-b` → go back | Only B's detail loads; return to A's playback session keeping identity and progress, without rebuilding the media request. |
| Explicit play on B's detail page | Keep A until independent authorization succeeds; switch to B only after authorization passes. Detail success, back navigation, and empty/failed responses alone never switch playback. |
| Tag Oceans, author Bo Reed: dedicated endpoints declared | Use `tag-specific` / `author-specific` respectively; replacing them with the matching `*-empty` or `*-failure` still does not trigger a fallback search. |
| Tag/author dedicated endpoints not declared | Use `tag-search` / `author-search` respectively; if same-site search is also unavailable, no request is made. Dedicated endpoint paths are candidates; the current manifest covers only the search input after a miss. |

## P3 ordering control and observation points

Intercept requests in the test double and give each `(kind, parameters, call
index)` its own wait/release signal. Record the call key when a request starts;
the test may release a success response, release a failure, or cancel.
Recommendations, detail, search, playback authorization, and cache commits are
controlled separately and do not share delays or a FIFO. To test a commit race,
place an additional gate after a response is returned but before the write is
attempted. Record events for request start, response return, cache commit or
discard, UI publication, authorization result, and new playback creation;
compare cache snapshots and playback session IDs. The following orders are what
P3 should execute, not P0 results:

| Check | Order and assertions |
| --- | --- |
| Late old response | Suspend the first `rec-a`, close and reopen; release the second `rec-empty` first, then the first. Keep the new empty result and publish no old B. |
| Revocation / commit | Once revoke the current browsing authorization before the `rec-a` response returns; once return the response first, then revoke and release at the commit gate. Verify no result is published, no new cache write occurs, and no later detail/playback request is issued; independently verify an old snapshot cannot bypass revocation. `detail-b` may be suspended the same way for B's detail load. |
| Playback authorization | Open B's detail and suspend B's playback authorization; revoke media authorization before release, and verify release cannot create B playback. Run an authorized control separately. |
| Process recreation | Destroy the original instance once while a request is suspended and once after a candidate cache exists, then create a new instance with persisted state. With no new gesture, the deltas for recommendation, B detail, and B playback requests are zero; late callbacks do not enter the new instance. Only a fresh manual open may request again. |
| Current entry budget / negative regression | Clear fixture events and count: each explicit cold recommendation open adds 1 recommendation and 0 detail/search/new-playback requests; clicking B adds at most 1 detail and 0 new playback; going back issues no request. Test legacy title search, tag/author routing, and rejection records separately. Do not count A's normal media continuation as new playback. These counts are fixture assertions; P3 must still measure actual cost and negative regression through the current entry. |

## Local re-run

Run from the repository root. The first run needs Cargo's locked dependencies;
after they are cached it can run offline. None of the checks below contacts a
fixture source or media address.

| Actual command | Result |
| --- | --- |
| `cargo test --locked --manifest-path core/Cargo.toml --test playback_p0_fixtures --test example_plugins --test request_compatibility` | 13 passed: 2 fixture, 4 existing example, 7 request-compatibility tests. |
| `cargo test --locked --offline --manifest-path core/Cargo.toml` | 101 passed, including the cases above. |
| `cargo test --locked --offline --manifest-path core/Cargo.toml --features jni-bridge jni::tests::` | 1 targeted JNI test passed. |
| `cargo fmt --manifest-path core/Cargo.toml --all -- --check` | Passed. |
| `cargo clippy --locked --manifest-path core/Cargo.toml --all-targets --features jni-bridge -- -D warnings` | Passed. |
| `python3 core/tests/fixtures/playback_p0/check_catalog.py` | Structural check passed for 12 JSON documents and 18 request/response file mappings. |

The current Rust tests execute only supported import and parsing. Candidate
checks verify fixture structure and route references only; they do not verify
runtime behaviour for independent recommendations, dedicated tag/author
endpoints, or races.
