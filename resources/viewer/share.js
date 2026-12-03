/* Sharing from a page — the "share" button and its dialog.

   A share link (bin/wiki share; src/wiki/share.clj) lets someone without a token
   read one page, or a sub-wiki. The dialog chooses which:

     this page only   the page as a plain document, links to other pages as text
     in the viewer    this viewer, limited to the page and the pages within
                      `depth` links of it

   For the viewer mode it draws what the link would cover (POST /api/share-preview:
   the pages, their distance from this one, and the links among them) as a graph
   laid out in columns by distance, with the same pages as a checklist beneath.
   Clicking a page in either leaves it out; pages that were reachable only through
   it drop out with it. POST /api/share then makes the link for exactly the pages
   still in.

   The button is offered only to a session allowed the `share` operation
   (GET /api/session), on views that have a page behind them. Uses state, $ and
   escapeHtml from app.js. */

/* global $, state, escapeHtml, NS, WIKI_BASE, route */
/* exported initShare, updateShareButton, sessionMay, shareHome */

const share = {
  ops: [], // what this session may do
  ref: null, // the page being shared
  preview: null, // {root, depth, nodes: [{ref, title, depth}], edges: [[a, b]]}
  excluded: new Set(), // refs the operator has left out
  els: null, // ref -> {node, row} for restyling without a redraw
};

const SHARE_KINDS = new Set(["page", "source", "raw", "federated"]);
const SHARE_DRAW_MAX = 250; // beyond this the graph is unreadable; the list remains

/* Inside a share, "/" is the page that was shared, not the index (which is
   always at /index): the server sends a visitor on from the share's root, and
   this does the same for a link followed inside the viewer (the wordmark).
   Returns whether it took the navigation. */
function shareHome() {
  if (!WIKI_BASE) {
    return false;
  }
  share.ready.then(() => {
    history.replaceState(null, "", share.home ? NS.href(share.home) : "/index");
    route();
  });
  return true;
}

/* May this session perform `op`? (GET /api/session, read once at boot.) */
function sessionMay(op) {
  return share.ops.includes(op);
}

async function initShare() {
  try {
    const session = await (await fetch("/api/session")).json();
    share.ops = session.ops || [];
    share.home = session.share?.root || null; // inside a share: the page shared
  } catch {
    share.ops = [];
  }
  updateShareButton();
}

function updateShareButton() {
  const btn = $("#share-btn");
  if (!btn) {
    return;
  }
  const c = state.current;
  const ok =
    share.ops.includes("share") &&
    c &&
    !state.editing &&
    SHARE_KINDS.has(c.kind) &&
    c.ref &&
    (c.kind === "page" ||
      c.kind === "federated" ||
      /\.[A-Za-z0-9]+$/.test(c.ref)); // not a folder listing
  btn.hidden = !ok;
  if (ok) {
    btn.dataset.ref = c.ref;
  }
}

function shareDialog() {
  let dlg = $("#share-dialog");
  if (dlg) {
    return dlg;
  }
  dlg = document.createElement("dialog");
  dlg.id = "share-dialog";
  dlg.className = "share-dialog";
  dlg.innerHTML = `
    <h2 class="share-title">Share <span id="share-ref" class="mono"></span></h2>
    <div class="share-modes">
      <label><input type="radio" name="share-mode" value="page" />
        this page only
        <span class="share-hint">a plain page; links to other pages become text</span></label>
      <label><input type="radio" name="share-mode" value="viewer" />
        in the viewer
        <span class="share-hint">this page and the pages it links to, and nothing else</span></label>
    </div>
    <div id="share-viewer-opts" hidden>
      <div class="share-row">
        <label>follow links
          <select id="share-depth">
            <option value="0">0 — just this page</option>
            <option value="1">1 step</option>
            <option value="2">2 steps</option>
            <option value="3">3 steps</option>
          </select></label>
        <span id="share-summary" class="mono share-summary"></span>
      </div>
      <div id="share-graph" class="share-graph"></div>
      <div id="share-list" class="share-list"></div>
    </div>
    <div class="share-row">
      <label>link expires
        <select id="share-expires">
          <option value="1d">in a day</option>
          <option value="7d" selected>in a week</option>
          <option value="30d">in 30 days</option>
          <option value="">never</option>
        </select></label>
    </div>
    <div class="share-row share-actions">
      <button type="button" id="share-create" class="doc-btn">create link</button>
      <button type="button" id="share-close" class="share-plain">close</button>
      <span id="share-msg" class="mono share-msg"></span>
    </div>
    <div id="share-result" class="share-result" hidden>
      <input id="share-url" class="mono" readonly aria-label="share link" />
      <button type="button" id="share-copy" class="share-plain">copy</button>
      <p class="share-hint">Anyone with this link can read what it covers, without signing in.
        Withdraw it with <code>bin/wiki share --revoke</code>.</p>
    </div>`;
  document.body.appendChild(dlg);
  dlg
    .querySelectorAll('input[name="share-mode"]')
    .forEach((r) => r.addEventListener("change", shareModeChanged));
  $("#share-depth").addEventListener("change", loadSharePreview);
  $("#share-create").addEventListener("click", createShare);
  $("#share-close").addEventListener("click", () => dlg.close());
  $("#share-copy").addEventListener("click", async () => {
    const input = $("#share-url");
    input.select();
    try {
      await navigator.clipboard.writeText(input.value);
      $("#share-copy").textContent = "copied";
    } catch {
      document.execCommand("copy");
    }
  });
  // a click on the backdrop closes it
  dlg.addEventListener("click", (ev) => {
    if (ev.target === dlg) {
      dlg.close();
    }
  });
  return dlg;
}

