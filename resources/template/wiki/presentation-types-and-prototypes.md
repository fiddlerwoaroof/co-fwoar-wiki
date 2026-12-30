# Presentation types and prototypes

How the graph store says what kind of thing an object is, in layers, and how the frame
harness's prototypes sit on top as one more layer rather than a parallel system. The
operator's framing: **a prototype is a refinement of the existing presentation types**
(the author's instruction). A stereotype is a type, its sub-stereotypes are its subtypes, and a
world's frame is an object of its stereotype's type. Everything that is found by type
works on frames unchanged: the inspector's views, the menus' commands, a slot's type.

Two kinds of inheritance are kept apart:
- **The type lattice** decides what applies to an object: which views present it and which
  commands are offered for it.
- **The frame rules** decide what a frame's slot holds: its own filler, else its
  prototype's.

The first is the presentation types' lattice; the second is Datalog rules over the frames
(frame-store-harness-for-llm-agents).

## Entities are the objects

Conceptually the datom's **entity** is what holds an object of the prototype system together
(the author's instruction, the author's instruction), as in Self or KR: the entity id is the object's identity, its datoms
are its slots, `:frame/prototype` is its parent pointer, and the frame rules are delegation
— a slot the object does not hold is asked of its prototype, and so on up the chain. A
stereotype is an entity others delegate to, not a different kind of thing.

One departure from Self is deliberate. A frame's slot is an entity of its own (`:slot/of`),
not an attribute of the frame, because what fills it says how it is known — a status and
a basis — and a datom cannot carry anything about itself. The specification makes a
difference pointer an entity for the same reason (frame-store-harness-spec, section
4.5). Validators follow from the same reading: one attached to a prototype is inherited by
delegation, and a sub-stereotype adds or overrides one as it overrides a default (ticket:2384c6ca).

## The layers, from the bottom

Each layer is in the graph ([[graph-store]]), and each is computed from the one below. None
is a list kept by hand beside the data.

1. **Declared types.** `graph/types.json` declares each type with its supertypes (`isa`).
   The pipeline asserts each as an entity (`:type/name`, `:type/isa`, `:type/doc`), and the
   library makes the lattice of them (`co.fwoar.moldable.graph/type-lattice`).
2. **Computed types.** A declared type may carry a query (`when`) that finds its members.
   `frame` is one, `[?f :frame/kind _]`, and so are `slot` (`:slot/of`) and `task`.
3. **An object's own type.** Each object has one primary type (`wiki.graph.core/primary-type`):
   - its `:entity/type` where the LLM layer gives one;
   - else `page` for a wiki page;
   - else, for a record that names no file, the kind of its own attributes;
   - else its namespace.

   The derivation then writes `:entity/isa`: the primary type, the computed types that find
   the object, and all their supertypes. A query asks for a kind with one clause,
   `[?e :entity/isa "frame"]`.
4. **Types the application's objects declare.** The host the library is adapted to may name
   types of its own objects (`:object-types` in `co.fwoar.moldable.graph/adapt!`). They are
   **facts given at the time of reading, never stored** (the author's instruction): whenever a
   lattice is made from a database, the host's declared types are laid over the
   vocabulary's, and so the derivation of `:entity/isa` sees them, as every view and
   command does. The wiki declares one for each stereotype (below). The library knows
   nothing of frames: it only knows that an application may declare types.
5. **What is found by type.** A view `:presents` a type and is offered for every object
   that `isa` it. A command's argument has a type, and the command applies to an object of
   that type. A slot of a UI says its type. All of these read `:entity/isa` through the
   lattice ([[moldable-ui]]).

## Records are not pages

A ref with a namespace prefix the wiki doesn't know, `frame:` or `task:`, used to fall back
to the wiki's own namespace. A frame was then a `page` and a `document`, offered "open the
page" and drawn with the page's views (the author's instruction). Now
(`wiki.graph.core/ns-of-ref`):

- **A ref `kind:…` of no known namespace is in a namespace of that kind.** A frame is in
  `frame`, a task in `task`. A wiki page's ref is a bare name, so it is never one of these.
- **A record that names no file is the kind its own attributes are of**, as for tabular
  records, whose namespace is their type ([[tabular-records]]). Its ref names no file, so
  it has `:node/exists false`. A slot's ref is `frame:<frame>/<name>`, in its frame's
  namespace, but it carries `:slot/*` attributes, so it is a `slot`, not a `frame`
  (the author's instruction). The node's own `:node/*` and `:entity/*` attributes are no record's
  kind.
- **What only an object with an address can do is said by a type.** "Open the page" and
  "Open in a new window" are the library's, for any entity. The wiki narrows their argument
  to the computed type `addressed` (`graph/types.json`): any node of a namespace but a frame,
  its slots and its task, which have no address. A link to a page not yet written is
  `addressed`, since its address says the page is not there. A translator to a command
  applies only to a presentation of the type the command's argument wants, so a frame's
  link doesn't offer them (the author's instruction).

  This is a type, not a `:when`. A presentation carries its types wherever it is drawn
  (`data-pisa`), so a page or a share knows what a link offers without asking. A `:when`
  about an object is answered by the server for each object, and a page asks for no
  answers about the links in it, nor can a share.

## Stereotypes as presentation types

Each stereotype `frame:<id>` is a type of the same name, under its prototype's type, and a
stereotype with no prototype is under `frame` (`wiki.graph.core/stereotype-types`):

| Type | isa |
|---|---|
| `frame:ingest-source` | `frame` |
| `frame:ingest-document` | `frame:ingest-source` |
| `frame:ingest-summa` | `frame:ingest-document` |
| `frame:ingest-recipe` | `frame:ingest-source` |

A world's frame, an instance, has its stereotype as its primary type. The world that
ingested ST I q. 76 is a `frame:ingest-summa`, so it is also a `frame:ingest-document`, a
`frame:ingest-source`, a `frame`, a `record` and an `entity`. The inspector names it by that
type. A stereotype itself is a `frame`: it is the prototype, and its instances refine it.

What follows:

- **The general views of a frame are offered for every world** (`frame-card`, `frame-brief`,
  `frame-world`), because each world `isa` `frame`.
- **A view for one stereotype's worlds is one new file.** It `:presents :frame:ingest-summa`,
  and nothing else changes: the lattice offers it only for those worlds, beside the
  general views.
- **A command for one stereotype's worlds is the same.** It names the type in its
  argument (`[:object :frame:ingest-summa]`), and the menus offer it only where it fits.

The declared types come from the frames as the reading has them, the stage included. A
stereotype staged with `frame import` is a type of that reading at once. A stereotype given
a new prototype is under the new one at the next reading, with nothing to retract, because
nothing was stored. A name `types.json` already declares is left as the vocabulary says.

## Types of values: one declaration, a schema, a check and a drawing

A slot used to say what it holds as a line of prose (its `shape`), and what a world gave was
JSON text, drawn as JSON text. A slot can now say its **presentation type**
(the author's instruction, the author's instruction; `ticket:247384d5`): `:slot/type`, a type expression —
a type's name (`existing-check`), or a list of its values (`[planned-page]`).

A type of a value (under `value` in `graph/types.json`) may say what it holds:

- `base`, a JSON primitive, inherited (`page-link` is a `reference`, so it is a string);
- `choices`, the few values it may be, each with the words it is shown by;
- `fields`, an object's fields in order, each with the type expression of what it holds;
- `validators`, run on every value of the type, wherever it is found inside a fill.

The pipeline asserts these as entities (`type:existing-check/verdict`, `type:novelty=new`,
`type:page-link!there-or-planned`), so what a type holds is a query, and the inspector opens
each. From that one declaration `co.fwoar.moldable.value-types` makes four things:

- **The JSON Schema.** A world of a stereotype with typed slots is given a tool for each,
  `fill_<slot>`, whose value is the schema of the slot's type, so the model generates the
  value by it and not as text holding JSON. A stereotype without typed slots has the tools
  it always had. Over MCP the slot's description carries the `schema`.
- **The check.** The built-in validator `of-type` refuses a fill of another structure, naming
  the path (`[2].role is one of source, concept, entity`), and each type's own validators
  are run on the values of that type.
- **The drawing.** `slot-fill`, the view *What it holds* of a slot, draws the fields by name,
  a choice in words and a ref as a link. It reads old worlds too, since what is stored has
  not changed. A slot that says no type is drawn by its value's own structure.
- **The schema as a view of the type** (the author's instruction): a type is an object, `type-def`,
  with the views *Type* (`type-card`: its fields, choices, checks and the slots that hold it)
  and *JSON Schema* (`type-schema`). Neither is stored.

**A link to a page there is not is refused as it is given** (the author's instruction). A
`page-link` names a page there is, one the same frame plans or writes, or what the task is
about (a source extracted for the run is not in the graph until it is rebuilt); an `existing-page`
one there is now; and in `page-markdown` every wiki link is held to the same. (JSON Schema
cannot say "a page there is", so this is the type's validator, run at the fill, and not a
part of the schema.) Links into other namespaces are still `check-links`' to find.

The parts of a page written from its outline are typed the same way (the author's instruction;
frame-store-harness-for-llm-agents, "Writing a page"): an `outline-topic`, a `section-text`
(a `page-markdown` that has no heading, cites something, and quotes only what stands at the
place cited) and a `page-opening`. A slot a list made has its template's type.

A sub-stereotype inherits a slot's type until it gives the slot a type or a shape of its own.
A view for one type of value presents `slot`, its `:when` asking `(slot-type ?f ?n "…")`.

## The frame rules, as a rule set

What a frame inherits slot by slot (KR's is-a) is the frame rules (`wiki.frame-rules`):
`frame-chain`, `frame-attr`, `slot-attr`, `slot-value`, `slot-type`, `frame-slot`,
`open-slot`, `slot-order`, `slot-template` (a slot that stands for those a list makes) and
`frame-part` (a frame that fills a slot of another). They are one text, read on every side that draws.

- **The harness gives them to a world's `graph_query`.**
- **The wiki registers them as the rule set `:frame`** (`co.fwoar.moldable.graph/rules!`).
- **A view's source asks for them by name**, `[:rules :frame]` among its inputs, for a query
  whose `:in` takes `%`. A view asks the same rules as the harness, never a copy of them.
  The library knows only that rule sets are registered by name; `check` refuses a source
  that names one not registered.

So a frame's view shows each slot's value with the frame it comes from: a world's own
fill, or its stereotype's default. It never works the inheritance out itself.

## Examples

A view's example must have something to show in a knowledge base with no frames of its
own. Like the example pages, the example ticket and the invented fact, the views' examples
are invented frames (`graph/llm/0446-example-frames.json`):
- `frame:example-ingest`, a stereotype whose gate is of no kind the harness knows, so it
  never applies;
- `frame:example-ingest-work`, a sub-stereotype of it;
- a world's frame of the sub-stereotype, for an invented task about `example-work`.

`wiki init` takes that transaction into the template, because a shipped view names it
([[command-reference]]).

## Sources

- [[facts#f9185601]] (this documentation came with the tool)
