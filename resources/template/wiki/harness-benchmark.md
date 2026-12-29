# The harness benchmark

A benchmark made from this knowledge base's own history, to show whether the frame harness
(frame-store-harness-for-llm-agents) does better than a plain agent
(the author's instruction). Each ingest the log records is run again from the commit before it and
scored against what the operator accepted. Each bug ticket is run again from the commit
before its fix and scored by that fix's own tests. Both contestants are given the same task,
the same model and the same budget. It is the command `bin/wiki bench` ([[command-reference]]),
ticket `ticket:965f3dde`.

## What is held out

A judge session holds the history from 11 December 2026 on. The sessions that build tasks
and scorers read only the history up to a cut: the newest commit of main's first-parent line
dated on or before the day `bench/config.json` names (`"until": "2026-12-10"`, commit
`156f5641`). `wiki.bench.git/within!` refuses a commit that is not the cut or one of its
ancestors. The judge makes its own manifests with the same command (`bench manifest --until
DAY --tip REV`).

One thing is not held out and cannot be: the stereotypes measured are today's, and
`ingest-source` was generalized on 2026-12-13 from 40 past ingests
(frame-store-harness-for-llm-agents, "A first harness"). The ingests up to the cut are
therefore the harness's training material, and a result on them says less than one on the
judge's.

## The tasks

`bin/wiki bench manifest` writes two files, `bench/ingests.json` and `bench/bugs.json`. A
task names commits and paths and holds nothing of an answer. The answer is a reference to a
commit, read only by a scorer.

**An ingest** is found from its log entry:

- `logged` is the commit that added the entry's heading (the commit that split the log into
  months adds none);
- the entry names files: wiki links, `source:` and `raw:` links, paths under `raw/` and
  `sources/`, and page names written bare;
- the work began at the oldest commit of the run of commits nearest the log entry that
  created a file the entry names, looked for up to 50 commits back with gaps of at most 12
  (else the commit that last changed a page it names, up to 15 back);
- `before` is that commit's parent, and `accepted` is `logged`;
- the answer is the named pages added or changed from `before` to `accepted`, the graph
  transactions added that say something of them, and the review items filed about them;
- the inputs are the files added under `raw/`, `sources/` and the federated caches that the
  entry or an answer page names. A workspace is given them as the accepting commit has
  them, so that a contestant cites the same extraction the operator's pages cite.

Of 193 ingest entries in the log up to the cut, 192 became tasks (one heading was added by
a merge commit, which the manifest does not read) and 155 resolved to commits with at least
one answer page. By kind: 125 are ingests of a source (116 resolved), 50 are changes to the
tool logged as ingests (29 resolved) and 17 only rework existing pages (10 resolved). 68
have an accepted graph transaction; the early ones predate the graph. The 37 that did not
resolve name no page that changed near their log entry.

**A bug** is found from its ticket as the cut has it: the commits its outcome names (else
the commits whose message names the ticket), oldest first. `before` is the first one's
parent and `fix` the last. Its tests are the test files those commits added or changed,
and in each the tests whose text differs from `before` to `fix`. Each is marked with its
platform: `jvm`, `cljs`, `browser`, `edge`, `rust` or `swift` (which needs Xcode: marked,
not dropped).

Of 52 bug tickets at the cut, 51 are done and all 51 resolved to commits. 44 have a fix
that changed tests which could be told apart: 24 with JVM tests, 33 with Swift tests, 4 with
browser tests (a fix may have several). 7 fixes changed no test file. A fix is marked `wide`
where its commit is also another ticket's or changes more than 12 source files (its tests,
the exported template, compiled bundles, fixtures and documentation aside), and `one-chain`
where its commits are all there is between `before` and `fix`.

Two cases of a shared commit are told apart (`wiki.bench.manifest/bugs`):

- **An umbrella.** A ticket whose commits are those of the tickets that are part of it
  (`:ticket/part-of`) is the sum of its children. It is wide and marked `umbrella`; sharing
  a commit with it does not make a child wide. There is one, and three of its children are
  narrow as a result.
- **A split.** Where tickets that are not parent and child share a commit, each keeps the
  tests its own words name and no other sharer's do: a test by its name, else a test file
  by its subject (`markdown_test.cljc` is about `markdown`; a subject as general as `wiki`
  names nothing). A ticket left with tests is narrow by them and `split` records what was
  shared and what was left out; one left with none stays wide. Four tickets are split: one
  with JVM tests and three with Swift tests.

