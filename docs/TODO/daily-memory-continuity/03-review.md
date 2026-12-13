# 03: Review and rolling context

Implementation checkpoint reviewed locally; final combined Android validation is pending.
The existing SubjectLife dispatcher reviews the pool after the configured local hour,
respecting sleep, appointments and incoming user work. Main-model batches contain at
most three drafts. Save receipts precede pool acknowledgement, which verifies every
point. Interrupted work resumes the same operation rather than making a new memory.
Draft corrections retain their old versions. Repeated no-progress calls stop visibly.

User-approved change on 2026-12-09: runtime chat uses the most recent 24 hours,
with bounded continuing-topic handoff. The pool still uses local calendar dates.
Midnight is not a context-clearing switch. Near the moving boundary, retain at most
two user turns in a 30-minute span and the response/tool chain. Normal compression
budgets still apply. Summary provenance must fit the selected window; raw messages
and previous summaries remain stored and retrievable even if collection is late.

A versioned unfinished card links original source/draft IDs across dates. Conversation
continuation and an unresolved real-world affair are different kinds. The helper may
supply an evidence-based continuation hint; the main model verifies later messages
before creating/updating a card. No reply alone is not proof of unfinished business.
Short/long horizon controls review timing, not importance or expiry. Review dates
are explicit; during overnight review, today means the review's current local date.
Today-carry contains at most three short summaries and expires from context without
closing the affair. Due cards use the existing dispatcher, at most three per day.
Goals, pinned concerns and appointments remain owned by their existing modules.

Cards retain historical versions, append references, reject stale edits and replay
identical successful submissions. Cloud commits enforce both fencing and version.
A card cannot close while linked pool items lack a decision. Deferred material keeps
source locators; the actor may re-read and screen both dates together when it ends.

Tests cover configured review hour, receipt-before-ack, retry recovery, draft versions,
absence protection, uncollected-source barriers, summary provenance, midnight chat,
the exact moving boundary, cross-date cards, capped carry and no auto-completion.
The final executable result belongs to checkpoint 06, not this source review.

## Interrupted review decisions

The local retry label identifies a failed tool call for diagnostics. The durable cloud
request belongs to one actor, draft ID and expected version. On retry, only a change
of wording in `reason` can reuse that request. The original body and reason stay
intact. Edits, different decisions, changed links and different deferral lengths
require review. Publication and link decisions still validate all source receipts.

Bulk discard validates the request shape and duplicate IDs before submitting any
item. An already discarded draft is skipped. A missing, changed or conflicting
draft leaves later rows free to proceed. A connection failure or loss of authority
stops at the first unconfirmed row. No change is made to old request IDs or data.

The response reports the confirmed `count`, including `skipped`, and the number
of applied rows that were `resumed`. `remaining` is the unconfirmed count in this
batch. `conflicts[].at` and `unconfirmed_from` are one-based input positions.
Check only those rows after synchronization. An incomplete batch returns
`saved=false`. Never retry already confirmed rows to compensate for a failure.
