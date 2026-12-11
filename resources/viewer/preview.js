/* Link preview cards — hover a link to a wiki page (anywhere: article, margin
   notes, backlinks, graph panel, search results, the catalog) and a card with the
   page's title, catalog summary and opening paragraphs pops up beside it: the
   view ui/preview.edn, drawn for the page (see showPreview). Only
   pages internal to the wiki (the default namespace) preview; wp:/source:/raw:,
   specials, and missing pages don't.

   Dismissal is deliberately belt-and-braces, because a hover card that outlives
   its link ("stranded") is the classic failure:
   - one card element, ever; showing a new preview replaces the old one;
   - every async step is guarded by a generation token, so a slow fetch for a
     link the pointer already left can never pop a card later;
   - show and hide both run on short timers, and moving into the card cancels
     the hide (so its links are reachable and its text scrollable);
   - a watchdog re-checks, from the last known pointer position, whether the
     pointer is still over the link or the card, on every pointermove and every
     scroll — this catches the cases where no mouseleave ever fires (the link was
     re-rendered away, the page scrolled under a still pointer, the window lost
     the pointer);
   - it also hides on navigation (setArticle/popstate), Escape, any pointerdown
     outside the card, window blur, and the tab becoming hidden;
   - mouse only: touch/pen taps navigate as usual and never open a card.
   Lives beside app.js as a classic script; app.js's setArticle calls
   hidePreview() so a view change always clears it.

   Footnote cards use the same card and the same dismissal: hovering a footnote
   reference (marked-footnote's `<a data-footnote-ref href="#footnote-N">`, in any
   rendered markdown — source extractions, raw markdown, wiki pages) shows that
   note's text, cloned from the page's own footnotes section without its "↩"
   back-link. Nothing is fetched, so they show sooner than page previews. */

/* global NS, wikiPath, state, escapeHtml, linkPreview */
/* exported hidePreview */

const PREVIEW_SHOW_MS = 380; // hover intent before showing
const PREVIEW_HIDE_MS = 220; // grace period to travel link -> card
const FOOTNOTE_SHOW_MS = 180; // footnotes are already in the page

const preview = {
  card: null, // the single card element (created lazily)
  link: null, // the <a> the card belongs to (or is pending for)
  ref: null,
  gen: 0, // bumped on every show/hide; async work checks it
  showTimer: 0,
  hideTimer: 0,
  pollTimer: 0, // watchdog interval while a card is visible
  x: -1, // last known mouse position (client coords)
  y: -1,
};

