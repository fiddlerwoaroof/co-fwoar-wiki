# LLM Wiki

A tool for building a personal knowledge base that an LLM maintains.

This file describes the tool in general: the idea, what a knowledge base contains, and the
workflows the tool supports. It says nothing about the content of any particular knowledge
base. The rules for *this* one — its conventions, and how each workflow is carried out
here — are in AGENTS.md, the schema, which overrides this file where they differ.

## The idea

Most use of LLMs over documents is retrieval: the model finds relevant fragments when asked
and derives an answer from scratch each time. Nothing accumulates.

Here the LLM instead **builds and maintains a persistent wiki** that sits between the
operator and the raw sources. When a source is added the LLM reads it and works it into the
wiki: it writes a page for the source, updates the pages on the people, ideas and topics it
touches, links them, and notes where it contradicts what was there. The synthesis is done
once and kept current, so the wiki grows richer with every source and every question.

The division of labour:

- **The operator** curates sources, directs the analysis, asks questions, and annotates.
- **The LLM** does the bookkeeping that makes people abandon wikis: summarizing,
  cross-referencing, filing, keeping pages consistent.

The idea descends from Vannevar Bush's Memex (1945): a private, curated store of documents
whose links are as valuable as the documents. The part Bush could not solve was who does
the maintenance; the LLM does it.

## What a knowledge base contains

A knowledge base is a directory — a git repository — laid out as follows. One binary works
on any directory laid out this way.

| Part | What it is | Who owns it |
|---|---|---|
| `raw/` | The source documents: PDFs, notes, web pages, data files | The operator. The LLM reads it and never changes it. |
| `sources/` | Text extracted from raw documents, citable by page or line | The LLM, write-once |
| `wiki/` | The wiki: one markdown page per file, linked with `[[ref]]` | The LLM |
| `index.md` | The catalog: every page, by category, with a one-line summary | The LLM |
| `log/` | An append-only record of what was done and when, a file a month | The LLM |
| `facts/` | What the operator said directly, one line each, cited by id, a file a month | Append-only |
| `annotations/` | The operator's margin notes and highlights on any page | The operator's words |
| Federated caches | Local copies of pages from outside wikis (Wikipedia and others), fetched only when the operator asks | Cache |
| `graph/` | A graph database of the wiki's metadata: types, relations, records | Derived, plus the LLM's judgments |
| `embeddings/` | Vectors for semantic search | Derived |
| `ui/` | Custom views over the graph, as data | The operator and the LLM |
| `AGENTS.md` | The schema: this knowledge base's conventions and workflows | Both, evolved together |

Two rules hold everything together:

- **Every wiki page cites its ground truth**: a raw or extracted source, a recorded fact, an
  annotation, or a federated page. Nothing in the wiki is unsourced.
- **Everything shares one way of naming things**: a namespaced ref (`[[page]]`,
  `[[source:…]]`, `[[raw:…]]`, `[[wp:…]]`, `[[ann:…]]`, `[[facts#id]]`) means the same in a
  page, in a URL, in a query and in the graph.

## The tool

Everything is one program, `bin/wiki <command>` (run alone, it lists its commands), plus a
web interface it serves. The pieces:

- **Search.** Full-text (BM25) and semantic (embedding) search over the whole corpus, fused
  into one hybrid ranking.
- **The graph store.** A Datalog database (datascript) built in two layers: what can be
  extracted deterministically (links, citations, dates, annotations, rows of tabular data),
  and what needs judgment, filed by the LLM one transaction per change (what kind of thing a
  page is about, who wrote what, how ideas relate). Types form a hierarchy, and health
  checks report what is untyped, stale, uncited or inconsistent.
- **The viewer.** A reading interface: pages with backlinks, link previews and margin
  notes; search; a box for asking questions; a Datalog explorer for the graph.
- **Moldable UIs.** Views over the graph described as data — queries plus a tree of
  components — with an inspector that shows any object through the views that fit its type,
  and a designer for making new ones by hand or by asking a model.
- **The server.** Serves the viewer and its APIs, an MCP endpoint for other agents, and
  share links. Access is by capability tokens; without one a visitor can only read.

## Workflows

### Ingest

The operator adds a source to `raw/` (or gives a URL, or states a fact) and asks for it to
be processed. The LLM:

1. extracts the text into `sources/` if the format needs it;
2. writes a page for the source and creates or updates the general pages it bears on —
   people, concepts, topics — each useful on its own and citing its sources;
3. updates the catalog;
4. files one graph transaction recording its judgments about the new and changed pages;
5. appends a log entry;
6. rebuilds the search index, the graph and the embeddings;
7. runs the lint and clears what it reports.

A statement made directly by the operator is recorded in the facts first, so the pages
built on it have something to cite.

### Tabular data

A table (a CSV export, say) is not summarized row by row. A mapping file says how its rows
become entities in the graph — and how the things rows name (a producer, a place) become
entities of their own, so the data is a graph and not a table. The wiki gets one page
describing the data; the rows are reached through queries and views.

### Query

The operator asks a question. The answer comes from the wiki, with citations: the catalog
and search find candidate pages, the pages are read, the graph is queried where the
question is about structure. This can be the agent in a session, the viewer's Ask box, the
`ask` command, or another agent through MCP. A good answer is filed back into the wiki as a
page, so questions compound like sources do.

### Annotate

Reading in the viewer, the operator selects text and attaches a note or a highlight. Notes
are source data: the LLM treats a new one as a prompt, works any connection it draws into
the relevant pages, and cites it. Highlights can also be filed in bulk from text exported
from elsewhere.

### Lint

A health check, run after every change and periodically on its own: broken links, orphan
pages, missing citations, unanchored annotations, and the graph's report (untyped or stale
pages, cycles, uncited facts, missing embeddings). Beyond the mechanical checks the LLM
looks for contradictions, stale claims, and concepts that deserve a page; similarity
between pages suggests links and pages that are missing.

### Explore and mold

The graph can be queried directly in Datalog, from the command line or the viewer's
explorer. When a question recurs, or a kind of thing deserves its own presentation, a view
is made for it: a document in `ui/` that the inspector and other UIs then use wherever that
kind of thing appears. Views are designed in the browser, by direct editing or by asking a
model for one.

### Share

A page, or the part of the wiki within a few links of it, can be given a share link: a
read-only address that serves only those pages. An optional edge mirror keeps shared pages
readable while the machine that hosts the wiki is off.

### Evolve the tool

The wiki documents its own tooling, so a change to the tool is an ingest of itself: the
code, the wiki pages that describe it and the schema change together, with the same
bookkeeping as any other source.

### Sync

Where an agent runs unattended on its own branch, the operator's changes are merged in on a
schedule. The LLM resolves conflicts everywhere except `raw/`, where the operator's version
always wins; generated artifacts are rebuilt, not hand-merged.

## Principles

- **The operator's material is never altered**: raw sources, the meaning of annotations,
  recorded facts.
- **Sources are cited, not trusted to memory**: every claim on a page can be followed to
  where it came from.
- **Deterministic where possible, judgment where needed**: what a program can derive is
  rebuilt by the program; only what needs reading is written by the LLM, and it is marked
  as such.
- **Data over code**: namespaces, graph vocabulary, types, record mappings, prompts and UIs
  are files to edit, not programs to change.
- **Nothing outside is fetched unasked**: the LLM consults outside wikis and the web only
  when the operator says so.
- **It is a git repository**: history, branching and backup come free, and every change is
  one reviewable commit.
