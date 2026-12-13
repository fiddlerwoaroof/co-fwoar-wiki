# Plugins

A **plugin** is a Clojure file under the knowledge base, `plugins/<name>.clj`, that the program
loads when it starts on that knowledge base. It is how what belongs to one knowledge base — a
command that fetches from the operator's own site, a model provider only they use — stays out of
the program, so that the program in `libs/wiki/src/wiki/` can be redistributed and pointed at any knowledge
base ([[clojure-backend]]). The operator asked for it as the first step of that separation: "we
need a plugin system for things like extending the wiki command or registering new model
providers" (the author's instruction).

## Three kinds of file, loaded at run time

The operator asked for "runtime loading of server plugins, clojuresscript plugins (and plugins
that need support on both sides) as well as model plugins" (the author's instruction). The loader is the
moldable UI framework's (`co.fwoar.moldable.plugin`, in `libs/moldable`), so an application that
is only the framework has it too ([[moldable-ui]]). A plugin is a name and one or two files in
`plugins/`:

| File | Runs | How |
|---|---|---|
| `<name>.clj` | in the server | loaded as a file when the program starts on the knowledge base |
| `<name>.cljs` | in the browser | compiled as a bundle of its own, `<name>.js` beside it, which the page adds as a script |
| `<name>.cljc` | in both | the same file both ways, reader conditionals where they differ (a `<name>.clj` beside a `<name>.cljs` is one plugin in two files) |

### In the browser: its own bundle, one interface

