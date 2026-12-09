

# Local media identities

New listing cards are bound to the source ID and manifest checksum that produced them. Favorites, watched flags and history use the source ID together with the original card ID. Opening a saved card requires the same enabled, confirmed source manifest and at least one currently confirmed source domain. If a source is replaced or a record has no source provenance, the app does not send its ID to another source; find the item again in a confirmed source instead. A checksum identifies manifest content; it does not authenticate its publisher.





### Favorite migration

Favorites tag both unbound and source-scoped identities. The source length counts UTF-16 code units in Android and Rust. An older key that could represent either kind of identity appears under **Saved items to identify**. The host does not infer ownership from the number of snapshots. Choose the source item, keep the full key as a source-less ID, or remove the unresolved membership. Resolving works without a snapshot. Only a matching, unique snapshot is attached to the chosen identity; without one, the item is listed under **Saved items without details**. Resolving membership grants no source permission.









The original files remain untouched. The first edit writes a separate v2 file. On downgrade, older releases see their former data; changes made there after v2 exists are not merged into v2 on upgrade. Preserve both versions when backing up or restoring. The v2 migration applies to favorite membership and display snapshots. History retains the stored cards and de-duplicates future visits by the exact source and card IDs. Records already merged in an earlier release cannot be reconstructed.

### Watched marks and collection labels

Watched marks and collection status labels each migrate into their own versioned file on first read. The original watched file and Android preferences remain untouched. Plain legacy IDs keep their marks, and ambiguous keys stay inactive until you resolve them. **Saved** lists these unresolved records even when there are no favorites. Resolve or discard each mark independently. A conflicting destination label prevents reassignment; both labels are preserved. A read or publication failure does not authorize falling back to an older store. As with favorites, older versions see the original data on downgrade and later edits there do not merge into v2.





Offline downloads use a bounded hash of source ID, card ID and media URL as their app-private storage key. The title is display text, not a filename identity. The stored record contains the key, not the media URL; a changed URL can create another offline entry. Separate entries can have the same display title and can be removed independently. Existing title-based records retain their prior local lookup behavior.



All downloads and playback remain subject to the existing network allowlist, native path confinement, range validation and private storage checks. These identities do not grant any network or plugin capabilities.
