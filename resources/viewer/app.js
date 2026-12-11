/* llm-wiki viewer — the shell: routing, the search box, the editor, and what the
   other scripts share. No build step.

   Nothing is drawn here. Every page is shown by a view built on the UI
   framework (ui/*.edn): drawn by the server into the shell this script runs in,
   adopted and given its behaviour by ui.js (src/wiki/ui/client.cljs, page.cljs).
   What remains is the shell's own: which address shows what, the search box and
   its modes, the model picker, where the edit and refine buttons show, and the
   import of the editor's module (the editor itself is wiki.ui.edit's, in ui.js).

   Namespaces are consistent across wikilinks and URLs:
     /                    index          [[index]]
     /log                 log            [[log]]
     /facts               facts.md
     /graph               Datalog explorer over graph/db.json (graph.js; ?q=&in=&view=)
     /ui, /ui/<name>      moldable UIs: EDN documents in ui/, drawn on the server (ui.js)
     /<ref>               wiki page      [[ref]]
     /wp:<slug>           wikipedia      [[wp:slug]]
     /source:<name>       sources/<name> [[source:name]]
     /raw:<path>          raw/<path>     [[raw:path]] — nested paths; file or directory
     /ann:<id>            annotation link, shown on its annotated page at #ann:<id> */

/* Shared page-global scope (classic scripts, no modules). Borrowed from
   siblings; lent to them. wtf comes from a vendored UMD script. */
/* global NS, WIKI_BASE, wikiPath, showRefineSetupView, showAskView, syncShellModels, drawArticle, initShare, share, shareHome, sessionOperations, anchorQuote, countOccurrenceForSelection, stripFrontmatter, datalogBlockHtml, hydrateDatalogBlocks, takeSsrBlocks, renderGraphPanel, hidePreview, addTypeFacets */
/* exported revalidatedLoad, annotationHref, scrollToFragment, ensureEditor */

const state = {
  idx: null, // catalog.json ({n_docs, docs}; a graph query): titles and structure. Search runs on the server.
  backlinks: {}, // backlinks.json: ref -> [refs that cite it]
  texts: new Map(), // repo-relative path -> raw text
  current: null, // {kind, path, ref} of the view on screen
  searchMode: "hybrid", // "hybrid" (rrf) | "semantic" (embeddings) | "lexical" (bm25)
  emb: null, // {manifest, chunks: Float32Array, dim} once loaded
  editing: null, // {ref, mtime, ctrl} while the CodeMirror editor is open
};

const $ = (sel) => document.querySelector(sel);

function escapeHtml(s) {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

/* ---------------- addresses ---------------- */

/* raw/ paths are structured: encode each segment but keep the slashes routable */
function encodeRawPath(p) {
  return p.split("/").filter(Boolean).map(encodeURIComponent).join("/");
}

function annotationHref(id) {
  const doc = state.idx?.docs?.[`annotations/${id}.md`];
  const pageRef = doc?.pages?.[0];
  return pageRef
    ? `${NS.href(pageRef)}#ann:${encodeURIComponent(id)}`
    : `/ann:${encodeURIComponent(id)}`;
}

/* ---------------- data ---------------- */

async function fetchText(path) {
  if (state.texts.has(path)) {
    return state.texts.get(path);
  }
  const res = await fetch(`/${path}`);
  if (!res.ok) {
    throw new Error(`${res.status} ${path}`);
  }
  const text = await res.text();
  state.texts.set(path, text);
  return text;
}

/* Revalidate-on-use cache for the big just-in-time blobs (search index, embeddings).
   A cheap HEAD (these are served Cache-Control: no-cache, so it carries Last-Modified)
   tells us whether a rebuild happened; we refetch + reparse only when it changed. So an
   open tab picks up build_index / build_embeddings rebuilds with no page reload, and
   unchanged data costs just one tiny request. holder = {lastModified, value, inflight}. */
async function revalidatedLoad(holder, url, parse) {
  if (holder.inflight) {
    return holder.inflight;
  }
  holder.inflight = (async () => {
    let lm = null;
    try {
      lm = (
        await fetch(url, { method: "HEAD", cache: "no-cache" })
      ).headers.get("Last-Modified");
    } catch {} // fall through to a full fetch on the first load / HEAD failure
    if (holder.value != null && (lm === null || holder.lastModified === lm)) {
      return holder.value;
    } // reuse unless we can positively see it changed
    const res = await fetch(url, { cache: "no-cache" });
    if (!res.ok) {
      throw new Error(`${res.status} ${url}`);
    }
    holder.value = await parse(res);
    holder.lastModified = res.headers.get("Last-Modified") || lm;
    return holder.value;
  })().finally(() => {
    holder.inflight = null;
  });
  return holder.inflight;
}

/* Sign in with a capability token handed over in the URL fragment
   (/#cap=<token>). A fragment is never sent to a server or written to its logs;
   the token is traded for an HttpOnly session cookie and then removed from the
   address bar and history. Servers without capabilities answer 404, harmlessly. */
async function adoptCapability() {
  const m = /^#cap=(.+)$/.exec(location.hash);
  if (!m) {
    return;
  }
  history.replaceState(null, "", location.pathname + location.search);
  try {
    await fetch("/api/session", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ token: decodeURIComponent(m[1]) }),
    });
  } catch (_e) {}
}

