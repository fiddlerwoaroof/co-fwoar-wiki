# co.fwoar/wiki

A program for keeping a personal knowledge base that an LLM maintains: a
command line, a server, and a viewer in the browser.

You add sources — PDFs, notes, web pages, tables. The LLM reads each one and
works it into a wiki: a page for the source, and the pages on the people,
ideas and topics it touches, linked and cited. The synthesis is done once and
kept current, so the wiki grows richer with every source and every question.
[`ABOUT.md`](../../ABOUT.md) in the repository this comes from says what a
knowledge base is and the workflows the program supports.

This library is the program. It holds nothing of any one knowledge base: point
it at a directory laid out as one.

## What is in it

| | |
|---|---|
| `src/wiki/main.clj` | the entry point: `wiki <command>` |
| `src/wiki/server.clj`, `web.clj`, `share.clj` | the server: the viewer and its APIs, MCP, share links |
| `src/wiki/graph/` | the graph store: what is extracted, what is judged, types, health checks |
| `src/wiki/search.clj`, `embeddings.clj` | full-text, semantic and hybrid search |
| `src/wiki/ask.clj` | answering a question from the wiki, with a model |
| `src/wiki/markdown/` | the wiki's Markdown dialect (wikilinks, footnotes, math), on co.fwoar/markdown |
| `src/wiki/ui.cljc`, `views.cljc`, `ui/` | the wiki's components and views, on co.fwoar/moldable; the browser's code |
| `src/wiki/cap.clj` | the wiki's capability tokens, on co.fwoar.moldable.cap |
| `src/wiki/plugin.clj` | plugins: a knowledge base's own commands and model providers |
| `resources/wiki/` | prompts and tool definitions, as data |
| `resources/plugins/` | the program's own plugins (the `local` model provider) |
| `resources/viewer/` | the viewer's static files, served from the classpath |

## It is built on

- [co.fwoar/moldable](https://github.com/fiddlerwoaroof/co-fwoar-moldable) — the UI framework, the graph, capabilities, model providers
- [co.fwoar/markdown](https://github.com/fiddlerwoaroof/co-fwoar-markdown) — the Markdown engine
- [co.fwoar/peg](https://github.com/fiddlerwoaroof/co-fwoar-peg) — the grammar library under it

## Running it

From a knowledge base's directory, with this library among its dependencies:

```
clojure -M -m wiki.main            # lists the commands
clojure -M -m wiki.main serve      # the viewer, at http://127.0.0.1:8788/
clojure -M -m wiki.main init DIR   # a new knowledge base
```

`--root DIR` names the knowledge base where it is not the current directory.

## What is not here yet

This is the program's code, its resources and the viewer. Still in the
repository it was split from, because they are written against that
repository's layout or its content:

- **the build**: the scripts that compile the ClojureScript bundles
  (`viewer/ui.js`, the graph store's node CLI), the image build, and the
  shadow-cljs and npm configuration they use;
- **the tests**: they run against a real knowledge base's pages and data;
- **the edge mirror's Worker** glue (`edge/`).

So the compiled `resources/viewer/ui.js` here is committed, as the other
libraries' built files are, and is rebuilt from the parent repository.

A knowledge base's own commands and providers are plugins
(`plugins/<name>.clj` in the knowledge base), not part of this library.
