// First in every page of the wiki's frame. The program and its viewer are written against the
// site's root ("/graph"), and this site may be anywhere: the page's own address is what the
// viewer reads, so it is put back to that, and a move to another page goes by w/.
(() => {
  const BASE = new URL("./", document.currentScript.src).pathname;
  const PAGES = BASE + "w/";
  const own = (url) => (url.pathname.startsWith(PAGES) ? "/" + url.pathname.slice(PAGES.length) : url.pathname) + url.search + url.hash;

  history.replaceState(history.state, "", own(location));
  const tell = () => parent.postMessage({ wikiAt: own(location), title: document.title }, location.origin);
  for (const fn of ["pushState", "replaceState"]) {
    const real = history[fn];
    history[fn] = function (...args) { real.apply(this, args); setTimeout(tell); };
  }
  addEventListener("popstate", tell);
  addEventListener("DOMContentLoaded", tell);

  // A move that would load a page is one of the frame's: the root is another site's.
  navigation.addEventListener("navigate", (e) => {
    const to = new URL(e.destination.url);
    if (to.origin !== location.origin || e.destination.sameDocument || e.downloadRequest !== null) { return; }
    if (to.pathname.startsWith(PAGES) || !e.cancelable) { return; }
    e.preventDefault();
    location.assign(PAGES.slice(0, -1) + own(to));
  });
})();
