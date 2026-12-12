/* Inside a share, and what this session may do.

   A share link (bin/wiki share; src/wiki/share.clj) lets someone without a token
   read one page, or a sub-wiki. Making one is the command share-page (the toolbar's
   Share): its sheet is the view ui/components/share-page-values.edn, and what the
   link would cover is drawn, to prune, by the :share-coverage component
   (src/wiki/ui/share.cljs). Nothing of that is here any more.

   What is left: GET /api/session at boot — the operations of this session's
   capability, handed to the command loop (app.js: sessionOperations), and, inside
   a share, the page that was shared. */

/* global NS, WIKI_BASE, route */
/* exported initShare, shareHome */

const share = {
  ops: [], // what this session may do
};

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

async function initShare() {
  try {
    const session = await (await fetch("/api/session")).json();
    share.ops = session.ops || [];
    share.home = session.share?.root || null; // inside a share: the page shared
  } catch {
    share.ops = [];
  }
}