async function boot() {
  // the server prerendered this page's ```datalog blocks into the article:
  // keep them for the first render to adopt instead of querying again
  takeSsrBlocks($("#article"));
  await adoptCapability();
  // what this session may do decides whether pages offer sharing, and Ask
  share.ready = initShare();
  // (the commands that need an operation this session lacks are not enabled:
  // their gadgets — ask, refine, share, edit — are then not there)
  share.ready.then(() => sessionOperations(share.ops));
  // Boot loads only the small companions — catalog.json (titles/structure),
  // backlinks.json (the "cited by" map), and namespaces.json (NS.registry;
  // shared with the server). Search and graph queries go to the server
  // (/api/search, /api/graph); every page's text is fetched on navigation.
  [state.idx, state.backlinks] = await Promise.all([
    fetch("/catalog.json").then((r) => r.json()),
    fetch("/backlinks.json")
      .then((r) => r.json())
      .catch(() => ({})),
    NS.init(),
  ]);
  // Which address shows what is the router's (ui.js, co.fwoar.moldable.route: the table the
  // shell's :router component draws). Before another view shows, the shell tidies.
  window.addEventListener("wiki:navigate", () => {
    if (state.editing) {
      state.editing.ctrl.destroy();
      state.editing = null;
    } // leave the editor on any nav
    setCatalogOpen(false); // collapse the mobile catalog after navigating
    // a moldable UI takes the whole width: no heading index or note margin beside it
    const path = wikiPath(decodeURIComponent(location.pathname));
    document.body.classList.toggle("is-ui", path.startsWith("/ui/"));
    if ($("#search").value.trim()) {
      $("#search").value = "";
    }
  });
  syncShellModels();
  route();
}

/* Scroll a same-document fragment into view and reflect it in the URL
   without spamming history — the TOC's own click handler and onLinkClick's
   generic same-document case (footnote refs/backrefs, heading permalinks)
   both do exactly this instead of a full route() re-render. Instant, not
   smooth: scrollIntoView's smooth behavior is silently dropped once the
   click's default is prevented, which is why a "smooth" scroll here would
   appear to do nothing. Returns whether the target id was found. */
function scrollToFragment(id) {
  const el = document.getElementById(id);
  if (!el) {
    return false;
  }
  el.scrollIntoView({ block: "start" });
  history.replaceState(
    null,
    "",
    location.pathname + location.search + "#" + id,
  );
  return true;
}

/* Single source of truth for "the page loaded (or was reloaded) with a
   #fragment in the URL — scroll to it." Every view's content is fetched and
   rendered asynchronously after route() dispatches, so the browser's native
   one-shot on-load fragment scroll fires before the target element exists;
   each view calls this once its DOM is in place. #ann:<id> deep links are
   handled separately by the page's notes (wiki.ui.page), which flash both a
   mark and its margin card, not just scroll to one element.
   `toId` maps the raw hash to the target element's id (default: identity —
   the hash *is* the id, as for headings/footnotes); `opts` are passed to
   scrollIntoView; `shouldFlash` additionally pulses the element. */
