/* Graph store views — the /graph Datalog explorer (table + force-graph views)
   and live ```datalog blocks inside pages. (A page's "in the graph" panel and
   the search results' type facets are the UI framework's now.)

   Data: the graph store (see the [[graph-store]] wiki page), queried on the
   server: GET /api/graph?fn=NAME&args=[JSON...] runs one of wiki.web/graph-call's
   functions — meta / q / execute / pull / describe / relations / queryInputs /
   checks — over graph/db.json (in a share, over the snapshot cut down to the
   shared pages), with the caller's read authority. Results are plain JSON with
   attributes spelled ":ns/name"; entities are their ids in the current snapshot.
   Queries are ordinary Datalog with keyword attributes, and may call
   `wiki/search` (BM25 over the pages the session may read).

   Query results are drawn on the server too (fn=render, wiki.views): a table,
   timeline, tree or force graph as HTML/SVG that reads without JavaScript. A
   page's ```datalog blocks arrive prerendered in the article on a direct hit
   (adopted on first load, never re-queried); on in-app navigation and in the
   explorer the same HTML is fetched. This file only hydrates it: re-sorting a
   table (by asking again, sorted), entity clicks, and dragging / panning /
   zooming a graph from the server's layout with d3-force (vendor/d3/*, loaded on
   demand). The explorer's entity overview and health list are still built here,
   from entities described in one batched call (ensureInfo). */

/* global WIKI_BASE, $, state, escapeHtml, NS, drawArticle, markActive, revalidatedLoad */
/* exported showGraph, hydrateView, renderInto, hydrateDatalogBlocks, takeSsrBlocks */

function loadScriptOnce(src) {
  loadScriptOnce.cache = loadScriptOnce.cache || new Map();
  if (!loadScriptOnce.cache.has(src)) {
    loadScriptOnce.cache.set(
      src,
      new Promise((resolve, reject) => {
        const s = document.createElement("script");
        s.src = WIKI_BASE + src; // inside a share, under its prefix
        s.onload = resolve;
        s.onerror = () => {
          loadScriptOnce.cache.delete(src);
          reject(new Error(`${src} failed to load`));
        };
        document.head.appendChild(s);
      }),
    );
  }
  return loadScriptOnce.cache.get(src);
}

async function ensureD3() {
  for (const m of ["d3-dispatch", "d3-quadtree", "d3-timer", "d3-force"]) {
    await loadScriptOnce(`/vendor/d3/${m}.min.js`);
  }
}

/* One of the server's graph functions -> its result (throws with the server's
   message on a query error or refusal). */
async function gcall(fn, ...args) {
  const p = new URLSearchParams({ fn, args: JSON.stringify(args) });
  const res = await fetch(`/api/graph?${p}`);
  const out = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new Error(out.error || `${res.status} /api/graph`);
  }
  return out.result;
}

const _graphHolder = { lastModified: null, value: null, inflight: null };
/* The snapshot's metadata — stats, schema, presets and the ref -> entity id map —
   revalidated by its Last-Modified, so a rebuild shows up without a reload (and
   drops the entity descriptions cached for the old snapshot's ids). */
async function ensureGraph() {
  const meta = await revalidatedLoad(
    _graphHolder,
    "/api/graph?fn=meta",
    async (r) => (await r.json()).result,
  );
  if (!state.graph || state.graph.meta !== meta) {
    state.graph = {
      meta,
      built: meta.built,
      stats: meta.stats,
      schema: meta.schema,
      presets: meta.presets,
      refIndex: new Map(meta.refs),
      info: new Map(),
    };
  }
  return state.graph;
}

/* Describe (in batches) every entity id not yet described. */
async function ensureInfo(g, eids) {
  const missing = [...new Set(eids)].filter(
    (e) => typeof e === "number" && !g.info.has(e),
  );
  for (let i = 0; i < missing.length; i += 400) {
    const got = await gcall("describe", missing.slice(i, i + 400));
    for (const [k, v] of Object.entries(got)) {
      g.info.set(Number(k), v);
    }
  }
}

/* ---------------- query execution & cell rendering ---------------- */

function entityInfo(g, eid) {
  return g.info.get(eid) || { eid, title: `#${eid}` };
}

