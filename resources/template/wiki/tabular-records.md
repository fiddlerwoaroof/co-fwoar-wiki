# Tabular records

Most of the [[graph-store]] is about pages. A **record** is a thing with no page: a row of
a CSV under raw/ made a graph entity — a wine, a bottle drunk, a purchase. Records are how
tabular data gets into the graph, so that queries and [[moldable-ui|moldable UIs]] can use
it like anything else (the author's instruction). The first use is the wine-cellar.

## A mapping is data

`graph/records/<name>.json` says how rows become entities; `wiki.graph.records` reads every
mapping and the pipeline asserts the result as its "records"
transaction. No judgment is involved, so this is pipeline-layer data, not the LLM's: there
is no `graph/llm/` transaction for records, and a changed export is picked up by the next
`build-index`: laid over while it is not committed, applied to the store once it is. A new kind of tabular data is a new mapping file, with the attributes it uses added
to `graph/schema.json` and its types to `graph/types.json` — no code.

```json
{"tables": [
  {"file": "raw/wine-catalog/cellar.csv",
   "encoding": "windows-1252",
   "blank": ["", "Unknown"],
   "replace": {"Vintage": {"1001": "NV"}},
   "entities": [
     {"ns": "wine", "id": "{iWine}", "title": "{Vintage} {Wine}",
      "attrs": {":wine/producer": "Producer",
                ":wine/vintage": {"column": "Vintage", "as": "long"},
                ":wine/quantity": {"column": "Quantity", "as": "long"}}}]}]}
```

- **`file`**, **`encoding`** — a CSV under raw/ (read, never written: raw/ is the
  operator's), in the encoding the exporter wrote. The parser is RFC 4180: quoted fields,
  doubled quotes, line breaks inside quotes. A file named `.json` (or `.jsonl`, `.ndjson`)
  is read as JSON instead: an array of objects, or JSON Lines — an object a line — whichever
  the text holds, each object a row and its fields the columns.
- **`blank`** — the values that mean nothing (`""`, `Unknown`, `none`); such a cell is as
  if absent. **`replace`** — per column, values rewritten before anything else (an
  exporter's sentinel: CellarTracker's vintage `1001` for a non-vintage wine).
- **`entities`** — what each row makes; a row may make several (a purchase *and* the wine
  bought). `ns` and `id` (a template over the row's columns) give the ref, `wine:5410065`;
  `title` is a template too (left out when a column it names is blank).
- **`slug`** — a thing a row only *names* (a producer, a region) has no id of its own, so
  its name is one: `"slug": true` on an entity slugs its `id` (`Côtes du Rhône` →
  `cotes-du-rhone`), and on a `ref` what follows the namespace, so `"producer:{Producer}"`
  is the same `producer:stag-s-leap-wine-cellars` from every row that names it. Prefix a
  name that is only unique within something with that something (`"{Country} {Region}"`).
  This is how tabular data becomes a graph rather than a table: what would be a repeated
  text value is one entity that many records point at (the author's instruction).
- **`attrs`** — attribute → a column's name; or `{"column", "as"}` to read it as `long`,
  `double`, `bool` or `date` (with a `format`, e.g. `M/d/yyyy`; stored as ISO); or
  `{"ref": "wine:{iWine}"}`, a reference to another record; or `{"template": "…"}`. A value
  that cannot be read as what `as` says is left out, not guessed.

- **`each`** — a cell may hold several values (a comma-separated column with `"sep"`, a
  JSON list). `"each": "Column"` on an attribute's spec makes one value of each, so the
  attribute has many (declare it `:db.cardinality/many`); on an entity it makes one entity
  of each. Where a JSON list holds objects, each one's fields are columns named
  `Column.field` while it is read: `{"each": "dependencies", "ref":
  "issue:{dependencies.depends_on_id}"}`.
- **`where`** — `{"Column": "value"}`, or a list of values; every column named must match.
  On an entity, it is made only of the rows that match: a file that holds several kinds of
  thing (an issue or a memory a line, told apart by `_type`) is one table with an entity
  for each kind. On a spec with `each`, only the elements that match give a value, so one
  list of typed dependencies becomes several relations (`:issue/parent` from those of type
  `parent-child`, `:issue/blocked-by` from `blocks`). The second mapping,
  `graph/records/improvise-issues.json`, uses all three (improvise-bead-export).

Tables are read in order, and an entity met again is added to: a later table's value for an
attribute replaces an earlier one's, so the most authoritative table goes last (for the
cellar, what is on hand now). Every record says which files its rows are in
(`:record/from`, a reference to the `raw:` nodes), which is its citation.

## What a record is in the graph

- Its `:node/ref` is `<ns>:<id>` and its `:node/ns` is the mapping's `ns`. The LLM layer
  types nothing here, so by the rule for untyped nodes the namespace **is its type**
  ([[graph-store]], "Types are in the graph"): a `wine` is a `record`, which is an
  `entity`; a `drink` and a `purchase` are also `event`s. Computed types work as for
  anything else — a `cellared` wine is one with bottles on hand.
- It has **no page**, and no place in the search index or the embeddings. Its kind is a
  type, and every type has a namespace of its own whose refs are graph entities
  ([[viewer]], "Namespace registry"; the author's instruction): `/wine:5410065` is its address,
  drawn by the first of the views its type has. What there is to open is its views. So the global command table says that a click on a `record` **inspects** it
  (`/ui/inspect?path=…`, where the views that present its type are its tabs), where a click
  on any other entity opens its page; a document may say otherwise, as the cellar does.
- A share link's cut-down graph holds only the pages the share covers. A record is not a
  page, so records are never in a share.
- Records refer to each other in any order (a wine to a country made by a later row), so
  the pipeline asserts every record first and their references after.
- A mapping that cannot be run is reported on stderr and contributes nothing; it does not
  fail the build. A reference to something that is no node is left out.

## The mapping engine is the UI framework's

Reading a table and making entities of its rows by a mapping are
`co.fwoar.moldable.import`, in the moldable UI framework's library ([[moldable-ui]];
the author's instruction). `wiki.graph.records` supplies what a record is written as in this graph (a node
named by its ref, of the namespace that is its type, saying which raw files it came from) and
where the files are. A table may now be a `.json` file — an array of objects — as well as a
CSV.

## Sources

- raw:wine-catalog/cellar.csv (the first table mapped)
- raw:improvise/bead-export.json (the second file mapped)
- [[facts#f9185601]] (this documentation came with the tool)
