/* llm-wiki viewer — the shell: routing, the search box, the editor, and what the
   other scripts share. No build step.

   Nothing is drawn here. Every page is shown by a view built on the UI
   framework (ui/*.edn): drawn by the server into the shell this script runs in,
   adopted and given its behaviour by ui.js (src/wiki/ui/client.cljs, page.cljs).
   What remains is the shell's own: which address shows what, the search box and
   its modes, the model picker, the edit and refine buttons and the editor, and
   the federated wikis' wikitext, which is parsed in the browser (wtf_wikipedia).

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
/* global NS, WIKI_BASE, wikiPath, showPage, showSearchView, showAskView, showRefineSetupView, initShare, share, shareHome, updateShareButton, sessionMay, anchorQuote, countOccurrenceForSelection, stripFrontmatter, datalogBlockHtml, hydrateDatalogBlocks, takeSsrBlocks, showUi, renderGraphPanel, hidePreview, addTypeFacets */
/* exported revalidatedLoad, annotationHref, scrollToFragment, showLost */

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

/* ---------------- wikitext (wp: pages) ---------------- */

const SKIP_SECTIONS =
  /^(references|external links|further reading|see also|notes|bibliography|sources|citations)$/i;

/* Resolve a MediaWiki link target to a federated-wiki slug, relative to the
   current page. Handles subpage syntax: [[/Child]] -> currentSlug/Child;
   [[../Sibling]] -> drop trailing segment(s) then append. Spaces -> underscores;
   slashes are real (subpage separators). */
function resolveFedTitle(target, currentSlug) {
  let t = target.trim();
  if (
    t.startsWith("/")
  ) // subpage of current (LM may write "/ L1" with a space)
  {
    return `${currentSlug}/${t.slice(1).trim().replace(/ /g, "_")}`;
  }
  if (t.startsWith("../")) {
    const parts = currentSlug.split("/");
    while (t.startsWith("../")) {
      parts.pop();
      t = t.slice(3);
    }
    t = t.trim();
    return parts
      .concat(t ? [t.replace(/ /g, "_")] : [])
      .filter(Boolean)
      .join("/");
  }
  return t.replace(/ /g, "_");
}

function wtfSentenceHtml(sentence, nsName, slug) {
  let html = escapeHtml(sentence.text());
  for (const link of sentence.links() || []) {
    const display =
      (link.text && link.text()) || (link.page && link.page()) || "";
    if (!display) {
      continue;
    }
    const esc = escapeHtml(display);
    const at = html.indexOf(esc);
    if (at === -1) {
      continue;
    }
    let a;
    if (link.type && link.type() === "external") {
      const site = (link.site && link.site()) || "";
      if (!site) {
        continue;
      }
      a = `<a class="ext" href="${escapeHtml(site)}" target="_blank" rel="noopener">${esc}</a>`;
    } else {
      const page = (link.page && link.page()) || "";
      if (!page) {
        continue;
      }
      // Internal link: keep it inside the *same* federated wiki, resolving
      // subpage syntax; encodeRawPath preserves the "/" subpage separators.
      const href = `/${nsName}:` + encodeRawPath(resolveFedTitle(page, slug));
      a = `<a class="wl" href="${href}">${esc}</a>`;
    }
    html = html.slice(0, at) + a + html.slice(at + esc.length);
  }
  return html;
}

/* wtf_wikipedia (145 KB) is only needed to render federated-wiki pages, so it is
   injected on demand the first time one is viewed rather than eagerly at boot. */
let _wtfPromise = null;
function ensureWtf() {
  if (!_wtfPromise) {
    _wtfPromise = new Promise((resolve, reject) => {
      if (window.wtf) {
        return resolve();
      }
      const s = document.createElement("script");
      s.src = WIKI_BASE + "/vendor/wtf_wikipedia.min.js";
      s.onload = () => resolve();
      s.onerror = () => {
        _wtfPromise = null;
        reject(new Error("wtf_wikipedia failed to load"));
      };
      document.head.appendChild(s);
    });
  }
  return _wtfPromise;
}

