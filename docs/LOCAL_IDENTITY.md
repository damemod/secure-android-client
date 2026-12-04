<!-- coderabbit-ai-generated:v1 -->

# Local media identities

New listing cards are bound to the source ID and manifest checksum that produced them. Favorites, watched flags and history use the source ID together with the original card ID. Opening a saved card requires the same enabled, confirmed source manifest and at least one currently confirmed source domain. If a source is replaced or a record has no source provenance, the app does not send its ID to another source; find the item again in a confirmed source instead. A checksum identifies manifest content; it does not authenticate its publisher.

Offline downloads use a bounded hash of source ID, card ID and media URL as their app-private storage key. The title is display text, not a filename identity. The stored record contains the key, not the media URL; a changed URL can create another offline entry. Separate entries can have the same display title and can be removed independently. Existing title-based records retain their prior local lookup behavior.

All downloads and playback remain subject to the existing network allowlist, native path confinement, range validation and private storage checks. These identities do not grant any network or plugin capabilities.
