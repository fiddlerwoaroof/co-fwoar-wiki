// The page that holds the wiki: it starts the program in a worker, shows the wiki in a frame,
// and keeps the frame's address after the # of its own.

const $ = (id) => document.getElementById(id);
const BASE = new URL("./", location).pathname;
const KEY = "wiki:" + BASE + ":openrouter";
const env = () => { const k = localStorage.getItem(KEY); return k ? { OPENROUTER_API_KEY: k } : {}; };
const say = (text) => { $("state").textContent = text; };

let engine = null;
const show = () => {
  $("wiki").src = BASE + "w" + (location.hash.slice(1) || "/");
  $("wiki").hidden = false;
  $("state").hidden = true;
};

// The program runs in one of the pages open; when that one closes, the next takes over.
const ready = new Promise((ok, no) => {
  navigator.locks.request("wiki:" + BASE, () => new Promise(() => {
    engine = new Worker("engine.js");
    engine.onmessage = ({ data }) => (data.ready ? ok() : no(data.failed));
    engine.onerror = (e) => no(e.message);
    engine.postMessage({ begin: { env: env() } });
  }));
  // (another page of this site already runs it)
  navigator.locks.query().then(({ held }) => { if (!engine && held.some((l) => l.name === "wiki:" + BASE)) { ok(); } });
});

navigator.serviceWorker?.addEventListener("message", (e) => {
  if (engine && e.data.request) { engine.postMessage(e.data, [e.ports[0]]); }
});

(async () => {
  if (!WebAssembly.Suspending) {
    return say("This browser cannot run the wiki yet. It needs WebAssembly stack switching: Chrome or Edge 137, or later.");
  }
  if (!navigator.serviceWorker) { return say("The wiki needs a service worker, which this window does not allow. Try one that is not private."); }
  await navigator.serviceWorker.register("sw.js");
  await navigator.serviceWorker.ready;
  if (!navigator.serviceWorker.controller) {
    await new Promise((ok) => navigator.serviceWorker.addEventListener("controllerchange", ok, { once: true }));
  }
  await ready;
  show();
})().catch((e) => say("The wiki did not start: " + e));

// what boot.js, in the frame, says of its address
window.addEventListener("message", (e) => {
  if (e.source === $("wiki").contentWindow && e.data.wikiAt) {
    history.replaceState(null, "", "#" + e.data.wikiAt);
    document.title = e.data.title;
  }
});
window.addEventListener("hashchange", show);

$("model").onclick = () => $("key").showModal();
$("key").onclose = () => {
  const key = new FormData($("key").querySelector("form")).get("key").trim();
  if ($("key").returnValue === "save" && key) {
    localStorage.setItem(KEY, key);
    engine?.postMessage({ env: env() });
    if (!$("wiki").hidden) { show(); } // (not reload(): a frame still loading would reload what it showed before)
  }
};
$("over").onclick = () => $("fresh").showModal();
$("fresh").onclose = () => {
  if ($("fresh").returnValue !== "yes") { return; }
  engine?.terminate();
  const r = indexedDB.deleteDatabase("wiki:" + BASE);
  r.onsuccess = r.onerror = r.onblocked = () => { location.hash = ""; location.reload(); };
};
