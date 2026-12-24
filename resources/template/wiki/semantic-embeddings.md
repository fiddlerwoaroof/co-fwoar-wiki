# Semantic Embeddings

The wiki's **dense-vector layer**: every document in `wiki/`, `sources/`, `raw/`
(text & markdown), the federated wiki caches (`wikipedia/`, `rldev/`, `osdev/`, `lm/`),
and `annotations/` is embedded into 768-dimensional
vectors that power semantic (meaning-based) search, retrieval-augmented generation
(RAG), and connection-finding between pages. Native markdown/text in `raw/` is embedded
directly — `sources/` holds only the *extracted* text of PDFs, HTML, and org files, so
without this notes kept there as Markdown (a long commentary, say) would be embedded nowhere
(the author's instruction). It complements — does not replace — the lexical BM25
[[viewer|full-text search]] over `search-index.json` (the same corpus, annotations
included).

An annotation's embedded/indexed text is normally its note body — except a
**highlight** (`kind: highlight`), whose note is optional and often blank. A
highlight with no note is embedded/indexed on the **highlighted text itself**
instead (the annotation's embeddable text (`wiki.annotations`), shared by both `bin/wiki build-embeddings`
and `bin/wiki build-index`): a stand-off highlight's `quote` is already stored verbatim
in its frontmatter, while a marker-anchored one has its `[[<ann:id]]...[[>ann:id]]`
span pulled from whichever wiki page contains it. Without this a bare highlight
would embed/index as an empty stub — present in the corpus but unreachable from
`bin/wiki connections`, semantic search, or full-text search alike; found and fixed
2026-07-05 (18 pre-existing highlights picked up retroactively) — see log.md.

The embedder is [[nomic-embed-text-v2-moe]], served locally by a llama.cpp
OpenAI-compatible server (`/v1/embeddings`, `/tokenize` and `/detokenize`). All indexed text is
embedded with the `search_document: ` prefix; live queries use `search_query: ` — the
same Nomic prefix convention the Cave project's
markdown-metadata-generator uses (with the sibling v1.5 model).

Both document and query text are **Unicode-folded** (`wiki.fold`, the same
fold the lexical index uses) before the prefix is added, so a spelling variant embeds to
one point regardless of ligatures or umlauts. This is not cosmetic: the embedder's
tokenizer splits `hæc` into `[33423, 238]` but `haec` into `[32639]` — *disjoint* tokens —
so without folding the two forms would embed to unrelated places. Folding happens at the
`embed` boundary (what the model sees) and in the chunk token-count (so a chunk that fits
can't HTTP-400 after folding); stored chunk previews keep the original spelling. Changing
the fold rules therefore requires `bin/wiki build-embeddings --rebuild` (the content hash is taken
over the unfolded text, so an incremental run would reuse stale vectors) (the author's instruction).

## Two granularities

Each document is embedded at two levels:

- **Chunk level** — the document is split into passages that each fit the model's
  512-token window, and each chunk is embedded. Chunks are the unit of semantic
  search and RAG retrieval.
- **Document level** — a single vector per document, formed as the **token-weighted
  mean of its chunk vectors**, re-normalized. Because the model's context is only
  512 tokens, this pooled vector is "as close to a whole-document embedding as the
  model allows"; it is the unit used for page-to-page connection-finding.

## Chunking

llama.cpp **rejects** (HTTP 400) any input longer than 512 tokens rather than
truncating, so chunking must guarantee every input fits. The token budget is
`512 − len("search_document: ") − safety` (currently 500). Two chunkers live in
`wiki.embed`:

- **`chunk-sliding`** — used by `bin/wiki build-embeddings` for document chunks. An exact
  token-id sliding window: the whole (folded) document is tokenized once via
  `/tokenize`, cut into `budget`-token windows advancing `stride-tokens` (384) at a
  time via `/detokenize`, so consecutive chunks share `budget − stride` tokens of
  context (~116) rather than splitting cleanly at a paragraph boundary — no
  sentence sits at exactly one chunk's edge with nothing else providing its
  surroundings. A trailing chunk under `min-final-chunk-tokens` (128) is dropped
  when there's more than one chunk, since it would be pure overlap with no new
  content. Added 2026-07-05 (see log.md); before that, chunks didn't overlap.
- **`chunk`** — structure-aware, no overlap: splits on blank lines (keeping a
  heading attached to the block beneath it), greedily packs blocks up to a
  conservative character estimate, then makes one **exact** token check per chunk
  via `/tokenize` and hard-splits any straggler on sentence/whitespace boundaries.
  Still used for **queries**: `embed-query` is length-safe (mean-pools an
  over-length query), and `embed-query-multi` splits a long query — e.g. a whole
  draft page used to seed review-mode retrieval — into ≤512-token chunks, each
  embedded with `search_query: `. Query chunking doesn't need overlap the way
  document chunking does — the ranking below already scores by best-matching
  chunk, so a concept split across two non-overlapping query chunks still finds
  its match in whichever document chunk covers it.

Semantic ranking scores each document chunk by its **best** match to any query
chunk (max-pool), so a long query's ranking is the union of what its parts
retrieve.

## Storage

Vectors live under `embeddings/`, committed to the repo:

- `embeddings/doc.npy` — float32 `[n_docs, 768]`, one L2-normalized vector per document
- `embeddings/chunks.npy` — float32 `[n_chunks, 768]`, one per chunk
- `embeddings/manifest.json` — parallel metadata: per-doc `path`/`ref`/`title`/content
  `hash`/`chunk_start`/`n_chunks`/`n_tokens`, and per-chunk `doc`/`ref`/`title`/`ord`/`heading`/`n_tokens`/`preview`.

`bin/wiki build-embeddings` builds these. It is **incremental**: a document whose
prepared text hash is unchanged reuses its cached vectors, so only new or edited
pages are re-embedded (`--rebuild` forces a full rebuild). Because both arrays are
L2-normalized, cosine similarity is a plain dot product everywhere.

**A run that does not end keeps what it embedded** (`ticket:4a52e2a0`, the author's instruction,
the author's instruction). A long build once wrote its index only after the last document, so a run
that hung, lost its connection or was stopped left nothing and the next embedded everything
again. Now:

- **The index is written as the run goes**: after every fifty documents newly embedded, or a
  minute since it last wrote (`wiki.embeddings/*keep-every*`), and once more at the end.
- **It is written when the run fails** — a request that fails for good — and **when the
  process is told to stop**: an interrupt from the keyboard (ctrl-C), a `TERM`. That is a
  shutdown hook; a `kill -9` or a power cut leaves the last periodic write.
- **What is written meanwhile is a whole index** (`so-far`): the documents the run has been
  through, then what the index it began with holds of every document it has not reached,
  under the hash it had. A search can use it, no vector already paid for is dropped, and the
  next run embeds only what the stopped one did not get to. (A document since removed is in
  it until a run ends; the last write of a whole run is exactly what it always was.)
- **The three files go in together**: each is written beside its place
  (`.doc.npy.writing` …) and then moved in (`wiki.embed/save-index!`). An index whose
  matrices do not have the rows its manifest counts — a process killed between the moves —
  is not reused: the build says so and embeds afresh.
- **A dropped request is asked again**: a connection that fails or times out, or a 502, 503
  or 504, is tried again after 1, 5 and 20 seconds (`wiki.embed/*retry-delays*`) before the
  run gives up; connecting has a limit of thirty seconds, a request three minutes as before.
- **A query's embedding is bounded and not asked again** (ticket:6f452056): a search or Ask
  retrieval embeds its query under `wiki.embed/*request-timeout*` — `$EMBED_QUERY_TIMEOUT`
  seconds, default 5 (`wiki.embed/query-timeout`) — with no retry. A server that accepts
  and never answers (once held the browser run's hybrid search for 81 s) fails the request,
  and the search takes the lexical fallback it takes when the server refuses
  (`"lexical_only"` says why). Tested with a socket that accepts and stays silent.

Tested without a server (`test/wiki/embeddings_test.clj`: a failed run, the periodic writes,
an index whose files disagree, the retry); the interrupt and `TERM` were tried by hand on the
real command against a stand-in server — four documents embedded, stopped, four kept, and
the next run embedded the other eight.

**Check the model before committing.** The embedding server is shared and has at times
served a different model (CodeRankEmbed) under the same endpoint. The manifest records only
the model a build *requested*, so a wrong-model build looks normal: its re-embedded documents
scored cosine ≈ 0 against fresh nomic embeddings and had to be rebuilt the author's instruction. Before
committing `embeddings/`, check the server's `/v1/models` and compare a few re-embedded documents
with their previous vectors (a modest edit under the same model stays above ≈ 0.95) or with a
fresh embedding of the same text.

## Uses

- **Semantic search / RAG retrieval** — `bin/wiki semantic-search "question"`
  embeds the query (with `search_query: `) and ranks chunks (or whole documents
  with `--docs`) by cosine similarity.
- **Hybrid search (recommended)** — `bin/wiki hybrid-search "question"` fuses the
  BM25 lexical ranking with the embedding ranking by **Reciprocal Rank Fusion**.
  BM25 scores and cosine similarities are not comparable, so fusion is by *rank*:
  each document earns `1/(k + rank)` (k=60) from each ranker it appears in, and the
  sums are sorted (`--w-lexical` / `--w-semantic` weight the two; `--k` tunes the
  constant). Both rankers are reduced to document granularity — the semantic side
  takes each document's best chunk — and joined on the repo-relative path that keys
  both `search-index.json` and the embedding manifest. This is the viewer's default
  search mode, run on the server (`GET /api/search`, `wiki.web/search`) the author's instruction. It needs
  no score normalization and no extra model; a cross-encoder reranker would score
  higher on precision but requires a second model and a forward pass per candidate.
  **One index and one query vector give one ranking** (`ticket:be444483`,
  the author's instruction): BM25 scores each term's documents in path order and keeps ties
  in the order documents were first scored, the cosine sort is stable (ties by chunk
  number), and the fusion keeps ties in the order the rankings first named them, the
  lexical ranking first — nothing in it reads a map or a set in the order it happens
  to come, runs in parallel, or is cached beyond the index files themselves. The
  report that two hybrid searches over one index ordered their hits differently was
  checked against this knowledge base's index with query vectors given (rows of
  `chunks.npy`, so nothing was embedded): repeated, from many threads at once, and in
  separate processes, the hits and scores were the same, for the viewer's search
  (`wiki.web/search`) and for what Ask retrieves (`wiki.ask/retrieve`).
  `a-hybrid-search-ranks-one-way` (`test/wiki/embeddings_test.clj`) holds it to that
  over an index made of ties, its maps in several orders. What does differ between
  two searches is outside the fusion: every search embeds its query again, so the
  vector is whatever the shared embedding server answers that time, and fusion by
  rank turns a small difference in a cosine into a different place in the list;
  and when the server does not answer, hybrid is the lexical ranking alone (it says
  so in `lexical_only`. **Measured** (2026-12-13, `ticket:3ca3f6e4`, the server serving
  the manifest's model, nomic-embed-text-v2-moe q8_0): the same query asked one request
  at a time came back bit-identical every time (60 requests, six queries), but asked
  four at a time it did not (up to 0.004 in one component, cosine to the first as low as
  0.9996), and a query embedded in a batch of five differs from its own single request
  at the same size — the server's batching changes the numbers, so a vector depends on
  what else was in flight. The operator left it so: a query's vector is not cached per
  model and query (the author's instruction). With such vectors, two of five single-vector queries gave a
  different top ten. No request exceeded the 5 s bound (median 56 ms, slowest 1.6 s).
- **Query operation (read-only)** — `bin/wiki ask "question"`
  implements the wiki's Query workflow on top of this layer: the conventions and the
  catalog (index.md) are fed first as a cacheable prefix; hybrid retrieval **seeds a ranked
  candidate list** (refs + titles + snippets, not full bodies — pre-loading whole pages
  over-feeds the model and suppresses exploration; the curated wiki layer is preferred,
  BM25-only fallback if the embedder is down); and the model then works through the wiki
  pages, reading what it needs and following `[[ref]]` links with `read_page` / `search_wiki`
  tools, streaming a cited answer (reasoning to stderr, answer to stdout). The seed list is
  prefaced with a short **namespace legend** so the model reads/cites the right kind of source
  (`wp:`, `source:`, `raw:`, `ann:`, &c.). In **review/handoff mode** (`--draft`) the seed is
  retrieved from the **draft's own content** (its ref + body), not from the question — which is
  usually a bare instruction ("tighten this") and would otherwise seed off "fix/improve" rather
  than the subject. It never writes to the wiki. Tool calls need the chat server started with
  llama.cpp `--jinja`; the chat API is switchable by env (`ASK_API_BASE` / `ASK_MODEL` /
  `ASK_API_KEY`) or flags.
- **Connection-finding** — `bin/wiki connections` ranks, for each wiki page, the
  most similar other documents from `doc.npy`, and flags neighbours that are *not
  yet linked* via `[[...]]` — candidate links to add. It is **report-only** and
  never edits pages. By default it ranks on **target-anchored centered** vectors,
  not raw cosine: a corpus written in one field's vocabulary (a handful of terms that
  recur on nearly every page) gives every document pair an inflated raw-cosine
  floor, so unrelated documents sharing only that vocabulary (the chapters of one long
  commentary, say) outrank genuinely connected ones. For each target page, the mean
  of its own `--center-n` (default 200) nearest raw-cosine neighbours is taken as
  that page's local "generic direction" and projected out of the target and every
  candidate before ranking — the "all-but-the-top" anisotropy correction (k=1;
  Mu & Viswanath 2017), but fit per-target rather than corpus-wide. A 2026-07-05 test
  across three unrelated domains (Catholic social doctrine, functional-programming
  bidirectional transformations, TQM/system-dynamics — see log.md) found this
  roughly doubled the real-vs-noise score gap versus a single corpus-wide mean
  (tried first; itself already ~4x raw cosine), and — unlike a global mean, and
  unlike k-means clustering tried in between — needed no per-domain tuning of
  `--center-n` to work well on both a 100+-page cluster and a 15-page one. Removing
  more than the local mean direction (k>1, or over-fine k-means clusters) made it
  worse: beyond the first component, the "generic" direction starts carrying real
  discriminating signal instead of noise. `--raw` restores uncentered cosine (the
  pre-2026-07-05 behavior) if this ever needs to be compared against or rolled back.
  Query-time semantic search (above) was tested the same way and found **not** to
  benefit from centering — a short query isn't drawn from the same
  self-similar-corpus distribution as the documents being compared to each other, so
  centering shifts every score by roughly the same amount instead of reordering
  results — so it is deliberately left uncentered.
- **Direct pairwise lookup** — `bin/wiki distance REF_A REF_B` is the one-to-one
  counterpart to `connections`'s one-to-many report: raw cosine plus target-anchored
  centered similarity, computed once from each ref's own neighbourhood. Centering is
  asymmetric by construction (A's correction direction differs from B's), so both
  directions are printed alongside their average, rather than picking one arbitrarily.
- **In the UIs** — the same two reports are drawn by the moldable UIs
  (`ticket:e48e9848`, the author's instruction; [[moldable-ui]], "Nearest neighbours"): any
  embedded document has a **Similar** tab in the inspector — its ten nearest documents by
  the centered measure, none below 0.35, one not yet linked marked so — and
  `/ui/uncovered` lists the forty sources least like any wiki page, each with the page
  closest to it (`--discover`). Both are read by `wiki.neighbours` from the vectors as
  committed: drawing them embeds nothing and asks no model, so they need `read` and not
  `embed`, and they name only what the reader may read.
- **Viewer** — the sidebar search has a **hybrid / semantic / catalog** toggle (default
  hybrid), answered by the server (`GET /api/search`): it embeds the query and ranks the
  chunk vectors there, so the browser downloads neither `chunks.npy` nor the manifest.
  Semantic ranking needs the session's `embed` authority; without it hybrid falls back to
  lexical and says so. See [[viewer]].

## Sources

- source:nomic-embed-text-v2-moe-model-card.md (prefixes, 512-token limit, 768
  dims, mean pooling + L2 normalization)
- [[facts#f9185601]] (this documentation came with the tool)