/* The wiki ref a link points at, or null if it shouldn't preview. */
function previewRefFor(a) {
  if (!a || a.closest(".lp-card")) {
    return null;
  }
  // Previews are for links in prose. Where links are the data — a moldable UI
  // (and its designer), the graph explorer's results — a card over every row
  // gets in the way, and a click there shows the thing anyway. Any container
  // can opt out with data-no-preview.
  if (a.closest("[data-no-preview], .ud, #g-out, #g-entity, #g-health")) {
    return null;
  }
  // A UI asks for them with the invisible :link-cards component, which leaves
  // this mark in it (a page drawn as a UI is prose again).
  const ui = a.closest(".ui-root");
  if (ui && !ui.querySelector('[data-behaviour="link-cards"]')) {
    return null;
  }
  if (a.classList.contains("ext") || a.target === "_blank") {
    return null;
  }
  const href = wikiPath(a.getAttribute("href") || "");
  if (!href || !href.startsWith("/") || href.startsWith("//")) {
    return null;
  }
  if (!NS.registry.length) {
    return null; // namespaces not loaded yet
  }
  let path;
  try {
    path = decodeURIComponent(href.split(/[?#]/)[0]).slice(1);
  } catch (_e) {
    return null;
  }
  if (!path || NS.specials[path] || path.includes("/")) {
    return null;
  }
  const { ns, rest } = NS.parse(path);
  if (ns.name !== "wiki" || !rest) {
    return null;
  }
  if (state.current && state.current.ref === rest) {
    return null; // a link to the page you're on
  }
  return state.idx && state.idx.docs[`wiki/${rest}.md`] ? rest : null;
}

/* The footnote <li> a footnote-reference link points at, or null. */
function footnoteFor(a) {
  if (!a || a.closest(".lp-card") || !a.hasAttribute("data-footnote-ref")) {
    return null;
  }
  const href = a.getAttribute("href") || "";
  if (!href.startsWith("#")) {
    return null;
  }
  let id;
  try {
    id = decodeURIComponent(href.slice(1));
  } catch (_e) {
    return null;
  }
  const li = document.getElementById(id);
  return li && li.closest(".footnotes") ? li : null;
}

function ensureCard() {
  if (!preview.card) {
    const c = document.createElement("div");
    c.className = "lp-card";
    c.hidden = true;
    c.setAttribute("role", "tooltip");
    c.addEventListener("mouseenter", () => clearTimeout(preview.hideTimer));
    c.addEventListener("mouseleave", () => scheduleHide());
    document.body.appendChild(c);
    preview.card = c;
  }
  return preview.card;
}

function placeCard(card, a) {
  const r = a.getBoundingClientRect();
  const vw = document.documentElement.clientWidth;
  const vh = window.innerHeight;
  const w = Math.min(420, vw - 24);
  card.style.width = `${w}px`;
  card.style.maxHeight = "";
  const h = Math.min(card.scrollHeight, 360);
  const below = vh - r.bottom;
  const top = below >= h + 12 || below >= r.top ? r.bottom + 8 : r.top - 8 - h;
  const left = Math.max(12, Math.min(r.left, vw - w - 12));
  // document coords, so the card scrolls with its link
  card.style.top = `${Math.max(8, top) + window.scrollY}px`;
  card.style.left = `${left + window.scrollX}px`;
  card.style.maxHeight = "360px";
}

/* A page's card is the view ui/preview.edn draws of it (the :link-preview
   component: its kind, category and date, its title, its catalog summary, its
   opening) — the one a native port shows — asked for through ui.js (linkPreview:
   of the server, or in a share drawn in the browser from what the share serves).
   This script only decides when a card shows and where. */
async function showPreview(a, ref) {
  const gen = ++preview.gen;
  let html;
  try {
    html = await linkPreview(ref);
  } catch (_e) {
    return;
  }
  // nothing to show; or the pointer has moved on, or the link been re-rendered away
  if (!html || gen !== preview.gen || !a.isConnected || !pointerOver(a)) {
    return;
  }
  const card = ensureCard();
  card.innerHTML = `${html}<div class="lp-fade" aria-hidden="true"></div>`;
  revealCard(card, a);
}

function revealCard(card, a) {
  card.hidden = false;
  card.classList.remove("lp-in");
  placeCard(card, a);
  void card.offsetWidth;
  card.classList.add("lp-in");
  // While visible, re-check periodically too: content can be re-rendered under
  // a perfectly still pointer, and then no pointer/scroll event would fire.
  clearInterval(preview.pollTimer);
  preview.pollTimer = setInterval(watchdog, 400);
}

/* A footnote card: the note's own rendered content, minus its back-link. */
function showFootnote(a, li) {
  ++preview.gen;
  if (!a.isConnected || !li.isConnected || !pointerOver(a)) {
    return;
  }
  const body = li.cloneNode(true);
  body.querySelectorAll("[data-footnote-backref]").forEach((x) => x.remove());
  body.querySelectorAll("[id]").forEach((x) => x.removeAttribute("id"));
  const card = ensureCard();
  card.innerHTML = `
    <div class="lp-meta mono">note ${escapeHtml(a.textContent.trim())}</div>
    <div class="lp-body lp-note">${body.innerHTML}</div>
    <div class="lp-fade" aria-hidden="true"></div>`;
  revealCard(card, a);
}

function hidePreview() {
  preview.gen++;
  clearTimeout(preview.showTimer);
  clearTimeout(preview.hideTimer);
  clearInterval(preview.pollTimer);
  preview.link = null;
  preview.ref = null;
  if (preview.card) {
    preview.card.hidden = true;
    preview.card.classList.remove("lp-in");
  }
}

function scheduleHide() {
  clearTimeout(preview.hideTimer);
  preview.hideTimer = setTimeout(() => {
    if (!pointerOverLinkOrCard()) {
      hidePreview();
    }
  }, PREVIEW_HIDE_MS);
}

/* Is the last known pointer position over element `el` (or its descendants)? */
function pointerOver(el) {
  if (preview.x < 0 || !el || !el.isConnected) {
    return false;
  }
  const hit = document.elementFromPoint(preview.x, preview.y);
  return !!hit && (hit === el || el.contains(hit));
}

function pointerOverLinkOrCard() {
  return (
    pointerOver(preview.link) ||
    (preview.card && !preview.card.hidden && pointerOver(preview.card))
  );
}

/* The watchdog: whenever the pointer moves or the page scrolls, if a card is
   up (or pending) but the pointer is over neither its link nor the card, start
   the hide timer. A card whose link has left the DOM (re-rendered away) hides at
   once, even if the pointer happens to be over the card now — its origin is gone. */
function watchdog() {
  const active = preview.link || (preview.card && !preview.card.hidden);
  if (active && preview.link && !preview.link.isConnected) {
    hidePreview();
    return;
  }
  if (active && !pointerOverLinkOrCard()) {
    if (preview.card && preview.card.hidden) {
      hidePreview(); // only pending: cancel outright
    } else {
      scheduleHide();
    }
  }
}

document.addEventListener("pointerover", (ev) => {
  if (ev.pointerType && ev.pointerType !== "mouse") {
    return;
  }
  const a = ev.target.closest && ev.target.closest("a");
  if (!a || a === preview.link) {
    return;
  }
  const note = footnoteFor(a);
  if (note) {
    clearTimeout(preview.showTimer);
    clearTimeout(preview.hideTimer);
    preview.link = a;
    preview.ref = null;
    preview.showTimer = setTimeout(() => {
      if (preview.link === a) {
        showFootnote(a, note);
      }
    }, FOOTNOTE_SHOW_MS);
    return;
  }
  const ref = previewRefFor(a);
  if (!ref) {
    return;
  }
  clearTimeout(preview.showTimer);
  clearTimeout(preview.hideTimer);
  preview.link = a;
  preview.ref = ref;
  preview.showTimer = setTimeout(() => {
    if (preview.link === a) {
      showPreview(a, ref);
    }
  }, PREVIEW_SHOW_MS);
});

document.addEventListener("pointerout", (ev) => {
  if (ev.pointerType && ev.pointerType !== "mouse") {
    return;
  }
  const a = ev.target.closest && ev.target.closest("a");
  if (a && a === preview.link && !a.contains(ev.relatedTarget)) {
    if (preview.card && !preview.card.hidden) {
      scheduleHide();
    } else {
      hidePreview(); // left before the card appeared
    }
  }
});

document.addEventListener(
  "pointermove",
  (ev) => {
    if (ev.pointerType && ev.pointerType !== "mouse") {
      return;
    }
    preview.x = ev.clientX;
    preview.y = ev.clientY;
    watchdog();
  },
  { passive: true },
);
window.addEventListener("scroll", watchdog, { passive: true, capture: true });
document.addEventListener(
  "pointerdown",
  (ev) => {
    if (!preview.card || !preview.card.contains(ev.target)) {
      hidePreview();
    }
  },
  true,
);
document.addEventListener("keydown", (ev) => {
  if (ev.key === "Escape") {
    hidePreview();
  }
});
// the pointer left the window entirely (mouseout with no relatedTarget)
document.addEventListener("mouseout", (ev) => {
  if (!ev.relatedTarget) {
    preview.x = preview.y = -1;
    hidePreview();
  }
});
window.addEventListener("blur", hidePreview);
window.addEventListener("popstate", hidePreview);
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    hidePreview();
  }
});
window.addEventListener("resize", hidePreview);
