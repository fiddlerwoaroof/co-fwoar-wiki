(ns wiki.share
  "Share part of the wiki by link: one page on its own, or a sub-wiki grown from a
  page by following its links.

    share REF [--depth N] [--mode page|viewer] [--without REFS] [--expires WHEN]
              [--note TEXT] [--base URL]
    share --list
    share --revoke NAME
    share --reissue NAME

  prints a link, <base>/s/<name>/, where <name> is two random words and
  twenty-six random letters and digits (plum-otter-k3v9…): 130 bits from the
  system's generator, in the letters and digits alone (`new-name`). The name is
  the permission: whoever has
  the link can read what it covers, with no sign-in, and nothing else. Behind
  the name is a capability token (wiki.cap) carrying `allow read`, a `ref`
  caveat naming exactly the pages covered and, with --expires, a time limit;
  names and their tokens are kept in the hidden file .wiki-shares, which the
  server never serves. (/s/<token>/ works too, for a token narrowed by hand
  with `cap attenuate TOKEN --ref a,b`.)

  --mode page (the default at depth 0) shares the one page, rendered on the
  server as a plain, self-contained page: no viewer, and every wiki link turned
  into text.

  --mode viewer (the default at any other depth) shares the sub-wiki: the page and the wiki pages reachable from it
  REF is a wiki page, or a source:, raw: or cached federated page (wp: &c.);
  the pages added by --depth are wiki pages and extracted sources, found
  in at most N links (with the raw Markdown or text files they cite, wherever they are) — less the pages named by --without and whatever was
  reachable only through them — fixed when the link is made — pages linked later are not
  included, and a later edit cannot widen what an old link reaches. The link
  opens the full viewer under its own address, /s/<name>/<page>, so each share
  is a site of its own; the server gives it only the covered
  pages: the catalog, backlinks, search index, index page and graph are each
  cut down to them, and everything else — other pages, sources, raw documents,
  federated pages, annotations, facts, the log, embeddings, every API that
  writes or spends — is refused. (Unbounded closure is not offered: from most
  pages it is nearly the whole wiki.)

  A name is a secret in a URL, so it can end up in browser histories and chat
  logs: give links an expiry (--expires 7d), and withdraw one with --revoke.
  The server keeps names out of its request log, tells browsers not to send
  the address on as a referrer, and tells crawlers not to index.

  The viewer offers the same thing from a page (its share button), with a
  drawing of the pages a link would cover to prune by hand: `preview` and
  `create!` here are what its two endpoints call.

  <base> is --base, else the address of the share tunnel the running server
  recorded (see `serve --share-tunnel`), else nothing (a path to append to
  wherever the server is reachable)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.restricted :as restricted]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.edge :as edge]
            [wiki.fold :as fold]
            [wiki.graph.derived :as derived]
            [wiki.graph.pipeline :as pipeline]
            [wiki.namespaces :as nss]
            [wiki.neighbours :as neighbours]
            [wiki.page-links :as page-links]
            [wiki.render :as render]
            [wiki.search :as search]
            [wiki.text :as text])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute PosixFilePermissions)
           (java.security MessageDigest SecureRandom)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

;; ---------------------------------------------------------------------- pages