function entityLink(g, eid) {
  const e = entityInfo(g, eid);
  if (!e.ref) {
    return `<span class="g-ent mono" data-eid="${eid}" title="entity ${eid}">${escapeHtml(e.title)}</span>`;
  }
  const missing = e.exists ? "" : " missing";
  return `<a class="wl g-ent${missing}" data-eid="${eid}" href="${NS.href(e.ref)}" title="${escapeHtml(e.ref)}"><span class="g-ns g-ns-${escapeHtml(e.ns || "x")}">${escapeHtml(e.ns || "")}</span>${escapeHtml(e.title)}</a>`;
}

/* Clicks that should keep ordinary link behaviour (new tab, open the page). */
function isModifiedClick(ev) {
  return ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey || ev.button > 0;
}

/* Overview of one entity for the explorer: every attribute it has (refs as
   entity links, so the overview can be walked entity to entity), then the
   entities that point at it, grouped by attribute. */
function entityValueHtml(g, attr, v) {
  const isRef = (g.schema[attr] || {})[":db/valueType"] === ":db.type/ref";
  const vals = [].concat(v);
  if (isRef) {
    return relChips(
      g,
      vals.map((x) => (x && typeof x === "object" ? x[":db/id"] : x)),
    );
  }
  return vals
    .map((x) =>
      typeof x === "object" && x !== null
        ? `<pre class="g-json">${escapeHtml(JSON.stringify(x))}</pre>`
        : `<span class="g-val">${escapeHtml(String(x))}</span>`,
    )
    .join("");
}

async function renderEntityOverview(box, g, eid) {
  const { schema } = g;
  const refAttrs = Object.entries(schema)
    .filter(([, s]) => s[":db/valueType"] === ":db.type/ref")
    .map(([a]) => a);
  const [pulled, incomingRows] = await Promise.all([
    gcall("pull", eid),
    gcall(
      "q",
      "[:find ?a ?x :in $ ?e [?a ...] :where [?x ?a ?e]]",
      eid,
      refAttrs,
    ),
  ]);
  const p = pulled || {};
  const refVals = refAttrs
    .filter((a) => a in p)
    .flatMap((a) => [].concat(p[a]))
    .map((x) => (x && typeof x === "object" ? x[":db/id"] : x));
  await ensureInfo(g, [eid, ...refVals, ...incomingRows.map(([, x]) => x)]);
  const e = entityInfo(g, eid);
  const attrRow = (a, v) => {
    const s = schema[a] || {};
    const layer = s[":graph/layer"];
    return `<dt><code class="g-attr" title="${escapeHtml(s[":graph/doc"] || "")}">${escapeHtml(a)}</code>${layer ? ` <span class="g-layer g-layer-${escapeHtml(layer)}">${escapeHtml(layer)}</span>` : ""}</dt><dd>${entityValueHtml(g, a, v)}</dd>`;
  };
  // LLM-layer judgments first, then the pipeline's facts; alphabetical within.
  const rank = (a) =>
    ({ llm: 0, meta: 1, pipeline: 2 })[(schema[a] || {})[":graph/layer"]] ?? 3;
  const own = Object.keys(p)
    .filter((a) => a !== ":db/id" && !(schema[a] || {})[":graph/sensitive"])
    .sort((a, b) => rank(a) - rank(b) || a.localeCompare(b));
  const incoming = new Map();
  for (const [a, x] of incomingRows) {
    if (!incoming.has(a)) {
      incoming.set(a, []);
    }
    incoming.get(a).push(x);
  }
  const inRows = [...incoming]
    .sort((x, y) => x[0].localeCompare(y[0]))
    .map(([a, xs]) => {
      const label = (schema[a] || {})[":graph/inverse"] || `← ${a}`;
      return `<dt><span class="g-inv">${escapeHtml(label)}</span> <code class="g-attr">${escapeHtml(a)}</code> <span class="g-count">${xs.length}</span></dt><dd>${relChips(g, xs)}</dd>`;
    });
  const pageLink =
    e.ref && e.exists
      ? `<a class="dl-open mono" href="${NS.href(e.ref)}">open page →</a>`
      : "";
  box.hidden = false;
  box.innerHTML =
    `<div class="g-entity-head">` +
    `<span class="g-ns g-ns-${escapeHtml(e.ns || "x")}">${escapeHtml(e.ns || "")}</span>` +
    `<strong class="g-entity-title">${escapeHtml(e.title)}</strong>` +
    `<span class="g-entity-id mono">${e.ref ? escapeHtml(e.ref) + " · " : ""}#${eid}</span>` +
    pageLink +
    `<button class="g-entity-close doc-btn" aria-label="Close overview">✕</button>` +
    `</div>` +
    (own.length
      ? `<dl class="gp-rels g-entity-attrs">${own.map((a) => attrRow(a, p[a])).join("")}</dl>`
      : `<p class="g-empty">No attributes.</p>`) +
    (inRows.length
      ? `<div class="bl-label">referenced by</div><dl class="gp-rels g-entity-attrs">${inRows.join("")}</dl>`
      : "");
  box.querySelector(".g-entity-close").addEventListener("click", (ev) => {
    ev.stopPropagation();
    box.hidden = true;
    box.innerHTML = "";
    box.dispatchEvent(new Event("g-entity-close"));
  });
  box.scrollIntoView({ block: "nearest", behavior: "smooth" });
}

