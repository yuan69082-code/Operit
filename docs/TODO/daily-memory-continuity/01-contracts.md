# 01: Contracts and durable progress

In progress. Add small auxiliary tables to the existing chat database, leaving
formal memory in the existing ObjectBox space. Use immutable source segments and
point-level saved markers, optimistic versions, and operation receipts. Keep reads,
model input/output and retry attempts bounded. Validate actor ownership before reads
and mutations; a failed transaction must not advance coverage or claim publication.
