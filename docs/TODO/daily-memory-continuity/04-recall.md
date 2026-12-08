# 04: Recall and associations

Implemented after checkpoint 03's source-level review; final combined JVM validation pending.

`DailyMemoryIndex` projects acknowledged ObjectBox records into SQLite FTS and typed
edges. Topic/person/object/place nodes coexist with separate events, reported facts,
interpretations and self-experiences. `about`, `participant`, `experience`, `part_of`,
`updates`, `contradicts`, `causes` and `related` edges preserve independent histories;
timeline queries order source dates rather than treating a new opinion as proof
that the past never happened. Graph data is rebuildable from canonical properties.

The old generic search loads the entire ObjectBox space before filtering. The new
route therefore reuses its embedding provider/configuration and formal transaction,
but does not call that whole-library search or rebuild a whole HNSW index per save.
FTS reads at most 96 candidates. Semantic cosine scans 64-vector disk pages, keeps
16 best candidates and stops at 8192 rows/250ms, reporting incomplete coverage.
Embedding model fingerprints exclude credentials and prevent comparing different
models. No lossy vector quantization has been selected. One-hop associations use
three seeds; ordinary materials stay within 3900 characters and join the existing
request-wide 4000-character selection and UUID/revision deduplication.

`query_memory` retains its structured result for the existing extra-information
hook, while get/search/links/timeline are routed through the new assistant scope.
Legacy mutation tools return the fixed-format receipt-based submission instructions
instead of silently bypassing publication. Failed query embeddings explicitly report
keyword-only availability. Retrieval does not add interaction days or new events.

Checked SQLite schema, FTS, assistant isolation and unacknowledged-version visibility
with a real SQLite database. Added JVM cases for those boundaries, semantic matching
without shared words, model mismatch, history order, graph expansion and large
candidate limits. These new JVM cases are not yet execution evidence; run them in
the final combined CI. Resource/migration/backup integration remains checkpoint 06.
