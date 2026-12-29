// The worker the program runs in. Requests come to it from the service worker, each on a
// port of its own; what the program writes is kept in the browser's database.

const BASE = new URL("./", self.location).pathname;

// ------------------------------------------------------------ what is kept

const database = new Promise((ok, no) => {
  const r = indexedDB.open("wiki:" + BASE, 1);
  r.onupgradeneeded = () => r.result.createObjectStore("files");
  r.onsuccess = () => ok(r.result);
  r.onerror = () => no(r.error);
});

/** path -> { body: its text, a character a byte (null: a file of the site's that was removed), at }. */
async function kept() {
  const store = (await database).transaction("files").objectStore("files");
  const all = (r) => new Promise((ok, no) => { r.onsuccess = () => ok(r.result); r.onerror = () => no(r.error); });
  const [paths, bodies] = await Promise.all([all(store.getAllKeys()), all(store.getAll())]);
  return new Map(paths.map((p, i) => [p, bodies[i]]));
}

async function keep(path, body) {
  (await database).transaction("files", "readwrite").objectStore("files").put({ body, at: Date.now() }, path);
}

// ------------------------------------------------------------ what the program is given

const asked = []; // what it has not taken yet
let waiting = null; // it is waiting for something
const tell = (message) => {
  const s = JSON.stringify(message);
  if (waiting) { waiting(s); waiting = null; } else { asked.push(s); }
};

const parked = new Map(); // a suspended thread's wait -> what wakes it
const fetches = new Map();
const ports = new Map(); // a request's id -> the port its answer goes to

const turns = [];
const turning = new MessageChannel();
turning.port2.onmessage = () => turns.shift()(0);

const bytes = (s) => {
  const out = new Uint8Array(s.length);
  for (let i = 0; i < s.length; i++) { out[i] = s.charCodeAt(i); }
  return out;
};

self.wikiHost = {
  spawn: () => setTimeout(() => wikiHost.runThread()),
  park: (id, ms) => new Promise((ok) => {
    const timer = ms > 0 && setTimeout(() => { parked.delete(id); ok(0); }, ms);
    parked.set(id, () => { clearTimeout(timer); parked.delete(id); ok(1); });
  }),
  wake: (id) => parked.get(id)?.(),
  // a thread that has gone on for long: what has arrived meanwhile is heard first
  turn: () => new Promise((ok) => { turns.push(ok); turning.port1.postMessage(0); }),
  next: () => (asked.length ? asked.shift() : new Promise((ok) => { waiting = ok; })),

  // a request as HttpRequest.told says it -> "status", or "timeout" or "error" and why
  async fetchStart(id, told) {
    const end = told.indexOf("\n\n");
    const [method, url, ms, ...pairs] = told.slice(0, end).split("\n");
    const headers = {};
    for (let i = 0; i + 1 < pairs.length; i += 2) { headers[pairs[i]] = pairs[i + 1]; }
    const stop = new AbortController();
    const timer = +ms > 0 && setTimeout(() => stop.abort("timeout"), +ms);
    try {
      const r = await fetch(url, { method, headers, signal: stop.signal, credentials: "omit",
                                   body: method === "GET" ? undefined : told.slice(end + 2) });
      fetches.set(id, { reader: r.body?.pipeThrough(new TextDecoderStream()).getReader(), stop });
      return String(r.status);
    } catch (e) {
      return stop.signal.reason === "timeout" ? "timeout\n" : "error\n" + (e.message || e);
    } finally {
      clearTimeout(timer);
    }
  },
  async fetchRead(id) {
    const f = fetches.get(id);
    for (;;) {
      const { value, done } = f?.reader ? await f.reader.read() : { done: true };
      if (done) { fetches.delete(id); return ""; }
      if (value) { return value; }
    }
  },
  fetchStop(id) { fetches.get(id)?.stop.abort(); fetches.delete(id); },

  say(kind, head, body, binary) {
    const h = JSON.parse(head);
    switch (kind) {
      case "ready": postMessage({ ready: h }); break;
      case "file": keep(h.path, body); break;
      case "gone": keep(h.path, null); break;
      case "head": ports.get(h.id)?.postMessage({ head: h }); break;
      case "body": ports.get(h.id)?.postMessage({ body: binary ? bytes(body) : body }); break;
      case "end": ports.get(h.id)?.postMessage({ end: true }); ports.delete(h.id); break;
    }
  },
};

// ------------------------------------------------------------ the program

// A thread of the program is a WebAssembly stack: its body's export may suspend, and the
// host's functions that answer a promise suspend it (JavaScript Promise Integration).
// It is compiled as it arrives, which the browser then keeps for the next time: the loader's
// own fetch of it (a file named for this one) is answered with nothing.
const fetching = self.fetch;
self.fetch = (what, how) => (String(what).endsWith("engine.js.wasm") ? Promise.resolve(new Response("")) : fetching(what, how));
WebAssembly.instantiate = async (_nothing, imports) => {
  const js = imports.jsbody;
  for (const k of Object.keys(js)) {
    if (/\.(suspend[A-Z]\w*)___/.test(k)) { js[k] = new WebAssembly.Suspending(js[k]); }
  }
  const { module, instance } = await WebAssembly.instantiateStreaming(fetching("wiki.wasm"), imports);
  const exports = { ...instance.exports };
  for (const k of Object.keys(exports)) {
    if (/ runThread /.test(k)) {
      const run = WebAssembly.promising(exports[k]);
      exports[k] = (...args) => { run(...args).catch((e) => console.error("a thread ended:", e)); };
    }
  }
  return { module, instance: { exports } };
};

async function begin({ env }) {
  const [site, mine] = await Promise.all([fetch("kb.json"), kept()]);
  const made = Date.parse(site.headers.get("last-modified")) || 0;
  const files = new Map(Object.entries(await site.json()).map(([path, body]) => [path, { body, at: made }]));
  for (const [path, file] of mine) { files.set(path, file); }
  for (const [path, { body, at }] of files) { if (body !== null) { tell({ op: "file", path, body, at }); } }
  tell({ op: "start", env });
  importScripts("wiki.js");
}

let ids = 0;
self.onmessage = ({ data, ports: [port] }) => {
  if (data.begin) { begin(data.begin).catch((e) => postMessage({ failed: String(e) })); }
  if (data.env) { tell({ op: "env", env: data.env }); }
  if (data.request) {
    const id = String(++ids);
    ports.set(id, port);
    port.onmessage = () => { ports.delete(id); tell({ op: "gone", id }); };
    tell({ op: "request", id, ...data.request });
  }
};
