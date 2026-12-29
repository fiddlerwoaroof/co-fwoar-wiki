# Moldable UI

A way to make new screens over the wiki's data without writing viewer code: a **UI is one
EDN document** — named Datalog queries over the [[graph-store]] (its data sources) and a
tree of components laid over them — and the server draws it (the author's instruction). It
generalises the `datalog` blocks of [[graph-views]], which are one query in one
fixed view, to many queries arranged freely. On top is a visual designer: set up
the queries, place components by drag and drop, and reshape the UI with prompts to a
model. The foundation is what makes those three interchangeable: every
one of them is an edit to the same document.

## The document

`<name>.edn`, shown at `/ui/<name>` (`/ui` lists the documents and the components: itself a
document, `uis` — "The list of UIs is a document", below):

```clojure
{:ui/title   "Works by author"
 :ui/sources {:authors {:query [:find ?a (count ?w) :where [?w :work/author ?a]]}
              :by-type {:query  [:find ?p :in $ ?type :where [?p :entity/type ?type]]
                        :inputs ["person"]}}
 :ui/layout  [:stack
              [:heading "Who wrote what"]
              [:row {:ratio [1 2]}
               [:table {:source :authors :title "Authors"}]
               [:list  {:source :by-type}]]]}
```

- `:ui/sources` — name → `{:query … :inputs [...]}`. The query is data, not text; `:inputs`
  are the values for its `:in` clause. An input `[:rules name]` is a **named rule set**,
  for a query whose `:in` takes `%`: rules an application registers once
  (`co.fwoar.moldable.graph/rules!`; the wiki's frame rules are `:frame`), so a view asks
  the same rules as everything else that reads that part of the graph, never a copy of them.
  `check` refuses a source that names a rule set nobody registered
  ([[presentation-types-and-prototypes]]).
- `:ui/layout` — one node, `[tag props? child ...]`, hiccup-style.
- `:ui/components` — composite components of the document's own (below).
- `:ui/state` — the frame's slots and their initial values. A source reads one with
  `[:state :slot]` among its `:inputs`; a source whose slot is empty waits ("choose a …")
  instead of running.
- `:ui/slots` — what a slot holds, where the document says: `{:ticket {:type :ticket}}`,
  a **presentation type** (in a vector, `{:path {:type [:entity]}}`, a sequence of that
  type: "A slot that holds a sequence", below) — a type of the graph or one of the document's `:ui/types`
  (`:doc` may say what it is for). It is optional, and a slot it does not name holds
  anything. What is offered for a slot is then what fits it: in the designer, the `view`
  menu of an `:object-view` whose object is `[:state slot]` lists the views that present
  the slot's type, a supertype of it, or a subtype (the object there may be one) — the
  views of a ticket and of any entity, not those of a wine. `ui --check` reports a slot
  type nothing declares, a declaration for a slot `:ui/state` lacks, and an
  `:object-view` naming a view that presents an unrelated type. A view's document
  (`view:<tag>`) need not say: its `:object` slot holds what the view `:presents`. The
  designer's State pane has a menu of the types beside each slot (the edit command
  `set-slot-type`: a name and a type, or no type for "holds anything")
  (the author's instruction).
- `:ui/commands`, `:ui/translators`, `:ui/types` — the document's command table (see
  Interaction).
- `:ui/internal` — `true` on an internal template or frame document (such as `page`,
  `source`, `document`, `preview`, or `shell`) that serves a route or sheet rather than a
  standalone destination: omitted from `Go To` in native apps while kept grouped under
  **Templates & views** in `/ui` so every UI remains browseable and designable
  (the author's instruction).
- `:ui/as-of` — the slot of `:ui/state` that holds a moment (a commit or a date). While it
  holds one, the document is drawn over the graph as it was then: the application gives
  `:as-of` to the drawing ((fn [moment]) → the snapshot then, cut down to the reader as now,
  which says its moment, `:as-of`; the wiki's server from a store with history —
  [[graph-store]], "Time travel"). Where it gives none, or cannot go back that far, the
  document draws as that problem, never over the present: the refusal is the renderer's
  (`as-of-problems`), so every side — the browser, the native core — draws it alike. The address carries the slot as any other: `/ui/inspect?as-of==2026-12-08`.

A document is **data only**. Nothing in it is evaluated: tagged literals other than EDN's
own are refused, and its queries run under the same limits as any other query (the
allowlist of functions a query may call, and `wiki/search` within what the caller may
read; see [[clojure-backend]]). So a document can be written by a model, or shared,
without being able to do more than query.

A document with problems — an unknown component or prop, a missing source, a required
prop left out — draws as the list of them, each with the path to the node, rather than
as a partial UI. A query that fails shows its error where its view would be.

### Where documents are kept: the program's, overlaid by the knowledge base's

The program comes with its documents and views: `libs/wiki/resources/wiki/ui/<name>.edn`
and `components/<tag>.edn`, listed by `manifest.json` there (so they are read from a jar
as from a checkout; a test keeps the list equal to the directory). They stand over the
framework's own (below), and a knowledge base's `ui/` stands over them: a file there by
the same name takes the place of one of them, and removing it gives the program's back
(the author's instruction: "the `ui/` directory in the knowledge base should overlay the default
UIs, rather than being seeded from them"). So `ui/` holds only what a knowledge base made
or changed — here the cellar and its wine views — and `wiki init` writes no UI at all.

Every one of them can be changed in the designer, the program's included
(the author's instruction): saving an edited document or view writes it to `ui/`, which is the
overlay. A built-in one is listed as such (`"builtin"` in `GET /api/ui`,
`:moldable/builtin` in the graph) until the knowledge base has its own; nothing else
treats it differently. A change meant for every knowledge base — a view the tool ships, a
fix to the page — is made in `libs/wiki/resources/wiki/ui/` instead. The store is the
framework's (`co.fwoar.moldable.store`, `:builtin` and `:builtin-components`); the wiki
gives it the two layers in `wiki.ui-store` (`builtin-documents`, `builtin-components`).

## Components are added, not built in

As Delphi has installed components and frames (the author's instruction), there are two ways to
add a component, and neither changes the framework:

**Code components** register themselves: `(wiki.ui/register! :tag {:kind :doc :props
[:needs] :render})`. `:kind` is `:container` (takes child nodes), `:text` (takes strings), `:view`
(draws a data source named by its `:source` prop) or `:control` (a gadget: no children);
`:props` are its *published* props,
each `{:type :doc [:required true]}` with a type of `:string`, `:number`, `:numbers`,
`:source`, `:slot`, `:command`, `:object`, `:type`, `:types` or `:value` (a `:string` may
also be `[:state slot]`, the text a slot holds, a value's mark dropped — as an `:object` may
name the object a slot holds; the author's instruction); `:render` is `(fn [ctx props children])` → HTML. The first
components are registered through the same call, so a new one is a new namespace:

| tag | kind | what it is |
|---|---|---|
| `:stack` | container | children one under another |
| `:row` | container | children side by side (`:ratio [1 2]`); they wrap, then stack, as their box narrows |
| `:measure` | container | its children no wider than `:width`, a length (`"56rem"`; units `rem em ch px %`, the prop type `:length`), and narrower where its box is; what is in it fills it. How wide a text runs is the document's to say and nothing else's — the frame and the components set no measure of their own (the author's instruction, the author's instruction, the author's instruction). The width is drawn as a class (`ui-measure-56rem`) whose rule is in a stylesheet made from the documents (`co.fwoar.moldable.ui/stylesheet`; served as `/measures.css`), never as a style on an element or by a script (the author's instruction); a native port caps the pane's width, a rem or an em being the body text's size |
| `:section` | container | a titled group |
| `:heading`, `:text`, `:label` | text | a heading; a paragraph per string; a short text set small beside what it names. Each takes its text written, or from a `:source` too: the first column's values follow what is written — an entity the query binds as its title, any other value (a ref asked for) as itself (the author's instruction, the author's instruction, the author's instruction) |
| `:table`, `:graph`, `:timeline`, `:tree` | view | the four views of [[graph-views]]; a tree's nodes by a view of each (`:view`) |
| `:list` | view | one item per row: the first column, the rest as a note; `:presents` types its plain values; `:view` shows each item by a view of its type |
| `:stat` | view | one big value: the first column of the first row |
| `:value` | control | what a slot holds, as a presentation, with a ✕ to clear it |
| `:input` | control | a text field: what is typed goes into a slot as a plain value (a word, or a whole query for a source whose `:query` is `[:state :slot]`; `:code true` marks code, queries, refs or Markdown source) |
| `:button` | control | runs a command; an argument it lacks is asked for by pointing — or, in a view that `:accepts` the command, read where the view holds it |
| `:reply` | control | a box to answer in: what is typed is recorded as a fact about an object (of a review item, its answer) when its button is pressed |
| `:files` | control | files to give a command: a drop target and the platform's chooser; the files stay with whoever draws it, held under its name, and it provides their names, one a line (`co.fwoar.moldable.files`) |
| `:acceptor` | container | a value of a kind asked for, through the view that edits that kind — only a kind some view edits (below, "A value asked for: `:acceptor`") |
| `:choose` | view | a menu of what is in a source's first column (entities, or plain values); choosing one sets a slot |
| `:inspector` | control | the object a slot holds (or the plain value, by the slot's type), through every view that presents its type: a tab each. Only the view shown is worked out; another is drawn when its tab is chosen, from its data (`ticket:c9519085`, below), in the browser and in a native port (`ticket:aec13c06`) |
| `:columns` | control | a drill-down: the path of objects a slot holds, an inspector pane each |

**Components are built on capabilities** (the author's instruction). A component can use what
it is handed, and it is handed nothing ambient: there is no graph, no document, no
state and no other component's data in what its render function receives.

- A prop of type `:source` arrives as a **source handle**: the one way to read that one
  source (`wiki.ui/render-view`, `cells`, `entities`, or `view-figure` to frame a view),
  with its name and query for showing — never the graph the query runs over.
- A prop of type `:slot` arrives as a **slot handle**: that slot's name, its value, and
  the value drawn as a presentation.
- Its context is `:tag` and `:draw` (to draw the children it was given).
- Anything more is a **declared need**: a component registers `:needs #{…}` and is
  granted exactly that. There is one so far, `:inspect` — given a ref, the object's
  type, the object drawn, and its views, each as a function that draws it — which the
  `:inspector` and `:columns` components declare. A component that asks for a need
  there is not cannot register.

So a component cannot start a query, read a source it was not given, or see a slot it
was not pointed at: what it can reach is what the document passes it, and a document
says in data which sources exist. (A document's and a composite's `:sources` are
declarations of handles, visible and checked; they are not code asking for data. The
browser side holds no query of its own either: the server draws.) A test hands a
component everything a node can be given and checks that nothing it holds reaches the
graph, another source or another slot.

**Components adapt to their context** (the author's instruction). The same component is drawn
in a full-width page, in one column of a row, in an inspector's pane, on the designer's
canvas, so nothing asks how wide the window is: every box a component can sit in (the
root, a row's cell, a section, a pane, a tab's panel, the canvas) is a CSS query
container, and a component sizes itself with `@container` and `cqi` units, never
`@media`. **A row is a plain row** (the author's instruction, the author's instruction): its children stand
side by side, each as wide as what it holds, and no room is kept for any of them — nothing
wraps, and a child is squeezed before it is pushed out. (A cell once asked for 13rem
whatever it held, a figure, a timeline and a value each something else, by rules about
what a cell *contained*: three buttons in a narrow column wrapped onto lines of their
own.) What a row does beyond that it is told, by properties that say what a stack of
views can do in every toolkit and name nothing of a stylesheet's
(`co.fwoar.moldable.ui/row-layout`, the one reading every port has):

| Property | Says | Browser | SwiftUI (`RatioRow`), a stack view |
|---|---|---|---|
| `:ratio [1 2]` | the children share the width in these proportions | `flex-grow`, basis nothing | weighted widths; a stack view's proportional fill |
| `:distribute` | where children that do not share the width stand: `"start"`, `"center"`, `"end"`, `"between"` | `justify-content` | where the first begins and the room between; gravity, equal spacing |
| `:align` | children of unequal height: `"top"`, `"center"`, `"bottom"`, `"stretch"` | `align-items` | the stack's alignment |
| `:gap "0.5rem"` | the room between two children | `gap` | spacing, in points |
| `:min "13rem"` | the least width a child may have: children a line has no room for at that width **wrap onto the next line**, cell by cell, and those on a line share it (equally where no `:ratio`) | `flex-wrap`, the basis that width | `RatioRow` breaks into lines; a stack view for each line |

Lengths reach a port taken apart (`{"length" "amount" "unit"}`), as `:measure`'s does. A
cell that shares the width is a query container (its width does not depend on what is in
it); one at its own width cannot be, and what is in it adapts to the box the row is in.
**A layout says what its parts are for, and each port lays them out** (ticket:3ec6ecec,
the author's instruction). A row says how its children stand; most rows said something else —
these are actions, these are figures about the object, this is a collection and that is
what is chosen from it — and said it as lengths and ratios, so every document carried its
own appearance and no port could do better than copy the browser. The semantic
combinators (`co.fwoar.moldable.layout`) say it instead, and take no length:

| Combinator | Says | Browser | SwiftUI |
|---|---|---|---|
| `:actions` | what can be done here; the one the group is for says `:primary` on its button | buttons as wide as their labels, wrapping; the principal one filled | bordered buttons, the principal one `.borderedProminent` (an object's `:moves` too); on the Mac a row that wraps, on iOS a row that keeps what fits and puts the rest of its buttons in a More menu, the principal one always shown ([[moldable-native]]) |
| `:summary` | figures about one object (stats, values) | a grid of figures, as many to a line as fit, without a view's heading or query line | an adaptive grid of figures, a stat without its panel |
| `:together` | related parts read together | side by side where there is room, wrapping; a table, a tree or an inspector given twice a list's or a figure's room | `RatioRow`, its weights from what each part is |
| `:list-detail` | a collection, then what is chosen from it | the collection beside, and narrower than, what is chosen; one above the other where narrow | columns where there is room — on the Mac split by a divider the reader drags, one under another where too narrow for each its least; on an iPad side by side — and on an iPhone the collection alone, what is chosen pushed as the next screen and put away on Back ([[moldable-native]]) |
| `:form` | values asked for together, and what is done with them | one under another, at a form's width | a grouped section at a form's width, a row for each value, its actions at the foot ([[moldable-native]]) |

How wide a part is is decided by the port from what the part is, never by the document. A
row stays for what none of them says (a toolbar of fields, a row that fills the window,
`:grow`), and a new arrangement a document needs is a new combinator. The shipped
documents were rewritten so: rows of figures became summaries, rows of buttons actions,
views side by side `:together`, and a collection beside an inspector `:list-detail`.
The same pass made the look quieter: a view with nothing to show says so in a line, not an
empty box; a button standing alone is as wide as its label; and a column whose variable
is a letter or two (`?t`, `?w`) is headed by what the query says it is — the subject of
`[?t :ticket/status _]` a "ticket", the value of `[_ :recipe/ingredient ?i]` an "ingredient"
(`co.fwoar.moldable.views/column-headings`, from `graph/find-columns`'s `:said`), the same
for the browser and the ports, since the query alone decides; and an inspector's heading
says an object's type once (`type-said?`: not again after a ref in the type's namespace).

**A column may be one key of a JSON value** (the author's instruction). Some of what a graph
holds is JSON text: a world's fill, an item of a list a world proposed. A `:find` element
`(field ?v "verdict")` is the `verdict` of the JSON object `?v` holds — text, a number or a
boolean as itself, an object or a list as its JSON text, nothing where `?v` is no such
object. The column is headed by its key. So a table, a list or a list-detail lays such
values out as the rows they are, and needs no component of its own. Datalog is not given a
function for this: the browser's datascript calls only the functions it knows. Instead
`co.fwoar.moldable.graph/execute` runs the query with `?v` in that place and reads the key
of each row afterwards (`field-of`, portable). So every side reads the same columns, and a
query written as a map may use it too.

**Functionality is composed of reusable primitives, each with a semantic meaning**
(the author's instruction). A new primitive says what something *is* — actions, figures, a choice —
and is made of the primitives there are wherever it can be; how it is drawn is each
port's. A choice of a few values, say, is `:choose` over a source of them, which a port
may draw as a segmented control where there are few — not a row of buttons, each setting
the same slot to another value, which says how it looks and not what it is. The search
page's three mode buttons (hybrid, semantic, lexical) are the exception, by the operator's
decision: they stay three buttons in an `:actions` and do not become a `:choose`
(the author's instruction). **A tab chosen in an inspector stays under the pointer**: a view shorter than the one it
replaces shortens the page, and the browser then moved everything — the tabs with it —
down the screen; the inspector now keeps, until its next tab is shown, the height that
leaves what scrolls where it stood (`client/show-tab!`: held at its old height while the
views change places — one still to come is a line high — and then let go of as much as
every scroller around it can spare). The inspector's **✎ design this view**
sits on a line of its own: floated, it narrowed the whole view beside it and made rows
wrap early (the author's instruction). A row's `:align` says how cells of unequal height sit:
`"top"` (the default), `"center"`, `"bottom"`, or `"stretch"` — every cell as tall as the
tallest in its line, a view's body taking the spare room, so two tables side by side end
level and their captions line up (flexbox's own `align-items: stretch`). (The first rule went by count: three children stacked
below a fixed width, so three figures that had plenty of room sat one above the other
on the designer's canvas — the author's instruction.) A stat's
figure scales with its box; a long list takes two columns in a wide box; a table gives
up padding before it scrolls; a view's caption and its query wrap inside the box.

**Composite components** are data, made of other components — `{:doc :props :sources
:layout}` in `ui/components/<tag>.edn` (available to every document) or in a document's
`:ui/components`:

```clojure
;; ui/components/type-count.edn
{:doc     "a count of the wiki pages of one entity type"
 :props   {:type  {:type :string :required true}
           :label {:type :string}}
 :sources {:count {:query  [:find (count ?p) . :in $ ?type :where [?p :entity/type ?type]]
                   :inputs [[:prop :type]]}}
 :layout  [:stat {:source :count :label [:prop :label]}]}
```

Inside a composite, `[:prop :name]` stands for the value an instance gives that prop
(or the prop's `:default`), and a `[:children]` node for the instance's children. Its
sources are its own — each instance gets a copy — so an instance's props can feed their
inputs: `[:type-count {:type "person" :label "people"}]` runs its own count. Composites
are expanded away before anything is checked or drawn, so the renderer only ever sees
code components; one that contains itself is reported.

**A composite is handed a source by a prop that says it is one** (`{:type :source}`;
`ticket:406c9bba`, the author's instruction): `[:names {:rows :people}]` gives the view `names`
the source `:people` of whatever places it, and inside it `[:prop :rows]` stands where a
source's name would. What places it may be a document or another composite: a
composite's own source handed to a view inside it is that instance's copy
(`co.fwoar.moldable.ui/local-sources` reads a composite's props from its definition, as
it reads a code component's from the registry — before, it knew only code components, and
the name fell through to a source of the document that happened to have it). A source it
is handed is not called what one of its own is (`check-composite`). A view that `:edits`
a kind of value is handed one the same way, beside its `:value`.

### Views that present a type, and the inspector

A composite may say which presentation type it is a view of — `:presents :person`, with
a `:title` for its tab and an `:order` — and then takes the object as its one prop:

```clojure
;; ui/components/person-works.edn
{:doc      "a person's works: the dated ones on a time axis, and all of them"
 :presents :person
 :title    "Works"
 :order    10
 :props    {:object {:type :object :required true}}
 :sources  {:dated {:query  [:find ?w ?year :in $ ?a :where [?w :work/author ?a] [?w :work/year ?year]]
                    :inputs [[:prop :object]]}}
 :layout   [:timeline {:source :dated}]}
```

A prop of type `:object` holds a ref (or `[:state :slot]`), and in the composite's own
sources it is bound as the entity. A view may also say **when** it applies, as a
translator does — `:when`, a query with the object bound, true if it finds anything.

**A view is a presentation of its object** (the author's instruction, `ticket:69c71ea7`). Drawing
an object through a view that `:presents` its type presents the object, so the whole area
the view drew is a presentation of it: what an `:object-view`, an inspector or a list
`:view` shows as much as a view placed by its tag.

- The area (a *region*) says so in its markup, `data-presents` on each of its top elements
  (`[[object type also value?] …]`, a view that is all of another's drawing saying both,
  the innermost first), and in a pane as `"presents"`, the same presentations as data.
- **What is inside answers first.** The menu, describing, something dropped, and a command
  that wants such an object are asked of the presentation under the pointer, then of each
  region around it, and the first with an answer gives it.
- **A plain click on a region does nothing, and it is not dragged**: it is there to be read
  and its text selected. It is marked only while a command is asking for such an object;
  then a click on it answers. Over a field or a link the menu is the browser's own.
- **A page is one too** (the author's instruction): a document that draws an object's text itself,
  with no view between, says whose it is on the `:measure` around it (`:object`), and the
  article's whole area presents the page; `:graph-panel` presents its object the same way.
- A finger held on words selects them; the region's menu is raised from beside them.
- A view with no object in its slot presents nothing.

**A text that names an object presents it too** (`ticket:d28c2e40`). Tickets, review items,
facts and log entries name each other in prose, mostly by the ref alone (`ticket:69c71ea7`,
`facts#a6d3904d`), and that prose was drawn as plain text. Now:

- Such a text is read in a dialect of its own, `wiki.markdown.wiki/text-dialect`
  ([[viewer]], "Rendering"), where a bare ref is the link `[[…]]` is: a presentation of the
  object, or marked missing. It is what the `:markdown` component draws from a `:source` or
  a `:text`, and what `/log` and `/facts` are drawn in — the browser's HTML and a port's
  pane tree from the one parse. A wiki page is read as before.
- **A view draws its object's prose with `[:markdown {:source …}]`**, under a `:section`
  that titles it, not with a `:list` or a `:table`, which draw a value as plain text. So do
  `ticket-card`, `review-card` and `review-brief`, `check-brief` (what to do),
  `ingest-brief` (the note) and `frame-brief`. A source that holds nothing says *no
  results*, as a list does.
- The facts a ticket was asked in, its notes and a question's answers are each drawn by
  `fact-brief`, so each is a region that presents the fact; under what was said `fact-brief`
  puts the fact's ref, a link to it.
- **A title shown by a view is the object**: the query finds the object, not its
  `:node/title` (`[:find ?t :in $ ?t :where [?t :node/title _]]`), and a `:list` draws it as a
  presentation. So `ticket-brief`, `check-brief` and `log-brief`. Not a review item's: its
  title is its question cut short, so the question is drawn, as prose; nor a frame's, whose
  title may be a prototype's.

### Larger views are made of smaller ones

A view is a component, so one view's layout may use another by its tag: the wine card
opens with `[:wine-brief-view {:object [:prop :object]}]`, the review card with
`[:review-brief …]`. That is the way to build them: **compose a complex view out of
smaller views that are each useful standing alone** — a summary split from the full
detail — rather than one large layout (the author's instruction). The small view is a tab of its
own in the inspector, a building block for other views of that type, and one place to
change.

### Writing back: the reply gadget

Every effect but one reads. `[:reply object text]` — the global `reply` command's — records
what the reader typed as a fact about an object: `POST /api/reply`, needing the `annotate`
operation. The `:reply` component is its gadget: a box and a button whose
`data-submit-command` names the command, the command loop adding the box's text as the
last argument. Its `:object` prop is a ref or `[:state slot]`; the framework hands the
component the ref the slot holds (a component still sees no state). It exists for the
[[review-queue]], where an answer to a question becomes a fact the pages can cite
(the author's instruction).

The other effect that writes is `[:upload-files files name note]` — the global
`upload-files` command's, needing the `ingest` operation. It is given the files by their
names (a value of the kind `"files"`): the browser's effect takes the File objects the
client holds under those names, sends them and has the server file them in `raw/` and
queue them for ingest. Its view is the upload box, `components/upload.edn` (below, "A
value asked for: `:acceptor`"). It exists for the [[ingest-queue]] (the author's instruction).

### Views ask the graph; they do not carry lists

A view that names the attributes or types it covers goes stale the day a new kind of
thing arrives: the Facts view listed its attributes, and showed nothing for a wine; the
Links view presented every entity, and gave a wine an empty tab (the author's instruction). So a general view
asks: `entity-facts` joins on the schema's own attribute entities (`:attr/kind "ref"` or
`"value"`, leaving out what the schema marks `:attr/sensitive`), `page-links` says `:when`
it applies (the object has links), `wines-of` presents any record a wine points at by
whatever attribute, `recipe-card` takes every attribute in the `recipe` namespace, and a
query for a kind of thing uses `:entity/isa`, not a set of type names. What remains
written out is a view's *subject* — `person-circle` is about these relations and no
others — which is its meaning, not a list to keep up to date.

### The type hierarchy

Presentation types form a hierarchy, and it lives in the graph, not in the UI
(the author's instruction; [[graph-store]], "Types are in the graph"): `graph/types.json` declares each
type and its supertypes — `person` isa `agent`, `doctrine` isa `concept` isa `idea`,
`work` isa `document`, a value type such as `ingredient` isa `text` isa `value` — and
**computed types**, defined by a query: an `author` is a person some work names, a
`classified` thing is anything in a broader/narrower relation. Wherever a type is
matched — a translator's `:from` and `:to`, a view's `:presents`, the type a command
argument accepts — a subtype matches. Among translators that apply, priority wins, then
the document's own over the global table's, then the most specific type (see *Translators
as the event model*); among views, `:order`, then the most specific. A document's
`:ui/types` still adds types of its own on top.

An element carries its primary type in `data-pt` and its computed types in `data-pisa`
(`data-pt="person" data-pisa="author classified"`); the browser walks the same lattice
(sent in the command table) from all of them. So `concept-kin` simply `:presents
:classified`: the hierarchy holds concepts, doctrines, topics and tools alike, and what
decides is being in it. (Before, the view was declared for `:concept`, and a topic in the
tree got no "Kin" view; and the Concepts page's click, declared for concepts, left topics
and tools to the default, which opens the page — the same tree answering a click two
ways. That page declares its click for any entity.) In memory the lattice is a Clojure
hierarchy, so a code component may dispatch a multimethod on it. `bin/wiki ui --check`
reports a type that a translator, a command argument, a view or a `:presents` prop names
and nothing declares. `/ui/types` (`ui/types.edn`) is the hierarchy as a UI: a type's
name is itself a presentation (of type `type`), and a click lists everything of it.

`ui/inspect.edn` is the inspector as a document — a path slot, one translator that makes
a click drill, and a `:columns` — and the global table's `:inspect` command (in every
UI's menu) opens any object there. The views so far: `entity-facts` (any entity) and
`page-links` (any entity that has links: its `:when`), `person-works`, `person-circle`,
`work-context`, `concept-kin` (anything `classified`), `recipe-card`, and for the
wine-cellar `wine-card` and `wine-brief-view` (a wine) and `wines-of` (any record a
wine points at). (`entity-facts` lists only attributes that are references: a first
version took any value that matched an entity's id, so a commit count of 1 showed as a
link to "entity 1" — the author's instruction.)

### Examples

A document may say what it is for and which components it exemplifies:

```clojure
:ui/doc         "The recipes by course and ingredient; click a recipe to open its card."
:ui/exemplifies [:choose :inspector :recipe-card :table :list :stat]
```

`/ui` lists each document with its purpose and, beside each component, the documents
that are examples of it (read from the graph: `:moldable/exemplifies`). `bin/wiki ui --check` *draws* every well-formed document over
the graph and reports a failing query or a subject that is no component — an example
is run, not only read. The collection over this wiki's data: `catalog` (counts, lives,
recent pages), `authors` (choose an author; their works and circle), `inspect` (the
inspector), `concepts` (the broader/narrower hierarchy; a concept among its kin),
`recipes` (by course, time and ingredient; a recipe's card), `notes` (the operator's
annotations by page), `sources` (what is cited most, and what rests on a source),
`activity` (the log, recent pages, upkeep queues), `types` (the type hierarchy; click a
type for everything of it), `cellar` (the wine-cellar: [[tabular-records|records]],
things with no page, whose card is what a click opens).

`wiki.ui/vocabulary` lists both kinds with their props as plain data. It is what the
designer's palette and inspector, and a model drafting a UI, are given as the vocabulary
(`/ui` showed it too, until the list became a document over the graph).

## How it is drawn

`wiki.ui` (`libs/wiki/src/wiki/ui.cljc`) reads, checks and draws. Drawing is a **pure function of
(document, component library, graph snapshot)**, written portably (`.cljc`, like
`wiki.views`, whose table/graph/timeline/tree renderers the view components call). That
is the property that will let a UI be shared (the author's instruction): a share would carry
the document, the composites it uses and a snapshot of the data, and the
[[share-edge-mirror]]'s Worker — which already draws `wiki.views` over a share's cut-down
graph — would draw the same UI. Not built yet, and the ClojureScript side of `wiki.ui`
has not been compiled or tested.

`wiki.ui-store` is the JVM side: the files under `ui/`, and what answers the endpoints
(routed in `wiki.server`)
`GET /api/ui` (`{uis, components}`), `GET /api/ui/<name>[?state=…]` (`{name, title, html,
problems, state, table, source}`; with `&format=panes`, the pane tree instead of `html`), `POST /api/ui-applicable`, `POST /api/ui-explain`, and the designer's
`POST /api/ui-draft` (with `"form": "panes"`, the copy and its properties' editors as pane trees, for a
native designer: [[moldable-native]]), `POST /api/ui-attributes`, `POST /api/ui-prompt` and `POST /api/ui-save`. They need read authority over every namespace, as `/api/graph`
does, since a UI's queries see the whole graph (`ui-prompt` and `ui-explain` also need the
`ask` operation, `ui-save` the `design` operation). Names are `[A-Za-z0-9_-]+`, so a request
can only address files in `ui/` and `ui/components/`. The graph snapshot itself is
`GET /graph.json` (datascript's serializable form), under the same authority; the
framework's own application serves it too, under `read`, so a native port can
copy a server's UIs and read them offline ([[moldable-native]]).

Under each view its query can be opened, **laid out for reading** (`wiki.ui/format-query`:
`:find`, `:in` and each `:where` clause on a line of their own; what is sent back to be
run is always the compact text), with an **explain** button that asks a model for a
plain account of what the query finds — `POST /api/ui-explain`, under the `ask`
operation; the model is given the query, its inputs and the docs of the attributes it
uses, and each query is explained once (the author's instruction). A view with no results
says so.

Each view is drawn as the same figure a `datalog` block is, with the query and
its inputs alongside, so the [[viewer]] (`libs/wiki/resources/viewer/ui.js`, compiled from `libs/wiki/src/wiki/ui/`)
hydrates it with the code it already has: a table re-sorts, a graph drags and zooms, and every view links to the
`/graph` explorer with its query.

### The pane tree: the same drawing as data

`co.fwoar.moldable.ui/panes` takes what `render` takes and returns the document as a **pane
tree**: data that a port other than the browser (the SwiftUI and AppKit ports of
[[moldable-native]]) draws natively. In CLIM's terms it holds the frame's panes, still
abstract: which concrete pane draws each one is up to the port's frame manager
(the author's instruction, the author's instruction). It is made by the same expansion, checks, bound
sources and state as `render`; only the last step differs.

- **A pane** is `{"tag" "kind" "path" "of" "props"}`. `path` is the node's place in the
  document's own layout, and `of` names the composite it was expanded from. A component's
  `:pane` function (registered beside `:render`) adds what its abstract pane carries: a
  row's `ratio` and `align`, a section's `title`, a view's rows, a button's `command`.
  The framework adds a container's `children` and a text component's `text`.
- **A view's pane** carries what `view-figure` frames in HTML (`ui/view-pane`): its
  `source` (`name`, `query`, `inputs`), the `slots` that source reads with what each holds,
  and then either `waiting` (the slots still empty), `error`, or its result. Rows come from
  the source handle's `data-cells` (`co.fwoar.moldable.views/data-cells`). An entity is
  `{"object" "type" "eid" "title" "ns" "also" "missing"}`: the presentation the browser's
  command loop knows, plus what is needed to draw it. A plain value in a column given a
  presentation type is `{"object" "type" "value" true "text"}`.
- **A component with no `:pane` is an HTML island.** Its pane carries `html`, exactly what
  `draw` draws for that node, so every document has a pane tree from the start and a port
  draws natively only what it knows. (None of the framework's own components is one any
  longer, its behaviours' marks apart: `:grid` and `:import`, the last two, are gadgets
  since `ticket:2240f78f` — below.) The panes so far: `:stack`, `:row`, `:section`,
  `:heading`, `:text`, `:table`, `:list`, `:stat`, `:value`, `:button`, and then
  `:region` (its children; the frame lists the regions' names), `:input`, `:choose`,
  `:inspector` and `:columns`; then (the author's instruction) the frame's parts and `:links` (their props say
  everything: a port lays out a frame by what its parts are — `:sidebar`, `:main`, `:rail` —
  and fills each `:place` with the region of its name), so a frame such as the wiki's shell is native ([[moldable-native]]). A behaviour keeps
  its island, and a port draws nothing for it. An inspector's pane carries the object it inspects as data
  (`{"ref" "type" "object" "views"}`), and each view that presents its type as a pane of
  its own: the `:inspect` capability gives each view a `:pane` beside its `:draw`, and the
  object's `:presentation` beside `:present`.
- **A control's pane names its commands only through a gadget** (`co.fwoar.moldable.ui/gadget`,
  after CLIM; the author's instruction): `{"class" …}` with callbacks, each a command, as the
  HTML's attributes name them. A `push-button` has `activate` (`data-command`): `:button`,
  and the clear and close buttons of `:value`, `:inspector` and each of `:columns`' panes. A
  `text-field` or `text-area` (`:input`: its `value`, `lines`, `placeholder`) or an
  `option-pane` (`:choose`: its `options` as `{"value" "text"}`, as the HTML menu offers
  them, `none` for "—", and the `value` chosen) has `value-changed`
  (`data-value-command`): it is run with the new value last, marked as a plain value where
  `plain` says so (`data-value-plain`). A port draws each class once with its own control
  ([[moldable-native]]). Two classes hold what no other does (`ticket:2240f78f`,
  the author's instruction): a `grid` (`:grid`: its `columns` — `{"name"}`, with `"edn"` where
  the cells hold data — each row's cells as the text in their boxes, `rows`, and the rows
  as written, `value`, under its `live` name) and a `file-chooser` (`:import`'s: `file`
  is the command run with the name the store kept the file under last —
  `data-file-command`).
  The designer's links stay in the HTML: they lead to the web's designer. When the first
  ten were done, two thirds of the panes over this knowledge base's 29 documents (186 of
  278) were native, and the islands were mostly `:region`, then `:choose`, `:graph`,
  `:inspector`, `:input` and `:timeline`. With the rest, over the 25 documents in `ui/`
  (each inspector view's pane counted), 218 of 277 are native. The islands left are the
  wiki's own components (backlinks, contents, notes, the graph and timeline, Markdown)
  and the invisible behaviours, whose island is a mark no reader sees.
- **`:markdown` is a document**. The `:page` capability gives, beside a
  page's `:html`, its `:doc`: the parsed tree as plain data
  (`co.fwoar.moldable.markdown-data`: `["tag" {attrs} child ...]`, text as strings, keys
  sorted, nothing keyword- or set-shaped), and the `:markdown` pane carries it with the
  `object`. What only the application can say is resolved into the tree as its HTML
  resolves it (`markdown-data`'s `:node` hook): the wiki gives a wiki link its `href`,
  `label` and `missing`, a heading its id, and a query block its drawn result as
  `["island" {"html" …}]`. A piece of text (`:text`), or a file that is not Markdown, is
  still its island; a page whose text is not at hand is `waiting`. `test/ui/run.sh`
  requires the browser's documents to equal the server's, as for every pane.
- **Handles carry it too.** A source handle has `:data` (read with `ui/data-cells`) and a
  slot handle `:presentation`, beside `:cells` and `:present`. So a `:pane` function is
  built on capabilities exactly as `:render` is, and reaches no other source or slot.
- **The frame:** `panes` returns `{"title" "root" "state" "table" "problems" "regions"}`,
  `regions` being the names of its `:region` panes in order (a port puts each subtree in
  its place; `render`'s regions are their HTML).
  The `table` is the command table `render`'s callers already get, so a port runs the same
  translators. A document with problems, or no graph, has no `root`.
- **Served** at `GET /api/ui/<name>?format=panes`, by this server and by the framework's
  own application (`co.fwoar.moldable.store/panes`, with the capabilities `page` gets), and
  printed by `bin/wiki ui NAME --panes`. The wiki's server adds, with `texts=1`, the pages'
  texts the drawing read (`"texts"`: {ref Markdown}, under the request's authority) and
  what its panes say is like what (`"like"`, `wiki.ui/like-said`): what
  the wiki's apps keep to draw the same tree on the device ([[moldable-native]]).
- **Drawn again without the panes a port holds** (`ticket:dd0ea268`, the author's instruction):
  with `tokens=1` (to `panes`, `:known-tokens {}`) each pane that can be kept says its
  `"uid"` and `"token"`, and `POST /api/ui-panes {name, state, known: {uid token}}` — on
  both servers — answers with `{"uid" "token" "reuse": true}` in place of each pane the
  port named, wherever in the tree it is; the port puts back the pane it has. The token is
  made of the node's cache key, as an output record's is (clim-output-records). A tree
  asked for without tokens says none, and its cache is kept apart from a kept tree's.

The tests check the shape and paths of a pane tree, entity presentations in view rows, a
source still waiting for its slot, that an island equals what `render` draws for it, that
it survives a round trip through JSON, and the route. **The pane tree is one drawing on both
sides**, as the HTML is: `test/ui/run.sh` makes every UI document's pane tree in the browser
(`wiki.ui.local/panes`, `window.uiLocalPanes`) and requires it to equal the server's, as data;
and `libs/moldable-native`'s conformance test does the same for the core a native port runs,
over the framework's own documents ([[moldable-native]]). The framework application's idea of
an object is portable for it (`co.fwoar.moldable.objects`), so the server and the core
describe objects alike.

`bin/wiki ui` lists the documents; `bin/wiki ui NAME [--state JSON] [--panes]` prints one's
HTML (or, with `--panes`, its pane tree as JSON);
`bin/wiki ui --check` (which also lists warnings — what is well formed and likely not
meant, as a table with `:views` and no `:sort`; they do not fail it) reports every document's and composite's problems and draws each
document as a test (exit 1 if any); `bin/wiki ui
--vocabulary` prints the components as JSON.

## Interaction: presentations and commands

**Built:** presentations, the command table, state, and the loop that ties them
together; `ui/authors.edn` uses all of it.

- Every entity a view draws — a table cell, a list item, a tree node, a timeline bar, a
  graph node — carries `data-pt` (its `:entity/type`; else `page` for an untyped wiki
  page; else its namespace) and `data-pobj` (its ref), from
  `wiki.views/presentation-type`.
- The command table is the document's `:ui/commands` and `:ui/translators` over
  `wiki.ui/global-table`: the commands `:open`, `:open-window`, `:describe`, `:explore` and
  `:inspect` (and the gadgets' own, below), with translators on the root type `entity` — a
  click opens the page, alt-click describes, and the menu offers Open in a new window
  (a new tab in the browser; the author's instruction), inspect and explore — and one on
  `record`, whose click inspects (a record has no page). It travels with the drawn UI (`table` in `GET /api/ui/<name>`).
  A translator to a command applies only to a presentation of the type the command's
  argument wants (`co.fwoar.moldable.interact/applicable`), so an application narrows one of
  the library's commands by its argument's type and the translators follow. The wiki's
  `:open` and `:open-window` take an `addressed` object, a computed type that frames, their
  slots and their tasks are not ([[presentation-types-and-prototypes]], the author's instruction).
- `libs/wiki/resources/viewer/ui.js` has the one listener and the applicability test. Hovering highlights
  only what a translator applies to and says what each gesture would do; right-click
  lists the applicable commands; a command's `:key` runs it from the keyboard.
- A command's body is a list of effects: `[:navigate x]`, `[:describe x]`,
  `[:moldable/explore x]`, `[:set slot x]`, `[:clear slot]` (and `[:drill slot x]`, `[:inspect x]`,
  the routed `show-*`, and the gadgets' `assign`, `unassign`, `tab`, `sort`, `explain`, below:
  `co.fwoar.moldable.ui/effect-specs`, each with its `:doc` and `:arity`, checked alongside
  `:toolbar` `:symbol`s, shortcut uniqueness and renamed effects like `:explore` → `:moldable/explore`
  by `bin/wiki ui --check`; `ticket:4567713c`, `ticket:01020e32`).
  Commands also carry optional chrome metadata (`:menu`, `:toolbar`, `:label`, `:symbol`,
  `:keys`, `:sheet`, `:order`, and `:unlisted` for one the palette is not to offer by
  name) so native ports render both menu bar and toolbar actions from
  one table, and may say when they apply (`:ops`, `:when`: "When a command is enabled",
  below). After one that changes the state the
  viewer asks for the UI again in the new state (`GET /api/ui/<name>?state={…}`) and
  changes on the page **what differs between the last drawing and the new one**
  (`co.fwoar.moldable.dom/draw!`, `ticket:e2aa4fb1`, the author's instruction). The page is the
  last drawing plus what scripts and the person have done to it since — a formula
  typeset, a graph dragged, a table sorted, text typed, the focus — and none of that is
  in either drawing; so the two drawings are compared with each other, never the page
  with the new one, and the difference is applied: a part they agree on is not touched,
  a text or an attribute they differ on is changed in place, a field's value is set
  unless it is the one being typed in. A part scripts make their own (a view, a region,
  drawn Markdown, a sheet) is replaced whole when the drawings differ on it, and given
  its behaviour again; so is an element a script has added to, which can no longer be
  matched up — and the focus, if it was inside, is given to what stands in its place.
  The last drawing is kept per element drawn into (`dom/remember!` takes a server's
  first render as it came). The designer's pane and the editor of a property in it are
  drawn the same way, so a cell edited in the routes table leaves the focus where it
  went. Before this a redraw matched up only the marked parts of the page and of the new
  drawing: a heading or a label fed from the state was never written again, and a part
  that changed took the focus with it. The state is also in the address
  (`/ui/authors?author=example-author`), so a view of a UI can be linked to and the back
  button undoes a choice.
- A translator's `:when` and `:value` queries stay on the server: after each draw the
  viewer posts the objects on the page to `POST /api/ui-applicable` and learns which
  tested translators apply to which.
- A command run without one of its arguments accepts it: everything that cannot supply
  the wanted type dims, what can is outlined, and a click (or Esc) ends it.
- **An object is an entity.** A slot set from a presentation holds its ref; a query that
  takes it as an input (a source fed from the state, a `:when`, a `:value`) has it bound
  to the entity itself.

```clojure
:ui/state       {:author nil}
:ui/sources     {:works {:query  [:find ?w ?year :in $ ?a
                                  :where [?w :work/author ?a] [?w :work/year ?year]]
                         :inputs [[:state :author]]}}
:ui/commands    {:show-author {:doc "Show this author's works" :key "a"
                               :args [[:author :person]]
                               :do   [[:set :author :author]]}}
:ui/translators [;; click a person who has works: choose them
                 {:from :person :gesture :select :command [:show-author :object]
                  :when [:find ?w . :in $ ?p :where [?w :work/author ?p]]}
                 ;; while an author is wanted, a work stands for its author
                 {:from :work :to :person
                  :value [:find ?a . :in $ ?w :where [?w :work/author ?a]]}]
```

**Components are gadgets** (the author's instruction). What can be done *to* a component — a
table's column header, an inspector's tab, the menu gadget, a slot's ✕, a view's
"explain" — is not a handler belonging to the component. It is an element naming the
**command** it issues (`data-command='["show-tab","person-works"]'`; a control whose
value changes names one with `data-value-command`, and the new value is the command's
last argument), dispatched by the same loop that runs a translator's command. The
gadgets' commands are in the global table: `set-slot`, `clear-slot`, `show-tab`,
`sort-view`, `explain-view`, with the effects `assign`, `unassign`, `tab`, `sort`,
`explain` (the last three act on the view the gadget is in). So everything a UI does
is a command, and there is one place where a UI is live or not. The one thing that is
not a command is direct manipulation of a graph (dragging a node, panning, zooming),
which is attached only when a UI is live.

**Plain values are presentations too.** A list's `:presents :ingredient` gives each
row's first value a presentation type when it is not an entity; a table's `:presents
[:course nil]` does so per column; the menu gadget offers a source's plain values when
its first column holds no entities. Such a presentation belongs to a second lattice,
under `value`, not under `entity`: what applies to any entity (open its page, inspect
it) does not apply to a word, and a translator `{:from :ingredient …}` does. Wherever a
value could be confused with an entity of the same name it is written with a mark in
front — `=egg` — in a slot, in the address (`?ingredient==egg`), and where the viewer
asks the server about it; a source fed from such a slot gets the value itself (a number
when it reads as one), never the page called "egg". `ui/recipes.edn` uses this: a
course or an ingredient, in the tables or inside a recipe's card, is clicked like a
recipe, and one translator per type says what that does.

Further effects: `[:drill slot x]` (extend a path; see the inspector below) and
`[:inspect x]` (open x in the inspector UI). A draggable graph takes its nodes' clicks
itself, so the viewer hands a plain click on a node back as the select gesture.

Not built: actions. (The fourth of CLIM's styles, a command by its name, is the
palette: "Every command by name", below — a sheet, not a line that parses.) (A drop is a
gesture now, and a composite brings a table of its own: "A view's own commands and
translators", below.) The rest of this section is the design.

- **Presentations.** Everything a view draws that stands for something is a
  presentation: the element carries the object and its
  **presentation type**. The types come from the graph — an entity's `:entity/type`
  (`person`, `work`, `concept`, …) under a root `entity`, the namespaces (`source`,
  `raw`, `fact`), and value types (`year`, `attribute`, `number`, `string`) — and form a
  lattice (`person` < `entity`). A component only *presents*; it wires no events. A table
  cell, a graph node, a timeline bar and a list item showing the same person are all the
  same presentation.
- **Commands.** A command is a named operation with typed arguments, as data, in the
  document's **command table** (clim-command-processing):
  `:ui/commands {:show-author {:args [[:author :person]] :do [[:set :selected :author]]}}`.
  Its body is a list of effects (set a slot of the state, go to a page, open a query in
  the explorer), never code. A document's table inherits from a global one (open the
  page, describe the entity, open in the explorer), and a composite component can bring
  its own.
- **Translators.** A translator in the table says that a
  gesture on a presentation of one type is a command:
  `{:from :person :gesture :select :command [:show-author :object]}`. Clicking a person
  *anywhere*, in any component, then runs it; where several apply, priority wins, then the
  document's own over the global table's, then the most specific type. Because the
  table is the one place commands live, the same commands are reachable the four ways
  CLIM's are: by pointing (translators), from a menu (the commands applicable to the
  presentation under the pointer), by keystroke, and from a command line.
- **Input contexts.** A command invoked without one of its arguments *accepts* it: while
  it waits for a `person`, exactly the person presentations on the page become sensitive
  (highlighted, clickable), and pointing at one supplies the argument.
- **The frame.** `:ui/state` is the frame's slots. A source may take an input from it
  (`:inputs [[:state :selected]]`), and the loop is CLIM's command loop: read a command,
  run its effects, redraw the components whose sources depend on what changed.

### A document's parts are presentations

Markdown is drawn as presentations, after js-clim's clim-markdown (the author's instruction): each part a
reader can act on is an object of a type, and what a gesture on it does is a translator's
to say, in the command table. Every port draws the same presentations and runs the same
translators: the browser from the HTML, a native port from the tree as data
([[moldable-native]]).

| part | type | object | translators (the global table's) |
|---|---|---|---|
| a heading | `heading` | its id | menu: `copy-link` (a link to that section) |
| a code block | `code-block` | its code | menu: `copy-text` |
| a table | `markdown-table` | its header's text | — |
| a link out | `link` | its address | select: `open-link`; menu: `copy-text` |
| a wiki link (the wiki's) | the page's own type | the page, or the fact or log entry it names | the page's: open, describe, inspect, explore |

- The four types are the framework's own (`co.fwoar.moldable.markdown-presentations/types`),
  under `value`. They are in the global table's `:types`, beneath the graph's types and a
  document's `:ui/types`, so a document can declare a translator from them. A code block
  in a language the dialect draws as something else (a query, drawn as its result) is not
  a code block.
- **The engine stays ignorant of presentations.** `co.fwoar.markdown/html` takes
  `:attributes` (fn [opts node] -> `[[name value] …]`). That adds attributes to the
  element a node is drawn as (its outermost), wherever the node is, in a tight list's item
  too. The framework's `attributes` makes them a presentation's `data-pt`, `data-pobj`,
  `data-pvalue`, `data-eid` and `data-pisa`. The tree as data carries the same, as a
  node's `"presentation"` (`markdown-data/data`'s `:presentation`).
- **An application resolves its own first** (`presentation-of`). The wiki presents a link to
  a page the graph has as the page itself: its type, its computed types, its id, and
  `href`, so the link goes to the section it names. A page the graph lacks presents nothing.
  A link to what is an object of its own at a place on a page (`[[facts#id]]`, an entry of
  the log) presents that object, not the page (the author's instruction).
- A heading's id is put on its node once (`wiki.markdown.wiki/with-heading-ids`; the
  framework's `markdown-page` likewise). The HTML's id, the address's fragment and the
  heading's object are then the same value. This also fixed two headings that read alike
  being given the same id by the framework's drawing.
- **Reading wins over gestures** (the author's instruction). In clim-markdown, selecting text in a heading
  could run its translator and scroll the page, so the reader lost their place. Here:
  - Headings, code blocks and tables are *prose* (`"prose"`, `data-pprose`): no framework
    translator acts on them when clicked. A heading's place is copied from its menu
    (`copy-link`), never scrolled to on a click. Hover does not light up a part that a
    click would do nothing to.
  - A click that is part of selecting text is the browser's, wherever it lands. That covers
    a double or triple click, a press that moved before release, and a click that leaves
    text selected in the presentation (`co.fwoar.moldable.dom/selecting?`, plus the drag
    check in the command loop). Its default is prevented, and the router
    (`co.fwoar.moldable.route`) does not follow a link from a click already handled or
    that is selecting.
  - With text the reader selected inside a presentation, a right click gets the browser's
    own menu (to copy the selection). What counts is the selection as it stood at the press:
    macOS selects the word under a right click before the menu is asked for (Safari showed
    its link menu on a wiki link), and that word is not the reader's — the page's menu comes
    up, and the word is let go (the author's instruction).
  - On a touch screen a finger held on prose selects text, as everywhere else. A tap on
    prose raises its menu instead.
  - Natively, prose keeps the system's text selection and long press. Its menu is a small
    visible button in its corner (`Presenting`), and its entries are also accessibility
    actions.
- The effects the new commands need are `[:copy text]`, `[:copy-link id]` and `[:open-url url]`. `:navigate`
  on a link that presents the object goes where the link goes.
- **The page view runs the command loop.** The viewer's page adopts its UI's command table,
  and now also puts the one listener on `#article` (`co.fwoar.moldable.client/hear!`: once,
  since the article stays while pages change). Before, a page's presentations were inert:
  a link was an anchor and nothing else. Now hovering says what a click would do, a right
  click (or a long press) raises the menu, and pointing at a page in the text answers a
  command that wants one.

### Translators as the event model

There are no event handlers on components at all (the author's instruction). The whole event model is the
translator applicability test, which is **type-directed, not target-directed**: a DOM
event is turned into "the user designated *this object* of *this type* in *this
context*", and what happens is decided by the type lattice and the current input
context, not by which element was hit
(raw:wine-inventory-project-docs/clim-event-system.md, §7). The practice here follows
the JavaScript CLIM (fiddlerwoaroof-clim), which had to make the same move onto the
DOM:

- **One listener.** A single delegated listener on the UI's root; DOM bubbling stands in
  for CLIM's sheet distribution, and `closest("[data-pt]")` finds the presentation under
  the pointer, innermost first
  (raw:wine-inventory-project-docs/clim-spec-deviations.md, DEV-006).
- **The registry is the markup.** Each presentation carries `data-pt` (type; computed
  types in `data-pisa`) and its object (`data-pobj`: a ref, or a value marked
  `data-pvalue`), and the component that drew it is the enclosing `.ui-view`'s `data-view`. The
  JavaScript CLIM needed a side table because a view there is an object that cannot be
  serialised (raw:wine-inventory-project-docs/clim-presentation-registry.md); here a
  view is a component's tag, so the server-drawn HTML is the whole registry, and it
  survives being mirrored.
- **A translator** is data: `{:from :to :gesture :when :priority :doc :command|:value}`.
  `:to` is the context it answers — `:command` at the top level, where the loop is
  always accepting a command, or an argument's type while a command is being filled in.
  It applies when the presentation's type is a subtype of `:from`, `:to` is a subtype of
  the context's type, the gesture matches (`:select`, `:describe`, `:menu`, or a drag),
  and its tester passes; among those that apply, priority wins, then a view's own
  inside that view (below, "A view's own commands and translators"), then the
  document's own over the global table's, then the more specific `:from`
  (presentation-translators). The document comes before specificity because the
  global table has a rule for records (a click inspects one, having no page to open):
  a document that says what a click on an `:entity` does — the inspector's drills into
  the next pane — has said it of a wine too.
- **A drop is a gesture of two presentations** (the author's instruction): a translator with
  `:gesture :drop` names in `:onto` the type it may be let go on, and its command names
  what is dragged `:object` and what it lands on `:target`
  (`{:from :entity :gesture :drop :onto :entity :command [:drill :object]}`: the
  inspector's — an object dragged from its table onto one in a pane opens in the pane
  after it). Which one runs is `interact/drops`: those that apply to what is dragged, in
  the order a click's would, then the more specific `:onto`. It is offered only where
  some translator could take a drop (`interact/drop-target?`). The browser carries a
  presentation dragged as `application/x-moldable-presentation`, lights a place that
  takes it (`.ui-drop-target`) and says what the drop would do on the pointer's line;
  where no translator says what a drop does nothing is dragged as a presentation. In
  the menu a drop translator's command is an entry like any other ("drag" beside it),
  and its target is then pointed at — a finger's route that needs no drag.
- **Testers are queries.** CLIM's tester is a function; here `:when` is a Datalog query
  with the object bound, true if it finds anything — so "only for people who have
  works" is data too. The view is available to it, which is how the JavaScript CLIM
  stops a click inside a detail pane from re-running the command that opened it.
- **Three kinds**, as in CLIM: a translator *to a command*; a translator *to a value*,
  which answers a pending argument and composes through the lattice (a `work` → its
  author answers a context wanting a `person`, by a query); and an *action*, which has
  an effect but does not answer the context
  (raw:wine-inventory-project-docs/clim-translators-input-commands.md, §1.2, §5.3).
- **Sensitivity is derived.** A presentation is highlighted on hover exactly when some
  translator applies to it in the current context, so nothing looks clickable that is
  not, and the same test yields the pointer documentation ("click: show author · menu:
  3 commands") and the contents of the menu. Highlighting is two CSS classes, with
  per-type styling by attribute selector
  (raw:wine-inventory-project-docs/clim-spec-deviations.md, DEV-007).
- **The command loop sits above the event loop**: acquire a command by any of the four
  styles, acquire its arguments (each its own input context; a later argument's type may
  depend on an earlier one), run its effects, redraw what changed. Commands are the unit
  of testing and of undo.
- **Gadgets are `accept` drawn as a control.** A text field, a select or a button is not
  a second event system: a button is a command-menu item (`[:button {:command …}]`), and
  an input is `accept` of a type through a gadget view, writing a slot of the state
  (raw:wine-inventory-project-docs/presentations-vs-gadgets.md).

This also gives the designer its shape. The designer is itself a UI whose command table
edits a document — add a component, move it, bind a source, set a prop. The palette
presents components and the canvas presents the document's nodes, so drag and drop is a
drag-and-drop translator onto a container, the inspector is `accept` on a prop's type,
and a prompt is one more way of producing commands: the model answers with commands from
the same table, which are checked, shown, and undone like any others.

## The designer

`/ui/<name>?design=1` (the **✎ design** link on a UI, or *Design a new UI…* on `/ui` — the
command `design-ui`, which asks for the name and is in the palette too)
edits a working copy of a document that is written nowhere until **Save**.

- **Every change is a command.** The designer never rewrites the document: a palette
  click, an inspector field, the outline's arrows and the EDN pane each issue a command
  from one table (`wiki.ui/edit-commands`), and `wiki.ui/edit` applies it:
  `add-node`, `remove-node`, `move-node`, `wrap-node`, `set-prop`, `set-text`,
  `set-source`, `set-data-source` (a source that is what a component provides), `remove-source`, `set-slot`, `remove-slot`, `set-slot-type`, `set-key`, `set-title`,
  `set-doc`, `replace`. A node is addressed by its path — child indexes from the
  layout's root. This is the point of the design: drag and drop, and a model answering a
  prompt, are two more ways of producing the same commands, checked and undone like
  any others.
- **The server holds the meaning.** `POST /api/ui-draft {source, commands, state}`
  reads the text, applies the commands, checks the result and draws it, and returns the
  new text with the drawing, the problems, an outline of the layout, the sources and
  slots. Nothing is saved, so it needs only the authority to read the graph. A command
  that cannot apply leaves the text alone and says why. Undo and redo are the list of
  texts.
- **The canvas is a picture of the real UI.** In design mode each node of the
  document's own layout is drawn inside a box carrying its path (`:design?` in
  `wiki.ui/render`; `expand` keeps each node's path as metadata, so a composite's
  instance is one box), and **nothing on it acts** (the author's instruction): the command
  loop is not attached, so no gadget and no translator fires; no graph is given its
  drag, pan and zoom; and the stylesheet takes the pointer away from everything inside
  a node — a link, a column header, a menu, a graph, a query's disclosure triangle — so
  that a click or a drag anywhere lands on the node it is in, to select it or move it.
  (The first version attached the live behaviour and then tried to intercept it, which
  is how a graph came to pan and a table to sort while being designed.) **Try it**
  hands the canvas to the ordinary interaction — translators, gadgets, state, redraws —
  running on the draft; its button is pressed while trying, one of the bar's visible
  changes the operator accepted (the author's instruction; `ticket:d58a77ee`, `ticket:7d1e1dc7`). The browser test clicks each component, where it would do
  something if live, with real hit-tested input, in a document that holds every
  component. **The canvas is drawn again by its difference from the last drawing**
  (`dom/draw!`; `ticket:6ecd8188`, the author's instruction), like every other place: see
  *The canvas, the example and molding in place* below.
- **Panes.** *Outline* (the layout as a tree) and *Components* (the palette: a click
  places one in the selected container, or after the selected node) on the left. On the
  right: *Component* (the selected node's published props as fields — a menu of the
  sources for a `:source`, of the slots for a `:slot`, EDN for the rest — with move,
  wrap and remove); *Sources* (name, query, inputs, and the query run as a table);
  *State* (slots, and the commands, translators and types as EDN); *EDN* (the whole
  document).
- **The designer wraps the whole page** (the author's instruction: it "shouldn't force the
  view being designed into an extremely narrow space … should wrap the whole page … and
  be as compact as possible"; `ticket:882b6671`). It was drawn inside the page's article
  column, between two panels, so the view had a third of the window. Now:
  - It **has the main region** (`.ud`; at first it was fixed over the whole window,
    which *The designer in the frame* below undid), and the canvas is everything the
    sides leave — the width the UI is read at.
  - **No bar of its own**: undo and redo, *try it*, the sides' switches, Save and close
    are the frame's toolbar's items while it is shown, and so are what is being
    designed, where the working copy stands and the request to a model (the box, the
    model, Ask): presentations of its commands (*A command presented by place*, below).
  - **The sides fold away**: *outline* (the outline and the components) and
    *properties* (the selected component, sources, dig, state, EDN) are switched from
    the toolbar, and how they were left is remembered in the browser. They start shown
    where the window has room beside the canvas (1000px), folded where it has not;
    in a narrow window an opened side lies over the canvas rather than squeezing it
    (a container query on the designer, not on the window).
  - **The palette folds by kind**, each with its count; containers, views, text and
    controls start open, islands, behaviours and composites closed. It is drawn once,
    so a kind opened stays open. A view of a type is not in it: it is an
    `:object-view`'s `:view`, which the properties offer as a menu of the views there
    are, each with the type it presents.
  - **`id` and `class`**, which every component has, are folded under the component's
    own properties, open where one is set.
  - Rows, chips and tabs are small; under a coarse pointer they are a finger high.
  The browser test checks that it fills the window, that folding both sides gives the
  canvas the whole width and bringing them back returns it, and what the palette lists.
- **Drag and drop.** A component dragged from the palette is placed where it is
  dropped; a node dragged on the canvas or in the outline is moved. Where the pointer
  is in the node under it decides: before or after it (along the way its siblings run —
  across in a `:row`, down elsewhere), or, in the middle half of a container, into it;
  the place is marked while dragging, and a drop that would change nothing, or put a
  node inside itself, is not offered. The drop issues `add-node` or `move-node`
  (`wiki.ui.interact/drop-zone`, `drop-command`): CLIM's drag-and-drop translator, as
  one more source of the same commands.
- **Prompts.** The bar under the title asks a model for a change — "add a timeline of
  people by birth year", "make this a list" (about the selected component). The model
  does not write the document: `POST /api/ui-prompt` gives it the document, its layout
  by path, the selection, the component vocabulary (with what each component
  `:provides`, and the command a composite `:accepts` or the kind it `:edits`), the
  application's commands (`ui/app-commands`: the global table's and those added with
  `extend-table!`, each with its arguments and whether it asks in a sheet), the command
  effects from `effect-specs`, the designer's command table and
  the graph's schema, and it answers with **commands**. Both system prompts say how a view
  gathers a command's arguments: fields named with `as`, a source made of each with the
  designer command `set-data-source` (`{:from <node> :relation :value}`), and `:accepts`
  and `:args` set in `:ui/view` — so a request like "use this view when filing a ticket"
  can be carried out in a `view:<tag>` document, and is refused (`[]`) in a plain one
  (the author's instruction). They are applied to a copy and
  the result is checked and *drawn* — a problem it introduces, or a query of its that
  fails, goes back to the model (up to twice), with why. What comes back is a **proposal**: the
  canvas shows the result, the commands are listed above it, and it is accepted (one
  undoable change) or discarded. Any model in `models.json` can be chosen; it needs the
  `ask` operation. `bin/wiki ui NAME --prompt "…" [--model ID] [--write]` does the same
  from the command line. The prompts are data (`libs/wiki/resources/wiki/ui.json`); the logic is
  `wiki.ui-prompt` (the framework's engine, `co.fwoar.moldable.prompt`, with the wiki's
  prompts and models: [[plugins]], the author's instruction). A request the designer arrives with waits in
  the prompt, beside the model picker, until Ask is pressed; a view's explain button first
  shows the models (the author's instruction). A small local model manages simple requests and gets placement or
  a query wrong on harder ones, which is why a proposal is reviewed, never applied.
- **Saving** is `POST /api/ui-save`, which needs the new `design` operation
  (`bin/wiki cap mint --allow …,design`). A document with problems can be saved: a
  half-made UI is worth keeping. The server prints the document its own way, so
  comments in a hand-written file do not survive a save.

Not there yet: the designer's own chrome is not a UI document. Its bar is the
toolbar's and everything it does is a command of the one loop (*The designer in the one
command loop*, below, which also says what is left).
(Views that `:present` a type are made from the object in hand: see *Designing a view from
the object in hand* below.)

A click in a pane on an object that pane or one to its left already shows does not open
it again: the path **rewinds** to that pane, closing what is to its right
(`wiki.ui.interact/drill`; the author's instruction). Each pane has a **✕** that closes it and
what it led to — a gadget like any other: it issues `set-slot` with the path up to that
pane (`clear-slot` on the first), so closing needed no new command (the author's instruction).
The path is a sequence of objects — a vector in the state, `a|b|c` in the address: "A slot
that holds a sequence", below.

### Prompt first, looking at the data, and digging

Three ways from a thing one wants to a view of it (the author's instruction).

**Prompt first.** `/ui` has **Ask for a UI…** (the command `ask-for-ui`, which asks for
the request in a sheet; it was a field of the page) — "the wines I should drink this year, by
country" — which names a new UI from the request's words and opens the designer *prompt
first* (`/ui/<name>?design=1&first=prompt&ask=…`): only the prompt and the result, the
request put to the model at once and its answer simply taken (it started from nothing; it
can be undone or asked for again, and later answers are proposals as usual). **show the
designer** brings back the outline, palette and panes. The inspector's **+ view** opens the
same way, on the object in hand. It is the designer, not a second tool.

**The model looks before it designs.** Asked to "find" something, a model cannot know how
it is spelled or which attribute holds it. So besides commands it may answer with look-ups,
`["query", "[:find …]"]`: each is run with the reader's authority and it is shown the
columns and the first 20 rows (`wiki.ui-store/look`), up to three rounds, and only then
answers with commands. A model that does not ask is shown, once, what the queries of the
sources it proposes find — an empty result said plainly — and answers again. The prompt
also lists every kind of thing with its size (`:entity/isa`), so records are as findable
as pages. (The small local model still makes mistakes these do not cure — a malformed
comparison kept after being shown it finds nothing; a larger model is the remedy, not more
prompt.)

**Digging.** The designer's **Dig** pane starts from an object — the one a slot of the UI
holds, or any ref typed in — and shows what the graph says of it: each attribute with a few
values, and what points at it (`POST /api/ui-attributes`). Following a reference shows the
same of what it leads to, the attributes followed kept as a path. **＋** on any attribute
makes the path a source, the query written for it (`wiki.ui.interact/path-query`): **＋
this** starts from the object the slot holds (`[:find ?v :in $ ?x :where [?x
:wine/appellation ?e1] [?e1 :place/in ?v]]`, fed `:state :object`), **＋ every wine**
from everything of its type. It issues `set-source` like any other edit.

**An inspector primed by a query.** A source's query may be held in a slot — `:query
[:state :query]` — and the new `:input` component is a text field that fills a slot (a
gadget: its change is the `set-slot` command, the text a plain value). `/ui/inspect` has
one: type a query (or give it in the address, `/ui/inspect?query==[:find ?w :where [?w
:entity/isa "cellared"]]`) and what it finds is listed to click, so anything can be
inspected — a wine, a purchase, a fact — not only the typed wiki pages of the menu. Until
what is typed reads as a query the source waits.

### Designing a view from the object in hand

The moldable idea is that a view is added while looking at the object that needs it
(gt-inspector; moldable-tools). So the inspector is where a view is made
(the author's instruction): each tab carries **✎ design this view**, and the head **+ view** — "a new
view of this kind of thing" — and both open the designer *on the object being inspected*.

A composite component is designed as what it most resembles, a document
(`wiki.ui/view->doc`, `doc->view`), under the name `view:<tag>`:

| the component (`ui/components/<tag>.edn`) | as a document (`/ui/view:<tag>`) |
|---|---|
| `:props {:object {…}}` | `:ui/state {:object "example-author"}` — a prop is a slot |
| `:example {:object "example-author"}` | the slot's value: the object in hand |
| `[:prop :object]` in a source's inputs or a node's props | `[:state :object]` |
| `:props {:rows {:type :source}}`, `:example {:rows {:query …}}` — a source the view is handed (`ticket:406c9bba`) | `:ui/sources {:rows {:query …}}`: no slot, a source of the prop's name holding the example; `[:prop :rows]` is `:rows`. Without the example the check says so |
| `:sources`, `:layout`, `:title`, `:doc` | `:ui/sources`, `:ui/layout`, `:ui/title`, `:ui/doc` |
| `:presents`, `:when`, `:order`, the props' declarations | `:ui/view {:presents … :when … :order … :props …}` |
| `:accepts`, `:args` (a view that gathers a command's arguments); `:accepts {:type …}`, `:value` (a view that accepts an argument of a type); `:edits`, `:value` (a view that edits a kind of value) | in `:ui/view` as they are: `:ui/view {:accepts :file-ticket :args {:title :title-text} …}` |

So the designer needs nothing new: the canvas draws the view live on its example, the
palette, drag and drop, the source editor, prompts and "try it" all work, and **Save**
writes the component back (`POST /api/ui-save` with the name `view:<tag>`; the `design`
operation, as for a document). A new slot is a new prop; a new view (`?presents=<type>`)
starts as one table of everything said of the object the designer was opened on
(`?object=`), which is its `:example`. **An existing view opened on an object is drawn on
that object and keeps the example it was saved with** (`ticket:6ecd8188`): the object in
hand is the state the working copy is drawn in, not a change to the document, so opening
a view from an inspector and saving a fix to its layout no longer writes whatever was
being inspected over the invented example page the view ships with. The State pane says
which object it is drawn on and has **keep it**, which makes that object the example (a
`set-slot`, undone like any other). A view document may not have
commands, translators or types of its own — what a click on a view's presentations does is
for the documents that use it to say — and the check says so. A view that `:accepts` a
command must therefore be designed as `view:<tag>`, never as a document (a document has no
`:accepts`): its `:args` ride in `:ui/view`, and the check names an argument whose source
the view lacks (the author's instruction: the view filing a ticket, `ui/components/ticket-entry.edn`,
is one). `/ui/view:<tag>?object=<ref>`
is also simply that view, alone, on that object.

The `:example` is kept in the component file, after the Glamorous Toolkit's examples
(gt-examples): `bin/wiki ui --check` draws every component that has one on it, so a
view whose query fails is reported like a document's. The design links are left out while
designing (the canvas is not where one leaves to design something else).

## The browser side is ClojureScript

The client and the designer were first written as plain JavaScript and then ported
(the author's instruction). The sources are `libs/wiki/src/wiki/ui/`:

- `interact.cljc` — the interaction model as pure functions of data: the type lattice,
  the translator applicability test, the menu, the pointer documentation, a
  drill-down's path. Shared: `wiki.ui` walks the lattice with it on the server, the
  browser runs it on every hover and click, and it is tested on the JVM.
- `client.cljs` — showing a UI, hydration, the one listener, commands and effects,
  accepting an argument, redrawing what differs.
- `designer.cljs` — the designer as the browser shows it: its listeners, its canvas, its
  drawing. What its commands do is `working_copy.cljc` (*The designer's logic is portable*).
- `platform.clj` and `platform.cljs` (`co.fwoar.moldable.platform`) — **what the JVM and
  JavaScript do each in its own way, in one place** (the author's instruction): a URL's component
  written and read, JSON read, a number as JavaScript prints it, an instant's text, a
  character's code, where a pattern occurs. Two files that define the same names and give the
  same answers (`platform_test.cljc` holds both to one list), so the portable code asks for
  them without knowing its side and has no reader conditional but for what `catch` names.
- `dom.cljs` — DOM helpers, JSON over fetch as Clojure data, and the calls into the
  hand-written viewer (`drawArticle`, `NS.href`, …), each by a string so
  that advanced compilation cannot rename it.
- `force.cljs` — direct manipulation of a query the server drew: a force graph dragged, panned
  and zoomed (the layout's own forces, `views/layout`'s, run again while a node is held) and
  a table sorted again by its headings. It is what `dom/hydrate-view!` does where the
  application says nothing else, and it replaced the wiki's `graph.js` and its vendored
  d3-force (`ticket:bb09a1a9`, the author's instruction); it counts the simulations it starts and
  stops (`window.uiGraphSims()`, for the end-to-end test).
- **The framework as a library** (the author's instruction: "split out the UI framework as a library the
  wiki depends on: it should include the full moldable experience and the basic components
  (including the router, but it shouldn't force the wiki shape)"). It is being moved, a piece
  at a time, into `libs/moldable` (`co.fwoar.moldable.*`), which the wiki names in `deps.edn`
  by path.
  - **The seam** (the author's instruction: "a blend: we need some conventions that reflect the UI
    framework's own data needs (maybe routes should be in datalog for example) but we should
    be able to adapt to generic applications"). The framework has conventions for *its own*
    things, kept in the graph it is drawn over: the kinds of thing there are are entities
    (`:type/name`, `:type/isa`, `:type/when`), and each object's `:entity/isa` is derived from
    them. What an *object* is, it asks of the application: `co.fwoar.moldable.graph/adapt!`
    takes `:entid` (the entity a ref names), `:object?`, `:describe` (what an entity is called:
    `{:eid :ref :title :ns :exists}`) and `:primary-type`. It also takes `:href` (an object's
    address), `:colors` (the colour of a graph's node, by the `:ns` an object is described
    with) and `:link-attr` (the attribute by which objects link, drawn among a graph's nodes);
    the wiki gives those from `wiki.views`. The wiki's graph store is that host
    (`wiki.graph.core` calls `adapt!` once: an object is a node, found by its `:node/ref`).
  - **Moved so far**: `co.fwoar.moldable.graph` — what a query may call (the allow-list and
    `*granted*`), reading, running and shaping queries, the type lattice. `wiki.graph.core`
    keeps the store (transactions, building the db, the LLM layer, health) and names the
    framework's functions too, so its callers are unchanged; only `*granted*` is bound by its
    own name. `co.fwoar.moldable.views` — a result drawn as a table, a graph (with its
    force layout), a timeline or a tree, an entity as a link, a query block. `wiki.views`
    keeps what is the wiki's — a ref's address and label under its namespaces, the page's
    panel, what a search's hits show — and names the framework's functions too.
    `co.fwoar.moldable.ui` — reading, checking and drawing a document, composites, views as
    documents, the designer's editing commands, and the basic components (`:stack :row
    :section :heading :text :sidebar :main :rail :place :links :region :router :dialog :field :grid :edit :menu :table
    :graph :list :stat :value :input :button :choose :inspector :columns`).
    `co.fwoar.moldable.interact` — the applicability test. Leaf views and gadget/form controls
    register `{:prepare -> data, :html -> string}` (with `gadget-html`, `submit-form`, and
    `form-html` sharing one definition across HTML and native ports, including `:reply` and
    `:facts`), while intentional HTML-only components declare `:kind :island` and `ui --check`
    (`check-components`) rejects any other non-behaviour component lacking pane data. **Where this
    page says `wiki.ui/…`
    of the renderer (`register!`, `render`, `check`, `edit`, `vocabulary`, `view->doc`,
    `format-query`, `global-table` …) or `wiki.ui.interact/…`, the function is now the
    library's, under the same name.**
  - **What the wiki registers** (`wiki.ui`, loaded by the store and the browser's client):
    - *capabilities* — the set a component may `:needs` is a registry
      (`capability! need doc (fn [env] …)`); the framework has `:place` and `:inspect`, the
      wiki adds `:page`, `:markdown`, `:describe`, `:listing`, `:search`, `:models`;
    - *commands and effects* — `extend-table!` adds to the table every UI inherits (the
      notes', Ask's, search, the top bar's, reply, upload-files); the framework keeps slots, tabs,
      sorting, open/describe/explore/inspect, folding, scrolling and the routed `show-*`;
    - *components* — `:markdown`, `:contents`, `:scroll-observer`, the notes, backlinks, the
      graph panel, sources and folders, search results, Ask, the catalog, and the frame's
      wordmark, search box and buttons.
  - **The browser's side** is the library's too: `co.fwoar.moldable.client` (the command
    loop, presentations, menus, the long press, sheets for arguments, redrawing, `show`),
    `.designer`, `.sheet`, `.grid`, `.route` (the router), `.live` (live sources, the scroll
    observer, folds) and `.dom`. It reaches the page only through its **host**
    (`dom/host!`): the element a UI is shown in, the prefix its store answers at, an object's
    address, the window's title, what tidies before another address shows, what a graph's
    script does. The wiki sets the host in `wiki.ui.shell`, which also registers what its own
    effects do (`client/effect!` — notes, search, Ask, reply, upload-files, the routed `show-page`),
    what it adds to a drawing (`on-draw!`: typeset formulas), and holds what an address shows of the wiki (a page by its views, a search,
    a note). `wiki.ui.page`, `.edit` (the page editor), `.ask`, `.math` and `.local` stay the wiki's. **Where this page
    says `wiki.ui.client`, `.designer`, `.route`, `.grid`, `.sheet` or `.dom`, the namespace is
    now `co.fwoar.moldable.<same>`; `show-page`, `show-search` and `show-annotation` are
    `wiki.ui.shell`'s.**
  - **The store** is `co.fwoar.moldable.store` (JVM): the documents and composites in a
    directory, `page`, `accept`, `editor`, `applicable`, `draft`, `save!`, `listing`,
    `vocabulary`, and `check` (every document drawn as a test). The application says where
    the directory is (`configure!`) and hands a drawing what its capabilities read by binding
    `*given*`, which reaches a capability as `(:given env)`. `wiki.ui-store` is the wiki's
    part: `ui/` under the knowledge base's root, the request's `*text*`, `*listing*`,
    `*search*` and `*models*`, what the graph says of an entity for the designer, the model's
    proposals, and the `ui` command.
  - **The Datalog store is the framework's** (the author's instruction: "The data log store should be
    part of the UI framework"). `co.fwoar.moldable.graph` builds the graph from layers kept as
    JSON-shaped data: the schema (which describes itself, an entity per attribute), *base*
    transactions taken as they are, then *authored* files validated one by one (`prepare-tx`:
    an unknown attribute or one of a protected layer is dropped, a ref with no object is
    minted), and last each object's derived types (`build-db`, `derived-types`,
    `vocabulary`, `tx->edn`). The host says which attribute names an object in a lookup ref
    (`:ident`). `co.fwoar.moldable.api/graph-call` is what a client asks of a snapshot by name
    (`q`, `execute`, `cells` — the result as data for a port, an entity as its presentation —
    `pull` — filtering out `:attr/sensitive` / `:graph/sensitive` attributes, `describe`, `queryInputs`, `render`, and `options` — what a completing field offers for what is typed), an application adding its
    own. The wiki's `wiki.graph.core/build-db` is that store with the wiki's layers — the
    pipeline's transactions as the base, the LLM files as the authored layer, a minted node
    marked as not existing, messages naming `graph/schema.json` — and `wiki.graph.api` adds
    `meta`, `relations`, `checks` and `presets` (the explorer's examples). What extracts facts from pages (the pipeline), tabular
    records, the health checks and the LLM drafts stay the wiki's ([[graph-store]]).
  - **It runs without the wiki.** `libs/moldable/test/co/fwoar/moldable_test.clj` draws a
    document over a graph of people with attributes of its own (`:person/id`,
    `:person/knows`), told to the framework with `adapt!`; it is run from the library's
    directory, where no `wiki.*` namespace is on the classpath (the command is in
    `libs/moldable/deps.edn`). It is not among the wiki's own tests: the host is one per
    program, and the wiki's is the wiki.
  - **The framework by itself: a fresh project opens in the designer** (the author's instruction: "the
    UI code should open a fresh project to the designer full-page. Then we'll add an app
    wiring UI to set the root page and configure the app from within itself").
    `co.fwoar.moldable.app` serves a *project directory* — `ui/` (its documents and
    composites), optionally `ui/shell.edn` (its frame), `graph/schema.json`, and
    transactions under `graph/base/` and `graph/authored/` — through `handler`, a function of
    a request map to a response map, so any server runs it; `co.fwoar.moldable.run` starts
    http-kit on the loopback interface (`clojure -M:run DIR [PORT]` in `libs/moldable`).
    - **An empty directory is a project.** Its one page is the framework's frame
      (`resources/co/fwoar/moldable/app/shell.edn`: the `:router` with `/`, `/ui` and
      `/ui/<name>`, and the element a UI is put in), its script
      (`co.fwoar.moldable.boot`) and its styles. At `/`, a project with no UI is shown the
      **designer, on the whole page**, on a document called `main`; one that has a `main`
      shows it; any other shows the list. A project's own `ui/shell.edn` takes the frame's
      place — which is where the app-wiring UI will write the root page and the routes (not
      built yet).
    - **Its objects** are the framework's own convention where the application has none:
      an entity with an `:object/id`, called by its `:object/title`, of the type its
      `:object/type` names, linking by `:object/links` (`app/standalone!`).
    - **Access is by capability, as in the wiki** (the author's instruction: "we also need the capability
      system in the moldable UI"). The token machinery is the library's,
      `co.fwoar.moldable.cap` — macaroons: an identifier, caveats (`allow`, `ns`, `model`,
      `ref`, `before`, `note`, `mode`) and an HMAC chain, so a holder can narrow a token and
      nobody can widen one — parameterised by a *keeper*: `{:prefix :ops :secret :revoked}`.
      `wiki.cap` is now the wiki's keeper over it (its eleven operations, the `wk1_` prefix,
      `.wiki-secret`, `.wiki-revoked`); the wiki's tokens and their checks are unchanged.
      - The framework's own application (`co.fwoar.moldable.app`) has four operations: `read`
        (UIs, the graph, the models there are), `ask` (a model; the `model` caveat says
        which), `edit` (import, schema, facts) and `design` (save a UI). Each request needs
        one (`app/operation`); the page and its script are anyone's, so there is something to
        sign in from. A request with no token may only `read` (`--anonymous OPS|none`);
        `--no-auth` turns checking off.
      - The project's keeper keeps its secret in `.moldable-secret` (made on first use,
        readable by its owner only; or `$MOLDABLE_SECRET` from the environment the entry
        point passes) and revocations in `.moldable-revoked`. Neither is served. **A project
        kept in git should ignore `.moldable-secret`.**
      - Tokens: `clojure -M:run DIR cap mint|attenuate|inspect|revoke …` (the wiki's `cap`
        command's options). Sign in by opening `http://127.0.0.1:PORT/#cap=<token>`: the
        fragment is sent to no server; the page trades it for an HttpOnly session cookie
        (`POST /api/session`) and takes it out of the address. `DELETE /api/session` signs out.
        The server prints how to do this when it starts — never a token.
      - An empty project opens in the designer only for a session that may `design`; anyone
        else is told how to sign in. The designer's Save and Ask follow the session's
        operations, as in the wiki.
    - **A model**, when the environment it is started in has a provider's key
      (`ANTHROPIC_API_KEY`): the designer's Ask and a view's explain, each with its model
      picker ([[plugins]], the author's instruction); without one Ask is disabled.
    - **The designer's Dig pane** works there too (the author's instruction: it said "unknown endpoint"):
      what the graph says of one object is the library's (`co.fwoar.moldable.store/attributes`,
      once the wiki's), answered at `POST <api>/ui-attributes` as a `read`. Every address the
      framework's client asks for is now answered by the framework's own application.
    - **Instructions, ideas, and something to read first** (the author's instruction: "more user friendly
      instructions … and ideas … READMEs and some tutorial content").
      - *In the page*: a **Guide** (`/ui/guide`, a document of the framework's own
        application only — `builtin/guide`, not among the documents the wiki inherits; linked
        last in the bar): five steps to a first screen, ideas of what to make, and what to do
        when something looks wrong. A new screen's starter text says what to do next, and the
        notice an unsigned visitor gets on an empty project points at the Guide.
      - *In the repositories*: each library has a `README.md` — `libs/peg` (the expressions,
        a rule that names itself), `libs/markdown` (text to HTML, GitHub's dialect, a
        construct of one's own: `==highlight==`, run as written) and `libs/moldable` (trying
        it, the screens, the idea in one page, a project's layout, importing, capabilities,
        models, plugins, the namespaces). Their examples were run before they were written
        down.
      - *A tutorial*, `libs/moldable/docs/tutorial.md`, with screenshots
        (`docs/images/`): from an empty directory to a screen of a calendar's concerts — the
        calendar reader as a plugin, the import form, Browse, a first screen in the designer,
        the whole document read piece by piece, a card for a concert that the inspector finds
        by type, and following links in the inspector. The finished files are
        `libs/moldable/examples/concerts/`. The screenshots were taken by driving headless
        Chrome over a scratch project that imported the operator's concert feed (1088
        events: 177 composers, 205 venues, 51 cities, 222 ensembles, 11 eras); the feed's
        address and its data are not in the repository, only the pictures.
      - *What making it turned up, and fixed*: a column of dates and times may have all-day
        dates among them (`datetime` keeps such a one as its date); what an inspector shows
        inside a window-filling stack is laid out as it would be anywhere (the fill's rules
        had squeezed a card's views to nothing); a panel's heading calls a chosen object by
        its title, not its ref.
    - **The designer's State pane says what its parts are, and a slot takes an id typed
      plainly** (the author's instruction: "I also can't figure out this bit" — `composer:mozart` typed
      for a slot gave "no results"). A slot's value was read as EDN and nothing else, so an
      id typed without quotes became a symbol that names no object. `set-slot` now reads EDN
      where it is written as EDN (a string in quotes, a number, a keyword, a vector, `nil`,
      `true`) and takes anything else as the text typed, which is how a person says an
      object. The pane now says in words what a slot is (and that the value is what the
      screen *starts* with), what a command and a translator are, and that types are rarely
      needed — above the shapes it used to give alone.
    - **The router has a server side** (the author's instruction: "the router component needs a server
      side part so that updates in the UI also update the server routing"). Reading the
      route table is portable, `co.fwoar.moldable.routes` (`compile-routes`, `match`,
      `path-for`, `of-document`; the browser's `co.fwoar.moldable.route` now only runs
      commands and keeps the address), and `co.fwoar.moldable.store/route` answers what an
      address is for from the frame's `:router` **as the frame is saved** — so a route added
      or changed in the designer is the server's from the next request, with no restart and
      nothing else to edit.
      - *The framework's own application*: an address the table has no command for is
        answered 404 (the page still comes, to say so and to leave by).
      - *The wiki* (`wiki.server/render-shell`): the page the server draws for an address is
        the one its route says — what `show-page`'s pattern caught, or the argument its row
        fixes (`["/about" "show-page" {:page "about-us"}]` draws that page at `/about`, whole,
        before any script) — and an address whose command is something else gets the frame
        alone, with no page looked for by that name. Before, every address was taken for a
        page's ref whatever the table said.
      - Rows are tried in order, on both sides: a route listed after `/{page*}`, which
        catches everything, is never reached.
    - **An input may be optional** (the author's instruction). A source waits until every slot among
      its inputs holds something; `[:optional [:state :venue]]` does not make it wait — the
      query is given `nil` while the slot is empty and says what that means itself:
      `[(nil? ?chosen) ?none] [(= ?v ?chosen) ?same] [(or ?none ?same)]` is "that venue, or
      any while none is chosen". Each test's result is bound and the two combined, because an
      `or` or `or-join` whose branches are only tests is read differently by the engines:
      datascript filters by it, Datahike drops an `or-join`'s tests without an error (every
      row comes back) and fails on a plain `or`'s (`ticket:65dab61e`, datahike-trial). So
      **every branch of an `or` or `or-join` in a document's query binds by a pattern or a
      rule**, and `ui --check` reports one that does not; the designer's prompt teaches the
      same form.
      Once the slot is filled the view's heading shows it, with its ✕, as for any input.
    - **One query, one relation** (the author's instruction). The first concert card joined a concert's
      composers and its eras in one query, which pairs every composer with every era: the
      feed gives a concert two lists and does not say which composer is of which era. The
      card now shows two lists. The relation can be partly recovered — a concert with one
      composer and one era says that composer's era (`not-join` on both) — but in this feed
      that settles 60 of the 177 composers, and 330 concerts name no composer and 305 no era:
      as the operator said, "the data source might not actually be good enough to
      disambiguate this". The tutorial says so, and that the fix is upstream (the feed, a
      small file of composers and eras, or facts by hand).
    - **A drawn graph is draggable** by the framework's own script (`co.fwoar.moldable.force`,
      which took the place of the wiki's `graph.js`, `ticket:bb09a1a9`).
    - **Built files**: `scripts/build-moldable.sh` compiles the script (shadow build
      `:moldable`, about a quarter of the viewer's bundle) and writes the stylesheet — the
      library's `app/base.css`, then the wiki's `libs/wiki/resources/viewer/graph.css` and `libs/wiki/resources/viewer/ui.css`, which
      are still kept with the viewer — into `libs/moldable/resources/…/public/`, committed and
      stamped (`check-links` reports a stale one).
    - Tests: `co.fwoar.moldable-app-test` (the handler on a temporary directory), run by
      itself from the library's directory.
  - **Plugins and model providers are the framework's** (the author's instruction; [[plugins]]).
    `co.fwoar.moldable.plugin` loads a directory's plugins at run time — `.clj` in the server,
    `.cljs` in the browser, `.cljc` in both — and keeps the registry that says who owns what;
    a browser plugin is compiled as a bundle of its own (`co.fwoar.moldable.build`, with
    shadow-cljs, where the application is built — nothing is compiled where it is deployed;
    the author's instruction, the author's instruction) and meets the page at one interface, `window.moldable`
    (`co.fwoar.moldable.plugins`; `co.fwoar.moldable.plugin.api` for a plugin in
    ClojureScript);
    `co.fwoar.moldable.models` is the registry of model providers and the dispatch to them,
    and `co.fwoar.moldable.openai` the OpenAI-style protocol for the providers that speak it.
    A project served by itself loads `<project>/plugins/` the same way.
  - **Markdown is the framework's** (the author's instruction: "Moldable should depend on markdown for the
    markdown component"). The `:markdown` component is the library's: it draws the text an
    object's ref names (`:object`, through the `:page` capability) or a piece of text given as
    it is (`:text`, through `:markdown`) — and, with no object, the values a `:source` reads,
    each a block of its own after any `:text` (the author's instruction) — and is a data source of its headings, its sections
    and what is marked in it. The library's own capabilities read an object's text from
    whoever draws (`render`'s `:text`) and draw it with `co.fwoar.markdown` in GitHub's
    dialect, a heading's id its slug. The wiki registers both capabilities again with its
    dialect — wikilinks, annotation marks (each with its note's kind), footnotes, sources drawn
    by the page — and uses the same component. In a project served by itself an object's text
    is its `:object/text`.
  - **Importing data** (the author's instruction: "There should be a way to import data. We probably should
    bundle JSON and CSV support and a basic UI for mapping to facts … it should drop it
    verbatim somewhere so that I can just replace the CSV file with a new version to update
    the data").
    - *The engine* is `co.fwoar.moldable.import`: a table read from CSV or from JSON (an array
      of objects, or the first such array in an object; a nested value is kept as its JSON),
      and a **mapping** — the format the wiki's tabular records have always had — that says
      how rows become entities: a namespace that is the type, an id and a title filled from
      columns, each attribute a column read as text, a number, a truth value or a date, or a
      reference to another entity. What an entity is *written as* is the application's (its
      `shape`: the attribute that names it, what every entity of a type is given). `suggest`
      proposes a mapping for a table nobody has mapped: the type from the file's name, the id
      a column whose values are all present and all different, each column read as what its
      values all are. The wiki's `wiki.graph.records` is now this engine with the wiki's shape,
      and so reads `.json` tables too; its transactions came out byte for byte the same.
    - *The files*: in a project served by itself a file to import is **kept as it was given**,
      `data/<name>.csv` or `.json`, and its mapping is `graph/imports/<name>.json`. The graph
      is built from both whenever either changes, so **putting a newer file in the old one's
      place — by uploading it again under the same name, or copying it there — is all it takes
      to bring the data up to date**; nothing imported is stored anywhere else. Attributes a
      mapping asserts are added to the schema with it.
    - *The UI* is a document the application comes with, `/ui/import` (a project's own
      `ui/import.edn` takes its place), made of one component, `:import`: a gadget that takes
      a file and, for the file its slot holds, the suggested mapping to correct — what a row
      is, which column names it, which is its title, and for each column whether to keep it,
      its attribute and how to read it — and a button that imports. (**For a port it is
      data, not HTML** — `ticket:2240f78f`, the author's instruction: the component is made of one
      model, `:prepare`, which its HTML and its pane are both drawn from. The pane has
      `"choose"`, a gadget of class `file-chooser`; for a file held, `"file"`, `"count"`,
      `"head"` — the three fields saying what a row is, named by and called by — `"columns"`,
      one `{"column" "sample" "fields"}` for each column of the file with its five fields,
      and `"send"`, the button of a form (`co.fwoar.moldable.ui/form`, the fields under the
      live names `form:import/<field>`); `"missing"` for a file that is not there, and
      `"unsupported"` where nothing reads files — the core on a device. The HTML is what it
      was, byte for byte.) Two kinds of gadget were
      added for it, both in the one listener: one that **takes a file** (`data-file-command`:
      the file is given to the store, `POST <api>/import-file`, and its command is issued with
      the name it was kept under) and one that **sends a form** (`data-form-command`: its
      command, with what the fields of the box it is in hold as the last argument). (A
      component whose drawing follows the state once had to mark itself `ui-part` to be
      drawn again; every drawing is now compared whole, and the mark does nothing.)
    - Checked in a browser (`libs/moldable/test/run-browser.sh`): a file chosen, its mapping
      corrected, imported, and its rows found by a query.
    - **The mapping is the schema, loaded in one go** (the author's instruction: the schema screen
      "doesn't really give us a convenient way to load this in one go"). Importing never
      needed the Schema screen — each attribute a mapping names is declared with it — but the
      form could only make values. Each column is now read as a value (`string`, `long`,
      `double`, `bool`, `date`, `datetime`: ISO text, seconds and all) **or as a link**: an
      object of a type of its own (the "a link to a" field), one made of each name met and
      called by it, so a venue two rows name is one venue. **Several** says the cell holds
      several values — the composers of a concert — and the attribute then has many
      (`:db.cardinality/many`), of values or of links. In a mapping file this is `"each":
      "Column"` on an attribute's spec or on an entity (with `"sep": ","` to split a
      comma-separated cell). A cell of several values holds them joined by
      `co.fwoar.moldable.import/many-sep`; read as one value it is a list in words. Every
      imported object is named before any is written in full, so one may point at another the
      same file makes. `suggest` proposes: a column some row has several names in is several
      links; an extension column (`X-CONCERT-VENUE`) is named without what they all begin
      with (`venue`); a `UID` names a row and a `SUMMARY` is what it is called; what says only
      how a file was made (`DTSTAMP`, `SEQUENCE`, `TRANSP`) is not kept unless ticked.
    - **A kind of file is a reader a plugin registers** (the author's instruction: "a plugin I could drop
      into my directory … deps.edn to pull in the ical4j library"). The framework reads CSV
      and JSON; `co.fwoar.moldable.import/reader!` adds an extension: `{:read (fn [text]) ->
      {:columns […] :rows [[[column text] …] …]}}`. The calendar reader is the example,
      `libs/moldable/examples/plugins/ical.clj`, on ical4j: copied into a project's
      `plugins/`, with `org.mnode.ical4j/ical4j {:mvn/version "4.5.0"}` in the project's
      `deps.edn`, the Import screen takes an `.ics` — a row for each event, a column for each
      property (and `DTSTART.TZID` for a parameter), times in ISO, a repeated property
      (`X-CONCERT-COMPOSER`) or a list (`CATEGORIES`) one cell of several values. Tried on a
      concert feed's event: one concert, three composers, two eras, a venue and a city, the
      schema declared by the one form.
    - **A project is given what it takes to run it** (the author's instruction: "initialized with a
      deps.edn … -M alias already setup"). The first time a directory is served, the runner
      writes a `deps.edn` — the framework as it is being run (the commit of its repository,
      read from where the clojure CLI keeps a git library, or the checkout's path), a `:run`
      alias, and the place for what plugins need — and a `.gitignore` keeping
      `.moldable-secret` out of a repository; neither is written over one that is there. From
      then on, in that directory: `clojure -M:run`, `clojure -M:run 8800`, `clojure -M:run cap
      mint`.
    - *Not there*: several kinds of entity that share a row's columns (a venue's address,
      which is the venue's and not the concert's) can be written in a mapping file but not
      made in the form; the wiki's own viewer has no import page (its records are mapped by
      files, as before).
  - **Editing the schema and the facts** (the author's instruction: "a UI to manipulate the datascript
    schema directly and assert/retract facts"). Two more documents come with a project served
    by itself, each of one component:
    - `/ui/schema` (`:schema`): the graph's attributes — what each holds (a value or an
      object), one or many, whether it names its object, its layer, what it says — a form to
      add or change one, and a ✕ on those the project added. It writes
      `graph/schema.json`; an import's attributes show too, but come with its mapping.
      **A whole kind of object is declared at once** (the author's instruction: "a way to declare a whole
      object worth of attributes at once: adding the VEVENT attributes to the schema one at a
      time is a pain"). A second form on the screen takes what each one is (`concert`) and a
      box of text, and writes every attribute in one step (`POST <api>/schema` with
      `declare`; the command `schema-declare`; `app/declare-kind!`). The text is either
      - *the attributes, a line each*: a name (`start`); `name -> type` where it is a link to
        another object (`venue -> venue`); `*` after the name where there are several
        (`composer* -> composer`); ` — ` and what it says. An attribute is `:<type>/<name>`
        unless the name says its own kind (`show/billing`); or
      - *an example of one*: a JSON object, or the lines of a calendar event (`NAME:value`,
        `BEGIN`/`END` left out). Its attributes are then what importing such a thing would
        propose (`import/suggest`): extension names without what they all begin with, several
        where the example has several, a link where it lists names — less what names it
        (`UID`, an `id`) and what says only how it was made (`DTSTAMP`, `TRANSP`).
      Declaring again replaces; each attribute has its ✕. The kind itself is declared too (a
      transaction under `graph/authored/`). An example cannot say that a single name is a
      thing (a venue): write that line as a link, or use the list.
    - `/ui/facts` (`:facts`): name an object (one there is, or a new one) to see what the
      graph says of it; assert a fact (an attribute of the schema, a value read as a number or
      a truth value where it reads as one, a reference where the attribute holds an object) or
      retract one with its ✕. What is derived is shown and not retracted.
    - **A change is a file**, as everything the graph is built from is: each assertion and
      each retraction is one more transaction under `graph/authored/`, numbered after the
      last (`0007-assert.json`, `0008-retract.json`), so what was said is kept in the order it
      was said and can be read, edited or removed by hand. A retraction of an imported fact
      holds as long as the import still asserts it.
    - The commands are in the table every UI has (`schema-set`, `schema-remove`,
      `fact-assert`, `fact-retract`), their gadgets the form and command gadgets already there,
      and what there is to show comes through two capabilities (`:schema`, `:facts`) that the
      application answers — so another application can give the same components its own store.
    - **A view changes the object it presents** (`ticket:01b79c6b`; the author's instruction,
      the author's instruction, the author's instruction, the author's instruction). Asserting and retracting
      above are an editor's tools: they name any object and any attribute. A view's own
      write is narrower — **one attribute of the object it presents, from the value the
      view saw to another** — and is the `change` command, in the table every UI has:
      `[:change object attribute from to]` (`nil` for no value). A button gives all four,
      and an argument written `[:state slot]` (in a view, `[:prop :object]`) is what the
      slot holds when the button is drawn:

      ```edn
      [:button {:command [:change [:prop :object] ":ticket/status" "open" "doing"]
                :label "Start"}]
      ```

      It is compare-and-set: the change is refused (409, and the view says so) when the
      object no longer holds `from`, so two people moving the same thing cannot both
      succeed and a button that does not apply fails instead of doing something else.
      - **The request** is `POST <store>/change` with the header `Moldable-Scope: <the
        object's id>` and the body `{"attr", "old", "new"}`. It names no entity and carries
        no transaction: the entity is the scope's, and nothing a body says of another
        object is read.
      - **The token is narrowed to the object before it is asked anything**
        (`co.fwoar.moldable.change/narrow`, `permitted?`): the server appends the caveats
        `allow <operation>` and `ref <scope>` to the token the request carried and consults
        only the result. Caveats only restrict, so the narrowed token allows nothing the
        request's did not; a token limited to another object fails, and a change with no
        scope is refused. The narrowing is done by the server because a session cookie
        cannot be read by the page — and no token is ever written into a drawing, where a
        share's mirror, a saved document or a cached pane tree would keep it. The scope is
        the caller's to choose: this keeps a view from writing beyond its object, and is
        not a defence against hostile code in the page.
      - **What may change** (`co.fwoar.moldable.change/checked`): an attribute the schema
        marks `":graph/writable": true` (the attribute's entity then has `:attr/writable`),
        never an identity, a component or a derived one, and not yet a reference or a
        many-valued one; plain values; one of the attribute's `:graph/values` where it
        declares them. The change is then laid over the graph without being written, and
        what it would alter is compared with what was asked — the object's one attribute
        and nothing else — before the application's writer is called.
      - **The application writes it.** The framework's own application writes one more
        transaction file (`0009-change.json`), one change at a time; its operation is
        `edit`, and its schema editor marks an attribute writable (`"writable": true`).
        The wiki's writer is by kind of object (`wiki.change/writer!`): a ticket's status is
        written to its file by `wiki.tickets/change!`, which compares once more under the
        tickets' lock and sets what follows (the day started or closed, who has it); its
        operation is `change`, its route `POST /api/change`, and the graph is waited for so
        the view is drawn again with the new state ([[tickets]], [[clojure-backend]]).
      - **A menu that changes it** (the author's instruction). A `:menu` given a `:command` acts instead of
        holding its choice: it begins on the value its `:current` source holds, and choosing
        another runs the command with that value and then the choice —
        `[:change object attribute]` becomes `[:change object attribute current chosen]`.
        What it offers is a source like any menu's; the values an attribute may hold are
        in the graph for it (`:attr/values` on the attribute's entity, from the schema's
        `:graph/values`):

        ```edn
        :statuses {:query [:find ?v :where [?a :attr/ident :ticket/status] [?a :attr/values ?v]]}
        :status   {:query [:find ?v :in $ ?x :where [?x :ticket/status ?v]] :inputs :prop :object}

        [:menu {:source :statuses :current :status
                :command [:change [:prop :object] ":ticket/status"] :label "Status"}]
        ```

        The value held now is the one shown, so it cannot be chosen again; holding none,
        the menu begins on "—". The designer's model is told of all this: its prompt has a
        section on changing the object a view shows, and the schema it is given marks each
        writable attribute and lists its values (`co.fwoar.moldable.prompt/schema-text`) —
        asked for a status menu before that, it invented a `:ui/types` entry, which a view
        cannot have.
      - **Moves declared in the schema, and a gadget that offers the ones that apply**
        (`ticket:e55c0e87`, the author's instruction). An
        attribute may say which value follows which — its *moves* — beside its values:

        ```json
        ":ticket/status": {":graph/writable": true,
                           ":graph/values": ["open", "doing", "done", "dropped"],
                           ":graph/moves": [
          {"from": "open", "to": "doing", "label": "Start", "asks": ":ticket/assignee"},
          {"from": ["open", "doing"], "to": "done", "label": "Done", "asks": ":ticket/outcome"},
          {"from": "doing", "to": "open", "label": "Give back"},
          {"from": ["done", "dropped"], "to": "open", "label": "Reopen"}]}
        ```

        A move goes `from` one value (or each of a list) `to` another; `label` is what its
        control says (else the value it goes to), `doc` what it does, and `asks` the
        attribute it asks a value of, where it needs one (closing a ticket as done says what
        was done).
        - **The moves are entities of the graph**, as the schema's attributes are: the
          snapshot asserts one per value a move goes from (`co.fwoar.moldable.graph/moves`,
          `load-base!`), named `move:<attribute>/<from>/<to>`, of the type `move-def`, with
          `:move/attribute` and `:move/asks` (keywords, as `:attr/ident` names an
          attribute), `:move/from`, `:move/to`, `:move/label`, `:move/doc` and `:move/order`
          (its place in the schema's list). Their vocabulary is the schema's meta layer; a
          store follows a change to them as it follows the attributes' entities
          (`wiki.graph.migrate`).
        - **The server holds a change to them**: where an attribute declares moves, a
          `change` that is none of them is refused (400, saying its moves), and one whose move
          asks for a value must be given it — the body's `with`, `{"attr", "old", "new",
          "with": {":ticket/outcome": "…"}}` — and nothing else may come with a change. The
          value asked for is set with the move, whatever the object held of it, and is laid
          over the graph and compared with the rest (`co.fwoar.moldable.change/checked`);
          the attribute it names need not be writable, since the move is what allows it.
          The writer is given it as `:with`.
        - **The gadget** is the framework's composite `object-moves` (a built-in view, by
          tag, `[:object-moves {:object [:prop :object]}]`): its one source asks the graph
          which moves go from what the object holds now, for any attribute of it that
          declares them, and its code component `:moves` draws a button for each, in the
          schema's order. Nothing in either names an attribute or a type: what an
          attribute's moves are is read from the graph. A move that does not apply is not
          offered — it is not in what the source finds — so every port, drawing what the
          core draws from the same query, offers the same ones, and no script hides or
          disables any. A move that asks for nothing is a button naming `[:change object
          attribute from to]`; one that asks names the framework's `move` command,
          `[:move object attribute from to asks]`, and says so (`Done…`): the value it
          lacks is asked for in a sheet — the framework's `move-values`, which `:accepts`
          `move`: what the move does, as the schema says (its label and `doc`, asked of the
          graph from what the object holds and where the move goes), over one field
          labelled with the attribute it asks a value of — and the command's effect is `[:change object attribute from to asks
          value]` (the `change` effect takes four arguments or six). A port is given the
          `:moves` pane with a button's pane for each child: the SwiftUI port draws them side
          by side (`MovesPane`), and its `change` effect sends `with` as the browser does.
        - **Or a menu of them** (`ticket:761c71d4`, the author's instruction): given `:control
          "menu"` (and a `:label`), `object-moves` draws, for each attribute, a menu in place
          of the buttons — buttons stay the default, so `ticket-card` is as it was. It
          begins on what the object holds (an option that runs nothing) and offers the
          moves from it, labelled as their buttons are; each option's value is the command
          its button would name, as JSON, and the menu's command is the framework's
          `run-chosen` (`:runs :command`). Every port runs the command chosen in its
          place — `co.fwoar.moldable.interact/chosen`, asked first by the browser's
          `run-command!` and by the native core's `loop/run` (and `loop/accepted`, so a
          sheet's values go to the command chosen, not the menu's) — so a move that asks
          for a value asks in `move-values`' sheet, and one that asks nothing changes at
          once. The menu is an `option-pane` gadget, which every port already draws (in
          SwiftUI, a `Picker` drawn from the gadget's value, so it stays on what is held
          by itself); in the browser it says `data-holds`, and once its command has run —
          done, or its sheet cancelled — it is put back on the option it was drawn with.
          Since the menu's command is `run-chosen`, which needs no operation, a session
          that may not change anything is not drawn it disabled: the move chosen is
          refused when it is run.
        - **Which operation**: the framework's `change` and `move` name none (its keeper's is
          `edit`, asked of the narrowed token); the wiki says them again with `:ops
          ["change"]`, so a session that may not change anything is drawn them disabled.
        - **The ticket's view uses it**: `ticket-card` shows the moves of the ticket's status
          under its brief — *Start…*, *Done…*, *Drop…* on an open ticket, *Done…*, *Drop…*,
          *Give back* on one being done, *Reopen* on a closed one — in place of the program
          board's six hand-written buttons and commands; this knowledge base's own board
          offers them in its `subticket-view`, whose Status menu is the moves drawn as a
          menu (above) — for a while it had the buttons in place of its menu of the
          statuses, which the operator had not asked for (the author's instruction) — and the
          commands that started, closed and dropped a ticket, and their sheets, are gone
          ([[tickets]]). (The effects they named, and their routes, stay while WikiKit
          registers them.)
        - **Not yet**: a command enabled only when it applies (`ticket:30ff648a`) would let a
          stale move be drawn disabled rather than refused; a `:when` answered per object
          cannot say which of one command's several moves applies.
    - **On storage** (the same message asked whether the database is persisted or bridged to
      other stores): the files are the store, and the datascript database is rebuilt from them
      — in memory, a cache. datascript can also persist itself (its `datascript.storage`
      protocol writes its index to a key-value store, for which there are SQL backends), and a
      query can be given other collections of tuples as extra sources beside the database; it
      has no way to treat an external table as facts without reading it in. Neither is used
      here yet.
    - Checked in a browser: an attribute added, a fact asserted and retracted.
  - **The screens are connected, and the graph can be browsed** (the author's instruction: "finish the meta
    UI for moldable: connect these various screens together and give some more tools to
    actually browse"). A project served by itself now has:
    - *links between its screens*, in the frame it comes with: Home, UIs, Browse, Query,
      Facts, Schema, Import — a `:links` component that follows the router, so the screen
      being shown is marked (the router's live data gained a row keyed `ui:<name>` for the UI
      being shown). The designer and every UI are under it; at the end of that line is
      the toolbar (`:toolbar`: the commands in force that name a toolbar group, the
      palette's last — `ticket:35f4673b`), in place of a *Commands…* button of its own;
    - **Browse** (`/ui/browse`): the types there are with how many of each, the objects of the
      type clicked, the attributes in use, and the objects with no type — a document of
      tables, a type's name presented as something to click;
    - **the inspector** (`/ui/inspect?path=<id>|<id>…`), where a click on any object leads —
      **the one of many columns, as the wiki's is** (the author's instruction: "We should have the
      multi-column inspector from the wiki: it's a core part of the moldable paradigm"): each
      object of the path in a pane, shown through every view that presents its type, one tab
      each; a click on an object in a pane opens it in the next pane to the right, and a
      pane's ✕ closes it and what it led to. It starts from a menu of the typed objects or
      from a query typed in. So that a pane always has something to show, the application
      comes with two views of any object (composite components, as a project's own are):
      *Facts* — what the graph says of it, to assert and retract in the pane, with what it
      points at and what points at it — and *Text*, where it has one. A view a project makes
      for a type is one more tab; "+ view" in a pane starts one on the object in hand, and
      "✎ design this view" opens a view — the application's own included — in the designer,
      to be saved as the project's;
    - **Query** (`/ui/query`): a Datalog query written in a box and run, its answer a table;
      the query is in the address, so one can be linked to. The component (`:query`) is handed
      the ability to run the text it is given (a capability of the same name) and starts no
      query otherwise; a query that cannot be read or run says so where its answer would be.
      A view's "open in explorer" leads here with the view's query written out (the host's
      `:explorer-href`; in the wiki it leads to `/graph`, the UI document `graph`, whose
      `:query` is given the slots for its views and the application's example queries, the
      capability `:query-presets` — `ticket:bb09a1a9`, the author's instruction).
    All are documents the application comes with (`resources/co/fwoar/moldable/app/ui/`),
    made of the framework's own components: a project's document of the same name takes one's
    place, and "✎ design" on any of them opens it in the designer and saves it as the
    project's own. Checked in a browser: the links and their mark, a type clicked, an object
    opened, a query run.
  - **The wiki inherits the framework's screens** (the author's instruction: "The wiki should inherit all
    these meta views from the library unless they overlap with views already defined in the
    wiki"). The documents and views the framework comes with are a named set
    (`co.fwoar.moldable.builtin`) that any application gives its store; the wiki's store has
    them, so `/ui/browse`, `/ui/query`, `/ui/schema`, `/ui/import` and `/ui/moldable` are
    there, listed among its UIs. Where they overlap, the wiki's stands:
    - a **document** of the wiki's with the same name takes the framework's place — its own
      `inspect` (the inspector) and `facts` (the facts' page);
    - a **view** takes a framework view's place when it has the same tag, *or presents the
      same type under the same title*: the wiki's `entity-facts` is the Facts tab, so the
      framework's is not a second one.
    They are written with what any graph the framework is drawn over has — an object's types
    (`:entity/isa`), the schema's attributes as entities — so *Browse* shows the wiki's
    types and objects as it is. What edits is read-only here: *Schema* lists the attributes
    (the sensitive ones left out) with no form, since the schema is `graph/schema.json` and
    is changed with the code; *Import* says data is not imported this way (the wiki's
    tabular records are mapped by files). The capabilities' answers say whether they may be
    edited (`"editable"`), and the server and the browser's renderer give the same one.
    (The framework's component that edits an object's facts is `:facts-of`: the wiki already
    had a `:facts` of its own.)
  - **The UI itself is in the graph** (the author's instruction: "there should be graph elements
    corresponding to the moldable UI itself: views, attributes, etc. are all objects that
    should be queryable"). `co.fwoar.moldable.meta` describes what the UI is made of as
    entities — every **document**, **view**, **component**, **command** and **capability** —
    with full presentation identity and deep attributes in `graph/schema.json` and `graph/types.json`
    (`ticket:365a533d`, the author's instruction): `:moldable/ident` (`document:catalog`, `view:entity-facts`,
    `component:table`, `command:open`, `capability:page`), `:moldable/kind`, `/name`,
    `/title`, `/doc`, `/component-kind`, `/presents` (the type a view shows), `/when`, `/builtin`,
    the nested `:moldable/prop`, `:moldable/provides`, `:moldable/slot`, `:moldable/source`,
    `:moldable/arg`, `:moldable/effect`, `:moldable/translator` entities, and
    `:moldable/uses` / `:moldable/needs` (and, for the list of UIs, `:moldable/exemplifies`,
    `:moldable/address` and `:moldable/required`: `ticket:2a221e57`). Schema attributes (`attr:<ns>/<name>`, type `attribute-def`),
    declared types (`type:<name>`, type `type-def`), transactions (`tx:<eid>`, type `transaction`),
    and UI entities (`ui-document`, `ui-view`, `ui-component`, `ui-command`, `ui-capability` under
    `moldable` -> `entity`) carry first-class presentation identity (`co.fwoar.moldable.graph/build-db`,
    `wiki.ui-store`), with five built-in inspector views (`document-card`, `view-card`,
    `component-card`, `command-card`, `tx-card`). So:

    ```datalog
    [:find ?doc ?component
     :where [?d :moldable/kind "document"] [?d :moldable/uses ?c]
            [?d :moldable/name ?doc] [?c :moldable/name ?component]]
    ```

    In the wiki they are a transaction of the pipeline ("moldable UIs"; the attributes are
    in `graph/schema.json`, layer `pipeline`), entities beside the nodes as types and
    attributes are, called by their title where they are drawn. In a project served by
    itself they are objects like any other (`ui-document`, `ui-view`, `ui-component`,
    `ui-command`, `ui-capability`, `attribute-def`, `type-def`, `transaction`), so they are
    in Browse and open in the inspector. The screen
    **`/ui/moldable`** shows them: the documents, the views and the type each presents, the
    components and what they need, and a graph of what is made of what. Likewise, browser
    `describe` (`[:describe object]`) renders the built-in `describe.edn` document in the
    modal `#ui-sheet` dialog via `dom/draw!`, and `entity-facts` / `object-facts` exclude
    `:attr/sensitive` attributes (`ticket:a7f8894a`).
  - **The framework's screens work by reflection** (the author's instruction: "browse should discover
    attributes from the app that's actually being used … These meta-UIs should work by
    reflection to adapt to the way the framework is used"). None of them names an attribute
    of any application; each asks the graph what is there:
    - *Browse* discovers a type's attributes from the data — which attributes the objects of
      the type you click actually carry, and how many of them — and, for the attribute you
      click, what each object holds: a value, or another object (which of the two is asked of
      the schema, whose attributes are entities). Sensitive attributes are left out by the
      same join. The types themselves are whatever `:entity/isa` holds.
    - *The inspector* starts from any object with a type; its *Facts* view finds what an
      object points at and what points at it through the attributes the schema says hold an
      object; its *Text* view applies where the object holds something for **the attribute
      whose role is text**.
    - **An attribute's role** is new: a schema may say what an application uses an attribute
      for (`":graph/role"`: `id`, `title`, `type`, `text`, `link`), and the graph records it on
      the attribute's entity (`:attr/role`) where the schema has that attribute. The project
      served by itself marks its own five; the text an object's `:markdown` draws is found by
      that role, not by name.
    - *Schema*, *Facts* and *Import* show what the application answers through their
      capabilities (and whether it may be edited); *Moldable* reads the UI's own entities.
    What is still fixed, in a project served by itself: that an object is an entity with an
    `:object/id` (how a ref finds it, how an import writes it). Its title, type and links are
    marked by role but still read by name in that host.
  - **Layout: long lists, and a screen that fits the window** (the author's instruction: "we should be able
    to constrain the stack to screen height and force some of the lists to scroll … refine
    the default structural components to make good layout more automatic").
    - *By default, a view never grows without end.* A table's or a list's box is at most so
      tall (`--ui-view-max`, 28rem) and scrolls inside itself, its headings staying in
      place; a table is as wide as its box. So a long result no longer pushes what is under
      it off the page, in any document, with nothing asked for.
    - *A stack may fill the window*: `[:stack {:fill true} …]` is as tall as the window has
      room for below where it starts. Its rows share that height — a row's `:grow` is its
      share — their cells are as tall as the row, and a table or a list in a cell takes the
      cell's height and scrolls in its own box; what is not a row (a line of text, a value)
      keeps its own height. In a narrow box the rows stack again and the screen is a page
      that scrolls. The height is a style the script sets (`--ui-fill-height`, from where the
      stack starts to the window's foot, again when the window is resized); before it runs
      the stack has a fair height of its own.
    - *A long table's rows come as it is scrolled.* A table is drawn with its first 500 rows
      and a line saying how many there are (`data-shown`, `data-total`); when its box is
      scrolled near the end the client asks for the next rows in the order it is sorted
      (`GET <api>/graph?fn=render` with `offset`) and adds them, until it has them all. This
      is loading on demand, not a virtual list: rows once added stay in the page.
    - *Every view is a panel, and it is the panel that lines things up* (the author's instruction: "do
      some design here so that the components involved make it hard to get sloppy
      layouts"). `view-figure` draws one anatomy for every view, so no document arranges it:
      - a **heading** of a fixed height (`.ui-view-head`): the title and, beside it, *what
        the view is of* — a chip for each slot its source reads (`:slots` on the source
        handle), with what the slot holds and a ✕ that empties it (`clear-slot`). A document
        no longer puts a `:value` above a table to say what was chosen, which is what made
        neighbouring tables start at different heights; a heading too narrow shortens the
        chips' values, never the title;
      - a **body** with an edge of its own, which is what scrolls; an empty or waiting view
        says so in the middle of its body ("choose an attribute");
      - the **query line** under it, quiet until pointed at, and kept even where there is
        nothing to show, so bodies side by side end together as well as begin together.
      In a filled stack a row is exactly its share of the height and a cell cannot grow past
      it. An `:inspector` given a `:title` is a panel of the same anatomy.
    - *A table's columns are headed in words*: a column is headed by its variable's name
      (`?type` → "type", `(count ?e)` → "count"; the variable is the heading's tooltip), or by
      what the table's `:columns` prop says (`["type" "objects"]`); the headings travel with a
      re-sort and with rows loaded on scroll (`data-headings`).
    - *Browse* is laid out so: types, the chosen type's attributes and its objects on top;
      under them what the objects hold for the chosen attribute (values, references) and the
      object clicked, in an inspector. **A click on an object there selects it** (the
      document's own translator for `:entity`, command `show-object`), as a click on a type or
      an attribute does, and no longer leaves the screen for the object's page
      (the author's instruction); the inspector's heading is the way to the page.
    - A knowledge base's own `ui/browse.edn` replaces the framework's Browse, as any
      document of the same name does — a copy saved from the designer keeps the layout it was
      saved with until it is deleted or saved again.
    - In the wiki's page a view's table is now a table (the page's rule that makes tables
      blocks, for prose, no longer applies to it), so its columns fill the box.
  - **Not yet**: the app-wiring UI; routes as data in the graph (they are the `:router`
    component's `:routes` prop); the framework's styles in the library itself.
- **Gestures in a sheet: the rules** (the author's instruction: the hint must not "cause the view to move",
  and "we need to make sure event handling makes sense: it was really tricky to make gestures
  predictable"). A sheet is a modal `<dialog>`: it is over the UI, and everything outside it is
  inert. So the rule is one: **what a gesture answers with is put where the gesture was
  made.** While a sheet is open —
  - *the hint* (what a click on the thing pointed at would do) is written in a line of the
    sheet's own, and the line under the UI, which is behind the sheet, is left empty. The
    sheet's line is drawn with the sheet (the `:dialog` component) at a fixed height, so the
    sheet is the same size before and after and nothing in it moves; a long hint is cut short
    with an ellipsis, not wrapped;
  - *the menu* (right click, or a finger held down) is made inside the sheet and shown as a
    popover: over the sheet, not cut off by its box, at the point touched in the window. Made
    in the page it would be behind the sheet and could not be clicked;
  - *a description* (alt-click) is drawn in the sheet, above what it shows. Anywhere else it
    is a modal sheet of its own (`dialog.ui-describing`, titled with the object, closed by ✕,
    Escape or *close*, with nothing to accept) — never a box put into what is being read,
    which pushed the article down (the author's instruction);
  - *Escape undoes one thing, the innermost*: an open menu; else a pending choice (a command
    waiting to be pointed at something); else the sheet, by its ✕, which empties its slot.
    Before this one Escape closed the menu, abandoned the choice and closed the sheet at once.
  - *a click* that answers a command does what it does anywhere: one that opens a page leaves
    the UI, sheet and all; one that sets a slot redraws, and the sheet stays while its slot
    holds something.

  Each of these is a browser check on the *Accepting values* example. The long press was
  checked on the page, not again in a sheet, though it raises the menu by the same path.
- **Every sheet is in the UI's tree** (the author's instruction: "sheets should all be inside the tree:
  it's surprising to have a different event handling path outside the general UI path"). The
  sheet that asks for a command's values used to be made beside the page, with handlers of
  its own for its buttons and its Enter key, and what it showed took no gestures. Now
  `co.fwoar.moldable.sheet/asking` makes only its markup — its ✕, *cancel* and accepting
  button are gadgets naming the commands `sheet-cancel` and `sheet-accept` (in the table
  every UI has) — and the client puts it in the root of the UI the command came from, where
  the one listener (`listen!`) hears it as it hears anything: a gadget's command, a gesture on
  a presentation, the hint, the menu, Enter in a field. Where no UI is listening — a command
  run from a page — the sheet is given that same listener itself, so there is still one path.
  Its Escape follows the rule above (the innermost thing first, else `sheet-cancel`).

- **A view's example is an invented page** (the author's instruction). The views that present a kind of
  object carry an `:example` — what the designer and `ui --check` draw them with. Those named
  pages of the knowledge base the tool was written in (an author, a commentary, a concept), which a knowledge base made by
  `wiki init` does not have. They now name a small set of invented pages kept for the purpose
  and shipped with the template: [[example-author]] for a person's views, [[example-work]] for
  a work's, [[example-concept]] for a concept's, [[example-recipe]] for a recipe's, and an
  example question about the work for the review views ([[command-reference]]). The documents' own
  default pages followed: `ui/page.edn` opens on [[example-concept]], `ui/accepting.edn` refines
  it, and `ui/federated.edn` opens on `wp:Memex`; the browser checks name the page they test
  in the address instead of relying on a default (the author's instruction).
- **Views that edit a kind of value** (the author's instruction: "we should be able to register views
  for this object property inspector … a view specifically for editing routes"). The designer's
  Component pane drew every property that is not a source, a slot or a number as one box of
  EDN. A property may now say **what kind of value it holds** (`:is`, in its component's
  `:props`: the router's `:routes` is `"routes"`), and a view may say it **edits** that kind:
  a composite with `:edits "<kind>"`, a `:value` prop (the value as it stands, as written) and
  `:value <source>` naming the source of its own that holds the edited value — a component's
  data, read in the browser, as with a view that `:accepts` a command. Wherever properties are
  edited, a property of that kind is edited by that view: registering one is one file, and the
  designer needs no code for it. Where no view edits the kind, the property is a box of EDN as
  before.
  - `ui/components/routes-editor.edn` edits `"routes"`: the route table as rows — pattern,
    command, the arguments it fixes — in the order they are tried.
  - `:grid` is the component it is made of: rows to edit, a box in every cell, a ✕ to take a
    row out, a button to add one; a column is a name, or `[name :edn]` where its cells hold
    data. Its rows are its own data (`:value`, as written), kept by `wiki.ui.grid` in the box
    that carries them, which says it changed — so a sheet or the designer reads a grid as it
    reads a field. For a port it is a gadget of class `grid` (`ticket:2240f78f`): what it
    holds when a cell changes is made by `co.fwoar.moldable.ui/grid-value` — columns and
    each row's cells as text in, the rows as written out, a cell of a column of data read
    as the browser's script reads it — which the native core offers (`gridValue`).
  - `GET /api/ui-editor?kind=&value=` draws the view for a kind with a value
    (`wiki.ui/editing`, `edit-view`, `wiki.ui-store/editor`); the designer puts it in the
    property's place and, when it changes, issues `set-prop` with what it holds.
  - A command's value may say its kind too, and is then asked for in its sheet through the
    same view (`ticket:ce39652f`: "A value that says its kind…", below).
- **The frame of the page, and routing as a component** (the author's instruction: "design it so
  routing can be an invisible component that emits data about the current page (i think the js
  clim for the wine cellar app had a design for this modeled loosely on my npm. library
  routedux)"). **The frame is `ui/shell.edn`**: the sidebar, the main column, the places a
  page's view fills, the selection toolbar and the note panel are a tree of the frame's
  components (see *The frame's parts* below; at first, plain elements, `:el`), and `libs/wiki/resources/viewer/index.html` is a head, the scripts
  and one root element (`#shell`) the server fills with that drawing. A place a page fills is
  an empty element with an id; the server puts the frame in first, then each of the page's
  regions in its place. The frame is drawn whatever there is to show — where no graph has been
  built yet, over an empty one — since the routes are in it. Everything in it measures as it
  did when it was static HTML (twenty elements compared, wide and narrow).
  - **The route table is data, and the one source of truth, read both ways**, as in that
    router (`raw/wine-inventory-project-docs/clim-router-package.md`: "the route table is the
    single source of truth. Commands just do their work, and the router handles URL updates
    automatically"). The invisible `:router` component in `shell.edn` holds it:

    ```clojure
    [:router {:as :route
              :routes [["/"            "show-home"]
                       ["/graph"       "show-ui" {:name "graph"}]
                       ["/ui"          "show-ui" {:name ""}]
                       ["/ui/{name*}"  "show-ui"]
                       ["/ann:{id}"    "show-annotation"]
                       ["/{page*}"     "show-page"]]}]
    ```

    A pattern is text with `{name}` (caught up to the next slash) and `{name*}` (the rest of
    the path); a row's third item fixes arguments and may say `:history "replace"`.
    - *address → command*: when the address changes (a load, back, a link followed) the
      most specific row it fits names the command, run through the one command loop with
      what was caught.
    - *command → address*: when a command of the table is run by anything else — a gadget, a
      translator, another script — the address becomes the one the most specific of its
      rows gives for those arguments. A command not in the table leaves the address alone;
      one run for the address it is already at adds no step to the history.
    - **A row is chosen by its specificity, both ways, never by where it is written**
      (the author's instruction: "It should follow routing table precedence"; the author's instruction:
      "the point of specificity is to pick the least surprising route"), as in the
      operator's routedux, whose precedence is "a function of the type of matching done in
      each segment … Exact matches are always preferred to wildcards moving from left to
      right". What a row decides is a sequence of marks: of an address, its segments left
      to right — *exact* (text alone), *parameter* (a `{name}` in it), *rest* (a
      `{name*}`); of a command's arguments, each one the row *fixes*, catches by a
      parameter or by a rest, or does *not carry*, the most decided first. Two sequences
      are compared mark by mark, the first difference deciding, an exact mark over a
      parameter over a rest, and a sequence that ends counting between an exact mark and a
      parameter — so routedux's example comes out in its order, `/user/me/update`,
      `/user/me`, `/user/me/{view}`, `/user/{id}/update`, `/user/{id}/{view}`, however the
      table is written. Reading an address compares the rows it fits by its segments, then
      by their arguments; building one (`path-for`) compares the rows the arguments fill by
      the arguments, then the segments — one measure (`routes/specificity`,
      `compare-specificity`), each way reading first what it is given. A row fixing an
      argument is so more specific than one catching it: `/m/tickets` (fixing
      `{:name "tickets"}`) is where the Tickets screen is shown, though `/ui/{name*}` also
      shows it (routedux's `pathForAction` gives `/user/me` for the current user the same
      way). The order the rows are written in decides only between rows equally specific;
      with the shell's table, where every specific row is written above `/{page*}`, no
      address reads differently than it did by the first row that fits.
  - **It emits what is being shown.** The component `:provides` a live relation, `:current`
    (`route/current`): a row keyed by the page's ref and one keyed `route:<part>` (index, log,
    graph, ui), with the kind and the file. Whatever follows it marks its own entry with no
    script of its own: the catalog's drawers (`:follows`) and the top links. This replaced
    `markActive`, which reached into both by class. The rows are made by a portable
    function, `co.fwoar.moldable.routes/current-rows` (the ref, `ui:<name>`,
    `route:<part>`, the most particular first), and which part a ref belongs to by
    `wiki.views/shows`: a native port's core answers the same rows for an address
    (`ticket:50b2307d`, the author's instruction; [[moldable-native]]).
  - **A route at a fixed address is in what is shown** (the author's instruction). A row of
    the table whose pattern catches nothing (`/m/ingest`, `/graph`, `/ui`) is called by
    its last segment, `route:<segment>`, and that row is published first, each key
    once (`routes/own`). So the top links keyed `route:ingest` and
    `route:tickets` are marked at `/m/ingest` and `/m/tickets`, where *UIs* was marked
    before. **Which row is called so is the route of what is shown**, not the pattern
    the address's text happened to fit (the author's instruction, the author's instruction): the
    command and arguments the address runs, read back to their most specific row as
    `path-for` reads them. So a typed or old `/ui/tickets`, which runs `show-ui
    "tickets"` as `/m/tickets` does, is called `route:tickets` and marks *Tickets*
    (and `/ui/ingest` *Ingest*, `/ui/graph` *Graph*), where until then it marked *UIs*.
    The address stays as it was typed and history keeps it — a command run for the
    address does not move it (`route/executed!`), as routedux does not rewrite the
    address of an action an address began. The server draws no mark in its first
    render (a follower is marked when the router publishes), and reads the same table
    by the same measure (`store/route`), so the two drawings are as alike as before.
    The root (`/`) has no segment and publishes no row of its own. The route's row is
    of the address: it is left out where nothing of the application's is shown (a
    search's results over whatever address was there), and said again when a command's
    address follows it (`route/executed!`).
  - **A follower marks the most particular row it has.** The rows come the most
    particular first, and of a follower's rows the source names, those called by the
    first such key are marked `active` and no other (`live/publish!`) — at `/m/ingest`
    the rows are `route:ingest`, `ui:ingest`, `route:ui`, and the links mark *Ingest*,
    not *UIs* too. For that, `:links` draws `data-follows` on its `nav` (the follower)
    and `data-key` on each link (its rows), as a catalog's drawer and a heading index
    do.
  - **Code.** `wiki.ui.route` (ClojureScript): the pattern compiler, `match`, `path-for`,
    `dispatch!` (`window.route`), `executed!` (called by the command loop after a command
    runs), `current!`, and the one listener for links and for back. The routed commands
    (`show-home`, `show-page`, `show-ui`, `show-graph`, `show-annotation`) are global commands,
    and the shell's own command table arrives with every shell (`#shell-ui`), so they exist
    before any page is drawn. Gone from the hand-written scripts: `route()`, `onLinkClick`,
    `markActive`, the `show…` functions and the `show:` entries of the namespace table.
    `window.uiRunCommand([name, arg…])` runs a command by name.
  - **Drawn by the shell so far**: the routes, the sidebar catalog, the top links (`:links`,
    following the router), the colophon (`:colophon` over the graph's `:indexed` count into `#stats`),
    the model registry (`:model-registry` feeding `:search-box`'s `#ask-model` `<select>` with
    `data-remember="ask-model"` and seeding `state.models` without `/api/models` DOM writes), `:lost`
    for missing/binary addresses, and the toolbar (`:toolbar`: edit, share, refine, each
    a command — `edit-current`, `share-current`, `refine-current` — issued through the
    command loop; each is there where its command is enabled, which the command says:
    "When a command is enabled", below — and after them *❯ commands*, always there, which
    opens the palette: `command-palette`, `ticket:16b77f7a`. Nothing of it is written in
    the shell: "The toolbar: the commands in force", below). A live relation's follower may
    be one row itself (`data-follows` and `data-key` on the same element). Also the wordmark
    (`:wordmark`), the catalog's toggle (`:catalog-toggle`, the command `toggle-catalog`) and
    the search (`:search-box`): its box names the command `search` for what is typed and `ask`
    for Enter, each way of looking is a button naming `search-mode`, and the way in use is the
    component's live data (`search/mode`), which the buttons follow. Generic gadget attributes
    (`data-double-command`, `data-typing-command`, `data-enter-command`, `select[data-remember]`)
    live in `co.fwoar.moldable.client/listen!` mounted once at `#shell` (`client/hear!`), with
    `owned?` preventing double-dispatch inside nested `[data-ui-listening]` `.ui-root` containers
    and keeping `.ud-designing` inert; `#ui-pointer-doc` sits inside `#main` after `#article`.
    Shell place updates and `wiki.ui.shell/filed!` reconcile via `dom/draw!` (`draw-places!`) and
    `client/redraw!` / `route/dispatch!` rather than `app.js` `.innerHTML` resets or `location.reload()` (`ticket:1bed7ee1`, the author's instruction).
  - **What is still the script's in the frame**: the kicker's text and where each of the top bar's
    buttons shows are still toggled by script; the selection toolbar and the note panel are elements the
    page's script drives (`annotate-selection`, `note-placement`), not yet a `:dialog` whose buttons name commands. `app.js`
    keeps boot companions, the editor, sign-in from a token, and Ask gating.
- **A view drawn where there is no server** (the author's instruction: "redo the UI framework in a
  way shares can use so we can handle search results without the legacy code"). The renderer
  is portable, so what decides whether a view can be drawn somewhere is only whether its
  **capabilities** can be answered there. `wiki.ui.local` now answers `:search` as well as
  `:text` and `:listing`, each from an address any reader may ask — a share link's reader
  included, and its mirror: a search's hits from `/api/search`, shaped into what the cards
  show by `wiki.views/search-hits` (portable; the server's `wiki.web/search-view` is now a
  call to it), with the catalog, the graph and each hit's text fetched as needed. Drawing is
  synchronous, so a capability that lacks its data notes what it lacks, the data is fetched,
  and the document is drawn again.
  `wiki.ui.local/page` (`window.uiLocalPage(name, state)`) gives what `GET /api/ui/<name>`
  answers — regions, state, command table — made in the browser. Inside a share the
  documents and components come from the share's `ui.json` ([[share-edge-mirror]]). The
  browser test holds the two to each other: the search view drawn in the browser is the
  server's byte for byte, for lexical and hybrid searches, with and without hits.
- `local.cljs` — **the renderer in the browser** (the author's instruction, the author's instruction).
  `wiki.ui` draws a UI as a pure function of document, library, state and graph snapshot, and
  is portable, so the same code is compiled into the bundle and given those four here: the
  snapshot from `GET /graph.json` (`graph/db.json`, under the authority `/api/graph` needs),
  the composite components as written from `GET /api/ui`'s `library`, and `namespaces.json`.
  `window.uiLocalRender(source, state)` draws a document's EDN text. The browser test draws
  every UI document both ways and requires the HTML to be identical, byte for byte. It is the
  ground for the viewer being rebuilt from UIs: a first page load drawn by the server and a
  later one drawn in the browser cannot differ. Two things had to be made the same on both
  platforms, since a set's order belongs to each platform's hashing: the rows of a query
  result are put in one order (`wiki.graph.core/compare-rows`, in `to-rows`), and a query is
  printed with its sets in that order (`print-form`). A third thing is the JSON a drawing
  holds — a gadget's command in its attribute (`attr-json`), a collection in a table's cell:
  each platform's own writer spells it its own way (the JVM's writes a slash as `\/`, a
  character beyond ASCII as `\uXXXX`, 1.0 as `1.0` and a namespaced keyword key whole; a
  browser's writes `/`, the character, `1` and the key's name), so a command holding
  `:book/pages` was not the same attribute on the two sides. It is written by neither:
  `co.fwoar.moldable.json/write` is plain string code, the same on both, spelling a value as
  `JSON.stringify` does (U+2028 and U+2029 as themselves; a set and a large unsorted map in
  the order of what is written), and everything that puts JSON in a drawing calls it — the
  sheet's and the palette's buttons, which only the browser draws, included
  (`ticket:49c3b3f0`, the author's instruction; its test holds the same literal expectations on the
  JVM and on node, where it is also compared with `JSON.stringify`). The data a page carries
  for its script — the frame's command table (`#shell-ui`) and what a page's document says
  (`#page-ui`), each the text of a `<script type="application/json">` — is written by the same
  writer, through `co.fwoar.moldable.store/script-data`, which then writes `</` as `<\/` so
  that nothing in the value ends the element (`ticket:f79999f5`, the author's instruction; the
  wiki's server and the framework's own application had each written it with the JVM's
  writer). Not yet used for display: `/ui/<name>`
  is still drawn by the server. What the browser lacks is what only the server has — a
  query calling a granted function such as `wiki/search` — which is what will mark a
  component as needing the server, and so as not shareable.
- **`co.fwoar.markdown`** (`libs/markdown/src/co/fwoar/markdown.cljc`) — the program's own Markdown engine, written
  so that Markdown too is parsed and drawn by one piece of code on both sides
  (the author's instruction, the author's instruction). The operator's rule was to write one "unless there's
  a parser that just works in the frontend": the only pure-`.cljc` parser, markdown-clj, drew
  314 of the 767 Markdown files here with the structure the existing renderer gives them, and
  the others (nextjournal/markdown) use a different engine on each platform. `parse` gives a
  tree of `[tag attrs child …]` nodes; `html` draws it.
  - **A protocol, with dialects built on it** (the author's instruction). The engine holds
    CommonMark and nothing else. A *dialect* is data: the constructs that are on, in the order
    they are tried. A construct is a keyword with methods on the engine's multimethods:
    `block` and `interrupts?` (a block beginning at a line), `begins` (the characters such a
    line can begin with, so the others are not asked there), `inline`, `starts`, `after`,
    `needs` and `pair` (an inline at a position, where it may stand, the text it cannot be
    without; delimiter runs such as emphasis), `prepare` and `complete`
    (passes before and after the blocks are read: definitions, task items), `draw` and `text`
    (a node, by its tag), `drawing` and `append` (around the drawn body: footnotes), and
    `code-block`, the one for fenced code (the author's instruction): it dispatches on the block's
    language, the first word after the fence, for the languages a dialect turns on
    (`:languages`), and everything else — another language, a block the method declines,
    indented code — is a `<pre>`. A query block or a diagram is a method there, not a case in
    the drawing of code. The first use is the wiki's **query blocks**: a fence that is a graph
    query (a fence named `datalog`, with a view or without; one named `table`, `graph`, `tree`
    or `timeline` when it holds a query) is drawn as its result. The dialect knows no graph:
    whoever draws passes `:query-block`, and the `:page` capability passes one that draws over
    the graph the UI is drawn over (`wiki.views/block`), so the result is drawn by the same
    code on the server and in the browser and is there before any script runs.
    `co.fwoar.markdown.gfm` adds GitHub's tables, strikethrough, bare links and e-mail addresses,
    task items, footnotes and the filter on raw HTML; `wiki.markdown.wiki` adds, over that, wikilinks and
    annotation markers, its own drawing of footnotes, `$…$` math and heading ids, and is the dialect pages are
    written in. Neither touches the engine: a further construct is another namespace. One
    limit: a construct must be compiled into the browser bundle as well as loaded on the
    server, or the two no longer draw alike, so a `plugins/*.clj` file (server only) is not
    the place for one.
  - **Conformance.** `libs/markdown/test/co/fwoar/markdown_spec_test.cljc` runs the specifications' own
    examples on the JVM and on node: all 652 of CommonMark 0.31.2 against the engine, and the
    54 of GitHub's extensions against the GFM dialect (`libs/markdown/test/spec/`, with their sources
    and licence). **Every one passes, on both sides** (job 12, the author's instruction: 614 and 46
    passed before it), and `libs/markdown/test/spec/expected-failures.edn` is empty; the test
    still fails on any example outside the list, and on a listed one that passes, so the list
    can only shrink. The comparison reads HTML as the specifications' normalizer
    (`normalize.py`) does — void tags written one way, a start tag's attributes sorted, no line
    breaks beside block tags — and GFM's example 20, whose HTML is `<IGNORE>` ("This
    shouldn't crash everything"), passes by being drawn at all, as the specifications' own
    runners treat it. Running it on both platforms found what the JVM alone could not: `\s`
    and `clojure.string/trim` take a non-breaking space as whitespace in JavaScript and not
    on the JVM, so the engine uses neither. What it took to pass them all:
    - *Link reference definitions* are read wherever a paragraph could begin — in a quote or
      a list item as at the top — and over several lines (label, destination and title each
      on its own), and a link may use one defined after it. A document is read in two
      passes: the blocks, each paragraph giving up the definitions it begins with as it
      ends; then the inlines of every block, in one walk, with every definition known.
      Labels are matched case-folded (ẞ, ß and SS match) and as written, escapes kept.
    - *Character references* are decoded — named, decimal and hexadecimal, in text and in
      a link's destination and title and a fence's info string (an invalid code point is
      U+FFFD). HTML5's named references are data in
      `libs/markdown/src/co/fwoar/markdown/entities.cljc` (WHATWG's table, under CC BY 4.0),
      unpacked when first used.
    - *A link's text holds no link*: brackets are openers on a stack, and a `]` that makes a
      link deactivates the `[` openers before it (CommonMark's "look for link or image");
      an image may hold a link.
    - *A tab counts from its true column*, through any depth of containers: a container's
      body keeps, for a line that holds a tab, the column it begins at and the line as
      written, so a tab a container's marker or indentation takes up leaves spaces, and one
      none takes up stays a tab (in code, in HTML).
    - *Blocks the fuzzer turned up* (below): a lazy line continues only an open paragraph
      and is its text; a table begins only at a delimiter row of its own container and its
      rows end at any block's start; a fence or HTML block in a list item keeps its blank
      lines and closes with the item; a type-6 HTML tag begins a block only before a blank,
      `>`, `/>` or the line's end.
    - *GitHub's*: bare links by GFM's rules (a scheme after any non-letter, `mailto:` and
      `xmpp:`, `www.` alone a link to `www`), a pipe alone no cell, an indented delimiter
      row none, a task's mark alone on its line.
  - **Two choices of the dialects** (the specifications leave them to a renderer, or the
    wiki keeps what it has always drawn):
    - *Footnotes* are GitHub's construct, in `co.fwoar.markdown.gfm` (moved from
      `wiki.markdown.wiki`, read as before), drawn by default in cmark-gfm's markup — so
      GFM's examples 23 to 25 pass — while a drawing may give its own (the options
      `:footnote-ref` and `:footnote-notes`), as the wiki's dialect does to keep the
      footnotes the viewer has always drawn, byte for byte (the operator's decision,
      the author's instruction).
    - *A bare address* stands where the viewer has always drawn one in the wiki's dialect,
      not where GFM's example 19 has it (the author's instruction): a web address only at the
      start, after whitespace or after one of `*` `_` `~` `(` — not after a quotation mark or
      a semicolon — and an e-mail address not after a slash or a colon. A dialect says this
      in its `:after` (an inline kind to `{:only chars}` or `{:not chars}`), in place of the
      kind's own `after`, so the GFM dialect keeps GFM's rule and passes 19, and the engine
      is not touched (`libs/wiki/src/wiki/markdown/wiki.cljc`).
  - **What changed on the pages**: with the job's engine, of every page, source and raw file
    only two pages draw differently, paip-ch02 and paip-ch25, where a character
    reference written in the text (`&#x2205;`, `d&eacute;j&agrave;`) is now decoded, as
    CommonMark asks; the facts' months and the sources draw byte for byte as before
    (`wiki.markdown-drawings`, below; the author's instruction).
  - **Differential fuzzing finds bugs; it is never a score** (the author's instruction).
    `test/markdown/fuzz.mjs` draws seeded, generated inputs — the specifications' examples
    spliced, nested and mutated, and documents from a small grammar of blocks and inlines —
    with the engine and with a reference (commonmark.js for CommonMark, micromark with
    GitHub's extensions for GFM), normalizes both as the specification's tests do
    (`test/markdown/normalize.mjs`, `normalize.py` written again), minimizes each difference
    and clusters it by where the outputs part. It reports what it finds and keeps no pass
    rate and no list of differences it is quiet about; a difference the specification leaves
    to the renderer (how a URL is percent-encoded) is said to be allowed, and one where the
    GFM reference is itself doubtful is listed with a caveat. The block fixes above came
    from it. Two more uses keep the engine honest as it is made faster: `--against` compares
    two builds of the engine byte for byte (every input, in each dialect and the wiki's),
    and `--jvm` compares its two sides, which must never differ. The commands are in
    [[command-reference]] ("Building").
  - **Made fast without a JIT** (the author's instruction; the apps' core has none:
    [[moldable-native]], "Measuring"): `co.fwoar.peg` compiles a grammar for an interpreter
    (matchers that call one another directly and return `-1` for no match; a choice tries
    only the alternatives that can begin with the character where it stands, worked out
    over sets of ASCII codes), and the inline scan passes over a run where no kind can
    begin; a block kind says what its line begins with (`begins`) and is asked only at such
    a line; delimiters are paired over the items so far; a construct says what text it
    cannot be without (`needs`: a bare address is not tried in a text with neither `://`
    nor `www.`); and a page's tree as data asks the graph for a linked page's entity once.
    Every step was checked to draw byte for byte as before (the spec tests on both sides,
    the drawing report, the fuzzer `--against` the build before).
  - **Other checks.** `test/wiki/markdown_test.cljc` holds exact HTML for the wiki dialect;
    the browser test draws every wiki page with the browser's copy and requires the server's
    HTML (`GET /api/markdown?ref=`), byte for byte; `bin/wiki markdown-check` compares its
    structure with commonmark-java's on every Markdown file here (when it was written 756 of
    767 agreed, and the rest were meant: math is not emphasis; a footnote may have several
    paragraphs; one back-link per note; at the end of job 12, 1,403 of 1,418, run in a
    worktree, which it now reads: only the parts of a path below the knowledge base's root
    decide what is hidden). It reports and does not fail; where the two differ, CommonMark
    decides. `wiki.markdown-drawings` says which documents a change to the engine draws
    differently, side by side ([[command-reference]], "Building").
  - **Progressive enhancement** (the author's instruction). What the server draws must read right
    as it arrives; scripts only improve it. So the tree is drawn completely by the shared
    code — links, footnotes with their numbers and back-links, task checkboxes, tables — and
    what needs a script is drawn in a form that is already legible: a formula as its TeX in
    `<span class="math">`, which the browser then typesets in place. The operator accepts
    that for math (the author's instruction): KaTeX only turns the TeX into MathML, which the
    browser draws itself, and there is no such converter on the server.
  The **`:markdown` component** draws a page with it: `[:markdown {:object [:state :page]}]`.
  It declares the need `:page`, a capability the framework grants: a function from a ref to
  that document's Markdown drawn as HTML, wikilinks as the viewer's links (marked missing
  where the graph has no such page). The component never sees the text or the graph. The text
  comes from whoever is drawing: the server reads the file under the reader's authority
  (`wiki.ui-store/*text*`); the browser's renderer draws, fetches the texts it lacked
  (`GET /api/markdown`), and draws again. Formulas are typeset when the UI is placed
  (`wiki.ui.math/typeset!`). The capability gives the page read once per drawing, as
  `{:html :headings :marks :mark-texts :text :source}`.
- **A wiki page, as the viewer shows it, made of components** (the author's instruction,
  the author's instruction). The rule is that a page built from components is the hand-written
  viewer's page — same markup, same behaviour — so each component draws exactly what that
  viewer's script drew for one part of the page, with its class names:
  - **`:contents`** — the rail's heading index: a row per heading of its source under "On
    this page" and its fold button; nothing for fewer than two. Heading ids are numbered as
    the viewer numbered them (`a`, `a-2`; `section` for one with no text).
  - **`:note-index`** — the rail's note index: the count, and a row per note with its glyph
    by kind, the text it marks, and the `#ann:` link.
  - **`:margin-notes`** — the margin's cards, one per note in the order of the marks: the
    kind, the edit and trash tools, the note drawn from its Markdown (and, unseen, the note
    as written, for the editor).
  - **`:backlinks`** — "cited by" and a link to each citing page by its title.
  - The body's marks are drawn as the viewer draws them (`<mark class="ann" data-ann>`).
- **A component can be a data source** (the author's instruction: "a toc component that treats the
  markdown block as a data source and a protocol for components to act as data sources").
  The heading index does not read the page: the **Markdown block** says what it holds, and
  the index draws that.
  - A component registers `:provides`: relation → `{:doc :columns [name …] :rows (fn [ctx
    props])}`. `:rows` is given what `render` is given — the capabilities declared, the props
    handed — so a component can say only what it could draw. `:markdown` provides
    `:headings` and `:sections` (level, id, text; `:sections` the second and third level) and
    `:notes` (id, kind, the text marked — the kind read from the note's own file, so a note
    is right before the graph has heard of it).
  - A node of the layout is named with **`:as`**, and a source of the document is then
    `{:from <name> :relation <relation>}` beside the ones that are queries. A component given
    it reads rows exactly as it reads a query's (`:records`, `cells`, …), so `:list` or
    `:table` can show a component's data too. The rows are asked for once per drawing,
    whatever the order of the layout.
  - `wiki.ui/check` reports a source `:from` a node that is not there, a relation the
    component does not provide, and a name on a component with no data.
  - `ui/page.edn`: `[:markdown {:as :body …}]`, sources `:sections` and `:notes` from
    `:body`, and `:contents`, `:note-index`, `:margin-notes` each given one. The graph query
    for a page's notes is gone.
- **Live data: what changes in the browser** (the author's instruction: "The data source protocol
  would also be the way we propagate scroll information … maybe an invisible scroll observer
  component"). A relation marked `:live true` has its rows made in the browser by the script
  the component asks for; where the UI is drawn it is empty.
  - **`:scroll-observer`** is invisible. It takes a source of rows with an `id` — the block's
    `:sections` — and provides **`:reading`**, the id being read as the page scrolls. Its mark
    carries the ids to watch and the name the relation is published under (`data-live`, the
    node's name and the relation: `scroll/reading`).
  - A component that follows a live source draws the hook: `:contents` with `:follows
    :reading` draws `data-follows="scroll/reading"` on its list and `data-key` on each row.
  - The script (`wiki.ui.page/publish!`) keeps each live source's rows and marks `active` the
    rows whose key is in them. No script names a component's class, and the heading index
    knows nothing of scrolling.
  - The other direction is a command: a row of the index issues `scroll-to` with its id.
  - **In a pane tree the names are data** (`ticket:50b2307d`, the author's instruction): what
    provides live data says the name its rows go by (`"live"` — the `:router`, the
    `:commands` and the `:scroll-observer`, which also says the `"ids"` it watches), what
    follows says `"follows"`, and a follower drawn from the rows says the kind (`"rows"`,
    as `data-rows` does). A port with no script asks its session for a source's rows
    ([[moldable-native]]).
- **The page's behaviour, ported** (the author's instruction: "We should be trying to get rid of
  app.js so port them to the components used here"). What the hand-written viewer's script
  did for a page is now `libs/wiki/src/wiki/ui/page.cljs`, attached to what the components drew:
  - *Commands.* The affordances are gadgets: the fold buttons (`fold`), a heading row
    (`scroll-to`), a note row (`focus-note`), a card (`note-mark`; a double click or ✎,
    `note-edit`; ✕, `note-trash`). A double click's command is `data-double-command`. They
    run through the one command loop; their effects only move what is on the screen.
  - *Behaviours.* Invisible components in the page's document ask for the rest:
    `:scroll-observer`, **`:note-placement`** (the cards set level with their marks, again
    when the window or the article changes; a click on a mark; `#ann:` in the address) and
    **`:annotate-selection`** (the selection toolbar and note panel, and what is filed
    appearing in place). Without its mark a behaviour does nothing, so a page the
    hand-written viewer drew is left to that viewer.
  - *What a reader has just made* — a note filed or edited — is the one thing drawn in the
    browser, and by the component's own code (`wiki.ui/draw-component` over rows at hand,
    `rows-source`) and the program's Markdown engine, not by a second implementation.
  - `libs/wiki/resources/viewer/app.js` keeps its own copy for the pages it still draws, and stands down while a
    component-drawn page is showing (`inPageView`). That copy goes when the default does.
- **`:graph-panel`** — "in the graph", under the page: what kind of thing the page is, its
  typed relations by label (a group of more than twelve folds all but ten away), its
  statistics, its last six log entries, and its neighbourhood as a graph with the link to
  explore it. The component has no graph: it declares the need **`:describe`**, a capability
  that says what the graph holds of a page as data and drawn presentations
  (`wiki.views/page-panel`, by the same shared code the browser's graph used). The graph
  comes drawn and the script makes it draggable (`data-hydrate`). Two things are settled
  that the hand-written panel left to chance: the relation groups come in a fixed order
  (those the page has to others first, each way by attribute — the script's order was a
  hash set's), and titles are sorted by the program's own rule (`title-order`: digits as
  numbers, case and accents aside, punctuation first), which reproduces the browser's
  `localeCompare` on the titles here. The hand-written panel filled itself when scrolled
  near; this one is there from the first render. For a port the pane is data
  (the author's instruction): the need **`:describe-data`** (`wiki.views/page-panel-data`, sharing
  `page-panel`'s reading of the graph) gives the facts as text with their kind, each
  relation's entities as presentations, the statistics and history, the neighbourhood as
  nodes (the page first) and edges for the port to lay out, and as `explore` the command
  **`explore-graph`** (a query and its input) that opens it in the explorer — in the
  browser its effect `:wiki/explore-query` goes to the explorer's address.
- **`:link-preview`** — what a link to a page shows before it is followed, the viewer's
  link card: its type, category and date, its title, its catalog summary, its opening
  (`wiki.ui/excerpt`: the blocks before its Sources, without headings, code, footnotes or
  marks, until 720 characters — the old preview.js's rule). `ui/preview.edn` draws it for the page
  in its slot from a source, the page's catalog entry (`get-else` for what a page may
  lack); a port draws its pane, the opening as a document (the author's instruction). The
  browser's cards are this view too (`ticket:3a65e466`, the author's instruction): the card
  (`wiki.ui.preview`, run by the page view's `:hover` translators — *The hover gesture*
  below) asks `window.linkPreview` for the page's drawing — see *The browser writes by the
  commands a port runs* below.
- **A source, made of components** (the author's instruction). `ui/source.edn` is a source's page
  as the viewer shows it, and `?view=page` on a source's address previews it as it does a
  wiki page's:
  - **`:source-title`** — the name as the title, and for a source in a folder the path back
    through its folders.
  - **`:markdown`** draws a source's text too: its Markdown as it stands, with the
    `--- page N ---` markers as dividers (parsed whole, so a footnote resolves across a page
    break); a plain-text extraction preformatted, a page at a time.
  - **`:standoff`** — the notes anchored by quotation. A source's file is never touched, so
    its notes say what they mark by quoting it (the `:anchor/*` facts of the graph). This
    container draws its children and marks each quote in what they drew, by
    `wiki.standoff`, the portable twin of `libs/wiki/resources/viewer/standoff.js`: the page's text is its text
    nodes one after another, a quote is its words with anything between, the nth match is
    marked, one mark per stretch of text it covers. It **provides** `:notes` — first those
    whose quote is no longer there (drawn "⚠ quote not found on this page"), then the rest
    in the order of their marks — which the note index and the margin's cards are given, as
    on a wiki page they are given the Markdown block's. So a source arrives from the server
    with its marks in place; the hand-written view placed them after drawing.
  - Where the two could differ is text a script makes after the page is drawn (a typeset
    formula): a quote whose words also occur inside one could be counted differently.
  - A component's `:rows` now gets its children too (a container's data depends on what is
    in it), and a context has **`:once`**, a memo for the drawing in hand, so what is
    marked for the notes is not marked again to be drawn.
  - **Raw files of text have the same view** (`ui/source.edn` again, the page a `raw:` ref):
    Markdown as it stands, any other text preformatted whole, the path back through its
    folders always shown and its last part the title. What is not text — a PDF, a web page,
    an image — has no view and is left to the hand-written one (the server draws nothing
    for it, and the viewer falls back).
  - A folder of sources or of raw files is still listed by the hand-written view.
- **A Markdown link is drawn as the viewer draws it**: `<a class="ext" … target="_blank"
  rel="noopener">`, its title not kept — every `[text](address)`, autolink and bare address,
  since the viewer's renderer made no exception. The engine takes how a link is drawn as an
  option (`:link`), which the wiki dialect gives; CommonMark's own drawing is untouched.
  Found by comparing a raw file full of links between the two views.
- **Every page compared with the viewer's own rendering** (a sweep run from the browser:
  each file's Markdown through `marked` as the viewer has it and through `co.fwoar.markdown`,
  formulas, queries, wikilinks and footnotes set aside). Of 453 wiki pages 447 are the same,
  and of 314 Markdown sources and raw files 284; what differs was either made the same or is
  listed here.
  - Made the same: a heading's id comes from the heading *as written* — markup and a link's
    address included (`## [#](#ch23)Chapter XXIII` is `ch23-chapter-xxiii`), so
    fragments that point into files written that way still land; a bare address ends before the
    quotation mark and semicolon that close a clause.
  - Different, and left so, because the viewer's `marked` departs from CommonMark and the
    page's author plainly meant what CommonMark reads: a line that happens to start
    "44) " or "7) " in the middle of a paragraph is text, not a list numbered from 44 (two
    wiki pages); `**<10 faster**` is bold (one); emphasis inside a note's mark is emphasis
    (two); a footnote definition indented by a space is a footnote (one raw file).
  - **Decided** (the author's instruction, the author's instruction): the new engine's reading stands where
    the two differ, on the criterion "as long as we are closer to CommonMark, I'm fine with the
    change"; the sweep is not kept as a standing check, since `marked`
    is to be discarded altogether once the new engine is stable; and `markdown-check` leaving
    the footnote heading and back-links out of its count is fine.
  - Not differences once the viewer's script has run: a repeated heading's id (`-2`), which
    the heading index gives it there; a task item's attribute order.
- **The index, the log and the facts** (the author's instruction). `ui/document.edn` shows the index
  and the log — Markdown and the rail's heading index, with no notes, citations or graph panel,
  as the viewer shows them. `ui/facts.edn` shows a month of the facts by the **`:facts`** component (and the other months by **`:journal-pages`**, as `ui/log.edn` does the log's; moving between them is also each document's commands *Newer Month*, *Older Month* and *Month*, in the toolbar's group `journal` — a native port's bar draws *Month* in its `choices` view, a menu of the values its argument may take: [[moldable-native]], the author's instruction): a row
  a line, its id and timestamp, the prompt drawn as Markdown, and a fact named in the address
  brought into view and flashed. The component holds text, not a page, so it declares the need
  **`:markdown`**: a capability that draws a piece of Markdown as a page's is drawn (a query
  written in it stays code). Two more places where the engine is nearer the specifications
  than `marked` turned up here and stand: an address after a quotation mark is not made a link
  (GitHub's rule: only at a line's start, after a space, or after `*`, `_`, `~`, `(`), and
  `<draft_ref>` is text, not an HTML tag (a tag's name has no underscore). `wiki ui --check`
  now recognises a failed query by the element it draws, not by the words "query error",
  which a recorded fact may quote.
- **Folders** (the author's instruction). `ui/folder.edn` lists a folder of sources or of raw files by
  the **`:folder`** component: the path back, the folder's name, a link to each thing in it
  (folders first), and for a raw folder the pages that cite it. What a folder holds is not in
  the graph, so the component declares the need **`:listing`**, a capability that — like a
  page's text — comes from whoever is drawing: the server lists the directory under the
  reader's authority (`wiki.ui-store/*listing*`), the browser's renderer asks the server's
  listing routes. Two things were put right on the way: a component that lays a source's rows
  out itself gets none, rather than failing the whole drawing, where its query cannot run (a
  page the graph has no node for); and an address is escaped exactly as the viewer's
  `encodeURIComponent` escapes it (`~`, `(`, `)`, `!`, `'` left as they are), on the server and
  in the browser alike — and now with `:` left as it is too, as every address keeps it
  (`co.fwoar.moldable.routes/component`; the author's instruction; [[viewer]], "A colon in an
  address").
- **A raw file that is not text** — a PDF, a saved web page — is `ui/frame.edn`: the
  **`:raw-frame`** component draws the path back and the file in a frame (a web page's
  sandboxed; a PDF's not, or the browser's PDF viewer is disabled), with the pages citing it.
- **Federated pages: the wikitext is drawn in the browser** (the author's instruction: "Let's just
  render wikitext in the browser"). `ui/federated.edn` and the **`:wikitext`** component show a
  page of Wikipedia or another federated wiki. The server draws what it can — the title, the
  card saying where the page came from and when, the notes' cards, what cites it — and sends
  the wikitext with the page, undrawn, under a line saying the wiki is being consulted. The
  script (`wiki.ui.page/hydrate-wikitext!`) then draws it with the viewer's own
  `wtf_wikipedia`, marks in it the notes anchored to the page (those whose quote is not there
  go first and say so), and makes the heading index from the headings there now are — by the
  `:contents` component's own code — telling the scroll observer which to watch. Only a page
  already in the cache has the view: nothing is fetched to draw a page, and one not yet
  cached is left to the hand-written view, which fetches it. The route that gives the
  browser's renderer a page's text (`/api/markdown`) now gives whatever a drawing may read.
  A port that draws no HTML is given the page read as Markdown instead (`wiki.wikitext`,
  as the same document tree a page's Markdown is — [[moldable-native]], `ticket:910ba191`):
  the component prepares one model, and the browser's drawing of it is unchanged.
- **Search results** (the author's instruction). `ui/search.edn` is what the viewer shows as something
  is typed in its search box, by the **`:search-results`** component: the line saying what was
  looked for, a card for each hit (score, title, where it is, how it ranked, the best passage
  or a snippet with the terms marked; a note linked to its place on its page), and — where the
  hits are of several kinds — buttons that narrow to one (the gadget command `facet`). Its two
  slots hold what to look for and how (hybrid, semantic, lexical). The component declares the
  need **`:search`**: the knowledge base's search with what a card shows of each hit
  (`wiki.web/search-view`), under the reader's authority. Only the server has the indexes, so
  this is the one capability a UI drawn in the browser lacks. The viewer asks the server for
  the drawing as each search is made (`wiki.ui.client/show-search`); before, it asked for the
  hits, fetched their texts and drew the cards itself, then asked the graph for the kinds.
- **Asking the wiki** (the author's instruction). `ui/ask.edn` is the viewer's Ask view: a question put
  to the wiki and its answer streamed.
  - **`:ask`** draws the frame — the question, and the places an answer fills: the pages it
    was seeded from, the model's thinking, each page read, a reviewer's notes, the answer, its
    cost, what can be done with it.
  - **`:ask-stream`** is invisible: it asks the script to put the question in its slot to the
    model in its other slot (`:model`, required) and stream the answer into the frame
    (`wiki.ui.ask`, ported from the viewer's `askQuestion`). Nothing is asked while either
    slot is empty, and the script reads no picker elsewhere on the page
    (the author's instruction): `wiki.ui.ask/ask!` likewise asks nothing when it is given no model. The answer's Markdown is drawn as it grows by the program's own engine.
  - **`:ask-actions`** draws what follows an answer: a menu of the models that can take it
    (one that did not write it offered first, a reviewer before others), a note of what the
    pass should attend to, and the two gadgets — `ask-refine` and `ask-file`.
  - Nothing here needs the server to draw, so in the viewer the frame and the toolbar are
    drawn in the browser by the components' own code (`wiki.ui/draw-component`) with no
    request before the question is asked; the commands run on the table every UI has.
    Shown alone (`/ui/ask`) the document has its own box for the question, and beside it
    its own menu of the models (`:model-registry`, a `:choose` into the slot `model`, which
    begins on none): **a box for a question is never without a choice of model beside
    it**.
  - The browser tests hold both views to a fixed stream: the same seeds, tools, answer,
    figures, toolbar, refine request and filing.
  - Refining a page asks which model, and what the pass should attend to, in a sheet (see
    *Sheets, and accepting values*); the page's text is then put to the model as a draft,
    through the Ask view.
- **The sidebar catalog** (the author's instruction). `ui/shell.edn` holds what of the viewer's shell is
  the same on every page — so far the catalog: the **`:catalog-drawers`** component draws a
  drawer for each category of the index and, in it, a link to each page by its title, from
  the graph (`:node/category`). The categories' order is a prop of the document; the pages
  go by ref. Asked for a page with `?view=page`, the server draws it into the shell with the
  page, so the catalog is there in the first render; the hand-written viewer builds it from
  the index's text once the tab has loaded. The two are the same, which needed the index's
  sections put in order by ref throughout (two of them were two sorted runs, one after the
  other).
- **Sheets, and accepting values** (the author's instruction: "The accepting values thing makes sense
  but we also need the dialog concept (I think it corresponds to sheets in clim). We should
  also be able to use the data source protocols and some other piece to associate specific
  views with accepting specific commands").
  - **A sheet** is a surface over the UI. **`:dialog`** shows its children — any components,
    a whole view — in one while a slot holds something; its ✕, or Esc, empties the slot. It is
    the browser's own `<dialog>`, which takes the focus and dims what is under it, and needs
    no hover or right click.
  - **Accepting values.** A command that lacks an argument has always asked for it: for an
    object, by having the reader point at one. An argument that is a *value* (type `:any`) —
    a model's name, a note — has nothing on the screen to be pointed at, so the command loop
    asks for all such arguments at once, in a sheet whose button carries the command's own
    words. Cancelling the sheet gives the command up; an argument still lacking after it (an
    object) is then pointed at as before.
  - **A view accepts a command.** A composite says `:accepts <command>` as it would say
    `:presents <type>`, and is then what the sheet shows (`wiki.ui/accepting`; the server
    draws it: `GET /api/ui-accept`). The arguments the command already has reach the view as
    props of those names. Where no view accepts the command the sheet holds a field for each
    argument.
  - **What a menu begins on** (the author's instruction: the Ask sheet listed its models in no
    order the operator could recognise and always began on the first, so the model wanted
    had to be chosen again each time). A `:menu` begins on its first row unless it says
    otherwise: `:initial <source>` names a source whose first value is chosen where it is
    one of the options, and `:remember "<name>"` has the port keep, under that name, the
    choice made when the sheet was last *accepted* (not one given up), and begin on it the
    next time where it is still offered — the browser in `localStorage`
    (`co.fwoar.moldable.sheet/recall!`, `keep!`), a native port on the device
    ([[moldable-native]]). What is remembered wins over `:initial`. The wiki's
    `:model-registry` provides the models **in the registry's own order** (`models.json`,
    as the operator wrote it — it used to put the models that review first, which
    scattered the rest), and beside them `:default` (the registry's default, where it can
    be asked) and `:reviewer` (the first that reviews). So the Ask sheet begins on the
    model asked last, else the registry's default; the Refine sheet on the one refined
    with last, else the first reviewer. A composite's props that name one of its own
    sources are all pointed at the instance's copies, whichever prop it is — before, only
    `:source` was.
  - **The arguments are data sources.** The view's `:args` says, for each argument it
    supplies, which of its sources holds it — and that source is a component's data
    (`{:from <node> :relation :value}`): **`:field`** provides the text typed in it and
    **`:menu`** the choice made in it, both *live* relations, held in the browser. When the
    sheet is accepted each argument is read from the element that carries its live source
    (`wiki.ui.sheet/live-value`). So a view gathers arguments with the same protocol by
    which a heading index reads a Markdown block.
  - **Natively, the same sheet is a pane tree** (the author's instruction; [[moldable-native]]). `GET
    /api/ui-accept?format=panes` (`co.fwoar.moldable.ui/accept-panes`,
    `co.fwoar.moldable.store/accept-panes`) draws the accepting view as `panes` draws a
    document, with `"title"` and `"args"`. Its `:field` and `:menu` are gadgets with no
    callback: each says `"live"`, the name it provides what it holds under. A port keeps
    what such a gadget holds and reads it when the sheet is accepted, as the browser reads
    `data-live`.
  - **`:model-registry`** is invisible and provides the models that can be asked (a new
    capability, `:models`), for a menu to choose among.
  - **A command that destroys asks first**: a command's `:confirm` is put to the reader in
    a sheet, with what the command was given, before it runs.
  - **A form is data for a port** (`co.fwoar.moldable.ui/form`): its fields are gadgets
    that hold what is put in them (`text-field`, `text-area`, `option-pane`,
    `toggle-button`), each under a live name, and its button names its command and the
    fields it sends. A native port sends `{field value}` last, as the browser's
    `data-form-command` does.
  - **A command can be in a menu bar**: `:menu` names the menu, `:label` what its item says
    (else its `:doc`), `:keys` the key that runs it (`"cmd+opt+i"`). A port with a menu bar
    makes its menus from the table of the window in front, and the item runs the command
    with nothing given, so it asks for what it lacks — an object pointed at, a value in a
    sheet ([[moldable-native]]). The browser has no menu bar and ignores them.
  - `ui/components/refine-page-values.edn` accepts **`refine-page`** (a page, a model, a
    note): issued with only its page it asks for the rest in a sheet.
    `ui/components/file-answer-values.edn` accepts **`ask-file`**, which arrives with a name
    to propose. `ui/accepting.edn` shows the cases.
  - **Writing a note from a sheet** (the author's instruction): the commands **`annotate`** (a
    page, a passage, a note) and **`highlight`** (a page, a passage) mark a passage, and
    **`note-rewrite`** (a note, its text) is `note-edit`'s counterpart where a note cannot be
    edited where it is. All three always ask (`:sheet`), through
    `ui/components/annotate-values.edn`, `highlight-values.edn` and
    `note-rewrite-values.edn`; what they arrive with is proposed. A `:field` with `:lines`
    above one is a text area (a gadget `text-area`), for a note; `:initial` names a source
    whose first value it begins with (the sheet `outbox-settle`); `:code true` on a
    `:field` or `:input` marks a query, ref, schema spec or Markdown source rather than
    prose so native ports turn off smart punctuation and autocorrection. In the browser the selection
    toolbar and the card's ✎ are still how the values are asked for, and what they file is
    these commands (`ticket:3a65e466`; *The browser writes by the commands a port runs*,
    below). A native port asks in the sheets ([[moldable-native]]).
  - **A page's own writing from a sheet** (the author's instruction): **`page-save`** (a page, its
    source, and `base`, what it was read with) through `page-save-values.edn`, a text area
    of the source; **`share-page`** (a page, how it is shown, how many links away it
    reaches, the pages left out, until when, a note) through `share-page-values.edn`
    (*Sharing is the command share-page*, below); **`upload-files`** (files a port holds — a
    value of the kind `"files"` — a name, a note) through `upload-files-values.edn` (the
    ingest page's upload box accepts it where it stands: "A value asked for: `:acceptor`"). The browser keeps its editor, whose
    *save* is the command `page-save` (`ticket:3a65e466`, below); its share dialog is gone:
    the toolbar's Share runs `share-page` (`ticket:816de8e6`).
  - **Asking names its model** (the author's instruction, the author's instruction): there is one
    command, **`ask`** (a question, a model), and one effect, `ask-with`, which asks
    nothing when it is given no model — it never looks for a picker itself. The search
    box supplies both on Enter: what was typed, and the value of the picker beside it
    (`data-enter-with="ask-model"` on the field names the picker's `data-field`; the
    framework's Enter gadget adds that field's value after its own), so a question
    typed there is asked at once with the model shown. Run with either lacking — from
    the palette, by ⌘K, in a port that has no top bar, or where no picker is drawn —
    it asks as any command does (the author's instruction): the sheet its signature makes. The
    model argument says its kind (`[:model :any "model"]`), and `model-editor.edn`, the
    view that `:edits` a `"model"`, is what asks for it — the models as the registry
    lists them in a menu, the one chosen last to begin with, shown before anything is
    asked. No view `:accepts` the command; any other command that takes a model can say
    the same kind. Its answer is
    drawn by `ui/answer.edn`, a `:markdown` whose `:text` is the slot `text`; a piece of
    Markdown text is drawn natively too, as a document (the capability `:markdown-doc`, the
    framework's in GitHub's dialect, the wiki's in its own, its wiki links the pages they
    name). `POST /api/ui-panes {name, state}` draws a UI's pane tree as `GET
    /api/ui/<name>?format=panes` does, for a state too long for an address (an answer).
  - **In the page view** three things the hand-written viewer asks in other ways go through
    this: the page's *refine* button issues `refine-page`, so the model and the
    note are asked in a sheet over the page (the hand-written view puts a setup panel in the
    article's place); *save to wiki* asks the page's name in a sheet (for `prompt()`); and
    trashing a note confirms in a sheet (for `confirm()`).
  - **A sheet shows every argument of its command at once** (the author's instruction): what the
    command already has is what a field holds to begin with — the page being refined is in
    the sheet with the model and the note — and a command marked `:sheet true` always asks
    so (`ask-file`: the name it arrives with is a proposal).
- **What the designer's Ask checks** (the author's instruction: "How does the ask tool here verify
  the results? Here it generated empty queries"). A model's answer is a list of designer
  commands; before it is taken it passes three tests, and may be asked again.
  - *It can be read*: an answer that is not valid JSON is first read again mended
    (`prompt/lenient-json`: a trailing comma dropped, a bare `nil` made `null`, brackets
    and a string left open closed — never anything inside a string) before it goes back
    to the model (the author's instruction).
  - *It can be applied*: the commands are run on a copy of the document.
  - *It is well formed and its queries run* (`verify`): the copy is checked (unknown
    components, props, sources, slots) and drawn, and a query that throws is a problem. Any
    of these — or an answer that could not be read even mended — goes back to the model up
    to twice (`max-repairs`), each time with what was wrong; an answer still wrong is not
    used.
  - *It shows something* (`advise`, new): a source the answer added or changed whose query
    finds nothing, and a graph, tree or timeline given a source with no entities in its
    columns, are found by running and drawing the copy. The model is told once and may look
    at the data again and correct itself; what is still so afterwards does not refuse the
    answer but is said to the reader with it ("…but the source :types finds nothing").
    Before this, an empty result was only shown to the model with a request to correct it,
    and not at all to a model that had already looked something up.
  - The requests form a short history, not a conversation: each Ask sends the system
    prompt, the components, the graph's schema, **the document as it now stands**, the new
    request — and the designer's last eight requests of the session with what became of
    each (accepted, taken, discarded, set aside by an edit of one's own, no change, could not
    be used — and why) and the commands it was (the author's instruction). The history is kept in
    the designer's memory (`:history`, sent as `history` to `POST /api/ui-prompt`), so it
    lasts until the designer is opened again; the prompt says a discarded proposal was not
    wanted and what was accepted is already in the document. Within one request there are a
    few rounds: up to three look-ups, the showing of what the proposed queries find, one
    correction when the result shows nothing, and up to two when it cannot be used.
    (The viewer's Ask over the wiki is the same: each question stands alone; *refine* passes
    the last answer as a draft, not the exchange.)
- **How a graph's nodes are named** (the author's instruction). There is no title column: a row of a
  `:graph`'s source is `[entity entity]`, or `[entity label entity]` with a string that labels
  the *edge*. A node is labelled by what its entity is called (`wiki.graph.core/describe`): a
  page's title, a log entry's date and title, a transaction's label — and now a **type's
  name** and an **attribute's ident**, which before were drawn as `#<id>`. A column counts as
  nodes only if it holds entities or node refs; one of names draws nothing.
- **Footnotes are drawn as the viewer draws them.** `wiki.markdown.wiki` now writes
  marked-footnote's markup exactly (since job 12 through the GFM construct's drawing
  options, the construct itself GitHub's: "Two choices of the dialects", above) (checked against the viewer's own output): numbered
  references with `footnote-ref-<id>` ids (`-2`, `-3` for a note referred to again), the
  notes under a "Footnotes" heading only a screen reader hears — which the heading index
  lists, as it always has — each with a link back to every reference. `bin/wiki
  markdown-check` leaves that heading and the extra links out of its count (commonmark-java
  has neither); its totals are unchanged.
- **Regions.** The viewer's shell has places — the article, the rail's two indexes, the
  margin, the backlinks — and a page's parts go in different ones. **`:region`** names the
  place its children are drawn for (`[:region {:name "toc"} [:contents …]]`), through the
  capability `:place`; `wiki.ui/render` returns what each drew as `:regions`, and
  `GET /api/ui/<name>` as `"regions"`. Shown alone (`/ui/page?page=<ref>`), a UI's regions
  simply follow one another. `ui/page.edn` is the five regions of a wiki page.
- **First render whole, then adopted** (the author's instruction). Asked for a page with
  `?view=page`, the server draws `ui/page.edn` and puts each region in the shell's element
  of that name (`wiki.server/fill-shell`), marking the article with the page drawn
  (`data-drawn`) and sending the page's command table with it. The viewer adopts it
  (`wiki.ui.client/show-page`): it draws nothing and asks for nothing — no drawing, no page
  text, no note files — and attaches the page's behaviour to what arrived
  (`wiki.ui.page/behave!`). When a link is followed, the drawing of the next page is asked of the
  server once (`/api/ui/page`) and its regions put in place the same way.
- **Where this stands.** The page view is **the default** since the author's instruction, and
  since the author's instruction the only one: the hand-written view and `?view=classic` are gone
  ([[viewer]]), share links included. (What follows records how it was held to the
  hand-written view while both existed; those comparisons are now checks on the page view
  alone — that what is beside a page agrees with the page, that each kind of source page is
  made as it should be.) The browser tests hold it to the same fifteen checks
  of behaviour as the hand-written view (`pageBehaviour` in `test/ui/e2e.mjs`), compare the
  two views' rail, margin, backlinks, headings and marks element for element, and check
  that the first render is whole and nothing is asked for; for sources they compare the
  whole article character for character. Known differences, all from the
  Markdown engine and none from the view: emphasis inside a mark is drawn as emphasis
  (`marked` leaves the asterisks), a paragraph's trailing space is dropped, a formula sits
  in a `span.math`, and a query block arrives marked as prerendered. Not yet components:
  the selection toolbar and note panel's markup (the shell's own; their behaviour is the
  component's). Every kind of page has the view: wiki pages, sources,
  raw files, folders, the index, the log, the facts and federated pages. `marked` and commonmark-java still draw every
  page by default.
- **Invisible components** (the author's instruction). A component of kind `:behaviour` draws
  nothing a reader sees: placed in a document, it turns something on for that UI, as the
  non-visual components of a Delphi form do. What it turns on is an enhancement a script
  adds to what was drawn; the component only leaves the mark that asks for it (a hidden
  element naming the behaviour, `wiki.ui/behaviour-mark`), so it stays within the rule that
  a component adds no listeners, and the server and the browser still draw the same. Where a
  UI is designed, an invisible component shows as a badge, so that it can be picked and
  moved, and the palette lists the kind. The first was **`:link-cards`**, which turned link
  preview cards back on in a UI that held it; it is gone, the cards being the page view's
  `:hover` translators (*The hover gesture*, below; the author's instruction).
- **The hover gesture** (the author's instruction). Beside `:select`, `:describe`, `:menu` and
  `:drop`, a translator may name `:hover`: a mouse come to rest on a presentation (380 ms,
  `co.fwoar.moldable.client`'s `hover-rest`) runs the `:hover` translator the table in force
  has for it, as a click runs the `:select` one, through the same `fire!`. A finger's
  pointerover is not a hover, a mouse that moves on before it rests runs nothing, and an
  object being pointed at for a command is not hovered. What a hover runs is not in the menu
  (`interact/menu-items` leaves it out) or the pointer line: what it shows lasts only while the
  pointer stays, and a touch screen has no way to it — so a hover is never the only way to
  anything. What it shows, and when that goes, is its effect's: the wiki's `link-card` and
  `note-card` (`wiki.ui.preview`) show a page's card or a note's beside the presentation, and
  put it away when the pointer leaves link and card. Only `ui/page.edn` has such translators
  (`{:from :entity :gesture :hover :command [:link-card :object]}`, and `:footnote` for a
  note's reference, a presentation the wiki's Markdown now draws on its `<sup>`), so a wiki
  page has cards and nothing else does: a view whose links are its data has none
  (the author's instruction). Nor does the frame around the page: a place (`:place`) is marked
  `data-place`, and a presentation in no place — the sidebar's catalog — is the frame's,
  where only the frame's own table is in force (the author's instruction, the author's instruction).
- **Every event is heard once, on `<body>`** (`ticket:2e2b1a17`, the author's instruction,
  the author's instruction). What was a listener on a UI's root, the shell, a sheet or a menu is a
  handler registered for that element (`co.fwoar.moldable.client/hear-on!`, in a `WeakMap`);
  the one listener `<body>` has for each type walks from `ev.target` out through its
  ancestors, running each one's handlers — the browser's bubbling done once: the innermost
  first, and a handler that stops the event's propagation stops the walk. An event that does
  not bubble (a pointer leaving an element, a dialog's cancel) is captured and given to its
  target alone. Whose an event is is decided as before: a root acts only on what is its own
  (the nearest listening root), the boundary between frames that js-clim's demo frames found
  they needed (`raw/wine-inventory-project-docs/decisions.md`, "Demo Frame Isolation"). And a
  translator applies only where what registered it drew the presentation (`env-of`, for every
  gesture): **a context registers its table on the element that holds what it drew**
  (`client/context!`; `ticket:d964f905`, the author's instruction, the author's instruction,
  the author's instruction) — the frame on the shell, the shown UI on each place it fills — and a
  presentation, which registers none, is answered by the nearest context around it. The
  frame's own presentations (its sidebar) have the frame's table; what the page drew, the
  page's; a UI shown alone, or a sheet raised over one, the shown UI's. Of js-clim's other lessons the loop already kept two: the innermost presentation a
  gesture does something to answers it (its *presentation bubbling*), and nothing stops what a
  native control does.
- **Named command tables, held by panes** (the author's instruction, the author's instruction): as CLIM
  defines command tables that inherit from one another, a frame defines named tables of its
  own (`:ui/tables {name {:doc :inherits [name …] :commands {…} :translators […]}}`), and a
  pane of its layout (`:sidebar`, `:main`, `:rail`, a `:place`) says which one whatever is
  displayed in it inherits (its `:table`). A document the frame shows is read as it is shown
  (`co.fwoar.moldable.ui/in-frame`: the tables of the panes its regions are put in —
  a UI without regions is put in the frame's article — kept *beside* the document, so what
  it says itself stays its own and is checked as its own, while what it inherits is checked
  where it is defined); its table is its own commands over the panes', nearest first, over
  the table every UI has, and its translators come before theirs. Every side reads it so:
  the server (`store/read-doc`, `store/frame-document`), the browser's renderer
  (`wiki.ui.local`, given the frame's source beside its table in `#shell-ui`), a native
  core (its `panes`, `applicable` given the frame's source). The frame's bar is made of
  its own commands and those of its tables, each shown as the shown document's answers say.
  Here `ui/shell.edn`'s `:main` holds the table `:page` — Edit, Share, Refine, Similar,
  Annotate, Highlight, the notes in the margin and their editors, the page's editor, the
  link cards — so what is shown in the main column has them, the sidebar does not, and the
  table every UI has keeps what is the frame's own (routes, search, ask, open, the
  palette). `:page` inherits `:main`, the column's own whatever it shows: Home, End, Page
  Up and Page Down, each the framework's `[:scroll where]` (the author's instruction; [[viewer]],
  "Keys that page through what is read"). **A command that does not apply where it is inherited is disabled there**
  (the author's instruction): its `:when`, answered for what is shown, says so.
- **Presentation views** (the author's instruction): as CLIM draws any object in a *view* (a textual
  view, a menu's), `co.fwoar.moldable.views/presentation-html` draws a presentation in a view
  by name — a multimethod, so a view is one method. The first is `:link`: the object as a link
  to its address under what it is called, the presentation's attributes on it. The sidebar's
  catalog (`:catalog-drawers`) presents each page in it, so its links are presentations of the
  pages, drawn as they always were (an apostrophe in a title is now written `&#39;`, the
  library's escaping, which reads the same). The browser suites hold it: the framework's (a resting mouse runs it, a
  finger or a mouse that moves on does not, the menu leaves it out) and the wiki's (a page's
  link shows its card, the catalog's shows none, a finger none).
- **Touch** (the author's instruction). A touch screen has no right button and no hover, and what
  those give a mouse must not be lost there. Holding a finger (or pen) on a presentation for
  half a second raises the same menu a right click does — the menu gesture by another
  route (`long-press!` in `client.cljs`): a finger that drifts more than a few pixels is
  scrolling and raises nothing, and the click a finger makes on lifting neither follows the
  link nor closes the menu. The menu is also where a touch reader finds what the hover line
  tells a mouse (each command with its name), is kept inside the window, and has rows a
  finger can hit. The system's own link preview is turned off on presentations so that it
  does not cover it. Not covered: the designer, whose drag and drop is the browser's, which
  a touch screen does not have.
- `math.cljs` — not part of the UIs, but in the same bundle: LaTeX math for the viewer's
  Markdown ([[viewer]]). It is the bundle's one npm dependency, KaTeX, which shadow-cljs
  compiles in from `node_modules` — the way to bring a JavaScript library to the browser
  here, in place of a vendored script.

`scripts/build-ui.sh` compiles them (shadow-cljs build `:ui`, advanced) into the one
script `libs/wiki/resources/viewer/ui.js`, which is **committed** — the viewer is served as files, and the
deployed container cannot compile — and stamped with a hash of its inputs, which
`check-links` verifies as it does the graph store's bundle. It exports `showUi` for the
viewer's router. The server stays the one place a document is read, checked, edited
and drawn; the browser holds no EDN.

`test/ui/run.sh` is the end-to-end test: this knowledge base's server on a spare port
and headless Chrome, driven over the DevTools protocol with no dependencies, through
the index, presentations and translators, state and accepting an argument, the
inspector's panes, and the designer from a new document to a saved file. It was
written against the JavaScript and passed unchanged on the port.

**The browser tests wait on conditions, and no wait is without a bound**
(`ticket:4013b1a2`, `ticket:6de1a48d`, the author's instruction). Checks that passed alone
failed now and then on a loaded machine, and one run stood still for 25 minutes with
nothing to learn from it. Both tests — this one and the framework's own
(`libs/moldable/test/run-browser.sh`) — now stand on one module,
`libs/moldable/test/cdp.mjs`:

- **A wait is for something.** `until(() => …)` in the page ends when its condition
  holds; its bound (60 s, `E2E_UNTIL`) only turns "never" into a failure, so a bound
  written at a call is raised to it — a loaded machine answers late, not never.
  `idle()` waits until the page has drawn a frame and has nothing out with the server
  (the module counts the page's requests, each until its body has been read and what
  waited on it has run). `never(f, ms)` is the one wait that lasts its whole time: a
  check that something does *not* happen.
- **A time written in a check is the page's own time, then the server's answer.**
  `wait(150)` is for what the page does by itself in a time — a long press, an
  animation; the page's timers and the check's are on one clock, whatever the load —
  and then, having waited, it waits for whatever was asked of the server meanwhile.
  So no time in a check is a guess at how quick the server is.
- **A place is taken when the page is still.** A real click or a hover is made where
  the element is once it has been in the same place for two frames: a page still being
  drawn moves what is on it. (A link's card shows only if the pointer is still over
  the link when the answer comes; a hover made while the margin was being laid out
  missed.)
- **A graph is pointed at once it is live.** A drawn graph answers a pointer only
  after the script has made it live, which is later than its drawing and later than its
  mark being taken off: a check waits for its simulation to be counted as started
  (`uiGraphSims()`, `co.fwoar.moldable.force`), or moves the pointer until the tip shows —
  not half a second (both failed in a run slowed on purpose).
- **Nothing waits for ever.** A command to the browser is answered within `E2E_BOUND`
  (300 s) or the run stops with status 3, saying the line of the test that waited,
  what the page was asking the server for and for how long, and the page's last
  console lines and uncaught errors; the run script then asks the server's JVM for its
  threads (SIGQUIT). The server's log of any run that failed is kept and its file
  named; a wait in the page that runs out says what the server then owed the page, and
  the server is asked for its threads at that moment (three times in a run at most) —
  so a slow server and a page that was never going to draw can be told apart. Chrome exiting, the page
  crashing or the connection closing ends the run at once instead of leaving every
  later command unanswered. A dialog of the browser's own (`alert`, `confirm`,
  `prompt`, the "leave this page?" of a designer with unsaved changes) stops a page
  until it is answered, and nobody was there to answer it: it is accepted and said in
  the output.
- **A check that fails says which wait ran out**, and so does one that passes (that
  one is a `never` written as an `until`). `E2E_TIMES=1` says how long each part took.
- **The test is in parts** (`if (part("the inspector")) {`), each opening the address
  it needs: `UI_E2E_ONLY="inspector,the designer" test/ui/run.sh` runs those whose
  titles contain one of the names, and `UI_E2E_REPEAT=20` runs them that many times
  on one server and counts what failed in how many runs — the way to see whether a
  check that fails now and then still does. A part runs by itself, or says which
  earlier parts it stands on, and those are run with it (the designer's, on the part
  that makes the view its design link belongs to); what several need (a constant, a
  helper) is declared outside the parts.
- **A slow machine can be had on purpose**: `E2E_SLOW="cpu=4,latency=400"` slows the
  page's own work fourfold and delivers every answer 400 ms late. A wait on a
  condition passes however slow; a wait on a time does not.
- **The two comparisons of the renderers are made on one graph.** The browser draws
  from the graph it loaded with the page, the server from the graph as it is: a
  knowledge base that changes meanwhile (a ticket filed, a commit by another session)
  made "the browser draws every UI as the server does" fail through no fault of
  either. The test reads `/graph.json` before and after and compares again if it
  changed, three times at most.
- **The comparison of the search view is made again when it differs.** The server's
  drawing and the browser's are of two searches, and a hybrid search asks the
  embedding server, which is shared: it falls back to words alone when that does not
  answer and ranks otherwise when that answers otherwise (seen under load: two
  searches a moment apart, two orders). Drawings that differ are compared again on a
  fresh page, five times at most, each time saying whether the search itself was seen
  to change; renderers that differ, differ every time. A difference is shown where it
  begins, as the other comparisons show theirs.

Three faults the old test had hidden were the program's. The first was the client's: **only the drawing last asked for is
drawn** (`client/redraw!`). An answer carries the state it was drawn in, and two
requests' answers may arrive in either order; one that came after the state had
changed again put the earlier state back — until the later answer arrived, or for
good if that had arrived first. A choice made while the last one's drawing was still
on its way was undone. The test holds it by keeping the first of two answers back
until the second has been given to the page.

The same fault stood one level up, in the viewer's shell: **a page's drawing is drawn
only while it is still the page asked for** (`wiki.ui.shell/show-page`: no page asked
for after it, and what the viewer says it shows — `state.current` — what it showed
then; not the address, which a command that shows a page sets afterwards). A page whose answer was slow
was drawn over whatever had been opened meanwhile — the list of UIs, the graph,
another page — and the viewer told it was showing that page. Seen once in the test at
a load average over 500 (`/raw:papal/mh.md` drawn at `/ui`), and held now by keeping a
page's answer back until the list of UIs is open.

The third was the renderer's, on both sides: **a pane that is kept is kept apart from
the same node's HTML** (`cached-eval` in `co.fwoar.moldable.ui`). The retained output
records of a pane tree were named by the node alone, and a component that makes its
pane may take a child's pane *and* draw the same child — `:standoff` reads the text
drawn before the document it marks. Whichever was made last answered for both when the
child was kept and what holds it was made again: the second time a source's or a raw
file's pane tree was asked for, the title's pane was the string `<h1>…</h1>`, which no
port can draw as a pane. The comparison of the two sides' pane trees never saw it,
because it asked both sides in the same order — an HTML drawing, then the panes — on
one page; made on a fresh page each (so that it could be made again when the graph
moved), the browser's tree was the second asked for and the server's the first, and
they differed. A node's pane is now kept under its own name (`<uid>#pane`);
`a-pane-kept-is-not-answered-with-the-nodes-html` holds it in the framework's tests.

**A drawing says when it is done** (`ticket:3d310ca7`, the author's instruction). The tests'
waits on conditions are safe but ask the same question over and over, and say nothing of
what the page is doing. The client now says it itself: `client/when-drawn` — to a
plugin and a test `window.moldable.drawn()` — is a promise of the drawing in flight
having been applied. What the page does on its own account is counted from when it
begins to when it ends (`client/busy!`): a command from the moment it is issued to
the end of its effects and of the drawing they asked for (`run-command!`), a drawing
asked of the store (`redraw!`, a UI shown at its address), what a drawing asks for
once it is on the page (which of its commands apply — `load-applicable!` — and the
view a panel shows, `draw-panel!`), the rest a field typed in waits for before its
command, and — counted by the application with the same function — the wiki's page,
search and similar-pages requests (`wiki.ui.shell`). The promise is of the moment
nothing is counted, taken once the tasks already queued have run (a deferred, as the operator suggested — the author's instruction — the
pattern of `Promise.withResolvers`, made when it is first asked for and resolved
once); with nothing in flight it is resolved already. **A command that has stopped to
ask the person for something is not in flight while it waits** — an object to point
at, a sheet to fill in, a confirmation: the page is then as done as it will be until
the person acts, and the promise resolves with the question on the page. (A sheet an
application's own effect asks and waits on — `client/ask!` — keeps its command in
flight until it is answered: there a test waits for the sheet, a condition.)

The promise resolves; it does not reject. Its value is `{superseded: n}`: how many
drawings were asked for meanwhile and not drawn because a later one was. The
ticket proposed that a superseded drawing's promise reject, so that a test learns of
it and does not time out; what a test waits for is the drawing that took its place, so
the one promise follows through to that and says the count — it cannot time out for a
supersession, and a check that cares reads the number.

In the tests the promise is `drawn()` (`libs/moldable/test/cdp.mjs`), awaited over the
DevTools protocol like every page expression (`awaitPromise`), bounded like every wait
and saying so if it runs out. The framework's test has no time left in it: its ten
`wait(N)` are `drawn()`. In the wiki's, `tap` and `changed` (a click or a change whose
command has run — some sixty uses) await it in place of 60 ms, and so do the waits
that followed a command's own condition. The designer's settling in try mode is
counted the same way (`ticket:612623e1`): the draft a designer asks of the server
(`apply!`, whose answer redraws the canvas) and a graph's layout (`hydrate!` counts
the promise of the simulation, which settles once the graph's script is loaded and the
simulation started) are `busy!`, so six more `wait(N)` of the designer's are `drawn()`.
What remain of the wiki's `wait(N)` are of two kinds, none of them a guess at the
server: what the page does in a time of its own (a long press, a hover's delay, an
animation, a scroll), and what `app.js` and the annotation code do outside the command
loop.

The second of those kinds is now counted too (`ticket:0ec64c6a`), by the wiki through
the same `client/busy!`. **The viewer's start**: from `ui.js` loading to the end of the
first route `app.js`'s boot asks for (`window.route`, which `wiki.ui.shell` gives it, the
end of the start beside `route/dispatch!`) — before it the catalog and the session are
still being fetched, and a test that awaited `drawn()` on a page just opened would have
been told at once that nothing was in flight. **The page's behaviours**
(`wiki.ui.page`): the selection's toolbar, raised a moment after the mouse is let up;
the notes placed in the margin a frame after they are asked for (`soon`); the
animations under way when a page's behaviour is attached that will end (the article's
entrance, a note's flash: `Animation.finished`), after which the notes are placed
again; and moving a note to the trash, whose command is in flight till the page is
being loaded again. The rest of the page — routing, the notes' commands, filing a
passage — already ran through the command loop and was counted. So the waits after a
page is opened, after a route, and around the notes and the selection's panel are
`drawn()`, forty-two of them; 41 `wait(N)` remain, each of what nobody counts: a time of
the page's own (a long press, a hover's delay, a resize), the section being read
marked a frame after a scroll by the framework's watcher, Ask's answer streaming, a
page being loaded again, and the designer's try mode (another ticket's).

**A request that is superseded is aborted** (`ticket:078c3b07`, the author's instruction).
The guards above drop an answer nobody wants when it arrives; the request still ran,
on the server and on the wire. The framework's fetch helpers now take fetch's own
options (`dom/fetch-json`, and `dom/post-json` with a third argument), `:signal` among
them, and `dom/supersede!` gives the signal for a request while aborting the last one
made on the same line — an atom for one line of requests, a WeakMap and an element for
a line each. A request aborted rejects with the abort (`dom/aborted?`), which every
handler here passes over in silence: it is not an error to show. (`fetch-json` used
to turn any failure to read an answer into an empty answer; an abort while the answer
is being read is now an abort.) The lines:

- **a UI's drawings** (`redraw!`): a drawing asked for while another is on its way
  aborts that one's request; showing another UI at its address ends it too;
- **what applies** (`load-applicable!`): asked again — the page was drawn again — the
  earlier request is aborted. Its answer had no guard: the later to arrive won, which
  could be the earlier asked;
- **a panel's view** (`draw-panel!`, a line for each panel): a tab's view asked for
  again before it came — the UI drawn again meanwhile — aborts the first request; the
  signal reaches the host's `:view-html` in what it is asked with (`:signal`), so the
  request for a view's data (`co.fwoar.moldable.local`) ends as well;
- **a completing field** (the effect `complete`, a line for each field): typed in again
  before the answer, the request for the text before is aborted;
- **the sheet that follows its fields** (`follow-sheet!`): made again before it was
  drawn, the earlier request is aborted;
- **what the wiki's article shows** (`wiki.ui.shell`: `show-page`, `show-search`,
  `show-similar`, one line for the three): a page, a search as it is typed or the
  pages like one asked for while another of them is on its way aborts that one.

The arrival guards all stay: an abort can come too late to stop an answer already
read. Each line but the sheet's has a browser check that counts the aborted requests
(the tests' fetch counter now lists them, `__e2eNet().aborted`). A plugin's
`fetchJson(url, opts)` passes `opts.signal` through.

Not done, and why: **a link's card** keeps the promise of its drawing for the next
hover of the same link (`link-preview`), so an answer that comes after the pointer has
left is not unwanted; **`app.js`** fetches without a signal and nothing is added to it;
**`wiki.ui.local`** (a share's own drawing) reads files it keeps for good, with nothing
to supersede; and **the server does not stop work it has begun** — http-kit's
synchronous handlers are not told that the browser went away, so stopping would need
each handler to poll the channel, which is not cheap; an aborted request frees the
connection and the browser's attention, not the server's thread.

## A page that follows a job follows a stream

What a page shows of a job under way on the server (a cleanup's steps, a task run's events,
an answer being written, a rebuild's end) comes as **Server-Sent Events**, never by asking
again and again (the author's instruction, ticket:691155aa). The server writes `data:` frames, one
JSON value each, over HTTPS and over Iroh alike: over Iroh the body is written as a stream
(`:co.fwoar.moldable/stream`), which the transport flushes chunk by chunk. How a stream is
read is the library's: `co.fwoar.moldable.stream/frames` (portable, plain string search, no
regular expression) takes whole frames off what has come and leaves the rest for more, and
`co.fwoar.moldable.sse/follow!` (the browser's) opens one by POST and gives each value to a
function until it ends — the Ask box, a task run and a cleanup all read theirs with it. The
address is the caller's, so nothing of an application's routes is in the library.

## Work going on: workflows and followed sources

A UI that shows work going on in the background — a task run from asking to done, an
upload being ingested — is made of two primitives of the library, `co.fwoar.moldable.progress`
(ticket:4fd2ffc8: "frames need better Views all around: we should use this as an opportunity
to evolve the UI system to be useful for real applications/workflows", the author's instruction).

**A workflow is data an application registers**: `progress/workflow!` names an ordered set
of steps, each said in words, and either awaiting one action (`:awaits`, what it waits for)
or following by itself once the step before it is done. How far one has come is what is
known of its steps — a source of rows `[step state]`, a query like any other — and
`progress/progress` settles the rest by the order: a step known done, skipped, failed or
running is that (where two rows say it differently, the most it is known to have come to:
done over skipped over failed over running); the first that is not is *awaiting* its action, or *due* where it follows by
itself; the steps after it, and those after a step failed or running, are *pending*. The
`:workflow` view (`{:of <name> :source …}`) draws it, a line a step with its state and what
an awaiting step waits for; its pane carries the steps as data, and a native port draws them
(`WorkflowPane`) and decides nothing. The wiki registers two (`wiki.task-run-ui`): `frame-run`
— the worlds fill their frames, the judge chooses, the world chosen is verified, its plan
checked, then approved (awaiting the reader), the cleanup follows — drawn by the view
`frame-run-progress`, at the head of a world's Run and Plan views; and `ingest` — filed,
drafted (awaiting an agent or a run to take it), applied — drawn in `ingest-brief`.

**Where a task run stands is in the graph while it runs**: the run's record is written
again each time its stage changes (`wiki.task-runs/stage`, from its events: starting, its
worlds running, judging, verifying, checked — `:task-run/stage`), with the world it chose
as soon as it is chosen and the upload it was taken for (`:task-run/item`). So a world's
Plan, before its plan is recorded (the verification still being asked of the model), says
that the world is being verified, where its figures alone said "—" as if the plan were
empty, and an upload's view says where its run has come to ("its run"). A run's worlds
before the judge chooses are not yet linked to it: what a world shows of the run begins
with its being chosen.

**A source followed changes while it is shown** (`:follow true` beside its `:query`): the
view that draws it says so (`data-follow`: the query, its inputs as refs, a rule set by its
name), and the browser's `co.fwoar.moldable.follow` asks the application's stream of it —
`POST <api>/follow`, the page's one stream of Server-Sent Events (below), the library's
`co.fwoar.moldable.follow`: its rows now, then again whenever they change over the graph the request may read, asked every
second, with a keep-alive — and draws that view's body again from each payload
(`progress/payload`: the rows as data, the cells as HTML, a table's body as the server draws
it) by the drawer of its kind (`follow/drawer!`: stat, list, table, workflow), by its
difference from the last drawing; nothing else of the UI is drawn again, and a source no
drawing follows any longer is let go of. So an ingest request moves from waiting to ingested,
its status, its stages and the pages that cite it change as it is taken, drafted and applied
(the operator: "The ingest view also needs to update automatically when the item is actually
ingested", the author's instruction), and a world's run shows its steps done as they are, wherever
the UI is shown — a UI is not a page (the author's instruction). The task run's own events and a
cleanup's steps stay streams of their own (`wiki.ui.task-run`): they are a job's log, not
what the graph holds, and are a live relation followed by their lists as before; the runs'
table is a followed source.

**A client follows every source it shows on one stream, opened once and kept**
(ticket:acf33e88; the operator: "there should be a single websocket or SSE stream that feeds
live updates from the backend that are then routed by the frontend", the author's instruction).
A browser holds at most six connections to a server over HTTP/1.1, and a stream holds one
for as long as it is open. With a stream for each source, choosing an upload on the ingest
page (its inspector's views follow theirs) opened seven or more, which left no connection
for anything else, so the page a link led to next was asked for and never came
(ticket:33e6c7ef; ticket:3534d2fb, the author's instruction). A stream for each page, opened again
whenever its set of sources changed, still opened and closed one on every navigation, and
the native apps opened one for each followed pane. So now there is one stream per client:

- `POST <api>/follow {sources?}` opens it: Server-Sent Events, first `{type open, stream
  <id>}`, then each source's payload with its `key`, now and again whenever it changes, and
  `{type alive}` now and then. The sources followed when it is opened come in its body.
- `POST <api>/follow/subscribe {stream, sources [{key, query, inputs, view, …}]}` and
  `POST <api>/follow/unsubscribe {stream, keys}` change what it carries: small requests
  that answer at once (`{stream, keys}`). The stream is never opened again for them.
- It is SSE, not a websocket: updates go one way, and SSE already runs everywhere a source
  is followed — the browser, the library's own app, the native apps over Iroh, which would
  need an upgrade path for a websocket.

The server reads the graph once a turn for each stream (every second, or at once when a
subscription comes), over the graph the request that *opened* the stream may read, and
sends only the sources whose payload changed. A subscription is taken only from the token
that opened the stream (403 from any other, whatever it may read): so nothing asked against
a stream widens what it reads, and no token reads through another's. A stream the server no
longer has (it ended, its reader gone) is answered 410, and the client opens another with
all it follows; a stream ends when a frame cannot be written (a keep-alive makes sure a
reader gone is noticed) or after an hour, and its subscriptions are forgotten with it.

What to ask is said once for every port, in portable code (`progress/stream-requests`: from
what is followed, what the server carries and the stream's id, the requests to send;
`progress/stream-event`: whose an event is; `progress/stream-refused`: what a refusal
means). The browser's `co.fwoar.moldable.follow` keeps one stream for the page's whole life:
`sync!` subscribes what a drawing follows and lets go of what it no longer shows; as another
address is about to be shown (`follow/leave!`, a hook of `dom/leaving!`) what the drawing
being left followed is let go of, and the stream stays. Each event is handed by its key to
the views that follow it. A stream that the server ends once it is open is opened again
at once. One that is lost — the connection gone, whether before it opened or after (Safari
says "Fetch API cannot load … due to access control checks"), or the server unable to
answer (a 5xx), or one ended before it opened — is opened again after a wait of *full
jitter*: drawn evenly from $[0, 1\,\mathrm{s} \cdot 2^n)$, the bound capped at thirty
seconds, $n$ the tries since a stream last opened, which go back to nought when one does
(`progress/stream-lost`, `progress/reopen-wait`; the author's instruction: "reconnect, with
exponential backoff + jitter"). Every page a server streams to loses
it together when the server restarts or the network goes; a wait drawn from the whole of
the bound brings them back spread over it rather than in waves at each doubling, and the
doubling bound still asks a server that is down long only rarely. Meanwhile the views stay
as they were drawn, and say nothing. Only a refusal turns the sources off: a stream the
server refused as it was opened (400, 401, 403, 404, 410: `progress/stream-refused`, as
for the requests against a stream — `sse/follow!` gives `on-error` the status where the
server answered one), or a subscription refused (404, 403), leaves its views saying they
are not followed. Each opening has a token of its own, so an event that comes late on a stream let
go of is not drawn. A share link has no stream: its `/api/` answers 403, and its views say
so. The native apps do the same through the core ([[moldable-native]]).

**An address on its way says so** (`co.fwoar.moldable.route/navigating!`, ticket:3534d2fb).
The address changes at once, and what it names comes when its drawing does. Meanwhile what
is drawn belongs to the last address and must not pass for the new one's. So if the drawing
has not come within a quarter of a second, the place it will fill is marked busy
(`aria-busy`, `data-navigating`, dimmed by the stylesheet), and a line before it says
“Opening” and the address. The marks go when what the address asked for has been drawn
(`client/when-drawn`) or when another address is asked for.

**Any application serves the stream, the library's own included** (ticket:3384d2a3, the
operator: "the library's own app has no endpoint for following, so a followed view fails
there", the author's instruction). How a source is read again and its rows sent when they change
is the library's (`co.fwoar.moldable.follow`, the server's side beside the browser's
`follow.cljs`; the stream itself `co.fwoar.moldable.sse/response`, a response whose body is
`:co.fwoar.moldable/stream`, so a handler stays a function of a request). The framework's
own app (`co.fwoar.moldable.app`) answers `POST /api/follow` (and its `subscribe` and
`unsubscribe`) under `read` over its project's
snapshot, which is built again when a file of the project changes — a fact asserted while a
view is shown is drawn in it — and `co.fwoar.moldable.run` writes such a stream to http-kit's
channel as it is made (`sse/http-kit`). The wiki's server calls the same function and keeps
only what is its own: it reads over the graph the request's token may read, and before each
reading it notices what the command line wrote to the journals (an upload taken or done),
beginning the rebuild that brings the new rows. **A host with no such stream is said, not
hidden**: where `/api/follow` or a subscription to it is refused (404) or fails, the view stays as it was drawn and
says beneath its body that it is not followed (`.ui-follow-off`, the figure marked
`data-follow-off`), rather than looking current.

**A UI is known to show a background action by a source it follows**, declared in its data,
never by its name: such a UI is watched rather than read, and is drawn again as the action
goes on (the operator: "UIs representing ongoing background actions obviously are excluded
from the 'pages don't refresh' rule, which primarily is about actual wiki pages",
the author's instruction). What is read keeps its place, and is only said to have changed (below).
A native port follows them too: a view's pane says what it follows (`"follow"`), the core
says what to ask and makes the pane again from each event, and the Mac and iOS apps open
the stream while the view is on screen and draw what the core made ([[moldable-native]],
"A view whose source is followed"; the author's instruction).

**A view that failed to come says so and offers to ask again**: where an inspector's view
asked of the store does not arrive (a network error — Safari says only "Load failed"), its
panel says the view could not be drawn, with why, and a *Try again* button naming the tab's
own command (`show-tab`), which asks for it again — as a native port's pending view offers
Try Again.

**Long lists are not shipped whole**: a `:list` shows its first hundred rows (or `:limit`)
and says "showing N of M rows"; given a `:shown` slot, a gadget there shows `:limit` more
(the count is the document's state, so it is in the address), as a table with `:views` and a
`:sort` slot does — in the browser and in the pane a native port draws (`ListPane`).

## What is shown is not drawn over by what comes underneath it

A drawing of what is shown may come that nobody asked for: a native port's server answer
after it drew from its copy, the page asked for again when a rebuild of the graph has
ended. **It is never drawn over what is shown by itself** (the operator: "if the current
page update async, it shouldn't reload automatically but should prompt the user to reload
(discreet "reload" note somewhere)", the author's instruction; `ticket:8813a3c2`). What a port
does with it is the framework's to say, and every port asks the one portable function,
`co.fwoar.moldable.interact/underneath` (`{"shown" "whole" "same"}` -> `"keep"` the same
drawing, nothing drawn again; `"draw"` where nothing whole of it is shown yet — nothing, or
a drawing made without what it needed — which is no reload; `"draw"` too where it is the
session's own doing, `"own"`; else `"note"`), the native core through
`co.fwoar.moldable-native.loop/underneath`. **What the session's own command wrote is drawn
again whole** (the operator: "A full reload is appropriate after an edit via the form, but
not an edit from another session or direct file modification", the author's instruction): a port
holds each write a command of its own made, keyed by what was shown (`interact/wrote`: the
browser's shell by a page's ref or a UI's name, a native session by its document's name and
state), and when a rebuild of the graph ends it asks `interact/rebuilt`, which says whether
what is shown is its own doing — then told to `underneath` as `"own"` — and lets every held
write go: what comes after is another's. A change that comes in the same rebuild as the
reader's write is drawn with it. The framework's client tells its host when its own writing
commands succeed (`change`, the schema, a fact, an import: `co.fwoar.moldable.dom/wrote!`,
the host's `:wrote!`). A note keeps what is drawn — and what is
being typed or has been selected in it — and says, discreetly and in the flow, never over
what it governs, what `interact/changed-note` says ("This page has changed.") beside a
gadget naming the command that shows it: the global table's **`reload`** (its effect
`[:reload]`, `{:doc "show what is shown as it now is"}`). It always applies — with nothing
waiting, what is shown is drawn again — and every port does its effect: the browser's client
by the application's `effect! "reload"` where it gives one (the wiki's shell draws the page
kept aside), else by drawing the UI again where it stands (`redraw!`); a native session by
showing the tree that came, or asking the server alone. `co.fwoar.moldable.dom/drawn-as?`
says whether some HTML is what was last drawn in an element, compared with that drawing and
not with the page. Where each port draws the note: [[viewer]] ("A rebuild under way") and
[[moldable-native]] ("Local first").

**Why, and the exception.** A wiki page is read, and drawn again under the reader it would
distract them and could lose their place (the operator: "A wiki page is usually being read
and a refresh will distract the reader and possibly lose his place", the author's instruction): so
content that is read keeps its place and the reader is told it changed. A UI that shows work
going on in the background is watched, not read, and changes as the work goes on
(the author's instruction): `underneath` is told so (`"follows"`: what is shown follows a source,
above) and says `"draw"`; and the views that draw the followed source are kept current by
the stream, not by a drawing that comes unasked.

## From the Glamorous Toolkit

The GTInspector and GT-Examples chapters of
molding-objects-with-the-glamorous-toolkit were read for what a
moldable tool needs beyond components and commands
(the author's instruction). Four things are taken over:

- **Several views per kind of object, found by type.** "Every object is interesting
  from multiple points of view", and the inspector finds an object's presentations by
  its class. Here a composite component may declare the presentation type it
  `:presents`; an inspector component then offers, as tabs, every view that presents
  the type of the object in hand (or a supertype), with a generic "facts" view always
  there. Adding a view of people is adding one file, and nothing lists the views.
- **Drill-down to the right.** Miller columns: choosing an object in a pane opens it in
  the next pane and keeps the path, so "one inspector window holds one drill down
  session". Here the path is a slot of the state, so it is in the address and the back
  button walks it.
- **Molded from within.** The inspector's extensions were mostly written inside the
  inspector, against the object that needed them. The designer should open on the
  object being looked at: "add a view for this kind of thing", with the object as the
  example the view is drawn on while it is edited.
- **Examples.** An example is a small document that exercises components on real data
  and names what it exemplifies (its subjects). Examples are what the palette previews,
  what `/ui` lists under each component, and what `ui --check` draws as a test — the
  book's "documentation that doubles as testing" (the author's instruction).

## Plan

1. **Done:** the document format, checking, the renderer, the open component registry
   and composites, `/ui` and `/ui/<name>` (read-only; documents are written by hand).
2. **Done:** presentations — typed output from every view; the one listener and the
   applicability test; the global command table (open, describe, explore) through
   translators, with derived highlighting, pointer documentation and menu.
3. **Done:** commands, translators (to a command, to a value; query testers) and state
   in the document; sources fed from state; redrawing what changed; input contexts;
   keystrokes; buttons and menus as gadgets.
4. **Done:** the molded inspector — views that declare the type they present, tabs
   chosen by the object's type, drill-down to the right — and examples with subjects,
   drawn as tests, with a collection of them over the wiki's data.
5. **Done:** the designer — commands as the one way a document changes, a canvas that
   is the real UI, outline, palette, inspector, sources, state, saving under the
   `design` operation.
5a. **Done:** the browser side ported to ClojureScript (`libs/wiki/src/wiki/ui/`), with an
   end-to-end browser test.
6. **Done:** drag and drop in the designer — from the palette, and of nodes on the canvas
   and in the outline.
7. **Done:** prompts — a model answers a request with designer commands, drawn as a
   proposal to accept or discard; and a model's explanation of any view's query.
8. Sharing a UI with a snapshot of its data (low priority).
9. **Next** — the component list (the author's instruction): its gaps and duplication filled
   in; one component that draws an object through the one of its type's views the
   document names, chosen at design time, not by the reader (the author's instruction), in
   place of listing each view (`ticket:b93611b3`); `id` and `class` props on every
   component, put on its semantically main element, not necessarily its outermost
   (the author's instruction, the author's instruction; `ticket:1a0c87c2` — **done**, below); and `:el` replaced by
   semantic components (`ticket:3e684d50` — **done** for the frame, below); a suite of
   layout components and one of the others (**done**, *The suite of components*), and a
   designer that wraps the whole page (the author's instruction; `ticket:882b6671` — **done**,
   under *Panes* above).

## Common props, and the frame's parts

**Every component takes `:id` and `:class`** (the author's instruction), code and composite
alike, registered once (`co.fwoar.moldable.ui/common-props`), not per component:

- They go on the component's **main element** — the one that is the component, which
  need not be the outermost (the author's instruction). A component says which with `:main`
  in its registration: a tag (`"table"`: a `:table`'s id is on its `<table>`, not the
  panel around it) or a class (`".ui-panel"`); where it says nothing, or draws no such
  element, the first element it draws.
- The renderer puts them there after the component has drawn (`identified`), by plain
  string code — the same on the server and in the browser, byte for byte. The id comes
  first (it takes the place of one the element has); the classes follow the
  component's own.
- A composite's go to the root of what it is made of. A pane carries both in its
  props, for a port.
- `ui --check` takes them on any node and wants text; the vocabulary lists them on
  every component, marked `:common`, so the designer's inspector edits them; a model's
  prompt says them once, after the components.

**The frame's parts** (the author's instruction, the author's instruction). There is no plain
element component: `:el` is gone. A frame is made of parts named for what they are, so
the document says nothing only a browser could act on, and a port lays its window out
by them:

| Component | What it is | The browser draws | A native port |
|---|---|---|---|
| `:sidebar` | what is beside the main column whatever is shown | `<aside>` | its own sidebar |
| `:main` | the main column | `<main>` | the detail column |
| `:rail` (`:label`) | what is complementary to the content, beside it | `<div role="complementary">` | the window's inspector, once something is placed in it |
| `:place` (`:name`, `:role`, `:label`, `:hidden`) | an empty place, filled by the region of its name or written in by a script; its id is its name | by role: `article`, `navigation` (`<nav>`), `section`, `header`, `footer`, `main`, `data` (a JSON `<script>`), else a `<div>` | the region placed there; nothing for `data`, or for a hidden place left empty |
| `:links` | a navigation between screens | `<nav>` holding its links | a row of links, or sidebar rows |

The wiki's own chrome draws its own element: `:wordmark` its header, `:catalog-drawers`
its catalog box; `:grain` (the paper's texture) and
`:annotation-tools` (the selection toolbar and the note sheet that
`:annotate-selection` raises) are behaviours — nothing a port other than the browser
draws. So `shell.edn` reads as a sidebar of five things and a main column of places:

```clojure
[:region {:name "shell"}
 [:grain]
 [:model-registry {:as :models}]
 [:sidebar {:class "stacks"}
  [:wordmark] [:search-box {:as :search, :models :models, :initial :default-model}] [:links {…}] [:catalog-toggle]
  [:catalog-drawers {…}] [:colophon {:source :indexed}]]
 [:main {:id "main"}
  [:toolbar {:id "toolbar" :source :in-force :without ["ask" "annotate"]}]
  [:place {:name "kicker" :class "kicker mono"}]
  [:place {:name "article" :role "article" :class "reveal"}]
  [:rail {:id "rail" :class "rail" :label "About this page"} [:place {:name "toc" …}] …]
  … [:router {…}] …]
 [:annotation-tools]]
```

What the server draws from it is what it drew from the elements, byte for byte, but
for one hidden wrapper the router's mark no longer has (`#shell-behaviours`: nothing
read it) — so the stylesheet, `app.js` and the browser checks are as they were. The
`id` and `class` left in the document are the ones the viewer's stylesheet finds
things by.

## The suite of components

What a document is made of, by what each is for (the author's instruction,
the author's instruction: a useful suite of layout components and one of the others, in
place of a list that grew a component at a time; the author's instruction).

**Layout** — containers; each takes any components as children:

| Component | What it does |
|---|---|
| `:stack` | children one under another; `:fill` fits the window, its rows sharing the height |
| `:row` | children side by side while they fit (`:ratio`, `:align`, `:grow`), wrapping and then stacking |
| `:tiles` | children as tiles of one width, as many to a line as there is room for (`:size` small, medium, large); with a `:source`, a tile for each object of it, by a view of its type (`:view`) |
| `:tabs` | children one at a time, a tab for each (`:titles`); which is shown is in a `:slot`, so it is in the address |
| `:section` | a titled group, in the flow of the page |
| `:panel` | a titled group framed as a view is — the same heading height, a body that scrolls — so it lines up with views beside it |
| `:details` | children folded away under a `:summary` line; `:open` to begin with; a `:source`'s first value follows the summary in brackets (how many are folded away) |
| `:measure` | children no wider than a width the document gives |
| `:region` | children drawn for a named place of the frame |
| `:dialog` | children in a sheet over the UI, while a slot holds something |
| `:sidebar` `:main` `:rail` `:place` | the frame's parts (above) |

**Text and marks**: `:heading`, `:text`, `:label` (each written, or read from a
source), `:markdown`, `:divider` (a rule), `:link` (one link, followed through the
routes: written, or one for each row of a `:source` — an address, then what it says)
and `:links` (a navigation).

**Views of a source**: `:table`, `:list`, `:stat`, `:tree`, `:timeline`, `:graph`.

**Objects**: `:value` (what a slot holds, as a presentation), `:object-view`,
`:inspector` (an object through every view of its type, a tab each), `:columns` (a
drill-down of inspectors), `:facts-of`, `:history-of` (what the graph has said of an object
over time, or of one fact: each value, what asserted and what retracted it, and the name it is
cited by for good — from the `:history` capability, which the application gives where it keeps
a history; the wiki's `entity-history` view and its `said` document are made of it).

**Controls** come in pairs, by where what they hold goes — into a slot (the UI is
drawn again) or kept in the browser and read when a command is issued (an argument of
a view that `:accepts` one):

| | into a slot | held, read by a command |
|---|---|---|
| text | `:input` | `:field` |
| a choice | `:choose` | `:menu` |

and `:button` (a command), `:toolbar` (a bar of the commands in force that name a
toolbar group, read from the invisible `:commands`: "The toolbar: the commands in
force", below), `:query`, `:schema`, `:grid`, `:import`, and `:edit` (a value edited
in place through the view that edits its kind: "A value edited in place", below).

**`:object-view`** (the author's instruction, the author's instruction; `ticket:b93611b3`) draws an
object through one of the views that present its type: the one its `:view` names (a
view's component, `"person-works"`), or the first its type has — the most specific.
So one node shows a person by a person's view and a work by a work's, where before a
document named a component for each kind, and the palette listed every such view as
a component of its own. Which view is the document's choice, made where it is
designed; a reader gets no picker (an `:inspector` gives one). It draws the view's
own drawing and nothing around it; its pane carries the view's pane. A view named
that the object does not have draws `:empty`, or nothing.

A view is still a composite, and one view may still name another to compose with
(`review-brief` in `review-card`): that is a choice of one particular view, by name.

**Items by views of their type** (`ticket:82fc578a`, the author's instruction). A component
that shows several objects no longer has only a link to show each by. `:list` takes
`:view` and `:tiles` takes `:source` and `:view`: the name of a view
(`"wine-brief-view"`), or several (`["wine-brief-view" "review-brief"]`) where the
items are of more than one kind. Each item is shown by the first of them that is a
view of it — found as the inspector finds views, by the item's type and the view's
`:when` — so one list shows a wine by a wine's view and a review by a review's; an
item none of them presents is its link, as before. `:tiles` with a source and no view
named uses the first view each object's type has. The props name views and never
types. A list's further columns are still each item's note. In a pane an item carries
the view's pane beside its presentation (`"view"`, `"pane"`), and the SwiftUI port
draws it.

**A tree's nodes by views of their type** (`ticket:1911d248`, the author's instruction).
`:tree` takes `:view` as a list does: each node — a parent as much as a child — is
shown by the first of the named views that is a view of it, nested under what it is
part of; a node none of them presents, and one met again on its way down (a cycle),
keeps its link. With no view named the tree is drawn as it always was. In a pane a
node carries the view's pane (`"view"`, `"pane"`) and the SwiftUI port draws it in
the node's place. So the parts of a ticket, each by its brief view:

```edn
:parts {:query [:find ?c ?p :in $ ?p :where [?c :ticket/part-of ?p]] :inputs [[:prop :object]]}

[:tree {:source :parts :view "ticket-brief"}]
```

With this every component that shows several objects can show them by their views
(`:list`, `:tiles`, `:table`, `:tree`); `:timeline` and `:graph` place marks on an
axis or a canvas and still show an object by its title.

**A table's columns by views of their type** (`ticket:578d5b82`, the author's instruction).
`:table` takes `:views`, one entry per column as `:presents` is: `[nil
"wine-brief-view"]` — a view's name, or several where a column holds more than one
kind, or nil to leave the column as it is. Each object in such a column is shown by
the first of the views that is a view of it; one that none presents, and every plain
value, is drawn as before. An ordinary table is sorted, and its further rows fetched,
by the graph API (`render`), which has a snapshot and no component library, so it
could not draw such a cell. A table with views therefore never asks it: **it is drawn
only through the document**, and how it stands is the document's state. It takes
`:sort`, a slot, which holds the column, the direction and how far the table is shown
— `"1 desc"`, `"1 desc 200"`, a plain value (`=1 desc` in the address). A column's
heading is a gadget whose command is `set-slot` with that column (the other way if it
is sorted by it already), and the line under a long table has a **more** button,
`set-slot` with a hundred rows more. Either is an ordinary change of state: the
document is drawn again — by the server, by the browser's renderer in a share, by the
core for a native port — by the same function that drew it first, so the three agree
by construction, and what did not change keeps its elements (`dom/draw!`). The
headings carry no `data-col` and the line no `data-total`, which is what the
browser's own sort and its fetching of rows on scroll look for.

- **It shows a hundred rows at a time**, not five hundred: a view is a drawing with
  queries of its own. More are asked for with the button (which a finger can press),
  not by scrolling: each press is a state and an entry in the history.
- **Without a `:sort` slot** the table is drawn sorted as any table first is (by its
  last column) and stays so: its headings are not commands and the line under it only
  says how many rows there are. A table with no `:views` is exactly as it was.
- **The drawing code is the one table's** (`co.fwoar.moldable.views`' `table`): the
  component hands it how to draw an entity's cell (`:cell`), how many rows (`:limit`)
  and what the headings and the line under it are (`:order`). The graph API passes
  none of them.
- **In a pane** a cell shown by a view is still the object's presentation — what is
  pointed at and sorted by — with `"view"` and the view's `"pane"` beside it. The
  SwiftUI port's `Cell` draws the pane where there is one.
- **A pane says how the table stands where a slot holds it** (`ticket:2240f78f`,
  the author's instruction; the second item of `ticket:856be89e`). With `:views` and `:sort`
  the pane's rows are the rows the HTML shows — sorted as the slot says, and no more of
  them than it shows (a hundred, then what "more" asked for) — and it carries
  `"order" {"column" "desc" "shown" "total" "heads" "more"}`: the column sorted by, the
  direction, how many rows of how many, a gadget for each heading (a `push-button`
  whose command is the `set-slot` the HTML's heading has) and, where there are more
  rows, the gadget of the **more** button. The rows are put in order by the same
  function as the HTML's (`co.fwoar.moldable.views`' `ordered`, through
  `data-cells`' `order` argument), so an address with an order shows the same rows
  in a port as in the browser, and a port sorts nothing itself: it marks the heading
  and runs the gadgets ([[moldable-native]]).
- **Without a slot, a table with views stands in its pane as it is drawn**
  (`ticket:856be89e`, the author's instruction). Its pane was every row in the query's
  order, each with a view's pane, while the HTML showed the first hundred by the last
  column: a port was sent the heavy thing the web was spared, and showed something
  else. Now the pane's rows are the HTML's — the same hundred, in the same order, by
  the same function — and it carries `"order" {"column" "desc" "shown" "total"}` with
  no `"heads"` and no `"more"`: how it stands, and nothing that changes it. A port
  draws the headings as names, not as buttons, and the line "showing 100 of 240 rows"
  with no button, as the web does. (The other choice was to leave the pane and let
  the check's warning stand for it. But the rule is that the three drawings agree,
  and a warning an author may not read does not make them agree; and limiting is the
  same code path the table with a slot already takes.) A table with *no views* has
  no order in its pane and a port sorts what it has, as before.
- **`bin/wiki ui --check` warns of it** (`ticket:856be89e`): a `:table` with `:views`
  and no `:sort` slot, in a document or in a composite, is listed as `warning:` with
  where it is — it cannot be sorted and shows only its first hundred rows. A warning
  is not a problem: the document is drawn, the check does not fail for it, and it is
  counted apart ("0 problem(s), 1 warning(s)"). `co.fwoar.moldable.ui/warnings` finds
  them in a layout as written; `co.fwoar.moldable.store/check` lists them marked
  `:warning`.
- **A column of plain values is shown by views too, where it says what they are**
  (`ticket:856be89e`, the author's instruction). A column named in `:presents` (`[nil
  :year]`) with an entry in `:views` (`[nil "year-people"]`) shows each value by the
  first of those views that presents its type — found through `:inspect`, which
  takes a marked value with a type (below), so by the type's supertypes and the
  view's `:when` as any view is found. A value none of them presents, and every
  value in a column that says no type, is drawn as it was. In a pane the cell is
  still the value's presentation (`"object"`, `"type"`, `"value"`, `"text"`) with
  `"view"` and the view's `"pane"` beside it, which a port's `Cell` already draws.
  The table function is told how by one more thing it may be handed, `:value-cell`
  (column, value, type), beside `:cell`. **`:list` does the same**: with `:presents`
  (the type of its first column's values) and `:view`, an item that is a plain value
  is shown by a view of that type, its pane beside the item.
- **`:tiles` and `:tree` do too** (`ticket:c52e20c1`, the author's instruction). `:tiles`
  takes `:presents`, the type of its source's first column where that holds plain
  values: each value's tile is the first view that presents the type (or the first of
  those `:view` names), and a value no view presents is its presentation. `:tree` takes
  `:presents` as a table does, a type for each of its two columns — `[:year nil]`,
  child then parent: a plain value in such a column **is a node**, where before a row
  with a value in it was no edge at all. A value is one node wherever it is met (told
  apart by its type and its text, as an object is by its id; `tree-nodes`, `node-key`),
  is shown by a view that presents its type where `:view` names one, and otherwise is
  the value's presentation, in the tree's own list. Of an object and a value called the
  same, the object comes first. In a pane a tile's or a node's `"item"` is the value's
  presentation (`"object"`, `"type"`, `"value"`, `"text"`) with `"view"` and the view's
  `"pane"` beside it — what a port's `Cell` and its tiles and tree already draw, so no
  port changed. Neither says a type unless the document does: without `:presents`
  both are exactly as they were.
- **An attribute's JSON is written as the browser writes it** (found by this
  ticket's browser check). A view shown for the value "gruyère" says its input in
  `data-in`, and the server wrote `gruy\u00e8re` there where the browser's renderer
  wrote the letter; a command naming `:book/pages` was `:book\/pages` from the
  server. Both read back the same, but the rule is the same bytes: `attr-json` on the
  JVM now escapes neither a slash nor a letter outside ASCII, as `JSON.stringify`
  does not. (A cell that holds a collection, drawn as JSON text in a table, is still
  written the JVM's way by the server — text a reader sees, so left for a ticket.)

**Plain values are inspected too.** The `:inspect` capability takes a marked value
(`"=egg"`) with a presentation type, and finds the views that present that type —
the value root (`value`) where none is given — asking a view's `:when` of the value.
An `:inspector` passes the type its slot declares (`:ui/slots {slot {:type
:ingredient}}`); an `:object-view` takes `:value` (text, or `[:state slot]`) with
`:presents`. A view of a value is an ordinary composite: its `:object` prop is the
value, and a source that takes `[:prop :object]` as an input is given it.

**What is wrong is data.** `:inspect` answers `:problem` where there is no such
object, and the panes carry it: an inspector's `"inspecting"` and an `:object-view`
have `"problem" {"kind" "missing" | "no-view", "ref", "view", "message"}`. The drawing
is as it was (`nothing called x`; an `:object-view`'s `:empty`, or nothing); a port or
a tool need not read the reason out of it.

**An inspector works out only the view it shows** (`ticket:c9519085`, below). Told a
slot for the tab (`:tab`), a tab is a command (`set-slot`, the view's name), which view
is shown is in the address, and only that view's queries run and only it is drawn (a
pane: `"shown"`, a gadget per tab in `"tabs"`, a `"pane"` on the one shown). Without
`:tab` — every shipped inspector but one, and the panes of `:columns` — the first view
is drawn and each of the others has an empty panel marked `data-pending`; a tab is the
command it always was (`show-tab`), and the browser, which remembers the last tab
chosen for each type, draws the view when it is chosen, from the view's data (the server
does not draw the remembered tab first from a cookie: the author's instruction, `ticket:61dd39a1`). (This was
opt-in, by `:tab` alone, until that ticket.) In a pane tree each of the others is
`"pending"` in the same way, and a port asks for it when its tab is chosen
(`ticket:aec13c06`, below).

**A query's inputs go with it to the explorer.** The `:query` component takes an
`:inputs` slot — a vector as text, `[42 "egg"]`: an entity by its id, a value as
itself — runs the query with them, and shows them in a chip whose ✕ clears them. The
framework's own application now carries what a view's query was given in the
address (`/ui/query?q=…&in=…`), where before "open in explorer" on a view of one
object opened the query with nothing bound. (The wiki's explorer at `/graph` already
carried them.)

Still open from the same ticket, a ticket of its own: editors found by the kind of
value outside the designer and in the native ports (`ticket:ce39652f`). Commands and
translators scoped to a view are built — the next section.

### A view's own commands and translators

A composite can say what can be done inside it (`ticket:cce80df5`,
the author's instruction). Before, commands and translators were a document's
(`:ui/commands`, `:ui/translators`) or the global table's, and a view the inspector
found at run time brought none: whatever a click did inside a wine's card was for
every document that might show the card to say.

```clojure
;; ui/components/person-known.edn
{:presents    :person
 :props       {:object {:type :object :required true}}
 :sources     {:known {:query  [:find ?k :in $ ?p :where [?p :object/links ?k]]
                       :inputs [ [:prop :object] ]}}
 :commands    {:wave {:doc  "Wave at them"
                      :args [ [:who :entity] ]
                      :do   [ [:describe :who] ]}}
 :translators [{:from :entity :gesture :select :command [:wave :object]}]
 :layout      [:stack
               [:list {:source :known}]
               [:button {:command [:wave [:prop :object]] :label "Wave"}]]}
```

- **`:commands` and `:translators` on a composite** are written as a document's and
  checked as a document's are (`check-composite`: a command's effects and their
  arities, a translator's keys, gesture, queries). A translator of a view names one of
  the view's own commands or one every UI has — never a document's, which the view
  cannot know. A view's command takes no place in the frame: `:key`, `:keys`, `:menu`
  and `:toolbar` are refused on it, because it is run only from inside the view (a
  translator of the view's, or a gadget in its layout). A slot one of its effects
  names (`[:set :slot x]`) is a slot of whichever document the view is drawn in, and
  is not checked.
- **In the table a UI runs on** (`co.fwoar.moldable.ui/table`, given the library) a
  view's command is named for its view — `"person-known.wave"` — so it is nobody
  else's command and a document's command of the same name is another one; and each of
  its translators carries `"view" "person-known"`. A command the view's layout names
  (a `:command` prop, as a `:button`'s) that is one of its own is written under that
  name as the composite is expanded. Since the table is flat, running a command is
  the same lookup as ever: nothing about running changed in the browser's client or
  in a port. The table holds the tables of **every view of the library that has
  one**, not only of those a document names: which views are drawn is settled as the
  UI is drawn (an inspector finds them by the object's type). They come after the
  document's and the global table's translators, so a translator's id — by which its
  tested answers are asked (`/api/ui-applicable`, `ui/applicable`, now also given the
  library) — is what it was.
- **A view's translator applies only inside the view, and there outranks the
  document's.** `interact/applicable` takes the views a presentation is drawn inside
  (`:views`, innermost first): a translator that names a view applies only to a
  presentation that names it too. The order is now: priority; then the innermost
  view's, then the views around it; then the document's; then the global table's;
  then the more specific `:from`. So a document that says what a click on a person
  does is overruled inside a view that says what a click on a person does there, and
  nowhere else; what the view does not say (alt-click, the rest of the menu) is as it
  was. The menu and the pointer's line come from the same test, so they are the
  view's inside it too.
- **Where a presentation is drawn is said by the drawing.** In HTML each element at
  the top of what a view with a table drew carries `data-scope="person-known"` (a view that
  is all of another's drawing shares its element: `data-scope="inner outer"`), and the
  browser reads a presentation's views off the elements around it
  (`client/presentation-at`). A pane tree has no elements to read, so there each
  presentation says it itself: `"views" ["person-known"]` on every cell, item and
  value inside the view's pane. The native loop is given the presentation as the pane
  holds it, and so resolves the gesture as the browser does with no code of the
  port's. A view with no table of its own is drawn exactly as before — no attribute,
  no key — so no shipped document's HTML or pane tree changed.
- **Designed as a document** (`view:<tag>`), a view's table is the document's
  `:ui/commands` and `:ui/translators` — on the canvas the view is the whole UI — and
  saving writes them back as the composite's `:commands` and `:translators`
  (`view->doc`, `doc->view`). A view's document used to be refused either key.
- **In the graph**: a view's command is a `command` entity, `command:person-known.wave`
  with its arguments, effects and the translators that name it, and the view's
  translators are on the view (`:moldable/translator`). Since `ticket:5b66bfa3` the view
  has an edge to each (`:moldable/command`).

Tests: `co.fwoar.moldable-test/a-view-has-commands-and-translators-of-its-own` (the
check, the table, the applicability test, the drawing, the panes, the designer's
round trip); the framework's browser run (a view saved with a table, then a click
inside it and outside it, its menu, its button); `loop-test` and the conformance test
of `libs/moldable-native` (the core's pane tree for a document of scoped views equals
the server's, the views' tested translators are answered alike, and a gesture on a
pane's presentation runs the view's command).

What was left then, and is done since (`ticket:5b66bfa3`, the author's instruction):

- **An HTML island says its views.** A pane with no native drawing carries markup,
  and a presentation in markup has no key to hold its views. So the pane says them
  for all of its presentations — `"views"` on the island's pane, as on a cell or an
  item (`scoped-pane`) — and the port reads the rest as the browser does:
  `Island.presentingLinks(html, views:)` gives each link that presents an object the
  `data-scope` of the link and of every element around it in the markup, innermost
  first, then the pane's own. A gesture on it is then resolved inside those views.
  (The framework has no island left; an application's — the wiki's `:ask` — do.)
- **The scope is every element at the top of what the view's root draws**
  (`scoped-html`, `top-tags`), not the first alone: a root that draws several
  elements side by side marks each. And **what a view draws elsewhere says its
  views itself**: a `:region`'s content is put in a place of the frame, outside the
  view's elements, so what is handed to `:place` carries `data-scope` on its top
  elements for every view the region is drawn inside (the drawing's environment
  keeps them, `:views`). A `:dialog` draws its sheet where it stands, inside the
  view's element, and needed nothing. Text a root draws bare, in no element, has
  nothing to carry the mark: it is no presentation either.
- **A view's `:drop` translator applies to a drop made inside the view**: what is
  dragged came from inside it (as before) *and* it is let go on something inside it
  (`interact/drops`), and a target is offered a drop by a view's translator only
  where the target is drawn inside that view (`interact/drop-target?`, which now
  reads the presentation's `:views`). A document's or the global table's `:drop`
  translator is as it was.
- **A button for a view's command is labelled by the name the view gives it**
  (`wave`, not `person-known.wave`) where it says no `:label`: `:button` asks the
  table (`:commands`) whose the command is.
- **The graph has the edge**: `:moldable/command`, from a view to each command of
  its own (`co.fwoar.moldable.meta`; in `graph/schema.json`, the template's and the
  framework application's schema), so "the commands of this view" is a join and not
  a prefix of a name:

  ```
  [:find ?c ?doc :where [?v :moldable/ident "view:person-known"]
                        [?v :moldable/command ?c] [?c :moldable/doc ?doc]]
  ```

What it still does not do — each the operator's to decide:

- **No key or menu-bar entry runs a view's command** (above): there is no "current
  view" for a key to be in.
- **The table holds every library view's table**, not only those a document can
  reach: which views are drawn is settled as the UI is drawn.
- No view shipped with the program or this knowledge base has a table yet: nothing a
  reader sees changed.

**A command no view accepts is asked for by its signature** (`ticket:30ff648a`,
the author's instruction). A sheet used to be the view that `:accepts` the command or,
failing one, a bare text box for each argument — an object typed as a ref from
memory, unchecked. Now the framework makes the sheet from the command's arguments
(`co.fwoar.moldable.ui/signature-view`; the port sends the signature with the
request, `/api/ui-accept?…&specs=[["who","person"],…]&doc=…`, because a document's
own commands are not the server's to know): for a value (type `any`, or a type under
the value root) a plain `:field`; for an object a `:field` that **completes among the
objects of that type** (`[?e :entity/isa "<type>"]`) **and accepts nothing else**.
`:field` has the two props that make it — `:source` (what it completes to: value,
then what it is called) and `:strict`. In the browser the completion is the
browser's own (`<input list>` and a `<datalist>`), so it needs no script; on accept a
strict field's text is settled by `co.fwoar.moldable.interact/resolve-option` — an
option's value exactly, else what exactly one option is called — and a field that
holds anything else is marked (`aria-invalid`), said in the pointer line, and the
sheet stays. The SwiftUI port draws a strict field as a menu of its options (a
searched list where there are many: `ticket:c425d2f6`, below). The
core makes the same sheet offline (`acceptPanes` with the signature). A view that
`:accepts` the command still comes first; with no signature sent the answer is 404
and the port falls back to bare fields as before.

**An argument is asked for by the view that accepts its type** (`ticket:0db4d0d2`,
the author's instruction). The sheet a signature makes gave every object argument the same
field. A composite can now say it **accepts a presentation type** — `:accepts {:type
<type>}`, beside `:accepts <command>` — and name, as `:value`, the source of its own
that holds the object chosen (a component's data, as a view that `:edits` a kind of
value names the edited one):

```clojure
;; ui/components/a-person.edn
{:accepts {:type :person}
 :props   {:label {:type :string} :value {:type :string} :type {:type :value}}
 :sources {:people {:query [:find ?e :where [?e :entity/isa "person"]]}
           :held   {:query [:find ?r :in $ ?r] :inputs [ [:prop :value] ]}
           :picked {:from :chosen :relation :value}}
 :value   :picked
 :layout  [:menu {:as :chosen :source :people :label [:prop :label] :initial :held}]}
```

- **Found by type** (`co.fwoar.moldable.ui/accepting-type`): `signature-view` asks,
  for each argument that is an object, for the view that accepts the argument's type,
  else the nearest supertype's that has one (the chain `interact/chain-from` gives; of
  two for one type, the first by tag). It takes the place of the default field; where
  there is none the completing, strict field is as before. A new way to ask for a
  kind of object is one file. A view that `:accepts` the *command* still comes before
  any of this.
- **What it is given**, where it has props of those names: `:label` (the argument's
  name), `:value` (the ref the command already has for it) and `:type` (the argument's
  own type, which may be a subtype of the one the view accepts). What it gives is the
  object's ref, read from the element that carries its `:value` source when the sheet
  is accepted, like any argument of a view that accepts a command.
- **An instance of a composite can be named** (`:as`), and then the nodes it is made
  of are named after it: `[:a-person {:as :arg-0}]` draws its `:chosen` as
  `:arg-0.chosen`, and its sources' `:from` follow. So two arguments of one type are
  two instances with two live sources (`arg-0.chosen/value`, `arg-1.chosen/value`),
  where before two instances of one composite provided under one name. An instance
  that is not named is expanded exactly as before.
- **A `:menu` of objects gives refs.** A row whose first column is an entity is an
  option whose value is its ref, called by its title where there is no second column
  — as `:field`'s completions already were; it used to give the entity as printed.
- **Checked** (`check-composite`, and `:ui/view` when the view is designed as a
  document): `:accepts` is a command's name or `{:type <keyword>}`; a view that accepts
  a type names its `:value` source and has no `:args`.

No view shipped with the program or this knowledge base accepts a type yet: every
object argument is asked for as it was.

**An object that is pointed at can be named instead.** A command that lacks only
objects asks for each by having the reader point at one — which cannot reach an
object that is not on the screen, and on a touch screen offered no way to give the
command up (Escape). While an object is wanted the browser now draws a line at the
top of the UI (`.ui-accept-bar`; in the sheet a gesture is made in, while one is
open): what is wanted, and two gadgets naming commands every UI has —
**`accept-name`** ("name it…", also the key `/` while nothing is typed into) and
**`accept-cancel`** ("cancel", as Escape).

- `accept-name` asks for the argument in a sheet of one field: the server draws it
  from the argument's signature alone (`/api/ui-accept?command=&specs=…`, the one pair of argument and type
  — no command is named, so no view that accepts the command is taken), which is the
  view that accepts its type, else the field that completes among the type's objects
  and accepts nothing else. Accepted, what it holds answers the argument exactly as
  an object pointed at does (`interact/named`, `bound-arg`), and the command goes on
  to its next argument. Cancelled — Escape in the sheet closes only the sheet — or
  left empty, the object is still to be pointed at.
- What to ask is the interaction model's (`interact/naming`), so the native loop says
  the same: `run`'s `"wanting"` carries `"naming"` (the one-field `"asking"`), and
  `loop/named` turns what the sheet gave into the object to `give` ([[moldable-native]]).
- While an object is wanted, gadgets are still switched off — except those of that
  line and of the sheet it opens.

Tests: `co.fwoar.moldable-test/an-argument-is-asked-for-by-the-view-that-accepts-its-type`;
the framework's browser run (the line, `/`, the sheet cancelled and accepted, a strict
field refusing what is not a choice, a view that accepts a type saved and then
used); `test/ui/e2e.mjs` on `/ui/authors`; `loop-test` (the `"naming"` of a wanted
object, `named`, the accepting view in the core's sheet) and the Swift port's
`testAnObjectWantedIsNamedInASheet`.

What it does not do:

- (A strict field completed only among what its datalist held, every object of the
  type sent with the sheet; and a type only the document declares was unknown to the
  server drawing the sheet. Both are done, next — `ticket:c425d2f6`.)
- **The line is the browser's and the SwiftUI port's**; the designer's canvas, where
  commands are not run, shows none.

**A completing field searches as it is typed, beyond what it is sent with**
(`ticket:c425d2f6`, the author's instruction). A `:field` with a `:source` came with every
row of the source in its datalist — for an argument of the root type, every object of
the graph, sent with the sheet — and a strict one was settled only among those.

- **A field is sent at most fifty of what it completes to**
  (`interact/completion-limit`), the first in the order they are called. One whose
  source — a query — finds more says so in its gadget (`"complete"`: the query, its
  inputs, how many there are) and its `<input>` is then a gadget typed into: it names
  the command **`complete-field`** (`data-typing-command`, every UI has it,
  `:unlisted`) and carries the query (`data-complete-q`, `data-complete-in`). A source
  of fifty rows or fewer is drawn exactly as before, and so is a field over a
  component's data (there is no query to ask).
- **As typing rests the command asks the store** — the graph function `options`
  (`GET <api>/graph?fn=options&args=[query, inputs, {text, limit}]`,
  `co.fwoar.moldable.api/graph-call`) — for the options that fit what was typed:
  every word of it in the option's value (an object's ref) or in what it is called,
  case ignored; the one that is what was typed first, then those that begin with it
  (`interact/matching-options`), at most the limit, with how many fit. The effect
  (`complete`) draws the answer into the field's datalist by its difference
  (`dom/draw!`): the field is not touched — it keeps the focus and what was typed —
  and the browser's own completion offers the new options. An answer to what is no
  longer typed is not drawn. Nothing listens but the one listener, which already
  hears a gadget typed into.
- **A strict field is settled by the store.** On accept, what a searching field holds
  is asked of the same function with `resolve`: the option it names among *all* of
  the source's — by its value, else by what exactly one is called
  (`interact/resolve-option`, on the server) — so a ref or a title that was never
  sent is accepted, and what names none, or more than one, is refused as before
  (`aria-invalid`, the line, the sheet stays). `sheet-accept` waits for the answer; a
  field that holds all its options is settled in the browser as it was.
- **It reads what the request may read, and a share answers it.** The function is
  one of `/api/graph`'s, under that route's authority: the whole graph only for a
  capability that may read it, and inside a share the share's cut-down graph — the
  wiki's server and the edge mirror's Worker both answer it from the same portable
  code ([[share-edge-mirror]]). Nothing more is shipped to the browser to filter
  there; a long source ships less than it did.
- **The sheet is told the document its command is run in** (`&ui=<name>` on
  `/api/ui-accept`): the store reads that document's own types (`:ui/types`), so an
  argument whose type only the document declares is asked for by the view that
  accepts one of the supertypes the document gives it. Not sent from a designer's
  working copy (the store has the document as saved, not as it is being tried).
- **In the SwiftUI port** a pane's gadget still holds every option (a port offline
  has no store to ask), and a strict field that says `"complete"` is no longer a
  menu of thousands but a button that opens a **searched list**: those that fit what
  is typed, found by the core with the same function (`loop/completions`,
  `Core.completions`, `Session.completions(of:for:)`), the first fifty shown with how
  many there are. The line that says an object is wanted runs its three commands
  through the loop — `accept-name`, `accept-cancel`, `accept-default` are effects of
  the session now ([[moldable-native]]) — and the server is told the document
  (`ui`) when a sheet's panes are asked for.

Tests: `co.fwoar.moldable-test/a-completing-field-searches-beyond-what-it-holds`;
`moldable-app-test` (the function and `&ui=` over HTTP); the wiki's `backend_test`
(the function over the whole graph and over a share's); the framework's browser run
(sixty objects imported: fifty sent, the completions changing under a field that
keeps its focus and text, a stale answer not drawn, a title never sent settled, a
wrong one refused, a document's own type asked for by its supertype's view);
`test/ui/e2e.mjs` (*Inspect*'s object named among every object of the graph);
`loop-test`; the Swift port's `testAFieldOfManyOptionsIsSearchedByTheCore` and
`testTheCommandsOfAnObjectWantedAreRunThroughTheLoop`.

What it does not do:

- (A native port did not ask the server as it is typed. Online it now does, the
  graph function `options` as the browser's field — `ticket:77a985ee`,
  the author's instruction, [[moldable-native]].) Its pane still comes with every option,
  which is what its picker searches offline: the saving in what is sent is the
  browser's. Nor has the searched list been tried by hand.
- (Offline, a native sheet was not told the document's types. It is now: the core's
  `acceptPanes` is given the document's source with the signature — `ticket:7b892900`,
  the author's instruction, [[moldable-native]].)
- (A `:menu` over a long source was still a `<select>` of every row: done,
  `ticket:6a2d885c`, below.)
- **The completions are the browser's own** (`<datalist>`): how they look, and that
  a label is matched as well as a value, is the browser's.

**A value that says its kind is asked for through the view that edits that kind**
(`ticket:ce39652f`, the author's instruction). A view that `:edits` a kind of value was
found only by the designer, for a property that says its kind (`:is`). A command's
argument may now say the same: `[name :any "kind"]` — a third element on a value's
spec, a string as `:is` and `:edits` are, allowed only on a value (`:any`) and
carried in the table every port reads and in the signature it sends
(in `specs`, `["routes","any","routes"]`). In the sheet the signature makes
(`signature-view`, given the library) that argument is not a `:field` but the view
found for the kind (`co.fwoar.moldable.ui/editing`), under a label with the
argument's name, given the value the command already has; the argument is read from
the view's own live source when the sheet is accepted, exactly as a field is. So any
document's command can have a value edited by the view registered for its kind — the
route table as rows, not as EDN in a box — and a new way of asking for a kind of
value is one file. A kind no view edits is a plain field as before. The argument is
asked for under the rules every value is: when the command lacks it, or always asks
(`:sheet true`).

- **An instance of an editing view may be named** (`:as`, in `expand`): the node that
  holds the edited value — the one the view's `:value` source reads `:from` — is
  called that in the instance. Two of one view in a sheet then hold their values
  under two names (`arg-0/value`, `arg-1/value`), and a document or an accepting
  view that places an editor (`[:routes-editor {:as :mine :value "…"}]`) reads it as
  it reads any component that provides data: a source `{:from :mine :relation
  :value}`. `edit-view` takes the name and answers the live name under it.
- **For a native port** the sheet is the same tree as panes (`accept-panes`), with
  one difference: a view made of an HTML island has no gadget a port could read the
  value from, so there the argument stays a plain field (`drawn-natively?`). (`:grid`
  was one, and with it `routes-editor`; since `ticket:2240f78f` it is a gadget, so a
  route table is edited in a port's sheet as rows. An application's own island
  components still leave a plain field.) The loop's `"asking"` says each argument's kind (`"is"`), the
  Swift core sends it in the signature (`Core.specs(of:)`), and nothing else in the
  port changed: the view's gadgets hold their values under their live names
  (`Session.setLive`) as any sheet's do. `edit-panes` (the core's `editPanes`, `Core.editPanes(kind:value:)`,
  `GET /api/ui-editor?format=panes`) is the editing view by itself as panes, with
  the live name its value is read under — nil for a kind no view a port can draw
  edits.
- The designer is unchanged: it finds the same view by the same lookup
  (`store/editor`).
- Not done, each left for a ticket: a control that shows a slot's value through its
  editor *in place* and issues a command when it changes (an instance can be placed
  and read, but nothing yet issues a command from it outside a sheet, and no native
  port watches a live value: `ticket:47b81678`, below); the kind of the `change`
  command's new value, which depends on the attribute named by another argument
  (`ticket:47fddf90`, done: below); and, from `ticket:82fc578a`, `:columns` drawing
  every view of every pane (`ticket:c9519085`, done for the browser: below). (A native drawing of `:grid` was on this list: `ticket:2240f78f` did it.)

**A value of an attribute is asked for by what the attribute holds** (`ticket:47fddf90`,
the author's instruction). The `change` command's new value could say no kind: what it is
depends on the attribute another of its arguments names. A value's spec may now say
that instead of a kind — `[name :any {:of other}]`, *a value of the attribute the
argument `other` names* — and `change` does: `[:to :any {:of :attribute}]`. Its
arguments, their order and what a caller passes are unchanged; a caller that gives all
four is never asked anything.

- **What the value is, is read from the attribute as an entity**
  (`co.fwoar.moldable.ui/attribute-kinds`, when the sheet is made — `signature-view`
  has the graph and what the command already has): the kinds it may be found by, the
  most particular first — what the attribute is for (`:attr/role`: `"text"`,
  `"title"`), `"choice"` where the schema lists its values (`:attr/values`), then what
  it holds (`:attr/kind`: `"ref"` or `"value"`). Nothing knows an attribute by name.
- **The first view that `:edits` one of those kinds asks for it** (`editing`, as for a
  kind a spec says outright): a view that `:edits "text"` is how every attribute whose
  role is text is changed, in any sheet.
- **Where no view does and the schema lists the attribute's values, a `:menu` of
  them** — made by `signature-view` as the completing field for an object is: the
  options a query over the attribute's `:attr/values`, beginning on the value the
  command already has. A view that `:edits "choice"` takes its place.
- **Else a plain field**, as before — also while the command does not yet say which
  attribute, or names one the graph does not have.
- **An editing view is given more than the value.** Where it has props of those names
  it is given the command's other arguments as the command has them (`edit-view`'s
  `given`): for `change`, `:object`, `:attribute` and `:from` beside `:value`. So an
  editor can show what it is changing, or begin on what is held now. This holds for a
  kind a spec says outright too.
- **Every port carries it as it is written**: the table's `"args"` hold
  `["to","any",{"of":"attribute"}]`, the loop's `"asking"` says it as the argument's
  `"is"`, a port sends it back in the signature (`specs`; `Core.specs(of:)` passes it
  whole), and `store/arg-specs` admits it. The native sheet is the same panes
  (`accept-panes`): the menu is an `option-pane` gadget under the argument's live
  name.
- **Checked** (`check-command`): `:of` names another argument of the same command,
  on a value (`:any`) only.

Tests: `co.fwoar.moldable-test/a-value-of-an-attribute-is-asked-for-by-what-the-attribute-holds`,
`loop-test` of the same name (the framework's own table, the sheet as panes, what is
accepted), `CoreTests` (`Core.specs(of:)`).

What it does not do:

- (The sheet was made once, and the value held now was not looked up: both done,
  `ticket:9f5e3fee`, below. No editor was shipped for a role or for `"ref"`: done,
  `ticket:5e8ef273`, below.)
- **No shipped command adopted a kind** (a prose editor for a ticket's detail or a
  reply's text is the operator's to decide).

**A value edited in place: `:edit`** (`ticket:47b81678`, the author's instruction). A view
that `:edits` a kind of value was shown in a sheet (for a command's argument) and in the
designer's properties, and nowhere else did anything issue a command from one. The
component **`:edit`** shows a value through that view where it stands in a document, and
runs a command when what the view holds changes:

```clojure
[:edit {:is "routes" :value [:state :routes] :command [:set-slot :routes] :label "Routes"}]
```

- **Its props**: `:is`, the kind of value (what the view is found by, as a property's
  `:is` and an argument's kind); `:value`, the value as it stands, as written, or
  `[:state slot]` for what a slot holds; `:command` (required), run with the new value
  as its last argument, a plain value; `:label`. It takes no children — or one, a node
  named with `:as`, which is then its view: the value is what that node holds, read
  under its name (`[:edit {:command c} [:field {:as :typed}]]`; `ticket:b1b723be`).
- **Made whole when the document is expanded** (`expand`, where the views are at
  hand): its child becomes the view that edits the kind
  (`co.fwoar.moldable.ui/editing`), an instance named so that the node holding the
  value is read under a name of its own (`named-editor`) — the node's `:as`, else one
  made for it (`:edit-<n>`) — and given the `:value`; where no view edits the kind, or
  none is said, a plain `:field`. The node is given `:live`, the live name the value is
  read under (`"<name>/<relation>"`). So `check` sees the whole of it, and what draws it
  knows nothing of editors.
- **In the browser** the component draws a wrapper that says both — `<div
  class="ui-edit" data-edit-live="…" data-edit-command="[…]">` — around the view. The
  one listener, on a `change` from the element inside it that carries that live name
  (a field or menu when it is left or chosen, a grid's own box when a cell, a row
  added or a row taken out changes it), issues the command with what the element now
  holds, tagged a plain value (`{"value" text}`). No component adds a listener.
  **Written with its view there is no wrapper** (`ticket:b1b723be`, the operator's
  decision, the author's instruction: an element around the view would disturb the layout it stands in): the
  expansion marks the node `:bare`, and the two attributes are put on the element that
  holds the value under the live name — the view's own markup, and nothing around it (a
  `:label` goes before it). The listener finds the command on the nearest element that
  carries it, the changed element itself included, so it reads both forms alike; a
  port's pane says the same `"edits"` and `"changed"`. The UI
  is then drawn again from the state as any command leaves it, by difference: a field
  keeps its element and the focus, a grid's rows are put in again from the slot.
- **As a pane** it is a container whose child is the view's panes, and it says
  `"edits"` (the live name its child's gadget holds the value under), `"changed"` (the
  command) and `"value"` (the value as drawn). (Not `"live"`: at a pane's top level
  that names a live *source* a component provides, which a port answers for —
  [[moldable-native]].) The SwiftUI port draws it (`EditPane`) as the view and a button
  *Set*, enabled once what the gadget holds is not what was drawn;
  `Session.commit(live:)` runs the pane's command through the one loop with the held
  value last and lets the held value go. A choice in a menu is given as it is made and
  a field's text on Return, as in the browser; text being typed and a grid's cells are
  not given on every keystroke — each would run the command, which may write to the
  graph — but by the button.
- A native port's gadgets already held such values in `Session.live`; nothing else in
  it changed.

Tests: `co.fwoar.moldable-test/a-value-is-edited-in-place-through-the-view-that-edits-its-kind`
(expansion, the markup, the panes, the checks); the framework's browser run (a view that
edits rows saved, a slot edited through it and through a plain field, the slot and the
drawing following); the conformance document has one (the core's tree equals the
server's); the Swift port's `testAValueEditedInPlaceRunsItsCommand`.

What it does not do:

- (The value was a slot's, a prop's or written out, not a source's: done,
  `ticket:dce27dd6`, next.)
- **The designer's properties are unchanged**: its pane is HTML the designer writes
  itself, not a document, so `:edit` cannot simply stand in it; it still asks
  `/api/ui-editor` and reads the live value itself (`draw-editors!`).
- **No shipped UI uses `:edit` yet**: nothing a reader sees changed.
- **The SwiftUI drawing was not tried in a window** (its session logic and the pane
  tree are tested; the layout of the button is not).
- Still left from `ticket:82fc578a`: `:columns` works out every view of every pane it
  shows (an `:inspector` given a `:tab` slot works out only the one shown; a
  drill-down's panes have no such slot each). (`ticket:c9519085` did it, another way:
  below.)

**A value asked for: `:acceptor`** (`ticket:0a9e0f55`; the author's instruction,
the author's instruction, the author's instruction, the author's instruction, the author's instruction). Where `:edit` changes a
value that stands, **`:acceptor` asks for a new one**: the view that edits a kind of
value, holding nothing and running nothing, whose value another view reads.

```clojure
[:acceptor {:type "files" :as :chosen :label "Files"}]
```

- **Made whole when the document is expanded**, by the same code as `:edit`
  (`editor-node`, which both call): its child is the view that `:edits` the kind, named
  for the node's `:as` (else `:acceptor-<n>`), given no value; the node is given `:live`,
  the name what is chosen is read under. So a source `{:from :chosen :relation :value}`
  reads it, as any component's data is read — an argument of a view that `:accepts` a
  command.
- **Only a kind some view edits** (the author's instruction). There is no `:field` in its place:
  a kind no view edits is a problem of the document (`no view accepts a value of the kind
  …`), which `ui --check` reports. Its `:type` prop says it holds an `"accepted-kind"`
  (`:is`), and the view that edits that kind is the framework's **`kind-chooser`**: a
  field that completes among the kinds the views of the graph edit and accepts nothing
  else — read from the graph, where each view now says the kind it edits
  (`:moldable/edits`, a new attribute of the meta schema; `graph/schema.json`). So the
  designer offers only those, by data.
- **As a pane** it is a container whose child is the view's panes, saying `"accepts"`
  (the live name), `"kind"` and `"label"`; the SwiftUI port draws it (`AcceptorPane`) as
  its label over the view. The conformance document has one (the core's tree equals the
  server's, drawn natively).
- **It is cleared when it is shown and when its command is done** (the author's instruction),
  and at no other time: an acceptor drawn afresh — arriving on the page, come back to —
  starts empty, what was held under its name let go of and never shown again; a redraw
  that keeps it (the queue under it brought up to date; the same UI shown again) leaves
  it as it is. When the command its view accepts where it stands is done, the view's
  acceptors and fields are cleared: the files they held as the command began (one
  dropped meanwhile stays) and the fields' values. A command not done — refused by an
  effect, not available, unknown, asked for in a sheet, or failing in the core — clears
  nothing. **What is cleared is decided once, by a portable function every port asks**,
  `interact/accepted-clears` (the native core's `acceptedClears`, `loop/accepted-clears`):
  given the outcome (`"done"`, `"shown"`, anything else), the view's acceptors and fields
  and what its files views hold, it says which files to let go of and which values to
  empty; a port only does what it says. Which of the view's arguments are its acceptors
  and fields is known when the document is expanded: the button says them (`:clears`;
  `data-accept-clears`, the gadget's `"clears"`), so a port never empties another kind of
  element. In the browser a `[data-files]` element not drawn before is a fresh showing
  (`files-drawn!`, with every drawing), and the in-place accept asks with `"done"` when
  `run-command!` resolves `true` — an effect that could not do what it was asked
  **rejects** (saying why; the editor's refused save does), and a text box is the only
  element it empties (`accepted-done!`). In a native port a UI arrived at that is not the
  one shown is a fresh showing (`clearShown`, from `fetchDocument`: over the `clears` of
  its tree's buttons), and a view's own button runs its command by
  `Session.run(_:acceptedAt:clears:)`, which asks with `"done"` only where the command ran
  (`run` says so) and no effect refused it (`Session.refuse(_:_:)`, with the `accepted`
  it read as it began).
- **Two instances read each their own.** A named instance's nodes are named after it
  (`:a.chosen`), and so are those of an unnamed view composed in it (`name-nodes` names
  such an instance as the outer one — any composite but one that `:edits`), so two upload
  boxes `[:upload {:as :a}] [:upload {:as :b}]` read `a.name/value` and `b.name/value`. An
  in-place accept reads each argument from the element nearest its button that carries
  it (`live-near`, inside `[data-accepts]` where there is one), so a field of the same
  name drawn before the view is not read.
- **Checked wherever it is written**: with a child, or given `:live`, the kind is still
  checked; and `ui --check` checks every composite's own layout (`check-acceptors`, run
  by `check-composite` with the library and by the store as it reads it), whether or not
  a document places it — reported once, as the composite's, where a document does; a kind
  a composite is handed (`[:prop k]`) is checked where an instance gives it.

**Files are a kind of value: `:files` and `files-chooser`.** The framework's
**`:files`** gadget (`co.fwoar.moldable.files`, a namespace of its own; loaded by the
store, the browser's renderer and the native core) is a drop target that is also the
label of the platform's chooser, the files held listed under it, and a line saying what
became of them. **The files stay with whoever draws it, under its name** (`<as>/value`):
the browser's client keeps the File objects (`client/held-files`) — a drop or a choice
heard by the one listener (`files-dropped!`, and the chooser's `change`), never a
listener of the component's — and a native port the bytes it read (`Session.hold(files:
under:)`, `heldFiles`). What the gadget provides is **their names, one a line** (`:value`,
a live relation as a `:field`'s text is), and two more live relations its own followers
draw (`live/drawer!`, by difference): `:files` (each file's name and size) and `:said`
(what was last said of them). An effect takes the files of the gadget its command was
given by — the one its button's view holds the argument in (`files-given`, from the
button's reads; else, from a sheet, the drawn one holding exactly the names given) —
by the gadget's name (`files-held`), never by parsing names across gadgets; says what
becomes of them (`files-said!`); and may say it is sending them (`files-sending!`, so a
second press sends nothing). The chooser is out of sight but takes the keyboard's
focus, its label showing it; a drag leaving into the target's own children is no
leaving. Its gadget class is `"files"`; the SwiftUI port draws it as a button
that opens the picker for several and the files held (`FilesGadget`; no drop target).
**`files-chooser`** is the framework's view that `:edits "files"` — the gadget alone — so
wherever files are asked for they are asked for there; a command's argument says so
(`[:files :any "files"]`).

**A view that accepts a command where it stands.** A view that `:accepts` a command and
has its own `:button` for it is drawn in a page, not in a sheet: when it is expanded the
button is told where the view holds each argument (`:accept`, `{argument live-name}`,
from the view's `:args` and the sources they name — under the instance's name where it
has one). The browser's button then says `data-accept-command` and `data-accept-args`,
and the one loop reads each argument there and runs the command asking in no sheet (as
"A view drawn in the page accepts a command", above). A port is told the same in the
gadget (`"accept"`: each argument the command lacks, in its order, with the live name it
is read under), and the SwiftUI port's button sends the command with what the session
holds under each (`Gadget.sending`). Such a view is never a sheet's: `accepting` passes
over a view that issues its own command (`issues-own?`), so the sheet is asked by
another view that accepts the command, or by its signature.

**The upload box is a view** (the author's instruction). The ingest page's `:upload` code
component — hand-written HTML, a `upload` command whose effect read the name and note by
their classes, and the shell's drop listeners — is gone. The tag `upload` is now a
composite, `components/upload.edn` (so a document that places `[:upload {}]`, an overlay
included, still has it): it `:accepts :upload-files` and is made of
`[:acceptor {:type "files" :as :chosen}]`, the `upload-about` view (a name and a note —
composed, not drawn again; `upload-files-values`, the sheet's, is that view under the
names of the files) and a button naming `upload-files`, its `:args` mapping the files, the name
and the note to their sources. The command's effect in the browser (`wiki.ui.shell`,
`client/effect!`) takes the files of the gadget its button names, sends each to
`/api/ingest-file` and files the batch with `/api/ingest`; what becomes of them
("uploading …", "filing…", "filed … — queued for ingest", what went wrong, "choose files
first" — nothing is sent with none; a press while they are sent is refused, and leaves
what is said of them) is the gadget's live `said`, drawn under them; what it could not do it rejects, so
only a filed upload has the box cleared (by the framework). Its own styles are the
wiki's (`viewer/style.css`), not the framework's. The markup is not the old one's (the author's instruction: it may
drift). WikiKit's own route is unchanged — its bar's button picks the files and runs
`upload-files` with their names, asked the rest in `upload-files-values`' sheet — and its
handler takes the files of the box's files view when the box's button ran it
(`Session.accepted`), else the bar's: each route takes only its own, and the bar's
files sent are let go of by the handler, the box's by the core; a press while one route's
files are sent is refused ("already uploading"). Its `UploadPane` and `upload` handler
are gone.

Tests: `co.fwoar.moldable-test/a-value-is-asked-for-by-an-acceptor-of-its-kind`
(expansion, the markup, the panes, the button's reads, no sheet for a view with its own
button, the problem of a kind no view edits, the kind chooser); the conformance
document's acceptor; the browser run's ingest page (the box's shape and its button's
reads; nothing sent with no files; a dropped file held and listed; the button pressed
sends each file, then the batch with the name and note, says so and clears the box —
files, name and note; a second press while sending sends nothing and leaves what is said, a file
dropped meanwhile is kept, and a field of the same name drawn before the box is not
read; away and back the box is empty and an upload sends exactly what is shown — the
server's answers stubbed, so nothing is filed); the acceptor test's two named instances
and its checks of an acceptor with a child, with `:live` and in a composite no document
places; WikiKit's `testAPageIsEditedSharedAndUploadedTo` (files the session holds, given
by the box's button and cleared with its fields once filed; refused while sending, the
box left as it is, as it is when the command is not available; the bar's file of the
same name neither sent nor let go of; nothing sent with none; a UI arrived at afresh
holds no files and no typed name or note, the same UI shown again keeps them); the
conformance case `what-an-accepting-view-clears-is-the-cores-decision-as-the-browsers`
(the core's `acceptedClears` equals `interact/accepted-clears`); the browser run's
refused editor save, which keeps the editor's text.

What it does not do:

- **A native port has no drop target**: the picker is its way to files.
- **`upload-files-values` still shows the files as text** in its sheet (WikiKit's
  route); where it stands in the box it is given none.
- **No other shipped command says the kind `"files"`**, and the designer's properties
  pane still asks the store for an editor itself (as for `:edit`).

**A value read from a source, edited where it stands** (`ticket:dce27dd6`,
the author's instruction). `:edit`'s `:value` was text when the document was expanded — a
slot's, a prop's, or written out — so an attribute of an object could not be edited in
place through `change`, which wants the value held now. `:edit` now takes, in place of
`:value`, **`:current`**: a source whose first value is what is held, as a `:menu` that
acts has:

```clojure
[:edit {:is "text" :current :detail :command [:change [:prop :object] ":task/detail"] :label "Detail"}]
```

- **The view takes its value when it is drawn.** Expanded, the editing view is given
  `[:source <name>]` as its `:value` — a third way of writing text, beside a string and
  `[:state slot]`: *the first value the source holds when the node is drawn* (an entity
  its ref; nothing where it has no row). It is not `:edit`'s alone: **any prop that
  takes text (`:string`) may be written `[:source name]`** — a `:field`'s `:value`, a
  `:grid`'s `:rows`. `check` holds it to a source of the document; in a composite, one of
  its own sources is its instance's (`local-sources`); and what a node reads this way is
  among what it depends on (`prop-sources`: the slots that source's inputs read are the
  node's, so a drawing kept by its records is made again when they change).
- **Compare-and-set from what the query holds.** The command is given the held value
  before the new one — `[:change object attribute held new]` — as a plain value, tagged
  (`{"value" "…"}`: text that begins with a mark is still text). The browser's wrapper
  says it (`data-edit-command`), a pane's `"changed"` and `"value"` say it, and the one
  listener and `Session.commit(live:)` add the new value as before. The UI is drawn
  again from the graph after the command, so the next change is from the new value.
- **An object that holds nothing is changed from the empty text.** Nothing at all
  would be an argument the command *lacks*, and be asked for in a sheet; so `:edit` gives
  `{"value" ""}`, and `co.fwoar.moldable.change/checked` reads an `old` of `""` as
  nothing **where the object holds nothing** (an object that holds the empty text is
  still changed from it). A change from `""` to `""` or to nothing is refused as nothing
  to change.
- **A field that accepts only what it offers is settled before the command runs.**
  Where the view that edits is a strict field (the object chooser, below), the listener
  first finds the value what was typed names (`settled-choice!`: among its options, or
  by the store where it holds only some); what names none is marked (`aria-invalid`),
  said in the pointer line, and nothing is run.

Tests: `co.fwoar.moldable-test/an-edit-reads-its-value-from-a-source` (expansion, the
markup, the panes, the records' drawing following a slot, the checks);
`moldable-app-test` (the empty text as nothing, over HTTP); the conformance document
has one (`year`: the core's tree equals the server's); the framework's browser run (a
name changed where it stands and the graph holding it, a note written where there was
none); the Swift port's `testAValueReadFromASourceIsChangedFromWhatIsHeld`.

What it does not do:

- **The value is text.** What a query holds is given as it prints (`1815` as `"1815"`),
  as a `:menu`'s `:current` is: an attribute that holds a number is refused by `change`
  (the object holds `1815`, not `"1815"`). Nothing here knows what an attribute holds.
- **`[:source name]` is read where text is drawn, not among a source's `:inputs`**: a
  view that passes its `:value` on to a query of its own is not given it this way.
- **A `:menu` that acts still gives nothing at all for an object that holds nothing**
  (its command then asks for `from` in a sheet): unchanged, a ticket.
- **No shipped UI uses it yet**: nothing a reader sees changed.

**The sheet follows what is typed in it, and begins on what the object holds**
(`ticket:9f5e3fee`, the author's instruction). The sheet a signature makes was made once: a
value of the attribute another argument names (`{:of attribute}`) was a plain field
while the attribute was itself typed into the sheet, and a menu of an attribute's values
began on what the command had, not on what the object holds.

- **A value's spec may say whose it is**: `[name :any {:of attribute :on object}]` — *a
  value of the attribute `attribute` names, as the object `object` names holds it*.
  `change` says so (`[:to :any {:of :attribute :on :object}]`). Where the command has
  nothing for the argument, `signature-view` looks up what that object holds of that
  attribute now (`held-now`: one value; another object as its ref) and the control
  begins on it — the menu's choice, the field's text, the editing view's `:value`. What
  the command has for the argument still comes first. Carried by every port as written
  (`"is"`, `specs`; `store/arg-specs` admits it); `check-command` holds `:on` to another
  argument of the command, with `:of`.
- **A field that decides how another is asked for says so.** The fields of the arguments
  a spec names with `:of` or `:on` are given `:decides` (a prop of `:field`): the gadget
  says `"decides"`, and the browser's field names the command **`sheet-follow`**
  (`data-decides`, `data-value-command`; every UI has it, `:unlisted`). When such a field
  changes — left, or Return — the effect asks the server for the sheet again with what
  its fields now hold (`/api/ui-accept`, the arguments as they stand, an empty one
  lacking) and draws it **by its difference** (`dom/draw!` on the sheet's body): a field
  still asked for the same way keeps its element, what was typed and the focus; the one
  that is now asked for another way — a menu of the attribute's values, the view that
  edits what it holds — is put in new, and the focus goes to the element under the same
  live name. An answer to what is no longer the last asked, or for a sheet that has
  gone, is not drawn. Where each argument is read is taken from the new answer.
- **Accepted while it has not followed, it follows first and stays**
  (`sheet-stale?`: Return in the attribute's field accepts before the field's change is
  heard): the sheet is made again, the line says *asked again by what was typed: accept
  it once more*, and nothing is run.
- **In the SwiftUI port** the session keeps what the loop asked (`Asking.asked`) and
  what each deciding gadget held when the sheet was made (`decided`);
  `Session.followSheet()` asks for the panes again with what the gadgets hold, and
  `acceptSheet()` does that instead of accepting while `sheetIsStale`
  ([[moldable-native]]).

Tests: `a-value-of-an-attribute-is-asked-for-by-what-the-attribute-holds` (the lookup
for a menu, a field, an editing view, a ref; `:on` checked; the deciding fields and
gadgets); the framework's browser run (the attribute typed and the new value beginning
on what is held, the attribute's field the same element; a ref attribute asked for in
the chooser; accepted stale, it stays; then the change made); `loop-test`; the Swift
port's `testASheetFollowsTheFieldsThatDecideHowAValueIsAskedFor`.

What it does not do:

- **A native sheet follows only when it is accepted** (Return or the button): the port
  does not hear a field being left, and `followSheet()` is not called from one.
- **The standalone application cannot declare an attribute's values or role** (its
  `/api/schema` takes neither), so its browser run shows the lookup and the chooser,
  not the menu appearing; the menu is tested on the JVM.
- **`change` still refuses an attribute that holds another object or many values**:
  the sheet asks for one in the chooser, and the change is then refused. A ticket.

**Editors by role: prose, and an object chosen** (`ticket:5e8ef273`,
the author's instruction). `attribute-kinds` looked for a view that `:edits` an attribute's
role, `"choice"` or its kind, and none was shipped for a role or for `"ref"`. The
framework now comes with two (`co.fwoar.moldable.builtin/components`, beside its views
of any object; a knowledge base's own view that `:edits` the same kind and sorts before
it takes its place):

- **`text-editor`** `:edits "text"`: a `:field` of eight lines. Every attribute whose
  role is text (`:attr/role`), and every argument that says `[name :any "text"]`, is
  asked for in it — in a sheet, or where it stands (`[:edit {:is "text" …}]`).
- **`object-chooser`** `:edits "ref"`: a `:field` that completes among every object
  (`[?e :entity/isa _]`: whatever is of some type) and accepts nothing else, giving the object's ref. Of a
  graph of more than fifty objects it is sent the first fifty and the store is asked for
  the rest as it is typed (`ticket:c425d2f6`). Every attribute that holds another object
  (`:attr/kind "ref"`), and every argument that says `[name :any "ref"]`.

Both are made only of gadgets, so a native port's sheet draws them
(`drawn-natively?`). They are in the graph as views (`view:text-editor`,
`view:object-chooser`).

What it does not do:

- **Nothing a reader of this knowledge base sees changed**: no attribute of its schema
  says a role, the one writable attribute lists its values (a menu), and no shipped
  command says the kind `"text"` or `"ref"` — which commands should (a ticket's detail,
  a reply's text) is still the operator's to decide.
- **The chooser offers every object**, not those of the type the attribute points at
  (the schema does not say one).

**A `:menu` over a long source is a field that is searched** (`ticket:6a2d885c`,
the author's instruction). A `:menu` was a `<select>` of every row of its source, however
many: against the rule that a completing control is sent at most fifty
(`interact/completion-limit`).

- **Over a query that finds more than fifty** a `:menu` is no select but the gadget a
  strict `:field` with a `:source` is (`long-menu`): a `text-field` that completes among
  the rows and accepts nothing else, sent the first fifty in the order they are called,
  with `"complete"` (the query, its inputs, how many) — so it is searched as it is
  typed by the command `complete-field` and settled by the store, exactly as a field is.
  A source of fifty rows or fewer, and a component's data (there is no query to ask),
  is a select as before.
- **It begins empty** unless `:initial` (or, acting, `:current`) names one of the rows —
  which need not be among those sent — where a select began on its first row; and it
  provides what it begins on, so nothing where it begins empty.
- **A menu that acts** (`:command`) names its command as a *choice's*
  (`data-choice-command`, the gadget's `"value-changed"` with `"strict"`): on a change
  the one listener settles what was typed (`settled-choice!`) and runs the command with
  the value it names, bare, as a select's option is — never with what was typed. What
  names none is marked and nothing is run; an empty field runs nothing.
- **In a sheet** it is one of the strict fields `sheet-accept` settles.
- **In the SwiftUI port** nothing was added: a strict field that says `"complete"` was
  already a button opening a searched list. `Gadget.changed(to:)` gives a strict
  field's choice bare, as an option's, not tagged as typed text.

Tests: `a-menu-over-a-long-source-is-a-field-that-is-searched`; the framework's browser
run (a view's menu over sixty in a sheet; a menu that acts, refusing what names none
and run with a choice never sent); `PortTests` (`changed(to:)`).

What it does not do:

- **A native pane still holds every option** (a port offline has no store to ask), as a
  field's does.
- **`:remember` is not honoured by the long form** (a field is not a select); no
  shipped menu is long.

**Keys are read one way by every port** (`interact/keyed-command`). A command is bound
by `:key` (one character, no modifier, while nothing is being typed into) or `:keys` (a
chord, `"cmd+shift+h"`, or since `ticket:c033c876` a vector of chords; `cmd` is the
platform's command modifier — ⌘, or Ctrl elsewhere). The browser used to honour only `:key` and the native menus only `:keys`;
both now honour both: the browser runs a chord wherever the focus is (one that holds
only Shift, not while typing), and a native menu item takes a bare `:key` as its
shortcut. `normalize-keys` moved to `interact` so the check and the ports share it.
A `:key` may also name a key that types no character (`interact/named-keys`: `Home`, `End`,
`PageUp`, `PageDown`, as `KeyboardEvent.key` names them; the author's instruction), and
`interact/bare-keys` answers at once every key a press with no modifier runs, for a native
port's key monitor, which must know whether a press is its own before it could ask
([[moldable-native]]). A key's name is drawn in Apple's signs where a palette or a bar says
it there (⇞ ⇟ ↖ ↘).

Left from that ticket, each a ticket: an acceptor composite found by presentation
type and a keyboard way to answer an argument that is pointed at (`ticket:0db4d0d2`,
done: above); a command palette with defaults and a history of presentations
(`ticket:16b77f7a`, done: below); commands that say when they are enabled, and typed
sequence slots (`ticket:47c5e005`).

**Every command by name: the palette** (`ticket:16b77f7a`, the author's instruction). The
fourth of CLIM's ways to a command — its name, typed — after the pointer, the menu and
the key. The command **`command-palette`** (every UI has it; its chord is
`cmd+shift+p` — and `cmd+/`, below — and a frame gives it a visible control: the framework's frame a button
*Commands…* at the end of its line of links, the wiki's top bar *❯ commands*) opens a
sheet that lists the commands of the table in force — the UI's that is showing over
the frame's — each by what it does (`:doc`), with its name and its key. What is typed
in its field narrows the list; a command chosen (its row, or Enter for the one selected: the first, until an arrow key moves it)
closes the sheet and is **run by the one command loop with nothing given, exactly as
its key would run it** (`run-command!`): a value it lacks is asked for in the sheet
its signature makes, an object by pointing — or by name, or by the one offered
(below). The palette is not a second way of running anything.

- **What it lists is the interaction model's** (`co.fwoar.moldable.interact/palette`,
  given the table and the text; every port lists the same): every word typed must be
  in the command's name, its `:doc` or its `:label` (case ignored); those that begin
  with what was typed come first, then by what they do. `interact/key-label` reads a
  binding in the platform's signs (`⇧⌘H`; `Ctrl+Shift+H` where `cmd` is Ctrl).
- **A command says when it is not offered by name: `:unlisted true`** (a command's key
  like `:sheet`; checked). A gadget's own command — it acts on the element that names
  it (`show-tab`, `sort-view`, `sheet-accept`), or takes what only a gadget holds
  (`set-slot`, the forms of `:schema` and `:facts`, `change`, a note's card) — says
  so. `interact/listed?` is the test. The wiki's `search` and `ask` are listed, by
  the operator's decision (the author's instruction): chosen in the palette, `search` asks
  for its text in a sheet and then does what typing in the search box does, and `ask`
  asks for the question and the model in its own sheet. The wiki's native app handles
  both (the author's instruction): `ask-with` as its *Ask* always has, and `search` by
  showing the UI `search` for the text given (`WikiKit/Wiki.swift`), drawn by the
  panes it already has for a search's results.
- **A view's own command is not listed either.** In the table it now says whose it is
  (`"view" "person-known"`, beside its name `person-known.wave`), and the palette
  leaves it out: it is run only inside its view, from a presentation or a gadget
  there, and a name is typed in no view. (A key cannot run one for the same reason.)
- **The sheet is drawn by the client and is all gadgets**
  (`co.fwoar.moldable.sheet/palette`): its field's typing issues `palette-filter`
  (the list drawn again by its difference, `dom/draw!`), each row is a button naming
  `palette-run` with the command's name, and its accepting button is the sheet's
  own. The three effects are `palette`, `palette-filter` and `palette-run`; nothing
  listens but the one listener. It does not open while an object is being pointed
  at, nor over a sheet that is asking.
- The framework's own frame (`#shell`) is now heard by the one listener
  (`co.fwoar.moldable.boot`), so a gadget placed in a frame's document acts.

**The history of presentations.** The loop keeps what was last pointed at, the newest
first (`interact/remember`, at most `interact/history-limit`): a presentation a
gesture ran a command on (a click, a menu entry, a drop), and one that answered an
argument — pointed at, named in a sheet, or taken as offered. Hovering is not
pointing. It is the loop's, not a UI's: in the browser it is kept from one UI or page
to the next for as long as the page is open (a link followed is the page pointed
at), and nowhere else.

- **An object a command lacks is offered the last of them that fits its type**
  (`interact/default-object`: the argument's type is the presentation's own, a
  supertype of it, or one of its computed types; what the command's other arguments
  already are is not offered again). In the line that says what is wanted
  (`.ui-accept-bar`) it is a third gadget, **use ‹what it was called›**, naming the
  command `accept-default`; Enter takes it too, while nothing is typed into. **It is
  offered, never taken**: nothing is answered until the person says so, and pointing
  at something else, naming one, or giving the command up are as before.
- **In a sheet** (a command that also lacks a value has all its arguments asked for
  in one) the field of an object the command lacks is proposed the same
  (`interact/default-args`), where it is seen and can be changed or emptied.
- So *Inspect* chosen from the palette after following a link offers the page just
  arrived at.
- **An object is wanted on a page as it is in a UI.** The palette makes every command
  reachable from a page, where what is showing is no UI's root but the frame's
  places: there the line is put in the place the page is drawn in (`dom/mount`), the
  page's presentations that can answer are outlined (the styles of `.ui-accepting`
  no longer ask for `.ui-root`), and Escape, `/` and Enter are heard while an object
  is wanted wherever it is asked for. Before, a command that lacked an object there
  waited with no line, no cancel and no Escape.
- **Everything the loop hears is marked, the frame included** (the author's instruction,
  `ticket:7dff0e22`). The frame's sidebar draws its pages as presentations
  (`catalog-drawers`, heard by the listener on `<body>`), but the marks were made only
  inside the UI's root, so its pages were not outlined and the rest of it was not dimmed.
  Now every presentation of the document is asked whether it answers (each as the
  listener that hears it finds it: `presentations-around` under its nearest
  `[data-ui-listening]`), and `.ui-accepting` is put on every listening element outside
  the UI's root as well as on the root; all of it is taken off when the wait ends.
  Choosing a page in the sidebar answers the command, as choosing one in the page does.
  A native port already did so: what can answer is worked out over every tree the
  session shows, the frame's among them (`Session`'s `Interaction.Basis.roots`).

**In a native port** both are the core's ([[moldable-native]]): the loop's `palette`
is the same list, its `run` keeps the history (the core holds it) and says what to
offer (`"wanting"`'s `"default"`; a sheet's field proposed), and the SwiftUI port
shows a palette sheet (the menu bar's *Go ▸ Commands…*, a toolbar item) and a **Use
‹title›** button in the line that says what is wanted.

Tests: `co.fwoar.moldable-test/every-command-by-name` and
`the-history-of-presentations`; the framework's browser run (the frame's control,
the chord, the list narrowed, a command run from the field and from its row, its
value asked for; the offer after a click, after an alt-click, from the palette, by
its button and by Enter, and none before anything was pointed at); `test/ui/e2e.mjs`
on a page (the top bar's button, the wiki's commands, *Show a page*, then *Inspect*
offered the page a link led to); `loop-test`
(`the-palette-and-the-history-of-presentations`) and the Swift port's
`testThePaletteRunsACommandByNameAndOffersTheObjectLastPointedAt`.

What it does not do:

- **A command that cannot be run here is not listed** (it was, until `ticket:47c5e005`
  gave commands a way to say when they are enabled): `interact/palette` given the
  interaction's env leaves out what `interact/enabled?` refuses — an operation the
  session lacks, a `:when` that does not hold — so *Edit this page* is not in the list
  on the index. The native loop's `palette` takes the port's `tested` answers for the
  same. It is left out rather than greyed: a name that would run nothing is not offered.
- (The list was not walked with the arrow keys, and Firefox keeps the chord for
  itself: both are done, below — `ticket:c033c876`.)
- **A command's key runs it only while a UI document is showing** (`/ui/<name>`), as
  before: on a wiki page no key of the table is heard. The palette's own chord is
  the exception, heard wherever the frame is, so on a page the palette is the
  keyboard's way to every command.
- **The history is not kept across a reload**, is not shown as a list to pick from
  (CLIM's `C-M-y`), and a value is never offered from it — a value is typed.

**The palette's list is walked with the arrow keys, and it has a second chord**
(`ticket:c033c876`, the author's instruction).

- **Up and Down move a selection through the list; Enter runs the row selected.**
  Before, Enter ran the first of what was typed and the rest were reached by Tab or a
  pointer. Now what is typed selects the first it finds, an arrow key moves the
  selection from there — past either end it goes round; from none, Down is the first
  and Up the last — and accepting the sheet (Enter in the field, its *run* button)
  runs the row it is on. With nothing typed and no arrow pressed no row is selected
  and accepting runs nothing, as before. The field keeps the focus and what was typed
  throughout: the list is drawn again by its difference (`dom/draw!`), the selected
  row marked `aria-selected` (the bar at its edge, which the first row has always had,
  and a tint). A row is still a button — a finger or a pointer runs any of them.
- **The arrow keys issue a command**, `palette-move` (`:unlisted`; its argument 1 or
  -1), from the one listener's key handler, where Enter in a sheet's field already
  issues `sheet-accept`; nothing else listens. Where the selection goes is the
  interaction model's (`interact/palette-step`), so a native port steps the same way.
- **A command may be bound to several chords**: `:keys` is one chord or a vector of
  them (`interact/chords`; checked, and two commands on one chord are reported
  whichever of a command's chords it is). Every one runs the command
  (`interact/keyed-command`); the first is the one a menu, a toolbar's tooltip and
  the palette show, and the one a native menu item takes.
- **`command-palette` is on `cmd+shift+p` and on `cmd+/`.** Firefox opens a private
  window on the first and never gives it to the page; it has nothing on the second
  (nor has Chrome). The first stays as it was. (`/` is typed with Shift on some
  keyboards — a German one — and the chord is then not this one: the visible
  control is the way there.)
- **In the SwiftUI port** the palette sheet does the same: Up and Down in its field
  move the selection (`Session.paletteStep`, the core's `paletteStep`), the row is
  tinted and scrolled into view, and Return runs it (`Session.acceptPalette(_:selected:)`).

Tests: `co.fwoar.moldable-test/every-command-by-name` (several chords, the step);
the framework's browser run (the second chord, the selection walked and gone round,
the focus and the text kept, Enter running a row that is not the first);
`test/ui/e2e.mjs` on a page; `loop-test`; the Swift port's
`testThePalettesSelectionIsMovedByTheLoopAndReturnRunsTheRowSelected`.

Not done: **the native palette has still only been unit-tested and built**, never
tried by hand (the sheet's focus, Return, the arrow keys reaching a focused text
field on the Mac, the toolbar item on a compact bar); **the history of presentations
still does not survive a reload** — whether it should is the operator's to say; and
which commands are `:unlisted` is as it was.

The framework's document `layout` (`/ui/layout`) uses each of the new containers
once, over whatever graph there is. Each has a native pane (`Layout.swift`:
`LazyVGrid` tiles, a segmented picker for tabs whose choice runs the tab's command, a
`DisclosureGroup`), and the conformance document holds the core's panes equal to the
server's for all of them.

**Two more subsystems are objects with views** (`ticket:b211a3e3`, the author's instruction).
The health report and the ingest queue were each a list a program printed; each is now
entities of a declared type, shown by views found by that type and a document of the
program's.

- **Health checks.** The snapshot derives every check as an entity (`check:<id>`, type
  `check`; `failing-check` where it found something) and each thing a check finds as an
  entity (`finding:<check>:<what>`, type `finding`) that names its check and what it is
  about ([[graph-store]]). The document `health` (`/ui/health`) is four tables — errors,
  warnings, notes, and the checks that found nothing — and an inspector; `check-brief`
  (level, how many, what it looks for, what to do) heads `check-card` (everything found,
  each a link to the page with what the check says of it). The views' example is
  `check:untyped`, which every knowledge base has. The document is a report and nothing
  more: a check's card has no commands to act on what it found (the author's instruction;
  `ticket:3b67936d`).
- **The ingest queue.** The pipeline loads each request of `.wiki-ingest/queue/` as an
  entity (`ingest:<id>`, type `ingest`; `open-ingest` until it is done) whose files are
  references to the raw files ([[ingest-queue]]). The document `ingest` keeps its drop
  target and shows the queue under it; `ingest-brief` (status, when, the operator's note,
  the files) heads `ingest-card`, which adds what has been made of the files: their
  extractions, the pages that cite them, and the files the health check still finds no
  page reaching — a query across the two. These two views have no `:example`: the queue
  is local state, so none can come with the program.
- **The Ask runs** (`ticket:8d3c15b8`, the author's instruction). Each question put to the
  Query is recorded in `.wiki-ingest/asks/<id>.json` and loaded as an entity
  (`ask-run:<id>`, type `ask-run`), each of its tool calls one of its own
  (`tool-call:<id>/<nnn>`, type `tool-call`), the pages it was seeded with and the page a
  `read_page` call read references ([[viewer]], "Every run is recorded"). The document
  `asks` (`/ui/asks`) is the runs in a table and an inspector; `ask-run-brief` (status,
  model, where and when it was asked, how long it took, how many calls, the question)
  heads `ask-run-card`, which adds the answer drawn as Markdown, what ended a failed run,
  the seeds, and the tool calls as a `:list` drawn by `tool-call-brief` (the tool, what it
  was given, the size and start of what it returned, how long it took, the page it read),
  a view useful by itself. Unlike the queue's, these views have an `:example`: the
  program ships one invented run (`wiki/ask-example.json`, `ask-run:example`): program
  data, derived into every commit as the program's UI documents are, where the runs
  recorded here are local state laid over the reading — local state cannot come with
  `wiki init`, so the example comes with the program. A reader whose capability may not ask is drawn
  the document with no runs: they are cut from the graph it is given. A page's views do
  not list the runs that read it (the author's instruction): the run's references to a page are
  `:graph/quiet` in the schema (`:attr/quiet` on the attribute's entity), and what
  lists what points at an object — the graph panel, `entity-facts`' "Pointed at by" —
  joins on that to leave them out, naming no attribute.

Not done from that ticket, and why:

- **Commands on a check** (draft a transaction for the stale pages, rebuild embeddings,
  regenerate a summary): each needs a route of the server with its operation, and the
  first asks a model, so it must show the picker. The report is read-only.
- **The facts and the log** had no view of their type, and a log entry was not an object
  at all. Both have views now (`ticket:cf14e603`, below: "A fact and a log entry have
  views"); `/facts` and `/log` are still drawn from the month's file, and `/ui/facts` is
  still the wiki's document, for the reasons given there.
- **Ask runs and tool traces** were kept nowhere: an answer was streamed to the page and
  gone with it. Making them objects needed a decision first, which the operator has made
  (the author's instruction): a run is local state, as the ingest queue is, and only `ask`
  reads one. They are objects now (`ticket:8d3c15b8`, above: "The Ask runs").
- **Nearest neighbours as a capability and an inspector tab**, and **start, done, drop and
  resolve as commands** of the tickets' and the review queue's documents: not begun.
  **`/graph`'s script is retired** (`ticket:bb09a1a9`, the author's instruction): `/graph` is the
  UI document `graph` — the framework's `:query` (given slots for its views and for the
  example query chosen, and the application's examples as the capability `:query-presets`),
  `:schema`, the health report's tables and inspector in `:details` folds (one opened by a
  slot: `?health=1`), and the `entity-facts` view of an entity clicked — and `graph.js`, its
  vendored d3-force and the shell's calls into it are gone: a drawn graph is made draggable,
  and a table sortable, by the framework (`co.fwoar.moldable.force`).

### When a command is enabled

A command says when it applies (`ticket:47c5e005`, the author's instruction). Before, it
could not: a command was there for everyone, in every state, and the wiki's shell
showed and hid its own controls by hand — `updateEditButton`, `updateRefineButton`,
`updateShareButton` and `updateAskAccess` in `app.js` and `share.js` set `hidden` on
the top bar's buttons and the Ask row from the kind of page showing and from what
`GET /api/session` said the session may do. A native port had no such script, so its
menus offered Edit to a device that may not edit.

```clojure
:edit-current {:doc "Edit this page" :args [] :do [ [:edit-current] ]
               ;; the session's capability must allow every one of these
               :ops  ["edit"]
               ;; and this must find something, in the state the UI is in
               :when {:query  [:find ?p . :in $ ?p :where [?p :node/ns "wiki"]]
                      :inputs [ [:state :page] ]
                      ;; and what would make it hold, said where it is disabled
                      :enabled-by "Show a page of the wiki to edit it."}}
```

- **A disabled command says what would enable it** (the author's instruction, the author's instruction):
  a `:when` is the condition *and* the words for it — `:enabled-by`, required (`ui --check`
  reports a `:when` without it, or a bare query). The table carries the words as the
  command's `"hint"` (the query stays on the server), and one portable function says why a
  command may not be run now: `co.fwoar.moldable.interact/hint` — the operations the
  session lacks (what `withheld` always said), else the `:enabled-by` — and `hints`, for
  every disabled command of a table. The server draws a disabled gadget with
  `data-command-hint` and, where it has no title, a `title` saying it
  (`ui/disabled-html`); the browser's command loop puts the same marks on and takes them
  off (`client/enablement!`), and says the hint when a disabled command is run all the
  same; a native port's menus and its notice say it (`loop/withheld` given the answers and
  the state).
- **A toolbar's item that does not apply is drawn disabled, saying why**
  (the author's instruction): what is drawn for a command's sake alone (`data-when-command`)
  is marked as any gadget is, and hidden only where `co.fwoar.moldable.interact/hidden`
  says — where the session was not given the operations the command needs (a reader on a
  share link sees no Edit), or where it is a toggle that does not apply (one state of a
  switch that is two commands, whose twin stands in its place: *A command presented by
  place*, below) — a tool's own commands are drawn disabled like any other
  (the author's instruction). Those commands say their hints in the table (`"hint"`), shown as
  a disabled item's title.
- **A command can apply by what the document shown draws** (ticket a7bd063c):
  `:when {:shows :annotate-selection :enabled-by "…"}` holds where the document's layout
  draws that component, with no query — so Annotate and Highlight (the frame's `:page`
  table) apply wherever a passage can be marked (a page, a source, a federated page, any
  UI that asks for the behaviour), and say so elsewhere. It is answered with the other
  `:when`s (`ui/enabled-commands`), so the server, the browser's own drawing and the
  native core agree.

- **`:ops`** names operations of the session's capability: the command is enabled
  only for a session that holds them all. They are the keeper's names (`wiki.cap/ops`
  for the wiki, `read ask edit design` for the framework's own application) — what
  the route the command ends in asks of the token anyway. The session's operations
  are **given to the table by the application**: it binds
  `co.fwoar.moldable.ui/*operations*` around what it draws for a request, from that
  request's token and nothing else, and `ui/table` writes them as the table's
  `"ops"`. A browser's host may say them later (`client/operations!`: the wiki's
  viewer hands over what `GET /api/session` answered, once it has signed in), and
  that outranks the table's. Where nobody says what the session may do — a document
  drawn at the command line, the core offline — nothing is held back on that account;
  the server still refuses what the token does not allow.
- **`:when`** is a query over the state, as a translator's and a view's `:when` are
  queries over an object: a Datalog query, or `{:query q :inputs [[:state slot] …]}`
  as a source is written. The command applies where it finds anything. An input
  whose slot is empty, or is no slot of the document showing, means it does not
  apply — so a command "about the page shown" is enabled exactly in the documents
  that show a page, with no list of them anywhere. The query stays on the server:
  in the table the command says only `"tested" true`.
- **It is answered where tested translators are.** `co.fwoar.moldable.ui/enabled-commands`
  runs the `:when`s for a state -> `{name true}`; `ui/applicable`, given the state,
  puts that under `"commands"` beside the translators' answers (`POST
  /api/ui-applicable` takes `state`; the native core's `applicable(source, objects,
  state)`). Because it depends on the state alone and not on what is drawn, **every
  drawing also comes with it** — `"tested" {"commands" {…}}` in what `GET
  /api/ui/<name>`, `POST /api/ui-records`, `POST /api/ui-draft` and a pane tree
  answer, and in the `page-ui` a page arrives with — so a port knows what can be
  done before it has asked anything, and a redraw in a new state brings the new
  answer.
- **One predicate, for every port**: `co.fwoar.moldable.interact/enabled?` (`env`'s
  table, answers and `:ops`; `interact/disabled` lists the commands that fail it).
  A translator to a command that is not enabled does not apply
  (`interact/applicable`), so nothing lights up for it and it is in no menu; such a
  command has no key (`keyed-command`); and it is not run, whatever named it — the
  browser's `run-command!` says "not available here", the native loop's `run`
  answers `{"disabled" {"command" "doc"}}`.
- **A gadget naming a disabled command is drawn disabled, or not at all.** In the
  browser `co.fwoar.moldable.client/enablement!` marks the page after each drawing
  and whenever the table, the answers or the session's operations change: an element
  naming a command (`data-command`, `data-value-command`, `data-form-command`,
  `data-submit-command`) is disabled — a control by the browser, anything else by
  `aria-disabled` and `.ui-disabled` — and an element drawn only for a command's sake
  says `data-when-command="<name>"` and is `hidden` unless that command is enabled. It
  undoes only what it did (`data-command-disabled`), so a control a component drew
  disabled stays so. Natively `Session.disabledCommands` is the core's answer
  (`loop/disabled`), asked again when the table or the answers change: a gadget is
  `.disabled` (`Gadget.commandName`, `PaneContext.enabled`), a menu bar's entry is
  (`MoldableCommands`), and an application's toolbar passes `Session.enabled(name)`
  to its items (the wiki's Annotate, Page and Ask items, and its selection actions).
- **The wiki's commands say theirs** (`wiki.ui`): `ask`,
  `refine-current`, `refine-page`, `ask-refine` need `ask`; `edit-current`,
  `page-save` need `edit`; `share-current`, `share-page` need `share`; `annotate`,
  `highlight`, the notes' commands, `reply` and `file-ticket` need `annotate`;
  `ask-file` needs `file`; `upload-files` needs `ingest`. The three that
  act on the page shown also ask about it, over the `page` slot every page's
  document has: `edit-current` a wiki page, a source or a raw file that is text;
  `share-current` a wiki page or a document that is a file; `refine-current` a wiki
  page. Of the framework's own, `explain-view` needs `ask`.
- **The imperative toggling is gone.** (`:doc-actions` was the bar then; since
  `ticket:35f4673b` it is the `:toolbar`, which draws the same marks from the command
  table: "The toolbar: the commands in force", below.) `:doc-actions` draws its three buttons
  `hidden`, each with `data-when-command`, and `:search-box` its Ask hint and model
  row likewise (`data-when-command="ask"`): the markup the server sends is what it
  was, plus that attribute, and what shows them is the command loop. The four
  `update…` functions, `sessionMay` and `editableRef` are deleted; `app.js` hands
  the session's operations over once (`sessionOperations`) and, opening the editor,
  says the page is no longer what is showing (`leaveDocument`). A button no longer
  carries the page it acts on (`data-ref`): the effect reads the `page` slot its
  `:when` was asked about. Refine is drawn only where the model registry lists a
  model (`[:doc-actions {:models :models}]`), which a query over the graph cannot
  know.
- **What changed for a reader**, each a place where the hand-written test and the
  command disagreed and the command is right: the **edit** button was shown to any
  session (the server then refused the save) and is now shown only to one that may
  `edit`; it was shown on a source *folder's* listing, which has no source to edit,
  and is not now. A UI document shown at `/ui/<name>` that has a `page` slot holding
  a page (`/ui/page?page=…`) offers them, since a page is what it shows.
- **The server draws a gadget as its command stands** (`ticket:91b3073d`,
  the author's instruction). It used to draw every gadget as if enabled and leave the
  marking to the script, so a gadget that only *disables* (no `data-when-command`)
  was usable in the first paint of a session that may not use it, and stayed so
  with no script (running it was refused). Now every drawing asks, once, which
  commands of the document are not enabled for the session it is drawn for, in the
  state it is drawn in — `interact/disabled` over the document's table,
  `*operations*` and the `:when`s answered for the state — and what each node drew
  is passed through `co.fwoar.moldable.ui/disabled-html`: an element naming one of
  those commands is given **exactly the marks `enablement!` makes**
  (`data-command-disabled`, `aria-disabled="true"`, the class `ui-disabled` and, on
  a control, `disabled`). So the script has nothing to do on arrival, and takes the
  marks away again by its own rule when the command comes to apply. An element
  drawn for a command's sake alone (`data-when-command`) is left to be shown or
  hidden, and one a component drew `disabled` is left as it is. The names are part
  of a node's **cache key** (`cache-key`), so an output record kept for a session
  that may edit is not what a reader is sent, a pane's token changes with them, and
  an HTML island comes marked too. Where nobody says what the session may do (a
  document drawn at the command line, the core offline) only the `:when`s disable
  anything. `enablement!` is unchanged and still decides what the page shows once
  it runs: the browser knows what the server could not (a table the host
  replaced, `client/operations!`).
- **The framework's commands that write the graph say `edit`**: `import-data`,
  `schema-set`, `schema-remove`, `schema-declare`, `fact-assert` and `fact-retract`
  (`design-ui`, `design-view` say `design`, `ask-for-ui` `design` and `ask`,
  `explain-view` `ask`). `change` names no operation: which one a change needs is
  each keeper's (`edit` in the framework's application, `change` in the wiki), and
  it is asked of the token narrowed to the object, not of the session.
- **A native session asks with its state.** `Transport.applicable(name:objects:state:)`
  posts the state to `/api/ui-applicable`, so the answer says the commands that
  have a `:when` too, over the graph as it is now; the session keeps that for the
  state it was asked about (`Displayed.Document.holds`) and reads the tree's own
  answer until then (`Session.applying`). `libs/moldable-native/README.md` has a
  section on enablement.
- **Not built.** A condition on what is
  *live* in the browser (the section being read, an editor open) cannot be a
  `:when`: the editor says it by leaving the document. And part 2 of the ticket —
  a slot that declares it holds a sequence of a type, in place of the `|`-joined
  path of `:columns`, the `:drill` effect and `ui/path-refs` — is not begun: it
  changes what an inspector's address looks like, and old addresses must still be
  read.

**A slot that holds a sequence** (`ticket:e1849758`, the second part of
`ticket:47c5e005`; the author's instruction). A drill-down's path was text — refs joined by
`|` — split apart in three places (`ui/path-refs`, the browser's `:drill` effect, the
native loop's), so a ref that held a `|` was two refs, and nothing said the slot held
a path. Now:

- **The slot says so**: `:ui/slots {:path {:type [:entity]}}` — a presentation type in
  a vector is a sequence of that type (`co.fwoar.moldable.ui/sequence-slots`; checked:
  one type, a keyword). The two inspectors (`inspect`, the framework's and the wiki's)
  say it.
- **In the state it is a vector of refs.** `co.fwoar.moldable.ui/state` — which every
  drawing begins with, on the server, in the browser's renderer and in the native
  core — makes it one however it came: text from an address, a vector from a port,
  the document's own beginning; nil while it is empty. The `:drill` effect
  (`interact/drill`) takes either and answers a vector, in the browser and in the
  native loop alike, so a port holds the vector it was told.
- **In an address it is written by one rule**, `co.fwoar.moldable.interact`'s
  `path-text` and `path-refs`: the refs joined by `|`, a `|` inside a ref written `\|`
  and a `\` written `\\`. `interact/state-query` writes every sequence by it, and
  nothing else splits or joins a path. An address written before the rule reads as it
  did (`a|b|c`; a `\` before anything but `|` or `\` is itself), and for refs that
  hold neither sign the address is what it always was — so no link changed.
- **A component that knows one value is handed the text.** A slot handle's `:value`
  for a sequence is its text by the rule — what such a slot always held — so the
  `:choose` that starts the inspector's path still shows a path of one object as that
  object chosen, and a query given `[:state :path]` is given what it was. `:columns`
  reads the refs back from it. Nothing an inspector draws changed.
- **A slot that says nothing is as it was**, and safe too: its text is read and written
  by the same rule, and after a drill it holds the vector.
- **What fits is checked**: `:columns` says its slot holds a sequence (`:sequence true`
  on the prop), and `ui --check` refuses one whose slot says it holds *one* object of
  a type (`{:type :person}`), naming the declaration to write. The designer's edit
  command `set-slot-type` takes the type in brackets (`"[entity]"`; the prompt says
  so) and its State pane shows a slot so declared as "a path of entity".
- *Not done.* The State pane has no control that makes a slot a sequence: it is
  declared in the EDN or by the command. A sequence's items are not checked against
  the type it names, and a view is not offered for a sequence slot by that type (an
  `:inspector` or `:object-view` on a sequence slot is not typed by it). A source
  given `[:state path]` gets the text, not a collection to bind.
- Tests: `co.fwoar.moldable-test/a-slot-holds-a-sequence` (the rule both ways, the
  state from text and from a vector, the same drawing and panes declared or not, the
  check, the edit command); `wiki.backend-test` (the drill's cases);
  `co.fwoar.moldable-native.loop-test` (the loop's drill and the address).

### An argument taken from a slot, and a command enabled by what it is given

Two things a command could not say, left from the board's buttons (`ticket:44fe1cd9`,
`ticket:3d1df84d`; the author's instruction).

```clojure
;; a document's command, about the ticket the document is showing
:start {:doc  "Start this ticket: take it, saying who you are"
        :args [[:ticket :ticket {:slot :ticket}] [:who :any]]
        :do   [[:start-ticket :ticket :who]]}

;; a view's own command, enabled by the object the view presents
:commands {:visit {:doc  "Visit whom they know"
                   :args [[:who :person]]
                   :do   [[:describe :who]]
                   :when {:query  [:find ?k . :in $ ?p :where [?p :person/knows ?k]]
                          :inputs [[:arg :who]]}}}
:layout   [:button {:command [:visit [:prop :object]] :label "Visit"}]
```

- **An argument says the slot it is taken from** (`[name type {:slot slot}]`, any type;
  in the table `[name type {"slot" slot}]`). A key, a toolbar's item and the palette run
  a command with nothing given; one that is about what the document shows now has it:
  every port fills the arguments a command lacks from the state before it asks for
  anything (`co.fwoar.moldable.interact/slot-args`, called by the browser's
  `run-command!` and the native loop's `run`). What the slot holds is given as itself —
  an object as `{"object" ref "type" type}`, a value as `{"value" text}` — so a ref is
  never read as the name of what a gesture gave. **An empty slot leaves the argument to
  be asked for**, as any it lacks is (an object is pointed at, or named). What an
  argument is given outranks the slot. `ui --check` refuses a slot the document has
  not; a view's command may say one too (the slot of whichever document draws the
  view, unchecked, as its effects' slots are). The slot is no *kind* of value: the
  sheet's field is not found by it (`interact/arg-kind`), and the signature a port
  sends for a sheet may carry it (`store/arg-specs`).
- **A `:when` may ask about an argument** — `[:arg name]` among its inputs, one
  argument only, beside any `[:state slot]`. The ticket spoke of `[:prop :object]`; a
  command in the flat table does not know which instance of its view it is run from,
  but it is always *given* the object (the view's button writes `[:visit [:prop
  :object]]`, a translator `[:visit :object]`), so the question is asked about the
  argument, and a document's command can ask it too. In the table the command says
  `"tested" true` and `"about" "who"`.
- **The answer is one for each object.** `ui/enabled-commands` answers such a command
  as `{name {object-key true}}`: for every object a slot of the state holds (each of a
  path's), which is in the `"tested"` every drawing comes with, and for the objects a
  port asks about (`ui/applicable`'s refs — `POST /api/ui-applicable`, the core's
  `applicable(source, objects, state)`), each only where it is of the argument's type.
  The browser asks about the objects on the page **and about what the gadgets on it
  give such a command** (`client/load-applicable!`: a view placed with an object
  written in the layout is answered though no presentation shows the object), and only
  where there is either.
- **`interact/enabled?` is asked of the command as it is written**: `(enabled? env
  name supplied given)`, `supplied` the arguments and `given` what their names stand
  for (`env` may hold `:state`). The object asked about (`interact/about`) is the
  argument supplied, else what its slot holds; the command is enabled where the answer
  for that object says so. **Where the object is not known yet** — nothing supplied, no
  slot, or the slot empty — **the command is not held back**: it asks for the object,
  and is asked about again once it has it (the browser's `run-command!` after its
  arguments are gathered, saying "not available here"; the native loop's `run`, which
  answers `{"disabled" …}` when it is run again with the object). The two-argument form
  (by name) is unchanged for every other command, and for these answers what the
  state's slots say.
- **So**: a view's button is disabled for the object it gives where the `:when` fails
  (`client/enablement!` asks with the gadget's whole command); a view's translator
  applies by the presentation the gesture is on (`interact/applicable` asks with that
  presentation as `"object"`), so its menu entry is there for one object and not the
  next; a toolbar's item for a command about a slot is there where it applies to what
  the slot holds (`interact/disabled` with the state; natively `loop/disabled(table,
  tested, state)`, which `Session` now passes).
- **The server draws it so too** (`ticket:61dd39a1`). A gadget's own object is known
  where the gadget is drawn, so the drawing asks `interact/enabled?` of each gadget's
  command as written, as `enablement!` does: `disabled-commands` gives the drawing,
  beside the names, a predicate on what a gadget's attribute holds, and one whose
  command asks about an object is answered for the object it gives (memoized for
  each command and object) — so such a gadget arrives disabled, not marked a moment
  after load. The state its answers read is part of a node's cache key with the
  names. And every drawing's `"tested"` — `store/page`, `page-records`, the
  designer's, `ui/panes` (so the pane tree the native core makes), the share's
  `wiki.ui.local` — is answered for **the objects its gadgets give**
  (`ui/gadget-objects`: the gadgets' attributes in its HTML, a pane tree's islands
  and its gadgets' `"activate"`, `"value-changed"` and `"file"`), so the browser's
  first `enablement!`, before `ui-applicable` answers, finds the marks the server
  made. The server's gadget attributes now include `data-accept-command`, as the
  browser's do. Tested in `a-command-is-enabled-by-the-object-it-is-given`.
- **Used**: the board's `start`, `done`, `drop` and the queue's `resolve` say their
  slot (the program's `tickets` and `review` documents), so run from the palette they
  are about the ticket or question being read.
- **Tested**: `co.fwoar.moldable-test/a-commands-argument-is-taken-from-a-slot` and
  `a-command-is-enabled-by-the-object-it-is-given`; `loop-test`
  (`an-argument-a-command-lacks-is-what-its-slot-holds`,
  `a-command-about-the-object-it-is-given-is-enabled-for-that-object`); the
  conformance test (the scoped view `person-known` has such a command: the core's pane
  tree, its `"tested"` and its `applicable` equal the server's); the framework's browser
  run (two instances of a view, one button enabled and one not; a toolbar item hidden
  and shown by what the slot holds, and run on it).
- **Not built.** *Natively a gadget is not drawn disabled for the object it gives*:
  `Session.enabled` is by name, so a view's button is enabled there and refused when
  pressed (`run`'s `"disabled"`, said in the notice); the core has the question
  (`enabledCommand(table, tested, command, given, state)`), no Swift asks it. And the
  native transports ask `applicable` without the state, so natively the answers are
  those the drawing came with — the objects the slots hold. While an object is being
  pointed at for such a command, every object of the type answers, and one the `:when`
  fails for is refused after it is chosen. No `:do` reads a slot. The buttons are not
  in `ticket-card` or `review-card`: with the board's own row they would be there
  twice, which is the operator's to decide (`ticket:6c3b73bb`).

### A view drawn in the page accepts a command

A command's values were asked for in a sheet, or by a script that wired its own buttons
and called the command loop itself (`client/run-accepted!`). A view drawn in place — a
note's card open for editing, the panel under a selection, the page editor — can now be
what accepts a command, with no listener of its own (`ticket:2aebfe13`, left from
`ticket:3a65e466`; the author's instruction).

```html
<div class="ann-card editing" data-accepts>
  <textarea data-live="text">the note as written</textarea>
  <button data-command='["note-edit-discard","<id>"]'>discard</button>
  <button data-accept-command='["note-rewrite","<id>"]'>file it</button>
</div>
```

- **`data-accept-command` is a gadget's attribute** (`[name arg …]`, what the command
  already has). Clicked, the one command loop reads each argument the command lacks
  where the view holds it: the element that carries the live source of the argument's
  name (`data-live`, read as a sheet's fields are — `sheet/live-value`), looked for in
  the element around the gadget that says `data-accepts`, else in the listening root.
  `data-accept-args` on the gadget (`{argument live-name}`) says where the two names
  differ. The command is then run with those values as they are and asks in no sheet
  (`co.fwoar.moldable.client/accept-in-place!`, private: nothing calls the loop on a
  view's behalf, and `run-accepted!` is gone). An argument the view does not hold is
  asked for as any is. It is disabled and enabled as any gadget is
  (`data-accept-command` is among `gadget-attributes`).
- **Leaving is a command too.** `note-edit-discard`, `note-panel` (its argument the kind,
  `annotation` or `highlight`), `note-panel-close` and `editor-discard` are unlisted
  commands of the wiki's table whose effects (`leave-in-place`, `open-note-panel`,
  `close-note-panel`, `leave-editor`, in `wiki.ui.shell`) call what the listeners
  called. They need no operation: they write nothing, and the controls that raise them
  are drawn only where the session may write.
- **The three editors.** A card open for editing: the card `data-accepts`, its box
  `data-live="text"`, *file it* accepts `note-rewrite` for the note. The selection's
  toolbar (`:annotation-tools` draws its buttons with `note-panel`) and panel: the
  panel `data-accepts`, its box `data-live="note"`, *file it* / *highlight it* accepts
  `annotate` or `highlight` — the page and the passage given, as a value, when the
  panel opens (`wiki.ui.page/open-panel!`). The page editor: *save* accepts `page-save`
  for the page, its text read from the mount (`data-live="page-text"`; the mount
  answers `value` with what CodeMirror holds) and what it was read with from a hidden
  field (`page-base`), both named by `data-accept-args`; ⌘S clicks *save*.
  `wiki.ui.page` and `wiki.ui.edit` add no click listener for any of them, and
  `wiki.ui.edit` no longer requires the client.
- **What the listeners refused, the effects refuse.** An empty note is not filed: a
  card's stays open (`rewrite-note!` does nothing for a blank text while the card is
  being edited — the command's sheet proposes the note as written, and is refused by
  the server as before), an annotation's panel stays open (`file-passage!`).
- **`highlight` has an argument for its note** (`[[:page :entity] [:passage :any] [:note
  :any]]`), so the panel's optional note is the command's, not something the effect
  read from the panel behind it. Its accepting view (`highlight-values`) has a field
  for one; WikiKit sends it (`Writing.swift`).
- **What changed for a script**: a gadget's command runs a moment after the click (the
  loop is asynchronous), where a listener ran at once. The browser checks that read
  the page in the same breath as the click wait for it.
- **Tested**: `test/ui/e2e.mjs` — the existing checks of the three editors, held to the
  same results; *the in-place editors' buttons are gadgets* (what each element names;
  an empty note filed leaves the card open and sends nothing); *the command highlight
  has an argument for its note*; the editor's save and discard named as gadgets.
  WikiKit's `WritingTests` (a highlight's note is sent).
- **Not done.** *No component draws such a view*: the three are drawn by the wiki's
  scripts (a card is rewritten where it stands, CodeMirror is mounted by `editor.js`),
  so the attributes are set by `wiki.ui.page` and `wiki.ui.edit`, and no native port
  has an in-place accepting pane — natively the commands ask in their sheets. A
  component `[:accept {:command …} …]` that places a view which `:accepts` a command in
  a document's layout, drawn by every port, is the piece missing. *The card's timing
  and placement* are now ClojureScript (`wiki.ui.preview`), run by the page view's
  `:hover` translators (the author's instruction).

### A view accepts a document's own command

A view that `:accepts` a command was found by the command's name alone, which names a
command of the global table. The board's `start`, `done` and `drop` and the queue's
`resolve` are commands of their documents, so they were asked for in the sheet their
signature makes: one bare field. Each now has a view (`ticket:6c3b73bb`, left from
`ticket:70d62a9f`; the author's instruction).

```clojure
{:doc     "what starting a ticket needs to be told: who takes it"
 :accepts {:command :start :ui :tickets}
 :title   "Start this ticket"
 :props   {:ticket {:type :object} :who {:type :value}}
 :args    {:who :who-text}
 :sources {:title    {:query [:find ?t :in $ ?t :where [?t :node/title _]] :inputs [[:prop :ticket]]}
           :who-text {:from :who-field :relation :value}}
 :layout  [:stack [:heading {:level 3 :source :title}] …
           [:field {:as :who-field :label "who takes it" :value [:prop :who]}]]}
```

- **A document's command is named with its document**: `:accepts {:command <name> :ui
  <document>}` (`co.fwoar.moldable.ui/accepted-command`; a keyword alone is still a
  command of the global table). Another document's `start` is another command, so the
  view is found only for the document it names. `ui/accepting` takes the document the
  command is run in and looks first for a view that accepts that document's command,
  then for one that accepts the name alone.
- **Every port already said which document it runs a command in** (for the types only
  that document declares): the browser's `&ui=` on `GET /api/ui-accept`, the native
  transports' `ui`. `store/accept`, `store/accept-panes` and `ui/accept-panes` (`:ui`
  among what is asked) pass it on; the native core's `acceptPanes(command, supplied,
  specs, doc, source, ui)` takes it as a sixth argument, after the document's text, which `Core.acceptPanes` sends, and
  the offline fallback in `InputContext` now gives the core what it gave the server.
- **The four views** (`libs/wiki/resources/wiki/ui/components/`, in the manifest):
  `ticket-start-values`, `ticket-done-values`, `ticket-drop-values` and
  `review-resolve-values`. Each says the title of the ticket or question it was given
  over one labelled field. They are not views of a type, so the inspector does not
  list them.
- **Give back and Reopen are on the program's board** (`tickets.edn`): `give-back`,
  `reopen` (a ticket that was done) and `reopen-dropped`. Each needs be told nothing,
  so each is one `change` of the ticket's status from where it must stand to `open` —
  `[:change :ticket ":ticket/status" "doing" "open"]` — which compares, needs the
  `change` operation, and is written by `wiki.tickets/change!` as the status menu's
  change is. Each says its slot and asks its `:when` about the ticket it is given
  (`[:arg :ticket]`, above), so a button is enabled only for a ticket that stands so.
  *Two commands reopen* because a `:do` cannot read what the object holds: the value a
  `change` moves *from* is written in the command.
- **Tested**: `co.fwoar.moldable-test` (a view that accepts a document's command is
  found for that document, before one by the name alone, and for no other);
  `wiki.backend-test/the-board-and-the-queue-say-when-a-move-applies` (the three
  commands' tables and buttons, their answers for a ticket that is open, being done
  and done; the four views drawn by `store/accept` for their documents and for no
  other).
- **Not done, and why.** *This knowledge base's own board (`ui/tickets.edn`, an
  overlay) is as it was*: whether its buttons change is the operator's to say, so
  here the three new buttons show only where the program's board is not overlaid; the
  accepting views do apply here, since the overlay's document is also `tickets` and
  its commands have the same names and arguments. *The operation is still `change`*
  for every move, and *`done` and `drop` are not refused by who has the ticket* —
  both as before, both the operator's to decide. *Giving back from the page does not
  check who has the ticket* (`wiki ticket stop` does, unless forced): it is the
  `change` a status menu already made. *No toolbar place* for any of them, and the
  buttons are not in `ticket-card` or `review-card` (they would be on the board
  twice). The accepting views were not run in a native app.

### The canvas, the example and molding in place

Three faults of the designer, and what is left of making it a UI of its own
(`ticket:6ecd8188`, the author's instruction).

**The canvas is drawn by its difference.** The designer put each new drawing of the
working copy into `#ud-canvas` whole (`innerHTML`), and in *try it* started the UI again
on it each time. So a choice made while trying lost the focus and where a box was
scrolled to, and a graph's force simulation — stopped by the hook `dom/on-evict!`
registers, which only `dom/draw!` runs — was left running on elements no longer on the
page, one more for every redraw. Now the canvas is drawn with `dom/draw!`: designing,
what an edit did not touch keeps its elements (what the designer adds to the picture —
`draggable`, the mark of the selected node — is put right after each drawing, being in
neither); trying, the draft is drawn again exactly as the client draws any UI again
(`client/apply-ui!`: the same opaque parts, hydration of what is new), the UI started
once. Between designing and trying the canvas is put in whole by `dom/put!`, which
evicts what was there and takes the new drawing as the last one. The framework's own
`set-content!` evicts too.

**The object in hand is not the example.** See *Designing a view from the object in
hand*: an existing view's `:example` is no longer overwritten by the object the designer
was opened on.

**Molding in place.** A view's **✎ design this view** in an inspector (and a document's
own **✎ design**) used to replace the UI one was in with the designer, and closing it
went to the view alone: the panes drilled into and the query that found them were gone.
Now the designer reached *from a UI that is showing* opens **over** it
(`client/set-aside!`): the UI's drawing stays on the page underneath and its runtime —
state, command table, history of records — is kept. The address is still the designer's
own (`/ui/view:<tag>?design=1&object=…`), so a reload gives the designer by itself as
before. **close** is a link to the address of the UI set aside, and showing that address
— by close or by the back button — brings the UI back instead of fetching and drawing
it from nothing (`route/returning`, asked before anything is run for an address): the
designer is taken away, the runtime restored, and the UI drawn again by what differs,
which is the view just molded. Any other address drops what was set aside. A document
designed over itself is shown from nothing when the designer closes, since its own
commands may have changed. The browser test opens a view from `/ui/inspect?query=…&path=…`,
changes and saves it, and checks that the same pane element is there afterwards with the
query, the path and the changed view.

**The designer in the frame** (`ticket:63ce43b4`; the author's instruction, the author's instruction). The designer opened
as a full-window overlay with a bar of its own, though the frame's toolbar had been
made to bring the page toward the layout the designer needs. Now it takes the frame
as it is:

- **Its commands are the toolbar's.** While it is shown its mode (`client/mode!`) is in
  force and the frame's `:toolbar` holds those of its commands that name a group, read
  by `toolbar/rows` like any other's; they leave with the mode. In the bar's order:
  *Undo*, *Redo* (`design-edits`); *Try It* or *Design* (`design-try`:
  `designer-try`, `designer-design`, one applying in each state, so the bar says what
  a click will do); *Hide Outline* or *Show Outline*, *Hide Properties* or *Show
  Properties*, *Show the Designer* (`design-view`: `designer-hide-outline` …,
  `designer-full`, which applies only prompt first); *Save*, *Close* (`design-work`);
  then the frame's own, *Commands* last. Every one but *Close* is conditional
  (`"tested"`) and the designer answers for it (`holds`): an item whose command does
  not apply is not there, as on any frame's bar — Undo appears when there is
  something to undo, Save when there is something to save. Prompt first, only *Show
  the Designer*, *Save* and *Close* apply. The sides' and *show the designer*'s
  hand-drawn buttons (`data-side`, `#ud-full`) and the edits `design-side` and
  `design-full` are gone, and so is `.ud-bar` with its parts.
- **What is not a command was the design view's.** The name of what is designed, the
  status line (`#ud-status`) and the request to a model (`#ud-ask`: the box, the model
  picker, Ask) were a head line (`.ud-head`) at the top of the design view, above the
  proposal and the body — until they went into the toolbar (*A command presented by
  place*, below).
- **The design view is drawn in the main region** — the article place — by
  `dom/draw!`, by difference with what is there (`set-content!` where the designer
  takes the place; the box of molding in place otherwise). The sidebar, the toolbar
  and the frame stay where they are: `.ud` is in the flow (no `position: fixed`, no
  `z-index`, no `overflow: hidden` on the page's root, no animation), as tall as the
  window leaves under the toolbar so its sides and canvas scroll on their own. The
  wiki's stylesheet gives it the whole main column (no padding, no rail) while it is
  there; the framework's application gives it its article. Its sides lie over the
  canvas where *its own box* is narrow (`@container ud`), not the window. What
  listens on the design view is given it once (a `WeakSet`), since a drawing by
  difference keeps the element.
- **Molding in place keeps its returning** (`client/set-aside!`): the UI one was in is
  kept as it is, its runtime too, but no longer under an overlay — the box the
  designer is drawn in (`.ui-in-place`, formerly `.ui-over`) is put first in the main
  region and what follows it, the UI set aside, is not shown (`.ui-in-place ~ *`).
  Closing, or going back, brings the UI back and draws it again by what differs, as
  before.
- The browser checks: the wiki's (`test/ui/e2e.mjs`, *a property edited …*) that the
  design view is in `#main #article`, static, under the toolbar, the sidebar shown, the
  root not held from scrolling, the toolbar holding the designer's commands and
  *Commands* last; that the sides fold by the toolbar's commands, each switch the one
  that applies; prompt first, that only *Show the Designer*, *Save* and *Close* are
  there; molding in place, that the inspector's pane is kept but not shown while the
  designer is there and shown again after. The framework's (`test/browser.mjs`) closes
  through its frame's toolbar.

**A command presented by place; the designer's bar as it was** (`ticket:fe8750e8`;
the author's instruction, the author's instruction, the author's instruction, the author's instruction,
the author's instruction, the author's instruction, the author's instruction). The operator asked why the
nice buttons had gone from the designer: they went when it stopped being a full-window
overlay (`2fbde357`, 2026-12-13; its bundle was built at `d27b2438` the next morning, so
that is the first build that draws it). The overlay's one bar had, in order: the name;
undo and redo *joined*, by their arrows (↶ ↷); *try it*, pressed while trying; the
status; the request to a model (the box, the model picker, Ask); *show the designer*,
only prompt first; *outline* and *properties* joined as switches, pressed (brass) while
shown; *Save* in oxblood; *close*; *Commands*. An item whose command did not apply kept
its place, faded (`.ud button:disabled`, opacity 0.4). The frame's toolbar that replaced
it drew *Undo*, *Redo* and *Save* only where they applied, the switches as two worded
commands each (*Hide Outline*, *Show Outline*), nothing faded, and the name, the status
and the request in a second row, the design view's head line. Now:

- **A command is a presentation type** (the author's instruction, the author's instruction): what stands for it is drawn
  in a presentation view (`co.fwoar.moldable.command-views`, methods of
  `views/presentation-html`) chosen by the place — `:toolbar-item`, `:palette-row`, and
  for a native port's menu `command-views/menu-item` (data: its title, symbol and view).
  A command names its view for a place in its table entry, `:views {:toolbar :segment
  :menu :plain}`, and the browser's icon, `:icon` (a glyph, or an image's address; a
  native port draws `:symbol`). The toolbar's views: `button` (its short label, else its
  label), `icon` (its icon alone, its label the title), `segment` (joined to the
  segments and toggles beside it in its group: `.ui-toolbar-segments`), `toggle` (one
  state of a switch that is two commands — drawn only where it applies, its twin in its
  place, `aria-pressed` as its `:pressed` says). Any other name is a custom view,
  registered by the code that has it (`command-views/view!`: a function of the
  command's row and of what the tool in force holds — the mode's state — and what of
  that it reads, which the row carries as its last column, `data`, so the bar is drawn
  again when it changes) (the author's instruction). A port that cannot draw a custom view
  draws a button. Groups take their place by the least `:group-order` their commands
  say (50 where none does), then by name; the frame's own last.
- **What is hidden, what is faded**: hidden only where the session may not run the
  command at all, or where it is a toggle that does not apply (`interact/hidden`, given
  `command-views/toggles` — the browser's command loop, the server's first drawing and a
  native port's `Session.barCommands` alike); every other is drawn disabled where it
  does not apply, faded as the overlay's were, with what would enable it as its hint
  (the author's instruction). The server's first drawing marks them so as well
  (`ui/disabled-html` over the frame, in `wiki.server`), so the loop finds nothing to
  change on arrival.
- **The designer's bar is the overlay's again, in the frame's toolbar**
  (the author's instruction): `designer-about` (what is designed and how it stands — the
  custom view `design-status`), *↶* *↷* (`segment`), *try it* (`designer-try` and
  `designer-design` as a toggle), the request (`design-ask` presented in the custom view
  `design-ask`: the box, the picker, Ask — a form that issues the command, as the head
  line's did), *show the designer* (a toggle, only prompt first), *outline* |
  *properties* (toggles, joined, pressed while shown), *Save* (oxblood), *close*, then
  *Commands*. Undo, Redo and Save are always there, faded until they apply. **No head
  line is left in the design view** (the author's instruction): the component `:design-head`
  is gone, and the frame document `designer` begins with the proposal. Prompt first,
  the request takes the whole width of the bar.
- **On the Mac** the request is in the designer window's `NSToolbar` too: a command
  whose toolbar view is `design-ask` is a `BarItem` of the role `.ask` (`BarAskView`: a
  text field, a pop-up of the models, Ask), drawn from what the core's designer says of
  it (`shown`'s `"ask"`: the models the store lists — `designer/opening` reads
  `/api/models` — whether the session may ask, whether a request is under way). A
  model's proposal is said above the canvas with *Accept* and *Discard* (`shown`'s
  `"proposal"`). What is designed and its state are the window's title and subtitle,
  as before (`designer-about` is one of the commands the port has another control for).

**The same from a command, for a port** (`ticket:2240f78f`, the author's instruction). What
"✎ design this view" does is now also a command of the framework's table: `design-view`
(view, object; `:ops ["design"]`, so only a session that may design; unlisted), whose
effect `design` opens the designer on the view with the object in hand. In the browser
the effect goes to the address the link has — so it opens in the place of the UI showing, as the
link does, and the link itself is unchanged. An inspector's pane says it for each view
it shows: `"design"`, a `push-button` gadget whose command is `["design-view" "=<tag>"
"=<ref>"]`. On the Mac the designer is the port's own, a window drawn from the same
working copy and commands (`ticket:6c6427bb`, the author's instruction); iOS shows the server's in a sheet, over what
is shown, and draws what is shown again when it closes ([[moldable-native]]).

**And a new view from a command** (`ticket:27b7c3fc`, the author's instruction). What **+ view**
does is the command `new-view` (view, object, type; `:ops ["design"]`, unlisted): its
effect is the same `design`, given the type third, so the designer opens on a view there
is not yet, begun from its prompt, with the object in hand as its example. An inspector's
pane says it once for the object, beside its views: `"new-view"`, a `push-button` gadget
whose command is `["new-view" "=<tag>" "=<ref>" "=<type>"]`, the tag a name no component
has yet (the one the link has). An object with no view has it too. **The designer's
address is made in one place** (`co.fwoar.moldable.routes/design-query`): the inspector's
two links, the browser's effect, and the address a port's core hands its host
(`design-address`) all have it.

**Leaving with unsaved changes is asked in a sheet** (`client/ask!`: the sheet every
command's question is asked in, its buttons the gadgets `sheet-accept` and
`sheet-cancel`), not by the browser's `confirm()`.

*Not done: the designer and the list of UIs as UI documents.* (As this was written:
the list has since become a document, and of the three steps named here the second is
done and the first and third in part — *The designer in the one command loop*.) The designer's chrome
(`designer.cljs`) and `/ui`'s list (`client/show-list`) are still drawn by hand. Making
them documents over the `:moldable/*` entities needs, in order: the working copy as a
data source a document can read (its outline, sources, slots and problems are answers of
`/api/ui-draft`, not graph facts); the designer's edit commands in the one command loop
(they are a table of their own, `wiki.ui/edit-commands`, posted to the server); and
components for the outline, the palette and the property editors that reproduce today's
markup. The list of UIs needs what a document exemplifies in the graph (it is in no
`:moldable/*` attribute) and a command that opens the designer.

### The browser writes by the commands a port runs

The browser had its own writing of four things a native port does through commands
([[moldable-native]]): a note rewritten, a passage annotated or highlighted, a page
saved, a link's card. Each is now one implementation (`ticket:3a65e466`,
the author's instruction); what the reader sees and does is as it was.

- **The browser's own way of asking stays; what it runs is the command.** A note's card
  opened for editing where it is, the panel under a selection and the page editor are how
  the browser asks for a command's values. Their *file it* / *save* run the command with
  those values — `note-rewrite`, `annotate`, `highlight`, `page-save` — with no sheet: the
  view drawn in the page is what asked (now a gadget that accepts in place — *A view drawn
  in the page accepts a command*, above; it was `client/run-accepted!`, called by a
  listener of each editor's own). The same command run without them (a gadget, a port's
  menu) asks in its sheet as before.
- **One effect each, in `wiki.ui.shell`**, whichever way the values came:
  `rewrite-note` → `wiki.ui.page/rewrite-note!` (the card drawn again in place where the
  note is on the page, its editor closed, the index made again; elsewhere what is showing
  is drawn again); `annotate` and `highlight` → `wiki.ui.page/file-passage!` (where the
  passage is what was selected, the selection says which occurrence it is — the note is
  the command's argument, a highlight's optional one included — and the mark, the card
  and the row appear in place; a passage typed
  in a sheet is the first occurrence, and the page is shown again); `save-page` →
  `wiki.ui.edit/save-page!` (the editor closed and the page shown again; `base`, what the
  source was read with, makes the server refuse a save over a change made meanwhile).
- **An application's effect is given every argument its command binds**
  (`client/effect!`'s function was handed three at most, so `share-page`'s note was never
  sent).
- **The page editor is ClojureScript** (`wiki.ui.edit`: `edit!`, `save!`, `discard!`), out
  of `app.js`, which keeps only the import of the CodeMirror module (`ensureEditor`: a
  module is imported by a module or by `import()`). The bar and the mount it draws are the
  markup `app.js` drew.
- **Nothing is said with `alert()`, `prompt()` or `confirm()`.** A refusal is said where
  the writing was done — the editor's own line, the selection's panel — and otherwise in a
  sheet that only shows and is closed (`wiki.ui.page/tell!`, on `client/ask!`): a note the
  server would not rewrite or trash, a save refused with no editor open, what a save
  warned of, an answer that could not be filed, a ticket that could not be filed, the
  share link made by `share-page` (with the link, to copy by hand where the clipboard is
  refused).
- **A link's card is the view `ui/preview.edn`.** `preview.js` no longer reads `index.md`
  with a regular expression, fetches the page's file, or makes the excerpt: it asks
  `window.linkPreview(ref)` (`wiki.ui.shell`), which gives what the view draws for the
  page — from the server (`GET /api/ui/preview`), or in a share from the browser's own
  renderer (`wiki.ui.local/page`; `preview` is one of the documents a share's `ui.json`
  carries, and inside a share a page's text is read from the page's own file, which a
  share serves and its mirror keeps, since it serves no `/api/markdown`). The card's kind
  is therefore always in its first line (the script showed it only once the tab had used
  the graph), and the links in its opening are presentations as on a page. When a card
  shows is now the `:hover` gesture's, and where and how it is dismissed
  `wiki.ui.preview`'s (the author's instruction).
- The browser tests (`test/ui/e2e.mjs`, *one writing, by the commands*) hold each: the
  request sent from the browser's own way of asking and from the command's sheet, what is
  drawn in place, where a refusal is said, and that none of the three dialogs is called;
  `test/edge/browser.mjs` draws a card inside a share, from the laptop and from the mirror.

*Not done.* (**Share creation**, left here, is done: *Sharing is the command share-page*,
below; so are **the in-place editors' own buttons**, which are gadgets: *A view drawn in
the page accepts a command*, above; so is **the card's timing and placement**, the `:hover`
gesture and `wiki.ui.preview`.) The editor itself (`editor.js`, a module) remains a
hand-written script.

### Sharing is the command share-page

The last of the browser's own writings (`ticket:816de8e6`, left from `ticket:3a65e466`;
the author's instruction). `share.js` drew a dialog and posted `/api/share` itself, because the
command `share-page` (a page, a depth, an expiry, a note) could not say two things the
dialog chose: the page alone as a plain document, and pages left out by hand. Now there is
one way to share, in the browser and in a native port ([[viewer]], "Sharing", says what the
reader sees and how it differs from the dialog).

- **The command says the mode and the pages left out**: `share-page` is `page`, `mode`
  (`"page"`, the page alone as a plain document; `"viewer"`, with the pages around it;
  empty, the server chooses), `depth`, `without` (the pages left out, a ref a line),
  `expires`, `note`; its effect `share-page` takes all six and posts them (`POST
  /api/share`, which takes `without` beside the exact list `pages` it took before, and
  works out the pages as `bin/wiki share --without` does). The toolbar's `share-current`
  runs it with the page shown, in the browser as in the native app; `openShare` and the
  dialog are deleted.
- **Its sheet is the view `share-page-values`**, which `:accepts` it: a `:menu` of modes,
  the coverage, a `:menu` of expiries, a `:field` for the note.
- **What is chosen among is a component's data, in the order to offer it.** A query's rows
  are sorted (so the server and the browser draw alike), and "a day, a week, 30 days,
  never" is not in that order. The invisible `:share-options` provides `:modes` (the page
  alone only where the page can be a plain document), `:expiries` and `:usual` (a week),
  as `:model-registry` provides the models in the registry's order.
- **The coverage is a component whose data is the page set.** `:share-coverage` is given
  the page and, as `:mode`, the source that holds the mode chosen. It draws the menu of
  depths and what a link one step away would cover — the graph and the checklist, as the
  dialog drew them — and `:provides` two live relations: `:depth` and `:value`, the pages
  left out as written. The sheet reads both as it reads any field (`data-live`), the
  second from a hidden box the script keeps up to date, as `:grid` keeps its rows. The
  view names them as the command's `depth` and `without`.
  - **Drawn by one portable function**, `wiki.coverage` (`shared`, `states`, `summary`,
    `drawing`): the server draws the first state with the sheet, and the browser
    (`wiki.ui.share`) draws each later one with the same function by its difference from
    the last (`dom/draw!`) — so the sheet reads right before any script runs, and nothing
    is laid out twice in two languages. Coordinates are whole numbers and halves, written
    by hand, so the two write them alike. `coverage/shared` is `wiki.share/closure` over
    the preview: what the drawing shows as in is what the server then shares (a test holds
    them equal).
  - **What a link would cover is a capability**, `:coverage` (`(fn [ref depth])`,
    `wiki.share/preview`), which the server hands a drawing only for a request that may
    `share` — the operation `/api/share-preview` needs. A drawing without it (the browser's
    own renderer, a session that may not share) draws the menu and no pages.
  - **A page left out is a command**, `share-leave-out`, which each node of the graph and
    each box of the checklist names (`data-command`): the one command loop runs it, and
    its effect (`wiki.ui.share/toggle!`) is given the element it came from, so it finds the
    coverage it is in. Nothing listens on a node.
  - **What it follows it is told as a source.** The component draws the live name of the
    mode's source (`data-follows-mode`) and of its own depth; the script listens once, on
    the document, for a change of a menu that holds a live value — as `co.fwoar.moldable.grid`
    listens for its cells — and shows the coverage only while the mode is `viewer`, or asks
    the server what another depth would cover (`POST /api/share-preview`). It looks for no
    other component by its class.
- **The link is said in a sheet that only shows** (`client/ask!`, `:describing?`): what was
  shared, the link in a read-only box — copied already, where the clipboard allows — and
  how it is withdrawn. A refusal is said the same way.
- **Natively** the sheet is the same view as panes ([[moldable-native]]): the menus are
  gadgets as any menu's, and the coverage's pane carries two — the menu of depths (an
  `option-pane`) and one of class `share-coverage` with the preview, each under its live
  name — which `WikiKit` draws as the menu and a list of toggles.
- **No view `:edits` the page set.** The ticket proposed one. A view that edits a kind of
  value is given the value and nothing else (`:value`), and a set of pages left out means
  nothing without the page shared and the depth; and a composite's instance cannot yet be
  handed a source of the document that places it (`local-sources` renames only the props
  of code components), which the mode needs. So the component is placed by the accepting
  view directly, and the command's `without` says no kind.
  (*Since, `ticket:406c9bba`*: a composite's instance is handed a source of the view that
  places it — "Composite components", above — so a view that `:edits` the page set and is
  given the mode's source can now be written. It has not been: the first objection
  stands, and whether the sheet should change is the operator's to say.)
- *Not done.* The dialog stayed open after making a link and could make another; the
  sheet closes. The native coverage has no graph (it does mark the pages a page left
  out takes with it, by the portable `wiki.coverage` through the wiki's native core —
  `ticket:2fb8e3b6`, [[moldable-native]]). `share.js` still held `initShare` and `shareHome` (the session's
  operations and a share's home, read at boot by `app.js`), which are not sharing a page:
  both are `wiki.ui.shell`'s now (`read-session!`, which `app.js`'s boot calls as
  `readSession` once a capability in the address has been traded for a cookie, and
  `share-home!`, which the route's `show-home` effect asks), there is no `share` global,
  and the file is deleted (`ticket:56b20370`).
- Tests: `wiki.backend-test/sharing-asks-what-a-link-would-cover` (the drawing against
  `wiki.share/closure`, the states and the line, the sheet with and without the
  capability, the command's signature); `test/ui/e2e.mjs`, *Sharing* (the sheet from the
  toolbar and from the command, the coverage hidden for a plain page and shown for the
  viewer, a page left out from the graph and from the list, another depth, what is sent,
  the link said, a refusal — `POST /api/share` answered by the test, so no share is made);
  `WritingTests.testASharesCoverageIsPruned` and `testAPageIsEditedSharedAndUploadedTo`.

### CLIM output recording and incremental redisplay

Instead of compiling UI templates to Shadow DOM custom elements, redraws stay in Light DOM
and follow CLIM's `updating-output` output-record protocol (clim-output-records,
the author's instruction). Each node emitted by UI expansion carries a hierarchical unique id
(`:ui/uid`, assigned over component kind, path segment, or slot key), dependency inputs
(`db-identity`, snapshot token, relevant state slice, and `:needs` capability keys), and a
content-addressed cache key (`ui/render`, `ui/panes`, `ui/render-records`). During redisplay,
`make-output-cache` / `begin-redisplay` / `end-redisplay!` look up `(uid, cache-key)` in a
per-session cache: a matching record reuses the server or JS worker subtree (`carry-descendants!`
promotes its nested records to the new frame) without re-running queries, while changed
subtrees re-expand under a capability/authority gate (`:authority` token + read grant).

Across the HTTP boundary, `POST /api/ui-records` accepts `{:name :state :known}` and pairs
the persistent cache with a browser DOM replayer (`co.fwoar.moldable.replay`). Unchanged
records whose 64-bit cache tokens appear in `:known` serialize as compact `{"reuse": true}`
stubs instead of HTML (`strip-known`); `replay/replay-into!` resolves those tokens against
live DOM nodes via `dom/draw-fragment!`, delegating subtree diffing to `dom/draw!`.
**The cache keeps every record whole**: it is shared by all the clients of a document, and a
stub says what one client held. So the stubs are made after the cache, for the client asking
(a parent drawn anew for a client that held its children was once kept with their stubs in
it, and sent to a client that held nothing — `ticket:950f4105`); only where nothing is kept
(no cache) is a known subtree left undrawn.
`dom/draw!` reconciles children by CLIM unique-id (`data-uid`), presentation row/list key,
and structural position without inserting illegal wrappers inside `<tbody>` or lists, preserves
element identity and text focus (`move-keeping-focus!`), and invokes WeakMap-registered
`on-evict!` teardowns (stopping active D3 force simulations when removed) and ephemeral element
guards (`mark-ephemeral!`).

We also evaluated wrapping layout-only chrome—`shell.edn`'s `:place` regions with
`slotchange` rail visibility (replaces `#toc`/`#margin-notes` checks), `:tabs` with
`slotAssignment: "manual"`, and designer `:keep ".ud-editor"` panes—in minimal Shadow-chrome
`<slot>` boundaries rather than moving page content inside Shadow DOM:

- **Light DOM keeps global layout and annotations intact**: `#main:has(> #article > .ui-root)`
  CSS rules, `#toc` smooth anchor scrolling, delegated click/menu command handlers, and
  cross-node `Selection` ranges used by wiki annotations all assume slotted or light DOM. In
  Safari 17.5+, cross-shadow `Selection` APIs still fragment across Shadow boundaries, and
  Safari explicitly does not implement customized built-in elements (`is="..."`).
- **Verdict**: keeping Light DOM with CLIM keyed output records and WeakMap `on-evict!` hooks
  solves incremental reuse, scroll/focus stability, and island teardown uniformly across Chrome
  and Safari 17.5+ without `:host` selector duplication. Any optional Shadow-chrome container
  for `:place` or manual-slot `:tabs` remains unnecessary while `#main:has(...)` CSS and
  delegated commands manage visibility cleanly, and can be adopted per-chrome widget later if
  needed without touching output-record caching.

### The toolbar: the commands in force

The page's actions were a component of the wiki's own, `:doc-actions`: four buttons
written out by hand — *❯ commands*, *⟳ refine*, *⤴ share*, *✎ edit* — in a box the
stylesheet placed absolutely over the top right of the main column. So it lay over
whatever filled that column — a UI shown at `/ui/<name>`, the designer's own bar — and
a UI document had no way to put a command of its own beside them. The operator asked
for a persistent toolbar that changes with the mode and is filled from the commands
(the author's instruction), and decided three things (the author's instruction): the page's actions
sit in the bar; the bar goes where the designer's does (along the top edge of what it
governs, in the flow); a UI document's commands may go in it, a view's own may not.
`ticket:35f4673b`.

- **What a bar holds is found in the command table, never written in a document.** A
  command says it takes a place in a toolbar as it already did for a native port:
  `:toolbar` (the group it is in), `:label`, `:short-label` (what a bar short of room
  says), `:symbol` (an icon's name), `:order`. `co.fwoar.moldable.toolbar/rows` reads a
  table and answers the rows — `[command group label title symbol gated key other-key]`
  (the last two since `ticket:2fd723d8`, below) — of every
  command that names a group and is not a view's own (`interact/of-view?`, the test
  the palette leaves a view's command out by; `ui --check` already refuses `:toolbar`
  on a view's command). They are ordered by group — by name, the frame's own group
  (`"primary"`, the palette's) last — then by `:order` (50 where none is said), then by
  label: so *commands* (`:order 90` in `"primary"`) is the last, the rightmost. (On a
  page that makes the order edit, share, refine, commands, where the hand-written bar
  had commands, refine, share, edit: the operator lets it shift, the author's instruction.)
  The title is what the command does (`:doc`) with its chord written both ways (`⌘E, or
  Ctrl+E`: what the server draws does not know the reader's keyboard); `gated` says
  the command has `:ops` or a `:when`.
- **One declaration, every port.** The browser's bar and a native toolbar read the same
  keys. No second key says "in the browser's bar": where a frame has another control
  for a group, *that frame's* bar leaves the group out (`:without`). The wiki's leaves
  out `"ask"` (the search box asks) and `"annotate"` (the selection toolbar files a
  note or a highlight); the native app, which has neither control, shows both. For that
  `ask` moved from the group `"primary"` to one of its own, `"ask"`.
- **Two components.** `[:commands {:as :commands}]` is invisible (a behaviour): it
  provides the relation `:toolbar` — those rows — **live**. `[:toolbar {:source
  :in-force}]`, given `{:from :commands :relation :toolbar}` as its source, draws them:
  a `<div class="ui-toolbar" role="toolbar">` of buttons, each a gadget
  (`data-command`) keyed by its command's name (`data-key`), saying its group and
  symbol for a stylesheet (`data-group`, `data-symbol`). `:without` names groups left
  out, `:label` what the bar is called for a reader who cannot see it. The component
  reads the table through a capability, `:commands` — the commands of the table the
  drawn document runs on — and gets nothing else.
- **A control says when it applies, as every control does.** Each item carries
  `data-when-command`: the command loop shows it only where its command is enabled
  ("When a command is enabled", above). One whose command is gated comes `hidden` from
  the server and is shown once the session's operations and the state's answers say it
  applies; one with no condition (the palette's) comes shown. So the bar reads right
  before any script runs: nothing in it that the reader may not use.
- **It follows the table in force.** The frame is drawn once, by the server, from its
  own table; which document is shown changes in the browser. The table in force is the
  shown document's over the frame's (`client/table-in-force`), and when it changes — a
  document shown, or left — `client/commands!` computes the rows again and publishes
  them as the live source the `:commands` mark names; whatever follows it is drawn
  again from them. That is the framework's live data with one addition: a follower
  that says `data-rows="<kind>"` beside `data-follows` is *drawn* from the rows —
  `co.fwoar.moldable.live/drawer!` registers how, here the function the server drew
  the bar with (`toolbar/items-html`) — by its difference from the last drawing
  (`dom/draw!`), where any other follower only has its rows marked `active`. No script
  looks for the bar; nothing was added to `app.js`. This is the one live relation whose
  rows are not empty where the UI is drawn: there they are the drawn document's own.
- **A UI document's command in the bar, with no markup.** `ui/recipes.edn` (an example
  document) has `:start-over` — `:toolbar "recipes"`, `:label "Start Over"` — which
  empties its three slots. At `/ui/recipes` the bar reads *start over · ❯ commands*; on
  any other document or page it is gone. **A mode is the table in force plus what
  `:when` says**: on a wiki page the bar is *✎ edit · ⤴ share · ⟳ refine · ❯ commands*;
  on the index, the graph explorer or a UI document, *❯ commands* and what that
  document adds; with the editor open the page is no longer what is showing
  (`leaveDocument`), so the page's three are gone; a reader of a share, who holds none
  of `edit`, `share`, `ask`, has *❯ commands* alone.
- **Where it is.** In the wiki's shell the `:toolbar` is the first thing in the frame,
  before the sidebar, **drawn as the designer's bar is** (the author's instruction,
  the author's instruction: the first drawings — dark buttons in the code face set in the main
  column's top padding, then a bar across the main column only — were wrong): one bar
  across the top of the whole window, above the wordmark and the main column alike,
  the card's paper behind it and a rule beneath, its items plain bordered buttons in
  the text's face, at the right, *Commands* last. It stays at the top as the page
  scrolls (`position: sticky`); the sidebar and the rail, which keep to the window,
  begin under it (`--toolbar-height`), and a heading gone to stops under it
  (`scroll-padding-top`). That look is the framework's (`.ui-toolbar`,
  `.ui-toolbar-item` in its `ui.css`, the measures of `.ud-bar` and the designer's
  buttons), so any frame's bar has it; the wiki's stylesheet only makes it a row of the
  page's grid. It is **in the flow** and lies over nothing (the
  stylesheet's `.doc-actions {position: absolute}` is gone, with
  the stopgap that hid it under the designer). The designer took the window
  (`position: fixed`) and covered the frame's bar; it is now drawn in the main region
  under it, and the bar holds its commands (*The designer in the frame*). The framework's application has the bar at the end of its line of links
  (`#shell` is a grid of two columns), where its *Commands…* button was placed
  absolutely. The bar wraps where its box is narrow (`flex-wrap`, no query), and its
  items are finger-sized under `pointer: coarse`.
- **What a reader sees changed.** The order: *❯ commands* was first and is last, and the
  page's three are in their `:order` — *edit, share, refine*, where they were *refine,
  share, edit*. The words are the commands' `:short-label`s (*Edit*, *Share*, *Refine*,
  *Commands*) as they are written — no sign before them and no small letters, as the
  designer's buttons have none (`data-symbol` is still on each item for a stylesheet
  that wants an icon). A tooltip is now
  the command's `:doc` — *Edit this page (⌘E, or Ctrl+E)*, where edit had none; *Share
  this page* and *Refine this page*, where each had a sentence. The buttons' ids
  (`#edit-btn` …) are gone: an item is found by its command (`[data-key="edit-current"]`).
  And **refine is no longer left out where no model is registered** (the old component
  was handed the model registry): the command applies to any wiki page for a session
  that may `ask`, and its sheet then has no model to offer.
- **Natively nothing is drawn for it.** A `:toolbar`'s pane is empty and the library
  registers nothing to draw (`Frame.swift`); the platform's toolbar is made of the same
  commands — of the very rows a `:toolbar` follows (`Session.toolbarRows`: the frame's
  `:commands` component's live `:toolbar`, asked of the core; `ticket:3f855b1a`,
  [[moldable-native]]), so the groups and their order (the frame's own last) are not
  worked out again in Swift — and the wiki's app puts every group but `"page"` and
  `"annotate"` (which are in its Annotate menu) in the top bar — so a document's command
  that names a group is a toolbar item while that document is shown, the session's
  table being the shown document's over the frame's (`loop/inherit`). The core answers
  the same rows as the browser's bar (`co.fwoar.moldable-native.loop/toolbar`).
- **Not built** (as this was written; since `ticket:d58a77ee` the designer's bar is
  commands of its mode shown by the toolbar's followers, and groups are set apart — see
  *The designer in the one command loop*). An item is not drawn with its key. The server
  still draws a gated item hidden rather than shown where it already knows the session's
  operations (the frame is drawn once for everyone). (Both since built: the next section.)

### An item's key, and a frame drawn for the session

Two things the toolbar's sections above list as not built (`ticket:2fd723d8`,
`ticket:1951dea3`; the author's instruction).

- **An item is drawn with its command's key.** The server does not know the reader's
  keyboard, and what the browser draws must be what the server drew; so the key is not
  text in the item. `toolbar/rows` ends each row with the command's binding as Apple's
  machines write it and as the others do (`key`, `other-key`: `interact/key-label`, each
  `""` where the command has none — after `gated`, so a port reading a row by position
  reads what it did), and `items-html` puts both on the item, before its `title`:
  `data-chord-apple="⌘E" data-chord="Ctrl+E"`. The stylesheet draws one of them after
  the label, small and in the soft ink (`.ui-toolbar-item::after`, `content: attr(…)`,
  with an empty alternative text so the key is not read out twice: the tooltip already
  says it), chosen by a mark on the document's root — `data-keys="apple"` or `"other"`
  — that the framework's client sets when it installs the listener that hears keys.
  Until then no key is drawn: none would be heard. Under `pointer: coarse` none is
  drawn either. On a wiki page the bar reads *Edit ⌘E · Share · Refine | Commands ⇧⌘P*
  on a Mac. The designer's bar is drawn by the same function and shows its commands'
  keys the same way. A native port draws no bar and reads a command's key from the
  table, as before (`TableCommand.toolbarShortcut`).
- **The frame is drawn for the session's operations.** `wiki.server` drew the shell
  once, with `*operations*` bound to nil, and kept that one drawing for every session
  (only the table's `"ops"` was written for each). It now keeps the shell's parts **for
  each set of operations asked for** (`shell-parts-of`: over one snapshot and model
  registry, a map from the sorted operations to the parts) and draws them with
  `*operations*` bound to the session's, so a gadget of the frame whose command needs
  an operation the session lacks arrives disabled, by `disabled-html` as in any
  drawing.
- **What is there for a command's sake alone arrives shown or hidden.** A drawing made
  for a session that is known (`*operations*` said) passes what each node drew through
  `co.fwoar.moldable.ui/shown-html`: an element that says `data-when-command` is given
  `hidden`, or has it taken away, as its command stands among the document's disabled
  commands — the rule `enablement!` applies in the browser. So a gated item of a
  document's bar that the session may use is there in the first paint, and the search
  box's Ask hint is too for a session that may ask. Where nobody says what the session
  may do (a drawing at the command line, the core offline) such an element stays as its
  component drew it — a gated item hidden — and whether the session is known is part
  of a node's cache key.
- **The frame's bar is settled for the page shown.** Most of the frame's items ask
  about the page (*edit*, *share*, *refine*: a `:when` over the `page` slot), which the
  shell's own document does not hold; the table in force in the browser is the shown
  document's over the frame's. So where the server draws a page into the frame
  (`page-view`) it passes the frame's drawing through `shown-html` once more
  (`frame-for-page`), asking the page's table, with the session's operations, and the
  page's answers (`interact/disabled`): a command the page's table holds is shown or
  hidden by that, any other stays as the frame drew it. A session that may edit is sent
  a wiki page with *Edit* already in the bar; a reader is sent it hidden, as before.
- **Not built.** The edge mirror and a share are unchanged (a share reads, and nothing
  else). An item of a *mode's* commands (the designer's) is drawn in the browser only.
  A gadget whose command's `:when` asks about the object it is given is still marked
  only by the browser (see the report of these tickets: it needs the answers for each
  object while a node is drawn, in its cache key, and in the pane tree).
- **Tested**: `co.fwoar.moldable-test` (the rows' keys, the item's two attributes,
  `shown-html`, a bar drawn for a session with and without the operation);
  `wiki.backend-test` (the frame for no session, a reader and an editor; a wiki page
  and a source folder); `co.fwoar.moldable-native.loop-test` (the rows a port is given).

### The list of UIs is a document

`/ui` — the address of no UI in particular — was the last screen the framework's script
drew by hand: `client/show-list` asked `GET /api/ui` for the listing and wrote a heading,
a list, two forms and a table as markup. It is now a document, **`uis`**, one of the
screens the framework comes with (`libs/moldable/resources/co/fwoar/moldable/app/ui/uis.edn`,
in `co.fwoar.moldable.builtin`), read from the UI as the graph has it and shown as any
document is (`ticket:2a221e57`, left from `ticket:6ecd8188`; the author's instruction); what a
reader sees differently from the old list the operator took as built (the author's instruction). It is
the framework's and not the wiki's because the list was: any application has UIs to
list, the framework's own application showed the same one, and it is written with
nothing but `:moldable/*` and the type `moldable`.

- **What the graph had to say first.** `co.fwoar.moldable.meta` asserts three more
  attributes (in `graph/schema.json` here, layer `pipeline`; the framework's application
  adds them itself): **`:moldable/exemplifies`** — a document to each component and view
  its `:ui/exemplifies` names, a reference as `:moldable/uses` is; **`:moldable/address`**
  — where a document is shown, which is what the frame's route table says of `show-ui`
  with its name (`co.fwoar.moldable.routes/path-for`: `/ui/browse`), so no view writes an
  address out of a name; and **`:moldable/required`** — the props a component or a view
  must be given.
- **Small views, then the list.** Three views of a part of the UI (`:presents :moldable`,
  each with its `:when`), useful alone as tabs of the inspector: **`document-brief`** (a
  link to where the document is shown, called by its title; its file; what it is for),
  **`component-props`** (the props in a line, those required marked `*`) and
  **`component-examples`** (a link to each document that is an example of it). The
  document is made of them: a `:list` of the documents by `document-brief`; the internal
  ones (`:ui/internal`) the same way inside a `:details` headed *Templates & views (n)*;
  two `:button`s; and two `:table`s — the code components, and the views — whose last two
  columns are each row's own object shown by `component-props` and `component-examples`
  (`:views`).
- **Two components took a source.** `:link` had only an address written in the layout:
  with `:source` it draws a link for each row — the address, then what it says (several
  are set apart by commas; none where there is no row). `:details` takes a `:source`
  whose first value follows its summary in brackets: how many are folded away. A pane
  carries a link as before (`"address"`, `"label"`); more than one are in `"links"`.
- **The ways to a new UI are commands.** `design-ui` (a name) opens the designer on the
  UI of that name — one there is, or a new one; a name no file could have is refused in
  the status line — and `ask-for-ui` (a request) names a new UI from the request's words
  and opens the designer prompt first, as the Ask field did. Each says the operations it
  needs (`:ops ["design"]`, and `"ask"` for the second), so a session that may not design
  is not offered them; each asks for what it lacks in a sheet, as any command does, and
  both are in the palette, so the designer is opened by name from anywhere. The effects
  are the browser's (`co.fwoar.moldable.client`); the Mac's designer window opens on the
  same commands (`design-shown`, [[moldable-native]]).
- **Shown as any document.** `show-ui` with no name shows the document `uis`
  (`client/list-document`), as `inspect` shows the document `inspect`: the route table is
  as it was (`["/ui" "show-ui" {:name ""}]`), the address stays `/ui`, and the top link's
  key is still `ui:`. So the list has what every shown document has — **✎ design** beside
  its heading and its source under a disclosure — and can be molded or replaced by a
  `ui/uis.edn` of a knowledge base's own. A part of the UI has no page, so in this
  document a click on a component or a view opens it in the inspector (the document's
  translator, from `moldable`), where its card is.
- **The graph is what is listed.** The hand-drawn list read the files each time; the
  document reads the graph, which is built from them. The framework's own application
  builds its graph again when a file under `ui/` changes; the wiki's server now asks for
  a rebuild when a UI is saved (`POST /api/ui-save`), with nothing waiting on it — a UI
  just saved is in the list a few seconds later, where it was there at once. A file
  written by hand is listed after `bin/wiki build-index`, as a page is.
- **What a reader sees differently** (the ticket left the markup to the operator, and
  existing components could not reproduce it): the document lists itself; the heading
  has **✎ design** and the page ends with its source; the documents are links drawn as
  `:link`s (`ui-link`) with the file beside them in the label's face, each list in a
  view's figure with its query under a disclosure; the introduction no longer links to
  the wiki page [[moldable-ui]] (a page of the wiki's, which the library cannot name);
  the two forms are two buttons, *Ask for a UI…* and *Design a new UI…*, each asking in
  a sheet; and the one table of components is two — **Components** (kind, what it is,
  props, examples) and **Views** (tag, the type presented, what it is, props, examples)
  — whose first column is the object, a link that opens the inspector, where it was the
  tag in a code span. A component's own props are listed, without the two every
  component takes (`id`, `class`). Each table is sorted by a click on a heading, the
  order kept in the address (`/ui?components==1 asc`).
- **In the native app** (`ticket:fccecb5d`, the author's instruction; it was left out at
  first): `/ui` is this document there too. The app's own pane (`ui-gallery`) is gone;
  the core gives a `show-ui` that names no UI the document that lists them
  (`co.fwoar.moldable-native.loop/list-document`, `document`), the SwiftUI port draws
  each of a `:link`'s several links, and **Design a new UI…** opens the server's
  designer over what is shown, as molding a view does. **Ask for a UI…** only says it
  is the browser's designer's: what names the new UI from the request is browser code,
  and is not written again in Swift ([[moldable-native]]).
- **Tested**: `co.fwoar.moldable-app-test` (the three attributes in the graph; the
  document drawn over an application's graph — the briefs, the fold and its count, the
  buttons and their commands' operations, a table row with its props and examples, the
  translator, the pane tree); `co.fwoar.moldable-test` (a link read from a source, one
  for each row, none for no row; a fold's count); `test/ui/e2e.mjs` (the list at `/ui`
  as a document, drawn alike by the server and the browser's renderer; a brief's link
  followed and back; a component clicked for the inspector; *Design a new UI…* asking
  for a name in a sheet and refusing one that is none; *Ask for a UI…* opening the
  designer prompt first).

### The board and the queue act: commands of two documents

The tickets board and the review queue showed and did not act, but for a note and an
answer (`ticket:70d62a9f`, left from `ticket:b211a3e3`; the author's instruction). A ticket
is now started, closed as done or dropped, and a question resolved, from their
documents ([[tickets]], [[review-queue]]).

- **Decided from the rule that a view writes only by `change`.** `change` is one
  attribute of one object, compare-and-set. A ticket's status is such an attribute and
  is already changed that way. But *start* names who takes the ticket and must be
  refused by who has it; *done*, *drop* and *resolve* say what was done or why, which
  is a second attribute that belongs with the first. None is one attribute changed, so
  none is a `change`: each is a **command of the document** (`:ui/commands` of
  `tickets` and `review`) whose effect ends in a route of the server's, as `file-ticket`
  and `reply` do. No attribute was made writable for it.
- **The four pieces every such command has.** `:ops ["change"]`; a `:when` over the
  slot that holds the object being read (so the command is enabled by where that
  object stands, and by nothing else); a value argument (`[:who :any]`) the command
  lacks when its button runs it, asked for in the sheet its signature makes; and a
  button in the document's layout that gives it the object (`[:start [:state
  :ticket]]`). The effects — `start-ticket`, `finish-ticket`, `drop-ticket`,
  `resolve-review` — are the wiki's (`wiki.ui`'s table, `wiki.ui.shell`, WikiKit).
- **The routes ask `change` narrowed to the object**, as `/api/change` does, the object
  being the one the body names (`wiki.server/authorize-change!`); they do what the
  command line does and refuse as it does, so a ticket's lock holds from a page.
- **A value argument is no undeclared type.** `ui --check` reported `:any` — the type
  of a command's value argument — as a presentation type nobody declares, in any
  document whose own command took one (none had: only the global table's did, which
  that check does not read). `co.fwoar.moldable.store/undeclared-types` knows it now.
- **Also** (the same ticket): `ingest-card`'s *Pages that cite it* lists a page that
  cites an upload's file only through a folder it is in (`[[raw:<folder>]]`).
- **Tested**: `wiki.backend-test/a-page-moves-a-ticket-and-resolves-a-question` (the
  four routes over a scratch knowledge base: what each writes, what each refuses, the
  token narrowed), `the-board-and-the-queue-say-when-a-move-applies` (the `:when`s over
  a scratch graph, the tables, the buttons drawn), `the-ingest-queue-is-in-the-graph`
  (the folder's page); `test/ui/e2e.mjs` (the buttons disabled and enabled by the
  ticket or question being read, the sheet, the one request each sends, a refusal said
  in a sheet — the routes answered by the test, so nothing of this knowledge base's is
  moved); WikiKit's `WritingTests` (the four effects file by their routes; what is
  lacking is asked for).
- **Not done then, and since.** A command could not say that an object it lacks is the
  one a slot holds, nor ask its `:when` about the object it is given: both are there
  now (*An argument taken from a slot, and a command enabled by what it is given*,
  above), and the four say their slot. Giving a ticket back and opening one again are
  buttons of the program's board, and each move's sheet is a view (*A view accepts a
  document's own command*, above). Still not done: a toolbar place for any of them,
  and the buttons in `ticket-card` or `review-card`.

### A fact and a log entry have views

A fact and an entry of the log are objects with views found by their type
(`ticket:cf14e603`, left from `ticket:b211a3e3`; the author's instruction).

- **A log entry is a node.** It was an entity with a key of its own (`:log/key`) and no
  ref, so nothing could point at it: a table drew its name and a click did nothing. The
  pipeline now gives each entry a `:node/ref` — `log:<YYYY-MM>#<id>`, the month of its date
  and the id its heading has on that month's page — so the ref *is* the entry's address
  in the viewer (`/log:2026-12#2026-12-11-ingest-…`), and what may read the month may
  read the entry ([[graph-store]]). Its type is `log`, its title the date and the
  title, and what it says under its heading is in the graph as written (`:log/text`).
- **`fact-brief`, then `fact-card`** (type `fact`). The brief: when the fact was
  recorded, how many pages cite it, and what was said, drawn as Markdown as the facts'
  page draws it (`:markdown` over a source). The card opens with the brief and adds what
  was made of the fact — the pages that cite it, the tickets it asked for and the ones it
  is a note on, the review questions it answered, and the graph transactions that name it
  in `:tx/cites` (by its ref or by its id alone: a transaction cites as text).
- **`log-brief`, then `log-card`** (type `log`). The brief: the day, the operation, what
  was done (the entry itself, by its title), the pages the entry mentions. The card adds what the entry says, drawn as the
  log's page draws it, and the other entries of the same day.
- **Examples.** The log's views name an invented entry — *An example entry: three
  invented pages*, which mentions [[example-author]], [[example-work]] and
  [[example-concept]] — kept in this knowledge base's log as the example pages are kept
  in the wiki, and `wiki init` gives it to a new knowledge base ([[command-reference]]).
  **The fact's views name an invented fact** (`ticket:a7ccd43a`, the author's instruction; the
  operator allowed one among the facts, the author's instruction): `facts#5ecd938e`, which says
  of itself that nobody said it — that [[example-author]] wrote [[example-work]] in 1950 —
  and which [[example-author]] cites, so that the card's list of citing pages has a row.
  It comes with the template because the two views name it (a fact a shipped view's
  example names comes, and a page's citation of it stays).
- **What a reader sees that was not there.** In the inspector, a fact and a log entry
  have these views as tabs, the card first, before the general ones. Wherever a query
  lists log entries — *The log in the latest month* at `/ui/activity`, the graph
  explorer, a query at `/ui/query` — an entry is now a link to its place on the log's
  page, with the namespace's mark, where it was a name with no link; and the type `log`,
  which no object had, has the entries as its members wherever types are listed. The
  link's card shows what the entry says — the text under its heading
  (`wiki.ui/section-under`), not its month's opening. The three example pages the
  example entry mentions show it in their panel's history, as any page shows the
  entries that mention it.
- **Not done, and why.** The operator kept them in the files (the author's instruction;
  `ticket:feeca76e` dropped). `/facts` and `/log` are still drawn from the month's file by
  `:facts` and `:markdown`, and `/ui/facts` is still the wiki's document of that name
  rather than the framework's. Drawing the pages from the graph is possible — every line
  of the facts is a fact of the graph and every heading of the log an entry, in the
  same words — but it is not the same page for every reader: the file is read under the
  reader's capability as a page of the namespace `facts` or `log`, while a fact of the
  graph is read as `facts#<id>`, which a capability narrowed to a namespace places
  under `wiki`; the facts would also need their order in the file (the graph holds each
  fact's time, and lines merged from two branches are not in time's order). And a row
  that is the fact's presentation — a right click raising its menu, a click its card —
  is a change to what `/facts` does. Both are the operator's to say first.
- **Tested**: `wiki.backend-test/facts-and-log-entries-are-objects-with-views` (an
  entry's ref against the ids the month's page gives its headings, here and for every
  month of this knowledge base's log; the node, its type and text; both cards drawn in
  the inspector over a small knowledge base; the link's card of an entry); `a-directory-is-made-a-knowledge-base` (the
  example entry in the template and in a new knowledge base, no journal written into one
  that exists); `test/ui/e2e.mjs` (the tabs of a fact and of a log entry in the browser,
  an entry's link, and its address showing the month with the heading in view).

### Nearest neighbours: a capability, a tab, a list

What is like what — the report of `bin/wiki connections`, and its `--discover` list of
sources no page covers ([[semantic-embeddings]]) — was only a command's output. It is now
something a component may need, a view the inspector finds, and a document
(`ticket:e48e9848`, left from `ticket:b211a3e3`; the author's instruction).

- **Nothing is embedded and no model is asked.** `wiki.neighbours` reads the vectors as
  committed (`embeddings/doc.npy`, the documents of `embeddings/manifest.json`), once per
  version of the two files, and keeps what it worked out for that version. The measure is
  the command's — similarity anchored on the target's own neighbourhood
  (`wiki.connections/target-row`: the mean of its 200 nearest projected out) — worked out
  from two products of the matrix with a vector in place of a centered copy of the matrix:
  with $m$ the unit mean, the similarity of the target $t$ to a document $c$ is
  $(t\cdot c-(t\cdot m)(c\cdot m))\,/\,\bigl(\sqrt{|t|^2-(t\cdot m)^2}\,\sqrt{|c|^2-(c\cdot m)^2}\bigr)$.
  A test holds the two together (they differ by less than $10^{-6}$ here). A document
  takes some milliseconds the first time it is asked about and a lookup after; the list of
  uncovered sources is a pass over every source (about half a second here, the sources
  side by side), made once per version of the vectors.
- **Two capabilities, given by whoever draws.** `:neighbours` is `(fn [ref])` → the
  documents most like one — `[{"ref" "title" "similarity" "linked"} …]`, at most ten, none
  below 0.35 (the command's `--min`), the most like first and equals by their ref; `[]`
  where none is like enough; `nil` where there is nothing to say. `:uncovered` is `(fn [])`
  → the forty extracted and raw documents least like any wiki page, each with the page
  closest to it. A similarity is text (three decimals, written by the server), so the two
  sides cannot print one number two ways; `"linked"` is whether the graph the reader may
  see joins the two already (a link, a citation or a note's anchor, either way). Both come
  from `render`'s `:neighbours` and `:uncovered` (`wiki.ui-store/*neighbours*`,
  `*uncovered*`, bound by the server for each request and by `bin/wiki ui`), as `:search`
  and `:listing` do.
- **Under the reader's authority.** The server makes both from the request's token
  (`may-read?`): a document the reader may not read is never named — not as a neighbour,
  not as a source's closest page, and not as the document asked about, where the answer is
  the one given for a document with no vectors (`GET /api/neighbours` says 404 for both).
  The neighbourhood a similarity is anchored on is taken over every vector; only what is
  named is cut down. Reading them is a `read`, not an `embed`: nothing is embedded — which
  the operator allows, a share's among its own pages included, "as long as the list is
  scoped by the capability" (the author's instruction).
- **The browser's renderer asks an address** (`wiki.ui.local`): `GET
  /api/neighbours?ref=` and `GET /api/neighbours?uncovered=1`, and draws again when the
  answer arrives, as it does for a page's text. **In a share it reads a file**,
  `neighbours.json` — every covered page's neighbours among the covered pages and no
  others, built by the code that answers the address, with the share's pages as all that
  may be read — because a share's mirror keeps files and works nothing out
  ([[share-edge-mirror]]); the file is one more sitemap entry, and a share answers no
  `/api/neighbours`. The view a share draws from it is `similar` (below).
- **A capability whose answers arrive says so.** A component's drawing is kept between
  drawings (the output cache), and one that depends on something fetched must not be kept
  from before it arrived: `capability!` takes `{:arrives? true}`, and such a need gates the
  cache on `render`'s `:cap-version` exactly as the framework's own `:page`, `:search` and
  `:listing` do — so the library still names no capability of the wiki's. **And an
  inspector's drawing is of the answers held too**: a component that finds views as it
  draws (`:needs :inspect`) names none of what those views need, so its kept drawing was
  reused after an answer one of them was waiting for had arrived; its key now carries the
  `:cap-version` wherever one is given (the browser). (The server, which reads as it
  draws, gives none: it versions each thing read — "What a drawing read", below.)
- **Two components** (`wiki.ui`), each a list of links that are presentations — a click
  on one is the gesture it is anywhere — in a panel of the usual anatomy where given a
  `:title`: **`:neighbours-of`** (`:object`, or `:slot`): each neighbour with its
  similarity, and *not linked* beside one the graph does not yet join to it — a link that
  may be worth adding; and **`:uncovered-sources`**: each source with its similarity to
  the closest page, and that page. A pane carries the same as data (`"items"`: `"ref"`,
  `"href"`, `"title"`, `"presentation"`, `"similarity"`, `"linked"` or `"closest"`).
  Given a `:title`, `:neighbours-of` names the document after it, a link (`"subject"` in
  its pane): what a view is of is said in its heading. And an uncovered source says
  whether the graph joins it to its closest page — *not linked* where it does not, the
  command's `linked` and `NEW!` (`wiki.neighbours/uncovered` takes the reader's graph,
  `:db`, and answers `"linked"`; `ticket:111f6829`).
- **Two more of the same kind: what is worked out of the files** (`ticket:e8f60ae6`). How
  the wiki cites its sources (`wiki coverage`) and where the plans of the worlds that wait
  meet (`wiki frame collisions`) are in no attribute of the graph: each is a pass over
  files. So each is a capability given by whoever draws, exactly as the two above are —
  **`:source-coverage`** (`(fn [])` → every document with its shelf, how it is cited, its
  units and those cited, and how many pages cite it, the least cited first;
  `wiki.source-coverage/said`, made once per state of the graph and kept) and
  **`:collisions`** (`(fn [])` → `wiki.frame-collisions/said`: the report of `frame
  collisions` for every world chosen or recorded as a part of a work and not applied) —
  bound by the server for a reader of the whole graph (`wiki.ui-store/*source-coverage*`,
  `*collisions*`) and by `bin/wiki ui`, asked by the browser's renderer at `GET
  /api/coverage` and `GET /api/collisions`, and not given in a share or to the offline
  core, where what needs them says it is not shown. Three components draw them
  (`wiki.ui`). **`:coverage-report`** is invisible and a data source: it provides the
  figures (`:documents`, `:uncited`, `:folder`, `:whole`, `:place`, `:unit`), the documents
  by shelf (`:shelves`) and the ways of being cited (`:statuses`) as relations, so the
  figures are `:stat`s in a `:summary`, the shelves a `:table`, and the two menus
  `:choose`s — nothing drawn by hand. **`:coverage-documents`** lists the documents of the
  shelf and the status its two slots hold, the least cited first (two hundred at most, and
  says how many more), each a presentation. **`:plan-collisions`** draws the collisions:
  the worlds in the order that applies, the pages more than one edits and what each pair
  comes to, what would be refused, the pages proposed twice, the review items that repeat
  one another — every world and page a presentation. **Three documents**: `/ui/coverage`,
  `/ui/plans`, and `/ui/works` — the works ingested in parts, which *are* in the graph, so
  that one is queries and the view `work-parts` (`:presents :frame`, where the frame is an
  instance of the stereotype `work`; titled *Parts*). A native port is sent the server's
  panes for them as for any UI; `:coverage-documents` and `:plan-collisions` have no native
  drawing of their own yet.
- **A view found by type**: `page-neighbours` (`:presents :entity`, titled *Similar*)
  applies `:when` the graph records that the object was embedded (`:embed/hash`), since
  having vectors is not a matter of type; so every embedded document — a page, a source,
  a raw file, a federated page, a note — has the tab, and a wine or a ticket does not.
  It comes after *Facts* (`:order 92`), so it is never the tab an inspector opens on:
  what an object's inspector first shows is what it showed before.
- **A document**: `/ui/uncovered` — the uncovered sources beside an inspector, a click on
  a source or on its closest page opening it there.
- **Similar pages: a command, an address, and the view a share draws**
  (`ticket:111f6829`, left from `ticket:e48e9848`; the author's instruction). The command
  `similar-current` (*Similar pages*, in the palette; it needs no operation beyond
  reading, and applies `:when` the page shown was embedded) goes to `/similar/<ref>` — a
  row of the route table, `show-similar` — where the document `ui/similar.edn` is shown
  in the article's place: `:neighbours-of` under the heading *Pages like <the page>*.
  Its slot is `of`, not `page`: what acts on the page being shown (edit, share, refine)
  does not apply there, and Back returns to the page. The server draws it for the
  viewer (`/api/ui/similar`); **inside a share the browser draws it**
  (`wiki.ui.shell/show-similar` → `wiki.ui.local/page`), the document from the share's
  `ui.json` (`similar` is one of `wiki.server`'s `share-uis`), the neighbours from the
  share's `neighbours.json` — so only pages the share covers are ever named, the
  operator's condition (the author's instruction), and the mirror shows it with the laptop off.
  Opened directly, the address is answered with the shell (in a share, the index shell,
  as for any route that is not a covered page) and drawn by the script. Not done: the
  command has no effect in a native port (it is listed there and does nothing), and the
  view is not in the toolbar — a default the operator sees.
- **Cost, and what is not done.** An inspector told a slot for its tab (`:tab`) works out
  only the view shown, so there the neighbours are asked for only when *Similar* is
  chosen; `/ui/uncovered`'s inspector is written that way (a test counts the asks). An
  inspector without one — every other shipped document's, and the panes of `:columns` at
  `/ui/inspect` — draws every view of the object as it always has, *Similar* among them:
  one lookup for each object inspected (not for each object drawn in a table or a list),
  cheap on the server for the reason above, and one request for each in the browser's
  renderer. (Since
  `ticket:dd9bfa4b` a server never keeps a drawing that asked for the neighbours: vectors
  built again show in the next one.) Making those inspectors lazy is switching them to `:tab`, which puts the view
  shown in the address and ends the tab remembered for each type — a default the operator
  sees, so not switched here; `:columns` has no such prop yet. A native drawing of the two
  panes, and the two capabilities for the offline core — answered from what the server's
  panes said, which a device keeps — came after (`ticket:88238fac`, [[moldable-native]]).

- **Cost, and what is not done.** An inspector works out only the view it shows, and
  *Similar* is never the one it opens on: the neighbours are asked for only when
  *Similar* is chosen, once for that object — at `/ui/uncovered`, whose inspector keeps
  the tab in a slot (`:tab`), and since `ticket:c9519085` (below) in every other
  inspector and in the panes of `:columns` at `/ui/inspect`, where the browser draws the
  view from its data when its tab is chosen (tests count the asks). (Before that ticket
  those drew every view of the object, *Similar* among them, with each drawing.) Not
  done: a native drawing of the two panes (a port shows what the server sent it of a
  document only where it has a view for the pane; `WikiKit` registers none for these),
  and the offline core is given neither capability, so there the tab says nothing is at
  hand.
- **Tested**: `wiki.backend-test/nearest-neighbours` — the measure against the
  command's; order, the bound on how many, a similarity's form, the same answer asked
  twice; `linked` against the graph; what a reader may not read left out, and no answer
  for a document it may not read; the uncovered sources in order and cut down; the view
  drawn with and without what is given; the tab found for an embedded document and not
  for a check; the tab slot's laziness; the address; a share's file naming no page
  outside it and a share refusing the address. `test/ui/e2e.mjs` draws `uncovered` and
  the view, like every UI, on both sides and compares them. For `similar`: the same
  JVM test (the share's `ui.json` holds the document, which drawn over the share's graph
  and file names only covered pages; the command's `:when`; the route), `test/ui/e2e.mjs`
  (the palette's item, the address, both sides' drawing, Back), and `test/edge/run.sh` —
  whose knowledge base now has vectors written by hand (`test/edge/embeddings.mjs`: a
  page outside the share is as like the shared page as the one inside), so the file is
  exercised: its content, the mirror's copy, and in Chrome the view drawn from it inside
  the share, from the laptop and from the mirror with the laptop stopped.

### The designer in the one command loop

Four things left from earlier work on the designer (`ticket:d0eb211b`, `ticket:d58a77ee`,
`ticket:7d1e1dc7`, `ticket:01f804d0`; the author's instruction, and for the bar
the author's instruction). Before them the designer had a click listener of its own that
decided, by a long `cond` over the element clicked, what every button, row, chip and tab
did; a change listener that did the same for every field; a bar of buttons it wrote out;
and code of its own to fetch and place the view that edits a property. After them it has
none of the four: what the designer does is **commands, run by the command loop every
other gadget's are run by**.

- **A mode: a tool's commands in force.** `co.fwoar.moldable.client/mode!` puts the page
  in a mode — a command table of the tool's own (`{"commands" {name command}}`, as
  `ui/table` writes one), in force over the frame's and the shown UI's while the tool is
  shown (`table-in-force`, `command-named`, the interaction's `env`). A command of a mode
  is run by its name like any other, is in the palette unless it says `unlisted`, and is
  in the bar if it names a toolbar group. A mode's conditions are about what the tool
  holds *in the browser* — a working copy with something to undo — which no query on the
  server can answer; so such a command says it is conditional (`"tested"`) and the tool
  answers for it (`mode-holds!`: `{name true}`, merged with the server's answers for the
  document's own). The mode ends when what is shown is left (`leave!`), when the UI the
  designer was over is brought back, or when the tool says it is no longer what is shown
  (the `lasts` function it gave).
- **The designer's bar is the toolbar's** (`ticket:d58a77ee`, part 1; since
  `ticket:63ce43b4` it has no bar of its own — the frame's toolbar holds its commands,
  in the groups `design-edits`, `design-try`, `design-view`, `design-work`: see *The
  designer in the frame*. What follows is how it was). *Undo*, *redo*,
  *try it*, *Save* and *close* are the commands `designer-undo`, `designer-redo`,
  `designer-try`, `designer-save`, `designer-close` of the designer's mode, each naming a
  group (`design-history`, `design-try`, `design`), and the bar has three **parts** that
  follow the commands in force — `data-follows="commands/toolbar"`, the name the command
  loop now always publishes them under (`client/toolbar-source`), drawn by the function
  the `:toolbar` component is drawn by. A part holds the groups it names (`:only`, new
  beside `:without`; `data-only`), so undo and redo stay joined at the left, *try it*
  beside them, and *Save*, *close* and the frame's own *Commands* — last — at the right,
  with the document's name, the status line, the request to a model and the sides'
  switches where they were: those are no commands and are still the designer's markup.
  A part's items **keep their places** (`:idle "disabled"`, `data-idle`): an item whose
  command does not apply is drawn disabled, as the buttons were, where a frame's bar
  leaves it out. What a reader sees changed: *try it* is a button that stays pressed
  (`aria-pressed`) where it was a checkbox; *close* is a button where it was a link (it
  goes to the same address; with changes unsaved it asks in the same sheet); the last
  button reads *Commands*, the command's label, where it read *commands*; *Save*'s
  tooltip is what the command does, and a session that may not design finds it disabled
  with no sentence saying why; the buttons' ids (`#ud-undo`, `#ud-save` …) are gone — an
  item is found by its command (`[data-key="designer-save"]`). The designer's commands
  are in the palette while it is shown (*Undo*, *Save the working copy* …).
- **Groups are set apart.** A bar's items are drawn in one box for each group
  (`.ui-toolbar-group`, `role="group"`), and the stylesheet draws a rule before a group
  that shows something where one before it does too; a group with nothing showing takes
  no room (`:has()`, no script). On a wiki page the bar reads *Edit · Share · Refine |
  Commands*.
- **Every edit is a gadget's command** (`ticket:7d1e1dc7`). An outline row, a palette
  chip, a tab, a button of a pane names a command of the designer's mode
  (`data-command='["design-add","heading"]'`), and a field names one its new value is
  given to (`data-value-command='["design-set-prop","title"]'`): `design-select`,
  `design-add`, `design-move`, `design-move-out`, `design-wrap`, `design-remove`,
  `design-set-prop`, `design-set-text`, `design-edit` (an edit command as it is: what a
  drop makes), the panes' (`design-pane`, `design-source…`, `design-dig…`,
  `design-slot…`, `design-key`, `design-edn-apply`), the sides' (`design-side`,
  `design-full`: since `ticket:63ce43b4` the toolbar's commands `designer-hide-outline`
  … and `designer-full`) and the proposal's (`design-accept`, `design-discard`, `design-ask`).
  They are `unlisted` — each acts on what the designer shows, and none is run by name.
  What one does to the document is still an edit command posted with the working text
  (`add-node`, `set-prop` …: unchanged). The canvas, designing, is a picture the loop
  does not hear (`owned?`), so the designer keeps one listener for it, which issues
  `design-select` for the node clicked; a drop issues `design-edit`; the prompt's form
  issues `design-ask`. The markup is what it was with those attributes added (the old
  `data-add`, `data-select` … are still there: the stylesheet, drag and drop and the
  tests read them).
- **The working copy is live data** (`ticket:7d1e1dc7`). `co.fwoar.moldable.designing`
  (portable) says what `POST /api/ui-draft` answered as relations — `:outline` (path,
  tag, hint, selected), `:components` (tag, kind, doc), `:problems`, `:sources`, `:slots`
  — and the designer publishes each as a live source after every drawing
  (`designer/outline` …). **The outline and the palette are followers** of the first
  two: each is an element that says what it follows and how it is drawn
  (`data-rows="design-outline"`), drawn again from the rows by a pure function
  (`designing/outline-html`, `palette-html`; `live/drawer!`) by its difference from the
  last drawing — where the outline was put in whole (`innerHTML`) on every change and the
  palette drawn once and never again.
- **A property a view edits is drawn through `:edit`** (`ticket:01f804d0`). The store
  draws, with the working copy, each property whose component says a kind (`:is`) that a
  composite `:edits` — `"editors" {path {property html}}` in the draft's answer — as the
  node `[:edit {:is kind :value v :command [:design-set-prop "<property>"]}]`: the view
  found for the kind under a wrapper that names the value it holds and the command a
  change runs (the fragment drawn is a small document whose table has that one command,
  and `:design-set-prop` is among the effects the framework knows, so the check of a
  `:command` holds for it as for any). The pane puts that drawing in the property's place, and the command loop
  runs `design-set-prop` when the view's value changes, as it does for any `:edit`. So
  `draw-editors!` (a request to `/api/ui-editor` for each such property after each
  drawing of the pane) and the designer's own reading of the changed value are gone.
- **Every property is drawn through `:edit`** (`ticket:b1b723be`). The ones no view
  edits — text, numbers, EDN, and the menus of the sources, the slots and the views of a
  type — come in the draft's answer too, `"fields" {path {property html}}`
  (`co.fwoar.moldable.store/property-fields`), each the node `[:edit {:command
  [:design-set-prop "<property>"]} [:property-field {:as :property-<name> …}]]`: an `:edit`
  written with its view, the code component **`:property-field`**
  (`co.fwoar.moldable.designing`, `property-html`), which draws the pane's labelled row
  as the browser drew it — the label, then the field or the menu with its id and
  `data-prop` — its control holding the value under the `:edit`'s live name where it had
  a command of its own (`data-value-command`). There is no wrapper: the control itself
  carries the `:edit`'s `data-edit-live` and `data-edit-command` (the `:bare` form, above),
  so the row is the old markup with those attributes. The server works out what the browser did for
  them: the menus' choices and the one held, and the views of a type that fit what a
  node's object slot holds (its type, through the draft's table). A change runs
  `design-set-prop` as any `:edit`'s command; a number is read as one from the control
  the `:edit` holds. So the pane draws no control and reads no value: the designer's
  `field` places the row, or the label and the editor.
- **The panes are drawn from the working copy's relations** (`ticket:a35ff427`). The
  relations are seven now — `:keys` (the interaction's parts as EDN: commands,
  translators, types, each with its text) and `:types` (the presentation types the
  copy's table knows) beside the five; `:slots` keeps the document's order and says
  too whether a slot's type is fixed (a view's object) and the object it is drawn on
  (the one the designer was opened on). The Component pane where nothing is selected,
  Sources and State are drawn from those rows by portable functions
  (`designing/problems-html`, `sources-html`, `slots-html`, `keys-html`), the markup
  the designer wrote from its own state; what the designer still says is only what it
  has chosen (the source shown).
- **The panes follow the relations on the pane's own element** (`ticket:a35ff427`).
  While a pane drawn from a relation is shown, `#ud-pane` itself is its follower — no
  element is put around what it holds: the Component pane with nothing selected follows
  `designer/problems` (`data-rows="design-problems"`), Sources `designer/sources`
  (`design-sources`, and `data-shown`, the source shown), State `designer/slots`
  (`design-state`, reading the parts and the types by the names its `data-keys` and
  `data-types` say). Showing another pane sets those attributes or takes them off
  (`follow!`); a pane drawn otherwise follows none. `live/publish!` draws the pane again
  from the rows by its difference, and the designer publishes the relations a follower
  reads beside its own before the one it follows (`:slots` last).
- **A designer's chrome can be a document's** (`ticket:a35ff427`): the components are
  there. **`:working-copy`** is invisible and provides the relations, live (named
  `:designer`, its names are the ones the designer publishes: `designer/outline` …),
  and `:kinds`, the kinds of component in the palette's order. A follower of each —
  **`:design-outline`**, **`:design-palette`**, **`:design-problems`**,
  **`:design-sources`** (`:shown`), **`:design-slots`** (`:types`, the relation of what
  a slot may hold) and **`:design-keys`** — draws its hook (`designing/follower-html`:
  `data-follows`, `data-rows`) holding what the function draws of its rows, on a
  server as in the browser, and the browser draws it again from the rows published
  (`live/drawer!` for each kind). (Since `ticket:100782d4` the designer's frame is a
  document made of these: see below.)
- **Saving says its warnings** (`ticket:d0eb211b`): `POST /api/ui-save` answers
  `"warnings"` beside `"problems"` (`co.fwoar.moldable.ui/warnings`, as `ui --check`
  counts them apart), and the status line reads *saved, with 1 warning(s)* — or *saved,
  with 2 problem(s), 1 warning(s)*; only problems are shown as an error.
- **The designer's frame is a UI document** (`ticket:100782d4`, the author's instruction): the
  framework's own document **`designer`** (`co/fwoar/moldable/app/ui/designer.edn`, one
  of the documents it comes with, `:ui/internal`; an application's own `ui/designer.edn`
  takes its place). The designer fetches it (`GET /api/ui/designer`) and draws it in the
  browser with the framework's renderer (`ui/render` over an empty graph: the frame reads
  nothing of one), with no `.ui-root` around it, and draws it again by its difference
  (`dom/draw!`, `:keep "#ud-canvas, [data-follows]"`: the canvas and the followers are
  other drawings, the frame says only their attributes) whenever what it shows changes.
  Its shape:

  ```
  [:working-copy {:as :designer :prompt-first … :left … :right …}   ; .ud, providing the relations
   [:design-head {:name … :status … :bad … :models … :ask … :asking …}]
   [:design-proposal {:proposal …}]
   [:design-body
    [:design-side {:side "left"}
     [:design-outline {:source :outline :id "ud-outline" :title "Outline"}]
     [:design-palette {:source :components :id "ud-palette" :title "Components"}]]
    [:design-canvas {:trying … :proposal …}]
    [:design-side {:side "right"}
     [:design-tabs {:pane :pane}]
     [:design-pane {:designer "designer" :pane :pane :selected :selected :shown :shown}]]]]
  ```

  Each `…` is a slot of the same name. What the designer holds that the frame shows is the
  document's state (`frame-state`): `:name`, `:status` and `:bad` (how the copy stands),
  `:models` (the store's list), `:can-ask`, `:asking`, `:proposal`, `:trying`,
  `:prompt-first`, `:left` and `:right` (the sides), **`:pane`** (the tabs' choice),
  **`:selected`** (the node selected, as a path) and `:shown` (the source shown). So the
  status line, the proposal, Ask's being disabled, the sides' and the canvas's classes,
  the active tab and what the pane follows are drawn from state, not set by a script.
  `:working-copy` is now a container: it is the `.ud` element, and says the behaviour
  and its live name as attributes of it, so no element is added for it. The new
  components are portable (`co.fwoar.moldable.designing`).
- **A browser tool's document is the browser's alone** (`ticket:100782d4`). The
  designer is a browser tool — a native port has none of its own and shows the
  server's — so the frame's components say **`:browser true`** (a key of `register!`:
  drawn only where the browser's script for it runs), and `ui/browser-only?` finds a
  document that places one. The store lists such a document with `"browser": true`,
  MoldableKit's transport leaves it out of a port's listing, and the conformance test
  (and so MoldableKit's fixtures) compares the server's and the core's pane trees for
  every document a port is given — every one the framework comes with but the frame.
  A port is never asked for a pane it has no view for. (Not `:ui/internal`: internal
  documents — `describe`, a wiki's `page` and `shell` — are drawn natively.)
- **The last three panes follow relations** (`ticket:100782d4`). Five relations join
  the seven: **`:node`** (the node selected: path, tag, kind, what its component is for,
  its text), **`:fields`** (its properties in its component's order, each with whether
  every component takes it, whether the node sets it, and its row as `field-html` draws
  it from the draft's `"fields"` and `"editors"`), **`:text`** (the working text),
  **`:dug`** (where digging began, its title and type, the types shown, the steps taken,
  an error, whether there is anything) and **`:attributes`** (what `/api/ui-attributes`
  answered of it). `#ud-pane` follows `designer/node` (`design-node`, reading
  `data-fields`) where a node is selected, `designer/dug` (`design-dig`, reading
  `data-attributes` and `data-slots`) in Dig, and `designer/text` (`design-edn`) in EDN,
  as it follows the others; each is drawn by a portable function (`node-html`,
  `dig-html`, `edn-html`) and has a follower component (`:design-node`, `:design-dig`,
  `:design-edn`). Every pane now follows a relation: which, and what it reads beside it,
  is `designing/pane-follows`. The relations are published in `designing/published`'s
  order (what a follower reads first; `:slots`, `:node`, `:dug`, `:text` last).
  **The markup** is what the designer wrote, but in attributes: the `.ud` element says
  `data-behaviour="working-copy" data-live="designer/outline"`; `#ud-pane` says the new
  `data-follows`/`data-rows` (and `data-fields`, `data-attributes`, `data-slots`) in the
  three panes that followed none; the status line's text, the proposal's contents and
  its `hidden`, the canvas's classes and Ask's `disabled` are in the drawing where a
  script set them on the element. No element is added.
- **A form is a gadget** (`ticket:8e261f57`, the author's instruction). A form that names a command
  (`data-submit-command` on the `<form>`) issues it when it is submitted — Enter in its
  field, its submit button — with its own field's text last (its first textarea or text
  field), as a submit gadget beside a field does when it is clicked (its box's
  textarea); a click inside such a form is not the gadget's. The loop's one listener
  hears the submit (`client/listen!`), and the browser sends nothing. The designer's
  request to a model is one: `#ud-ask` names `["design-ask"]`, `design-ask` takes the
  request as its argument, and the designer has no submit listener of its own. (Since
  `ticket:5909c47f` a form also gives its command, for an argument it still lacks, what a
  control in it holds under the argument's name, `data-live`: the model picker beside the
  prompt is `design-ask`'s second argument.)
- **The frame's state is the mode's** (`ticket:e5ff848c`, the author's instruction). A mode
  (`client/mode!`) may have a document of its own: given `{:state … :draw …}`, the loop
  holds that document's state (`client/mode-state`) beside the state of the UI shown —
  which, in the designer, is the copy tried on the canvas (`client/rt`) — and **a
  command of the mode's own table acts on the mode's state**: its `set`, `clear`,
  `assign`, `unassign` and `drill` change it, an argument it lacks that says a slot is
  read from it, and after it the mode's document is drawn again (`:draw`), never the
  UI shown. **A `set` puts in a slot what it is given, the empty text included**
  (and a literal `true`, `false` or number written in the command as it is): only
  `clear` — and, for the gadgets, `unassign` — empties a slot by itself; a gadget's
  `assign` (`set-slot`: a field, a breadcrumb) still empties one it is given nothing
  for, as a field emptied holds nothing. No document's `set` relied on the empty text
  clearing: every one in the framework's documents, the wiki's
  (`libs/wiki/resources/wiki/ui/`), this knowledge base's `ui/`, the examples and the
  tests sets an object from a presentation, never empty. The portable core's `set`
  (`co.fwoar.moldable-native.loop`) is the same. The designer's frame is drawn so: its state is the frame document's
  `:ui/state` with what the designer finds when it opens (the models, the sides as they
  were left, prompt first), and the commands that only change what it shows are
  `set`s on it — *Try It* and *Design* (`trying`), the sides' four (`left`, `right`),
  *Show the Designer* (`prompt-first`), selecting a node (`design-select`: `selected`,
  the node's path as text — the root's the empty text — and `pane` "node"), a tab
  (`design-pane`: `pane`) and a source in Sources (`design-source`: `shown`; the empty
  name, *＋ new*, is no source, and the pane says none). The frame is
  then drawn again from the state (`frame-drawn!`: the bar's switches, the frame by its
  difference, the canvas, the relations, what the pane starts), and a side shown
  otherwise than it would start is remembered for the next time. What the designer
  says of itself — how the copy stands (`status`, `bad`), a request under way
  (`asking`), a node selected after an edit places or moves it — it puts in the same
  state (`client/mode-state!`, which draws nothing) and draws. What is
  designed and a proposal are read from the working copy as the frame is drawn
  (`frame-state`), not kept in the state. The designer's atom holds only the working
  copy and what is not the frame's: the text, the draft, undo and redo, the requests
  to a model, what was dug, the proposal. The markup is unchanged.
- **Not built.** *Of the
  toolbar*: the server still draws a gated item hidden
  (the frame is drawn once for everyone, with no session's operations: `wiki.server`
  binds `*operations*` nil for it); *refine* where no model is registered waits on the
  operator (a command's `:when` cannot see the registry); an item is not drawn with its
  key. (The first and the last since built — `ticket:1951dea3`, `ticket:2fd723d8`: *An
  item's key, and a frame drawn for the session*.)
- **Tested**: `co.fwoar.moldable-test` — a bar's parts (`kept` with `only`), the groups'
  boxes, a bar whose items keep their places, the working copy's relations and the two
  drawings; `wiki.backend-test` — a save's count of warnings, for a document and a view;
  `test/ui/e2e.mjs` and the framework's `test/browser.mjs` drive the designer through the
  gadgets as before (found by command where an id went; and since a gadget's command is
  run a moment after its click — the loop's chain of promises — where the designer's own
  listener acted within it, the checks wait for a click's command, `tap`, before they
  read the page); `wiki.backend-test` again — the draft's `"editors"` for the frame's
  route table; `WikiKit`'s `ToolbarTests` —
  the shipped `recipes` document drawn by the core: its `start-over` is an item of the
  bar while it is shown, before the frame's own, and gone when a page is shown.

### The designer's logic is portable

(`ticket:5909c47f`; the author's instruction: the first step to a native designer, and worth
doing by itself.) What the designer's commands do was browser code: about twenty-five
functions over an atom, several of them reading what was typed from a field found by its
id. Now it is **`co.fwoar.moldable.working-copy`**, portable and pure, and the reader sees
no change.

- **`run` takes the designer's state and a command** (`[name arg …]`) and answers as a
  native port's command loop does (`co.fwoar.moldable-native.loop/run`): `{"state"` the
  new state, `"changed"`, `"effects"` what is left for the port, in order`}`, or
  `{"unknown" name}`. In it are the working copy, undo and redo, the edits, digging, a
  model's proposals, saving and closing; beside it, what applies now (`holds`), the
  relations (`relations`), the state the frame is drawn with (`frame-state`), the state
  the designer opens in (`opened`), the rules of a drop (`drop-at`) and the command table
  itself (`commands`).
- **The state is JSON-shaped**: `"source"`, `"saved"`, `"draft"`, `"undo"`, `"redo"`,
  `"proposal"`, `"history"`, `"given"`, `"dig"`, `"drag"` …, and two parts the command
  loop holds where a port has one, handed in with the rest — `"frame"`, the state of the
  designer's own document, and `"tried"`, that of the copy being tried. The commands that
  only choose what the frame shows (`design-select`, `design-pane`, *Try It* …) are
  `set`s, done by the loop, and are not `run`'s.
- **Nothing is asked of the store there: an effect says what to ask, and which command
  the answer is given to.** `["post" "ui-draft" body ["drafted" …]]` is posted by the port,
  which then runs `["drafted" … {"answer" …}]`, or `{"failed" why}`. The others are
  `draw`, `draw-frame`, `refresh`, `run-source`, `source-fed`, `run-held`, `confirm` and
  `navigate`; the namespace's documentation says each. What follows an edit once it has
  applied (the node to select, the source to show, what the head line says) goes with the
  command of its answer, and the page is drawn once for both.
- **What was typed is the command's argument**, never read from an element by its id. The
  fields of the panes say which argument they hold (`data-live="query"`:
  `designing/held-as`), and the button beside them takes them (`data-accept-command`:
  `designing/taking-gadget`) — how any view drawn in a page gives a command what it holds.
  So `design-source-apply` takes a name, a query and inputs, `design-source-run` a query
  and inputs, `design-dig` an object, `design-slot-add` a slot, `design-edn-apply` a
  document, and `design-dig-into` the attribute and the direction followed beside the
  object. A property is sent as a number where its component says it is one, not where the
  control is a number's. These attributes are all that changed in the markup.
- **What is left in `designer.cljs`** is the browser's: holding the state and doing the
  effects (`step!`, `perform!`), drawing the frame and the canvas, the follower of each
  relation, the click on the canvas, measuring where a drag is and marking it, the sides
  remembered in the browser's storage, the question in a sheet, the warning before
  leaving, and opening (what it fetches, where it is put).

**Not done**: no native port runs it yet. One will put it beside `loop/run` in its core,
do the effects, and have its own canvas.

**Tested**: `co.fwoar.moldable.working-copy-test`, on the JVM and in node, over a store of
a few lines that applies the edit commands with `ui/edit`: each command, undo and redo
across them, a proposal accepted, discarded and set aside, a save refused, digging, the
rules of a drop, each typed argument under its name. `test/ui/e2e.mjs` drives the designer
as before, unchanged.

### An inspector works out one view; another is drawn from its data

(`ticket:c9519085`, carried from `ticket:82fc578a`, `ticket:47b81678` and
`ticket:e48e9848`; the author's instruction. How it is done is the operator's:
the author's instruction — not a slot in the address and a drawing fetched for each tab, but
the browser asking for the data the view needs and drawing it with the same code.)

Every `:inspector` without a `:tab` slot, and each pane of `:columns`, drew every view
of its object with each drawing — *Similar* and *History* included, which cost — and
the browser showed one. Now:

- **The server draws the first view and no other.** The tabs are what they were (a
  gadget each, `show-tab`), the first panel is what it was, and each of the others is
  `<div class="ui-tab-panel" … hidden data-pending="1"></div>`. The inspector's element
  says which object it shows (`data-ref`), for whoever draws another of its views.
  What the reader sees is the same: the same tabs in the same order, the first view
  shown, the last tab chosen for a type remembered by the browser and shown again for
  the next object of that type.
- **A view is drawn apart by one portable function**, `co.fwoar.moldable.ui/view-drawing`
  (snapshot, document, options, object, view): what the inspector's panel holds for
  that view — the "✎ design this view" link and the view — or, with `:form :pane`, the
  view as an inspector's pane lists it. It is the inspector's own code (the `:inspect`
  capability's views, the same `panel-html`), so the panel is the same bytes whoever
  draws it.
- **A drawing's data** (`co.fwoar.moldable.cut`). A drawing asks the graph three kinds
  of thing — a query, an entity, a stretch of an index — and a capability one, a call.
  On the server `recording/recording` (`co.fwoar.moldable.recording`, JVM only, as the
  recording is; `cut` holds the portable half, the author's instruction) gives a graph (a `co.fwoar.moldable.db/Database` laid
  over the real one, whichever engine it is) and capabilities that answer as the real
  ones do and keep what was asked; `recording/data` is what they kept: `"snapshot"` (the
  datoms read, in the form a snapshot is written in), `"answers"` (each query run and
  what it gave, as EDN; a query that failed, with what it said), `"calls"` (each
  capability called and what it answered) and `"given"` (the capabilities there were).
  `cut/replay` makes of that a database value that **answers a query from the answers
  and never runs one over the part it holds** (`db/answering`: `db/q` asks the value
  first), an entity and an index from the datoms, and capabilities that answer from the
  calls. The view drawn over them is the drawing that was recorded: the same code over
  the same answers. What was not asked then is an error where its answer would be, not
  another answer.
- **The address**: `POST /api/ui-view` `{name, state, object, view[, type, source,
  have, draw]}` (`co.fwoar.moldable.store/view`; the framework's own application
  serves it too) answers with that data, the document's `"source"`, and `"stamp"` with
  the `"frame"` it names — the library as written and the schema — which a caller that
  says it has it (`have`) is not sent again. With `draw`, or where something read is
  not data (a capability answered with a function), it answers `{"html"}` instead:
  the server's own drawing. **Neither side is made to draw.** It needs `read`, and is
  drawn under the request's authority exactly as `GET /api/ui/<name>` is (the wiki's
  `reading`: the graph cut down to the reader, its texts, neighbours, search and past),
  so the data of a reader of part of the graph holds nothing of the rest.
- **The browser** (`co.fwoar.moldable.client`): `show-tab!` shows the panel, and one
  still pending is drawn (`draw-panel!`) — by the page's host where it has the
  renderer (`dom/host!`'s `:view-html`: the framework's `co.fwoar.moldable.local/view-html`
  fetches the data and draws, and is what the framework's own page uses; the wiki's
  `wiki.ui.local/view-html` is that with the wiki's namespaces bound), else by asking
  the address for the drawing — and put in
  with `dom/draw!`. No address changes, nothing is pushed on the history, the UI is not
  drawn again. **What a view was drawn of is kept** (`co.fwoar.moldable.kept`,
  `ticket:9a8e6616`): every drawing of a UI the store answers says what it was made
  over — `"basis"`, a hash of the graph's snapshot (`ui/snapshot-token`: its build and
  its value, so a fact written is another), the document's text, the library and the
  reader's authority — and the client keeps each view's drawing (a promise of it, so a
  request on its way is shared) under the UI, the state, the object, the view, a plain
  value's type and that basis, the newest 32. When the UI is drawn again
  (`refresh-panels!`), or a tab chosen again, a panel whose key is the same is left as
  it is, or drawn from what is kept where the drawing put it back empty, and nothing is
  asked; another graph, object, state or view is another key and is asked for. A
  drawing that says no basis (a designer's working copy draws itself; a page that
  arrived drawn, whose `#page-ui` does not carry one, until its first drawing in the
  browser) keys by which drawing it was instead, so nothing kept outlives it. A view
  that fails to come says why in its panel, is not kept, and is asked for again the
  next time its tab is chosen; one whose shared request was aborted for another panel
  is asked for again at once. In a share, where the
  address is not served, the view is drawn from what the share serves, as its other
  views are.
- **The native core** has the same: `moldableCore.viewPane(data, state, ref, view,
  type)` makes the view's pane from that data ([[moldable-native]]).
- **A pane tree is lazy in the same way** (`ticket:aec13c06`; the author's instruction). Where no
  slot holds the tab, an inspector's pane — and each of a drill-down's — has the `"pane"`
  of its first view only; every other entry says what to ask for: `"pending" {"object"
  "view"}`, with the `"type"` a plain value is inspected as, and the views with a table of
  their own it stands in (`"views"`), which `ui/scoped-view` puts back on what is made
  later. The address takes `form: "pane"`: the making of the view's *pane* is then what is
  recorded (a pane may read other things than the HTML does), and where what it read is not
  data, or with `draw`, the answer is `{"view": …}`, the view as the inspector's pane lists
  it. A tree asked for with tokens says its `"basis"`, as a page's drawing does, and the
  core keeps the panes it made under it. What asks, and how it is done offline, is in
  [[moldable-native]]. A tree that nothing can ask about again — the sheet that asks for a
  command's arguments, or for a value — is made with `:every-view?`, and has them all.

Measured on this knowledge base at `/ui/inspect` (119 views of 47 objects, each drawn
directly and from its data, equal every time): the data of one view is 16–45 kB for
most objects and up to 200 kB for a page with several hundred links, beside 6 MB for
the whole graph; the frame (the library and the schema, about 100 kB) comes once.

**Not done.**

- **A working copy is a whole-graph reader's**: the wiki's `/api/ui-view` draws a
  designer's unsaved `source` only for a reader of the whole graph (as `/api/ui-draft`);
  any other is drawn the saved UI.
- A view drawn in the browser is kept only while the basis is the same (`ticket:9a8e6616`,
  above): what a view reads other than the graph — a page's text, search, neighbours —
  is taken to change with the snapshot, as it does when a page is written and the graph
  rebuilt; a file changed by hand with no rebuild is not seen by a kept view until the
  next. The basis names the snapshot by its value's identity, so a reader whose cut of
  the graph is made anew for each request keeps nothing (correct, not quicker).
- An entity reached only by walking from another's attribute (not asked of the engine
  itself) would not be in the data; nothing in the framework or the wiki's components
  reads that way, and the tests compare every shipped view of the example pages.

**Tested**: `co.fwoar.moldable-test/an-inspectors-hidden-views-are-not-worked-out`
(only the first view is worked out, in HTML and in a pane tree; `view-drawing` works out
one and no other) and
`a-view-is-drawn-again-from-what-its-drawing-read` (recorded, sent as JSON, replayed:
the same HTML, the capability and the graph not asked again; a query not in the data
is an error; what is not data is said); `wiki.backend-test/an-inspector-works-out-one-view-and-another-is-drawn-from-its-data`
(the neighbours not asked for by the first drawing and once by the view's; every view
of the example pages equal drawn directly and from its data; the frame sent once; a
reader of part of the graph given nothing beyond it; the address); the native
conformance tests `the-core-makes-a-view-from-its-data` and
`the-core-asks-for-a-view-left-pending` (the core's tree leaves the same views pending as
the server's; each asked for, from its data and from the copy, is the pane a tree with
every view has) and the Swift package's `PendingViewTests`; the framework's own application
(`moldable-app-test`: the address, the frame sent once, `draw`; `libs/moldable/test/browser.mjs`:
a tab drawn in its page from the data; drawn again over the same graph, or its tab chosen
again, no request to `/api/ui-view`, and one after a fact is written —
`ticket:9a8e6616`, whose keying `co.fwoar.moldable.kept-test` tests on the JVM and in
node); and in `test/ui/e2e.mjs` a tab
chosen in the browser — one request to `/api/ui-view`, none for the graph or the UI,
the address and the history as they were, the drawing equal to the server's — and the
tab remembered for the next object of the type.

### What a drawing read, and whether it is kept

(`ticket:dd9bfa4b`, left from `ticket:dd0ea268`; the author's instruction.) The server keeps what
it drew of each node (the output records of clim-output-records) and answers a client
that holds a record with a stub for it (`/api/ui-records`, `/api/ui-panes`). A node is kept
under a key made of the graph, the document, the state it reads and the reader's authority.
What a *capability* answered was not in that key — a page's text is a file, not a part of the
graph — so a node that read one was never kept, nor was anything above it: on a wiki page,
the whole tree. Now what was read is part of what a drawing is kept under:

- **Each question is noted, with a version of its answer.** A server says how
  (`:versioned`: which of the capabilities' functions, and a hash — `store/versioned`, the
  SHA-256 of the text, or of a listing as written). While a node is drawn, what it and what
  is in it asked is noted against it (`ui/noting-reads`), what was worked out once for the
  whole drawing included (a page two components show is read by both).
- **What was kept is used only where asking again answers the same.** The same questions are
  put again to the functions of *the request that draws now*; one that answers otherwise, or
  fails, or is not there to ask, and the node is drawn. So a text changed by hand is seen at
  the next drawing, with no rebuild, and **a reader who may not read a text is never given
  what another read**: that request is answered nothing for it, which is another version. (The
  authority is in the key besides.) A text is read once in a drawing, however many ask.
- **The token says the same**: the key's, and a hash of the questions and versions. It is
  made after the node is drawn or found, since what it reads is not known before.
- **The models are versioned too** (the author's instruction): the list a model picker offers is a
  read of the registry, as cheap to ask again as a text, so it is versioned by a hash of the
  answer. Until it was, a picker made the view that held it, and everything above that view,
  be drawn anew at every drawing — the upload box and the whole of the ingest page, so that
  a redraw replaced what a script had added beside it.
- **What cannot be versioned soundly is not.** A search, what is like what (neighbours,
  uncovered sources), a share's coverage and the past cost as much to ask again as to draw,
  or may answer the same question differently: a node that asked one is neither kept nor
  given a token, and nothing above it is. (The neighbours and the coverage were
  kept for as long as the graph stood, before; now they are asked each time.) What the
  `:import`, `:schema`, `:facts` and `:history` components read was never kept, and is not.
- The browser's own renderer and the native core hold the answers they draw from, and say
  one version of all of them (`:cap-version`), as before.

**Not done**: a view kept by a client under a tree's *basis* (the browser's, the native
core's) still takes a text to change with the graph's snapshot (above): the basis says
nothing of texts.

**Tested**: `co.fwoar.moldable-test/what-a-drawing-read-says-whether-it-is-kept` (as HTML, as
records and as panes; a text changed, gone, come), `no-ones-drawing-is-given-to-one-who-may-not-read-what-it-read`,
`what-read-something-with-no-version-is-not-kept`; over the wiki's server,
`wiki.backend-test/a-pane-tree-drawn-again-leaves-out-the-panes-held`.

## Sources

- `raw/wine-inventory-project-docs/decisions.md` (js-clim's decisions: event delegation, presentation bubbling, frame isolation)
- presentation-type-system, presentation-translators, clim-command-processing (the CLIM concepts the interaction design takes over)
- raw:wine-inventory-project-docs/clim-event-system.md, raw:wine-inventory-project-docs/clim-translators-input-commands.md, raw:wine-inventory-project-docs/clim-presentation-registry.md, raw:wine-inventory-project-docs/clim-spec-deviations.md, raw:wine-inventory-project-docs/presentations-vs-gadgets.md (the JavaScript CLIM's event system, translator pipeline, presentation registry and deviations from the spec)
- the author's instruction, source:thegtbook/inspector.md, source:thegtbook/examples.md (the Glamorous Toolkit book, ingested for ideas about moldable development)
- `libs/markdown/test/spec/commonmark-0.31.2.json`, `libs/markdown/test/spec/gfm-0.29.json` (the specifications' examples), `libs/markdown/test/spec/expected-failures.edn`, `libs/markdown/src/co/fwoar/markdown.cljc`, `libs/markdown/src/co/fwoar/markdown/gfm.cljc`, `libs/markdown/src/co/fwoar/markdown/entities.cljc`, `libs/wiki/src/wiki/markdown/wiki.cljc`, `test/markdown/fuzz.mjs`
- the author's instruction, clim-output-records (the operator: plan CLIM output recording and incremental redisplay as a tree of Safari-compatible tickets building on `dom/draw!` instead of Shadow DOM web components)
- [[facts#f9185601]] (this documentation came with the tool)
