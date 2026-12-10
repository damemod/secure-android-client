# Project status and delivery index

Baseline: `c0d9ce0066e8dea62e21504ee1e9c7ebf72cc8b3`. This delivery contains the
cumulative source and added capabilities from the task-branch workspace.
Verification results, file digests, and package type are governed by the
verification notes in the delivery archive. Branch, date, test count, and
completion state in historical reports refer only to the version at the time
they were generated.

| Area | Current state | Entry point |
| --- | --- | --- |
| Plugin contract and development | Site and local presentation packages remain declarative; tag and author discovery entries plus offline samples were added this cycle | [Plugin specification](PLUGIN_SPEC.md), [manifests and samples](../examples/) |
| Detail and playback | Tags and authors open results in native detail; browsing results during portrait playback keeps the current player. Selecting another work opens its detail | [Host actions and privacy](HOST_ACTIONS_AND_PRIVACY.md), [native UI](../app/src/main/java/com/ygsandbox/secureclient/presentation/) |
| Network, privacy, and caching | Queries use the existing source authorization, HTTPS, and caps; caches and temporary sessions follow the existing rules | [Caching](CACHING.md), [host actions and privacy](HOST_ACTIONS_AND_PRIVACY.md) |
| Local media and library | Favorites, watched records, and downloads use their own source and content-identity semantics | [Identity conventions](LOCAL_IDENTITY.md) |
| Security review | Static review and verification gates; device behaviour remains separate | [Security audit](SECURITY_AUDIT.md) |
| AI/agent boundaries | Design only; no runtime capability is enabled | [Assessment](AI_AGENTS_ASSESSMENT.md) |
| Delivery plan | Milestone status with evidence gates | [Schedule](DELIVERY_SCHEDULE.md) |
| Verification and follow-up | Host automation, device acceptance, real-source integration, and release signing are tracked separately | [Handoff](HANDOFF.md), [roadmap](ROADMAP.md), [known issues](PITFALLS.md) |

## Extending this scenario to other plugin capabilities

A site plugin declares the entries and output structures it supports; the host
and the user decide when an action is triggered. When extending, first define
the input source, result type, authorization boundary, and legacy-plugin
fallback, then provide a minimal manifest, offline input samples, and positive
and negative verification. The tag and author samples show the path from one
declaration to a real Android list. The web mock contains fictional people and
works for interaction review; it does not run the plugin and does not prove that
a real site's responses match the contract.

Composite-page capabilities and their future design are in
[page composition](PAGE_COMPOSITION.md).

## Still to verify

- Verify tag and author navigation, back handling, lifecycle, and source
  switching during portrait playback on a real device.
- Check dedicated entries, ordinary search fallback, manifest upgrades, and
  sparse-data behaviour with approved real sites.
- The creator profile, extended profile window, and same-page flows in the web
  mock need a separate native contract and device acceptance; they remain design
  samples.
- Production release must use the existing signing, distribution channel, and
  acceptance process. The test APK in this delivery validates the current
  source and does not overwrite a production install.