A first version sent the page a plugin's text and interpreted it there. The operator's
objections set the design that stands: "shouldn't shadow-cljs or something let us detect the
new CLJS deps and autoload them? … It's fine for the build in production to freeze everything"
(the author's instruction), and "you should be able to compile the plugin as its own bundle that gets
injected into the main bundle through a well-defined interface" (the author's instruction).

- **Compiled apart.** `scripts/build-plugins.sh` (shadow-cljs, through
  `co.fwoar.moldable.build`) finds every `plugins/<name>.cljs` and `.cljc`, and compiles those
  whose source changed — each alone, optimized, wrapped in a function so its names are its own
  — into `plugins/<name>.js`, committed. `--watch` goes on compiling as sources change; `--all`
  compiles every one. The viewer's own script is not rebuilt for a plugin, and knows none by
  name.
- **While working, at the REPL** (the author's instruction: the shadow-cljs calls in `dev/user.clj` "should
  work"). With the `:cljs` alias (`clojure -M:dev:cljs:repl`), `(cljs!)` starts shadow-cljs in
  the REPL's JVM and watches the viewer's script with every browser plugin as one more entry
  of the build: a plugin is compiled with the script as it is saved and reloaded into the page
  by shadow-cljs, and a plugin file that appears (or goes) is noticed and the build watched
  again with it. The server serves that script in place of `libs/wiki/resources/viewer/ui.js` (`$WIKI_UI_DEV`,
  the files it loads under `/ui-dev/`) and tells the page of no bundles, since the plugins are
  in the script. After each reload the address is shown again by the new code
  (`co.fwoar.moldable.client/reloaded`, shadow-cljs's `:dev/after-load` hook; not while the
  designer is open, whose working copy would be lost). A hook given a key —
  `(page/on-draw! ::mine f)`, `onDraw(f, key)` — is replaced when its plugin is reloaded;
  one without a key is added again each time. `(cljs-stop!)` goes back to what is built. A plugin runs the same either
  way, because in both it reaches the page through `window.moldable`.
- **Frozen where it is deployed.** The server compiles nothing: it tells the page which bundles
  there are (`GET /api/plugins`) and serves each (`/plugins/<name>.js`). A bundle's first line
  says what text it was compiled from, so `check-links` reports a plugin that was never
  compiled or has been edited since, and `bin/wiki plugins` says which is which. A stale
  bundle is still served: it is what was built.
- **One interface.** A plugin's bundle has its own copy of whatever it uses and sees nothing of
  the page's compiled code. The two meet at `window.moldable`
  (`co.fwoar.moldable.plugins`), made of plain JavaScript values: `effect(name, f)`,
  `onDraw(f)`, `onAttach(f)`, `runCommand(command)`, `publish(source, rows)`, `state()`,
  `api(…)`, `fetchJson(url, opts)` (fetch's own options: `opts.signal` aborts it), `navigate(href)`, `mount()`, `drawn()`, and `version`. So a plugin may
  be written in anything that makes a script; for ClojureScript,
  `co.fwoar.moldable.plugin.api` wraps the interface in functions of Clojure data
  (`effect!`, `on-draw!`, `on-attach!`, `run-command!`, `publish!`, `state`, `fetch-json` …),
  and is the one namespace of the framework a plugin's browser half requires.
- **On both sides.** A component is drawn by the server; the browser half adds what the page
  does with it:

  ```clojure
  (ns plugins.badge
    (:require #?(:clj  [co.fwoar.moldable.ui :as ui]
                 :cljs [co.fwoar.moldable.plugin.api :as page])))

  #?(:clj
     (ui/register! :badge
       {:kind :control :doc "a badge" :props {:label {:type :string :doc "what it says"}}
        :render (fn [_ {:keys [label]} _] (str "<button class=\"badge\">" label "</button>"))}))

  #?(:cljs
     (page/on-draw! (fn [root] …)))   ; what the page adds to each drawing
  ```
- **A model plugin** is a server plugin that registers a provider (below).
- A plugin's browser code is the operator's, as the viewer's own script is: it has the run of
  the page, and it is sent to whoever the viewer is served to. A share's pages load none.
- Cost: a bundle carries its own ClojureScript runtime — a few hundred bytes for a plugin that
  only touches the page, some 90 KB once it converts data with the wrapper.

## Writing one

A plugin is ordinary code that calls the registration functions of `wiki.plugin`. By convention
its namespace is `plugins.<name>`, which is what the linter expects of a file in `plugins/`.

```clojure
(ns plugins.hello
  (:require [wiki.plugin :as plugin]))

(plugin/command! "hello"
  {:args "[NAME]"
   :doc  "greet"
   :run  (fn [[name]] (println "hello," (or name "world")) 0)})
```

`bin/wiki hello` then runs it, `bin/wiki` lists it with the program's own commands (marked
`[plugin: hello]`), and `bin/wiki plugins` shows each plugin with what it registered.

## Extension points

The program's own commands register the same way, and **its model providers are plugins**
(below), so there is one table of each and no second mechanism.

| Function | Registers | Contract |
|---|---|---|
| `plugin/command!` | a `wiki <name>` command | `{:run (fn [args] -> exit code) :doc "…" :options [...] :positionals [...] :subcommands [...]}` (or a legacy `:args "…"` string); `wiki.cli/handle!` parses options/positionals strictly, rejects unknown flags with exit code `2`, and answers `--help`/`-h`; throw `(ex-info msg {:wiki/error true})` for an expected failure |
| `plugin/script!` | a script a frame may name (frame-store-harness-for-llm-agents, the author's instruction) | `{:doc "what it does, as the world is told" :args [{:name "n" :doc "…" :required? true}] :run (fn [{"n" "value"}] -> text)}`: the text describes what the invocation did. A world runs it by name with `run_script`, only where its frame names it, and sees only the doc, the arguments and that description, never the code |
| `plugin/provider!` | a model provider | `{:api? (fn [api-base] -> bool) :chat-stream (fn [opts on-delta]) :doc "…"}`, the contract of `wiki.ask/chat-stream`: the options `:api-base :model :api-key :messages :temperature :max-tokens :tools :extra-body :tool-choice`, and deltas `["reasoning" text]`, `["content" text]`, `["toolcall" calls]`, `["usage" map]` |
| `co.fwoar.moldable.import/reader!` | a kind of file to import, by its extension | `{:read (fn [text] -> {:columns [...] :rows [[[column text] ...] ...]}) :doc "…"}`; a cell of several values holds them joined by `import/many-sep`. The example is the calendar reader, `libs/moldable/examples/plugins/ical.clj` (ical4j; [[moldable-ui]], the author's instruction) |
| `plugin/assets!` | a **theme**: a directory of files served over the viewer's own | `{:dir "plugins/my_theme" :doc "…"}` — a directory of the knowledge base. A file there is served in place of the viewer's of the same path (`theme.css`, which the page reads last and the program ships empty), and what the viewer has no file for is served beside it (`fonts/`). A share and its mirror are given them with the viewer's files (the author's instruction) |
| `co.fwoar.moldable.ui/register!` | a UI component | as for the program's own components ([[moldable-ui]]); its browser behaviour, if any, still needs ClojureScript in the bundle |

**Which provider speaks for a model.** A `models.json` entry names one (`"provider": "<id>"`), or
a provider claims the entry's `api_base` through its `:api?` (the last registered is asked first,
so a knowledge base's plugin comes before the program's), or the **default** provider speaks
(`:default true`). Naming a provider that does not exist is an error, not a fallback. A provider
may also say which model a server has when the entry names none (`:detect-model`), count tokens
(`:count-tokens`), and that its conversations may not change their tools (`:fixed-tools`). The
choice is carried to every model call: Ask, the page summaries, the UI designer's prompts, the
graph drafter and the Ask engine's delegate. The registry and the dispatch are the framework's
(`co.fwoar.moldable.models`); the program speaks to no model itself.

## The program's own plugins: the model providers

"Then breakdown the current model.clj file into three plugins: local, anthropic and
openrouter" (the author's instruction). What spoke to models was in two places — the OpenAI-style chat
protocol inside the Ask engine (with OpenRouter's particulars as branches of it), and
Anthropic's API in a namespace of its own. They are now three plugins, loaded by the same loader, before the knowledge base's.

**They belong to the framework, and the environment activates them** (the author's instruction: they
"should be included in libs/moldable and activate if the right environment variables are
available (env passed from the entrypoint)"). The files are on the library's classpath
(`libs/moldable/resources/plugins/`), so the framework running by itself has them too, and the
Anthropic SDK is the library's dependency. **Only `anthropic` and `openrouter` are the
framework's; `local` is neither's** — "Don't include local, that's wiki-only" (the author's instruction), and
then, when the program was published as a library, not the program's either: it is a plugin
of the knowledge base that has such a server (the author's instruction). A knowledge base with no
plugin of the kind has no default provider: a `models.json` entry no provider claims has
nothing to speak to it. `co.fwoar.moldable.models/activate!` is given the
environment as a map — by an entry point, which is the only thing that reads the process's
(`wiki.main` through `wiki.env`; `co.fwoar.moldable.run/-main`) — and loads
`anthropic` when `ANTHROPIC_API_KEY` is set and `openrouter` when `OPENROUTER_API_KEY` is; an
empty variable is no key, and a provider active before whose key has gone is dropped. One that
is not active is not loaded at all (the SDK's classes with it), `bin/wiki plugins` says "not
active: ANTHROPIC_API_KEY is not set", and a call for a model at its address is refused with
that reason rather than sent to the default provider as if it were an OpenAI-style server.
So a `models.json` entry for one of them names that variable as its `key_env`.

**A model is chosen before it is asked** (the author's instruction: "anthropic haiku should be the default,
but don't ever run a LLM request without giving the user the opportunity to select a model").
- The framework's own list of models is `co.fwoar.moldable.models/catalog`: Anthropic's (Haiku,
  Sonnet, Opus) when that provider is active, **Haiku the one a picker starts on**; with no
  provider active there is none. (OpenRouter's models are not listed by the framework: an
  application names those it wants, as the wiki's `models.json` does.)
- `models/asker` gives the function that asks a catalogue model, and refuses when no model is
  named or the name is not in the catalogue: nothing falls back to a default on the server.
- In the page, whatever asks shows the choice first. The designer's prompt has the picker
  beside it, and a request it arrives with (`?ask=…`, from "Ask for a UI") now waits in the
  prompt until Ask is pressed instead of being sent at once. A view's **explain** button no
  longer asks on its first press: that puts the models beside it, the default chosen, and the
  button then reads "explain with this model"; the next press asks the one chosen
  (`POST <api>/ui-explain` carries `model`).
- This holds for the wiki too (both are the framework's client). What the wiki asks a model
  outside the page — `bin/wiki ask`, `summaries`, `draft-graph-tx` — takes its model from the
  command line or `models.json`, as before.

**The framework by itself can now ask** (the author's instruction: started with a key there was "no model
to choose"). The engine that has a model answer with designer commands is the library's
(`co.fwoar.moldable.prompt`: `messages`, `parse-commands`, `propose`, `explain`; the helpers
`look`, `amiss` and `prompt` in `co.fwoar.moldable.store`), with prompts of its own
(`libs/moldable/resources/co/fwoar/moldable/prompt.json`, which say nothing of a wiki) and an
account of the graph read from the graph itself (the schema's attribute entities, the kinds and
their sizes). `wiki.ui-prompt` is that engine with the wiki's prompts (`libs/wiki/resources/wiki/ui.json`),
the wiki's account of its graph and the model from `models.json` — what it sends a model is
unchanged. A project served by `co.fwoar.moldable.run` answers `GET /api/models` with the
catalogue, lets the session `ask` when there is a model, and has `POST /api/ui-prompt` and
`/api/ui-explain`, both of which must name their model.

| Plugin | Provider | Speaks for |
|---|---|---|
| `local.clj` | `local` (the default) | an OpenAI-compatible chat server with nothing particular about it: llama.cpp and the like. It asks an unnamed server which model it has and counts tokens with `/tokenize`. |
| `anthropic.clj` | `anthropic` | Anthropic's Messages API, by the official Java SDK (`api_base` `https://api.anthropic.com`, or `anthropic+<url>`): the system prompt marked cacheable; a cache breakpoint the caller puts on a part of a user message kept where it is, and the conversation's end made one when the caller asks (`:cache-tail`); its usage says how much of the prompt the cache gave (`prompt_tokens_details.cached_tokens`) and how much was written to it (`cache_creation_input_tokens`) |
| `openrouter.clj` | `openrouter` | OpenRouter (`api_base` containing `openrouter`): the system prompt marked cacheable, usage and reasoning asked for in the stream |

`local` and `openrouter` are thin: the protocol they share is a helper for plugins,
`co.fwoar.moldable.openai` (`chat-stream` with what a provider adds to the request). A knowledge
base's plugin may not take one of these three names. `bin/wiki plugins` lists them first.

## Rules of loading

- The program's own plugins first, then the knowledge base's files in name order, once per
  knowledge base: by `bin/wiki` before it looks a command
  up, and by the server when it starts (so a REPL's `(go)` has them too).
- A plugin may not replace a command or provider of the program, or of another plugin. Loading a
  plugin again replaces its own registrations.
- A plugin that throws is reported on stderr and skipped, and what it had registered before
  failing is dropped: the program still runs.
- A plugin has the program's whole classpath and no sandbox. It is the operator's code, as trusted
  as the program; a plugin cannot bring a library of its own. Nothing the server accepts from a
  client writes under `plugins/`: edits go to `wiki/` and `annotations/`, uploads to `raw/`.

## A knowledge base's own

What a knowledge base's `plugins/` holds is its own and is listed by `bin/wiki plugins`:
typically a command for a site of the operator's, a provider for model servers on the local
network, a theme of typefaces that cannot be redistributed. A knowledge base describes its own
on a page of its own (this-knowledge-base).

## Not yet extension points

Server routes, graph health checks, extraction formats and federated-wiki fetchers are still fixed
in the program. A plugin cannot bring a library of its own, on either side. The edge mirror
serves no plugins. Embedding models are configured by environment variables, not by providers.

## Sources

- `libs/wiki/src/wiki/plugin.clj`, `libs/wiki/src/wiki/main.clj`, `libs/wiki/src/wiki/anthropic.clj`, `plugins/*.clj`
  (the code described)
- [[facts#f9185601]] (this documentation came with the tool)
