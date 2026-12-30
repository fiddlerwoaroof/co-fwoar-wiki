# Command reference

Every command of the wiki's tooling with its flags, and how the tool is built and deployed.
This is the full reference; AGENTS.md keeps only the rules and a one-line list of commands,
and points here (the author's instruction). The text was moved from AGENTS.md as it stood, so it is
written as instructions to the agent. For how the pieces work see [[clojure-backend]],
[[graph-store]], [[semantic-embeddings]], [[viewer]], [[moldable-ui]], [[tabular-records]]
and [[share-edge-mirror]].

## Commands

The wiki's tooling is one binary, run as `bin/wiki <command>` (`bin/wiki` or `bin/wiki --help`
lists the commands; `<command> --help` / `-h` prints deterministic help for any command or
subcommand generated from its structured CLI specification in `wiki.cli`; `clojure -M:run
<command>` from a source checkout, or `java -jar target/wiki.jar [--root DIR] <command>`
after `clojure -T:build uber`, are the same thing). Only two host-only Python tools remain,
`scripts/doc_to_md.py` and `scripts/export_print.py` (`uv run python …`; their one dependency,
PyYAML, is in pyproject.toml). In a checkout where `scripts/precompile.sh` has been run once,
`bin/wiki` starts from a compiled copy while it is of the sources as they are, in under a
second instead of five ([[clojure-backend]]).

**Index, graph and lint**

