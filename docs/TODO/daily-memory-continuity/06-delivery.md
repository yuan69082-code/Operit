# 06: Preview, migration, recovery and delivery

Pending checkpoint 05. Provide bounded read-only preview, honest resource and queue
status, idempotent legacy imports, and verifiable backup/restore. Preserve privacy
and distinguish existing chat synchronization from memory backup. Run integration
checks, review the current merge candidate, and deliver through the existing release
workflow. Do not enable a paid service or publish personal records.

## Required failure-injection acceptance (added 2026-12-08)

These are executable acceptance requirements, not claims that testing has passed.

| Scenario | Interruption / sequence | Required observation |
| --- | --- | --- |
| Formal commit before vector indexing | Persist content, source points, version and formal receipt; terminate before index completion; restart | Locate the same formal receipt and UUID; rebuild only its missing index work; no second memory or invented extra occurrence |
| Publication before pool acknowledgement | Complete publication; terminate before pool status/cursor update; restart | Read the actual publication receipt, attach its exact UUID/version, finish pool progress once; do not write the content again |
| Collection before coverage advancement | Interrupt before or within the pool/coverage transaction | Either both drafts and coverage commit, or neither does; the original source range stays recoverable |
| Partial multi-module work | Memory succeeds while a state/attention/action step fails | Preserve each module's own receipt; continue only the failed dependency; never replay a successful external action |
| Two-device takeover | Old device disconnects with in-flight work; new device acquires execution ownership; old device reconnects and delivers its delayed result | Authority includes a monotonically changing fencing generation, checked at every mutation/acknowledgement; old generation cannot publish, advance cursors or reclaim ownership. Preserve rejected output as a bounded, reviewable conflict, not an active instruction |
| Restore yesterday's deleted memory today | Today changes permissions and completes an action; restore a historical memory snapshot | Recover records/provenance/links as historical data; current permissions, execution ownership and completed-action receipts remain authoritative. Restoring a ledger must not repeat its payment |
| Full disaster recovery | Restore into an isolated destination and validate before activation | Verify references/checksums/identity; invalidate old device leases and in-flight work; no automatic replay of past actions or silent restoration of revoked credentials/permissions |

Record the injection point, surviving durable state, next permitted operation and
evidence for each case. A successful normal run alone does not satisfy these cases.