function shareMode() {
  return document.querySelector('input[name="share-mode"]:checked').value;
}

function openShare(ref) {
  const dlg = shareDialog();
  share.ref = ref;
  share.preview = null;
  share.excluded = new Set();
  $("#share-ref").textContent = ref;
  $("#share-result").hidden = true;
  $("#share-msg").textContent = "";
  $("#share-copy").textContent = "copy";
  $("#share-depth").value = "1";
  // a page that cannot be shown as a plain document goes to the viewer
  const plain =
    state.current.kind === "page" ||
    /\.(md|markdown|txt|text|rst|org)$/i.test(ref);
  const pageRadio = dlg.querySelector('input[value="page"]');
  pageRadio.disabled = !plain;
  dlg.querySelector(`input[value="${plain ? "page" : "viewer"}"]`).checked =
    true;
  shareModeChanged();
  dlg.showModal();
}

function shareModeChanged() {
  const viewer = shareMode() === "viewer";
  $("#share-viewer-opts").hidden = !viewer;
  $("#share-result").hidden = true;
  if (viewer && !share.preview) {
    loadSharePreview();
  }
}

async function loadSharePreview() {
  const depth = Number($("#share-depth").value);
  $("#share-summary").textContent = "working…";
  $("#share-result").hidden = true;
  try {
    const res = await fetch("/api/share-preview", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ref: share.ref, depth }),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || res.status);
    }
    share.preview = data;
  } catch (e) {
    $("#share-summary").textContent =
      `could not work out the pages: ${e.message}`;
    return;
  }
  const known = new Set(share.preview.nodes.map((n) => n.ref));
  share.excluded = new Set([...share.excluded].filter((r) => known.has(r)));
  await drawShare();
}

/* The pages still in: reachable from the root within the depth, never through a
   page that has been left out. -> Map ref -> distance. */
function sharedPages() {
  const p = share.preview;
  const out = new Map();
  if (!p) {
    return out;
  }
  const next = new Map();
  for (const [a, b] of p.edges) {
    (next.get(a) || next.set(a, []).get(a)).push(b);
  }
  out.set(p.root, 0);
  let frontier = [p.root];
  for (let d = 1; d <= p.depth && frontier.length; d++) {
    const found = [];
    for (const a of frontier) {
      for (const b of next.get(a) || []) {
        if (!out.has(b) && !share.excluded.has(b)) {
          out.set(b, d);
          found.push(b);
        }
      }
    }
    frontier = found;
  }
  return out;
}

