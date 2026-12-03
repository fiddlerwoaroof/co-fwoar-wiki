/* Run the viewer under a path prefix — a share link's own address.

   A shared sub-wiki is served at /s/<name>/…, and everything it loads must stay
   under that prefix: the name in the path is what permits each request, and it
   keeps one share's pages apart from another's. The viewer, though, is written
   against the site root ("/catalog.json", "/thomas-aquinas"). The server loads
   this file first, and only in a share, with window.WIKI_BASE = "/s/<name>";
   it makes root-relative addresses mean "relative to the share":

     fetch()                      a "/x" request goes to WIKI_BASE + "/x"
     history.pushState/replace    likewise, so the address bar stays in the share
     href / src attributes        rewritten as elements appear, so links open in
                                  a new tab, images and frames resolve

   Code that reads an address back — the router, the hover previews — strips the
   prefix again with wikiPath() (namespaces.js). Scripts the viewer adds by hand
   prefix their own src (a script's first address is the one that loads). */
(function () {
  const base = window.WIKI_BASE;
  if (!base) {
    return;
  }
  const outside = (u) =>
    typeof u === "string" &&
    u.startsWith("/") &&
    !u.startsWith("//") &&
    u !== base &&
    !u.startsWith(base + "/");
  const rebase = (u) => (outside(u) ? base + u : u);

  const realFetch = window.fetch.bind(window);
  window.fetch = (input, init) => realFetch(rebase(input), init);

  for (const fn of ["pushState", "replaceState"]) {
    const real = history[fn].bind(history);
    history[fn] = (data, unused, url) => real(data, unused, rebase(url));
  }

  const fix = (el) => {
    for (const attr of ["href", "src"]) {
      const v = el.getAttribute(attr);
      if (outside(v)) {
        el.setAttribute(attr, base + v);
      }
    }
  };
  new MutationObserver((changes) => {
    for (const c of changes) {
      if (c.type === "attributes") {
        fix(c.target);
      }
      for (const n of c.addedNodes) {
        if (n.nodeType === 1) {
          fix(n);
          n.querySelectorAll("[href], [src]").forEach(fix);
        }
      }
    }
  }).observe(document.documentElement, {
    subtree: true,
    childList: true,
    attributes: true,
    attributeFilter: ["href", "src"],
  });
})();
