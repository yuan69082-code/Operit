# 02: Daily collection

In progress after checkpoint 01 passed. Capture persisted message changes, process uncovered source
segments through the configured memory function model, and save drafts without
injecting the pool into normal conversation. Reclaim interrupted work and disable
legacy automatic direct writes only for assistants using the new route.

Implementation and source-level loop/conflict review complete. Executable validation
of the final edits is deferred to the final combined build per the user's latest
instruction; this is not a claim that those edits have passed tests.

- `MemoryAutoSaveScheduler` currently requires five candidates, takes only the latest
  48 messages and discards a batch without a user message. The new route must process
  durable uncovered ranges, including quiet days and messages whose reply failed.
- Message and selected-variant capture must share the chat persistence boundary.
  Keep a monotonic dirty generation and a per-message segment cursor; streaming
  updates must not create unbounded copies or make an old cursor acknowledge new text.
- Read original content with bounded SQLite substring queries. A source segment uses
  exact literal quote offsets, separate from its parent-message locator. Preserve
  speaker, source time and source version. Exclude host attachments and generated
  prompts from user-authored source material, including markup split across segments.
- The existing scheduler owns helper calls with `FunctionType.MEMORY` under the
  executing assistant's settings. Collection must not claim a foreground chat slot.
  A persistent batch and bounded repair attempts survive restart without losing work.
- Incoming chat synchronization is historical transport, not a fresh experience.
  The current protocol maps a cloud subject to possibly different local assistant
  IDs; do not assume local role IDs or SQLite message IDs are global identities.
- The existing `SubjectInteractionClock` has an explicit `exchange` event. Use that
  authority for effective interaction days; background collection, lookup, replay
  and imported history do not advance the decay clock.

Paths: `DailyMemoryCapture` installs message/selected-variant triggers in the chat
transaction. Each trigger queues a pointer and monotonically increments its source
generation. Bounded substring reads and `DailyMemorySourceFilter` preserve literal
visible spans; source insertion and cursor advancement commit together. Capture
skips active assistant streams, hidden wake prompts, group chats and other owners.
Original chat remains intact. Missing selected variants wait instead of reading
variant zero. Activation seeds today's persisted messages; old history is migrated
explicitly, not treated as today's experience.

`DailyMemoryCollector` runs from the existing automatic scheduler, using the MEMORY
function model inside the executing assistant's scope. Only the host fills
`empty_sources`. Pure action receipts without a decision or intention remain available
as sources and skip model collection. Both devices need the updated receipt filter
to accept these batches. Five identical invalid answers among the last nine
replies in a round defer the batch with its original sources intact. The same applies
when the last five only cycle through the first four rejected drafts in that window.
Distinct corrections can continue. After three failed rounds,
automatic requests for that batch stop until an explicit retry.

Legacy candidate enqueue now routes enabled private chats to durable collection;
legacy polling excludes those chats but preserves their migration records. The old
direct writer checks the route both before analysis and before commit. Final settings
activation must use `MemoryLibrary.changeAutomaticMemoryRoute` to serialize cutover
with any in-flight old graph/profile write. Other assistants keep their route.

Regression cases: source/cursor rollback, interrupted helper, same-turn correction,
unanswered user messages, hidden/system-content exclusion across read boundaries,
selected-variant absence, Unicode literal offsets, edits during capture, old-history
seeding, retry exhaustion and explicit recovery. No helper writes formal memories or
changes existing internal-state schemas. UI activation remains gated on all six steps.

Review conclusion: collection has a single scheduler, transactional source/cursor
progress, persistent helper retries, and per-chat old-writer exclusion. Each tick
admits at most two model batches and rotates assistants. Failure recording itself
may fail under full storage; that is logged without terminating ordinary chat or
claiming that unsaved progress was preserved. Step 03 can integrate the reviewed pool
contract while final executable verification remains required before activation.

The previously started run 48098719811 finished its Android JVM job 147592202107
successfully at commit 1d6388e944762d35a6ae3ca5af0b0d66bb481866. All 24 memory tests
passed together with the full existing regression suite. Subsequent local refinements
(literal-prefix parsing, precise quote correction, global per-tick limits and error
containment) remain included in the required final validation, not covered by that run.