- `bin/wiki build-index [--no-graph] [--make] [--wait] [--quiet]` — apply what is pending to the
  graph's store and read the present from it into `graph/db.json` (unless `--no-graph`, which
  uses the snapshot as it is), then `index.md` and search-index.json; run after any edit to
  wiki/ or an ingest (the server also reads the graph again after its own writes and when it
  caches a federated page). Nothing is rebuilt from the files ([[graph-store]], "The graph a
  command reads"): the store of the branch checked out is brought to its head by the replay
  (with `--make`, made by a replay of the whole history where the clone has none: once, about
  half an hour here; `scripts/init.sh` passes it — without, the graph is folded from the files
  meanwhile), every merge still to come compared first (a conflict is reported and not
  applied); then the checkout is derived again and laid over it, never written — what is not
  committed, the ingest queue, and what the program derives itself. Where `graph/db.json` is
  the present already (the same commit, working tree, ingest queue, program and store) the
  graph step does nothing. Another process bringing the store on is not waited for — what it
  has not applied yet is laid over — unless `--wait`. Every command that reads the snapshot
  (`graph-query`, `graph-check`, `check-links`, `draft-graph-tx`, `connections`, `distance`, `coverage`,
  `ask`, `render-page`, `share`, `ui`, `summaries`, `edge`) does the graph step first, but
  never makes a store. The graph is the source of document metadata: the pipeline marks the corpus
  (`wiki.index/corpus`, the one definition of what search covers) `:node/indexed` and records
  annotation anchors as `:anchor/*` entities, and the index takes each document's record
  (title, annotation pages/anchors/kind) from the graph, adding only token lengths and
  postings. `catalog.json` and `backlinks.json` are not files: the server answers them with
  named Datalog queries (`wiki.graph.derived`, queries as data in its `queries` map),
  over the graph as it is — no request waits for a rebuild ([[viewer]], "A rebuild under
  way"); share links scope the same data.
- `bin/wiki build-graph [--again] [--make] [--no-apply] [--wait] [--strict] [--quiet]` —
  `build-index`'s graph step alone: what is pending applied (not with `--no-apply`) and the
  present written to `graph/db.json` (`--again`: derived and read again even where it is the
  present already; `--make`: as for `build-index`). `build-graph --hook` is what the git hooks
  run (`scripts/graph-hook.sh`): it waits for the store, never makes one, writes nothing but
  `graph/db.json`, and does nothing where another hook's run is waiting or running.
  `build-graph --from-files [--no-snapshot]` folds the graph from the files instead, with no
  store, as it was built before: the deterministic pipeline writes `graph/transactions.json`
  and `graph/meta.json`, then schema + pipeline + `graph/llm/*.json` are snapshotted into
  `graph/db.json` in-process (prints LLM-tx warnings) — to compare with, and for
  `node scripts/graph.cjs snapshot`.
- `bin/wiki replay [--from REV] [--to REV] [--store DIR] [--check] [--allow-failed] [--quiet]` — make a store
  by replaying the graph's history along `--to`'s line (HEAD; the first-parent line, or on a
  branch main was merged into main's and then the branch's own) from where the
  graph began, a commit at a time (`wiki.graph.replay`, see [[graph-store]]): in memory,
  printing the store's datom count and fingerprint (two replays of one history print the
  same), or with `--store` as a bare Datahike store with history in an empty `DIR` — for measuring and
  comparing, not a checkout's store: it has no branches and no marks, and `wiki store` does
  not find it (that is `wiki store forward`). `--check` compares the store at
  the end with what `--to`'s files say, derived again from nothing. It exits 1 where the check
  finds a difference or a commit could not be derived (recorded in the store; `--allow-failed`
  takes that for success), and stops with an error, recording nothing of the commit, where
  git or the disk fails. A line per commit unless `--quiet`.
- `bin/wiki store forward [--branch NAME] [--to REV] [--check] [--quiet]` —
  make or bring on the checkout's store by the replay (`wiki.graph.forward`, see
  [[graph-store]], "A store from git"): the clone's store is made where `wiki store` looks
  (`.git/wiki-store/`, or `WIKI_STORE`) if there is none; the branch's store (the one checked
  out, or `--branch`) is brought from the commit it was last brought to up to `--to` (its
  head), each commit marked and dated by its commit; where it cannot go on (another history,
  a rewritten line, main merged into the branch) it is retired and cut again from main's
  store, brought on first (main's own store always replays its own commits), or replayed
  from the origin. When it has written it tidies the store, as `wiki store bring` does: the
  stores of git branches that are gone are retired, and what is past its 90 days collected
  only when something is due (the author's instruction; a failure there is reported, not fatal).
  Exits 1 where `--check` finds a difference.
- `bin/wiki check-links [--graph-strict]` — lint: broken links, orphan pages, missing
  citations, malformed facts, annotation marker pairing and stand-off anchor validity,
  stale graph-store bundles (inputs stamp mismatch), plus the graph health report's errors
  and warnings (failing on graph errors only with `--graph-strict`). **What is a link is the
  Markdown engine's to say**: a text's links and annotation markers are taken from the tree
  `co.fwoar.markdown` reads it into (in the wiki's dialect), so what is inside a code span, a
  fenced or an indented block, mathematics or raw HTML is no link, a footnote's link is one,
  and the lint pairs no backticks of its own (`ticket:c9deb5c5`, the author's instruction: code
  spans holding literal fences had left every later backtick paired with the wrong one, and a
  fenced block's EDN was reported as a broken link). A link to an entity of the graph
  (`[[ticket:…]]`, `[[review:…]]`) has no file, so the graph is asked: it is broken where the
  graph holds no such entity. A link a table's cell cuts in two — a
  label's `|` there — is likewise not one: it is drawn as broken text, and the row has a cell
  too many. `check-links` reports it on a wiki page (a `[[` that the tree shows as text in a
  table's cell: "link cut in two by a table cell"); in a table the bar of a labelled link is
  escaped, `[[ref\|label]]`, which the lint and the graph both read as the link it is drawn
  as. The graph reads a page's links from the same tree (`wiki.graph.pipeline/links-in`;
  [[graph-store]], `ticket:f79999f5`, the author's instruction).
  **It also checks every quotation against the source it cites** (`quote-check`, below): a
  quotation that is not verbatim at its cited place is a problem unless the baseline
  (`lint/quote-baseline.txt`) holds it, and one line that is not a problem says how many
  known findings the baseline still holds (the author's instruction, `ticket:aaae9a2e`).
- `bin/wiki quote-check [PAGE…] [--all] [--json] [--write-baseline] [--marks]` — whether
  every quotation of the pages (all of wiki/ without `PAGE`) is in the source it cites, at
  the place it cites (`wiki.quote-check`; the author's instruction, `ticket:aaae9a2e`). It lists
  the findings, counts every class, and exits 1 on a finding the baseline does not hold.
  - **What is a quotation**: a span in double quotes (straight or curly) or « », and a
    blockquote, of at least 16 characters and 3 words — outside code, mathematics, headings,
    a link's label and the Sources section. A straight quote after a digit is an inch mark
    unless a quotation is open; single curly quotes count only where the words are the
    source's (else they are a gloss or scare quotes).
  - **What governs it**: the nearest citation of a text — `[[source:…]]`, `[[raw:…]]`, a
    plain `raw/` path — first in its sentence (after it, then before it), then in its block
    (a paragraph, a list item, a table row); citations standing together govern together.
    A place named with no link — `(line 3)`, `(§13.9)`, `(ch. 12 §12.11)`, `(a. 2 ad 3)`,
    `(00:52:11)`, `¶67`, `at line 29` — is a place in the source the page last cited above
    it, or in whichever source of the page holds the words there. Of two citations in a
    block, the one that holds the words at its place governs. A blockquote is governed by
    the citation in it, else the block before, else the block after. An annotation
    (`[[ann:…]]`) cites the pages it is anchored to. A bare place is a place in the source
    its own block linked last before it, and only then in the one cited above; a
    citation may open with a reference of the work's own or a gloss (`(SOM §8.2; line
    157)`, `(*an unjust law is no law*; ad 2, line 7)`); a reply named in prose (`ad 2`)
    and `a footnote` govern what follows them in their sentence. A blockquote's closing
    `(§17.3)` and its attribution line (`— Author, *Work*, p. 8`) are its citation, not
    its words; a blockquote that links a page of the wiki and has quotations inside it
    is the wiki's remark, and only those are checked.
  - **What is no quotation**: prose between code spans; and a span in quotation marks
    that is a name — a work's or a chapter's title, a heading named in a citation (`§
    "Title"`) — is verified where the source has it and is otherwise the class `title`,
    which does not fail.
  - **The places it can resolve**: `page N` / `pages a–b` / `p.` / `pp.` (the extraction's
    `--- page N ---` markers), `line N` / `lines a–b` (the file's lines), `/ N /` (a printed
    page's mark in the text; a page beside the cited one is left unchecked, since such
    marks do not always run in the text's order), `¶N` (a paragraph that begins `N.`, or a
    heading `¶ N`), `§N.N`, `§ "Title"`, `chapter introduction` (Markdown headings: a
    section runs to the next heading of its level), `a. N co./ad N/s.c./arg.` (an article
    of a question and its part), a transcript's time marks (`00:26:06`; `00:53`, read as
    minutes and seconds or as hours and minutes), and a footnote (`note 65`, `footnote 2`,
    `a footnote`: Markdown's `[^n]`, or a note numbered at a page's foot). A section that
    bears a number runs to the next numbered heading, so it holds its sub-headings even
    where they stand at its own level. **A citation that lists places (`¶35, ¶43`;
    `00:26:06, 00:38:23`) is right if the words stand at any of them**, and a footnote's
    words are also at the place of the paragraph that refers to it. Any other place is
    kept as text and not checked.
  - **What is compared**: only what rendering changes is set aside — white space, line
    breaks, a word hyphenated at a line's end (joined, or its hyphen kept: both are tried),
    an OCR's spacing, the glyphs of quotes and dashes, ligatures and the digraphs æ and œ,
    Markdown and HTML markup, page markers and an edition's line numbers set in the text
    (`[430a1]`). **Never case, never a word.** An ellipsis, a bracketed insertion or
    mathematics in a quotation divides it into parts, which must stand in their order
    (brackets and braces that are the source's own are compared first as they stand).
    **What an extraction sets inside a sentence is not its words**: a page break with its
    running head and number, a figure's caption, a footnote's mark and a page's footnotes,
    a transcript's time mark, a link's address. A quotation found in pieces on either
    side of one is found, and the record says what stood between (`across`); words left
    out between two such marks are still words left out.
  - **The classes**: `verbatim-at-place`; `verbatim-no-place` (the citation names none);
    `verbatim-place-unchecked` (a place it cannot resolve); `wrong-place` (in the cited
    source, elsewhere: the right place is given); `other-source` (in another source the
    page cites); `near-match` (the cited source has it with a difference, given word by
    word and named: `initial-capital`, `case-or-punctuation`, `source-apparatus`, `words`;
    and `extraction-damage` — the same words but for what the extraction did to them, a
    ligature read as another sign (`!e` for `The`) or a hyphen kept inside a word — which
    is listed and **does not fail**; a capital besides is still `initial-capital`).
    **A first capital silently changed is no misquotation** (the operator's ruling,
    `facts#31e0ef48`): `initial-capital` is listed and does not fail, in either direction
    and with extraction damage besides; any other difference of case or punctuation
    fails. The
    words with another capital at the cited place are that near match, not a
    `wrong-place` or an `other-source` for a lower-case occurrence elsewhere;
    `translation-candidate` (an English span whose cited passage is in another language —
    the language is detected at the cited place); `translation-marked`; `not-found` (with
    the nearest passage where there is one); `unreadable` (the cited file has no text here
    and no extraction: never "not found"); `uncheckable-citation` (governed by a fact or a
    federated page); `no-citation-found` and `no-citation` (nothing governs it; the first
    where a source of the page has the words, with the place to cite); `title` (above). **The lint fails on
    `wrong-place`, `other-source`, `near-match`, `translation-candidate`, `not-found`, and
    — a quotation no citation governs (`facts#31e0ef48`) — `no-citation` and
    `no-citation-found`**; those that stood when the ruling was made are in the baseline.
  - **The baseline** (`lint/quote-baseline.txt`, committed): one line per failing finding —
    page, a hash of the span as compared and of its citation, class, the span's beginning.
    `--write-baseline` writes it from the present findings; a line goes when its quotation
    is mended (a change to the span or to its citation is a new finding), and none is added
    by hand. `check-links` says how many it holds and how many are no longer found.
  - **How a translation is marked is the operator's ruling, and data**:
    `libs/wiki/resources/wiki/quote-marks.json` lists candidate marks (`--marks` prints
    them) and chooses none; a knowledge base's `lint/quote-marks.json`, `{"chosen": ["<id>"]}`,
    puts one in force, and a span so marked is `translation-marked`. **This knowledge base's
    is `unquoted-gloss`** (`facts#31e0ef48`): the source's words quoted, the wiki's own
    English unquoted beside them — `"quod non possit in pluribus esse" (that it cannot be
    in many)`. That mark is nothing to recognise, so the wiki's own English of a Latin
    passage left in quotation marks is still a `translation-candidate`, and fails.
  - A page is named by its ref or its path; one that does not exist is an error, not an
    empty list, and names given as one argument are split.
  - `--json` prints one record per span (page, line, kind, span, scope, citation, class,
    evidence — the found place, or the nearest text and the difference —, hash); `--all`
    lists the verbatim ones too. An extraction is OCR or a converter's text, so a finding
    is a thing to look at, not a proof of error. (`wiki.quotes`, the frame harness's check
    of what a world proposes, is the older and looser check: letters only, any cited
    extraction, no place.)
- `bin/wiki claims [PAGE…] [--json] [--count] [--uncited-listings]` — the cited claims of the pages (all of
  wiki/ without `PAGE`) as units to check by reading (`wiki.claim-units`;
  the author's instruction, `ticket:aaae9a2e`). `quote-check` compares a quotation with its
  source; a claim — a sentence that asserts something and cites a source without quoting
  it — can only be read against it, so this command reads nothing and asks no model: it
  lists what there is to read.
  - **A unit** is one sentence with one of its citations: the page and line, the sentence,
    the citation, the source's file, the place cited and the source's text at that place
    (at most 60 lines or 6,000 characters of each place; a place named by its lines comes
    with 3 lines on either side; a saved web page's place is given both in the page and
    in its extraction, since a page cites either). A sentence that cites three sources is
    three units. The
    sentences of its block that cite nothing are given with the unit that governs them:
    those before a cited sentence with it, those after the block's last citation with
    that. A unit whose sentence is its quotation and fewer than five words of its own is
    marked (`only-quotation`).
  - **How a citation and its place are read** is `quote-check`'s, by the same code
    (`cited-blocks`, `locator`, `place-lines`): a place named with no link is a place in
    the source last cited. A fact is placed at its line of the journal, an annotation at
    its file. What differs here, because a unit is read and not compared:
    - a sentence does not end at an abbreviation's full stop (`St.`, `cf.`, `e.g.`, `q.`,
      `a.`, `vol.`, an initial; `art.`, `lib.`, `ad.` and the like before a Roman numeral
      or a link);
    - a place `locator` does not read is read where the citation names no other: a range
      in the link's label (`[[raw:x.md|x.md:159-201]]`), a span of printed pages
      (`/ 5–7 /`), a book and its numbered paragraph (`XXII.34–35`: paragraphs 34–35 of
      the file that is book XXII);
    - a time mark that stands more than once in a transcript gives every paragraph that
      bears it;
    - **a bare place right after a link to another wiki page is that work's**
      (`[[rerum-novarum]] ¶52`, `([[aquinas-st-i-ii-q95]], a. 2)`: at most 30 characters
      between the link and the place): it is read in the source last cited only where
      that source is one the linked page lists; else in the linked page's text where its
      Sources list one; else the unit is `place-unresolved` and names no file.
  - **A list item or a table row that cites nothing** takes the citation of the line that
    introduces its list or table (the citations of that line's last sentence, or its last
    citation where it ends with a colon), else of a line right after the list that is a
    citation and fewer than six words of its own (`inherits`). Nothing but a blank line
    may stand between them; a heading ends it. Such a unit needs three words, not eight.
  - **A unit's status**: `placed` (the source's text there is given); `no-place` (the
    citation names none: the whole source is the place); `place-unresolved` (it names one
    this source is not marked in — an article, a heading in words, a page of a source
    with no page marks); `unreadable` (a PDF with no extraction, a folder, a fact or a
    federated page that is not there).
  - **A block that cites nothing** (a paragraph, a list item, a table row of at least
    eight words) is one unit of kind `uncited`, standing on the texts the page's Sources
    section lists; it names one file only where that section lists one text (a raw file and its
    extraction are one). **It is given somewhere to look** (`candidates`): the passages of
    those texts that share most of its words — a rare word counting for more — the best
    passage of each of the three best texts, or the three best passages of one text
    (at most 30 lines or 2,500 characters each; none where the words shared say nothing,
    as an English page's on a Latin text), and the two facts the page lists that share
    most.
  - **A unit's class** (`class`) is what the program can tell without reading.
    `framing` is the wiki's own synthesis, which asserts nothing of one place of a
    source: the page's lead paragraph (the first before its first section), anything
    under a heading `See also` or `Related …`, a sentence about the page or the wiki
    itself (`This page …`, `the wiki`, `is treated on [[…]]`), and a sentence that links wiki pages,
    cites no text and compares or relates them (`compare`, `cf.`, `unlike`, `parallels`,
    `whereas`, `builds on`, `continuous with`, `presupposes` …) — a block is framing where
    at least half its sentences are; so is any block that links wiki pages and cites
    nothing in a section headed for how the page stands to others (`How it stands to …`,
    `Relation to …`, `Comparison …`, `Parallels`, `Connections`, `In this wiki`).
    `listing` is a sentence `Listed in [[list]] under *Section* (saved DATE)`: it is
    always a unit of its own and is checked here (`listing`), against the entry of the
    list's source — the text named as the list's page is — that is this page's by an
    address the page gives, else by its title: its number, whether the date, the section
    and a title given `as "…"` are the entry's (`ok`, `problems`), and whether the
    sentence cites the list's source (`cited`). Everything else is `claim`.
  - Blockquotes are quotations, not claims, and nothing in code, a heading or the Sources
    section is listed. It prints each unit and then the counts — all, by status, by kind
    of source (`source`, `raw`, `facts`, `ann`, a federated namespace, `uncited`,
    `listing`) and by class; `--count` prints only those, `--json` the units,
    `--uncited-listings` the listings that are as their list has them and do not cite its
    source (page, line, the list's file, the entry's number), which a script can mend.
  - A source that is not UTF-8 is read as Windows-1252 (a spreadsheet's export) where
    its head holds no control character; `quote-check` reads it so too.
- `bin/wiki linkify-raw [--write]` — convert plain `raw/<path>` citations in wiki/ to
  `[[raw:...]]` links (skips code and existing links; only where the target exists). It
  changes a text in place and so finds code by position — fenced blocks first, by the
  engine's own rule for a fence's opening and closing lines, then each paragraph's code
  spans by the length of their backtick runs — not by a pattern over the whole page.
  Dry-run by default; doubles as a check, exiting non-zero if conversions are pending.
- `bin/wiki graph-query '<datalog>' [--in V]... [-n N] [--json] | --preset NAME | --presets
  | --test-presets` — query the graph snapshot (entity columns print as refs); `--facts REF…` prints refs'
  current LLM-layer facts as JSON; `--neighbors SEED…` ranks adjacent wiki pages (Ask's graph
  retrieval). Also the MCP `graph_query` tool and a `graph_query` tool in the Ask engine.
  These three grant queries `wiki/search` (`wiki.search/grant`): BM25 over the search index
  as a clause, `[(wiki/search ?q) [[?path ?score]]]` (or `(wiki/search ?q ?n)`), joinable on
  `:node/path` — hits the caller may not read are dropped. The viewer's /graph explorer
  (on the server, `GET /api/graph`) grants it too.
  **The past** ([[graph-store]], "Time travel"; read from the checkout's own store, under
  `GRAPH_STORE=datahike` — "One switch"): `--as-of REV|DATE` runs the query (or `--facts`, `--neighbors`) over the
  graph as it was at a commit, a day (its end, UTC) or a time, saying on stderr which commit
  of the store's that came to; `--since REV|DATE` over only what was asserted after it and
  still holds (both together: a window). `--history REF…` lists what the graph has said of
  each ref — attribute, value, the commit and transaction file that asserted it, what
  retracted it, and the fact's reference; `--said REFERENCE…` resolves references to facts
  (`said:COMMIT/ATTR/REF#VALUE`) in the store, or over the snapshot where there is none (the
  present only). Without a store — `GRAPH_STORE=datascript`, or a clone that has none yet —
  each says so and exits 1: the graph built from the files holds only the present.
  `node scripts/graph.cjs query|check|snapshot` is the same store compiled to node.
- `bin/wiki graph-check [--json] [--only ID,…] [--refs] [--strict] [-n N]` — the graph health
  report (see [[graph-store]]).
- `bin/wiki draft-graph-tx [REF…] [--stale] [--untyped] [--notes] [--max N] [--model ID |
  --response FILE|-] [--write] [--label T] [--slug S] [--cite facts#ID] [--chars N]` — draft, validate
  and file an LLM graph transaction. The model named with `--model` (a models.json id)
  proposes changes (entity maps
  plus `[":db/retract", …]`) given the target pages/notes, their current facts, the
  vocabulary and the valid refs; or `--response` supplies a transaction drafted elsewhere
  (e.g. by the agent in-session; an empty `[]` marks the targets reviewed). It is dry-run
  in-process and, with `--write`, filed under the next number with the targets as
  `:tx/basis`, which marks them reviewed and clears them from the stale queue. `--max`
  (default 12) caps the targets — raise it for a large ingest. **With neither `--model`
  nor `--response` no model is asked**: the targets are printed, one a line, and nothing
  is drafted (exit 0 where a selector asked for the listing, 2 where only refs were
  given) — `ticket:44aab663`, the author's instruction.

**The frame harness** (a stereotype frame filled by a confined world, as proposals)

The frames are in the graph: a stereotype and a world's instance are both `frame:<id>` nodes,
their slots `frame:<id>/<name>`, an instance naming its stereotype with `:frame/prototype`
(the author's instruction, the author's instruction). A frame is read through the frame rules: a slot's
value is the frame's own filler, else its prototype's up the chain; a default is a filler on
the stereotype; a frame's version is the transaction that last changed it
(the author's instruction). What is not committed is on the stage (`stage`, below).

- `bin/wiki frame [stereotypes]` — list the stereotypes in the graph (the stage laid over),
  each with a fingerprint of what it says and the transaction file that last changed it.
- `bin/wiki bench manifest|run|score|rescore|validate|draw|board` — the benchmark from this
  knowledge base's history ([[harness-benchmark]], `ticket:965f3dde`). `manifest [--until DAY]
  [--tip REV]` makes the tasks from the history up to the cut (`bench/ingests.json`,
  `bench/bugs.json`: commits and paths, no answer). `run TASK --contestant stub|plain|harness
  [--model ID] [--turns N] [--tokens N] [--meter raw|charged] [--seconds N]
  [--with-failing-test] [--stub empty|reference|damaged|thinned] [--frames N] [--max-steps N]
  [--lint] [--suite] [--keep]` replays one task in a workspace that holds only the task's
  commit and its past, under a metered budget (40 requests, 400,000 tokens on the raw meter
  and an hour unless told), scores it and keeps the run under `scratch/bench/runs/`.
  `--meter` names what `--tokens` caps: `raw`, every token of every request, cached or not;
  or `charged`, each kind by its weight (uncached prompt 1, cache written 1.25, cache read
  0.1, output 5). A request whose prompt alone is larger than the cap is refused before it
  is sent, and the run says so apart from a cap reached. `--with-failing-test` gives a bug's
  contestant the source of the fix's telling tests with the report, and the run records the
  mode. `score RUN` scores a kept run again; `rescore [RUN…] [--label TEXT] [--family
  ingest|bug] [--lint]` scores stored runs again with no workspace and no model, from each
  run's own diff. `validate ingests|bugs [--limit N] [--task ID]… [--lint] [--out NAME]`
  checks the scorers with no model: the accepted result beside a copy with planted errors
  and a copy with a page left out; each fix's tests before the fix and on it, assertion by
  assertion. `draw [--seed N] [--ingests N] [--bugs N] [--name NAME]` records a seeded draw
  of tasks (`bench/draws/NAME.json`). `board [--out FILE] [--label TEXT]` writes the
  scoreboard: every run with both meters, a bug's two verdicts and its mode. A model is
  asked only when `--model` names one.
- `bin/wiki frame show FRAME` — a stereotype as a world reads it, or an instance slot by slot:
  its own filler, or what it inherits and from which frame. An instance also says what it is
  pinned to: the commit and version of its stereotype when the world ran. It says whether
  it was read at the pin (as of that commit, from a store with history) or live, and why
  (`ticket:8d2ad4f4`). Of a task (`frame show task:<id>`), its text and its worlds, each with
  its stereotype, its verdict and whether it was applied; a retired world is left out and
  counted, and `--retired` lists it too.
- `bin/wiki frame import FILE` — stage a stereotype written as JSON (an id, a title, a doc,
  `applies` with its words and gates, its evidence, perhaps a `prototype`, and its slots, each
  a name, a question, a shape and perhaps a default, a marker, evidence, an `order`, `reads`
  — the fields of its fillers that name pages the world must have read — and `makes`: page,
  edit, graph or review, what its fillers are; and the agenda's keys, `mandatory` true or false
  and `critical` and `cost` from 0 to 9, which rank the order the slots are asked in and make
  a world that leaves a mandatory slot open incomplete; and `after`, the names of the slots
  of the frame it is asked after, which the agenda never asks it before — a name no slot
  has, or a cycle, is refused). A
  sub-stereotype names its `prototype`: its slots are laid over the prototype's, a slot it
  does not give keeps the prototype's place, and its gates are inherited by kind (one of a
  kind the prototype has replaces the prototype's). `"scripts"` names the scripts its worlds
  may run (`wiki.plugin/script!`). `"validators"`, on a slot or at the top, are what its fills
  must hold, each a `name`, a `kind` (prose, datalog, script or fn), a `grade` (trivial,
  serious or fatal), a `message` and its check (`prose`, `query` or `script`), perhaps with
  `when` (fill or applied) and `needs` (the other slots it reads: without a fill of each it
  is not applicable). They are inherited by name (frame-store-harness-for-llm-agents).
  A file of the form `{"proposals": [...]}` is the proposal prototypes instead
  (`libs/wiki/resources/wiki/frame-proposals.json` ships them): each an `id`, the kind it
  `proposes` (page, edit, graph, review or promotion), a title, a doc and its `validators`, which every
  slot that makes that kind inherits for each item it makes (`ticket:58bf9027`).
- `bin/wiki frame changelog REF [FROM] [TO] [--json]` — what changed in a stereotype between
  two moments (a commit, a day or `now`; TO defaults to now), slot by slot: the slots added
  and removed, each field of a slot that changed, and what the frame says. It is read
  through the rules, so a prototype's change shows on its sub-stereotypes, marked with the
  frame it came from. FROM defaults to the parent of the commit that last changed the
  stereotype's chain, or HEAD where that change is not committed. Given a world's frame, it
  runs from the world's pin to TO (the one argument): what an upgrade reads. The past is
  read from a store with history (`wiki.graph.temporal`); without one it fails and says
  why (`ticket:9fc5c1ac`). A change to the frame's difference pointers (`differs`) or
  refinement links (`refines`) is said link by link, by the stereotype each leads to:
  added, removed, or changed in its why, its condition, its rank or the frame it is the own
  of (in `--json`, the change's `links`; `ticket:7c657e6f`).
- `bin/wiki frame candidates "TASK" [--data DOC]…` — every stereotype with its words on when
  it applies and how each of its gates (its own and its prototypes') comes out for the task,
  those that apply first. A gate is a map of one kind: `data_min`, `data_max`,
  `data_namespace`, `data_suffix`, `task_mentions` or `task_lacks` (the task's words), `mentions` or `lacks` (the task's words or the first 1500 characters of any of its documents — frontmatter, title, opening — so a recipe given to "Ingest this" is still a recipe; ticket:430d5c61); a kind not known fails.
  It writes nothing: a document of raw/ that is not text is gated by the `source:` ref of its
  extraction, made or not.
- `bin/wiki frame run STEREOTYPE "TASK" --model ID [--draft-model ID] [--per-slot] [--parallel K] [--data DOC]… [--max-steps N]` — one
  world: the stereotype's slots filled for the task, by the model named, which must be given.
  With `--draft-model`, non-synthesis slots (those with `:slot/tier` `"draft"`, or without
  `:slot/makes` when unset) are asked of the draft model, recorded on `:frame/draft-model`
  and shown by `frame show`. With `--per-slot`, each slot is asked as a self-contained
  question over the shared cached prefix and the settled frame state (`slot_traces`),
  avoiding the chat formulation (the author's instruction, the author's instruction).
  `--parallel K` (1 unless given) is how many requests the world may have at a time: the
  slots made from one list, and the frames that are parts of one slot, are asked side by
  side (frame-store-harness-for-llm-agents, "A frame made of parts"; the author's instruction).
  It is refused when one of the stereotype's gates fails. The world is one conversation that
  is only added to: the task and its documents (`source:`, `raw:` or wiki refs, paths
  under the knowledge base, or a world's frame, `frame:task-<id>/<stem>`, shown as `frame
  show` prints it and readable by the world, its sibling worlds still not: a generalizer's
  data; or a promotion sent back with the operator's critique, `review:<id>`, for the
  generalizer that revises it), the stereotype, then for each slot the harness's question, the world's reads
  (`read_page`, `search_wiki`, `graph_query`), the scripts it ran (`run_script`: only the
  frame's, each answered with a description of what it did) and its `fill_slot` call. It
  may also patch a slot it filled before (`patch_slot`), excuse a serious or trivial
  violation (`excuse`), or say its frame does not fit and go on in one that does
  (`switch_frame`: its prototype re-pointed, its fills kept and judged again, the new
  frame's slots asked in the same conversation; the author's instruction): see
  frame-store-harness-for-llm-agents (ticket:9f2a17e4, ticket:5ab01786).
  **A fill is checked before it is recorded** (the author's instruction, the author's instruction): a
  page a field of `reads` names must have been read with `read_page` in the world; a `page`
  filler is a new page, whole (a ref no page has, its Markdown with a `## Sources`); an
  `edit` filler's `old` text occurs exactly once in a page of wiki/. A fill that does not hold
  is answered with what is wrong, and the world fills again. **A list slot may be filled an
  item at a time** (`more: true`; at most 60 items), each item with its steps of its own, so a
  world reads before each page it writes. **A world can see a page** (the author's instruction):
  `view_page` shows it a page of a PDF (by its `raw:` ref, or the `source:` ref of its
  extraction, and the page as the `--- page N ---` markers number it) or an image file, as
  an image after the tool's answer — for what an extraction garbled or never had (a figure, a
  table, a formula, an OCR's misreading). A page is rendered with its long edge at most 1568
  pixels, a world is shown at most 40, and its log keeps none of their bytes. A task's
  `--data` may be an image (png, jpeg, gif, webp): it is shown in the opening, after the
  task's text. A model whose `models.json` entry says `"images": false` is refused them. It
  fills its frame in a
  reading of its own: the graph with its task and instance laid over it and each fill as it is
  made, so its `graph_query` (given the frame rules where its query takes `%`) sees its own
  fills and no other world's. When it ends, the task, the instance and its fills are staged.
  To try several frames on a task, run it once for each with the same description and data:
  their logs are filed together under `scratch/frames/tasks/<task>/`, the task's id made from
  its text and data, as `<stereotype>-<fingerprint>.json` (the whole conversation, with what
  each request read from the cache and wrote to it) and `.md` (for reading). Picking the
  candidates, judging the worlds and making the edits are for the session that runs it
  (the author's instruction, the author's instruction, the author's instruction).
- `bin/wiki frame orchestrate "TASK" --model ID [--world-model ID] [--draft-model ID] [--probe]
  [--per-slot] [--parallel K] [--data DOC]… [--frames N] [--frame ID]… [--max-steps N]` — the same three steps done by a model: of the stereotypes whose gates
  pass, the orchestrator's model picks the most relevant (at most N), or `--frame` names the
  first worlds' stereotypes instead (each must pass its gates; nothing is picked) — the way
  to test a switch, a world started where it does not fit (`--frame ingest-source` with a
  recipe for data: the world switches to `ingest-recipe` in place and goes on); `pick` and
  `judge` receive a bounded task brief (`render-task-brief`) rather than full document text;
  a world of each is run
  (the first alone, the rest once its first request is answered, so they find the cache
  warm), and the worlds are judged. With `--draft-model`, `pick`, tie-breaking `judge`, and
  non-synthesis slots use the draft model (recorded on `:frame/draft-model`). With `--probe`
  (when trying more than one frame), candidate worlds pause before main-tier synthesis slots
  (filed on disk so mid-probe stops remain resumable), are judged once, losers are recorded
  as lost at probe, and only the winner resumes to complete synthesis. With `--per-slot`,
  worlds run in per-slot non-chat mode. They are ranked by a fixed order over their summary
  frames: no unexcused fatal violation, then fewer mandatory slots open, then a lower cost
  of the next steps, then fewer displaced defaults. When one world stands alone at the top,
  the judge chooses it deterministically without calling a model; on a tie, the model
  chooses among those tied at the top and writes why. A choice below the top is overruled, and the note says so. The
  verdicts are staged on the instances, each with its summary frame (`:frame/summary`), and
  it prints the chosen frame's ref (the author's instruction;
  frame-store-harness-for-llm-agents, "The judge's order is fixed"). A world that
  switches goes on in the stereotype it switched to and is judged as a world of it; no
  other world is started for it, and the judgment file names the worlds that switched
  (`switched`; ticket:5ab01786, the author's instruction). The same run can be started from the
  viewer (`/ui/run-task`, `POST /api/run-task`), where it is a job of the server's and its
  events are streamed as it goes (frame-store-harness-for-llm-agents, "Running a task
  from the viewer"; the author's instruction). The lines printed here are its events' lines.
- `bin/wiki frame judge TASK [--json]` — check a task's judgment after the fact, without a
  model. It ranks the task's worlds by the same order twice: from the summary frames
  recorded with the verdicts, and from the frames as the graph holds them now. It prints
  both rankings with each world's keys, says whether they agree, and says whether the
  recorded choice is among the worlds tied at the top. It exits 1 when the choice is not
  (ticket:5f771056, the author's instruction).
- `bin/wiki frame check WORLD [--stereotype ID] [--when fill|applied|all] [--now] [--record]` —
  run a stereotype's deterministic validators (Datalog queries, scripts, functions, and the
  built-in `reads` and `makes` checks) over a world's frame: the world's own stereotype as
  it is now, unless `--stereotype` names another, as an upgrade is evaluated
  (frame-store-harness-for-llm-agents, the author's instruction, the author's instruction). Those run
  at fill time are judged as of the world's then, the parent of the commit that brought its
  frame, with the frame laid over it; those run once it is applied are judged as of now. With
  no store with history, an uncommitted world, or `--now`, all are judged as of now, and it
  says why. It prints each outcome with its grade and its time: holds, violated (with its
  rows), n/a where the frame has no fill of the slot, unjudged for a prose validator,
  skipped for one run at another time, off for one a sub-stereotype switched off, excused
  for a violation the world excused (its rows those excused). It exits 1 when a fatal one is violated. It writes
  nothing unless `--record`, which stages the results (`:validation/*`, with
  `:validation/as-of`); with `--record`, `--stereotype` is refused. Cleanup runs
  `--when applied --record` after `build-index`: the post-apply validators over the
  knowledge base as applied (ticket:f7830d62).
- `bin/wiki frame refine WORLD TO [--model ID] [--max-steps N]` — take up a refinement
  proposed for a world (SEM-15): the refinement link of the world's stereotype to TO must
  hold over its fills now, and the world must not have been refined before (a world that
  switched is refined from the stereotype it switched to). A
  world of TO is begun on the same task (its text and documents read again from the task's
  log; they must make the same task), pinned at TO's version now, with the world's fills
  carried over: each slot TO has by the same name, checked again by TO's validators, a
  fatal violation leaving the slot open. It is staged, and the world refined is marked
  `:frame/refined-to` it. Without `--model` no model is asked: the new world is begun,
  ended where it stands and filed, its other slots open (`not_run`). With one, it is run as
  `frame run` runs a world, asked only the slots left open (frame-store-harness-for-llm-agents,
  `ticket:7c657e6f`).
- `bin/wiki frame switches [STEREOTYPE]` — the switches of worlds whose stereotype did not
  fit (`switch_frame`; each a `:switch/*` entity, numbered within its world), from
  STEREOTYPE where given: each with its complaint, the stereotype switched to, and the
  difference pointer it followed. A switch that no pointer led is marked a *candidate
  pointer*, for the generalizer to propose as one (SEM-17); one that named nothing where no
  pointer held went nowhere, and the world stayed in its frame. Worlds that switched before
  switches were made in place are listed too, marked as having ended
  (frame-store-harness-for-llm-agents, ticket:9f2a17e4, ticket:5ab01786). It reads the
  graph and writes nothing.
- `bin/wiki frame upgrade WORLD [--to COMMIT|now] [--record] [--json]` — upgrade a world's
  frame to its stereotype as of TO (default now), in a reading made for the purpose. It
  prints the changelog from the pin, what the rebase did for each slot (kept, a conflict
  kept, follows the new default, inherits, added, open, or orphaned), and the new version's
  validators over the rebased frame, each judged as of its time. Then it prints the fixes
  they ask for (review items, `refine-page` runs, fills of mandatory slots left open),
  never applied. The world's fills and pin are not changed. A dry run unless `--record`,
  which files the serious and fatal fixes as review items and stages an upgrade record
  (`upgrade:<world>/<from>-<to>`). It needs a store with history, as the pin is read in the
  past (frame-store-harness-for-llm-agents, the author's instruction, `ticket:29cd28f4`).
- `bin/wiki frame write WORLD [--apply] [--record] [--skip STEP|REF]… [--corrected-by VWORLD] [--check]` — what a world's frame proposes,
  written as it proposed it: the apply phase's deterministic part (the author's instruction).
  `--check` is the apply view's Check by hand, asking no model: the plan checked as of now
  with its verification's corrections and recorded (staged), then printed as recorded — a
  world applied in part has its steps done kept done and what is left recorded as the next
  steps of the same plan. In a world applied in part the steps done or skipped are listed
  as recorded ("done already"), never checked again as new steps, and neither applied nor
  recorded again. A verification's review items have step ids of their own,
  `verified-<its task>-<slot>#<n>`. Each
  filled slot that says what it `makes` is written its way: new pages to `wiki/<ref>.md`
  (never over a page that exists), exact edits of wiki/ pages (each `old` text found once,
  the edits of one page in order), the graph's judgments staged (the schema's attributes
  only, a ref attribute's values made lookups), review items filed,
  additions — paragraphs put at the end of the section a heading of the page names, or
  before its closing sections; refused where the page is not written yet, the heading is
  not there once or the page holds them already — after the pages and edits, and promotions — changes
  to a stereotype — filed in the review queue as kind `promotion`, never staged (each refused
  where its tx-data reaches beyond its stereotype, changes nothing, rests on worlds that are
  not independent, or the stereotype has moved since the world read it). Each item is
  checked by the validators of its kind's proposal prototype as of now, the ones its world's
  fill was checked by (`ticket:58bf9027`): a fatal one keeps it from being done, with the
  text the world was told (a judgment with a key or a value the schema does not take is
  refused whole, never trimmed), and the rest are shown to be looked at — among them a
  quotation not found in the extractions a page or an edit cites (`wiki.quotes`: letters and
  digits compared, so line breaks, hyphenation and an OCR's stray spaces do not count; a
  double quote after a digit or a fraction is an inch mark, `½" dice`, not a quotation —
  ticket:013a1e19). Any slot that `:slot/makes` graph judgments is staged so: ingest-recipe's
  `recipe_record` proposes the page's `:recipe/*` record that way. The
  writer's own guards stand behind them, and where the graph has no prototype of a kind the
  dry run says so. Without `--apply` it writes nothing and says what it would do and what
  does not hold. Each step is printed with its id in brackets, `[<slot>#<n>]` (its item's
  place in its slot's fill, stable for a given world). `--skip` leaves out what the session
  declines, by a step's id, the item's whole ref (`<world>/<slot>#<n>`), or the ref a
  proposal would write. **Each step is done only as the capability the plan is made into
  allows** (the author's instruction, the author's instruction, `ticket:b6474c8d`): a token, minted with
  the root secret, that allows `apply` and lists in an `act` caveat the acts of the steps
  that hold and are not skipped. Those acts are `write=wiki/<page>.md`, `edit=wiki/<page>.md`,
  `stage=<ref>`, `review=<ref>`, `promote=<stereotype>` and `record=<world>`, and nothing that
  is not a page of wiki/: no code, nothing of raw/. The dry run prints the acts, and any
  step's act that cannot be covered. A step the token does not cover is refused, and said
  (`refused: [id] …`). `--record` stages the plan's record for the apply view (each step a
  `plan-step`, `<world>/<slot>#<n>!step`: what it does, its acts, its problems and warnings,
  accepted or skipped); with `--apply`, what came of each step too
  (frame-store-harness-for-llm-agents, "Applying a world: the plan made a capability").
  The view's Check and Apply are `POST /api/frame-check` and `POST /api/frame-apply`
  (`{"world": …}`, the operation `apply`). Apply is done under the request's token narrowed
  to the recorded plan's accepted steps. After `--apply` it makes
  `graph/db.json` again from the checkout as written (it applies nothing to a store), runs
  the world's stereotype's post-apply validators (`:validator/when "applied"`) over it,
  prints them, and stages their results on the world (ticket:f7830d62). Saying what
  applying came to (`:frame/applied`) is the session's, or cleanup's (`frame cleanup`). Worlds may run the same
  quotation check as the script `check-quotes`. With `--corrected-by VWORLD`, a verification
  of the world (`frame verify`), the verification's corrections are taken in the proposals'
  text first, in order, each an exact replacement found once. A correction that no longer
  applies is said and left out. Every check above then meets the corrected text, and the
  verification's review items are filed with the world's (ticket:c2cc05a7).
- `bin/wiki frame verify WORLD [--model ID] [--max-steps N]` — verify a world before it is
  applied (frame-store-harness-for-llm-agents, "A world is verified against its sources";
  the author's instruction, ticket:c2cc05a7). It runs one world of `verify-world`, the apply
  phase's first stereotype, given WORLD as its task's data, through the world loop
  (`wiki.frame-verify/verify!`), and stages it. The world reads WORLD's proposed pages and
  edits against the extractions they cite, and fills the claims checked (holds, wrong or
  not_found, with the source's words), the faults, the exact corrections, the review items
  and a verdict (faithful, corrected or doubtful). WORLD is left as it is. The command
  prints the verdict and, where there are corrections, the `frame write … --corrected-by`
  that takes them. Without `--model` nothing is asked: WORLD's verifications are listed, as
  `frame show WORLD` lists them under *Verified*. The stereotype ships as
  `libs/wiki/resources/wiki/frame-verify-world.json`, and `frame import` stages it.
- `bin/wiki frame collisions WORLD… [--json]` — before a batch of worlds is applied, where
  their plans meet (frame-store-harness-for-llm-agents, *A batch of worlds: where plans
  meet*; `wiki.frame-collisions`, ticket:e8f60ae6). Every plan is made against the wiki as
  it is, so the second of two worlds that edit one page meets a page the first changed.
  `frame write` never misapplies such an edit — one whose `old` text is not on its page
  exactly once is refused, when the plan is made and again as it is written — but only at
  apply. This lists it before: each page more than one of the worlds edits and, for every
  two of them, whether the texts they replace overlap on the page as it is and — tried in
  memory, as `frame write` makes an edit — whether each world's edits still apply after the
  other's: `independent` (either order), `ordered` (one order only; `first` names the world
  to apply first) or `conflict` (neither order: one of the two must be planned again after
  the other is applied). It also lists an edit that does not apply to its page even alone
  (`stale`), a new page two worlds both propose (`planned_twice`: only the first applied
  writes it), and `order`, the worlds in an order in which every ordered pair applies (null
  where the pairs contradict one another). Two worlds of one task are never a pair: they
  are candidates, of which one is applied. It reads the worlds' frames in the graph and the
  pages on disk, asks no model and writes nothing; it exits 1 where something cannot be
  applied as planned. `--json` prints `{"worlds", "pages": [{"ref", "worlds", "pairs":
  [{"a", "b", "overlap", "a_then_b", "b_then_a", "verdict", "first"}]}], "stale",
  "planned_twice", "order", "conflicts"}`; `a_then_b` lists the steps of `b` refused after
  `a`'s. **Report only**, and never counted in the exit code: `reviews_repeated`, the
  review items of different worlds whose questions are alike (`review-repeats`: of the
  words of four letters or more either question has, three in ten or more are in both),
  each pair with the refs both are about and its likeness — so the operator can be asked
  once what several worlds of a batch each ask. Nothing is refused or merged by it.
  An **addition** (a part of a work adding to a page) is tried as `frame write` makes one:
  on the page as it is or, where the page is not written yet, as the world of the batch
  that plans it proposes it — `additions` lists each with the world it comes `after`, which
  `order` puts first; one that does not apply is in `stale` with `why`. `works` lists the
  works the worlds are parts of, their worlds in the order of their parts, which `order`
  follows where nothing else decides. The UI `plans` (`/ui/plans`) shows the report for
  every world that waits to be applied.
- `bin/wiki frame work begin TITLE --data DOC… [--words N] [--page REF]`, `frame work show
  WORK [--json]`, `frame work run WORK N… --model ID [--max-steps N] [--parallel K]`, `frame
  work record WORK N WORLD` — a work ingested in parts ([[frame-store-harness-for-llm-agents]], *A work
  ingested in parts*; `wiki.frame-work`, ticket:e8f60ae6): a document too long for one
  world, or a work of many files. `begin` makes the work's frame, `frame:work-<id>` (an
  instance of the stereotype `work`), on the stage: each document given is a part, and one
  over the bound (`--words`, 12,000 unless given) is cut at its own divisions — its
  `--- page N ---` markers, else its Markdown headings from the highest level down, else
  its paragraphs — into parts under it, neighbours kept together while they fit. Nothing is
  written or copied: a part is the document's ref and its lines
  (`source:garnet-manual.txt#lines=1-274`), which any task's `--data` may name, and the
  script `split-document` says the same parts to a world that asks. `show` prints the frame
  as a part's world reads it: the parts, which are done, and every page planned so far.
  `run` runs one world of the stereotype `ingest-part` on each part N named — its data the
  part and the work's frame — and records it: one after another, or with `--parallel K` up
  to K side by side, each shown as it fills what the others have planned, so that a page
  one has planned is refused the others (they add to it), the parts recorded at the end in
  their order. Each part says how it came to be — `file`, a document of its own, which has a
  source page; or `cut` from one document by the bound, which has none and adds to the
  document's one source page (`--page`, or the page the first part cut from it plans) —
  and a part's world is held to it. `record` adds a world's `planned_pages` to the work's
  frame by hand (a world the orchestrator chose, say), and is refused by the frame's own
  validator where a page would be planned by two parts. These are the entry phase only: a
  part's world is verified, applied and cleaned up after as any world is. The stereotypes
  ship as `libs/wiki/resources/wiki/frame-work.json` and `frame-ingest-part.json`, and
  `frame import` stages each. The UI `works` (`/ui/works`) lists the works and shows each
  by its parts.
- `bin/wiki frame retry WORLD [--from VWORLD] [--model ID] [--limit N] [--max-steps N]` —
  restart a world in place from what its verification found
  (frame-store-harness-for-llm-agents, "A world restarted from its verification";
  the author's instruction, the author's instruction, ticket:aa09dd2d, ticket:af120791). The findings are
  each fault of VWORLD (the newest verification of WORLD that found something and that no
  retry was made from, unless `--from` names one), placed on the slot and item of WORLD it
  is on, and each deterministic check of WORLD's frame that fails now. They are said to the
  world as instructions by one function (`wiki.frame-instructions`, in the words of
  `frame.json`'s `retry`). Those slots are reopened, their fills kept as superseded fills;
  the world's own conversation is taken up again from its log with the instructions as
  they are and the first reopened slot asked; it fills again, each fill checked as any fill
  is, and is staged, the retry recorded as `<world>/~retry-<n>` (`:retry/*`). It is then
  verified again (`frame verify`'s world), and retried from that verification while it
  leaves a fault no correction settles, up to `--limit` rounds (2) and three retries of a
  world in all. A world applied is never retried. Without `--model` nothing is asked: the
  instructions and the slots it would reopen are printed. The apply view's **Retry from its
  verification** is `POST /api/frame-retry` (`{"world", "from"?, "model"}`, the operation
  `ask` of the model named), run as a task run.
- `bin/wiki frame resume WORLD [--model ID] [--max-steps N]` — take up a world, or the task
  run that names it (WORLD may be `task-run:<id>`), where it stopped
  (frame-store-harness-for-llm-agents, "A world stopped, and resumed"; ticket:0c0ebf86,
  ticket:408609db). A world is stopped when a provider refused it, a cancel or a stopped
  server cut it short, or its verification reached no verdict; its log says why and
  whether that passes (a usage limit until a date, a 5xx or timeout soon). Only the slots
  left open are asked, in a new conversation told what stood (`frame.json`'s
  `resume_note`); a world of which part of the plan was applied keeps its filled slots as
  they stand (`resume_frozen`), and what it fills now is recorded as the next steps of the
  same plan. Resuming a run goes on as the run would have: the other worlds it stopped
  resumed, the judge (where it had not chosen), the verification, the plan checked — up to
  the approval. Without `--model` nothing is asked: the state, why, the slots a resume
  asks and what follows are printed. A world untouched for 14 days is dormant (still
  resumable); a retired one is not. The views of a run's progress and of a task run have
  **Resume** (`POST /api/frame-resume`, `{"world" | "run", "model"}`, the operation `ask`
  of the model named).
- `bin/wiki frame cleanup WORLD [--dry-run] [--fact facts#ID]` — the cleanup after a world was
  applied, as one script (`wiki.frame-cleanup`, the script `cleanup-run`; `ticket:a029553b`,
  the author's instruction). In order: the request that started the run recorded as a fact (the one
  `--fact` names, else one already quoting the task's text, else the task's words and data);
  `:frame/applied` staged on the world, generated — the pages written, the edits made, the
  judgments in the graph, the review items filed, what was not applied, and the post-apply
  checks' outcomes; the stage committed (`stage commit`, citing the fact, its basis each
  page written or edited); the index (`build-index`); the post-apply validators recorded
  again and filed where they say anything new; whether the WikiKit fixtures are due (said,
  never written: they are the code tree's); `check-links` (a line about the run's files or
  pages stops it, the rest is reported); the run's pages and sources embedded again where
  they changed, after the server's `/v1/models` names the index's model and an unchanged page
  re-embedded keeps its vector (cosine above 0.95; otherwise the index is put back as it was),
  one cleanup's build at a time — skipped, saying so, where no embedding server is named; the log's entry; the run's own files (pages, sources, its
  `graph/llm` files, its review items, never `raw/`) committed by `wiki.edit/git-commit!`, and
  then `facts/`, `log/`, `index.md`, `embeddings/` and `graph/summaries/` whole in a commit of
  their own (the author's instruction); the ingest queue's item done: the finished run's own, which
  names the world (awaiting integration, the author's instruction), or an upload the run ingested — a
  world with none is fine. Each
  step looks first at whether it is done, so every one is safe to run again, and a second
  cleanup does nothing; it stops at a step that fails. It does not begin where nothing of the
  world is applied, or where a page the run edited has other changes too; it files only the
  run's own staged statements and leaves what else is staged (the author's instruction). `--dry-run` says what each step would do and writes nothing.
  In the viewer it begins by itself once Apply has done a step (`POST /api/frame-apply`
  answers with the job, `"cleanup"`; ticket:99c6f1c2, the author's instruction), and the command
  `frame-cleanup` (Clean up again) begins it by hand (`POST /api/frame-cleanup`, operation
  `edit`); either runs on the server in the background and lays the graph over the store,
  never applying it. Its steps are followed as they come by `POST /api/frame-cleanup-events`
  (a stream of Server-Sent Events, ticket:691155aa) and read so far by `POST
  /api/frame-cleanup-status`, both operation `apply`.

  **A document of the data that is not UTF-8 text is extracted first** (`frame run` and
  `frame orchestrate`; the author's instruction): a document of raw/ (a PDF, a Word file …) is read
  in its extraction in sources/, the path `extract` writes (mirroring raw/'s folders:
  `<name>.md`; a PDF's older extraction is `<name>.txt`). An extraction already there is used as it
  is, never made again; otherwise it is made by extract's own code (`wiki.extract/extract-raw!`)
  and the command says on stderr what it extracted. The worlds are given the extraction's
  text under its `source:` ref and told the `raw:` ref it came from, so they cite the source by
  page; the task names both. A scan with no text layer is refused (render and transcribe
  it), as is a document outside raw/ that is not text. The knowledge base's plugins are
  loaded before a world is offered its frame's scripts. The orchestrator's own requests (its
  pick and its judgment) have no tools: only the worlds run scripts.
- `bin/wiki frame promote ITEM [--apply]` — act on the operator's answer to a promotion (a
  review item `frame write` filed; [[review-queue]], "Promotions"; ticket:dc107616). An
  answer that begins `accept` (or `yes`) stages the proposal's tx-data, citing the answer's
  fact, unless the stereotype has changed since the proposal was composed: then it is
  refused. One that begins `reject` (or `no`) stages nothing. With `--apply` it does so and
  resolves the item, saying what was done; without, it says what it would do. An item not yet
  answered is left waiting. An answer that begins with neither word is the operator's critique
  (ticket:a189d573). It is recorded on the item (`:review/critique`), which is resolved as sent
  back to the generalizer, and the command that reruns the generalizer is printed: `frame run
  generalize-frames "…" --data <each world it rested on> --data review:<id> --model ID`, the
  model for the operator to name. The revised promotion names the item it `revises` and is
  filed as a new item citing it ([[review-queue]], "Promotions"). The command exits 1 only
  for an answer it cannot read.
- `bin/wiki frame retire [--older-than DAYS] [--stage]` — the pruner, which the cleanup
  stereotype `cleanup-retire` runs (ticket:2e328aca; frame-store-harness-for-llm-agents,
  "The workers are cleanup stereotypes"). It lists the unchosen worlds of every task that one
  of its worlds was chosen for or applied, when the task was first written more than DAYS
  (default 30) days before today. These are the health check `worlds-to-retire`'s worlds, by
  the same query, except that the check measures from the graph's newest transaction. With
  `--stage` it stages `:frame/retired true` on each, which `stage commit --cite facts#ID`
  files. Without it, it is a dry run. Nothing is deleted: the worlds stay in the graph and
  their logs stay under `scratch/frames/`. Listings leave a retired world out (`frame show
  task:<id>`, the inspector's lists of worlds). A world already retired, staged or committed,
  is not listed again.

**The stage** (facts laid over the graph before a commit; the author's instruction)

- `bin/wiki stage [show]` — print what is staged: `graph/stage.json`, a transaction outside
  git that every reading lays over the graph after the working tree's transaction files, so
  what is staged is in the graph a command, the server or a world reads, and no store is
  written (the author's instruction).
- `bin/wiki stage add FILE` — stage the tx-data of a JSON file (in the LLM layer's form).
- `bin/wiki stage commit --cite facts#ID… [--label T] [--slug S] [--basis REF]…` — file what is
  staged as the next `graph/llm/` transaction, after a dry run over the graph, and empty the
  stage; then commit that file to git with the change. What the stage cites already (`frame
  promote` stages a promotion citing the operator's answer) is filed with what `--cite`
  gives, so `--cite` may then be left out. It warns, without refusing, when what it files
  changes a stereotype and cites no operator's answer to a promotion (a change by hand is
  allowed: the author's instruction).
- `bin/wiki stage clear` — empty the stage.

**Moldable UIs**

- `bin/wiki ui [NAME [--state JSON] [--panes] | NAME --prompt TEXT [--model ID] [--write]] | --check |
  --vocabulary` — the [[moldable-ui]] documents in `ui/`: list them, print one drawn as
  HTML (or its pane tree as JSON with `--panes`), ask a model for designer commands that carry out a request (`--prompt`: the
  commands and a summary on stderr, the resulting document on stdout, saved with
  `--write`; prompts in `libs/wiki/resources/wiki/ui.json`, logic in `wiki.ui-prompt`), check every document and
  composite component — each well-formed document is also **drawn over the graph as a
  test** (a failing query is a problem; exit 1 on problems; a `warning:` line — a table
  with `:views` and no `:sort` slot, `ticket:856be89e` — is counted apart and does not
  fail it) — or print the component
  vocabulary as JSON. Run `--check` after editing anything under `ui/` or a graph
  attribute the examples query.

**Review queue**

- `bin/wiki review [list [--open|--answered|--resolved|--all]] | add "question" [--about
  REF]... [--kind K] [--detail T] | show ID | reply ID "text" | resolve ID "what was done"`
  — the [[review-queue]]: questions for the operator that the sources do not settle, each a
  committed entity under `graph/review/`. `add` files one (kinds: unsourced, contradiction,
  transcription, gap, question); `reply` records the operator's answer as a fact and links
  it (the `/ui/review` page does the same through `POST /api/reply`); `resolve` marks it
  done, saying what was done (the page's *Resolve…* does the same through `POST
  /api/review-resolve`). With no arguments it lists what is open or answered.
- `bin/wiki ticket [list [--open|--doing|--done|--all]] | add "title" [--kind K] [--about
  REF]... [--after ID]... [--part-of ID] [--cites facts#ID]... [--detail T] | show ID |
  start ID --as NAME | stop ID (--as NAME | --force) | done ID "what was done" | drop ID
  "why" | reopen ID` — the [[tickets]]: the work on the knowledge base and its tool, each a
  committed entity under `graph/tickets/`. `add` files one (kinds: feature, bug, chore,
  idea), citing the fact it was asked for in; `start` takes one for NAME and is refused when
  it is already assigned or being done (a ticket is a lock between agents), `stop` gives it
  back; `done` and `drop` close it, saying what was done or why. The
  `/ui/tickets` board files one through `POST /api/ticket`, and a note on one through
  `POST /api/reply`; its *Start…*, *Done…* and *Drop…* do what `start`, `done` and `drop`
  do, through `POST /api/ticket-start`, `/api/ticket-done` and `/api/ticket-drop`. With no
  arguments it lists what is open or being done.

**The Datahike store**

- `bin/wiki store [status] | cut [--again] | forward … | bring | conflicts REV | sweep | collect` — the clone's Datahike
  store and its branches ([[graph-store]], "A store per branch"), which `build-index` brings
  on by itself; these are its steps by hand. With no arguments: the store's id and where it is, each git branch's store
  with the commit it has been brought to, what is retired and until when, and what this
  checkout would read. `cut` makes the store of the branch checked out, beginning at the
  newest commit of its line that a store here has (empty where none has); `--again` retires
  a store the branch has that can no longer be brought along, and makes it again. Whatever
  changes the store takes its lock file, one process at a time. `bring` is the graph's step
  of a merge, and of any commit ([[graph-store]], "Merging"): it brings the store of the
  branch checked out to the head of its line by the replay, as `forward` does (one way of
  bringing a store on). Every merge commit still
  to be applied is compared first; with a conflict — a fact of the LLM layer that the order
  of the two sides' transaction files would decide — nothing is applied, each conflict is
  printed with both values and the files that stated them, and it exits 1, until a
  transaction file committed after the merge states the attribute. A store whose branch
  main was merged into is rewound to where its line still begins, and the state it leaves
  is kept as a retired branch for 90 days. A step a killed process left unfinished is done
  again whole from the store's last mark (what it left retired); a
  store that stands nowhere yet is made from the history, whose merges are not compared.
  While a conflict is unsettled `store` (status) says that nothing after the store's commit
  is read. `conflicts REV` makes the same comparison before
  git merges, between the branch checked out and `REV`, writing nothing (exit 1 if there
  is a conflict). `sweep` retires the
  store of every git branch that is gone: kept under `retired/<date>/<name>`, not deleted.
  `collect` removes the retired branches kept for more than 90 days (counted from the day
  each was retired, never by git's dates) and what no branch reaches — never a live
  branch's history — and
  prints what it removed; both also run by themselves after `bring` and
  `forward` have written (the sweep always, the collection only when something is due:
  the author's instruction). Where there is no store it says so and does nothing: one is made by
  `store forward`. `WIKI_STORE` names another directory
  for the store than `wiki-store/` in the repository's `.git`.

**Ingest queue**

- `bin/wiki ingest-queue [list [--all | --waiting]] | wait [--timeout SECONDS] | start ID | done ID` — the
  [[ingest-queue]]: sources the operator uploaded at `/ui/ingest`, which the server filed
  in `raw/` and committed, each where it stands — its run's state (the author's instruction):
  filed, starting, taken, running, waiting (for the operator's approval of its plan),
  cleaning, stopped, failed or done, and why. `wait` blocks until an upload is filed that
  no run or session has taken, prints it and exits — run in the background by an agent
  session, its exit is what wakes the session; what waits for the operator wakes no one.
  `start` takes a filed upload (or one whose run failed) to ingest by hand, and `done`
  marks one done by hand (refused while its run goes, waits or is cleaned up after). With
  no arguments it lists what is not done; `--waiting` only what waits for approval.

**Journal**

- `bin/wiki [--root DIR] init [--from DIR]` — **make a directory a knowledge base**
  (the author's instruction: "an `init` command that initializes the wiki directory, creating the
  various core files, including the meta documentation"). It writes the schema (`AGENTS.md`,
  `ABOUT.md`, `CLAUDE.md`), the namespaces, the graph's vocabulary (`graph/schema.json`,
  `graph/types.json`), the UI documents and components, the tool's documentation as wiki
  pages, the facts and the log (each its first month's file: one fact, one entry), `.gitignore` and `.gitattributes`, makes
  `raw/`, `wiki/`, `sources/`, `annotations/`, and then builds the graph (folded from the
  files: there is no commit yet, so no store) and the index, so
  the directory can be served and searched at once. Where the directory is not inside a git
  repository it is made one (nothing is committed). **Nothing that is there is written
  over**: run in a knowledge base, it adds only what is missing.
  - What it writes comes from a *template* (`wiki.init`; `libs/wiki/resources/wiki/init.json` says
    what is in one): bundled with a built program (`clojure -T:build` runs `init --export`
    into the jar and the image), or taken from a knowledge base — `--from DIR`, or the
    checkout `bin/wiki` runs from.
  - **The meta documentation** is every page the index lists under *Meta*. Those pages come
    with what they need and without what a new knowledge base cannot have: each page's category, summary and type (one graph
    transaction), a link to a page outside the template as its text, and a citation of a
    source, a raw file, a note or a federated page as the plain reference. Code — a span, a
    fenced block — is left as written.
  - **Examples come with it** (the author's instruction: "Can we synthesize some examples? Those are
    pretty important for moldable stuff"). A few invented pages — a person and her teacher
    ([[example-author]], [[example-teacher]]), a work and a chapter of it ([[example-work]],
    [[example-work-chapter]]), a concept and a broader one ([[example-concept]],
    [[example-broader-concept]]), a recipe and a technique ([[example-recipe]],
    [[example-technique]]) — are Meta pages, so they are in the template with what the graph
    says of them (types, authors, years, relations: every assertion of the LLM layer about a
    template page, less any relation leading out of the template) and with the one example
    question put to the review queue about them, and the ticket a view names as its example
    (less the facts it cites). So does the invented entry of the log that the views of a log
    entry name (`ticket:cf14e603`, the author's instruction): it comes as it was written, in the
    file of its month, if it mentions template pages alone, and a new knowledge base's own
    first entry follows it. The invented fact the views of a fact name (`ticket:a7ccd43a`)
    comes the same way, beside the one fact, and the example page's citation of it stays. (Run in a knowledge base that is
    one already, `init` writes no month of either journal.) The views' `:example`s name these, so a view
    has something to show in a new knowledge base. What is this knowledge base's own (the
    cellar's UI and views, plugins, record mappings, `models.json`) is not in the template.
  - **The frame harness comes ready to ingest.** A new knowledge base's graph has the
    verification stereotype, the proposal prototypes and the ingest stereotypes the program
    ships (`libs/wiki/resources/wiki/frame-ingest-*.json`; `init.json`'s `ingest_stereotypes`
    names them), with the types their slots hold: an upload's run finds a frame that fits.
  - **No UI is written.** The documents and views come with the program
    (`libs/wiki/resources/wiki/ui/`) and a knowledge base's `ui/` only overlays them
    ([[moldable-ui]]; the author's instruction), so a new one starts with an empty `ui/components/`.
  - **`facts.md` is not shipped** (the author's instruction: "we need to not include facts.md in the
    image"): it is what the operator of the knowledge base the template was made in said. A
    new knowledge base starts with one fact — that its Meta pages are the tool's
    documentation, as it came with the program — and every shipped page cites that one: a
    fact's citation in a page's text becomes the words "the author's instruction", and a
    Sources entry that cited only facts goes. (What a page quotes of an instruction is still
    in the page.)
  - `init --export DIR [--from DIR]` writes a template with its manifest.
  - **Run again, it knows it is** (the author's instruction). `--export` into a template that has the one fact
    in the same words keeps it (its time, its id, and so the date of the transaction that
    places the pages), so exporting again changes only what the pages say; a new fact comes
    only with new words in `init.json`. Run in a knowledge base, `init` writes no facts file:
    the pages it adds cite the template's fact if the knowledge base has it, else one of the
    same words it has, else the fact recorded now, as any fact is (`append-fact`).
  - **Any command run in an empty directory makes it a knowledge base first** (saying so on
    stderr), then runs — empty meaning nothing in it but dot-files. `WIKI_INIT=auto` does the
    same for any directory that has no `graph/schema.json` (the container image sets it: its
    volume may not be quite empty); `WIKI_INIT=never` turns it off.
  - **The template is part of the program** (`libs/wiki/resources/template/`, on the classpath),
    so the library alone can start a knowledge base, with the Meta pages, the schema, the
    types and the UIs the image gives one (the author's instruction). It is exported from this
    knowledge base (`init --export`) and holds nothing particular to it: links to pages that
    are not in it are written as plain text, and it is checked against
    `scripts/local-only.txt` like the rest of the library. The pages it ships use invented
    and generic examples, not this knowledge base's content (the author's instruction).
  - **A new knowledge base can run the program**: `init` also writes a `deps.edn` naming the
    program as it was run (the commit of its repository, or the directory it ran from) with a
    `:run` alias, and a `bin/wiki` that is `clojure -M:run` there. Neither is written over,
    and neither is written in a directory that is already a knowledge base.
- `bin/wiki append-fact "prompt"` — append `<id> <iso>: prompt` to this month's facts
  (`facts/<YYYY-MM>.md`; newlines
  collapsed; prints the citable `[[facts#<id>]]`). Body may come from stdin. **A tag written
  in the open is put in a code span** (`wiki.journal/protect`, in `append-log` too;
  the author's instruction): both files are drawn as Markdown, which hands raw HTML to the browser —
  a placeholder such as `<name>` vanished from the page, and one bare `<dialog>` in a log
  entry, never closed, hid every entry after it. `check-links` reports a tag a merge or a hand
  edit left bare. A fact whose tags were protected after it was recorded keeps its id.
- `bin/wiki append-log <op> "<title>" ["body"]` — append an entry to this month's log
  (`log/<YYYY-MM>.md`; `op` ∈ init/ingest/query/lint/schema; body from arg or stdin).
- **The journals are a file a month, and append-only** (the author's instruction, the author's instruction).
  The log and the facts were one file each, and each one page of the viewer, which grew with
  every entry (the log had 523 headings on one page). Now `log/2026-12.md` and
  `facts/2026-12.md` hold a month — a fact that of its timestamp, an entry that of its date —
  and a month is a page: `/log:2026-12`, `/facts:2026-12` (the program's namespaces `log:` and
  `facts:`); `/log` and `/facts` alone are the newest month, with links to the
  others (the `:journal-pages` component, its months a query over `:log/date` and
  `:fact/time`). `[[facts#<id>]]` is unchanged: drawn over the graph, the link goes to the
  page of the month the fact's timestamp names, and an address from before the split
  (`/facts#<id>`) is sent on by the viewer, which asks the server for the text of the month
  that holds the fact (`wiki.namespaces/readable-file` of `facts#<id>`). Appends go to the
  current month only, so an earlier file never changes, and `check-links` reports a
  journal file that does not begin with what the last commit holds of it, a fact in
  another month's file than its timestamp's, and a `facts.md` or `log.md` left at the root.
- `bin/wiki split-journals` — for a knowledge base made before that: moves its `facts.md`
  and `log.md` into the month files (same lines, same order; the old log's preamble, which
  was no entry, is left out) and removes the two.

**Search and similarity**

- `bin/wiki search "query" [-n N]` — BM25 over the index, with subword matching (exact 1.0 /
  prefix 0.6 / substring 0.35; the viewer's search is this, on the server). Index and query text both pass
  through the same fold (a term hits whichever way it is spelled: `æ`/`ä`→`ae`, `œ`/`ö`→`oe`,
  `ü`→`ue`, `ß`→`ss` expand before NFKD strips remaining diacritics) — `wiki.fold`. The
  **embeddings layer folds too** (at the embed
  boundary and the chunk token-count): the embedder tokenizes `hæc`/`haec` to disjoint
  tokens, so unfolded they would embed apart. Changing the fold rules needs
  `build-embeddings --rebuild` (the content hash is over unfolded text). Stored chunk
  previews keep their original spelling.
- `bin/wiki semantic-search "query" [-n N] [--docs]` — dense-vector (cosine) search over
  chunks, or whole documents with `--docs`.
- `bin/wiki hybrid-search "query" [-n N] [--k K] [--w-lexical W] [--w-semantic W]
  [--candidates C]` — fuse BM25 and embedding rankings with Reciprocal Rank Fusion (rank-based,
  so the incompatible score scales never meet). The recommended default search; the same
  fusion runs in the viewer's "hybrid" mode.
- `bin/wiki build-embeddings [PAGE…] [--rebuild]` — the embedding index over wiki/, sources/, raw/
  text, the federated caches and annotations into `embeddings/` (see [[semantic-embeddings]]).
  Incremental by content hash; `--rebuild` re-embeds everything. Given pages (a wiki page's
  ref, a namespaced ref or a repo-relative path), only those are embedded again — each where
  it changed, or always with `--rebuild` — and every other document keeps the vectors the
  index has, changed or not; a new document not named waits for a run that names it or a
  run without pages (the author's instruction). In a shared checkout, name the pages you changed.
  Check the model first (see [[semantic-embeddings]]).
- `bin/wiki coverage [--json] [--under PATH] [--status S,…] [--list]` — how much of the sources
  the wiki cites, and where (`wiki.source-coverage`; ticket e8f60ae6). A **document** is a
  file of `sources/` or a text file of `raw/` together with what it was extracted from: the
  raw file the graph says so of (`:source/extracted-from`), a file beside it in `sources/`
  by the same name under another extension (a saved page and its Markdown, a PDF and its
  `.extract.txt`). Which raw file an extraction was made from is the graph's alone to say
  ([[graph-store]], "An extraction and its raw file"): one it does not tie is counted as a
  document apart from its raw file. The file that carries its text (an extraction first) is
  divided into **units**: pages where it has `--- page N ---` markers, else sections where
  it is Markdown with two or more headings, else blocks of 50 lines. Every citation in a
  wiki page — `[[source:…]]`, `[[raw:…]]`, a plain `raw/…` path — is read with the place the
  text after it names (to the end of the line, the next citation or the next sentence):
  `(page 3)`, `pages 3–5, 9`, `pp. 12–14`, `lines 10–40` cite **units** (a line is counted
  in the page, section or block it falls in, where it is written of the file that carries
  the text); a heading named by its words or a paragraph by how it begins — `§ "Value
  Rigidity"`, `section "…"`, `¶ beginning "I decided to"`, `paragraphs "…" and "…"` — cites
  the **unit** that heading or paragraph is in, where the text has exactly one (compared
  without Markdown marks, case or end punctuation; a heading is a Markdown heading, or in
  plain text a line that says nothing else; a paragraph is the lines between blank lines),
  and is a place where it has none or several; a place by the source's own division (`§2.1`, `¶4`, `cap. 16 l. 1`, a Bekker
  number) is a **place**, which no unit can be told from; nothing is the **whole**; a link
  to a directory cites every document under it as a **folder**. A document's status is the
  best of these any page gives it: `unit`, `place`, `whole`, `folder`, `uncited`. The
  command prints the totals (documents and words; documents by status; documents cited by
  two or more pages; pages of paged extractions cited by page; units cited; documents not
  readable as text, and git-lfs pointers, which `git lfs pull` would bring) and the same for
  each shelf (a document's first two path components, its raw file's where it has one);
  `--under` and `--status` narrow it, `--list` lists the documents least cited first, and
  `--json` gives every document with its files, units, and the pages citing it with the
  units each cites. Which pages and files there are and what was extracted from what is
  asked of the graph; where a page cites is in no attribute, so it is read from the pages'
  text. Report only. The UI `coverage` (`/ui/coverage`) shows the same measure: the figures,
  the documents by shelf, and the documents themselves, the least cited first, of the shelf
  and the status chosen, each to be inspected. The measure is a pass over every source and
  page, so the server makes it once per state of the graph and gives it to the drawing (the
  capability `:source-coverage`; `GET /api/coverage` for the renderer in the browser), for a
  reader of the whole graph.
- `bin/wiki connections [--page REF] [-n N] [--min S] [--unlinked-only] [--sources] [--dot
  PATH] [--discover] [--raw] [--center-n N] [--graph] [--min-hops H]` — per wiki page, the
  most similar other documents by document-vector cosine, flagging similar-but-not-yet-linked
  pairs. Ranks on **target-anchored centered** vectors by default (the corpus's uniformly
  scholastic vocabulary inflates raw cosine between topically unrelated documents; each
  page's own `--center-n` (default 200) nearest neighbours set its local correction; `--raw`
  restores uncentered cosine — see [[semantic-embeddings]]). `--sources` widens the report to
  source/raw docs; `--dot PATH` emits a Graphviz graph (solid = existing links, dashed =
  proposed); `--discover` ranks source/raw docs by ascending max similarity to any wiki page
  (most orphaned first) — the cleanest "what page is missing?" signal; `--graph` annotates
  each pair with its typed relation or graph hop distance; `--min-hops H` keeps only unlinked
  pairs ≥ H hops apart. Report only; never edits pages.
- `bin/wiki distance REF_A REF_B [--center-n N] [--raw]` — direct one-to-one similarity: raw
  cosine, plus target-anchored centered similarity from *each* ref's own neighbourhood
  (asymmetric by construction, so both directions are shown, plus their average).

**Annotations**

- `bin/wiki bulk-highlight PARAGRAPHS.txt [--top N] [--threshold T]` — file `kind: highlight`
  annotations in bulk from a `\n\n`-delimited text (e.g. reading highlights exported from
  elsewhere). For each paragraph: hybrid-searches the corpus for candidate pages, locates the
  paragraph in each (exact contiguous word-sequence match first, falling back to a word
  alignment — difflib's matching blocks — above `--threshold` for wording that has drifted
  further: OCR, rewrapped lines, smart quotes), shows the match, and **prompts for approval**
  (`[y]es`/`[n]ext candidate`/`[s]kip paragraph`/`[q]uit`) before filing anything. Filing is
  `wiki.edit/create-annotation!`, the viewer's own highlight path, so both anchoring schemes
  are handled. For a stand-off `.md` target, matching runs against a render-ish text (markdown
  link targets stripped to their visible text): a quote spanning `[text](url)` would otherwise
  need the URL's words, which never appear in the rendered page.

**The Query**

- `bin/wiki ask "question" [--model ID] [--list-models] [--draft REF|FILE] [--instruction T]
  [--prior-model L] [-n N] [--per-doc-chars C] [--max-tool-steps K] [--max-tokens M]
  [--api-base URL] [--api-key K] [--no-tools] [--no-schema] [--no-stream] [--hide-reasoning]`
  — the **Query** operation (read-only; each run is recorded in `.wiki-ingest/asks/`, local
  state laid over the graph as an `ask-run` — [[viewer]], "Every run is recorded", the author's instruction). `--model` takes a `models.json` id (shared with the
  viewer; `--list-models` shows them), carrying the endpoint, key, tuning, tools toggle,
  extra_body and delegate, or a raw slug with `--api-base`/`--api-key`. `--draft REF|FILE`
  runs **review/handoff mode**: a (deeper) model grounds and improves a draft against the
  wiki — reviewer commentary to stderr, the clean page to stdout. The conventions (AGENTS.md,
  ABOUT.md) and the **catalog** (index.md — its sections in a fixed order, each sorted by page ref,
  the author's instruction; generated from the graph since the author's instruction) are fed first as a constant, cacheable prefix;
  hybrid retrieval (BM25 + embeddings + a lighter graph-neighbour ranking, `ASK_GRAPH=0`
  disables it; wiki/ pages preferred; BM25-only if the embedder is down) **seeds a ranked
  candidate list** (refs + titles + snippets, *not* full bodies — pre-loading whole pages
  over-feeds the model and suppresses exploration), prefaced with a **namespace legend** so
  the model reads and cites the right kind of ref; the model then works through the pages
  with the `read_page` / `search_wiki` tools and streams a cited answer. In review mode the
  seed comes from the draft's content, not the instruction. Reasoning streams to stderr, the
  answer to stdout. **Read-only** — filing answers back into wiki/ is the agent's job. Tool
  calls need an OpenAI-compatible chat server (llama.cpp with `--jinja`); `--no-tools`
  answers from the seed and catalog alone. Switch the LLM by env (`ASK_API_BASE`,
  `ASK_MODEL`, `ASK_API_KEY`) or flags; the query vector comes from `EMBED_API_BASE` (a request waits `EMBED_QUERY_TIMEOUT` seconds, default 5, then the search is lexical). Its
  prompts and tool definitions are data in `libs/wiki/resources/wiki/ask.json`. The same engine powers
  the viewer's **Ask** box (`POST /api/ask`, SSE) with model swapping from `models.json`
  (`GET /api/models`; keys from each entry's `key_env` in `.env`, sourced by serve.sh and read by `bin/wiki` beneath the shell's environment), an
  `ask_gemma` delegation tool, per-backend `extra_body`, and **save to wiki ↓** (`POST
  /api/file-answer`: writes `wiki/<ref>.md` with a provenance `the author's instruction`). See
  [[semantic-embeddings]], [[viewer]].

**Sources**

- **`extract` is also a script** (the program's own, `wiki.plugin/script!`): a frame that
  names it lets its worlds extract a document of raw/ (`path`: a `raw:` ref or a path under
  raw/) into sources/ at the path above, answered with the source's ref; an extraction already
  there is not regenerated, and nothing outside raw/ is extracted (the author's instruction).
- `bin/wiki extract FILE [first [last]] [--all] [--text] [--glyphs PNG] [--glyph N=TEXT …]` — a new document for sources/, on Apache
  Tika. **Extract to Markdown** wherever the format carries structure, so the extracted page
  reads well in the viewer: HTML (the page's main content; `--all` keeps the whole body) and
  Word/RTF/ODT/EPUB come out as Markdown — headings, emphasis, links, lists, quotes, tables,
  and notes made into real footnotes (`[^N]`): by the page's own links where its references
  and notes are anchored to each other — or where only the references link to the notes, and
  where a link carries the page's own address before the fragment, as a page saved from the
  web has it (a note's number set apart from its text, and repeated as a superscript, is
  read as one note) — else a trailing run of numbered notes (`1.`, `(1)`,
  `[1]`) that the text refers to — saved as `sources/<same basename>.md`. A gzipped file
  (`name.html.gz`) is extracted as the document inside it (`sources/name.md`). A Safari `.webarchive` (a binary property list, read by `wiki.bplist` on the JVM — no `plutil`) is extracted by its main resource: decoded by its text encoding (UTF-8 by default) and, when it is `text/html`, through the same path as an `.html` file (`--all` as there); a non-text resource is an error. **A PDF comes out as
  Markdown too** (the author's instruction; `wiki.pdf-markdown`), read from its fonts and where its
  glyphs stand: headings, paragraphs with their lines joined and divided words made whole,
  emphasis, code, lists, tables, a note's mark as `<sup>`; each page after its `--- page N ---`
  marker, running heads and page numbers left out. A glyph is what the font names it, before
  what the font's table of characters says (which in PDFs made by TeX may be another letter);
  one the fonts give no character for is written `⟦?N⟧`, never guessed or dropped, and a note
  at the head of the file lists them. `--glyphs PNG` draws each in the line it stands in, and
  `--glyph 4=P --glyph 5='<sub>0</sub>'` extracts with what they were seen to be, which the
  note then says. `--text` gives the plain text PDFBox makes, as extractions were until
  2026-12-29 (`sources/<name>.txt`, which stay). Mirror raw/'s folders (a file under
  `raw/letters/` goes to `sources/letters/`) and cite as `[[source:<name>.md]] (page N)`, or by paragraph or line
  where there are no pages. **New documents only**: existing `sources/` files came from older extractors
  and are cited by page and line — never regenerate one. A `|` in a file name breaks
  `[[ref|label]]` syntax: name the extraction without it and cite the raw file as a plain
  path. Images have no text layer: transcribe by hand into sources/ and say so.
- `bin/wiki pdf-render FILE OUTDIR [first [last]] [--scale N]` — render PDF pages to PNG (for OCR or a look at
  sources whose text layer is missing or bad).
- `bin/wiki fetch-wiki <wiki> "Page Title" [more...]` — fetch wikitext + metadata into a
  federated cache (`<wiki>` ∈ wp/rldev/osdev/lm; creates dirs as needed, incl. `lm:`
  subpaths). Cloudflare-gated wikis (osdev) read `<NAME>_COOKIE`/`<NAME>_UA` from the env.
  Only on the operator's explicit request — never auto-fetch during ingest.
- `bin/wiki trace-check CatchUp|SyncWrites FILE... [--rounds] [--complete]` — check runs of the
  real sync, as the code said its steps (one JSON event a line: `spec/sync/TRACE.md`), as
  behaviours of the TLA+ module, with TLC: ACCEPTED, or REJECTED with how far the run could be
  taken ([[sync-spec]], *Checking the code against the specification*). `--complete`: the logs
  leave no step out. Exits 1 where one is rejected. Needs `tlc` (the flake's shell): host-only.
- `bin/wiki markdown-check [DIR ...]` — draw every Markdown file (default `wiki`, `sources`, `raw`)
  with the program's own parser (`co.fwoar.markdown`) and with commonmark-java, and list the files
  whose structure differs ([[moldable-ui]]). It reports; it does not fail. It may be run in a
  worktree (`.claude/worktrees/…`): only the parts of a path below the knowledge base's root
  decide whether a file is hidden. The engine's other tools are under **Building**, below.
- `bin/wiki plugins` — the program's own plugins (the model providers `local`, `anthropic`,
  `openrouter`) and this knowledge base's (`plugins/*.clj`, `*.cljs`, `*.cljc`) with the commands and
  model providers each adds, then every model provider ([[plugins]]). A plugin's commands appear
  in `bin/wiki`'s list marked `[plugin: <name>]`.
- `scripts/publish-libs.sh [--dry-run] [--no-rejoin]` (host) — split `libs/peg`, `libs/markdown`,
  `libs/moldable`, `libs/wiki`, `libs/moldable-native` and `libs/wiki-remote`, in that order, and
  push each to its repository (`libs/wiki-remote`, a Rust program, names none of the others:
  nothing is pinned for it). Before each split, it brings the commits they name one another by up to date
  and commits them; each such commit holds only the files it names ([[clojure-backend]]).
  Nothing `scripts/local-only.txt` forbids is pushed, now or in history: a commit of
  `libs/wiki` that holds such a thing is not published on its own but folded into the
  next clean one, which names it (`Folds:`) — unless a later commit takes the library back to
  what is published, when nothing of it goes out, and with no clean commit after it, it is
  left out until there is one — and a commit message that says one is cut to its subject
  line (the author's instruction). The check of a library's history reads what its commits added
  and every line of their messages (`ticket:ba5add4e`).
  Each library published is then rejoined (the author's instruction): a merge commit on the
  current branch, its tree the branch's own and its second parent the commit published,
  with git subtree's trailers (`git-subtree-dir`, `-mainline`, `-split`). It records when,
  and from which commit here, the library was split off, and the split begins there
  (`scripts/split-lib.sh NAME [REV]`, the author's instruction): what `git subtree split` does —
  a commit for each one here that changes the library, its tree `libs/NAME`, its parents'
  commits as parents, git subtree's rule for skipping one — walking only the commits since,
  with no recursion. Its ids are git subtree's as of the last split and the same on every run
  after, not those git subtree would give over the whole history; a parent older than the
  rejoin is taken as the newest commit of the published history with its tree. (`git subtree
  split` itself, which this replaced, recursed through every commit before the rejoin that a
  merged branch reached: some six minutes a library; the split now takes under a second.)
  A library never rejoined is split by git subtree itself. A rejoin is
  made by `commit-tree` and `update-ref` against the old head, so it needs no clean
  checkout and leaves what is staged or changed alone; none is made twice for one
  published commit, nor where what is published is not the library as it is here.
  `--no-rejoin` leaves it out.
- `scripts/build-plugins.sh [--all] [--watch]` (host) — compile the plugins that run in the
  browser, each to `plugins/<name>.js` ([[plugins]]).
- commands a knowledge base's plugins add (`plugins/<name>.clj`): `bin/wiki plugins` lists
  them, and a knowledge base describes its own on a page of its own
  (this-knowledge-base).
- `uv run python scripts/doc_to_md.py <file.doc> [--split-chapters DIR] [--title T]` — Word
  document to Markdown that keeps the semantic structure (italics, superscripts,
  paragraphs): textutil → .docx → pandoc, then Word link fields are rewritten — note
  references become Markdown footnotes `[^N]`, endnote paragraphs become `[^N]: …`
  definitions (continuation paragraphs indented), other link fields keep their text.
  `--split-chapters DIR` splits a treatise laid out as bold `**Book I**` / `**Chapter 1**`
  headings with per-book `**Endnotes to Book I**` sections into `DIR/Book01-Chapter01.md`
  files, each with a heading, its Bekker range (from inline `[402a1]` tags and `[15]` line
  markers) and exactly the footnotes it cites. It also writes the front and back matter as
  `Introduction.md` (its subsections as `##`), `Acknowledgements.md`, `Abbreviations.md` (a
  table), `Appendix01.md`… (each with its own `**Endnotes to Appendix N**` as footnotes),
  `Glossary.md` and `Bibliography.md`; it warns on any unpaired footnote. Word's note fields
  come in irregular shapes (an all-italic note, a bare note number, the field inside pandoc's
  link brackets, two notes joined by one line break), all normalised before splitting. Used
  for `sources/De_Anima/` (Coughlin's *De Anima*, 40 files), cited as
  `[[source:De_Anima/Book02-Chapter01.md]]`. Host-only (textutil + pandoc).
- `scripts/org_to_md.sh <file.org> [out.md]` — export an Org-mode source to Markdown via
  Emacs's built-in `ox-md` in batch (Org is best parsed by Org). Resolves symlinks (raw/
  notes may symlink into the operator's notebook) and **preserves org-roam IDs**: the
  document `:ID:` goes in the title block, each headline `:ID:` as an italic `org-id:` line.
  For each Org doc in raw/, save to `sources/<same basename>.md` and cite as
  `[[source:<name>.md]]` (by heading/org-id, since Org has no pages).
  **Org-roam `:ID:` is the ground truth of a note's identity — not its title or
  filename.** raw/ may occasionally hold two versions of the *same* note (same ID,
  different filename/timestamp/content). Before ingesting an Org file, grep wiki/ and
  sources/ for its IDs; if an ID is already present, treat the file as a *new version*
  of that note and reconcile/update the existing page and source rather than creating a
  parallel one.

**Export**

- `uv run python scripts/export_print.py <source.md> <out.html> [--from RE] [--until RE]
  [--page REF] [--title T] [--appendix FILE.md]` — export a slice of a Markdown source (e.g.
  `raw/letters/long-letter.md`, intro + chapters 1–3 via `--until '^## Chapter Four'`) as a
  self-contained, printable HTML page: the operator's stand-off annotations/highlights for
  that page are applied (same word-sequence matching as `libs/wiki/resources/viewer/standoff.js`), annotations
  with a note become numbered margin sidenotes, referenced footnotes are carried along, and
  `--appendix` appends a Markdown file on a new page. Rendering goes through
  `scripts/render_md.mjs` (the viewer's marked + marked-footnote setup; needs node). Writes
  only the output path; anchors outside the slice are reported and skipped. With `--from`,
  an anchor's occurrence is counted over the whole page (matches before the slice are
  discounted), and a quote's footnote refs (`[^n]`, or the full page's 1–3 digit numbers) match
  the slice's renumbered ones.
  `--font-size 10pt` sets the body size; `--font Alegreya --font-files
  node_modules/@fontsource/alegreya/files/alegreya-latin-{400,700}-{normal,italic}.woff2`
  embeds a font as data URIs (the page stays self-contained; `@fontsource/alegreya` is a pnpm
  dev dependency). Sidenotes sit in the margin when printed (the narrow-screen layout applies
  to screens only).

**Server, sharing and capabilities**

- `./serve.sh [port]` (= `bin/wiki serve [port] [--viewer DIR]`) — the viewer server
  (default port 8788). The viewer's files come from `--viewer`, `<root>/viewer`, or the copy
  inside the jar. It listens on every interface (`0.0.0.0`) unless told one: `--host IP`
  (`--host 127.0.0.1`: this machine only), else `$WIKI_BIND` (`ticket:9adb8810`). **It checks capabilities**: without a token a visitor can only read
  (`--anonymous OPS|none`, `--no-auth`). The operator mints a token with `bin/wiki cap mint`
  and opens the viewer once at `/#cap=<token>`; API and MCP clients send it as
  `Authorization: Bearer <token>`. It starts an **nREPL server** on 127.0.0.1 (port in
  `.nrepl-port`; `--nrepl-port N`, `--no-nrepl`) — never expose it. Also an **MCP** server at
  `POST /mcp` with four read-only tools — `ask_wiki` (the Query, on the local Gemma 4
  backend), `search` (hybrid retrieval; a `(lexical only — …)` first line when the token
  lacks `embed` or the embedder is down), `read_page` (any namespaced ref) and
  `graph_query` (Datalog over the graph) — every read by a client-supplied ref goes through
  `wiki.namespaces/readable-file`, which confines a ref to its namespace's directory (so
  `.wiki-secret`, `.env`, `.git` are not nameable); register with
  `claude mcp add --transport http llm-wiki http://localhost:8788/mcp --header
  "Authorization: Bearer <token>"`. **Reading is never ambient**: `mcp` only opens the
  endpoint, and each tool call is checked against the token for exactly what it touches —
  `read` of that page (its namespace and ref, so `ns`/`ref` caveats bind), `read` over every
  namespace for `graph_query`, `ask` for `ask_wiki`, `embed` for semantic search; the Ask
  engine (MCP and `/api/ask`) reads only what the caller may (`wiki.server/read-authority`).
  So mint MCP tokens as `cap mint --allow mcp,read,ask,embed` (narrow with `--ns`).
  Beside them, **a world's tools** (`wiki.frame-world`, ticket:b4dbca50), each needing the
  operation `world`: an agent elsewhere fills a frame of the harness as a world does
  (frame-store-harness-for-llm-agents). `frame_instantiate {stereotype, task, data?,
  agent?, request_id}` opens one and answers its frame (`frame:task-<id>/<stem>`), pin,
  agenda and first question. `frame_agenda {world}` says what is asked now and where every
  slot stands. `frame_read {world, slot?}` reads the frame through its pin. `frame_fill
  {world, slot, value, status, basis, more?, request_id}` is fill_slot, with the same checks.
  `frame_patch {world, slot, value, status, basis, why, request_id}` fills again a slot filled
  before, `frame_excuse {world, validator, slot?, why, kind?, request_id}` excuses a serious or
  trivial violation recorded on the world, and `frame_switch {world, why, to?, request_id}`
  re-points the world's frame to a stereotype that fits and answers its new agenda, the world
  going on in it (patch_slot, excuse and switch_frame: ticket:9f2a17e4, ticket:5ab01786). `frame_finish {world, give_up?, why?, request_id}` ends a world as the
  harness ends its own (`finish-world!`, ticket:4292063f): the frame's own validators, what it
  was shown on its frame, the refinements its fills propose, and its summary. A mandatory
  slot still to come refuses it unless `give_up` is true, which gives up every slot left; one
  not mandatory is given up anyway. A world never finishes by itself: once nothing is left,
  `frame_agenda` says to call `frame_finish`. It finishes once, and later calls get the first
  answer. After it a fill, patch or switch is refused (`E_FINISHED`); an excuse is not.
  `frame_judge {task, choice?, why?, runner_up?, request_id}` judges the worlds of a task that
  the caller opened, once all have finished (ticket:ef514889). They are ranked by the judge's
  fixed order, and the caller chooses among those tied at the top, giving `why`. With several
  tied and no `choice`, it answers the ranking and their summaries and writes nothing. The
  verdicts are staged, the judgment is filed beside the worlds, and a task is judged once.
  `frame_call {world, tool, arguments}` runs a world's read tool: read_page, search_wiki,
  graph_query, view_page (answered as an image) or run_script. Each call reads under the
  request's token narrowed to that world (`wiki.frame/world-token`), and a world answers
  only the token that opened it. Its writes go to the stage, and its log is
  `scratch/frames/tasks/<task>/`. A write sent again under the same `request_id` gets its
  first answer and writes nothing. An error answers `{code, error}` (`E_BAD_REQUEST`,
  `E_NOT_VISIBLE`, `E_UNKNOWN_REF`, `E_GATED`; a fill refused, `E_REFUSED`; a write to a
  finished world, `E_FINISHED`). Mint such a
  token as `cap mint --allow mcp,read,embed,world`.
- `bin/wiki cap mint|attenuate|inspect|revoke [TOKEN] [--allow OPS] [--ns NAMES] [--model
  IDS] [--ref REFS] [--expires WHEN] [--note TEXT]` — the macaroon tokens (caveats `allow`, `ns`,
  `model`, `ref`, `before`, `endpoint`, `once`; operations read, embed, fetch, ask, mcp, annotate,
  edit, file, share, design, ingest, pair, change, world); the root secret is the gitignored, never-served `.wiki-secret` — never
  commit, print or log it or a token. Rewriting the secret signs every browser out (their
  cookies no longer verify). See [[clojure-backend]].
- `bin/wiki serve --iroh` also serves the handler over Iroh ([[moldable-native]]): an endpoint
  keyed by `.wiki-iroh` (made, owner-only, owner-only on first run), reachable through n0's relays and
  discovery; capabilities must be on. A paired device's requests carry its own token; an
  unpaired endpoint carrying no token reaches only `/api/pair`, and one carrying a valid
  capability token (`Bearer` header or `wiki_cap` cookie, via `iroh-proxy`) receives only what
  that token permits (never anonymous read). Only the operator starts it, as any tunnel —
  and its port mapper asks the local router for a mapping.
- `bin/wiki iroh-proxy [TICKET] [--ticket TICKET] [--port N] [--bind HOST] [--key FILE]
  [--pair CODE] [--token TOKEN] [--token-file FILE]` — localhost HTTP proxy (`127.0.0.1:8789`
  by default) forwarding a desktop browser to `serve --iroh` over `moldable/http/1`, streaming
  responses including `/api/ask` SSE. Without `--ticket`, defaults inside a wiki checkout to
  its own `.wiki-iroh` / `.wiki-iroh-relay`. Authorizes either by pairing `--key` (default
  `.wiki-iroh-proxy`) via `--pair` or `wiki device add`, or by supplying a capability token
  (`--token`, `--token-file`, `WIKI_TOKEN`, or signing in on the `403` prompt / `/#cap=…`).
  An unpaired, tokenless proxy receives `403` and never leaks loopback's anonymous read.
- `bin/wiki pair --allow OPS [--expires WHEN] [--text]` — a QR code, drawn in the terminal on
  the operator's own screen, holding the server's ticket and a pairing token (`allow pair`,
  `once`, ten minutes by default): it pairs one device, while `serve --iroh` runs. The ticket
  names the relay the server was last at home on (`.wiki-iroh-relay`, which `serve --iroh`
  writes), so a device reaches it from off the home network at once. `--text`
  prints the code's text as well, to paste where there is no camera (`wiki-app --pair`, the
  iOS app's paste field); it is as much a credential as the QR code.
- `bin/wiki device list | add ENDPOINT-ID --allow OPS [--name NAME] | modify DEVICE
  [--allow OPS] [--name NAME] | remove DEVICE | ticket` —
  the paired devices (`.wiki-devices`, a secret: never commit or print it). `add` pairs a
  device by the id it shows, without a code; `modify` gives a paired device a new token
  with the operations named — all it is to have, or, each written with a `+`, ones added to
  what it has (`modify ouranos --allow +design`) — and revokes the old one,
  the device's next request carrying the new — no pairing again; `remove` revokes its
  token. `DEVICE` is its name, or its id or the beginning of it as `list` prints them.
  `add` requires `--allow`, and a device is never given `pair`. The registry holds,
  for each endpoint, its token and when it was paired, and nothing else: what a device may
  do and what it is called are read from the token (`list` shows them so), because a
  copy beside it could say something the token does not — a registry edited by hand to
  list more operations granted none (the author's instruction, the author's instruction).
  `ticket` prints the server's ticket — its endpoint id and the relay it was last at home
  on, what `wiki pair` puts in its code, without the pairing token: an address and no
  credential, for a device paired by `add` ([[wiki-remote]]).
- `wiki-remote` (`libs/wiki-remote`, a Rust program of its own, not a command of
  `bin/wiki`) — the wiki's MCP tools for an agent somewhere else, over Iroh: `id`, `server
  TICKET`, `pair [CODE]`, `status`, `tools`, `call TOOL [K=V …]`, `mcp` (a stdio MCP server
  proxying `/mcp`). See [[wiki-remote]].
- `bin/wiki share REF [--mode page|viewer] [--depth N] [--without REFS] [--expires WHEN]
  [--note TEXT] [--base URL]`,
  `share --list`, `share --revoke NAME`, `share --reissue NAME` — a share link
  `/s/<name>/` (two random words and 26 random letters and digits: 130 bits,
  `facts#654ae35d`; `--list` marks a share made with five words `SHORT NAME`, and
  `--reissue` gives it a long name, the old link no longer found) to a wiki,
  `source:`, `raw:` or federated page: rendered standalone (`page`), or the sub-wiki within N
  links of it in the full viewer under `/s/<name>/…`, cut down to those pages. The links followed
  are to wiki pages, `source:` pages and `raw:` files that are text (so a page's citations and a
  source's links to other sources resolve inside the share; a cited raw file comes with the page
  citing it even at the last level, and leads nowhere further — the author's instruction); other
  `raw:` files and federated pages are covered only when listed explicitly (`POST /api/share`
  `pages`). Also the
  viewer's **⤴ share** button (needs the `share` operation). `serve --share-port N` opens a
  localhost listener that serves only share links, for a tunnel the operator runs
  (`--share-base URL` records its address; `--share-tunnel tailscale|cloudflared` runs the
  tunnel itself — only the operator starts a tunnel; `--share-proxy-header NAME` says
  which header a proxy on this machine puts the visitor's address in, for the limit on
  guessing names: 20 misses in ten minutes from one source are answered 429 for ten
  more, [[clojure-backend]]). The name is the permission — never
  print, log or commit one (`.wiki-shares` is hidden and gitignored).
  `GET /s/<name>/api/sitemap` lists everything a share serves, each entry hashed from the
  response itself, for the edge mirror to pull.
- `bin/wiki edge setup --worker URL | base | notify NAME... [--revoke] | --all` — the **share
  edge mirror** ([[share-edge-mirror]]). `setup` mints the sync base (a token whose one
  restricting caveat is `allow sync`, which the server grants nothing for, plus a `note` label) into `.wiki-edge`; `bin/wiki edge
  base | wrangler secret put SYNC_BASE -c edge/wrangler.toml` hands it to the
  Worker without displaying it. A notification is `POST <worker>/sync {share, action}` with
  the base narrowed to `share <name>` and `before <now+15m>` — the protocol's only auth; the
  Worker then pulls the share's sitemap and files through the tunnel, as a visitor would.
  `share` and `share --revoke` notify on their own (and the viewer's share button), and the
  server notifies every live share on start and after each rebuild; the Worker skips a share
  whose sitemap generation is unchanged. Without `.wiki-edge` none of this runs.
- `bin/wiki list [show [LIST]] | key | create NAME | link LIST --edit [--for WHO] | --claim
  [--until TIME] | unlink LIST LINK | add LIST TITLE | remove LIST ITEM | sync LIST | log LIST
  [--claims] | close LIST` — **shared lists** ([[share-edge-mirror]], "Shared lists"), kept here
  and on the Worker. `key` prints the public key the Worker needs as `HOME_KEY`. `link` prints
  a link: it is a permission, as a share's name is. A grant that could not be sent is said to
  be not done, and is sent by the next `sync`. `log` leaves out that anything was claimed,
  unless `--claims`. Local state, gitignored: `.wiki-home`, the signing key (keep a copy:
  without it a list's grants can never be changed again), and `.wiki-lists/`. A request Cloudflare
  refuses before the Worker (its own HTML 403: the zone's WAF rule) is said to be that. The same
  moves, and the lists with their links and record, are the UI `/ui/lists` (the commands
  `list-*`, needing `share`; a link's address shown once, when made or asked for), done by
  `POST /api/list` ([[share-edge-mirror]], "Shared lists"; the author's instruction).
- `bin/wiki summaries …`, `bin/wiki render-page REF` — page summaries and the
  server-rendered article. Summaries are **committed graph facts**: one entity map per page
  in `graph/summaries/<ref>.json` (`:summary/text`, `:summary/hash`, `:summary/reviewed`,
  …), written by `wiki.summaries` (the server generates them lazily, and every write
  triggers a graph rebuild) and loaded by the pipeline. `summaries regen REF [--model ID]`
  asks a model for one page's, `summaries stale` lists
  the pages whose summary is missing or older than the page (asking nothing), and
  `summaries regen --stale` writes all of those (`ticket:44aab663`, the author's instruction).
  **`WIKI_SUMMARIES=off` in a server's environment turns the lazy generation off**: the
  test harnesses (`test/ui/run.sh`, `test/edge/run.sh`) set it, so a test run asks no
  model; unset, summaries are lazy as ever (the author's instruction; [[viewer]]). Commit them like any other change;
  git is their history and backup. `summaries import FILE` loads the old store's JSON export.

**Building**

- `clojure -T:build uber` builds `target/wiki.jar` (not committed), for distribution only —
  `bin/wiki` and the REPL run the sources, never the jar. The build writes a temporary jar and renames it into place, so a running `wiki serve`
  keeps loading classes from the jar it started with (rewriting it in place broke the server
  mid-request with `NoClassDefFoundError`); restart the server to pick up a rebuild. `clojure -T:build image` layers the app onto a base image with Jib (see
  `scripts/build-image.sh` under Setup and deployment, below). `clojure -M:test:run-tests` runs the JVM tests. Both need the flake's JDK (`nix
  develop`, or direnv).
- `bin/repl [:cljs]` (= `clojure -M:dev:repl`, after loading `.env`) — a development nREPL
  on the sources: `dev/user.clj` gives `(go [opts])` (opts: `wiki.server/start!`'s, plus
  `:env {…}` laid over the environment), `(load-env!)` (re-read `.env`: a key added while
  the REPL is up) and `(env! {…})` — both in effect at once, returning names, never values
  — / `(stop)` / `(restart)` over
  `wiki.server/start!`/`stop!`, `(wiki "cmd" …)` to run any command in-process, and
  `(run-tests)`. While the server runs it **watches** `src/`, `test/` and `resources/` and,
  on a save, restarts with the changed namespaces reloaded (tools.namespace refresh; a
  resource change reloads all; a library **added** to `deps.edn` is loaded into the
  running JVM first (`user/sync-deps!`, Clojure 1.12's add-libs — a removed or
  re-versioned one needs the REPL restarted); a compile error leaves it stopped until the next save;
  `(unwatch)`/`(watch)`). `:cljs` adds shadow-cljs.
- `scripts/build-cljs.sh [--test]` — compile the graph store's ClojureScript
  (`libs/wiki/src/wiki/graph/`) and install `scripts/graph.cjs`;
  `--test` runs the tests first (JVM, then node on an optimized build). Host-only; runs
  itself inside `nix develop`. It stamps the bundle with a `// wiki-graph-inputs: <sha256>`
  line, a hash of its inputs (`libs/wiki/src/wiki/graph/*.clj[cs]`, `deps.edn`, `shadow-cljs.edn`,
  `package.json`, `pnpm-lock.yaml`), recomputed by `wiki.lint/bundle-inputs-hash` — keep
  the two input lists in step. `check-links` reports a stale bundle, which whoever finds it rebuilds and commits
  (the author's instruction); `.gitattributes` marks
  it `-diff` (advanced compilation renames across the whole file, so its text diffs are
  noise).
- `scripts/build-ui.sh [--test]` — compile the moldable UIs' browser code (`libs/wiki/src/wiki/ui/`,
  shadow-cljs build `:ui`, advanced) and install `libs/wiki/resources/viewer/ui.js`, stamped `// wiki-ui-inputs:
  <sha256>` over `libs/wiki/src/wiki/ui/*.clj[cs]`, the portable code the browser shares with the
  server (`libs/wiki/src/wiki/*.cljc`, `libs/wiki/src/wiki/markdown/`, `libs/wiki/src/wiki/graph/`) and the same build files as the graph bundle
  (`wiki.lint/bundles` lists both; keep its input lists in step with the scripts).
  `--test` then runs `test/ui/run.sh`. Host-only, under `nix develop`. The bundle also
  carries the viewer's LaTeX math (`libs/wiki/src/wiki/ui/math.cljs`, with KaTeX from `package.json`
  compiled in by shadow-cljs; see [[viewer]]). Editing
  `shadow-cljs.edn` or `deps.edn` stales **both** bundles: rebuild `scripts/graph.cjs` too
  (and the native core, below).
- `scripts/build-icons.sh` — render the wiki's icon, the viewer's
  `libs/wiki/resources/viewer/favicon.svg`, for every other platform (the author's instruction): the
  viewer's `apple-touch-icon.png` (180 px, square and opaque: Safari on iOS takes no SVG for a
  home-screen icon), the iOS app's `AppIcon` asset catalog
  (`libs/wiki-apple/Apps/Wiki.swiftpm/Sources/Assets.xcassets`, 1024 px, square and opaque:
  the system masks it) and the Mac app's `libs/wiki-apple/Resources/AppIcon.icns` (the
  rounded drawing on macOS's grid, 824 px of 1024, which `swift.sh bundle` copies in). Run it
  after changing the favicon; the outputs are committed. Host-only (`iconutil`), under
  `nix develop` (`rsvg-convert`, `magick`).
- `scripts/build-native.sh` — compile the core the wiki's native apps run (`wiki.native`:
  the moldable native core's API, `co.fwoar.moldable-native.api`, with the wiki's objects,
  components and Markdown; shadow-cljs build `:native`, advanced, datascript's externs) and
  install `libs/wiki-apple/Sources/WikiKit/Resources/wiki-core.js`, stamped `//
  wiki-native-inputs: <sha256>` over the same portable code as `ui.js` and
  `libs/moldable-native`'s sources ([[moldable-native]]). Host-only, under `nix develop`.
  Its conformance test is `wiki.native-test` (in `clojure -M:test:run-tests`: node runs the
  bundle against the server's trees); WikiKit's offline fixture is written by
  `clojure -M:test -m wiki.native-fixtures`, the same bytes at every run over the same
  checkout; with `--check` it writes nothing and says whether the committed fixtures are
  what the checkout gives, exit 1 if not (`ticket:c03dc109`, the author's instruction; a write also
  stamps the fixtures' inputs, which `check-links` compares: `ticket:59002431`;
  [[moldable-native]]).
- **The Markdown engine's tools** (job 12, the author's instruction; [[moldable-ui]],
  "Conformance"). None writes anything committed; all are host-only.
  - `scripts/build-markdown-tools.sh [bench] [engine] [--page]` — compile the tools' bundles
    into `target/markdown-tools/` (gitignored; `wiki.markdown-tools-build`, so
    `shadow-cljs.edn` is untouched and no committed bundle goes stale): `bench`, the native
    core with `wiki.native-markdown-bench` beside it (`bench/md-bench.js`); `engine`, the
    engine alone (`engine/md-engine.js`, for the fuzzer and the counts); with neither, both.
    `--page` also builds the engine with its references and writes
    `target/markdown-tools/try.html`, one file that works offline: any text, or any of the
    specifications' examples, drawn by the engine beside a reference with their
    differences, and every example run at once with the count passed
    (`test/markdown/make-try-page.mjs`, which refuses to write a page holding a local
    address or a secret). Runs itself under `nix develop`.
  - `clojure -M:test -m wiki.markdown-bench [--repeat N] [--out FILE.json] [--no-jvm]
    [--no-jit] [--no-jitless] [FILE ...]` — what Markdown costs a page's first drawing: the
    parse and the turn into data timed apart (and the tree as data with nothing resolved,
    and what the `:page` capability reads off it), in the wiki's native core in node with
    `--jitless` (as JavaScriptCore in the apps), with a JIT, and on the JVM, over
    `graph/db.json` as the apps load it. A file under `wiki/`, `sources/` or `raw/` is that
    document; by default the largest pages, a short one and the largest sources. Prints a
    table of milliseconds (the first run, and the least and mean of `--repeat` more,
    default 3) and the whole as JSON (to `--out`, or after the table). Needs the `bench`
    bundle ([[moldable-native]], "Measuring").
  - `node test/markdown/fuzz.mjs [--seed S] [--n N | --seconds T] [--dialect
    commonmark|gfm|both] [--out FILE.json] [--jvm] [--against OTHER-BUNDLE]` — differential
    fuzzing of the engine against a reference (commonmark.js; micromark with GitHub's
    extensions), seeded so a seed gives the same inputs, each output normalized as the
    specification's tests normalize it (`test/markdown/normalize.mjs`). Every difference
    is minimized, clustered by where the outputs part and printed with its input (and
    written to `--out`). **It finds bugs and is never a score**: there is no pass rate and
    no list of differences it keeps quiet about. `--jvm` also draws each input on the JVM
    (`wiki.markdown-render`) and lists where the engine's two sides differ, which they must
    never do; `--against` compares two builds of the engine byte for byte instead (a change
    meant only to make it faster, against the build before). Default: 60 seconds, both
    dialects. Needs the `engine` bundle.
  - `clojure -M:test -m wiki.markdown-drawings [--base COMMIT] [--out DIR] [--threads N]
    [--status-only] [PATH ...]` — the drawing-change report: every page (and every Markdown
    file of a PATH given) drawn by the server's own drawing of a page, once with the
    engine of `--base` (default `git merge-base HEAD main`) and once with the working
    tree's, over the same texts and graph. Writes to `--out` (default
    `target/markdown-drawings/`) `drawings.json` (each document that differs, with its
    diff), `drawings.html` (the fragments before and after, side by side) and
    `status.json` (the examples passed, CommonMark and GFM, on the JVM and in JavaScript);
    `--status-only` writes that alone. A few minutes a side. A difference it shows stands
    only if it brings the page closer to CommonMark.
  - `node test/markdown/spec-counts.mjs [BUNDLE]` — the specifications' examples the engine
    passes in JavaScript, as JSON, counted as the spec test counts them (and, beside that,
    under the specification's own normalizer).
- `scripts/tlc.sh [-v] [MODEL.cfg ...]` — check the TLA+ specifications under `spec/` with TLC
  ([[sync-spec]]): every `spec/**/*.cfg`, or the ones named. A model's first line says what
  TLC must find (`\* expect: ok`, `violation of invariant NAME`, or `violation of property
  NAME`), so a variant broken on purpose passes when it is refuted — with one worker, so an
  invariant's trace is a shortest one (a liveness counterexample need not be); exits 1 otherwise, and prints each model's states and time (`-v`:
  TLC's whole output). Run from any directory. Host-only, under `nix develop` (nixpkgs'
  `tlaplus`).
- `scripts/vendor-viewer.sh` — re-copy pnpm-managed JS deps into libs/wiki/resources/viewer/vendor/ after updates.
- `scripts/build-edge.sh [--test]` — compile the share edge mirror's Worker (shadow-cljs build
  `:edge`, `:target :esm`, `:simple` optimizations since the code is interop on Cloudflare's
  objects) into `edge/dist/worker.js`. Host-only, under `nix develop` like build-cljs.sh.
  `shadow-cljs.edn` is an input of the graph bundle's stamp, so editing it means rebuilding
  `scripts/graph.cjs` too. `test/edge/run.sh` is the end-to-end test: a throwaway knowledge
  base, the real server with a share listener, and the compiled Worker in node
  (`test/edge/worker-host.mjs`, in-memory R2 and Durable Objects). **Its ports come from
  the environment**, as `test/ui/run.sh` takes `UI_E2E_PORT`: `EDGE_E2E_PORT` is the
  server's (default 18788) and the share listener's and the Worker's follow it (+1, +2;
  `EDGE_E2E_SHARE_PORT`, `EDGE_E2E_WORKER_PORT` name one alone), so two checkouts run it at
  once — `EDGE_E2E_PORT=18840 scripts/build-edge.sh --test` — and it refuses to start on a
  port something already listens on (`ticket:7c118ec0`, the author's instruction). `--test`
  first fuzzes the Worker's token check against the JVM's — `clojure -M:test -m
  wiki.cap-fuzz [--seed N] [--count N] [--out FILE] [--keep DIR]`, or `--suite` for its
  tests; `CAP_FUZZ_COUNT` (default 20000) and `CAP_FUZZ_SEED` (default a new one, printed)
  say how much and which ([[share-edge-mirror]], "The two checks are fuzzed against each
  other").
- `test/ui/run.sh` (`GRAPH_STORE=datascript`: with the graph folded from the files; unset or
  `datahike`, the checkout's store serves it — [[graph-store]], "One switch") — the [[moldable-ui]] end-to-end test: this knowledge base's server on
  a spare port and headless Chrome driven over the DevTools protocol (`test/ui/e2e.mjs`,
  no dependencies) through the UIs — presentations, translators, state, accepting an
  argument, the inspector, and the designer from a new document to a saved file. Host-only
  (Chrome, `$CHROME` to say where; node 22+). Run it after changing `libs/wiki/src/wiki/ui/`,
  `libs/wiki/src/wiki/ui.cljc` or the example documents it walks (catalog, authors, inspect).
  `UI_E2E_ONLY="inspector,the designer"` runs only the parts whose titles contain one of
  those names (the full UI and Datahike suites run only on main, a branch the subsets its
  change bears on, the author's instruction; an integration branch is tested five minutes at most,
  the author's instruction); `UI_E2E_REPEAT=20` runs them that many times on one server and counts what
  failed in how many runs; `E2E_SLOW="cpu=4,latency=400"` makes the page slow and the
  server's answers late on purpose; `E2E_UNTIL` and `E2E_BOUND` (seconds) are the bounds of
  a wait on a condition and of one command to the browser. A run in which the browser gave
  no answer ends with status 3 and names the server's log it kept, the server's threads in
  it ([[moldable-ui]], "The browser tests wait on conditions"; `ticket:4013b1a2`,
  `ticket:6de1a48d`, the author's instruction).
- `nix develop -c clj-kondo --lint src test build.clj` — lint the Clojure/ClojureScript
  (config in `.clj-kondo/config.edn`; library configs in `.clj-kondo/imports/`). Keep it at
  zero errors and warnings; run it before committing changes under `src/`.

## Setup and deployment

- `scripts/git-rules.sh` — run once in each clone (`scripts/init.sh` runs it): a `pre-rebase`
  hook that refuses `git rebase`, and the settings by which a branch merged into main always
  makes a merge commit while `git pull` still fast-forwards. Why: [[graph-store]], "The ledger".
  A merge into main rebuilds the compiled bundles in the merge commit itself, never taking a
  side of one (the author's instruction), and is made with `--no-autostash`: in a checkout several
  sessions share, an autostash moves their uncommitted work aside and can leave conflict
  markers in it when it is put back.
- `scripts/init.sh` — refresh the working copy: merge `origin/main` into the `agent` branch
  (the agent may only push to `agent`, so canonical updates arrive this way; the agent's own
  commits are preserved), hydrate all Git LFS objects (embedding vectors + raw/ sources), and
  rebuild the gitignored search index with `bin/wiki build-index`. Runs on boot (via `deploy/50-wiki`) and on an interval (the
  `deploy/services.d/wiki-refresh` s6 longrun timer); serialized
  with `flock`, skips the merge when the tree is dirty, and on conflict leaves the merge in
  progress for the agent to resolve on request (later cycles skip until it's resolved). It
  **never** rebuilds the embeddings — those are committed and pulled (rebuild deliberately with
  `bin/wiki build-embeddings`). Without a JRE 17+ and the app (`$WIKI_CLASSPATH`, `$WIKI_JAR`, or the sources with the `clojure` CLI) it still merges and hydrates, and
  skips the index rebuild with a warning.
- `scripts/build-image.sh [--platform P] [--to TARGET] [--rebuild-base]` — the
  standalone wiki image, in two stages: the OS base (flake output `wiki-base`: jlink'd
  JRE, git, git-lfs, ssh, bash, flock, certs), built by Nix inside a `nixos/nix`
  container and cached in `target/nix-base/` by flake hash; then the app layered by Jib
  (`clojure -T:build image`, jib-core in build.clj). The image holds no wiki: mount a
  knowledge base at `/wiki` (`docker run -p 8788:8788 -v "$PWD:/wiki" wiki:latest`;
  default command `serve`, any other command works). Needs a docker daemon (Rancher
  Desktop's `~/.rd/bin` on a Mac). See `deploy/README.md`.
- `deploy/Dockerfile` — the **agent container**: the hermes agent image (`AGENT_BASE`) with
  `/nix`, `/opt/wiki` and `/app` copied out of `wiki:latest`; only `/opt/wiki/tools/bin`
  (JRE, git, git-lfs, ssh, curl — the flake's `wikiTools` profile) goes on PATH, and
  `WIKI_CLASSPATH=/app/classes:/app/lib/*` makes `bin/wiki` run the Jib layers instead of
  a jar. No apt packages, no jar to copy.
- `deploy/50-wiki` — s6-overlay cont-init that runs once (as root) before the agent service:
  ensures the working copy exists at `/opt/data/llm-wiki` (reuse a pre-existing volume clone or
  clone an empty mount; a non-empty non-repo dir is a hard error), then delegates to `scripts/init.sh`.
  See `deploy/README.md` for the Dockerfile/run wiring, env vars, and SSH/LFS prerequisites.
- `deploy/services.d/wiki-refresh/run` — s6-overlay longrun "timer" (legacy `/etc/services.d/`
  layout): re-runs `scripts/init.sh` every `WIKI_REFRESH_INTERVAL` seconds (default 900),
  inheriting the container env via `with-contenv` so the periodic refresh keeps its SSH/cache
  settings.

## Sources

- `scripts/build-markdown-tools.sh`, `test/wiki/markdown_bench.clj`, `test/wiki/markdown_drawings.clj`, `test/markdown/fuzz.mjs`, `test/markdown/spec-counts.mjs`, `test/markdown/make-try-page.mjs` (what each tool says of itself)
- [[facts#f9185601]] (this documentation came with the tool)