async function drawShare() {
  const p = share.preview;
  share.els = new Map(p.nodes.map((n) => [n.ref, {}]));

  // the checklist, by distance from this page
  const list = $("#share-list");
  list.innerHTML = "";
  const maxDepth = Math.max(...p.nodes.map((n) => n.depth));
  for (let d = 0; d <= maxDepth; d++) {
    const group = p.nodes
      .filter((n) => n.depth === d)
      .sort((a, b) => a.title.localeCompare(b.title));
    const h = document.createElement("div");
    h.className = "share-list-head mono";
    h.textContent =
      d === 0
        ? "this page"
        : `${d} step${d > 1 ? "s" : ""} away · ${group.length}`;
    list.appendChild(h);
    for (const n of group) {
      const row = document.createElement("label");
      row.className = "share-item";
      row.innerHTML = `<input type="checkbox" ${n.ref === p.root ? "disabled" : ""} /> <span>${escapeHtml(n.title)}</span>`;
      row.title = n.ref;
      row
        .querySelector("input")
        .addEventListener("change", () => toggleShared(n.ref));
      list.appendChild(row);
      share.els.get(n.ref).row = row;
    }
  }

  // the graph: left to right by distance
  const box = $("#share-graph");
  box.innerHTML = "";
  if (p.nodes.length < 2) {
    box.hidden = true;
  } else if (p.nodes.length > SHARE_DRAW_MAX) {
    box.hidden = false;
    box.innerHTML = `<p class="share-hint">${p.nodes.length} pages is too many to draw — prune from the list below, or follow fewer links.</p>`;
  } else {
    box.hidden = false;
    // One column per distance from the page. Within a column, pages are ordered
    // by where the pages linking to them sit in the column before, so links
    // cross less; rows are evenly spaced, so labels never overlap.
    const W = 720;
    const ROW = 15;
    const step = (W - 230) / Math.max(1, maxDepth); // room for the last labels
    const nodes = p.nodes.map((n) => ({ ...n, id: n.ref }));
    const byId = new Map(nodes.map((n) => [n.id, n]));
    const links = p.edges.map(([a, b]) => ({
      source: byId.get(a),
      target: byId.get(b),
    }));
    const row = new Map(); // ref -> index within its column
    for (let d = 0; d <= maxDepth; d++) {
      const col = nodes.filter((n) => n.depth === d);
      const weight = (n) => {
        const ps = links
          .filter((l) => l.target === n && l.source.depth === d - 1)
          .map((l) => row.get(l.source.id));
        return ps.length ? ps.reduce((a, b) => a + b, 0) / ps.length : 0;
      };
      const w = new Map(col.map((n) => [n.id, weight(n)]));
      col.sort(
        (a, b) => w.get(a.id) - w.get(b.id) || a.title.localeCompare(b.title),
      );
      col.forEach((n, k) => {
        row.set(n.id, k);
        n.x = 16 + d * step;
        n.y = (k - (col.length - 1) / 2) * ROW;
      });
    }
    const ys = nodes.map((n) => n.y);
    const top = Math.min(...ys) - 14;
    const height = Math.max(...ys) - top + 14;
    const svgNS = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(svgNS, "svg");
    svg.setAttribute("viewBox", `0 ${top} ${W} ${height}`);
    svg.setAttribute("class", "share-svg");
    for (const l of links) {
      const line = document.createElementNS(svgNS, "line");
      line.setAttribute("x1", l.source.x);
      line.setAttribute("y1", l.source.y);
      line.setAttribute("x2", l.target.x);
      line.setAttribute("y2", l.target.y);
      line.setAttribute("class", "share-edge");
      line.dataset.a = l.source.id;
      line.dataset.b = l.target.id;
      svg.appendChild(line);
    }
    for (const n of nodes) {
      const g = document.createElementNS(svgNS, "g");
      g.setAttribute("transform", `translate(${n.x},${n.y})`);
      const c = document.createElementNS(svgNS, "circle");
      c.setAttribute("r", n.ref === p.root ? 8 : 5.5);
      g.appendChild(c);
      const t = document.createElementNS(svgNS, "title");
      t.textContent = n.title;
      g.appendChild(t);
      {
        const label = document.createElementNS(svgNS, "text");
        label.setAttribute("x", 10);
        label.setAttribute("y", 4);
        label.textContent =
          n.title.length > 30 ? n.title.slice(0, 28) + "…" : n.title;
        g.appendChild(label);
      }
      g.addEventListener("click", () => toggleShared(n.ref));
      svg.appendChild(g);
      share.els.get(n.ref).node = g;
    }
    box.appendChild(svg);
  }
  styleShare();
}

function toggleShared(ref) {
  if (ref === share.preview.root) {
    return;
  }
  if (share.excluded.has(ref)) {
    share.excluded.delete(ref);
  } else {
    share.excluded.add(ref);
  }
  $("#share-result").hidden = true;
  styleShare();
}

/* Mark every page in the graph and the list as in, left out, or dropped (no
   longer reachable), and say how many are in. */
function styleShare() {
  const p = share.preview;
  const inn = sharedPages();
  for (const n of p.nodes) {
    const st = inn.has(n.ref)
      ? "in"
      : share.excluded.has(n.ref)
        ? "out"
        : "dropped";
    const { node, row } = share.els.get(n.ref);
    if (node) {
      node.setAttribute(
        "class",
        `share-node ${st}${n.ref === p.root ? " root" : ""}`,
      );
    }
    if (row) {
      row.className = `share-item ${st}`;
      row.querySelector("input").checked = st === "in";
    }
  }
  document.querySelectorAll("#share-graph .share-edge").forEach((l) => {
    l.classList.toggle("off", !(inn.has(l.dataset.a) && inn.has(l.dataset.b)));
  });
  const left = share.excluded.size;
  const dropped = p.nodes.length - inn.size - left;
  $("#share-summary").textContent =
    `${inn.size} page${inn.size === 1 ? "" : "s"} shared` +
    (left ? ` · ${left} left out` : "") +
    (dropped > 0 ? ` · ${dropped} no longer reachable` : "") +
    (p.nodes.length > 1 ? " · click a page to leave it out" : "");
}

async function createShare() {
  const mode = shareMode();
  const msg = $("#share-msg");
  if (mode === "viewer" && !share.preview) {
    msg.textContent = "still working out the pages…";
    return;
  }
  msg.textContent = "creating…";
  try {
    const res = await fetch("/api/share", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        ref: share.ref,
        mode,
        depth: mode === "viewer" ? Number($("#share-depth").value) : 0,
        pages: mode === "viewer" ? [...sharedPages().keys()] : undefined,
        expires: $("#share-expires").value,
      }),
    });
    const data = await res.json();
    if (!res.ok) {
      throw new Error(data.error || res.status);
    }
    $("#share-url").value = (data.base || location.origin) + data.path;
    $("#share-copy").textContent = "copy";
    $("#share-result").hidden = false;
    msg.textContent =
      data.mode === "page"
        ? "a plain page"
        : `${data.pages.length} page${data.pages.length === 1 ? "" : "s"}, in the viewer`;
    $("#share-url").select();
  } catch (e) {
    msg.textContent = `could not create the link: ${e.message}`;
  }
}