/* ---------------- hydrating server-rendered views ---------------- */

/* Draw a query on the server into `box` and hydrate it -> {status, sim}.
   `q` = {src, inputs, view, opts}; opts as wiki.web's render takes them. */
async function renderInto(box, q, handlers = {}) {
  const r = await gcall("render", q.src, q.inputs || [], q.view, q.opts || {});
  box.innerHTML = r.html;
  const sim = await hydrateView(box, { ...q, inputs: r.inputs }, handlers);
  return { ...r, sim };
}

/* Make a server-rendered view interactive: a table re-sorts by asking for itself
   again, sorted; a force graph gets d3-force drag / pan / zoom from the server's
   positions. Entity links are ordinary links (or open the explorer's overview,
   through its own delegated click handler). -> the simulation, if any. */
async function hydrateView(box, q, handlers = {}) {
  const table = box.querySelector(":scope > table.g-table");
  if (table) {
    table.querySelectorAll("th").forEach((th) =>
      th.addEventListener("click", async () => {
        const col = Number(th.dataset.col);
        // the sorted column toggles; another column starts ascending
        const desc = th.classList.contains("asc");
        try {
          await renderInto(
            box,
            {
              ...q,
              view: "table",
              opts: { ...(q.opts || {}), sort: col, desc },
            },
            handlers,
          );
        } catch (e) {
          box.insertAdjacentHTML(
            "beforeend",
            `<p class="g-err mono">${escapeHtml(e.message)}</p>`,
          );
        }
      }),
    );
  }
  return box.querySelector(":scope > svg.g-svg")
    ? hydrateForceGraph(box, handlers)
    : null;
}

