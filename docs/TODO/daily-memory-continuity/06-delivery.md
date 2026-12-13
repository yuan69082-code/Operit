# 06: Preview, migration, recovery and delivery

All six implementation checkpoints have source-level reviews; final combined Android
compilation/tests and deployment are pending. Earlier builds do not validate these edits.

Read-only settings provide scoped activation/pause, time/importance/protection filters,
source detail, associations, history, unfinished cards, pool and migration previews.
The old automatic writer remains retired while new collection is paused. Existing
internal-state validation is reused; it has not been redesigned.

Legacy local and manifest-verified OB imports stage raw fields before adoption. Stable
origin/content IDs, bounded fragments and publication receipts make restarts idempotent.
Unknown fields and old relation metadata are preserved, with mappings to formal UUIDs;
those historical relations require the assistant to verify endpoints before adopting
current links. They are not permission to overwrite personality/relationships. Local
source stores stay intact; OB packages are retained as inert chunks in encrypted backups.
Non-memory document nodes stay in the original document library, not silently converted.

Migration original/metadata/mapping fragments also synchronize, with separate progress
from formal text. Missing fragments remain explicit. Imported sources are not collected
as today's experiences on either phone, and imports do not increase interaction days.

Memory protocol 2 keeps the user-selected device for the bound subject in the
server database. Chat protocol 2 is unchanged. Upgrading from the automatic
lease protocol starts unassigned. Only an explicit selection or release changes
the device. Network loss, pause and server restart keep that choice.

Status renews a 90-second proof only for the chosen device. Each mutation
checks its generation and token. A turn retains a fingerprint of its original
assignment, so a delayed reply cannot borrow a newer selection. Restoring a
backup rotates the proof on the selected device and never transfers authority.
In `companion_memory` status, `organizer` is the last confirmed choice and
`sync_state` describes current access. Check `config.last_error` separately
for the last collection result.

Versioned encrypted backups stream bounded AES-GCM frames and verify the manifest,
row count, hash, actor and source references before offering restore. Restore retains
newer records, restores history and source metadata, and never restores execution
leases, grants, credentials or action queues. Historical import jobs resume paused.
Failures remain visible and retryable. External media and embeddings are excluded;
keyword indexes rebuild from records, and semantic jobs use the configured model.

Automatic local backups are opt-in, retain 2–30 verified copies, and only prune after
new verification. The password is sealed using Android Keystore in no-backup storage.
Optional private GitHub release assets contain encrypted files; the token is transient.
Remote size/SHA-256 must match before retention cleanup. No user data is uploaded by
default and no paid service is provisioned. Phone filesystem/Keystore/background behavior
still needs device observation; JVM tests alone cannot certify those conditions.

Space reserve, batch/page/semantic-scan budgets, finite retries and visible failures
limit active work. Actual source/vector/heap/archive/database sizes are inspectable.
No lossy vector quantization is enabled. Archive budget is 512 MiB per snapshot; a
larger export stops visibly without deleting originals or replacing a verified copy.
Automatic backup depends on the app's existing scheduler and active collection mode.

## Required failure-injection acceptance (added 2026-12-08)

These are executable acceptance requirements, not claims that testing has passed.

| Scenario | Interruption / sequence | Required observation |
| --- | --- | --- |
| Formal commit before vector indexing | Persist content, source points, version and formal receipt; terminate before index completion; restart | Locate the same formal receipt and UUID; rebuild only its missing index work; no second memory or invented extra occurrence |
| Publication before pool acknowledgement | Complete publication; terminate before pool status/cursor update; restart | Read the actual publication receipt, attach its exact UUID/version, finish pool progress once; do not write the content again |
| Collection before coverage advancement | Interrupt before or within the pool/coverage transaction | Either both drafts and coverage commit, or neither does; the original source range stays recoverable |
| Partial multi-module work | Memory succeeds while a state/attention/action step fails | Preserve each module's own receipt; continue only the failed dependency; never replay a successful external action |
| Two-device takeover | Old device disconnects with in-flight work; user explicitly selects the new phone; old device reconnects and delivers its delayed result | Authority includes a monotonically changing fencing generation, checked at every mutation/acknowledgement; old generation cannot publish, advance cursors or reclaim ownership. Preserve rejected output as a bounded, reviewable conflict, not an active instruction |
| Restore yesterday's deleted memory today | Today changes permissions and completes an action; restore a historical memory snapshot | Recover records/provenance/links as historical data; current permissions, execution ownership and completed-action receipts remain authoritative. Restoring a ledger must not repeat its payment |
| Full disaster recovery | Restore into an isolated destination and validate before activation | Verify references/checksums/identity; invalidate old device leases and in-flight work; no automatic replay of past actions or silent restoration of revoked credentials/permissions |

Record the injection point, surviving durable state, next permitted operation and
evidence for each case. A successful normal run alone does not satisfy these cases.

## Combined validation checkpoint (2026-12-09)

Server regression: 31 tests passed, including stale writer fencing, thread version
CAS/replay and inert legacy fragments. `git diff --check` passes. Android source,
JVM tests and APK packaging are being submitted together; no result is claimed
until the exact candidate finishes. Manual device checks remain for Keystore,
background scheduling, UI and two-phone handoff against the deployed server.

The existing chat server was upgraded on 2026-12-09 after all 31 server regression
tests passed on that host. SQLite integrity and pre/post chat row counts matched;
the running HTTPS endpoint now advertises chat protocol 2 and memory protocol 1.
Existing connection credentials, TLS files and phone connection settings were
verified unchanged. A consistent pre-upgrade database/server recovery point was
saved locally on the host. No user memory import or live memory mutation was run.

Combined run 363 caught two Kotlin compilation defects (an unbraced identifier
beside Chinese text and a missing generated ObjectBox relation import). Both were
corrected before resubmission; run 363 is not a successful Android acceptance run.
