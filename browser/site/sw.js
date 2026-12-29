// The server's place: every request a page of the wiki makes is answered by the program,
// which runs in a worker of the page that holds it (index.html). The wiki's own pages are
// under w/, in that page's frame; what else is asked for here is the site's own files.

const BASE = new URL("./", self.location).pathname;
const PAGES = BASE + "w/";
const BOOT = BASE + "boot.js";
const STILL = /^\/(ui\.js|vendor\/)/; // large, and the same for every wiki: files of the site's

self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (e) => e.waitUntil(self.clients.claim()));

self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  if (url.origin !== location.origin || url.pathname === BOOT) { return; }
  const inside = url.pathname.startsWith(PAGES);
  if (e.request.mode === "navigate") {
    if (inside) { e.respondWith(ask(e.request, "/" + url.pathname.slice(PAGES.length), url.search)); }
    return;
  }
  e.respondWith((async () => {
    const from = e.clientId && (await self.clients.get(e.clientId));
    // (a page of the wiki's may have any address by now: only its frame says what it is)
    if (!inside && !(from && from.frameType === "nested")) { return fetch(e.request); }
    const path = inside ? "/" + url.pathname.slice(PAGES.length) : url.pathname;
    return STILL.test(path) ? fetch(BASE + "viewer" + path) : ask(e.request, path, url.search);
  })());
});

// a page of the wiki is told where it is (boot.js) before anything else in it runs
const booted = (html) => html.replace("<head>", `<head><script src="${BOOT}"></script>`);

const latin1 = (buffer) => {
  const b = new Uint8Array(buffer);
  let s = "";
  for (let i = 0; i < b.length; i += 8192) { s += String.fromCharCode(...b.subarray(i, i + 8192)); }
  return s;
};

async function ask(request, uri, search) {
  const body = /^(GET|HEAD)$/.test(request.method) ? undefined : latin1(await request.arrayBuffer());
  const message = { request: { method: request.method, uri, query: search.slice(1) || null,
                               headers: { host: location.host, ...Object.fromEntries(request.headers) }, body } };
  const outer = (await self.clients.matchAll({ type: "window" })).filter((c) => c.frameType !== "nested");
  return new Promise((answer) => {
    // (each open page of the site is asked; the one that holds the program answers)
    for (const c of outer) {
      const { port1, port2 } = new MessageChannel();
      let out;
      const stream = new ReadableStream({
        start(controller) { out = controller; },
        cancel() { port1.postMessage("gone"); port1.close(); },
      });
      port1.onmessage = ({ data }) => {
        if (data.head) {
          const { status, headers } = data.head;
          answer(new Response([204, 304].includes(status) ? null : stream, { status, headers }));
        } else if (data.body) {
          const body = request.mode === "navigate" && typeof data.body === "string" ? booted(data.body) : data.body;
          out.enqueue(typeof body === "string" ? new TextEncoder().encode(body) : body);
        } else if (data.end) {
          out.close();
          port1.close();
        }
      };
      c.postMessage(message, [port2]);
    }
  });
}
