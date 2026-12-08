# 05: Concerns and maintenance

Implemented after checkpoint 04's source-level review; final combined JVM validation pending.

`SubjectInteractionClock` adds a memory day only for an actual completed exchange.
Import, transport, waking, recall and review add none. Failure to persist this clock
does not turn a successful chat into a failed send or increase forgetting.

`DailyMemoryMaintenance` joins the same life dispatcher after day review, preserving
rest/appointment/user-input precedence. Layer review is due after 3/14/60 effective
days, not elapsed calendar days. One record per work item, at most three new jobs
per effective day, finite retries, resumable IDs and version checks bound background
work. Main-model keep/promote/demote/archive decisions preserve source/history;
archive lowers ordinary retrieval priority without deleting content. Important,
protected, account, unresolved commitment and active linked concerns cannot be
automatically demoted or archived. Real dates do not prove completion.

`DailyMemoryBindings` stores only references to existing adopted directions,
experiences, decisions, activities and action receipts. Current values and existing
long/short-term pinned concern selection remain authoritative in their original
modules; no second personality/goal/calendar schema or state repair loop is added.

`DailyMemoryOutcomeFeed` adds a small outbox beside the existing action receipt,
inside its transaction. Only the enabled assistant's private objective tool result
status/locators enter the daily source pool; executor parameters and output bodies
are not copied. Original receipt lookup supplies details when needed. A crash after
source capture only repeats the same immutable source ID, never its external tool.
Memory-tool reads/writes cannot recursively create more experiences. Activation and
pause must toggle this feed alongside the new memory route in checkpoint 06.

Added JVM tests for six-month absence, repeated same-day interaction, protected
memory, finite background work, late completion after restart, receipt/outbox
rollback, private ownership and memory-recursion exclusion. Source-level closure
review found no state reducer/schema changes; the action archive has only additive
outbox storage (schema 2). Final combined execution is still required.