async function hydrateForceGraph(box, handlers = {}) {
  const svg = box.querySelector(":scope > svg.g-svg");
  await ensureD3();
  const W = Number(svg.dataset.w) || 720;
  const H = Number(svg.dataset.h) || 420;
  const view = svg.querySelector(":scope > g");
  const tip = box.querySelector(":scope > .g-tip");
  const nodeEls = [...view.querySelectorAll(":scope > .g-node")];
  const linkEls = [...view.querySelectorAll(":scope > .g-link")];
  const nodes = nodeEls.map((el) => {
    const m = /translate\(([^,]+),([^)]+)\)/.exec(el.getAttribute("transform"));
    const a = el.querySelector("a");
    return {
      id: Number(el.dataset.eid),
      r: Number(el.dataset.r) || 4,
      x: Number(m[1]),
      y: Number(m[2]),
      title: (el.querySelector("title") || {}).textContent || "",
      href: a ? a.getAttribute("href") : null,
    };
  });
  const edges = linkEls.map((l) => ({
    source: Number(l.dataset.s),
    target: Number(l.dataset.t),
  }));
  // the server's settled layout, with the same forces, at rest until a drag
  const sim = d3
    .forceSimulation(nodes)
    .force(
      "link",
      d3
        .forceLink(edges)
        .distance(Number(svg.dataset.distance) || 70)
        .strength(0.4),
    )
    .force(
      "charge",
      d3.forceManyBody().strength(nodes.length > 150 ? -60 : -160),
    )
    .force("center", d3.forceCenter(W / 2, H / 2))
    .force("x", d3.forceX(W / 2).strength(0.04))
    .force("y", d3.forceY(H / 2).strength(0.06))
    .force(
      "collide",
      d3.forceCollide().radius((n) => n.r + 2),
    )
    .alpha(0)
    .stop();
  sim.on("tick", () => {
    edges.forEach((e, i) => {
      const dx = e.target.x - e.source.x;
      const dy = e.target.y - e.source.y;
      const len = Math.hypot(dx, dy) || 1;
      const r = e.target.r + 1;
      linkEls[i].setAttribute("x1", e.source.x);
      linkEls[i].setAttribute("y1", e.source.y);
      linkEls[i].setAttribute("x2", e.target.x - (dx / len) * r);
      linkEls[i].setAttribute("y2", e.target.y - (dy / len) * r);
    });
    nodes.forEach((n, i) =>
      nodeEls[i].setAttribute("transform", `translate(${n.x},${n.y})`),
    );
  });

  // the node links are for readers without JavaScript; here a click is a
  // pointer gesture (below), never the link's own navigation
  svg.addEventListener("click", (ev) => {
    if (ev.target.closest(".g-node")) {
      ev.preventDefault();
      ev.stopPropagation();
    }
  });
  let tf = { x: 0, y: 0, k: 1 };
  const applyTf = () =>
    view.setAttribute("transform", `translate(${tf.x},${tf.y}) scale(${tf.k})`);
  const toSvg = (ev) => {
    const r = svg.getBoundingClientRect();
    return {
      x: ((ev.clientX - r.left) * W) / r.width,
      y: ((ev.clientY - r.top) * H) / r.height,
    };
  };
  svg.addEventListener(
    "wheel",
    (ev) => {
      ev.preventDefault();
      const p = toSvg(ev);
      const k = Math.max(
        0.2,
        Math.min(5, tf.k * Math.exp(-ev.deltaY * 0.0015)),
      );
      tf = {
        k,
        x: p.x - ((p.x - tf.x) * k) / tf.k,
        y: p.y - ((p.y - tf.y) * k) / tf.k,
      };
      applyTf();
    },
    { passive: false },
  );
  let drag = null;
  svg.addEventListener("pointerdown", (ev) => {
    const grp = ev.target.closest(".g-node");
    const p = toSvg(ev);
    if (grp) {
      const n = nodes[nodeEls.indexOf(grp)];
      drag = { node: n, moved: false };
      n.fx = n.x;
      n.fy = n.y;
    } else {
      drag = { pan: true, x0: p.x - tf.x, y0: p.y - tf.y };
    }
    svg.setPointerCapture(ev.pointerId);
  });
  svg.addEventListener("pointermove", (ev) => {
    const p = toSvg(ev);
    if (drag && drag.node) {
      if (!drag.moved) {
        drag.moved = true;
        sim.alphaTarget(0.3).restart();
      }
      drag.node.fx = (p.x - tf.x) / tf.k;
      drag.node.fy = (p.y - tf.y) / tf.k;
    } else if (drag && drag.pan) {
      tf.x = p.x - drag.x0;
      tf.y = p.y - drag.y0;
      applyTf();
    } else if (tip) {
      const grp = ev.target.closest(".g-node");
      if (grp) {
        tip.hidden = false;
        tip.textContent = nodes[nodeEls.indexOf(grp)].title;
        const r = box.getBoundingClientRect();
        tip.style.left = `${ev.clientX - r.left + 12}px`;
        tip.style.top = `${ev.clientY - r.top + 12}px`;
      } else {
        tip.hidden = true;
      }
    }
  });
  svg.addEventListener("pointerup", (ev) => {
    if (drag && drag.node) {
      const n = drag.node;
      sim.alphaTarget(0);
      const allowNodeClick =
        !isModifiedClick(ev) ||
        (handlers.allowAlt && ev.altKey && !ev.metaKey && !ev.ctrlKey && !ev.shiftKey && !(ev.button > 0));
      if (!drag.moved && handlers.onNodeClick && allowNodeClick) {
        handlers.onNodeClick(n.id, ev);
      } else if (!drag.moved && n.href) {
        history.pushState(null, "", n.href);
        window.dispatchEvent(new PopStateEvent("popstate"));
      } else {
        n.fx = null;
        n.fy = null;
      }
    }
    drag = null;
  });
  return sim;
}