function scrollToLocationHash(
  toId = (id) => id,
  opts = { block: "start" },
  shouldFlash = false,
) {
  if (location.hash.length < 2 || location.hash.startsWith("#ann:")) {
    return;
  }
  const el = document.getElementById(
    toId(decodeURIComponent(location.hash.slice(1))),
  );
  if (!el) {
    return;
  }
  el.scrollIntoView(opts);
  if (shouldFlash) {
    flash(el);
  }
}

/* ---------------- sidebar catalog ---------------- */

/* mobile: the catalog collapses behind a toggle in the top bar */
function setCatalogOpen(open) {
  const stacks = $(".stacks");
  const btn = $("#catalog-toggle");
  if (!stacks || !btn) {
    return;
  }
  stacks.classList.toggle("catalog-open", open);
  btn.setAttribute("aria-expanded", open ? "true" : "false");
  btn.textContent = (open ? "▾ " : "▸ ") + "browse catalog";
}

/* ---------------- routing & views ---------------- */

/* ---------------- page editing (CodeMirror; see editor.js, wiki.ui.edit) ---------------- */

const filePathForRef = (ref) => {
  const { ns, rest } = NS.parse(ref);
  return ns.filePath(rest);
};

/* CodeMirror is heavy (editor.js + ~19 /vendor/cm/* modules via the import map) and
   rarely used, so it is loaded on demand the first time a page is edited rather than on
   every page view. editor.js installs window.WikiEditor as a side effect. Opening the
   editor, saving and leaving it are wiki.ui.edit's (ui.js); this is the one thing of
   it left here — a module is imported by a script that is one itself or by import(). */
let _editorPromise = null;
function ensureEditor() {
  if (!_editorPromise) {
    _editorPromise = import("/editor.js").catch((e) => {
      _editorPromise = null;
      throw e;
    });
  }
  return _editorPromise;
}

/* ---------------- annotations ---------------- */

function flash(el) {
  el.classList.remove("flash");
  void el.offsetWidth;
  el.classList.add("flash");
}

/* ---------------- search (answered by the server) ---------------- */

/* ---------------- ask (the read-only Query operation) ---------------- */

/* The review-tier models (deeper handoff targets), available ones first. */
function refineTargets() {
  return (state.models?.models || []).filter((m) => m.available);
}

/* Pick a handoff target: a deeper "review" model, else any available model,
   preferring one that isn't `excludeId` (the model that produced the draft). */
function defaultRefineTarget(excludeId) {
  const t = refineTargets();
  return (
    (
      t.find((m) => m.role === "review" && m.id !== excludeId) ||
      t.find((m) => m.id !== excludeId) ||
      t[0] ||
      {}
    ).id || ""
  );
}

/* Clicking ⟳ refine asks which model and what to attend to — in a sheet, by the
   view that accepts the refine-page command (co.fwoar.moldable.client) — before anything
   runs; accepting hands off via runPageRefine. */
function showRefineSetup(ref) {
  showRefineSetupView(ref);
}

/* Run the chosen refine: hand the page's current text to `opts.model` as a draft to
   ground & improve against the wiki (review/handoff mode). Mirrors
   `ask.py --draft <ref>`. The streamed result can be filed back over the page. */
async function runPageRefine(ref, opts = {}) {
  const path = filePathForRef(ref);
  let draft;
  try {
    draft = state.texts.get(path) ?? (await fetchText(path));
  } catch {
    return; // page vanished; nothing to refine
  }
  askQuestion(`Rewrite and improve the wiki page [[${ref}]]`, {
    model: opts.model || defaultRefineTarget(""),
    instruction: opts.instruction || "",
    draft,
    draftRef: ref,
    priorLabel: ref, // the page itself is the "prior author" (shown in the chain)
    chain: [ref],
  });
}

/* A question's answer is drawn by the Ask view's components (ui/ask.edn,
   wiki.ui.ask): the stream, the toolbar, refining and filing the answer.
   opts: {model, draft, draftRef, priorModel, priorLabel, instruction, chain} —
   draft set means review/handoff mode (a deeper model grounds and improves the
   draft); draftRef names the wiki page the draft *is*. */
function askQuestion(q, opts = {}) {
  showAskView(q, opts);
}

/* ---------------- search modes ---------------- */

boot();
