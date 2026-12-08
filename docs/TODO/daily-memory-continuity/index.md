# Daily memory continuity

Repository: yuan69082-code/Operit. Branch: feat/daily-memory-continuity.
Base: adfc396ff1afb5e81fa01b236aa15fa673336135.

Replace automatic direct extraction with an assistant-owned daily inbox and reviewed
publication. Reuse ObjectBox memory history, the function-model settings, private
life dispatcher, bounded source delivery, and existing same-turn tool correction.
Keep the repaired internal-state contracts and external engine unchanged.

1. [DONE] [01-contracts.md](01-contracts.md): identity, source points, bounded storage and receipts.
2. [02-collection.md](02-collection.md): automatic daily collection and old-writer handover.
3. [03-review.md](03-review.md): scheduled review, resumable publication and day handoff.
4. [04-recall.md](04-recall.md): topics, developments, associations and delivery.
5. [05-maintenance.md](05-maintenance.md): concerns and interaction-based maintenance.
6. [06-delivery.md](06-delivery.md): preview, migration, backup, integration and release.

Each checkpoint must record the paths changed, verification, and remaining edges.
User steering on 2026-12-08: complete all six implementation/checkpoint reviews
locally, then submit once for final build/merge/release. Do not push each remaining
checkpoint or trigger intermediate builds. The earlier CI results remain evidence
for their exact commits; later edits still require final executable validation.
An interrupted operation is pending, never successful. Source ownership is enforced
by the host; models cannot choose another assistant. Old records stay readable until
their migration and source/relationship coverage are verified.

The delivery checkpoint also requires explicit interrupted-commit recovery,
two-device takeover with stale-writer rejection, and historical-data restoration
without permission rollback or external-action replay. See checkpoint 06 for the
individual fault-injection cases.

补齐原计划接口：[提交表、当轮纠错与关联复核](07-submission-repair-and-revision-review.md)。