async function renderWikitext(wikitext, nsName, slug) {
  await ensureWtf();
  const doc = wtf(wikitext);
  const out = [];
  for (const section of doc.sections()) {
    const title = section.title();
    if (title && SKIP_SECTIONS.test(title.trim())) {
      continue;
    }
    if (title) {
      const depth = typeof section.depth === "function" ? section.depth() : 0;
      const lvl = Math.max(2, Math.min(2 + depth, 6));
      out.push(`<h${lvl}>${escapeHtml(title)}</h${lvl}>`);
    }
    for (const p of section.paragraphs()) {
      const sentences = p.sentences();
      if (!sentences.length) {
        continue;
      }
      const html = sentences
        .map((s) => wtfSentenceHtml(s, nsName, slug))
        .join(" ")
        .trim();
      if (html) {
        out.push(`<p>${html}</p>`);
      }
    }
    for (const list of section.lists()) {
      const items = list
        .lines()
        .map((s) => `<li>${wtfSentenceHtml(s, nsName, slug)}</li>`)
        .join("");
      if (items) {
        out.push(`<ul>${items}</ul>`);
      }
    }
  }
  return out.join("\n");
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
  share.ready.then(updateAskAccess);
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
  fetchText("index.md").catch(() => null); // a link card reads a page's summary from it (preview.js)
  $("#stats").textContent = `${state.idx.n_docs} docs · bm25 + embeddings`;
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
  // (the search box, the ways to look and the catalog's toggle name commands: search,
  // ask, search-mode, toggle-catalog)
  setupAskModels();
  // (the top bar's buttons name commands: edit-current, refine-current, share-current)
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

function setArticle(html) {
  hidePreview(); // never let a link preview outlive the view it came from
  // what a page's components asked of the script goes with the page
  $("#page-behaviours").innerHTML = "";
  const art = $("#article");
  art.classList.remove("reveal");
  void art.offsetWidth; // restart entrance animation
  art.innerHTML = html;
  art.classList.add("reveal");
  // the rail, the notes, the panel and what links here belong to a page: its view
  // fills them (co.fwoar.moldable.client), and any other view shows without them
  for (const id of ["margin-notes", "graph-panel", "backlinks", "toc", "ann-index"]) {
    $("#" + id).innerHTML = "";
  }
  $("#toc").hidden = true;
  $("#ann-index").hidden = true;
  window.scrollTo({ top: 0 });
  updateEditButton();
  updateRefineButton();
  updateShareButton();
}

/* ---------------- page editing (CodeMirror; see editor.js) ---------------- */

/* The ref editable in the current view, or null. Wiki pages, source
   extractions, and text/markdown raw files are editable; wp:/ann:/specials,
   directories, and binary/iframe raw (pdf/html/images) are not. */
function editableRef() {
  const c = state.current;
  if (!c || state.editing) {
    return null;
  }
  if (c.kind === "page") {
    return c.ref;
  } // wiki/<ref>.md
  if (c.kind === "source") {
    return `source:${c.rest}`;
  } // .md and .txt both edit as text
  if (c.kind === "raw") {
    const last = (c.rest || "").split("/").pop() || "";
    const ext = (last.match(/\.([A-Za-z0-9]+)$/)?.[1] || "").toLowerCase();
    const binary = [
      "pdf",
      "html",
      "htm",
      "png",
      "jpg",
      "jpeg",
      "gif",
      "webp",
      "svg",
    ];
    if (!ext || binary.includes(ext)) {
      return null;
    }
    return `raw:${c.rest}`;
  }
  return null;
}

function updateEditButton() {
  const btn = $("#edit-btn");
  if (!btn) {
    return;
  }
  const ref = editableRef();
  if (ref) {
    btn.dataset.ref = ref;
    btn.hidden = false;
  } else {
    delete btn.dataset.ref;
    btn.hidden = true;
  }
}

/* Refine is offered only on a curated wiki page (review/handoff grounds & improves
   a wiki draft — it makes no sense for raw sources, federated caches, or specials),
   and only when a model is available to hand it to. */
function updateRefineButton() {
  const btn = $("#refine-btn");
  if (!btn) {
    return;
  }
  const c = state.current;
  const ok =
    c &&
    !state.editing &&
    c.kind === "page" &&
    c.ref &&
    sessionMay("ask") &&
    refineTargets().length;
  if (ok) {
    btn.dataset.ref = c.ref;
    btn.hidden = false;
  } else {
    delete btn.dataset.ref;
    btn.hidden = true;
  }
}

const filePathForRef = (ref) => {
  const { ns, rest } = NS.parse(ref);
  return ns.filePath(rest);
};

/* CodeMirror is heavy (editor.js + ~19 /vendor/cm/* modules via the import map) and
   rarely used, so it is loaded on demand the first time a page is edited rather than on
   every page view. editor.js installs window.WikiEditor as a side effect. */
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

async function enterEdit(ref) {
  try {
    await ensureEditor();
  } catch {
    alert("the editor failed to load");
    return;
  }
  let data, res;
  try {
    res = await fetch(`/api/page-src?ref=${encodeURIComponent(ref)}`);
    data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || `HTTP ${res.status}`);
    }
  } catch (e) {
    alert("could not open the editor: " + e.message);
    return;
  }
  $("#edit-btn").hidden = true;
  // no notes, heading index or note index over the raw-source editor
  for (const id of ["margin-notes", "backlinks", "toc", "ann-index"]) {
    $("#" + id).innerHTML = "";
  }
  $("#toc").hidden = true;
  $("#ann-index").hidden = true;
  const art = $("#article");
  art.classList.remove("reveal");
  art.innerHTML = `<div class="editor-bar">
       <span class="editor-where mono">editing ${escapeHtml(ref)}</span>
       <span class="editor-msg" id="editor-msg"></span>
       <span class="editor-actions">
         <button id="editor-cancel">discard</button>
         <button id="editor-save">save ⌘S</button>
       </span>
     </div>
     <div id="editor-mount" class="editor-mount"></div>`;
  const ctrl = window.WikiEditor.open({
    mount: $("#editor-mount"),
    doc: data.text,
    onSave: saveEdit,
    onCancel: cancelEdit,
  });
  state.editing = {
    ref,
    mtime: data.mtime,
    ctrl,
    materialized: data.materialized || [],
  };
  $("#editor-save").addEventListener("click", saveEdit);
  $("#editor-cancel").addEventListener("click", cancelEdit);
}