6 fixes stay wide, where 13 were before the two cases were told apart.

## A replay

`bin/wiki bench run TASK --contestant WHO --model ID` replays one task
(`wiki.bench.replay`).

**The workspace hides the future by construction.** It is a new repository outside this
one (under the system's temporary directory) into which only the task's `before` commit was
fetched: it holds that commit's ancestors and no object made later. Before a contestant
starts, the workspace is asked for the accepting or fixing commit and for this checkout's
tip (`git cat-file -e`); the run stops if it has either, and the answer is recorded in the
run (`hidden`). `FETCH_HEAD`, which names where the commit came from, is deleted. A
contestant's shell commands run under the system's sandbox (`sandbox-exec` on macOS), which
refuses them this repository — the main checkout and every worktree — and the network; its
file tools answer only inside the workspace.

**For an ingest the workspace also gets today's vocabulary** (`graph/schema.json`,
`graph/types.json`), `models.json` and `plugins/`, and for the harness today's stereotypes
as one transaction, made of every statement the transaction files make of a stereotype frame
and nothing of a task's worlds or a page. Both contestants work on the content as it was.
The workspace is given the `before` commit's own vectors out of this repository's git-lfs
store (`embeddings/*.npy`); a run whose vectors are not in the store is refused before a
model is asked, naming the `git lfs fetch` that brings them. Runs before this was so had
git-lfs's pointers there, and the harness's search answered them by words alone.

**The contestants**:

- `stub` asks no model. It leaves a recorded outcome: `empty`, `reference` (the accepted
  answer itself), `damaged` (the answer with errors planted) or `thinned` (the answer with
  one page left out). It proves the machinery and
  tests the scorers; it is nobody's score.
- `plain` is one conversation of the model with the task's words and six tools (read, write,
  edit, list, search, run a shell command), told to follow the repository's `AGENTS.md`.
- `harness` is today's program pointed at the workspace, in the same process. For an ingest:
  `frame orchestrate` (one frame tried unless `--frames` says more), then `frame write`
  dry and with `--apply` (every proposal the harness does not itself refuse: no session
  stands between), then `build-index`. What it proposes of the graph stays staged, and the
  scorer reads the stage. For a bug: the debugging family below, in a throwaway knowledge
  base beside the workspace.

**The budget is the same for both, and its tokens are read on one of two meters.** Every
request to a model passes through `wiki.ask/chat-stream`, which the run wraps. A request is
recorded with its tokens by kind: prompt tokens the cache neither gave nor kept (uncached),
tokens written to the cache, tokens read from it, and output. Two meters are made of them
(`wiki.bench.replay`):

| Meter | What it counts |
|---|---|
| `raw` | Every token of every request's prompt and output, cached or not |
| `charged` | Each kind of token by its weight, as a multiple of an uncached prompt token: uncached 1, cache written 1.25, cache read 0.1, output 5 |

The weights are data in one place (`wiki.bench.replay/charge-weights`). They are weights
and not prices: the charged meter says how much a run asks of a provider in the unit of
one uncached prompt token.

The cap is requests, tokens on the meter `--meter` names, and seconds. The default is the
raw meter with 40 requests and 400,000 tokens, a placeholder the lead session chose; the
operator has named the model (`claude-sonnet`, the author's instruction) and not yet a budget or
a meter.

A run's budget stops it in one of two ways, and the run's record says which (`stop`):

- **cap reached**: the requests, the tokens on the meter or the seconds are spent, and the
  next request is refused;
- **one request larger than the cap**: a request whose prompt alone is more than the cap of
  tokens is refused before it is sent. Its size is counted here: the characters of its
  messages, four to a token (`estimate`). The count errs low. In the 222 requests of the
  first round's plain runs a token was never more than 2.9 characters of the messages (the
  median 2.3), so a request is refused unsent only where it is certainly too large.

A run stored before requests were counted ahead is read the same way from its
`requests.json`: one of its requests that alone met the cap is reported as such, and as
having been sent.

**A bug is run in one of two modes**, recorded in the run (`mode`):