(defn rel-of
  "The file, relative to the knowledge base, behind a ref that can be shared — a
  wiki page, an extracted source, a raw file or a cached federated page — or nil."
  [ref]
  (when (and (string? ref) (not (str/blank? ref)) (not (str/includes? ref "#")))
    (let [[ns rest] (nss/split-ref ref)]
      (when (and (or (#{"wiki" "source" "raw"} (:name ns)) (:federated ns))
                 (not (and (= "wiki" (:name ns)) (contains? nss/specials ref))))
        (let [rel (nss/rel-path ns rest)]
          (when (and (not-any? #(or (= "" %) (= ".." %) (str/starts-with? % ".")) (str/split rel #"/" -1))
                     (.isFile (nss/file rel)))
            rel))))))

(defn shareable? [ref] (boolean (rel-of ref)))

(defn- page-file ^java.io.File [ref]
  (nss/file (rel-of ref)))

(defn- markdown? [ref]
  (boolean (some-> (rel-of ref) (->> (re-find #"(?i)\.(md|markdown)$")))))

(defn- plain-text? [ref]
  (boolean (some-> (rel-of ref) (->> (re-find #"(?i)\.(txt|text|rst|org)$")))))

(defn- title-for [ref]
  (if (and (markdown? ref) (not (str/includes? ref ":")))
    (text/title-of (text/read-text (page-file ref)) ref)
    (last (str/split ref #":" 2))))

(defn wiki-page?
  "Is `ref` an existing wiki page (and nothing else: no namespace, no path)?"
  [ref]
  (boolean (and (string? ref)
                (re-matches #"[^/:#\s.][^/:#]*" ref)
                (not (contains? nss/specials ref))
                (.isFile (nss/file "wiki" (str ref ".md"))))))

(defn- raw-text?
  "Is `ref` a raw file that is text — Markdown or plain text, drawn from its text as
  an extracted source is?"
  [ref]
  (and (str/starts-with? ref "raw:") (shareable? ref) (or (markdown? ref) (plain-text? ref))))

(defn- links-of [ref]
  (if (markdown? ref)
    (map str/trim (pipeline/links-in (text/read-text (page-file ref))))
    []))

(defn- cited-raw
  "The raw files that are text a page links to (a page citing a raw Markdown file
  directly, as it cites an extraction of any other kind): a shared page's citations
  resolve inside the share whatever the depth (facts#4742a609)."
  [ref]
  (distinct (filter raw-text? (links-of ref))))

(defn- linked-pages
  "The pages a page links to that a share reaches on its own: wiki pages,
  extracted sources (source:) and the raw files that are text (`cited-raw`), so a
  shared page's citations and a source's links to other sources (a playlist's
  transcripts) resolve inside the share. A raw file reached so is a citation, and
  nothing is reached through it (`levels`). Other raw files (the operator's own material, a PDF
  as it was given) and federated caches are covered only when listed explicitly."
  [ref]
  (distinct (filter #(or (wiki-page? %)
                         (and (str/starts-with? % "source:") (shareable? %))
                         (raw-text? %))
                    (links-of ref))))

(defn- levels
  "The closure as levels: [[root] [pages one link away] ...], never passing
  through or including a page in `without`. The raw files that are text the last
  level cites come with it, as one more level: a citation is covered with the page
  that makes it."
  [root depth without]
  (loop [found [[root]], seen #{root}, d 0]
    (let [fresh (fn [refs] (vec (distinct (remove #(or (seen %) (contains? without %)) refs))))
          ;; (a raw file reached as a citation leads nowhere; one shared as the root does)
          from  (remove #(and (not= root %) (raw-text? %)) (peek found))
          ;; (the raw files cited first: a deeper closure extends a shallower one, whose
          ;; last level is those)
          nxt   (fresh (concat (mapcat cited-raw from) (mapcat linked-pages from)))]
      (cond
        (empty? nxt) found
        (>= d depth) (let [cited (fresh (mapcat cited-raw from))]
                       (cond-> found (seq cited) (conj cited)))
        :else (recur (conj found nxt) (into seen nxt) (inc d))))))

(defn closure
  "The page and every wiki page or source reachable from it in at most `depth` links, the
  root first, then in the order found; `without` pages are left out, with
  whatever was reachable only through them."
  ([root depth] (closure root depth #{}))
  ([root depth without] (vec (apply concat (levels root depth (set without))))))

(def max-depth 4)

(defn preview
  "What a share of `root` to `depth` would cover, for drawing: each page with
  its title and distance from the root, and the links among them."
  [root depth]
  (when-not (shareable? root) (fail "'" root "' is not a page that can be shared"))
  (let [depth (max 0 (min max-depth (or depth 0)))
        lv    (levels root depth #{})
        in?   (set (apply concat lv))]
    {"root"  root
     "depth" depth
     "nodes" (vec (for [[d refs] (map-indexed vector lv), r refs]
                    {"ref" r "depth" d
                     "title" (title-for r)}))
     ;; (none from a raw file cited: it leads nowhere — `levels`)
     "edges" (vec (for [a (apply concat lv) :when (or (= root a) (not (raw-text? a)))
                        b (linked-pages a) :when (and (in? b) (not= a b))]
                    [a b]))}))

(defn- listed
  "The pages a decoded token's `ref` caveats list, in the order of the first
  (later ones, from attenuation, only remove)."
  [token]
  (let [lists (for [c (:caveats token)
                    :let [[kind arg] (str/split c #"\s+" 2)]
                    :when (= kind "ref")]
                (for [item (map str/trim (str/split (or arg "") #",")) :when (not= "" item)]
                  (-> item (str/replace "%2C" ",") (str/replace "%25" "%"))))]
    (when (seq lists)
      (filter (fn [r] (every? #(some #{r} %) (rest lists))) (first lists)))))

(defn opens
  "What a share of `pages` holds a reference to -> (fn [ref]): the pages it covers, and
  its own index."
  [pages]
  (let [keep (set pages)] (fn [ref] (or (= "index" ref) (contains? keep ref)))))

(defn words-of
  "Markdown as a share of `pages` serves it, drawn or as a file: without a trace of a link
  to anything it does not cover (wiki.page-links; facts#31de73e6)."
  [pages text]
  (page-links/without text (opens pages) shareable?))

(defn file-of
  "The text of a covered page's file, as the share serves it, where that is not the file
  as it is -> a string; nil for what is no Markdown, or needs no change."
  [pages ref]
  (when (markdown? ref)
    (let [src (text/read-text (page-file ref))
          out (words-of pages src)]
      (when-not (= src out) out))))

(defn mode
  "How the share behind a token is shown: \"page\" (one page, standalone) or
  \"viewer\". Stated by a `mode` caveat; without one, by how many pages there are."
  [token-text pages]
  (or (some #(second (re-matches #"mode\s+(page|viewer)" %)) (:caveats (cap/decode token-text)))
      (if (= 1 (count pages)) "page" "viewer")))

(def ^:private scopes "The pages each token's text lists: {token-text [ref ...]}." (atom {}))

(defn scope
  "The pages a token (text) lets its holder read right now, the root first — or
  nil when it is not a valid, unrevoked, unexpired page-limited token."
  [token-text]
  (when-let [token (cap/decode token-text)]
    (when (cap/authentic? token)
      ;; which pages its `ref` caveats list is fixed by the token's text, so it is
      ;; worked out once (asking the token about each page is quadratic in a large
      ;; share, and this is asked on every request); whether the token holds *now*
      ;; — its expiry, its operations — is asked each time, of the token, about
      ;; one of those pages: the other caveats do not depend on which
      (let [pages (or (get @scopes token-text)
                      (let [ps (filterv #(and (shareable? %) (cap/permits? token {:op "read" :ref %}))
                                        (listed token))]
                        (swap! scopes #(assoc (if (> (count %) 64) {} %) token-text ps))
                        ps))]
        (when (and (seq pages) (cap/permits? token {:op "read" :ref (first pages)}))
          pages)))))

;; ---------------------------------------------------------------------- names

(def ^:private words
  (vec (distinct (str/split
                  "acorn almond amber anchor apple apricot arbor aster badger bagel balloon bamboo banjo barley basil beacon
beetle bell birch biscuit bobbin bonnet bramble brook bubble bumble burrow button cabin candle canyon caper
caramel carrot castle cedar cello cherry chestnut chimney cider cinder clover cobble cocoa comet compass copper
coral cotton cricket crumpet crystal cuckoo cupcake daisy dapple dimple doodle dormouse dragon drizzle drum dumpling
ember falcon feather fennel fern ferret fiddle fig finch firefly flannel flute fossil fox freckle frost
fudge gander garnet gecko ginger glimmer gnome goblet goose gourd gravel gumdrop harbor harp hazel hedgehog
heron hickory holly honey hopper hornet iris island ivory ivy jacket jasper jelly jigsaw juniper kettle
kite kiwi knoll lagoon lantern lark lemon lentil lichen lilac linen lizard locket lobster lotus lullaby
magnet magpie mallow mango maple marble marmot meadow melon mint mitten mole moose moss moth muffin
mulberry mustard nectar nettle noodle nutmeg oak oat olive onion opal orchard otter owl oyster paddle
pansy parsley parsnip peach pebble pelican pepper pickle pigeon pillow pine pippin plum pocket pond poppy
porridge possum pretzel puddle puffin pumpkin quail quartz quill quilt quince rabbit radish raisin raven reed
ribbon river robin rocket rosemary rowan saddle saffron sage salmon sandal sardine satchel scone shamrock shell
sherbet shrew skillet skipper slipper snail sorrel sparrow spindle spruce squash starling stork sundial sunbeam swallow
tadpole tangle tansy tartan teacup teapot thimble thistle thrush thyme tinker toad toffee trellis trout truffle
tulip tumble turnip turtle twig umbrella velvet violet waffle wagon walnut walrus waltz weasel whisker whistle
wicker willow window wombat woodpile wren yarrow zephyr zither"
                  #"\s+"))))

(def name-shape
  "What a new name is made of: `:words` words of the list (`:word-count` of them),
  then `:suffix-length` characters of `:suffix-alphabet` — lower-case letters and
  digits less the look-alikes l, o, 0 and 1 — joined by hyphens. Only the suffix
  is counted on: 32^26 = 2^130 names, whatever the words. The words are there so
  that a link can be told from another at a glance; they are no part of the secret."
  {:words 2
   :word-count (count words)
   :suffix-alphabet "abcdefghijkmnpqrstuvwxyz23456789"
   :suffix-length 26})

(defonce ^:private rng (delay (SecureRandom.)))

(defn- new-name
  "A name of `name-shape`, every choice drawn from `random` — the system's
  generator (java.security.SecureRandom) — by nextInt(bound), which is uniform
  for any bound (it draws again instead of reducing modulo it): at least 128 bits,
  so a name cannot be found by trying, over a network or otherwise."
  ([] (new-name @rng))
  ([^SecureRandom random]
   (let [{:keys [suffix-alphabet suffix-length] n :words} name-shape
         pick (fn [coll] (nth coll (.nextInt random (int (count coll)))))]
     (str/join "-" (conj (vec (repeatedly n #(pick words)))
                         (apply str (repeatedly suffix-length #(pick suffix-alphabet))))))))

(defn long-name?
  "Is `name` of the shape names are made in now (`name-shape`)? One that is not was
  made when a name was five words — under 40 bits — or written by hand: it still
  works, and `share --reissue` gives its share a new one."
  [name]
  (let [{:keys [suffix-alphabet suffix-length] n :words} name-shape
        parts (str/split (str name) #"-" -1)]
    (and (= (inc n) (count parts))
         (every? #(re-matches #"[a-z]+" %) (butlast parts))
         (= suffix-length (count (last parts)))
         (every? (set suffix-alphabet) (last parts)))))

(defn- store-file ^java.io.File [] (nss/file ".wiki-shares"))

(defn shares
  "name -> token text, for every share recorded."
  []
  (let [f (store-file)]
    (if (.exists f)
      (into {} (for [line (str/split-lines (slurp f))
                     :let [[n t] (str/split (str/trim line) #"\s+" 2)]
                     :when (and n t)]
                 [n t]))
      {})))

(defn- save-shares! [m]
  (let [f (store-file)]
    (spit f (apply str (for [[n t] (sort m)] (str n "\t" t "\n"))))
    (try (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString "rw-------"))
         (catch UnsupportedOperationException _ nil))))

(defn- digest ^bytes [^String s]
  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8)))

(defn- same?
  "Are two digests equal — compared whole, in time that does not depend on where
  they differ (MessageDigest/isEqual)?"
  [^bytes a ^bytes b]
  (MessageDigest/isEqual a b))

(defn token-for
  "The token text behind the last part of a share address: a recorded name, or a
  token given directly. A name is looked for by its SHA-256, against that of every
  name recorded — each compared whole and none skipped — so how long the answer
  takes says nothing of how much of a name was right, nor of where in the file it
  was found."
  [name-or-token]
  (if (str/starts-with? name-or-token "wk1_")
    name-or-token
    (let [want (digest name-or-token)]
      (reduce (fn [found [n t]] (if (same? want (digest n)) t found))
              nil (shares)))))

;; -------------------------------------------------------- the standalone page

(defn- escape [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;") (str/replace "\"" "&quot;")))

(def ^:private style
  "body{font:18px/1.6 Georgia,'Iowan Old Style',serif;color:#222;background:#fbf8f1;margin:0}
main{max-width:42rem;margin:0 auto;padding:2.5rem 1.25rem 4rem}
h1,h2,h3{line-height:1.25;font-weight:600}h1{font-size:1.9rem}h2{font-size:1.35rem;margin-top:2.2rem}
a{color:#7a2e1f}pre,code{font:0.85em ui-monospace,Menlo,monospace}pre{overflow:auto;background:#f1ece0;padding:.8rem}
blockquote{margin:1rem 0;padding-left:1rem;border-left:3px solid #d8cfbd;color:#444}
table{border-collapse:collapse}td,th{border:1px solid #d8cfbd;padding:.3rem .6rem}
footer{font:0.8rem ui-sans-serif,system-ui,sans-serif;color:#777;margin-top:3rem;border-top:1px solid #e3dccb;padding-top:1rem}")

(defn- document [title body]
  (str "<!doctype html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">"
       "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
       "<meta name=\"referrer\" content=\"no-referrer\"><meta name=\"robots\" content=\"noindex, nofollow\">"
       "<title>" (escape title) "</title><style>" style "</style></head><body><main>"
       body "</main></body></html>\n"))

(defn standalone?
  "Can this ref be shown as a plain page (markdown or plain text)? The rest —
  federated pages, PDFs — need the viewer."
  [ref]
  (or (markdown? ref) (plain-text? ref)))

(defn page-html
  "One page as a self-contained document, every wiki link turned into its text."
  [ref]
  (let [src (text/read-text (page-file ref))]
    (document (title-for ref)
              (str (if (markdown? ref)
                     (render/render-markdown (words-of [ref] src) (fn [_target label] label))
                     (str "<pre style=\"white-space:pre-wrap\">" (escape src) "</pre>"))
                   "<footer>Shared from a personal wiki. This link shows only this page.</footer>"))))

;; ------------------------------------------- the viewer's data, cut to a scope

(defn- write-json [x] (json/write-str x :escape-unicode false :escape-slash false))

(defn- scoped-catalog [pages]
  (when-let [cat (derived/current "catalog.json")]
    (let [docs (select-keys (get cat "docs") (set (map rel-of pages)))]
      (write-json {"version" 3 "n_docs" (count docs) "docs" docs}))))

(defn- scoped-backlinks [pages]
  (when-let [back (derived/current "backlinks.json")]
    (let [keep (set pages)]
      (write-json (into (sorted-map)
                        (for [[ref srcs] back
                              :when (keep ref)
                              :let [srcs (filterv keep srcs)]
                              :when (seq srcs)]
                          [ref srcs]))))))

(defn- scoped-index-md
  "index.md with only the entries for covered pages, and only the headings that
  still have entries under them. Prose is dropped: it may mention anything."
  [pages]
  (let [keep  (set pages)
        lines (vec (str/split-lines (text/read-text (nss/file "index.md"))))
        level (fn [l] (some-> (re-find #"^(#+)\s" l) second count))
        entry? (fn [l] (when-let [[_ target] (re-find #"^\s*[-*]\s+\[\[([^\]|#]+)" l)]
                         (keep (str/trim target))))
        kept? (fn [i]
                (let [l (lines i)]
                  (cond
                    (entry? l) true
                    (level l) (or (= 1 (level l))
                                  (loop [j (inc i)]
                                    (cond (>= j (count lines)) false
                                          (entry? (lines j)) true
                                          (some-> (level (lines j)) (<= (level l))) false
                                          :else (recur (inc j)))))
                    :else false)))]
    (words-of pages (str (str/join "\n\n" (map lines (filter kept? (range (count lines))))) "\n"))))

(defn cut-down
  "`db` holding only what is said about covered pages, and only their relations
  to each other. `pages` is the pages, or a predicate of a ref (a share's, a
  reader's, a world's: wiki.frame)."
  [db pages]
  (let [keep    (if (fn? pages) pages (set pages))
        ;; the covered pages, plus vocabulary entities (:type/* and non-sensitive :attr/*)
        allowed (set (for [[e r] (d/q '[:find ?e ?r :where [?e :node/ref ?r]] db) :when (keep r)] e))
        t-eids  (set (map first (d/q '[:find ?t :where [?t :type/name]] db)))
        a-eids  (set (map first (d/q '[:find ?s :where [?s :attr/ident] (not [?s :attr/sensitive true])] db)))
        vocab   (into t-eids a-eids)
        nodes   (into allowed vocab)
        ;; the facts of a sensitive attribute are in no cut-down graph (wiki.restricted:
        ;; they are read only in the whole graph, under their own operation)
        hide    (restricted/sensitive-attrs db)
        ref?    (set (for [[a m] (:schema db) :when (= :db.type/ref (:db/valueType m))] a))]
    (d/from-datoms (filter (fn [dt]
                             (let [e (:e dt) a (:a dt)]
                               (and (nodes e)
                                    (not (hide a))
                                    (or (allowed e)
                                        (and (t-eids e) (= "type" (namespace a)))
                                        (and (a-eids e) (= "attr" (namespace a))))
                                    (or (not (ref? a)) (nodes (:v dt))))))
                           (d/datoms db :eavt))
                   (:schema db))))

(def ^:private scoped-dbs (atom {}))

(defn- content-version
  "A version for a cut-down graph, from what it holds: a hash of its datoms."
  [db]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [dt (d/datoms db :eavt)]
      (.update md (.getBytes (pr-str [(:e dt) (:a dt) (:v dt)]) "UTF-8")))
    (str "content-" (subs (apply str (map #(format "%02x" %) (.digest md))) 0 16))))

(defn scoped-db
  "The graph snapshot cut down to `pages`, for a share's graph queries ->
  {:db :built :stats :schema} (the shape wiki.web/load-snapshot gives), once per
  set of pages and version of the snapshot; nil without a snapshot."
  [pages snapshot]
  (when snapshot
    (let [k [(vec pages) (:built snapshot)]]
      (or (get @scoped-dbs k)
          ;; (what asks an operation of its own is never covered — an Ask run, a peer:
          ;; wiki.restricted, facts#10c781c7)
          (let [small (cut-down (:db snapshot) (remove restricted/operation pages))
                ;; what it says in words (a summary) names no page outside the share
                small (d/from-datoms (map (fn [dt]
                                            (if (and (string? (:v dt)) (str/includes? (:v dt) "[["))
                                              {:e (:e dt) :a (:a dt) :v (words-of pages (:v dt)) :tx (:tx dt)}
                                              dt))
                                          (d/datoms small :eavt))
                                     (:schema small))
                ;; its version is what it holds: the same share after a rebuild that
                ;; did not touch it is the same graph, and its mirror need not pull it
                built (content-version small)
                v     (assoc snapshot :db small :built built :stats {"pipeline_txs" 0 "llm_txs" 0 "warnings" 0})]
            (swap! scoped-dbs #(assoc (if (> (count %) 16) {} %) k v))
            v)))))

(defn readable-db
  "The graph snapshot cut down to the pages `may-read?` (a predicate of a ref)
  allows: what a reader whose capability does not open the whole graph may be
  drawn a page from. `who` names that authority (its token's text, or what an
  anonymous visitor is allowed): the cut is made once per authority and version
  of the snapshot. nil without a snapshot."
  [who may-read? snapshot]
  (when snapshot
    (let [k [::reader who (:built snapshot)]]
      (or (get @scoped-dbs k)
          (let [v (assoc snapshot
                         :db (cut-down (:db snapshot) (fn [ref] (boolean (may-read? ref))))
                         :who who ; whose cut it is: what is made of it is kept by that
                         :stats {"pipeline_txs" 0 "llm_txs" 0 "warnings" 0})]
            (swap! scoped-dbs #(assoc (if (> (count %) 16) {} %) k v))
            v)))))

(defn- scoped-graph-json
  "The graph snapshot cut down to `pages`, in graph/db.json's shape, for the share
  edge mirror to answer graph queries with (wiki page share-edge-mirror)."
  [pages]
  (when-let [snapshot ((requiring-resolve 'wiki.web/load-snapshot))]
    (let [{:keys [db built stats schema]} (scoped-db pages snapshot)]
      (write-json {"built" built "schema" schema "stats" stats "db" (d/serializable db)}))))

(defn- written-at
  "When each covered page's file was last written: the terms a share is searched by are
  taken from the words it serves (`file-of`), so they are as old as those."
  [pages]
  (mapv (fn [ref] (if-let [rel (rel-of ref)] (.lastModified (nss/file rel)) 0)) pages))

(defn- scoped-search-data
  "The search index cut down to `pages`, in search-index.json's shape: the
  covered documents (with their refs) and their postings, and the corpus
  statistics BM25 scores with — how many documents, their average length, how
  many hold each term (\"df\") — **taken over the share alone**. So a share's
  search says nothing of the pages outside it (a term's frequency in the whole
  wiki would), and it changes only when the share does."
  [pages]
  (when-let [idx (search/current-index)]
    (let [keep  (set pages)
          ref   (fn [path] (or (nss/ref-for-path path) path))
          docs  (into (sorted-map) (for [[path doc] (get idx "docs") :when (keep (ref path))]
                                     [path (assoc (select-keys doc ["title" "len"]) "ref" (ref path))]))
          kept  (fn [plist] (into (sorted-map) (filter #(contains? docs (key %))) plist))
          ;; a page served without some of its links is found by the words it is served
          ;; with: the name of a page outside the share is no term of it
          served (into {} (for [[path doc] docs
                                :let [words (file-of pages (get doc "ref"))]
                                :when words]
                            [path (frequencies (fold/tokenize words))]))
          docs  (reduce-kv (fn [m path counts] (assoc-in m [path "len"] (reduce + (vals counts)))) docs served)
          again (reduce-kv (fn [m path counts]
                             (reduce-kv (fn [m term n] (assoc-in m [term path] n)) m counts))
                           {} served)
          postings (merge-with merge
                               (into {} (for [[term plist] (get idx "postings")] [term (apply dissoc (kept plist) (keys served))]))
                               again)
          terms (into (sorted-map) (for [[term plist] postings
                                         :let [mine (into (sorted-map) plist)]
                                         :when (seq mine)]
                                     [term mine]))
          n     (count docs)]
      {"n_docs" n
       "avgdl" (if (zero? n) 0.0 (/ (double (reduce + (map #(get % "len" 0) (vals docs)))) n))
       "k1" (get idx "k1") "b" (get idx "b")
       "docs" docs
       "postings" terms
       "df" (into (sorted-map) (for [[t m] terms] [t (count m)]))})))

(defn- scoped-search-json
  "A share's search index, for the share edge mirror's offline search."
  [pages]
  (some-> (scoped-search-data pages) write-json))

(def ^:private scoped-indexes (atom {}))

(defn scoped-search-index
  "A share's search index as wiki.search/bm25 takes one (with its sorted
  vocabulary), for the laptop to answer a share's search exactly as its mirror
  does; once per set of pages and version of the index. nil without an index."
  [pages]
  (let [f (nss/file "search-index.json")
        k [(vec pages) (.lastModified f) (written-at pages)]]
    (or (get @scoped-indexes k)
        (when-let [data (scoped-search-data pages)]
          (let [idx (assoc data :vocab (vec (sort (keys (get data "postings")))))]
            (swap! scoped-indexes #(assoc (if (> (count %) 16) {} %) k idx))
            idx)))))

(defn- scoped-neighbours-json
  "What is like each covered page, among the covered pages and no others
  (wiki.neighbours/of, asked with the share's pages as all that may be read) ->
  {\"neighbours\" {ref [{\"ref\" \"title\" \"similarity\" \"linked\"} ...]}}: a page
  with no vectors has no entry. It is a file so that a share's mirror, which
  keeps files and works nothing out, can answer what the laptop would."
  [pages]
  (let [may-read? (set pages)
        db        (some->> ((requiring-resolve 'wiki.web/load-snapshot)) (scoped-db pages) :db)]
    (write-json {"neighbours" (into (sorted-map)
                                    (for [ref pages
                                          :let [found (neighbours/of ref {:may-read? may-read? :db db})]
                                          :when found]
                                      [ref found]))})))

(def ^:private scoped-builders
  {"catalog.json"      [scoped-catalog "application/json"]
   "backlinks.json"    [scoped-backlinks "application/json"]
   "index.md"          [scoped-index-md "text/markdown; charset=utf-8"]
   "graph.json"        [scoped-graph-json "application/json"]
   "search.json"       [scoped-search-json "application/json"]
   "neighbours.json"   [scoped-neighbours-json "application/json"]})

(def ^:private scoped-cache (atom {}))

(defn scoped-data
  "One of the viewer's corpus-wide files, cut down to `pages` -> {:body :type
  :modified}, or nil if `rel` is not one of them (or is missing). Built once per
  set of pages and version of the file."
  [pages rel]
  (when-let [[build type] (scoped-builders rel)]
    ;; a derived file (wiki.graph.derived) has no file of its own: it is a version
    ;; of the graph snapshot
    (let [f (cond (derived/files rel) (derived/snapshot-file)
                  (= rel "graph.json") (nss/file "graph" "db.json")
                  (= rel "search.json") (nss/file "search-index.json")
                  (= rel "neighbours.json") (nss/file "embeddings" "doc.npy")
                  :else (nss/file rel))]
      (when (.isFile f)
        (let [k [rel (vec pages) (.lastModified f)
                 ;; which of them the graph joins already is the graph's to say
                 (when (= rel "neighbours.json") (.lastModified (nss/file "graph" "db.json")))
                 (when (= rel "search.json") (written-at pages))]]
          (when-let [body (or (get @scoped-cache k)
                              (when-let [b (build pages)]
                                ;; keep only current versions, and not without bound
                                (swap! scoped-cache #(assoc (if (> (count %) 64) {} %) k b))
                                b))]
            {:body body :type type :modified (.lastModified f)}))))))

;; ------------------------------------------------------------------------ CLI

(defn- base-url [given]
  (some-> (or given
              (let [f (nss/file ".wiki-share-base")] (when (.exists f) (str/trim (slurp f)))))
          not-empty
          (str/replace #"/+$" "")))

(defn- describe [token-text]
  (let [t (cap/decode token-text)
        pages (listed t)
        until (some #(second (re-matches #"before\s+(.*)" %)) (:caveats t))
        note  (some #(second (re-matches #"note\s+(.*)" %)) (:caveats t))]
    (str (count pages) " page(s)"
         (cond (not (cap/authentic? t)) ", REVOKED or invalid"
               (nil? (scope token-text)) ", expired"
               until (str ", until " until)
               :else ", no expiry")
         (when note (str " — " note)))))

(defn create!
  "Make and record a share -> {\"name\" \"path\" \"base\" \"mode\" \"pages\" \"until\"}.
  `pages`, if given, is the exact set to cover (the root is put first);
  otherwise it is the closure of `ref` to `depth`, less `without`."
  [{:keys [ref mode depth pages without expires note base]}]
  (when-not (shareable? ref)
    (fail "'" ref "' is not a page that can be shared (a wiki page, source:, raw: or a cached federated page)"))
  (let [depth (max 0 (min max-depth (or depth 0)))
        mode  (or (not-empty mode)
                  (if (and (zero? depth) (empty? pages) (standalone? ref)) "page" "viewer"))
        _     (when-not (#{"page" "viewer"} mode) (fail "mode is page or viewer"))
        _     (when (and (= mode "page") (not (standalone? ref)))
                (fail "'" ref "' cannot be shown as a plain page — share it with --mode viewer"))
        pages (cond (= mode "page") [ref]
                    (seq pages) (do (when-let [bad (seq (remove shareable? pages))]
                                      (fail "cannot be shared: " (str/join ", " (take 5 bad))))
                                    (vec (distinct (cons ref pages))))
                    :else (closure ref depth without))
        until (some-> expires not-empty cap/expiry)
        token (cap/mint (concat ["allow read" (str "ref " (str/join "," (map cap/ref-item pages))) (str "mode " mode)]
                                (when until [(str "before " until)])
                                [(str "note share of " ref
                                      (when (= mode "viewer") (str ", " (count pages) " page(s)"))
                                      (when (not-empty note) (str ": " note)))]))
        name  (first (remove (shares) (repeatedly new-name)))]
    (save-shares! (assoc (shares) name token))
    {"name" name "path" (str "/s/" name "/") "base" (base-url base)
     "mode" mode "pages" pages "until" (some-> until str)}))

(defn reissue!
  "Give the share named `old` a new name (`new-name`) and forget the old one -> the
  new name. The token behind it is the same — what the share covers, its expiry
  and its note do not change — so only the address does: the old link is not
  found from now on."
  [old]
  (let [m (shares)
        t (or (get m old) (fail "no share named '" old "' (see share --list)"))
        n (first (remove m (repeatedly new-name)))]
    (save-shares! (assoc (dissoc m old) n t))
    n))

(defn- notify-edge!
  "Tell the share edge mirror, when one is set up (wiki.edge), and wait: the
  command exits right after."
  [name action]
  (when (edge/config)
    (try (let [status (edge/notify! name action)]
           (binding [*out* *err*]
             (println (str "edge mirror: " action " " (if (<= 200 status 299) "queued" (str "failed, HTTP " status))))))
         (catch Exception exc
           (binding [*out* *err*] (println (str "edge mirror: not notified: " (ex-message exc))))))))

(def cli-spec
  "Structured CLI specification for `wiki share`."
  {:doc "a link, under a random name, to one wiki page or to the sub-wiki within N links of it"
   :usage "REF [--mode page|viewer] [--depth N] [--without REFS] [--expires WHEN] [--note TEXT] [--base URL] | --list | --revoke NAME | --reissue NAME"
   :positionals [{:name "REF" :doc "page ref to share"}]
   :options [{:long "--mode" :arg "page|viewer" :doc "share single page or viewer sub-wiki"}
             {:long "--depth" :arg "N" :type :long :default 0 :doc "link hop depth"}
             {:long "--without" :arg "REFS" :doc "comma-separated refs to exclude"}
             {:long "--expires" :arg "WHEN" :doc "expiry interval or ISO instant"}
             {:long "--note" :arg "TEXT" :doc "human-readable note"}
             {:long "--base" :arg "URL" :doc "public base URL"}
             {:long "--list" :doc "list active share links (one made with a short name says so)"}
             {:long "--revoke" :arg "NAME" :doc "revoke a share link by name"}
             {:long "--reissue" :arg "NAME" :doc "give a share a new, long name; the old link stops working"}]})

(defn run
  "The share command (see `cli-spec`). -> exit code."
  [args]
  (cli/handle!
   "share" cli-spec args
   (fn [{:keys [pos opts]}]
     (let [ref   (first pos)
           depth (or (opts "--depth") 0)]
       (cond
         (opts "--list")
         (do (doseq [[n t] (sort (shares))]
               (println (str (base-url (opts "--base")) "/s/" n "/  " (describe t)
                             (when-not (long-name? n) " — SHORT NAME (share --reissue gives it a long one)"))))
             0)

         (opts "--reissue")
         (let [old (last (remove #(= "" %) (str/split (opts "--reissue") #"/")))
               n   (reissue! old)]
           (binding [*out* *err*]
             (println "the share has a new name; its old link is no longer found:"))
           (println (str (base-url (opts "--base")) "/s/" n "/"))
           (notify-edge! old "revoke")
           (notify-edge! n "sync")
           0)

         (opts "--revoke")
         (let [n (last (remove #(= "" %) (str/split (opts "--revoke") #"/")))
               t (or (get (shares) n) (fail "no share named '" n "' (see share --list)"))]
           (cap/run ["revoke" t])
           (save-shares! (dissoc (shares) n))
           (notify-edge! n "revoke")
           0)

         (nil? ref)
         (cli/fail (cli/command-help "share" cli-spec))

         :else
         (let [{:strs [name path base mode pages until]}
               (create! {:ref ref :depth depth :mode (opts "--mode") :expires (opts "--expires")
                         :note (opts "--note") :base (opts "--base")
                         :without (some-> (opts "--without") (str/split #",") (->> (map str/trim)))})]
           (binding [*out* *err*]
             (println (str (if (= mode "page")
                             (str "sharing " ref " on its own, as a plain page")
                             (str "sharing " ref " and " (dec (count pages)) " other page(s), in the viewer"))
                           (if until (str ", until " until) ", with no expiry")
                           "; anyone with this link can read "
                           (if (= 1 (count pages)) "it" "them") ":"))
             (when-not base
               (println "(no public address is known: this is the path on whatever address reaches the server)")))
           (println (str base path))
           (notify-edge! name "sync")
           0))))))