/* ---------------- /graph — the Datalog explorer ---------------- */

function graphHref(q, { inputs = [], view = "table" } = {}) {
  const p = new URLSearchParams();
  p.set("q", q);
  inputs.forEach((x) => p.append("in", x));
  if (view !== "table") {
    p.set("view", view);
  }
  return "/graph?" + p.toString();
}

async function showGraph() {
  state.current = { kind: "graph" };
  $("#kicker").textContent = "graph store · datascript";
  markActive("graph", null);
  document.title = "Graph — llm-wiki";
  const params = new URLSearchParams(location.search);
  let g;
  try {
    g = await ensureGraph(); // the presets come with the snapshot's metadata
  } catch (e) {
    drawArticle(
      `<h1>Graph</h1><p class="g-empty">graph unavailable: ${escapeHtml(e.message)}</p>`,
    );
    return;
  }
  if (state.current.kind !== "graph") {
    return; // navigated away while loading
  }
  const presets = g.presets;
  const q0 = params.get("q") || presets[0].q;
  const in0 = params.getAll("in").length
    ? params.getAll("in")
    : params.get("q")
      ? []
      : presets[0].inputs || [];
  const view0 = params.get("view") || "table";
  const ent0 = params.get("ent");
  drawArticle(`<h1>Graph</h1>
    <div class="g-intro">Datalog over the wiki's metadata store: deterministic facts
    extracted by <code>bin/wiki build-graph</code> plus the LLM layer in
    <code>graph/llm/</code> (see <a class="wl" href="/graph-store">graph store</a>).
    Write ordinary keywords (<code>:node/ref</code>); <kbd>⌘/Ctrl ↵</kbd> runs.</div>
    <div class="g-stats mono" id="g-stats"></div>
    <div class="g-controls">
      <select id="g-preset" aria-label="Preset queries">
        <option value="">— preset queries —</option>
        ${presets.map((p, i) => `<option value="${i}">${escapeHtml(p.name)}</option>`).join("")}
      </select>
      <button id="g-schema-btn" class="doc-btn">schema</button>
      <button id="g-health-btn" class="doc-btn">health</button>
    </div>
    <div id="g-health" class="g-health" hidden></div>
    <textarea id="g-query" class="g-query mono" spellcheck="false" rows="9">${escapeHtml(q0)}</textarea>
    <div class="g-controls">
      <input id="g-inputs" class="g-inputs mono" placeholder=":in values after $, one per | — a page ref, an entity id, or text (e.g. michael-hanby)" value="${escapeHtml(in0.join(" | "))}" />
      <div class="search-modes g-views" role="tablist">
        ${VIEWS.map((v) => `<button data-view="${v}" class="${view0 === v ? "active" : ""}">${v}</button>`).join("")}
      </div>
      <button id="g-run" class="doc-btn g-run">run ↵</button>
    </div>
    <div id="g-schema" class="g-schema" hidden></div>
    <div id="g-status" class="g-status mono"></div>
    <div id="g-entity" class="g-entity" hidden></div>
    <div id="g-out" class="g-out"></div>`);

  let view = view0;
  let sim = null;
  const status = $("#g-status");
  const out = $("#g-out");
  const s = g.stats;
  $("#g-stats").textContent =
    `${s.datoms.toLocaleString()} datoms · ${s.nodes} nodes · ` +
    `${s.typed_pages}/${s.wiki_pages} pages typed by the LLM layer · ` +
    `${s.llm_txs} LLM tx · built ${(g.built || "").slice(0, 16).replace("T", " ")}`;
  $("#g-schema").innerHTML =
    `<table class="g-table"><thead><tr><th>attribute</th><th>layer</th><th>type</th><th>doc</th></tr></thead><tbody>` +
    Object.entries(g.schema)
      .filter(([, v]) => !v[":graph/sensitive"])
      .map(
        ([a, v]) =>
          `<tr><td><code>${escapeHtml(a)}</code></td><td>${escapeHtml(v[":graph/layer"] || "")}</td><td class="mono">${v[":db/valueType"] === ":db.type/ref" ? "ref" : ""}${v[":db/cardinality"] === ":db.cardinality/many" ? " many" : ""}${v[":db/unique"] ? " unique" : ""}</td><td>${escapeHtml(v[":graph/doc"] || "")}</td></tr>`,
      )
      .join("") +
    `</tbody></table>`;

  const entBox = $("#g-entity");
  const showEntity = async (eid) => {
    try {
      await renderEntityOverview(entBox, g, eid);
    } catch (e) {
      entBox.hidden = false;
      entBox.innerHTML = `<span class="g-err mono">${escapeHtml(e.message)}</span>`;
      return;
    }
    const ref = entityInfo(g, eid).ref;
    const u = new URL(location.href);
    if (ref) {
      u.searchParams.set("ent", ref);
    } else {
      u.searchParams.delete("ent");
    }
    history.replaceState(null, "", u.pathname + u.search);
  };
  entBox.addEventListener("g-entity-close", () => {
    const u = new URL(location.href);
    u.searchParams.delete("ent");
    history.replaceState(null, "", u.pathname + u.search);
  });
  // A plain click on an entity in the results (table, tree, timeline, health
  // list) or in the overview itself opens its overview; modified clicks keep
  // ordinary link behaviour (open the page, new tab, …).
  const onEntityClick = (ev) => {
    const el = ev.target.closest("[data-eid]");
    if (!el || isModifiedClick(ev)) {
      return;
    }
    ev.preventDefault();
    ev.stopPropagation();
    showEntity(Number(el.dataset.eid));
  };
  out.addEventListener("click", onEntityClick);
  entBox.addEventListener("click", onEntityClick);
  $("#g-health").addEventListener("click", onEntityClick);
  if (ent0 && g.refIndex.has(ent0)) {
    showEntity(g.refIndex.get(ent0));
  }

  const inputs = () =>
    $("#g-inputs")
      .value.split("|")
      .map((x) => x.trim())
      .filter(Boolean);
  const run = async (push) => {
    const src = $("#g-query").value;
    if (sim) {
      sim.stop();
      sim = null;
    }
    if (push) {
      const href = graphHref(src, { inputs: inputs(), view });
      const ent = new URLSearchParams(location.search).get("ent");
      history.replaceState(
        null,
        "",
        ent ? `${href}&ent=${encodeURIComponent(ent)}` : href,
      );
    }
    const t0 = performance.now();
    let r;
    try {
      r = await renderInto(
        out,
        { src, inputs: inputs(), view },
        { onNodeClick: showEntity },
      );
    } catch (e) {
      status.innerHTML = `<span class="g-err">query error: ${escapeHtml(e.message)}</span>`;
      out.innerHTML = "";
      return;
    }
    const ms = (performance.now() - t0).toFixed(0);
    sim = r.sim;
    status.textContent = `${r.rows} row${r.rows === 1 ? "" : "s"} · ${ms} ms${r.status}`;
  };
  $("#g-run").addEventListener("click", () => run(true));
  $("#g-query").addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" && (ev.metaKey || ev.ctrlKey)) {
      ev.preventDefault();
      run(true);
    }
  });
  $("#g-preset").addEventListener("change", (ev) => {
    const p = presets[Number(ev.target.value)];
    if (!p) {
      return;
    }
    $("#g-query").value = p.q;
    $("#g-inputs").value = (p.inputs || []).join(" | ");
    if (p.view) {
      view = p.view;
      document
        .querySelectorAll(".g-views button")
        .forEach((x) => x.classList.toggle("active", x.dataset.view === view));
    }
    run(true);
  });
  $("#g-schema-btn").addEventListener("click", () => {
    $("#g-schema").hidden = !$("#g-schema").hidden;
  });
  $("#g-health-btn").addEventListener("click", () => {
    const box = $("#g-health");
    box.hidden = !box.hidden;
    if (!box.hidden) {
      renderHealth(box, g);
    }
  });
  if (params.get("health")) {
    $("#g-health").hidden = false;
    renderHealth($("#g-health"), g);
  }
  document.querySelectorAll(".g-views button").forEach((b) =>
    b.addEventListener("click", () => {
      view = b.dataset.view;
      document
        .querySelectorAll(".g-views button")
        .forEach((x) => x.classList.toggle("active", x === b));
      run(true);
    }),
  );
  run(false);
}