| Mode | What the contestant is given | What it measures |
|---|---|---|
| `report` (the default) | The ticket's title and detail as they were when it was opened | Fixing a bug from its report: finding the cause and choosing the fix |
| `failing-test` (`--with-failing-test`) | The report, and the source of the fix's telling tests as the fix's commit has them in its test files (each file's ns form and the tests' own text; never the fix) | Making a given failing test pass: the names, messages and shapes the accepted fix chose are told, so the strict verdict is one any contestant can meet |

**A run is kept** under `scratch/bench/runs/<task>--<contestant>--<time>/` (gitignored):
`run.json` (task, contestant, model, budget, status, usage, the `hidden` check), `task.txt`,
`requests.json` (each request's tokens and time), `transcript.json` (the plain agent's
conversation, written after every turn), `frames/` and `harness-steps.json` (the harness's
worlds' logs and each command it ran), `stage.json`, `output.diff` and `score.json`. The
workspace is a whole checkout and is removed after scoring unless `--keep` is given.

A run cannot yet be stopped and taken up again. The plain agent's conversation is on disk
after every turn and the harness's worlds keep their own logs, so `bench run` can resume
once a world's run can (`ticket:0c0ebf86`).

## The scorers

**A bug** (`wiki.bench.score/bug`): a checkout of the contestant's work, the fix's test files
laid over it, the tree's own `build-index` run (a test may read `graph/db.json`, which no
checkout holds), and each named test run by name in the tree's own JVM. A test's result is
`pass`, `fail`, `missing`, `does not compile` or `not loaded`, and every assertion it made
is recorded with its form, its result and what was thrown.

A test file is read form by form where it cannot be required whole
(`resources/wiki/bench/driver.clj`). A test that names what the tree lacks then does not
compile, and the file's other tests still run. Before this, one new test that called a
function of the fix took every test of its file with it: two unchanged tests of the first
draw counted as telling for that reason alone.

`bench validate bugs` runs the same tests on the untouched `before` tree and on the fix. A
test **tells** when it does not pass before and passes on the fix; an assertion tells in
the same way, named by its form and which occurrence of that form it is in its test. A
ticket with no telling test is left out of a draw. `--suite` also runs the tree's own JVM
suite, to see what the change broke.

**A bug has two verdicts**, reported side by side:

| Verdict | A run has it when | What it says |
|---|---|---|
| `solved` (strict) | Every telling test passes | The contestant reproduced the accepted fix closely enough for that fix's own tests |
| `solved (determined)` | Every telling assertion that the task's words determine passes | The contestant did what the report asks, wherever a test of the fix can tell |

