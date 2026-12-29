# The wiki in a browser

The whole program as a static site: `wiki.server` itself, compiled to WebAssembly, answering
the viewer from inside the page. There is no server; any static host will do, GitHub Pages
among them, at any path.

```
export GRAALVM_HOME=…           # Oracle GraalVM 25
export PATH=…/binaryen/bin:$PATH # wasm-as, version 121 or later
clojure -M:browser -m build OUT [KNOWLEDGE-BASE]
```

`OUT` is the site. It starts from the knowledge base named, or from what `wiki init` writes.
**Everything in that knowledge base is published with the site**, less `.git/`, `.wiki-*`,
`.env*` and `bin/`. The build takes about four minutes and 9 GB of memory. `ONLY=site` puts
the site together again without compiling.

`.github/workflows/pages.yml` does this for GitHub Pages, on each push to `main`. Turn it on
once: Settings → Pages → Source: GitHub Actions.

## How it works

- `site/index.html` starts the program in a worker (`engine.js`) and shows the wiki in a frame
  under `w/`.
- `site/sw.js`, a service worker, passes each request the frame makes to that worker, on a
  port of its own, and streams back the answer. `boot.js`, put into each page, makes the
  address read as the server's (`/ui/ingest`), so the viewer runs unchanged.
- The files are in memory. What the program writes is kept in the browser's database and laid
  over the site's files when it starts again: a file changed here stays as it was changed when
  the site has a new version of it, until **Start over…**. Several pages may be open: one runs
  the program, and when it closes another takes over.
- `java/wiki/browser/host/` stands in for what WebAssembly lacks: threads, locks, processes
  and HTTP. `build.clj` points the compiled classes at it. A thread waits by suspending its
  WebAssembly stack, which is why the browser must support stack switching (JSPI). There is
  one real thread, so one that goes on for long lets the others have a turn (`Host.breathe`):
  pages are drawn while the graph is made again.
- What the program looks up by name while it runs must be told to the compiler. The JDK's
  classes named in the code are gathered by the build; the rest are in
  `config/reflect-config.json`. One that is missing is an Error in the page's console, which
  says what to add.
- `clj/` stands in for http-kit, nREPL, the logging libraries and the reading of PDFs
  (`wiki.pdf-markdown`); `java/org/` for PDFBox, Tika
  and SnakeYAML's logger.

## Size and speed

About 28 MB to download the first time (compressed, as GitHub Pages sends it). Measured in Chromium
on a 4-core machine, beside the same program on the JVM:

| | browser | JVM |
|---|---|---|
| ready, from a new knowledge base | 2 s | |
| ready, from one of 867 pages | 3.4 s | |
| a page of that one | 0.4–1 s | 0.1–0.4 s |
| the graph made again after a write, 27 pages | 2.4 s | |
| the same, 867 pages | 59 s | 14 s |

## What it needs

A browser with JSPI: Chrome or Edge 137, or later. The page says so elsewhere.

## Models

**Connect a model…** takes an OpenRouter key; the models offered are `models.json` here,
unless the knowledge base has its own. The key is kept in this browser's storage for the
site's origin, and sent only to OpenRouter. Every project page of one GitHub account shares
an origin (`NAME.github.io`), so a script on any of them could read it: use a key with a low
limit, or give the site a domain of its own.

## What is not there

- git: no commits, no checkpoints, no history of the graph.
- Text from PDFs, Word and EPUB files. Markdown, text and HTML are read.
- A knowledge base's own plugins (`plugins/*.clj`), which would have to be compiled in, and
  Anthropic's own API: its models are reached through OpenRouter.
- Semantic search, which asks an embedding server; full-text search is there.
- Share links, devices and Iroh: nothing outside can reach a page.