async function saveEdit() {
  const ed = state.editing;
  if (!ed) {
    return;
  }
  const msg = $("#editor-msg");
  msg.textContent = "saving…";
  msg.className = "editor-msg";
  const newText = ed.ctrl.getValue();
  let out, res;
  try {
    res = await fetch("/api/save-page", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        ref: ed.ref,
        text: newText,
        base_mtime: ed.mtime,
        materialized: ed.materialized,
      }),
    });
    out = await res.json();
  } catch (e) {
    msg.textContent = "save failed: " + e.message;
    msg.className = "editor-msg err";
    return;
  }
  if (!res.ok) {
    msg.textContent = out.error || `save failed (${res.status})`;
    msg.className = "editor-msg err";
    return;
  }
  ed.ctrl.destroy();
  state.editing = null;
  state.texts.set(filePathForRef(ed.ref), newText); // re-render reads from cache
  try {
    // refresh boot companions so titles/backlinks reflect the edit (best-effort);
    // search runs on the server, which rebuilds its index after the save.
    [state.idx, state.backlinks] = await Promise.all([
      fetch("/catalog.json").then((r) => r.json()),
      fetch("/backlinks.json").then((r) => r.json()),
    ]);
  } catch {}
  route();
  if ((out.warnings || []).length) {
    setTimeout(
      () => alert("Saved — with warnings:\n\n• " + out.warnings.join("\n\n• ")),
      30,
    );
  }
}

function cancelEdit() {
  if (state.editing) {
    state.editing.ctrl.destroy();
    state.editing = null;
  }
  route(); // re-render the original (unchanged cache)
}

function showLost(what) {
  state.current = { kind: "lost" };
  $("#kicker").textContent = "not on the shelf";
  setArticle(
    `<div class="lost">No card found for <code>${escapeHtml(what)}</code>.</div>`,
  );
  $("#backlinks").innerHTML = "";
}

/* A wiki page is shown by the hand-written view below. The page view built on the
   UI framework (ui/page.edn, shown by ui.js showPage) is a preview, asked for with
   ?view=page: it does not yet look and behave as this view does, nor arrive whole in
   the server's first render, and until it does both it is not the default. */
/* Pages are shown by the views built on the UI framework (ui/page.edn and the
   rest). A tab opened with ?view=classic on an address shows them by the
   hand-written code below instead (the links followed from there too) until it
   is reloaded without. A share link shows them by their views too: each page's
   own address serves it drawn, which is what the share's mirror keeps. */
/* ---------------- annotations ---------------- */

function flash(el) {
  el.classList.remove("flash");
  void el.offsetWidth;
  el.classList.add("flash");
}

/* ---------------- search (answered by the server) ---------------- */

/* ---------------- ask (the read-only Query operation) ---------------- */

/* Ask is offered only to a session allowed the `ask` operation: a shared view and
   a read-only visitor get search alone — no model picker, no "↵ to ask" hint, no
   refine button, and Enter does not start a Query. The server refuses them
   anyway; this keeps the viewer from offering what would fail. */
function updateAskAccess() {
  const ok = sessionMay("ask");
  document.querySelectorAll(".ask-only").forEach((el) => {
    el.hidden = !ok;
  });
  updateRefineButton();
}

/* Load the model registry (/api/models) into the sidebar picker. Availability and
   labels come from models.json; the chosen id is remembered in localStorage. */
async function setupAskModels() {
  const sel = $("#ask-model");
  if (!sel) {
    return;
  }
  try {
    state.models = await (await fetch("/api/models")).json();
  } catch {
    state.models = { default: "", models: [] };
  }
  const saved = localStorage.getItem("ask-model");
  sel.innerHTML = "";
  for (const m of state.models.models) {
    const opt = document.createElement("option");
    opt.value = m.id;
    opt.textContent = m.available ? m.label : `${m.label} (set API key)`;
    opt.disabled = !m.available;
    if (m.note) {
      opt.title = m.note;
    }
    sel.appendChild(opt);
  }
  const pick =
    (saved &&
      state.models.models.some((m) => m.id === saved && m.available) &&
      saved) ||
    state.models.default ||
    (state.models.models.find((m) => m.available) || {}).id ||
    "";
  if (pick) {
    sel.value = pick;
  }
  sel.addEventListener("change", () =>
    localStorage.setItem("ask-model", sel.value),
  );
  updateRefineButton(); // models may have loaded after the first render; reveal refine now
}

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