/* ---------------- ```datalog blocks inside pages ---------------- */

/* Blocks the server prerendered into this tab's first article (data-ssr),
   keyed by view and query: adopted by the first render instead of querying
   again. Taken once, at boot (app.js), and used up by that first page. */
const ssrBlocks = new Map();
function takeSsrBlocks(root) {
  for (const b of root.querySelectorAll(".dl-block[data-ssr]")) {
    ssrBlocks.set(`${b.dataset.view}\n${b.dataset.q}`, b);
  }
}

async function hydrateDatalogBlocks(root, pageRef, handlers = {}) {
  const blocks = [...root.querySelectorAll(".dl-block")];
  const adopted = new Map(ssrBlocks);
  ssrBlocks.clear(); // only the first page's render can adopt them
  for (const b of blocks) {
    const src = b.dataset.q;
    const view = b.dataset.view;
    const outEl = b.querySelector(".dl-out");
    const q = { src, view, inputs: [], opts: { height: 380, page: pageRef } };
    const pre = adopted.get(`${view}\n${src}`);
    try {
      if (pre) {
        // the server's rendering, moved in whole; only hydration runs
        outEl.replaceWith(pre.querySelector(".dl-out"));
        b.querySelector(".dl-open").replaceWith(pre.querySelector(".dl-open"));
        await hydrateView(b.querySelector(".dl-out"), q, handlers);
      } else {
        const r = await renderInto(outEl, q, handlers);
        b.querySelector(".dl-open").setAttribute("href", r.explorer);
      }
    } catch (e) {
      outEl.innerHTML = `<span class="g-err mono">query error: ${escapeHtml(e.message)}</span>`;
    }
  }
}

