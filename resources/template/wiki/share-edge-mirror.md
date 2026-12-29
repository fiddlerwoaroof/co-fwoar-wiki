# Share edge mirror

**Status: deployed 2026-11-22 (slices 1–2; slices 3–4, offline search and graph, built and
tested locally); share links verified readable with the tunnel and server stopped (the author's instruction).** A Cloudflare
Worker that keeps a copy of each share link in R2, so that `/s/<name>/` links stay readable while
the laptop running the [[viewer]] server sleeps (the author's instruction). The laptop announces a
change with a macaroon-signed POST; the Worker pulls that one share through the tunnel, as any
visitor would, and serves it from R2 from then on. Written in ClojureScript, like the
[[graph-store]]'s node CLI (the author's instruction); built at the operator's request
(the author's instruction).

## The flow

(the author's instruction)

1. The laptop server POSTs the Worker a notification that there is a new share link (or that one
   changed or was revoked), signed with a macaroon.
2. The Worker checks the macaroon, which proves the server is asking. That is the **only** auth
   in the protocol.
3. The Worker GETs the share's sitemap, `/s/<name>/api/sitemap`, through the tunnel.
4. It GETs each file in the sitemap, the same public share URLs any visitor could fetch, and
   stores them in R2 under the share's name.

## Background

- Share links are served by the [[clojure-backend|JVM server]]'s share listener (`--share-port`),
  published through a **named** Cloudflare tunnel run by token on the operator's own zone
  (the author's instruction).
- A share's name stands for a capability token (`wiki.cap`): `allow read`, `ref` caveats naming
  the pages, `mode page|viewer`, optionally `before`. Its page set is fixed when the link is made
  (`wiki.share`), so later syncs change content, never coverage.
- The server cuts the viewer's data down to a share (`share/scoped-data`: catalog, backlinks,
  `index.md`; `share/scoped-db`: the graph snapshot) and answers its search and graph queries over
  just those pages.

## Design

### Pull through the tunnel

The shared pages are already reachable over the tunnel, so the Worker pulls them exactly as a
visitor would. It needs no credential for the laptop and no upload path (the author's instruction).
Only the share is pulled, never the whole wiki (the author's instruction).

`GET /s/<name>/api/sitemap` (in `share-get`, `libs/wiki/src/wiki/server.clj`) lists what the share serves:

```
{ "generation": "…", "mode": "viewer", "root": "alpha", "before": null, "pages": 2,
  "entries": [ {"path": "alpha?source=true", "sha256": "…", "type": "…", "size": 123}, … ] }
```

- **Page mode:** one entry, `""`, the standalone page.
- **Viewer mode:** **each covered page's own address** (`alpha`, `source:Foo.txt` — the
  viewer's shell with the page drawn in it by its view; see *Pages drawn by their views*
  below), the covered pages' files (`alpha?source=true`; a raw file's at `raw/…` too), `index` (the shell with the share's index drawn), `namespaces.json` (the namespaces as
  the server makes them, less every kind of entity that asks an operation of its own: the
  mirror is given them with the share, as it is given everything — the author's instruction), the scoped `catalog.json`, `backlinks.json` and `index.md`,
  `graph.json` (the graph snapshot cut down to the share, `share/scoped-db`, in
  `graph/db.json`'s shape), `search.json` (the search index cut down to the share's documents,
  its statistics the share's own), `neighbours.json` (what is like each covered page among
  the covered pages, by the embeddings as committed: for the `:neighbours` capability of a
  view drawn in the browser — `ticket:e48e9848`, the author's instruction, [[moldable-ui]]), and every viewer file (from the viewer
  directory, or the jar's `viewer/` entries).

Each entry is hashed from the very response the share listener gives for that path, so the
Worker can verify each fetched file against the sitemap. An entry that is a file of the
knowledge base (a covered page's own file) says so (`"file": true`),
and the sitemap carries `scripts`, the SHA-256 hashes of the frame's own inline scripts under
this share — what the mirror needs to answer with the server's policy (Serving, below;
`ticket:9adb8810`). Both are part of what `generation` is a hash of, so a mirror made before
them syncs again. `generation` is a hash of the entries
and the share's mode, root and expiry, so it changes exactly when something the share serves
does. A covered page's route is answered with its own entry; `index` serves every other viewer
route. (Per-page shells were once left out, since rendering one could start summary
generation: a share's rendering never starts a model call — `seed?` false — so they are in.)

### Pages drawn by their views

(the author's instruction: "rebuilding share links using the page view renderer. I think the worker
should just be able to pull the HTML"; the author's instruction: "the only way access is granted to
anything is via unforgeable capabilities".)

A share link used to be drawn in the browser by the hand-written viewer, from the page's
Markdown. It is now shown by the same views as everywhere ([[moldable-ui]], `ui/page.edn` and
the rest), drawn by the server:

- `GET /s/<name>/<ref>` answers the shell with the page's regions in it (`wiki.server/page-view`,
  the one function the ordinary route uses too), then moved under the share's prefix
  (`rebase`), so every link in the page stays inside the share.
- **The share token is the authority.** The drawing reads a page's text only through a
  function that asks the token (`cap/permits?` — op `read`, the ref, its namespace), and the
  graph only as the snapshot cut down to the pages the token lists (`share/scoped-db`). The
  share's own index is `index.md` cut down the same way. Nothing ambient is consulted: a page
  outside the share is neither drawn nor named (not in backlinks, the graph panel or the
  catalog), which `test/edge/run.sh` checks with a private page that links to a shared one.
- **The Worker pulls that HTML and needs no change**: the page's address is one more sitemap
  entry, hashed like any other, fetched and served by path. Laptop and mirror answer a page's
  address byte for byte the same.
- **A link followed inside a share** asks for the next page's own address and adopts what is
  drawn in it (`wiki.ui.client/drawn-page`): the article, the rail, the notes, the graph
  panel, and the command table. So a share asks for nothing the mirror does not hold — no
  `/api/ui/…`, no Markdown.
- **Search results inside a share are the search view, drawn in the browser**
  (the author's instruction). The mirror answers a search (`/api/search`) but draws nothing, so the
  browser draws `ui/search.edn` itself with the framework's own renderer
  (`wiki.ui.local/page`; [[moldable-ui]]): the hits come from the share's `/api/search`, and
  are shaped into cards by the code the server uses (`wiki.views/search-hits`) from the
  share's `catalog.json`, its `graph.json` and the text of each hit. The document to draw
  comes from one more sitemap entry, **`ui.json`**: the UI documents a share draws itself
  (`search`, `preview` and `similar`, as written) and only the composite components they use — a share is told nothing
  of the other UIs here. No Worker change was needed for this either.
  **A link's card** is drawn the same way (`ticket:3a65e466`, the author's instruction):
  `ui/preview.edn` by `wiki.ui.local/page`, the page's entry from the share's `graph.json`
  and its opening from the page's own file (`wiki/<ref>.md`), which the share serves and the
  mirror keeps — a share answers no `/api/markdown`, so inside one the renderer reads a
  page's text from its file. `test/edge/browser.mjs` draws one from the laptop and from
  the mirror.
  **The pages most like one** are drawn the same way (`ticket:111f6829`,
  the author's instruction): the command *Similar pages* goes to `/s/<name>/similar/<ref>`,
  where `ui/similar.edn` is drawn by `wiki.ui.local/page` from the share's
  `neighbours.json` — what is like the page **among the pages the share covers**, and
  no others (the author's instruction: "as long as the list is scoped by the capability").
  The address is not a sitemap entry: it is answered with the index shell, like any
  viewer route that is not a covered page, and the script draws the view. (A similarity
  is still anchored on the whole knowledge base's vectors; only what is named is cut
  down — [[moldable-ui]].)
- Whatever has no view still falls back on the hand-written script.
- **A share offers only what it serves** (the author's instruction; [[viewer]], "Sharing"): the
  frame's links are drawn under the framework's `:opens` capability, which the server binds
  for a share (`wiki.server/share-opens`: its index, the pages it covers, the pages like
  one). Its frame links to its index alone — not the journals, the graph explorer, the list
  of UIs, the ingest queue or the tickets, which a share never serves — so no link tells of
  what lies beyond it, and the mirror keeps those drawings as the laptop made them. An
  address it does not cover is answered by the mirror with the index's drawing; there the
  bar offered the page's *Edit*, *Share* and *Refine* (the author's instruction), now hidden by the
  command loop where no page is shown. The laptop now answers such an address the same way
  (it drew the frame alone, empty, for a viewer address the share does not cover), so laptop
  and mirror say the same there too. `test/edge/run.sh` checks the links from the laptop and
  the mirror; `test/edge/browser.mjs` the bar at such an address, and that `/graph` says why
  it is not shown as a notice, without a drop cap, and offers no designing.
- **A raw file that is text, cited by a covered page, is covered with it**
  (the author's instruction): `wiki.share/closure` reaches a raw Markdown or plain-text file a page
  links to as it reaches an extracted source — a page here cites a raw Markdown file
  directly, where another kind of file is cited by its extraction — and one cited by the
  last level is covered too, as one more level: a citation comes with the page that makes
  it. Nothing is reached through such a file (one shared as the root still leads on). Other
  raw files (a PDF as it was given) are still covered only when listed. It is drawn by its
  view at its own address, as the laptop draws it, and the mirror keeps that drawing and the
  file. **A share's pages are fixed in its token when it is made**: a share made before this
  does not gain the files its pages cite; make it again (`bin/wiki share REF --depth N`, then
  revoke the old one) for them to be in it.
- Cost: a sync draws every covered page once, about 30 ms each; the sidebar catalog is drawn
  once per snapshot, not per page. Measured on the largest share here (318 pages, 696
  entries) the sitemap takes about 6 s.
- **Every share request was quadratic in the share's size, and no longer is.** `share/scope`
  asked the token about each listed page on each request, and each question parsed the whole
  list: 35 ms a request on that share, so its sitemap (one request per entry) took over half
  a minute — probably why it was never mirrored. The list a token's text names is now worked
  out once per token; whether the token holds *now* (revoked, expired, its operations) is
  still asked of the token on every request. A request for a file there went from 36 ms to
  1–2 ms.

### No trace of a link that leads outside

**A share serves nothing of a link to what it does not cover but the link's words**
(the author's instruction, `ticket:6466423d`): `[[gamma]]` is served as `gamma`,
`[[gamma|the third one]]` as `the third one`, `[the third](/gamma)` as `the third`, and an
annotation's mark not at all — its note is not shared, so highlights do not show in a
share. A reference a reader is given is one that opens what it names
(the author's instruction); before, such a link was drawn as one to a missing page, and led to
the share's index.

`wiki.page-links/without` does it to the Markdown, so everything made from a page's words
is without them alike: the page drawn, its file (`?source=true`: not the file's own bytes
where something was left out), `index.md`, the summaries and any other text in
`graph.json`, the page's description, and the terms of `search.json` (counted again over
the words as served, so a page is not found by the name of one outside). A share of one
page, shown standalone, holds only itself. What is a link is what the Markdown engine
reads as one; in code, `[[…]]` is changed only where it names something that is there, so
a shell's `[[ -f x ]]` stands. A cached federated page's wikitext is not gone over.

**A page's JSON holds the list of its links** (`Accept: application/json`, `"links"`):
each page it links to that the reader's graph holds, with the address that opens it — under
the share's own address in a share. It is made from `:node/links-to` and
`:node/cites` (what the page's Sources name) for each reader and never stored; the index's and the journals', which the graph does not hold, are read from
their text. Beside it `"source"` is the page's Markdown as this reader is given it
(the author's instruction): in a share, already without the links that lead outside, so that every
link in it is in `"links"`. (A fact's address there is its
own, `/facts%23<id>`: what follows a `#` is never sent to a server.) `test/edge/links-open.mjs` follows every address in it with no other
authority; the mirror answers as the laptop does, with no work of its own: it is sent
pages already without the links.

**The path back through a source's folders** (*sources / gratian-decretum / …*) is links
only to the folders the reader can open: a share serves none, so there it is their names
as plain words. The components that draw it (`:source-title`, `:raw-frame`, `:folder`) ask
the capability `:opens`, as the frame's links do.

### R2, namespaced by share

(the author's instruction)

```
shares/<name>/meta.json       generation, mode, root, before, pages, scripts (the frame's
                              inline scripts' hashes), and the manifest
                              (path → {sha256, type, file})
shares/<name>/blobs/<sha256>  file contents
```

The manifest lives inside `meta.json`, so serving a file costs two R2 reads (meta, blob). A sync
fetches only the blobs it lacks, checks each against its hash, and writes `meta.json` **last**: a
single object write switches visitors to the new generation, and an interrupted sync is simply
never switched in. After the switch, blobs no longer listed are deleted. Revoking deletes
`meta.json` first (R2 is read-after-write and delete consistent, so the link dies at once), then
everything else under the prefix, listing from the start until nothing is left (no cursor is
carried across deletions). The Worker checks `before` from `meta.json` on every request.

### Notification and auth

(the author's instruction, the author's instruction)

- `bin/wiki edge setup --worker URL` mints the **sync base**, a `wiki.cap` token whose one
  restricting caveat is `allow sync` (which the server grants nothing for; it also carries a `note` label), into the hidden `.wiki-edge`.
  `bin/wiki edge base | wrangler secret put SYNC_BASE` gives the Worker the whole base
  token without displaying it.
- A notification is `POST /sync {share, action: sync|revoke}` with `Authorization: Bearer` the
  base narrowed (no secret needed) to `share <name>` and `before <now+15m>`.
- The Worker (`wiki.edge.macaroon`) checks that the token's id and leading caveats are the
  base's, recomputes the HMAC-SHA256 chain from the base's signature over the added caveats
  (`wiki.cap`'s scheme: `sig0 = HMAC(root, id)`, `sig(n) = HMAC(sig(n-1), caveat n)`), requires a
  `share` caveat naming the notified share and a `before` caveat still in the future, and rejects
  any other unknown caveat. Only the Worker checks these tokens, so `wiki.cap` needed no new
  caveats. It reads a token's text and a caveat as `wiki.cap` does, which a fuzzer holds it
  to (below).
- A leaked base lets someone trigger re-syncs and nothing more: it opens nothing on the laptop.
- The Worker pulls only from `ORIGIN`, fixed in its configuration, never from an address named
  in a request. `ORIGIN` can be the share hostname itself, with the Worker attached by a
  **route** on it (a Custom Domain would replace the hostname's DNS record and leave no tunnel
  behind it). On the first deploy the Durable Object's pulls of `ORIGIN` landed on the
  Worker's own route: an alarm's fetch arrives from outside the zone like any visitor's. So
  the object marks its pulls with `X-Wiki-Edge-Pull`, and the route Worker passes marked
  requests to `ORIGIN` from its own context, setting `X-Wiki-Edge-Hop`; a request arriving
  with that header answers 508 rather than looping. The mark grants nothing: the tunnel
  serves the same public share URLs to anyone.
- Replays are harmless: a sync of an unchanged generation does nothing.

Notifications fire on `share` (create, from the CLI or the viewer's share button), `share
--revoke`, on server start, and after each rebuild for **every** live share.

### The two checks are fuzzed against each other

(the author's instruction, `ticket:9adb8810`)

A token is read in two places by two programs: the JVM (`wiki.cap`, over
`co.fwoar.moldable.cap`) and the Worker (`wiki.edge.macaroon`, with WebCrypto). Nothing
is shared between them but the description of a token, so a **differential fuzzer** holds
them to each other: `test/wiki/cap_fuzz.clj` (namespace `wiki.cap-fuzz`) generates a corpus,
asks the JVM's own functions about every case, has the compiled Worker asked the same in
node (`test/edge/cap-fuzz.mjs` calls `edge/dist/worker.js`; it decides nothing), and
compares. Neither check is written again for it.

```
scripts/build-edge.sh                                  # the Worker, once (and after changing it)
clojure -M:test -m wiki.cap-fuzz --seed 7 --count 250000 [--out report.json] [--keep DIR]
clojure -M:test -m wiki.cap-fuzz --suite               # what it found, and a short run
```

A seed makes the same corpus again, byte for byte (the generator signs with ids of its
own; `sound?` holds its chain to the keeper's); a run with no `--seed` prints the one it
took. It exits 1 on any disagreement, printing each kind with the smallest case seen.
`--keep DIR` leaves the corpus and the Worker's verdicts there. 250,000 cases take about
three and a half minutes.

**The corpus.** Three cases in five are tokens: one as the keeper mints it — a
notification as `wiki.edge/notify!` makes one, the base narrowed by any caveats the wiki
writes (every kind: `allow` over the operations, `ns`, `model`, `ref`, `confine`, `act`,
`mode`, `before`, `note`, `endpoint`, `once`, `share`), a token narrowed from a revoked
base, one the root minted apart from the base, one signed by the root over the base's id,
one from another secret — and then, seven times in ten, damaged: its signature's text (14
ways: a digit changed, cut, an odd character, a sign, capitals, another script's digits, a
space), its caveats (reordered, repeated with and without a signature, dropped, edited, an
unknown one signed, one with Unicode or a line break in it signed, thousands of them or
one of 60 kB), its JSON (30 ways: `c` missing, null, an object, a string; a key twice;
text after it; a byte-order mark; an escape for a character; a control character; half a
surrogate pair; nesting 3,000 deep …), its bytes (not UTF-8) and its text (cut, another
prefix, padding right and wrong, the other base64 alphabet, white space, unused bits).
The other two in five are single caveats: `allow` and `note` with every character some
reader takes for white space around the kind and the items, `before` in thirty
spellings of an instant at, one millisecond either side of, and far from the case's time.

**What is compared** is what both claim to decide: what a text decodes to (`decode`
on both sides: the id, the caveats, the signature, or nothing); whether the chain is
whole (`wiki.cap/authentic?`; the Worker's `narrowed` from its base); whether one caveat
holds (`wiki.cap/permits?` of a token carrying it alone, asked as the operation `sync` at
the case's time; the Worker's `holds?`). The Worker's `check` is held to its own pieces
(it allows only what decodes, is narrowed and whose caveats all hold, and refuses beyond
that only for want of a `share` or a `before`), and a sound notification must be allowed.

**Where the two are meant to differ** the generator says so of the case, and the
difference counts as intended only in the direction named:

| Scope | The difference |
|---|---|
| `not-from-base` | the Worker knows one token, its sync base, and takes only what was narrowed from it; the JVM takes anything its root signed |
| `revoked` | the JVM reads `.wiki-revoked`; the Worker has no revocations. A sync base revoked on the laptop is still good at the Worker until `SYNC_BASE` is replaced |
| `share-caveat` | `share NAME` is the Worker's caveat; `wiki.cap` refuses it as any unknown caveat |
| `jvm-only-kind` | `ns`, `model`, `ref`, `confine`, `act`, `mode`, `endpoint`, `once` are `wiki.cap`'s; the Worker refuses each as unknown |
| `before-sub-ms` | the Worker's clock and its reading of an instant are in milliseconds, the JVM's in nanoseconds: within one millisecond of an expiry the Worker refuses first |
| `before-form` | an instant written otherwise than the keeper writes one (`yyyy-MM-ddTHH:mm:ss[.fraction]Z`): the Worker refuses it; the JVM reads what `java.time` reads — an offset for `Z`, lower case, a leap second, `24:00:00`, a year of more than four digits |
| `parser-depth` | JSON nested thousands deep in a key neither reads: where the JVM's reader runs out of stack the token is refused; the Worker's reads it |

In every one the side that differs **refuses**. Anything else is a disagreement.

**What it found**, on the code as it was (seed 9028810, 100,000 cases): 79,225 agreed,
12,749 differed as intended, and **8,026 disagreed**, in 39 of the 108 kinds of case —
2,432 texts the JVM decoded and the Worker did not, 712 the other way, 528 decoded to
two different tokens, 1,350 signatures the JVM took and the Worker refused, 1,400 caveats
the JVM held and the Worker refused, 1,592 the other way, and 12 on which the JVM's
`decode` threw. The same corpus now: 87,364 agreed, 12,636 as intended, none disagreed;
and none in 250,000 more of the same seed.

| Finding | Before | Now |
|---|---|---|
| Text after a token's JSON (any text; a second token) | the JVM read the token, and found it authentic; the Worker refused | no token to either: one text names one token |
| `c` missing, null, `{}` or `""` | a token with no caveats to the JVM; refused by the Worker | no token |
| A control character in a JSON string, unescaped | read by the JVM | no token |
| A byte-order mark; white space inside the base64, the standard alphabet's `+` `/`, padding one short | read by the Worker (`TextDecoder`, `atob`) | no token |
| Bytes that are not UTF-8 | each put its own number of U+FFFD in the string: two tokens from one text | no token |
| Half a surrogate pair in a caveat | signed as `?` by the JVM and as U+FFFD by the Worker: authentic to one only | no token |
| JSON nested 3,000 deep | the JVM's `decode` threw `StackOverflowError`, which nothing caught | refused |
| A signature with an odd character, a sign (`+a` for `0a`), another script's digits, a trailing line break | authentic to the JVM (`Integer/parseInt`, pairs) | refused: pairs of hexadecimal digits only |
| A caveat of two lines (`note a⏎b`, `allow⏎sync`) | held by the JVM, which will not mint one | never holds |
| White space of JavaScript's but not Java's (U+00A0, U+FEFF …) after a kind or an item, and the reverse (U+001C–U+001F) | `allow sync` held by one and not the other | the Worker reads a caveat as the JVM does, character for character |
| An instant `Date.parse` reads and `Instant/parse` does not (a date alone, no zone, `1/1/2099`, 30 February, no seconds, ten digits of fraction, a NUL after it) | held by the Worker | refused |

Every fix refuses more, with one exception: an operation followed by U+001C–U+001F
(`allow sync␟`) now holds in the Worker as it always did on the JVM, since the Worker's
reading of a caveat is the JVM's spelled out (`kind-and-argument`, `trim`). None of this
opened anything: a token that one side misread still needed a whole chain from the root or
the base. What it closes is one token having many texts, and the two programs meaning
different tokens by one text. Each finding is kept as the smallest case that shows it
(`wiki.cap-fuzz-test/regressions`, 40 cases: 32 failed before, 2 are what the two
agreed on and should not have — a signature in upper-case hex, which both found
authentic and both now refuse, a signature being read only as the keeper writes it
(`ticket:9adb8810`; [[clojure-backend]]) — and the other 6 are sound
tokens and instants that must go on being allowed) — the JVM's half runs
with the JVM's tests (`wiki.backend-test`, `the-token-checks-are-fuzzed`), the Worker's
half and a short run (4,000 cases, a fixed seed) wherever the compiled Worker is there
and no older than its source, and `scripts/build-edge.sh --test` runs the suite with the
Worker's half required, then 20,000 cases on a new seed (`CAP_FUZZ_COUNT`,
`CAP_FUZZ_SEED`).

**Left as they are, for the operator to decide** (both sides agree on each, so the fuzzer
is silent): a token still has more than one text — keys in any order, a key twice (the
last wins), keys neither reads, a character as an escape, spaces between JSON's tokens,
capitals in the signature, unused bits in the last base64 character, right padding —
which matters only if something ever keys on a token's text and not its id; the JVM
reads instants the keeper never writes (the `before-form` row); and revoking the sync
base does not reach the Worker. The shared lists' own reading of a grant
(`wiki.edge.lists/role`: its `before` is still `Date.parse`) is the Worker's alone — the
JVM never checks a list's link — so it is outside what is compared.

### An unchanged share costs nothing

(the author's instruction: "the worker should use some kind of ETag scheme … to avoid unnecessary
pulls"; the author's instruction: "push the current etag of the sitemap to the worker when we notify
it".)

- **The sitemap's ETag is its generation.** The server keeps the last sitemap it made for
  each share, with a fingerprint of everything it is made from (`share-state`: the token, the
  address asked at, the graph snapshot, the covered files and summaries, the viewer's files,
  the UIs, the corpus-wide files — times and sizes only, nothing read or drawn). While the
  fingerprint is the same the sitemap is served again as it was; a request with
  `If-None-Match` naming that generation is answered `304`. On the largest share here: 6 s to
  make, 10 ms from then on.
- **A notification says which generation the share is at** (`{share, action, generation}`).
  The server works it out (`share-generation`, through the same cache; for the address the
  mirror last asked at, since a page's shell names its address). The Worker, holding that
  generation with nothing under way, answers `current` and asks the laptop for **nothing**.
  A notification from the command line carries none (no server is there to say); the Worker
  then asks for the sitemap with `If-None-Match`, and an unchanged share is one `304`.
- **A share's generation changes only when the share does.** Two of its files used to change
  at every rebuild, whatever was edited, so every edit anywhere set every share pulling:
  - `graph.json` carried the time the whole graph was built. A cut-down graph's version is
    now a hash of what it holds (`content-…`).
  - `search.json` carried corpus-wide statistics (how many documents there are, their average
    length, how many hold each term). They are now **the share's own** — which also stops a
    share from saying how common its terms are in pages it does not cover. The laptop answers
    a share's search, and `wiki/search` in a share's graph queries, from the same cut-down
    index (`share/scoped-search-index`), so laptop and mirror agree exactly; scores inside a
    share differ from what they were, and from the whole wiki's.
- **From a REPL the server never notifies on its own** — not on start and not after a
  rebuild (`:edge-notify? false`, which `dev/user.clj` passes; the author's instruction): reloading
  code restarts the server, a rebuild soon follows a restart (a ticket written meanwhile, a
  federated page fetched), and each set the mirror pulling every share's pages. `(user/notify-edge!)` does it when wanted and returns how many
  shares answered which status — no names, since a share's name is its permission. Started
  from the command line (`wiki serve`) the server notifies on start and after each rebuild,
  as before. A share made or revoked is told to the mirror at once in both.
- The Worker's part (the conditional request, `current`) needs the Worker **deployed again**
  (`scripts/build-edge.sh`, `wrangler deploy -c edge/wrangler.toml`). The deployed one keeps
  working meanwhile: it ignores the generation in a notification and fetches the sitemap,
  which is now cached on the laptop.

### Durable Objects, one per share

(the author's instruction) Keyed by share name (`idFromName`), each object runs one sync at a time for
its share. A notification marks a sync wanted and sets an alarm; the alarm fetches the sitemap
and plans a job, then fetches files 20 per alarm (a Worker invocation may make only so many
subrequests) until it commits. A notification arriving mid-job is folded into one more pass after
the commit. If the laptop stops answering or a file no longer matches its hash, the job is
dropped; the blobs already fetched stay, and the next notification resumes from them.

### Serving

`GET /s/<name>/**`: read `meta.json`. A share not mirrored (yet), with no `meta.json`, is
passed through to the laptop, which answers while awake, as before the mirror existed (a
revoked share is then simply the laptop's 404). A redirect the laptop answers with is handed back to the
visitor, not followed by the Worker: followed there, `/s/<name>/` would show the viewer under the
root address — its index — instead of the page shared (the author's instruction). Past `before`, 404.
Otherwise:

- `/s/<name>/`: the page (page mode), or a redirect to the root page (viewer mode);
  the share's own index is always at `/s/<name>/index`, and inside the viewer "/" (the wordmark)
  goes to the page shared as the server's redirect does (`wiki.ui.shell`'s `share-home!`, from what `GET /api/session` said at boot — ClojureScript since `ticket:56b20370`; `share.js` is gone);
- a path in the manifest: its blob, with an `ETag` of its hash (`If-None-Match` answers 304);
- a covered page's address in another form (`wiki.forms/choose`, the server's own rule:
  [[clojure-backend]], *A ref's file is a form of the ref*; `ticket:65f104f2`): its file, or
  what the share's `graph.json` says of it. The file of a page the share does not cover is 404;
- `api/session`, `api/models`: fixed answers;
- `api/graph`: answered from the share's `graph.json` by the server's own code
  (`wiki.graph.api/graph-call`, `wiki.views` for `fn=render`, both `.cljc`), with
  `X-Wiki-Edge: mirror`; `fn=meta` carries the sync time as `Last-Modified`;
- `api/search`: answered from `search.json` by a ClojureScript port of `wiki.fold` and
  `wiki.search`'s BM25 (same arithmetic and tie order; the statistics are the share's own,
  as the laptop's are for a share). Lexical only, as the laptop answers a share;
- any other `api/…`: passed through to the laptop while it answers, else `503`;
- any other viewer route: the `index` shell.

Responses carry the share listener's `Referrer-Policy: no-referrer` and `X-Robots-Tag: noindex`.

**What the mirror answers tells a browser what the server's answer does** (`ticket:9adb8810`,
the author's instruction; [[clojure-backend]], "What a browser may run"). The policy is one
definition, the portable `wiki.headers` (`libs/wiki/src/wiki/headers.cljc`: the policy as
data, `guard`, `file`, `viewer-policy`), compiled into the Worker and called by the server —
the Worker holds no text of a policy of its own (a list's page aside, which is not the
viewer's). Everything it answers has `X-Content-Type-Options: nosniff`; a page of the viewer
(a covered page drawn, the `index` shell, a page share's page) has the viewer's
Content-Security-Policy, equal to the server's for the same address to the byte; a covered
raw file that is HTML, SVG or XML is sandboxed, and one of a script's type is text; JSON and
text — a blob, the fixed answers, the Worker's own search and graph answers, a 404 — carry
`default-src 'none'`. What is passed through to the laptop keeps the laptop's headers.

**The hashes come from the server, never from the page kept.** The policy allows the
frame's own inline scripts (the import map; the line that sets the share's base) by their
SHA-256. The mirror keeps each page as the server drew it, and in that HTML a `<script>` the
page's Markdown wrote stands beside the frame's: a Worker that hashed the inline scripts of
what it serves would allow exactly the script the policy is there to stop. So the server
takes the hashes of the frame alone, before any page is drawn into it
(`wiki.server/shell-script-hashes`, under the share's base), and sends them once in the
sitemap (`scripts`); the Worker keeps them in `meta.json` and puts them in the policy —
only what is a hash source (`'sha256-…'`) is put in, whatever `meta.json` holds. Which
entries are the knowledge base's files it is told the same way (`file`), not left to guess
from a path. A mirror synced before the sitemap carried them allows no inline script until
it syncs again (the page still reads: scripts enhance, they do not draw); the new fields
change every share's generation, so the next notification — the server's start notifies
all — brings them.
Visitors are let in by the presence of `meta.json`: as on the laptop, the name is the
permission. A recipient can no longer narrow a link themselves.

### Guessing a name

A share's name is its secret, and since `facts#654ae35d` a new one holds 130 bits
([[clojure-backend]], "A share's name is its secret"): the laptop makes it, the Worker
never does, and the Worker takes any name of `[A-Za-z0-9_-]` up to 4,096 characters, so
the longer names needed no change here. A share made before keeps its five-word name
until the operator reissues it (`bin/wiki share --reissue NAME`), which tells the
mirror to drop the old name's copy (a `revoke`) and pull the new one (a `sync`); if the
Worker cannot be reached then, the command says so and `bin/wiki edge notify OLD
--revoke` is run again later — until it is, the mirror still answers the old name.

What the mirror does about guesses:

- **The lookup is one read of R2 by key** (`shares/<name>/meta.json`): the Worker
  compares no name with another, so there is no comparison of its own whose time could
  tell a prefix.
- **A name not mirrored is passed through to the laptop**, so a wrong guess made at the
  mirror is a miss at the laptop, counted by the laptop's limit (`wiki.share-limit`) — as
  whose, depends on the header the laptop was told. Behind Cloudflare's tunnel that is
  `CF-Connecting-IP`; that a Worker's pass-through in the same zone carries the
  visitor's address there, and not Cloudflare's own, is Cloudflare's documented
  behaviour and **has not been checked on the deployed mirror**. If it carried one
  address for every visitor, a guesser could get the mirror's pass-through blocked for
  ten minutes at a time: shares already mirrored are served from R2 and are not
  affected, and the mirror's own pulls of a share it has pulled before go on (a source
  keeps reading what it had opened), but a new share's first pull would wait.
- **Nothing in the Worker limits the rate.** It has no state shared between requests
  but R2 and the Durable Objects, and counting misses in either would cost a write for
  every guess. Cloudflare offers two things, and both are configuration the operator
  makes, not code: a **rate limiting rule** on the zone (Security → WAF: requests to
  `/s/*` answered 404, counted by address, blocked for a period), which needs no change
  to the Worker; and the Workers **Rate Limiting binding**, which would need a new
  binding in `wrangler.toml` and is not used. Neither is set up by this repository.

## Shared lists

A list several people change, such as a wishlist, with items that one of them may claim
(the author's instruction; asked for as a wishlist site whose state syncs back and forth through
Cloudflare, to drive the shareable side of the UI framework: the author's instruction). Deployed 2026-12-19 by the operator (the author's instruction): the Worker serves the list page's shell at `/l/<link>` with its headers (the CSP above, `no-referrer`, `noindex`) and its files under `/l/`, and holds the rooms (`ListRoom`, migration v2).

**Who decides what** is said, not left to where the code runs (the author's instruction,
the author's instruction):

| | Authority | Copies |
|---|---|---|
| who may do what | home: the wiki that made the list | the room, as home last signed it |
| whether an item is claimed | the room: one Durable Object for each list (the author's instruction) | none |
| what is on the list | whoever has a link to edit it | every copy, brought level |

- **The list** is a set of items whose fields each carry a stamp, the later winning; an item
  removed stays so. Copies merge in any order (`co.fwoar.moldable.shared-list`). Claims are
  not in it: they must be exclusive, so one place grants them, online (the author's instruction).
- **Grants.** Home says every grant there is, whole, numbered and signed
  (the author's instruction); the room checks it by home's public key (`HOME_KEY`), and can make none
  (the author's instruction). An earlier statement sent again is refused. One that lets anybody claim
  must name, under `authority`, the peer that decides claims, by the id of the room's own key.
- **A link is a macaroon** (the author's instruction): `/l/<its id>#<token>`, with `allow list-edit` or
  `allow list-claim`, operations the wiki's own server does not have. Its holder may narrow it
  (`before TIME`) and pass that on; a caveat not known opens nothing. The room keeps the tokens
  themselves, which checking a narrowed one needs.
- **No link tells of another, nor of any peer** (the author's instruction, the author's instruction): each has an
  address unrelated to the rest; what an editor sends is stamped again as the room's own; who
  may edit is never told that claims exist; a link ended, one never made and a wrong token are
  answered alike.
- **What is done is recorded in the same write** (the author's instruction): when, by which link, and
  what was there before. Only home may read it, by a request it signs, and the answer is signed
  by the room. Home keeps what it has read. It can show what it was told, not that nothing was
  left out.
- **A claim says nothing of who made it** (the author's instruction): no name is asked for or kept, and
  the link to claim is one for everybody. That there are claims home is told only if it asks,
  since the list may be its owner's own.
  Cloudflare's own invocation logs are kept on (the author's instruction): they hold each request's
  address, time and where it came from, and so could tell by timing whose a claim was, to whoever
  reads them.

- **The page** is a moldable UI ([[moldable-ui]]). `GET /l/<link>` is the same for every link,
  since what it opens is said after the `#`, which a browser does not send; its script
  (`wiki.ui.list`) asks for the list, makes a small graph of it and draws one of two documents
  (`wiki.list-page`, `libs/wiki/resources/wiki/lists/`): to edit, or to claim. An editor's
  browser keeps a copy of its own, so a change made away from the network is sent later; a
  claim is never made there first. A claimer's keeps a secret made at random, by which a
  claim is its own: in another browser it is somebody else's. An address is made a link only
  where it begins `http://` or `https://`, and no script but the page's own runs.
- **Which peer decides what is a relation in the graph** (`wiki.peers`): an
  `authority:<list>/<what>` is `:authority/over` a thing, `:authority/of` a list, and names the
  one `:authority/peer`. It is derived from the lists home keeps; a transaction filed or staged
  that asserts it is refused. It is local state, in no commit, read only under the operation
  `share`, and by no model at all (`wiki.restricted`, [[clojure-backend]]).
- **The owner's side is a moldable UI** (the author's instruction): the document `lists`
  (`/ui/lists`) shows the lists home keeps, and in each (the views `shared-list-brief`,
  `shared-list-card`) what is on it, its links by whom they are for, what they may do and
  until when, and its record as last brought home; a thing or a link opened by a click shows
  what can be done to it (`shared-item-card`, `shared-link-card`). Every move of `wiki list`
  is a command of the table — `create` (the document's, in the toolbar while it is shown),
  `list-add`, `list-remove`, `list-link-edit`, `list-link-claim`, `list-address`,
  `list-unlink`, `list-sync`, `list-claims`, `list-close` — each needing `share`, asking
  what it lacks in a sheet (the views that accept them, `shared-*-values`), saying by its
  `:when` where it applies (a list closed takes none; this wiki's own link is neither given
  out nor ended). All are one effect, `shared-list`, and one route, `POST /api/list`, which
  does it as the command line does (`wiki.lists/act!`); the Mac and iOS apps do the same
  effect through the core.
  For this the lists are in the graph further, under the same restriction: a thing on a list
  (`shared-item:<list>/<h>`), a link (`shared-link:<list>/<h>`, its role, whom it is for,
  when it was made and runs out) and a line of the record (`shared-entry:<list>/<n>`), where
  `<h>` is a digest of the item's or the grant's own id — an editor writes the one, and the
  other is the path of the link's address.
  **A link's token and address are in no drawing.** A link is a permission, and no token is
  ever written into a drawing ([[moldable-ui]]): so the graph has none, and the command
  that makes a link, or asks for one there is (`list-address`, "Copy the link"), is
  answered it alone. The browser copies it and shows it once, in a sheet over the UI, to
  copy by hand where the clipboard is refused; a native port copies it and says so. Nothing
  keeps it: closed, the sheet is gone, and the drawing never held it.
  **Nor is a claim**: the record brought home has none, and `list-claims` (asked to confirm
  first, since the list may be the owner's own) reads the whole record from the room and
  shows it once in the same way, keeping nothing — as `log --claims` prints it.

`spec/lists/Grants.tla` is a model of the grants, their ending and what a claim may rest on
([[sync-spec]]).

The Worker's side is `wiki.edge.lists`, what is asked and answered
`co.fwoar.moldable.shared-room`, and home's `wiki.lists` (`bin/wiki list`,
[[command-reference]]; and `/ui/lists`). `test/edge/lists.mjs`, `test/edge/lists-home.mjs`, `test/edge/lists-browser.mjs` (three people, each with
a browser of their own) and `test/wiki/peers_test.clj` hold them to the above — the last also
the owner's UI's route, against a Worker it makes in the test, and `test/ui/e2e.mjs` ("the
owner's lists") the page, its sheet and an address shown once.

## Code

**Laptop (Clojure):** the sitemap route in `libs/wiki/src/wiki/server.clj`; `wiki.edge`
(`libs/wiki/src/wiki/edge.clj`): `edge setup | base | notify NAME… [--revoke] | --all`, `notify!`,
`notify-async!`, `notify-all-async!`; hooks in `share/run` (create, revoke, synchronous, since
the command exits right after), the server's `/api/share`, its start, and `reindex!`.

**Worker (ClojureScript):** `libs/wiki/src/wiki/edge/worker.cljs` (fetch handler, sync, serving) and
`libs/wiki/src/wiki/edge/macaroon.cljs` (token checking with WebCrypto), using ClojureScript's `^:async`
functions. shadow-cljs build `:edge`, `:target :esm`, `:simple` optimizations (the code is all
interop on Cloudflare's objects, whose property names `:advanced` would rename), output
`edge/dist/worker.js` (gitignored), built by `scripts/build-edge.sh` — with the files of a
list's page, `edge/dist/public/l/`, which Cloudflare serves as they are. `edge/index.mjs` exports
the fetch handler and the `ShareSync` Durable Object class (Cloudflare wants a JavaScript class)
and calls into the compiled code; `edge/wrangler.toml` binds R2 (`BUCKET`), the objects
(`SHARES`, SQLite-backed) and `ORIGIN`, with one secret, `SYNC_BASE`.

**Test:** `test/edge/run.sh` (its three ports from the environment — `EDGE_E2E_PORT` and the two after it, default 18788–18790, `ticket:7c118ec0`, the author's instruction, [[command-reference]]; 71 checks, and `test/edge/browser.mjs`: the share read in
headless Chrome from the laptop and, with the laptop stopped, from the mirror — a page shown
by its view as it arrived, a link followed asking only for the next page's address, back, the
index, the share's home, and *Similar pages* drawn from `neighbours.json` naming only what the share covers; skipped where there is no Chrome) runs a throwaway knowledge base (its vectors written by hand, `test/edge/embeddings.mjs`: nothing is embedded) and the real server with a share
listener, and the compiled Worker in node (`test/edge/worker-host.mjs`, with in-memory R2,
Durable Object storage and alarms). It covers token refusal, viewer and page shares matching
the laptop byte for byte, 304s, no-op resyncs, an edited page re-pulled and its old blob dropped,
search, graph queries and all four renders matching the laptop's (`test/edge/same-json.mjs`;
Datalog result sets compared unordered, since the JVM and JavaScript iterate them
differently), serving, searching and querying with the laptop stopped, and revocation (the JVM-minted token checked by the Worker). It
covers the policy (`ticket:9adb8810`): `alpha`'s Markdown holds a `<script>` and an `onerror=`
handler; the mirror's `Content-Security-Policy` for a page, the index shell and a page share
equals the laptop's, `test/edge/policy.mjs` checks that it allows every inline script of the
frame by hash and not the page's, every answer has `nosniff`, a raw HTML file shared by name
is sandboxed and a raw script is text by both, the policy is still sent with the laptop
stopped, and in Chrome the script and the handler are in the document and did not run — from
the laptop and from the mirror (before the Worker sent the policy, both ran at the mirror's
address). It
does not exercise Cloudflare itself; that was checked by the deploy (see the status above).
`scripts/build-edge.sh --test` first fuzzes the Worker's token check against the JVM's
(`clojure -M:test -m wiki.cap-fuzz`, above), which needs no port.

## Slices

1. **Page mode end to end:** done.
2. **Viewer mode, static files:** done; search and graph pass through to the laptop when it
   answers.
3. **Graph queries offline:** done. `wiki.views` became `.cljc` and the graph functions moved
   to `wiki.graph.api` (`.cljc`), which `wiki.web` now calls. ClojureScript's datascript
   resolves no symbols in queries, so `wiki.edge.query` installs the JVM's hook (`*granted*`,
   for `wiki/search`) and narrows the built-ins and aggregates to `wiki.graph.core`'s lists,
   refusing to load if either did not take. The parsed snapshot is cached per share and
   content hash. Under `:simple`, an ES module would assign datascript's namespace root
   undeclared (a strict-mode error), so the build prepends `var datascript;`.
4. **Search offline:** done, as a ClojureScript port rather than shared `.cljc` (the JVM's
   search is untouched); the end-to-end test checks the two agree.

## Deploying

1. `scripts/build-edge.sh`.
2. Create the R2 bucket (`wiki-shares`), set `ORIGIN` in `edge/wrangler.toml` to a tunnel
   hostname that reaches the share listener (the share hostname itself is fine), and a route
   (not a Custom Domain) for the Worker on that hostname.
   **Deploy the Worker before the server is restarted** when both change how files are named:
   a Worker from before `ticket:65f104f2` cannot pull `alpha?source=true`, so its syncs fail
   and it goes on serving the copy it has; the new one serves the old copies as they are.
3. `wrangler deploy -c edge/wrangler.toml` (wrangler comes from the flake's dev shell, `pkgs.wrangler`).
4. `bin/wiki edge setup --worker https://<worker>` and `bin/wiki edge base | wrangler
   secret put SYNC_BASE -c edge/wrangler.toml`.
5. `bin/wiki edge notify --all`.
6. For shared lists: `bin/wiki list key | wrangler secret put HOME_KEY -c edge/wrangler.toml`
   (the key is the public half of `.wiki-home`, so nothing secret is printed). Without it the
   Worker grants no list.
7. For shared lists, too: let the zone's WAF rule pass `POST /lists/<id>`, `/lists/<id>/peer`,
   `/lists/<id>/log` and `POST /l/<id>` beside `POST /sync` (see Open questions).

## Alternatives considered

- **Cloudflare's cache** (cache rules overriding the server's `no-store`, Tiered Cache, Cache
  Reserve): copies are per data centre and evictable, viewer-mode API answers vary by query, and
  revocation would lag until a purge. Always Online is ruled out: it involves the Internet
  Archive, and a share's name is its permission.
- **Mirroring the whole wiki** from a corpus-wide sitemap (about 60 MB, 1,450 files): dropped for
  per-share pulls (the author's instruction, the author's instruction).
- **Push** (the laptop PUTs missing blobs): unnecessary, since shares are already reachable over
  the tunnel (the author's instruction).
- **Cap'n Web** (the author's instruction): its best offer, a laptop-initiated connection with no
  inbound route, needs a JVM implementation that doesn't exist; Worker–object calls already use
  Cloudflare's native RPC.
- **A shared `.cljc` macaroon library:** the Worker's check is ClojureScript only; the end-to-end
  test checks it against tokens minted and narrowed by the JVM `wiki.cap`, and the fuzzer
  holds the two to each other on every text (Notification and auth).

## Open questions

- Settled by the deploy: the route Worker's pass-through to its own hostname reaches the
  tunnel (pulls marked `X-Wiki-Edge-Pull`, see Notification and auth). Had it answered 508,
  the fallback was a second tunnel hostname for `ORIGIN`.
- The zone's WAF rule allowing only GET and HEAD on the share hostname needs exceptions for
  `POST /sync`; for home's requests of a list, `POST /lists/<id>`, `/lists/<id>/peer` and
  `/lists/<id>/log`; and for the browsers that edit or claim, `POST /l/<id>`. Without them
  Cloudflare answers those with its own HTML 403 ("Sorry, you have been blocked") and the
  request never reaches the Worker: `wiki list`, and the lists' UI, say so — an answer that is
  not the Worker's JSON is said to be Cloudflare's refusal, likely this rule, not a wrong
  `HOME_KEY`.
- Settled: Cloudflare Web Analytics injected its beacon into HTML pulled through the zone, breaking the
  hash check; the server and Worker now send `Cache-Control: no-transform`, which stops it.
- Later, optionally: put the `ORIGIN` hostname behind Cloudflare Access so only the Worker
  reaches the laptop. That would add a second credential (an Access service token on the
  Worker's pulls), which the protocol otherwise does without.
- Durable Object and R2 limits on the operator's Cloudflare plan.
- raw/ files listed explicitly in a share are pulled like any other entry, including LFS PDFs.
- The files of a list's page (`edge/dist/public/l/`) are served by Cloudflare as they are,
  not by the Worker: they carry no `nosniff` of the Worker's. The page itself has a policy
  of its own (Shared lists).
- A stylesheet among a share's covered raw files could still be named by a page's Markdown
  (`style-src 'self'`): styles are not scripts, and the policy allows the origin's own.
- The deployed Worker must be deployed again (`scripts/build-edge.sh`, wrangler) to send the
  policy: until then the mirror answers as before.

## Sources

- `facts#654ae35d` (operator: share names should be longer)
- [[facts#f9185601]] (this documentation came with the tool)
