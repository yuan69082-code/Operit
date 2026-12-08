# 01: Contracts and durable progress

Implementation in progress; integration tests are required before closing this checkpoint.
Add small auxiliary tables to the existing chat database, leaving
formal memory in the existing ObjectBox space. Use immutable source segments and
point-level saved markers, optimistic versions, and operation receipts. Keep reads,
model input/output and retry attempts bounded. Validate actor ownership before reads
and mutations; a failed transaction must not advance coverage or claim publication.

Implemented: scoped source/pool/receipt tools, explicit JSON contracts and field errors,
exact and overlapping source-point markers, optimistic formal revisions, protected
commitment validation, original-version receipts, and a pending-index queue. Formal
content, source metadata and the graph receipt commit together; the chat DB then
records the corresponding point receipt. Retrying between these stores locates the
original formal receipt instead of recreating a memory.

Local verification: schema creation/reopen with SQLite and `git diff --check` pass.
Robolectric tests cover ownership, fabricated evidence, batch rollback, bounded
input, saved-point granularity, original receipt versions and interrupted publication.
The first CI attempt failed before compilation because of a Gradle mirror HTTP 403;
the wrapper now uses the official distribution with the identical existing SHA-256.
The separate SDK archive error is recorded as infrastructure, not a test pass.

Conflict review: internal-state report/repair schemas are untouched; the additional
tool joins the existing private tool execution path. No old automatic writer is
disabled until the collection handover in checkpoint 02 and final activation.
