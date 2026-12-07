# Graph Views

Catalog views generated from the [[graph-store]]: every table, timeline and tree on this
page is a live `datalog` block (a fence tagged `datalog`, `datalog tree` &c., or just
`table`, `graph`, `tree` or `timeline`), re-run against the current graph each time the page opens,
so it stays current as pages are ingested and the LLM layer grows (the author's instruction).
The hand-curated [[index]] remains the catalog of record; these views cut across it by
entity type, date, authorship and hierarchy. Open any block in the `/graph` explorer to
change it.

## People

Thinkers and figures with known life dates (a living person's bar runs to the present):

```datalog timeline
[:find ?p ?born ?died
 :where
 [?p :entity/type "person"]
 [?p :person/born ?born]
 [(get-else $ ?p :person/died 2026) ?died]]
```

## Works by year

```datalog timeline
[:find ?w ?year
 :where [?w :work/year ?year]]
```

## Works by author

```datalog
[:find ?author (count ?w)
 :where [?w :work/author ?author]]
```

## Concept hierarchy

Narrower concepts nested under broader ones (`:rel/broader`):

```datalog tree
[:find ?narrow ?broad
 :where [?narrow :rel/broader ?broad]]
```

## Part and whole

Questions within treatises, chapters within commentaries (`:rel/part-of`):

```datalog tree
[:find ?part ?whole
 :where [?part :rel/part-of ?whole]]
```

## The catalog by entity type

```datalog
[:find ?type (count ?p)
 :where [?p :entity/type ?type] [?p :node/ns "wiki"]]
```

## Annotations as arguments

The operator's margin notes that argue with or answer a page (critiques, responses,
connections), read into the graph from the notes themselves:

```datalog graph
[:find ?note ?rel ?page
 :where
 [?note :ann/kind "annotation"]
 [?note ?rel ?page]
 [(contains? #{:rel/critiques :rel/responds-to :rel/about} ?rel)]]
```

## Disagreements

Where one subject critiques or opposes another, as the pages present it:

```datalog
[:find ?a ?rel ?b
 :where
 [?a ?rel ?b]
 [(contains? #{:rel/critiques :rel/opposes} ?rel)]
 [?b :node/ref _]]
```

## See also

- [[graph-store]] — the data model, the checks, and the tools behind these views
- [[viewer]] — the `/graph` explorer and its health panel

## Sources

- [[facts#48938e2c]] (this documentation came with the tool)