/* ---------------- views: table · graph · timeline · tree ---------------- */

const VIEWS = ["table", "graph", "timeline", "tree"];

/* ---------------- health (src/wiki/graph/checks.cljc) ---------------- */

async function renderHealth(box, g) {
  box.innerHTML = `<span class="g-status mono">checking…</span>`;
  let results;
  try {
    results = await gcall("checks", {});
  } catch (e) {
    box.innerHTML = `<span class="g-err mono">${escapeHtml(e.message)}</span>`;
    return;
  }
  await ensureInfo(
    g,
    results.flatMap((r) =>
      r.items.slice(0, 200).map((it) => g.refIndex.get(it.ref)),
    ),
  );
  const mark = { error: "error", warn: "warn", info: "info" };
  box.innerHTML =
    results
      .filter((r) => r.items.length)
      .map(
        (
          r,
        ) => `<details class="gh-check gh-${r.level}"${r.level !== "info" ? " open" : ""}>
        <summary><span class="gh-level mono">${mark[r.level]}</span> ${escapeHtml(r.title)} <span class="mono g-nil">(${r.items.length})</span></summary>
        <p class="gh-hint mono">${escapeHtml(r.hint)}</p>
        <ul>${r.items
          .slice(0, 200)
          .map((it) => {
            const eid = g.refIndex.get(it.ref);
            const link =
              eid !== undefined
                ? entityLink(g, eid)
                : `<code>${escapeHtml(it.ref)}</code>`;
            return `<li>${link}${it.detail ? ` <span class="gh-detail">— ${escapeHtml(it.detail)}</span>` : ""}</li>`;
          })
          .join("")}</ul>
      </details>`,
      )
      .join("") || `<p class="g-empty">All checks pass.</p>`;
}

/* Entity links sorted by title (natural order, so "q. 9" < "q. 24"); groups
   longer than 10 fold the rest behind a <details> toggle. */
const RELS_SHOWN = 10;
function relChips(g, eids) {
  const sorted = [...new Set(eids)].sort((a, b) =>
    entityInfo(g, a).title.localeCompare(entityInfo(g, b).title, undefined, {
      numeric: true,
    }),
  );
  const links = sorted.map((e) => entityLink(g, e));
  if (links.length <= RELS_SHOWN + 2) {
    return links.join("");
  }
  return (
    links.slice(0, RELS_SHOWN).join("") +
    `<details class="gp-more"><summary class="mono">+${links.length - RELS_SHOWN} more</summary>${links.slice(RELS_SHOWN).join("")}</details>`
  );
}
