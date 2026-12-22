/* Namespace registry — the single client-side source of truth for how a
   [[ref]] / URL namespace resolves: href, repo file path, display label,
   existence, view dispatch, and annotatability. Mirrors scripts/namespaces.py.

   The per-namespace *data* (name, prefix, directory, suffix, annotatable,
   standoff, federated, api, page_url, expand, entities) is the server's: made from
   the program and the graph (wiki.namespace-set; a federated wiki is a namespace
   entity of the graph) and served at /namespaces.json. init() fetches it once at boot and merges in
   the per-namespace *behavior* (href/filePath/label/exists/show) below, which
   can't be serialized since it calls into app.js's view-dispatch functions.
   Loaded before app.js; app.js's boot() awaits init() before anything else
   touches NS.registry. */

/* exported NS, WIKI_BASE, wikiPath */

/* The path the viewer is served under: "" normally, "/s/<name>" inside a share
   link (set by the server; see share-boot.js, which makes root-relative addresses
   mean "relative to the share"). wikiPath() takes that prefix back off an address
   read from the location bar or a link, giving the path the router knows. */
const WIKI_BASE = window.WIKI_BASE || "";
function wikiPath(p) {
  return WIKI_BASE && (p === WIKI_BASE || p.startsWith(WIKI_BASE + "/"))
    ? p.slice(WIKI_BASE.length) || "/"
    : p;
}

/* Does a repo doc exist? The boot catalog (catalog.json, every indexed doc) is
   authoritative; the fetched-text cache covers anything created since it was
   built. (Checking the text cache alone marked nearly every wiki link
   "missing" once boot stopped prefetching every page's text.) */
function docKnown(path) {
  return (
    !!(state.idx && state.idx.docs && state.idx.docs[path]) ||
    state.texts.has(path)
  );
}

/* One part of an address as encodeURIComponent writes it, but with ":" left as it is
   (facts#bd34bce8): a namespaced ref reads ticket:4c33258d in the address bar, as
   co.fwoar.moldable.routes/component writes it on every other side. */
function addressPart(s) {
  return encodeURIComponent(s).replace(/%3A/g, ":");
}

/* A path's parts each as an address writes it, the slashes kept. */
function addressPath(p) {
  return p.split("/").filter(Boolean).map(addressPart).join("/");
}

/* Per-name behavior for the non-federated namespaces; federated ones (wp,
   rldev, osdev, lm) share one shape, built by federatedBehavior() below —
   lm subpages carry "/", so hrefs use addressPath (per-segment) not
   addressPart. */
const NS_BEHAVIOR = {
  source: {
    href: (rest) => "/source:" + addressPath(rest), // sources/ may nest (per-segment, like raw:)
    filePath: (rest) => `sources/${rest}`,
    label: (rest) => rest.replace(/_/g, " "),
    exists: () => true, // not prefetched
  },
  raw: {
    href: (rest) => "/raw:" + addressPath(rest),
    filePath: (rest) => `raw/${rest}`,
    label: (rest) => rest, // raw paths are shown verbatim — underscores are real
    exists: () => true, // operator-owned; not prefetched
  },
  ann: {
    href: (rest) => annotationHref(rest),
    filePath: (rest) => `annotations/${rest}.md`,
    label: (rest) => rest.replace(/_/g, " "),
    exists: (rest) => docKnown(`annotations/${rest}.md`),
  },
  wiki: {
    href: (rest) => "/" + addressPart(rest),
    filePath: (rest) => `wiki/${rest}.md`,
    label: (rest) => rest.replace(/_/g, " "),
    exists: (rest) => docKnown(`wiki/${rest}.md`),
  },
};

/* A namespace this script has nothing particular to say about (the journals'
   months, log: and facts:, and each kind of entity's): what the server's namespaces
   (GET /namespaces.json) say of it is enough. */
function plainBehavior(rec) {
  return {
    href: (rest) => "/" + rec.prefix + addressPath(rest),
    filePath: (rest) => `${rec.directory}/${rest}${rec.suffix || ""}`,
    label: (rest) => rest.replace(/_/g, " "),
    exists: () => true, // not prefetched
  };
}

function federatedBehavior(name, dir) {
  return {
    href: (rest) => `/${name}:` + addressPath(rest.replace(/ /g, "_")),
    filePath: (rest) => `${dir}/${rest.replace(/ /g, "_")}.wikitext`,
    label: (rest) => rest.replace(/_/g, " "),
    exists: () => true, // fetched on demand
  };
}

const NS = {
  registry: [], // populated by init() from namespaces.json

  specials: {
    index: {
      // "/" is home: the index here, but in a share the page that was shared. The
      // index itself is always at /index.
      href: "/index",
      path: "index.md",
    },
    // the journals: a file a month (log:2026-12); the special alone is the newest
    log: { href: "/log", path: "log/" },
    facts: { href: "/facts", path: "facts/" },
    // the Datalog explorer over graph/db.json (the UI document graph); no backing file
    graph: { href: "/graph", path: null },
  },

  async init() {
    const records = await fetch("/namespaces.json").then((r) => r.json());
    this.registry = records.map((rec) => ({
      ...rec,
      dir: rec.directory,
      ...(rec.federated
        ? federatedBehavior(rec.name, rec.directory)
        : NS_BEHAVIOR[rec.name] || plainBehavior(rec)),
    }));
  },

  byName(name) {
    return this.registry.find((ns) => ns.name === name);
  },

  parse(ref) {
    ref = ref.trim();
    for (const ns of this.registry) {
      if (ns.prefix && ref.startsWith(ns.prefix)) {
        return { ns, rest: ref.slice(ns.prefix.length).trim() };
      }
    }
    return { ns: this.byName("wiki"), rest: ref };
  },

  /* specials may carry a #anchor (e.g. facts#<id>): resolve the base special and
     keep the anchor on the URL so the view can scroll to it. */
  href(ref) {
    ref = ref.trim();
    const h = ref.indexOf("#");
    const base = h === -1 ? ref : ref.slice(0, h);
    if (this.specials[base]) {
      return (
        this.specials[base].href +
        (h === -1 ? "" : "#" + addressPart(ref.slice(h + 1)))
      );
    }
    const { ns, rest } = this.parse(ref);
    return ns.href(rest);
  },

  exists(ref) {
    ref = ref.trim();
    if (this.specials[ref.split("#")[0]]) {
      return true;
    }
    const { ns, rest } = this.parse(ref);
    return ns.exists(rest);
  },

  label(ref) {
    ref = ref.trim();
    if (this.specials[ref.split("#")[0]]) {
      return ref;
    }
    const { ns, rest } = this.parse(ref);
    return ns.label(rest);
  },

  /* inverse of filePath: "wikipedia/S.wikitext" -> "wp:S", "wiki/r.md" -> "r" */
  refForDocPath(path) {
    for (const ns of this.registry) {
      const pre = ns.dir + "/";
      if (path.startsWith(pre) && (!ns.suffix || path.endsWith(ns.suffix))) {
        return (
          ns.prefix +
          path.slice(pre.length, ns.suffix ? -ns.suffix.length : undefined)
        );
      }
    }
    return null;
  },
};