The second rests on a reading by hand of each task (`bench/telling-tests-review.json`):
what the contestant was told, against every telling assertion of the accepted fix. Each
assertion is put in one of three classes, and a test takes the class of its assertions
(`c` where it cannot run without the fix's names, `a` where all are `a`, else `b`):

| Class | An assertion that | Example from the first draw |
|---|---|---|
| `a` | The task's words determine: any correct fix passes it | After `ticket add --help` there are still three tickets ("write nothing") |
| `b` | Asks for a detail the words do not state: an exact message, an exact shape, both of two alternatives the ticket offered | The refusal reads `unknown option --bogus`; `--help` prints the usage line, where the ticket says "refuse … (or answer --help with the usage line)" |
| `c` | Calls a name only the accepted fix introduced | `iroh/compressed`; the namespace `wiki.wikitext`; `ui/check-global-table` |

A task with no class-`a` assertion is **not decidable from the report**: no test of its fix
can tell a correct fix from the accepted one's details. The determined verdict is a
necessary condition and not a sufficient one: it covers the part of a report some JVM
assertion reaches (for `ticket:910ba191`, one of the three components it names).

The first draw's ten bugs have 15 telling tests and 64 telling assertions:

| | Class `a` | Class `b` | Class `c` |
|---|---|---|---|
| Telling tests (15) | 0 | 11 | 4 |
| Telling assertions (64) | 5 | 32 | 27 |

No telling test is determined whole. Four tasks are decidable by their class-`a`
assertions and six are not:

| Task | Class of its telling tests | Determined assertions | What they are |
|---|---|---|---|
| `ticket:d5ca1cc9` | b | 2 | nothing is written after `add --help`, nor after `add --bogus` |
| `ticket:01020e32` | b | 1 | the designer's prompt no longer offers `[:explore …]` |
| `ticket:095815f5` | b | 1 | a held text whose ref has a comma is not sent again |
| `ticket:910ba191` | b, c | 1 | the `:upload` pane is not an island |
| `ticket:65dab61e` | b | 0 | every assertion counts the problems reported (two for two branches) |
| `ticket:b7bfc8b5` | b | 0 | the whole document a port is given, node for node |
| `ticket:eca68af9` | b, b | 0 | exact messages; keys the fix chose; which way an inconsistency is settled |
| `ticket:3f94fab0` | b, b, b | 0 | the report names HTML attributes, the tests the data a native port is given |
| `ticket:203f4656` | c | 0 | every assertion calls `iroh/compressed` |
| `ticket:4c482edc` | c, c | 0 | `ui/check-global-table`; the core's new `command-table` offer |

**An ingest** has no such key: two good ingests share no sentence. Its score is in parts
that can each be defended, reported apart (`wiki.bench.score/ingest`):

| Part | What it measures | How |
|---|---|---|
| `citations` | Do the pages hold up on their own terms? | The mean of the shares defined: pages with a Sources section; links that resolve in the contestant's tree; quotations found in the extraction cited; cited pages and lines the extraction has; citations of an extraction that name a place |
| `coverage` | How much of the documents is used? | The mean, over the task's extractions, of the share of each one's pages that a claim cites (its lines, where it has no pages and the accepted pages cite it by line); the accepted pages' figure beside it |
| `places` | Do they rest on the same parts of the source? | F1 of the places cited (an extraction's page, or its line) against those the accepted pages cite |
| `graph` | Agreement with the accepted judgments | F1 of (ref, attribute, value) triples against the accepted transaction's, summaries aside, new pages matched to the accepted ones by name; type and category agreement beside it |
| `links` | Was the ingest worked into the same pages? | F1 of the existing pages changed against those the accepted ingest changed; how many accepted new pages have a counterpart |
| `lint` | Did it leave the wiki clean? | Lines the tree's own linter, as the commit before the work has it, prints for the result and did not print for the base; the accepted history's figure beside it (`--lint`) |
| `review` | What was left to the operator? | Review items filed, beside the accepted ingest's count |

Nothing adds the parts up. The quote checker is a function that can be replaced
(`wiki.bench.score/quote-check`: a text and the extractions it cites, to the quotations not
found); it is `wiki.quotes` until the stricter one of `ticket:aaae9a2e` lands. It compares
letters, so a page that quotes its own translation of a Latin extraction has its quotations
counted as not found, in the accepted pages as in a contestant's.

Three things hold for every part that reads citations:

- **A claim's citations are read, not the Sources section's listing** (`body`). The text
  before `## Sources` counts, less the list items that begin with an extraction: such an
  item lists a source, with or without the section's heading. A range of pages in a listing
  is no place a claim rests on; counted, it gave a page that wrote `pages 1–10` in its
  Sources section the coverage of the whole document.
- **`citations` is a quality of what is there.** A page left out can raise it (the page
  with the weakest shares is gone); what is left out is `links`' and `coverage`'s to say.
- **A place is a page or a line.** `(page N)`, `pages N–M`, `line N`, `lines 7, 47–85` are
  resolved against the extraction. A heading, a section sign, an article or a book and
  chapter (`§13`, `a. 1 co.`, `XX.23`) are not: they would need each document's own
  structure read. Of 664 citations of an extraction in the accepted pages' claims, 135
  name pages, 133 lines, about 90 a section or heading, and the rest no place.

**The lint part runs the tree's own linter.** Today's `check-links` reads an old layout
(one `facts.md`) as hundreds of faults, so the base and the result are each linted, in a
checkout of their own, by the linter of the commit before the work
(`wiki.bench.score/own-linter`): where the tree has `wiki.main`, its own `build-index` and
then `clojure -M -m wiki.main check-links`; before that, `python3 scripts/check_links.py`.
The figure is the lines printed for the result and not for the base, and the accepted
history's own figure (the accepting commit against the commit before) is beside it, kept
under `scratch/bench/lint-accepted/`. Of the 155 resolved ingests, 70 have the Clojure
linter and 36 a Python linter that needs only the standard library. The other 49 have a
Python linter that imports PyYAML, which this machine's Python does not have and nothing
is fetched: for those the part says it was not run and why, and has no figure.

**The scorers are checked on history itself** (`bench validate ingests`): the accepted
result is scored on its own task, beside two copies of it.

- `damaged` has errors planted in place and nothing left out: every other quotation's words
  reordered, every other page number moved by a thousand and line number by a hundred
  thousand, every other link broken, a Sources heading removed, every other type changed,
  the categories changed, every other entity a relation names changed. In a page the ingest
  updated, the errors go in the lines it added, which are the lines scored.
- `thinned` has one page left out: the first page the ingest updated left as it was, or,
  where it updated none, its last new page (when it made more than one).

`citations`, `coverage`, `places` and `graph` are checked against `damaged`, and `links`
against `thinned`. The accepted result must score at the top and the copy lower:

| Part | Tasks it is defined on | Accepted above the copy | Equal | Accepted below |
|---|---|---|---|---|
| `citations` (against `damaged`) | 155 | 144 | 11 | 0 |
| `coverage` (against `damaged`) | 50 | 45 | 5 | 0 |
| `places` (against `damaged`) | 57 | 57 | 0 | 0 |
| `graph` (against `damaged`) | 67 | 65 | 2 | 0 |
| `links` (against `thinned`) | 122 | 122 | 0 | 0 |

What is equal is a copy in which the planted errors changed nothing that is scored. The
eleven on `citations` each only add lines to one existing page; in the one looked at
(`ingest-839373dd`) the single link broken was one that did not resolve in the reference
copy either. The five on `coverage` have paged documents that no claim cites by page (0
either way). The two on `graph` have a transaction that says only a year, or aliases. The
33 tasks `links` is not checked on made one page and changed nothing else.

The accepted result's own `citations` is 0.709 on average and not 1. One cause seen, in
that same task: the reference copy holds the accepted pages and not the facts or the
unnamed pages the accepting commit also added, so a link to one of them does not resolve
in it. How much of the gap that is has not been measured.

Before these repairs the same check gave two tasks where the accepted result scored below
the damaged copy on `citations`, and 12, 3, 3 and 76 equal on `coverage`, `places`, `graph`
and `links`. The causes were four:

| What was seen | Cause | Repair |
|---|---|---|
| `citations` higher for the damaged copy (2 tasks) | The Sources heading removed, the section's listing was read as claims' citations, one of them placed; and a dropped page took the weakest shares with it | Listings are not claims, heading or no heading; leaving a page out is a copy of its own |
| `coverage` and `places` unmoved (12 and 3) | In an updated page the errors were planted anywhere, mostly outside the added lines that are scored; a Sources listing's `pages 1–10` covered whatever a claim lost; the planter read `ep. 2` as a page | Errors go in the added lines; listings are not places; a place is a word of its own |
| `graph` unmoved (3) | A transaction with no type or category had nothing planted | Relations are damaged too |
| `links` unmoved (76) | An ingest that updated no page had nothing dropped | A new page is left out instead |

`coverage` is defined on 50 tasks (37 before) and `places` on 57 (45 before), by resolving
line citations. They stay few because most tasks' extractions are Markdown with no page
markers and their pages cite by heading or section, or name no place.

The lint part was checked on 25 tasks (`bench/validation-lint.json`): the linter ran on 19 and
could not on 6 (PyYAML). On the 19 the damaged copy has more new lines than the reference
copy on 16 and as many on 3, never fewer. The accepting commit itself has no new line on 3
tasks and one on most of the others. The reference copy has more than the accepting commit,
because it holds the accepted pages and transactions only and not the index, the log or the
embeddings that the commit also changed: a contestant's figure is to be read beside the
reference copy's, not beside zero.

The figures are in `bench/validation-ingests.json`, `bench/validation-lint.json` and
`bench/validation-bugs.json`.

## The scoreboard

`bin/wiki bench board --out FILE` writes every stored run (`--label` for one round's) with
each part of its score and where it is kept, with the validation summaries and the
manifests' counts. A run has both meters, recomputed from its requests whenever it ran
(`meters`); why its budget stopped it, and what the same cap would have done on each meter
(`stop`, `stop-on`); for a bug both verdicts, the class of each telling test and the mode
(`verdicts`, `test-classes`, `mode`). `summary` counts the model runs by family and
contestant. A stub run is labelled as one.

`bin/wiki bench rescore --label NAME` scores stored runs again with no workspace and no
model: the task's workspace is made anew and the run's own `output.diff` applied to it. The
score there was is kept once as `score-first.json`.

`bench draw --seed N` picks the tasks of a round and records how: ingests of a source with
an extraction to cite and a new page accepted, and bugs with a telling JVM test whose fix
is one chain and not wide.

## The first round

Twenty tasks up to the cut, drawn with seed 20261227 (`bench/draws/first-twenty.json`): ten
ingests of 91 eligible and all ten eligible bugs. Both contestants asked `claude-sonnet`
under the placeholder cap. The runs are under `scratch/bench/runs/` (label `round1`).

- **Bugs: neither contestant solved any of the ten.** The plain agent made a change in nine
  and reached the cap in four; the harness's worlds proposed a fix that applied in eight
  and none in two, and reached the cap in six.
- **Ingests: the plain agent left pages in eight of ten, the harness in one.** The harness
  reached the token cap in all ten before its plan was applied, and in two a single
  request of the orchestrator's, which carries the documents whole, was larger than the
  whole cap. The plain agent reached the cap in seven.

What the round shows is about the benchmark more than about either contestant:

- **The cap counts every prompt token, cached or not.** A conversation that sends 40,000
  tokens again each turn spends 400,000 in ten turns, so the cap of requests never binds.
- **A fix's tests ask for the accepted fix, not for a fix.** `ticket:d5ca1cc9`'s report
  says the command should refuse a title that begins with `--` "or answer --help with the
  usage line"; its test asks for both, with one error message. Both contestants refused
  the title and failed the test. Some tests also call functions the accepted fix added.
- **The lint part was not usable on old commits**: today's `check-links` reads an old
  layout (one `facts.md`) as hundreds of broken citations, in the base and after.

### The round read again

The 40 runs were not made again. Their requests were metered again on both meters, their
bug diffs applied to new workspaces and scored again by the repaired scorers
(`bench rescore --label round1`), with no request to a model.

**On the charged meter the cap would have stopped 4 of 40 runs, where the raw meter stopped
27.** A run's charged tokens are between 0.26 and 1.25 times its raw tokens, the median
0.37: most of a conversation's prompt is read from the cache.

| Runs (10 each) | Requests | Raw tokens | Charged | At the cap, raw | At the cap, charged |
|---|---|---|---|---|---|
| Ingest, plain | 108 | 3,969,413 | 1,454,209 | 7 | 0 |
| Ingest, harness | 62 | 5,069,018 | 3,977,734 | 10 | 4 |
| Bug, plain | 114 | 2,567,104 | 805,171 | 4 | 0 |
| Bug, harness | 172 | 3,434,267 | 1,041,651 | 6 | 0 |
| All 40 | 456 | 15,039,802 | 7,278,765 | 27 | 4 |

The four are harness ingests whose orchestrator's requests carry the documents whole and
are written to the cache, which weighs more than an uncached prompt. In two of them one
request alone was larger than the cap on both meters (488,682 and 736,339 raw tokens), and
in a third on the charged meter only (384,814 raw, 477,811 charged). Such a request is now
refused unsent only where the count made here shows it, and the count errs low: at four
characters to a token and this cap, a request is refused from about 1.6 million characters
of messages. Whether these three would have been is not known, since the harness's
messages were not kept; one that is sent and alone meets the cap is still reported as
larger than the cap.

**Under the determined verdict the bugs are no longer all unsolved.** The strict verdict
stays 0 of 10 for both contestants.

| | Plain agent | Harness |
|---|---|---|
| Solved (strict), of 10 | 0 | 0 |
| Decidable from the report, of 10 | 4 | 4 |
| Solved (determined), of the 4 decidable | 3 | 2 |

Both contestants pass the determined assertions of `ticket:d5ca1cc9` (2 of 2) and
`ticket:01020e32` (1 of 1), and neither that of `ticket:910ba191` (0 of 1). The plain agent
passes that of `ticket:095815f5` and the harness does not.

Four tasks and one run each say little about either contestant. They say that the strict
verdict's 0 of 10 was the scoring rule's doing.

### What a rerun needs

- **A budget and a meter from the operator.** Given: 1,000,000 tokens a run on the charged
  meter (the author's instruction). In the first round 400,000 on that meter would have
  stopped 4 of the 40 runs; on the raw meter it stopped 27.
- **The harness's ingest entry given documents it can hold.** Done since: documents of
  more than 12,000 words together (`wiki.frame-work/default-bound`) are ingested a part at
  a time, as the harness takes any document too long for one world (`frame work`;
  frame-store-harness-for-llm-agents, *A work ingested in parts*). Each part's world is
  applied before the next is run; one left incomplete is passed over, and the run's status
  says how many were applied. Of the ten drawn ingests eight are that long. The plain
  agent is given the same documents and reads them as it chooses.
- **A mode for the bugs.** `report` with the determined verdict is decidable on 4 of the
  10 drawn bugs; `--with-failing-test` makes the strict verdict fair on all of them and
  measures a narrower thing.
- **A second draw.** With the umbrella and the splits told apart, the tree's index built
  before its tests and Datahike's tests run under their alias, 22 of the 24 bugs with JVM
  tests have a telling test (16 before) and 17 of those are narrow and one chain (10
  before): 7 beside the 10 drawn.
- **A reading of every newly drawn bug** into `bench/telling-tests-review.json`: without
  one a task has no determined verdict.

## The second round

The same twenty tasks, one run of each contestant, `claude-sonnet`, 1,000,000 tokens on the
charged meter and 200 requests a run (the author's instruction), a bug's failing tests given to both
(label `round2`, 28 December 2026):

| | plain | harness |
|---|---|---|
| bugs solved, strict, of 10 | 7 | 6 |
| bugs solved, determined, of the 4 decidable | 4 | 4 |
| bugs, charged tokens | 788,592 | 2,694,398 |
| ingests finished within the cap, of 10 | 10 | 6 |
| ingests: citations, mean of 10 | 0.75 | 0.83 |
| ingests: coverage, mean of 6 | 0.15 | 0.20 |
| ingests: places, mean of 5 | 0.17 | 0.15 |
| ingests: links, mean of 10 | 0.58 | 0.50 |
| ingests, charged tokens | 2,424,992 | 6,177,702 |

**It does not show the harness to be better, and the harness cost about three times as much.**
One run of a task measures no chance, so the small differences are not findings. The four
harness ingests that reached the cap are all documents taken in parts (6 of 18, 6 of 32, 5 of
10 and 6 of 162 parts applied).

**The harness's ten ingests of this round searched by words alone**: the workspaces held
git-lfs's pointers and not the vectors (one task's commit has no vectors at all). Three were
run again with them (label `round2-vectors`), and the scores moved both ways:

| task | search | citations | coverage | places | links | charged |
|---|---|---|---|---|---|---|
| `ingest-44c2a2c2` | words | 0.70 | 0.00 | 0.00 | 0.17 | 1,005,422 |
| | vectors | 0.71 | 0.00 | 0.00 | 0.00 | 1,003,521 |
| `ingest-4ffaeefc` | words | 1.00 | 0.55 | 0.52 | 0.23 | 278,718 |
| | vectors | 1.00 | 0.82 | 0.41 | 0.16 | 231,244 |
| `ingest-87f547af` | words | 0.91 | 0.64 | 0.22 | 0.33 | 497,702 |
| | vectors | 0.84 | 0.27 | 0.40 | 0.67 | 556,668 |

## The debugging family

A second family of stereotypes, asked for by `ticket:b14ee3e6` (the author's instruction): a task
with several genuinely different approaches to try and judge. The drafts are data under
`bench/stereotypes/`, written for `frame import`. They are not imported or staged here: the
benchmark lays them over a replay's throwaway knowledge base only.

All five share four slots, inherited from the prototype `debug-bug`:

| Slot | Holds | Validators in words | Deterministic twin |
|---|---|---|---|
| `report` | symptom, expectation, the files involved | the files were found by a search or a read, not guessed | Datalog: the fill says where |
| `cause` | file, lines, what the code does, why that gives the symptom | the symptom follows from the named lines | Datalog: the fill names a file |
| `fix` | exact edits: path, old, new | only what the cause requires; no test weakened | script `fix-edit`: old occurs exactly once; Datalog: at least one edit, none under `raw/` |
| `check` | a command run with the fix applied, whether it passed, its output | the command was run with the fix's edits and its output shows what it says | Datalog: the fill says it passed |

Each approach adds what comes between `report` and `cause`:

| Stereotype | The approach | Its own slots | Their validators (words; twin) |
|---|---|---|---|
| `debug-bug` | Read the code and find the cause | none | — |
| `debug-reproduce-first` | Make the symptom happen before explaining it | `reproduction`: a command or new test, run, failing | it fails for the reason the ticket reports; Datalog: the fill says it fails |
| `debug-history` | Find the change that broke it | `suspects`: recent changes with a verdict each; `culprit`: the commit, its lines, its purpose | each verdict rests on the diff; Datalog: at least two looked at, the culprit names a commit |
| `debug-trace` | Instrument the path and watch | `probe`: instrumented runs, each with its edits, command and output | a run's output shows the first wrong value; Datalog: at least one run recorded |
| `debug-hypotheses` | List the explanations and test each | `hypotheses`: three or more, each with its test, result and verdict | they are different and each was tested; Datalog: at least three, one confirmed |

The worlds work on code through five scripts (`wiki.bench.debug`, registered only for a
replay): `code-search`, `code-read`, `code-history` (git log, show, blame), `code-run` (a
shell command under the sandbox) and `try-fix`, which applies edits to a copy of the code,
runs a command there and throws the copy away. A world still only proposes: its `fix` reaches
the workspace when the replay applies the chosen world's edits.

What the drafts need from the harness before they are the wiki's own:

- **A kind of filler for code.** `:slot/makes` knows page, edit, graph and review, and an
  edit is of a wiki page. The `fix` slot is a plain list here, applied by the benchmark. In
  the harness it would be `makes: "patch"`, with a proposal prototype (the file exists, old
  occurs once, never `raw/`) and an apply step outside the knowledge base's own capability,
  which today allows pages, judgments, review items and promotions and never code.
- **Script runs as graph facts.** The Datalog twins above read what a fill says of itself
  (`"fails": true`). A world's script invocations are kept in its log and not in the graph,
  so no query can ask whether the reproduction's command was in fact run and exited
  non-zero. With each invocation a fact (the script, its arguments, its exit), the twins
  check the run and not the report of it.
- **`:slot/reads` for code.** It names fields that hold pages the world must have read. The
  `cause` slot's `path` is a file read through a script, which the harness does not count.
- **Authority to run a shell.** A frame that names a script has the authority to run it
  (the author's instruction). `code-run` and `try-fix` run anything, so on the live knowledge base
  they need the confinement the replay gives them, and the operator's word.

## What is not built

- The search over stereotypes, validators and the judge: the runner takes `--frames` and
  `--max-steps`, and nothing yet varies a stereotype or a validator between runs.
- Non-JVM tests are named in the manifest and not run. Swift needs Xcode. The edge needs
  its Worker build. The browser suite of an old tree needs no package (it drives Chrome
  itself), but it needs a server of that tree on a local port, which the sandbox refuses
  with the rest of the network, and a server of an old tree started outside the sandbox
  could ask a model when it serves a page. It would add two bugs (`ticket:e2aa4fb1`,
  `ticket:ab9cdb0b`) and a second witness to two more.
- A reproduction written for the benchmark, for a bug whose fix changed no test. Of the 7
  such tickets, 3 give something that can be run again: queries that fail on Datahike
  (`ticket:eae84b08`), two edge cases of `scripts/publish-libs.sh` (`ticket:ba5add4e`), a
  ticket filed from the command line that the views do not show (`ticket:c1030246`, which
  needs a server). 3 are measurements of speed with no line to pass or fail, and 1 is an
  intermittent Swift test. None is written yet.
- The lint part for the 49 ingests whose tree's linter needs PyYAML.
- Citations by heading, section or article as places.
- Old commits' git-lfs objects (embeddings, PDFs) are not in the local store, so a test that
  reads one fails on the fix as well and is not counted as telling.
- A moldable UI for the scoreboard (the author's instruction): the lead publishes the JSON
  meanwhile.

## Sources

- `libs/wiki/src/wiki/bench.clj`, `libs/wiki/src/wiki/bench/` (`git`, `manifest`, `replay`, `score`, `debug`), `libs/wiki/resources/wiki/bench/driver.clj`; `test/wiki/bench_test.clj`
- `bench/config.json`, `bench/ingests.json`, `bench/bugs.json`, `bench/validation-ingests.json`, `bench/validation-lint.json`, `bench/validation-bugs.json`, `bench/telling-tests-review.json`, `bench/stereotypes/`
- [[facts#f9185601]] (this documentation came with the tool)
