(ns wiki.views
  "What the wiki adds to the framework's drawing of results (co.fwoar.moldable.views:
  tables, graphs, timelines, trees): how a ref is addressed and labelled under
  its namespaces, a page's place in the graph (the viewer's panel), and what a
  search's hits show.

  It names the framework's functions too, so the wiki's code asks one namespace.

  Portable: the server renders with it, and so does the share edge mirror's
  Worker (src/wiki/edge/), which binds *namespaces* to the share's
  namespaces.json, since it has no knowledge base to read the registry from."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.graph :as mg]
            [co.fwoar.moldable.views :as mv]
            [co.fwoar.moldable.db :as d]
            [wiki.graph.core :as g]
            #?(:clj [wiki.namespaces :as nss]))
  #?(:clj (:import (java.net URLDecoder URLEncoder)
                   (java.nio.charset StandardCharsets))))

(def max-rows mv/max-rows)
(def max-nodes mv/max-nodes)
(def views mv/views)
(def esc mv/esc)
(def context mv/context)
(def entity-link mv/entity-link)
(def title-of mv/title-of)
(def url-encode mv/url-encode)
(def presentation-type mv/presentation-type)
(def value-presentation mv/value-presentation)
(def layout mv/layout)
(def present mv/present)
(def entities mv/entities)
(def cells mv/cells)
(def records mv/records)
(def first-values mv/first-values)
(def render mv/render)
(def query-view mv/query-view)
(def page-inputs mv/page-inputs)
(def explorer-href mv/explorer-href)
(def block mv/block)

(def ^:dynamic *namespaces*
  "ClojureScript only: the namespace registry (namespaces.json, keywordized), for
  href and describe-ref. Must be bound before resolving refs in ClojureScript; the JVM
  reads it through wiki.namespaces."
  nil)

(defn- namespaces-list []
  #?(:clj (nss/all)
     :cljs (or *namespaces*
               (throw (ex-info "wiki.views/*namespaces* is not bound: load namespaces.json before resolving refs" {})))))

(defn- split-ref
  "[namespace rest] for a ref, as wiki.namespaces/split-ref."
  [ref]
  #?(:clj (nss/split-ref ref)
     :cljs (let [ref (str/trim ref)
                 nss (namespaces-list)]
             (or (some (fn [ns]
                         (when (and (seq (:prefix ns)) (str/starts-with? ref (:prefix ns)))
                           [ns (str/trim (subs ref (count (:prefix ns))))]))
                       nss)
                 [(or (first (filter #(= "wiki" (:name %)) nss)) {:name "wiki" :prefix "" :directory "wiki" :suffix ".md"})
                  ref]))))

(defn- enc
  "A string as one URL component, as the viewer's encodeURIComponent writes it:
  everything but letters, digits and - _ . ! ~ * ' ( ) escaped."
  [s]
  #?(:clj (-> (URLEncoder/encode (str s) StandardCharsets/UTF_8)
              ;; URLEncoder writes a space as + and escapes ! ' ( ) ~, which encodeURIComponent leaves
              (str/replace "+" "%20") (str/replace "%21" "!") (str/replace "%27" "'")
              (str/replace "%28" "(") (str/replace "%29" ")") (str/replace "%7E" "~"))
     :cljs (js/encodeURIComponent (str s))))

(defn- enc-path [s] (str/join "/" (map enc (str/split (str s) #"/" -1))))

(defn federated
  "For a ref in a federated wiki's namespace (wp:, lm: …): [the namespace's name,
  the page's slug]; nil for any other ref."
  [ref]
  (let [[ns rest] (split-ref (str ref))]
    (when (:federated ns) [(:name ns) rest])))

(defn shown-by
  "The UI document that shows a ref, by its namespace and kind — the one rule the
  server (wiki.server's page-view), the viewer and the native apps follow: the index
  is a document, the log and the facts — each a month at a time — are \"log\" and
  \"facts\", a federated wiki's page is
  \"federated\", a raw PDF or web page is shown in a \"frame\", any other file under
  source: or raw: is a \"source\", a source: or raw: path with no extension on its last
  part a \"folder\", and anything else a \"page\". (Whether a page is there is not
  asked here: the server, which has the files, asks.)"
  [ref]
  (let [ref (str ref)]
    (cond
      (= "index" ref)                                  "document"
      ;; a journal — its newest month — or one month of it (log:2026-12)
      (or (= "log" ref) (str/starts-with? ref "log:")) "log"
      (or (= "facts" ref) (str/starts-with? ref "facts:")) "facts"
      (federated ref)                                  "federated"
      (re-find #"(?i)^raw:.*\.(pdf|html?)$" ref)       "frame"
      (re-find #"^(source|raw):.*\.[A-Za-z0-9]+$" ref) "source"
      (re-find #"^(source|raw):" ref)                  "folder"
      :else                                            "page")))

(defn url-decode
  "Decode one URL component encoded with `url-encode`."
  [s]
  #?(:clj (URLDecoder/decode (str/replace (str s) "+" "%2B") StandardCharsets/UTF_8)
     :cljs (try (js/decodeURIComponent (str s)) (catch :default _ (str s)))))

(defn ref-of-href
  "Turn a local viewer path (`/Thomas_Aquinas`, `/wp:Thomas_Aquinas#sec`) into
  its wiki ref, or nil when `href` leaves the wiki or names a route (`/graph`,
  `/ui/...`, `/m/...`, `/api/...`, `/raw/...`)."
  [href]
  (when (and (string? href)
             (str/starts-with? href "/")
             (not (str/starts-with? href "//")))
    (let [no-q          (first (str/split href #"\?" 2))
          [path anchor] (str/split no-q #"#" 2)
          tail          (subs path 1)]
      (when (and (seq tail)
                 (not (#{"graph" "ui" "m"} tail))
                 (not (some #(str/starts-with? tail %) ["ui/" "m/" "api/" "raw/"])))
        (let [decoded (str/join "/" (map url-decode (str/split tail #"/" -1)))]
          (cond-> decoded
            (seq anchor) (str "#" (url-decode anchor))))))))

(defn- path-of-ref
  "The file behind a ref, relative to the knowledge base, as
  wiki.namespaces/resolve-rel; nil when it names none."
  [ref]
  #?(:clj (nss/resolve-rel ref)
     :cljs (let [base (first (str/split (str/trim (str ref)) #"#" 2))
                 nss  (namespaces-list)]
             ;; (a journal is a file a month: which is its newest the server knows)
             (or ({"index" "index.md" "log" "log/" "facts" "facts/"} base)
                 (let [[ns rest] (split-ref base)
                       ns   (if (:directory ns) ns (first (filter #(= "wiki" (:name %)) nss)))
                       rest (cond
                              (:federated ns)             (str/replace rest " " "_")
                              (= "raw" (:name ns))        (str/replace rest #"^/+|/+$" "")
                              :else                       rest)
                       tail (str rest (:suffix ns))]
                   (when (and ns (not (str/starts-with? tail "/")))
                     (->> (concat (str/split (:directory ns) #"/")
                                  (str/split tail #"/"))
                          (remove #{"" "."})
                          (str/join "/"))))))))

(defn- ref-of-path
  "The ref of a file, as wiki.namespaces/ref-for-path; nil when no namespace holds it."
  [path]
  #?(:clj (nss/ref-for-path path)
     :cljs (let [nss  (namespaces-list)
                 wiki (first (filter #(= "wiki" (:name %)) nss))]
             (some (fn [ns]
                     (let [prefix (str (:directory ns) "/")
                           suffix (or (:suffix ns) "")]
                       (when (and (str/starts-with? path prefix)
                                  (or (= "" suffix) (str/ends-with? path suffix)))
                         (str (:prefix ns) (subs path (count prefix) (- (count path) (count suffix)))))))
                   (cons wiki (filter #(seq (:prefix %)) nss))))))

(defn- strip-wikitext-lite
  "Wikitext made readable enough for a search snippet: templates, references,
  tags, file and category links taken out, links and bold as their text."
  [text]
  (let [peeled (loop [text text i 0]
                 (let [out (str/replace text #"\{\{[^{}]*\}\}" " ")]
                   (if (or (= out text) (>= i 3)) out (recur out (inc i)))))]
    (-> peeled
        (str/replace #"<ref[^>/]*/>" " ")
        (str/replace #"<ref[^>]*>[\s\S]*?</ref>" " ")
        (str/replace #"<[^>]+>" " ")
        (str/replace #"\[\[(?:File|Image|Category):[^\]]*\]\]" " ")
        (str/replace #"\[\[[^\]|]*\|([^\]]*)\]\]" "$1")
        (str/replace #"\[\[([^\]]*)\]\]" "$1")
        (str/replace #"\[\S+ ([^\]]*)\]" "$1")
        (str/replace #"'''|''" ""))))

(defn search-hits
  "What a search answered (GET /api/search: {\"hits\" [{\"path\" \"ref\" \"title\"
  \"score\" \"ranks\" \"chunk\"}] \"lexical_only\" \"error\"}) as what the result
  cards show -> {:lexical-only :error :hits [{:ref (what the card links to: a
  page, or the page an annotation is on) :ann (an annotation's id) :on (the
  title of the page it is on; nil when it is anchored nowhere) :title :heading
  :preview (the best passage, when the ranking found one) :text (else the
  document's text, for a snippet: wikitext made readable) :score :ranks :facet
  (its entity type, else its namespace; \"ann\" for a note on a page the graph
  does not know; \"other\")} ...]}.

  Portable, so the server and a browser that has only what a share serves shape
  a search alike. `docs` is the catalog's documents by path, `db` the graph (nil
  leaves the facets out), `text` (fn [path]) a document's text or nil."
  [out {:keys [docs db text]}]
  (let [nss        (namespaces-list)
        ann-dir    (str (:directory (first (filter #(= "ann" (:name %)) nss))) "/")
        federated? (fn [path] (some #(and (:federated %) (str/starts-with? path (str (:directory %) "/"))) nss))
        facet (fn [ref ann?]
                (or (when (and db (seq ref))
                      (when-let [eid (d/entid db [:node/ref (first (str/split ref #"#" 2))])]
                        (let [e (d/entity db eid)] (or (:entity/type e) (:node/ns e) "other"))))
                    (if ann? "ann" "other")))]
    {:lexical-only (get out "lexical_only")
     :error (get out "error")
     :hits (vec
            (for [h (get out "hits")
                  :let [path  (get h "path")
                        doc   (get docs path)
                        ann   (when (str/starts-with? path ann-dir)
                                (str/replace (subs path (count ann-dir)) #"\.md$" ""))
                        page  (when ann (first (get doc "pages")))
                        ref   (if ann page (or (get h "ref") (ref-of-path path) path))
                        chunk (get h "chunk")]]
              {:ref ref
               :ann ann
               :on (when page
                     (or (not-empty (get-in docs [(path-of-ref page) "title"])) page))
               :title (or (not-empty (get doc "title")) (not-empty (get h "title")) path)
               :heading (not-empty (get chunk "heading"))
               :preview (when chunk (get chunk "preview" ""))
               :text (when-not chunk
                       (when-let [t (text path)]
                         (cond-> t (federated? path) strip-wikitext-lite)))
               :score (get h "score")
               :ranks (get h "ranks")
               :facet (facet ref (some? ann))}))}))

(defn- enc-anchor
  "A URL fragment: `ann:<id>` keeps its `ann:` prefix unescaped (as annotationHref
  and the router's fragment matching write it); anything else is URI-encoded."
  [anchor]
  (if (str/starts-with? anchor "ann:")
    (str "ann:" (enc (subs anchor 4)))
    (enc anchor)))

(defn href
  "The viewer's clean URL for a ref (NS.href)."
  [ref]
  (let [ref (str/trim (str ref))
        [base anchor] (str/split ref #"#" 2)
        special {"index" "/index" "log" "/log" "facts" "/facts"}]
    (if-let [h (special base)]
      (str h (when anchor (str "#" (enc anchor))))
      (let [[ns rest] (split-ref ref)]
        (cond
          (= "wiki" (:name ns)) (str "/" (enc rest))
          (:federated ns)       (str "/" (:prefix ns) (enc-path (str/replace rest " " "_")))
          ;; a month of a journal, and a place on its page: an entry of the log is
          ;; named by its month and its heading's id there (log:2026-12#<id>)
          (and (#{"log" "facts"} (:name ns)) anchor)
          (str "/" (:prefix ns) (enc-path (first (str/split rest #"#" 2))) "#" (enc anchor))
          :else                 (str "/" (:prefix ns) (enc-path rest)))))))

(defn label
  "What a link to a ref says when it gives no label of its own (NS.label): the
  ref, without its namespace's prefix, underscores read as spaces in a
  federated or source name (a raw path is shown as it is)."
  [ref]
  (let [ref (str/trim (str ref))]
    (if (#{"index" "log" "facts"} (first (str/split ref #"#" 2)))
      ref
      (let [[ns rest] (split-ref ref)]
        (if (#{"wiki" "raw"} (:name ns)) rest (str/replace rest "_" " "))))))

(defn describe-ref
  "Everything a port or shell asks of a ref, from the knowledge base's `namespaces.json` (`*namespaces*`):
  {\"ref\" (canonical: federated spaces as underscores, raw/source slashes trimmed)
   \"kind\" (\"index\" | \"log\" | \"facts\" | \"federated\" | \"raw\" | \"source\" | \"ann\" | \"page\")
   \"ns\" (the namespace's name, or nil for specials)
   \"rest\" (the namespace-local part, or nil for specials)
   \"ui\" (the UI document `shown-by` chooses)
   \"href\" (the viewer's clean URL, preserving any #anchor)
   \"path\" (the repo-relative path, as `state.current.path` carries it)
   \"kicker\" (where the page lives, as the viewer's #kicker shows it)
   \"label\" (the default link label: underscores kept on wiki and raw, spaces elsewhere)
   \"title\" (what the ref is called where no heading says: \"Index\" / \"Log\" / \"Facts\",
             else the last path segment with underscores kept on wiki and raw)
   \"annotatable\" (whether passages of this ref can be annotated)}."
  [raw]
  (let [raw           (str/trim (str raw))
        [base anchor] (str/split raw #"#" 2)
        special       ({"index" ["index.md" "Index"]
                        "log"   ["log/"     "Log"]
                        "facts" ["facts/"   "Facts"]} base)]
    (if-let [[path title] special]
      {"ref"         base
       "kind"        base
       "ns"          nil
       "rest"        nil
       "ui"          (shown-by base)
       "href"        (str (href base) (when anchor (str "#" (enc-anchor anchor))))
       "path"        path
       "kicker"      path
       "label"       (label raw)
       "title"       title
       "annotatable" false}
      (let [[ns rest0] (split-ref base)
            ns-name    (:name ns)
            rest       (cond
                         (:federated ns)             (str/replace rest0 " " "_")
                         (#{"raw" "source"} ns-name) (str/replace rest0 #"^/+|/+$" "")
                         :else                       rest0)
            canon      (str (:prefix ns) rest)
            ui         (shown-by canon)
            path       (if (#{"raw" "source"} ns-name)
                         (str (:directory ns) "/" rest)
                         (path-of-ref canon))
            kicker     (if (and (= "source" ns-name) (= "folder" ui) (seq rest))
                         (str path "/")
                         path)
            seg        (or (last (remove str/blank? (str/split rest #"/")))
                           (:directory ns)
                           canon)
            title      (cond
                         (#{"wiki" "raw"} ns-name)  seg
                         ;; a month of a journal: "Log 2026-12"
                         (#{"log" "facts"} ns-name) (str ({"log" "Log" "facts" "Facts"} ns-name) " " seg)
                         :else                      (str/replace seg "_" " "))
            ann?       (boolean (and (:annotatable ns) (#{"page" "source" "federated"} ui)))]
        {"ref"         canon
         "kind"        (cond (:federated ns) "federated" (= "wiki" ns-name) "page" :else ns-name)
         "ns"          ns-name
         "rest"        rest
         "ui"          ui
         "href"        (str (href canon) (when anchor (str "#" (enc-anchor anchor))))
         "path"        path
         "kicker"      kicker
         "label"       (label (str canon (when anchor (str "#" anchor))))
         "title"       title
         "annotatable" ann?}))))


(defn shows
  "What the viewer's frame marks for a ref described (`describe-ref`): {\"ref\" (the
  page, where it is one a catalog lists) \"part\" (the part of the viewer it belongs
  to: \"index\", \"log\", \"facts\", or \"page\") \"kind\" \"path\"} — a federated
  page, a raw file and a source are of no part. The router's live data is made of
  it (co.fwoar.moldable.routes/current-rows): in the browser by the shell, in a
  native port by its core."
  [{:strs [ref kind path]}]
  (case kind
    ("index" "log" "facts")      {"part" kind "kind" kind "path" path}
    ("federated" "raw" "source") {"kind" kind "path" path}
    {"ref" ref "part" "page" "kind" "page" "path" path}))

(defn fallback-presentation-type
  "The entity presentation type for a ref that is not present in the graph db:
  specials -> \"special\", wiki pages -> \"page\", otherwise the namespace name."
  [ref]
  (let [{:strs [kind ns]} (describe-ref ref)]
    (cond
      (#{"index" "log" "facts"} kind) "special"
      (or (= "wiki" ns) (= "page" kind)) "page"
      :else (or ns "page"))))

;; ------------------------------------------------- a page's place in the graph

(def ^:private punctuation
  "Punctuation in the order a browser's collation puts it (before digits and
  letters): the viewer sorted titles with localeCompare."
  "_-‐‑‒–—,;:!?.'\"()[]{}@*/\\&#%`^+<=>|~$")

(defn- fold
  "Text for comparing: lower case, accents off."
  [s]
  (-> #?(:clj  (java.text.Normalizer/normalize (str s) java.text.Normalizer$Form/NFD)
         :cljs (.normalize (str s) "NFD"))
      (str/replace #"[̀-ͯ]" "")
      str/lower-case))

(defn- rank
  "Where a character sorts: spaces, then punctuation, then the rest by code."
  [c]
  (let [c (str c)]
    (cond (re-find #"^[ \t\n\r ]$" c) 0
          (str/includes? punctuation c) (inc (str/index-of punctuation c))
          :else (+ 1000 #?(:clj (int (first c)) :cljs (.charCodeAt c 0))))))

(defn- natural-key
  "What a title is ordered by (see natural-compare): its runs of digits, as numbers,
  and of anything else, as its characters' ranks. Made once for a title that is
  compared many times (a sort)."
  [s]
  (vec (for [[_ digits text] (re-seq #"([0-9]+)|([^0-9]+)" (fold s))]
         (if digits
           [0 #?(:clj (Double/parseDouble digits) :cljs (js/parseFloat digits)) nil]
           [1 0 (mapv rank text)]))))

(defn- natural-compare
  "Two titles in the order the viewer listed them (localeCompare, numeric):
  digits as numbers (\"q. 9\" before \"q. 24\"), the rest without regard to
  case or accents, punctuation before letters (\"I-II, q. 90\" before \"I, q. 7\").
  With four arguments, the titles and the keys already made of them."
  ([a b] (natural-compare a b (natural-key a) (natural-key b)))
  ([a b ka kb]
   (let [ranks (fn [x y] ; two runs of text, character by character; the shorter first
                 (or (first (remove zero? (map compare x y))) (compare (count x) (count y))))]
     (loop [x (seq ka) y (seq kb)]
       (cond
         (and (empty? x) (empty? y)) (compare (str a) (str b))
         (empty? x) -1
         (empty? y) 1
         :else (let [[ta na ra] (first x) [tb nb rb] (first y)
                     ;; a digit sorts before a letter and after punctuation
                     c (cond (and (zero? ta) (zero? tb)) (compare na nb)
                             (and (= 1 ta) (= 1 tb)) (ranks ra rb)
                             (zero? ta) (if (< (first rb) 1000) 1 -1)
                             :else (if (< (first ra) 1000) -1 1))]
                 (if (zero? c) (recur (rest x) (rest y)) c)))))))

(def ^:private panel-skip
  "The relations the panel leaves out: links and citations have their own places."
  [":node/links-to" ":node/cites" ":tx/basis" ":ann/on" ":log/mentions"])

(defn title-order
  "Titles in the order the viewer lists them (`natural-compare`)."
  [titles]
  (vec (sort natural-compare titles)))

(defn- by-title
  "Entities in the order of their titles, each title found and read for its order
  once (a comparator that does either does it many times over for each)."
  [ctx eids]
  (->> eids
       (mapv (fn [e] (let [t (title-of ctx e)] [t (natural-key t) e])))
       (sort (fn [[ta ka] [tb kb]] (natural-compare ta tb ka kb)))
       (mapv peek)))

(defn- panel-parts
  "What page-panel and page-panel-data share: the page's entity, what it pulls,
  its relations grouped by label, its counts, its history, its neighbourhood's
  query -> nil where the graph has no such node."
  [{:keys [db schema]} ref]
  (let [;; what the snapshot derives about a page (a health check's finding) is not one
        ;; of its relations
        derived (for [[a spec] schema
                      :when (and (= "derived" (get spec ":graph/layer"))
                                 (= ":db.type/ref" (get spec ":db/valueType")))]
                  a)
        panel-skip (into panel-skip (sort derived))
        ;; a quiet reference (the schema's :graph/quiet: an Ask run's seed, what a tool
        ;; call read) is listed by what holds it, never by what it points at
        quiet (set (for [[a spec] schema :when (true? (get spec ":graph/quiet"))] (g/kw a)))
        {:keys [eid rels]} (-> (g/relations db ref {:skip (map g/kw panel-skip)})
                               (update :rels (fn [rs] (into [] (remove #(and (= "in" (:dir %)) (quiet (:attr %)))) rs))))]
    (when eid
      (let [ctx    (context db schema)
            p      (d/pull db [:entity/type :entity/role :person/born :person/died :work/year :entity/aliases
                               :node/category :node/words :node/created :node/modified :node/commits]
                           eid)
            many   (fn [x] (if (coll? x) (sort (map str x)) [(str x)]))
            there? (fn [x] (and (some? x) (not= 0 x) (not= "" x) (not (and (coll? x) (empty? x)))))
            label  (fn [{:keys [attr dir]}]
                     (let [a (str attr) spec (get schema a)]
                       (if (= "out" dir)
                         (or (get spec ":graph/label") a)
                         (or (get spec ":graph/inverse") (str "← " a)))))
            groups (reduce (fn [acc r]
                             (let [l (label r)]
                               (if (some #(= l (first %)) acc)
                                 (mapv (fn [[k es]] (if (= k l) [k (conj es (:eid r))] [k es])) acc)
                                 (conj acc [l [(:eid r)]]))))
                           []
                           (sort-by (juxt #(if (= "out" (:dir %)) 0 1) (comp str :attr) :eid) rels))
            ;; citations, then annotations, each way, counted from the indexes
            counts (for [a [:node/cites :ann/on]
                         :let [n (count (distinct (concat (map :v (d/datoms db :eavt eid a))
                                                          (map :e (d/datoms db :avet a eid)))))]
                         :when (pos? n)]
                     [a n])
            history (->> (g/run-query db "[:find ?seq ?date ?op ?title :in $ ?e :where [?l :log/mentions ?e] [?l :log/seq ?seq] [?l :log/date ?date] [?l :log/op ?op] [?l :log/title ?title]]" eid)
                         (sort-by first #(compare %2 %1))
                         (take 6))
            ;; only ref-typed attributes: with a variable ?rel, an integer value
            ;; would otherwise pass for an entity
            ego-attrs (-> (for [[a s] schema
                                :when (and (= ":db.type/ref" (get s ":db/valueType"))
                                           (not (some #{a} panel-skip))
                                           (not (quiet (g/kw a)))
                                           (not= a ":source/extracted-from"))]
                            a)
                          sort vec (conj ":node/links-to"))
            ego-q  (str "[:find ?a ?rel ?b\n :in $ ?page\n :where\n [?p :node/ref ?page]\n"
                        " (or (and [?p ?rel ?b] [(identity ?p) ?a])\n     (and [?a ?rel ?p] [(identity ?p) ?b]))\n"
                        " [(contains? #{" (str/join " " ego-attrs) "} ?rel)]\n"
                        " [?a :node/ns \"wiki\"]\n [?b :node/ns \"wiki\"]]")]
        {:ctx ctx :eid eid :p p :many many :there? there? :groups groups
         :history history :ego-q ego-q :ego-attrs (mapv g/kw ego-attrs)
         :stats (vec (concat
                       (remove nil?
                               [(when (there? (:node/category p)) (str (:node/category p)))
                                (when (there? (:node/words p)) (str (:node/words p) " words"))
                                (when (there? (:node/created p)) (str "created " (:node/created p)))
                                (when (there? (:node/modified p)) (str "modified " (:node/modified p)))
                                (when (there? (:node/commits p)) (str (:node/commits p) " commits"))])
                       (for [[a n] counts]
                         (if (= ":node/cites" (str a)) (str n " citations") (str n " annotations")))))}))))

(defn page-panel
  "What the graph says of a page, for the viewer's \"in the graph\" panel
  -> nil where the graph has no such node, else
  {:facts [html ...] (its type, roles, years, aliases)
   :groups [[label [entity-link html ...]] ...] (its typed relations, both ways,
     labelled from the schema; the entities by title in natural order; the ones
     it has to others first, each way by attribute)
   :stats [text ...] :history [[date op title] ...] (its last six log entries)
   :ego {:html (its neighbourhood drawn as a graph; nil without typed
     relations) :href (the same in the explorer)}}."
  [snapshot ref]
  (when-let [{:keys [ctx eid p many there? groups stats history ego-q]} (panel-parts snapshot ref)]
    {:facts   (vec (remove nil?
                           [(when (there? (:entity/type p)) (str "<span class=\"gp-type\">" (esc (:entity/type p)) "</span>"))
                            (when (there? (:entity/role p)) (esc (str/join ", " (many (:entity/role p)))))
                            (when (or (there? (:person/born p)) (there? (:person/died p)))
                              (str (if (some? (:person/born p)) (:person/born p) "?") "–"
                                   (if (some? (:person/died p)) (:person/died p) "?")))
                            (when (there? (:work/year p)) (str (:work/year p)))
                            (when (there? (:entity/aliases p))
                              (str "<em>" (esc (str/join " · " (many (:entity/aliases p)))) "</em>"))]))
     :groups  (vec (for [[l eids] groups]
                     [l (mapv #(entity-link ctx %)
                              (by-title ctx (distinct eids)))]))
     :stats   stats
     :history (vec (for [[_ date op title] history] [(str date) (str op) (str title)]))
     :ego     {:href (explorer-href ego-q [ref] "graph")
               :html (when (seq groups)
                       (:html (render snapshot ego-q [ref] "graph"
                                      {:height 300 :focus eid :distance 90 :labels true})))}}))

(defn- ego-triples
  "What `ego-q` finds for the page `eid`, read from the indexes: [a rel b] for each
  of `attrs` from or to the page, both ends wiki pages, sorted. (The query matches
  [?a ?rel ?p] against every datom in the graph: the explorer is given it to change
  and run again, the panel is not drawn by it.)"
  [db eid attrs]
  (let [wiki? (fn [e] (boolean (seq (d/datoms db :eavt e :node/ns "wiki"))))]
    (when (wiki? eid)
      (vec (sort (distinct (concat (for [a attrs dt (d/datoms db :eavt eid a) :when (wiki? (:v dt))] [eid a (:v dt)])
                                   (for [a attrs dt (d/datoms db :avet a eid) :when (wiki? (:e dt))] [(:e dt) a eid]))))))))

(def ^:private panels
  "The panels' data made lately over the graph last asked of, [[db schema ref data]
  ...], the latest first: a page is drawn again whenever anything on it changes,
  and what the same graph says of it is the same. Only one graph's are kept."
  (atom []))

(declare page-panel-data*)

(defn page-panel-data
  "`page-panel-data*`, kept: asked again of the same graph (not an equal one) for
  the same page, it is not made again."
  [{:keys [db schema] :as snapshot} ref]
  (let [same? (fn [[d s r]] (and (identical? d db) (identical? s schema) (= r ref)))]
    (if-let [kept (some (fn [k] (when (same? k) k)) @panels)]
      (nth kept 3)
      (let [data (page-panel-data* snapshot ref)]
        (swap! panels #(into [[db schema ref data]]
                             (comp (filter (fn [k] (identical? db (first k)))) (take 7)) %))
        data))))

(defn- page-panel-data*
  "What the graph says of a page, as data for a port (the \"in the graph\" panel
  drawn natively) -> nil where the graph has no such node, else
  {\"facts\" [{\"text\" \"kind\"} ...] (its type, roles, years, aliases: kind type,
     roles, years or aliases)
   \"groups\" [{\"label\" \"entities\" [presentation ...]} ...] (as page-panel's)
   \"stats\" [text ...] \"history\" [{\"date\" \"op\" \"title\"} ...]
   \"ego\" {\"nodes\" [presentation ...] (the page first) \"edges\" [{\"from\" i \"to\" j
     \"label\"} ...] (indexes into nodes), \"explore\" (its query and inputs, for the
     explorer)}} — the neighbourhood laid out by the port."
  [{:keys [db schema] :as snapshot} ref]
  (when-let [{:keys [ctx eid p many there? groups stats history ego-q ego-attrs]} (panel-parts snapshot ref)]
    (let [;; an entity is in a group and in the neighbourhood both: presented once,
          ;; from what the context found of it for its title
          made    (volatile! {})
          present (fn [e] (or (get @made e)
                              (let [p (mv/presentation-in ctx e)] (vswap! made assoc e p) p)))
          triples (when (seq groups) (ego-triples db eid ego-attrs))
          others  (->> triples (mapcat (fn [[a _ b]] [a b])) (remove #{eid}) distinct
                       (by-title ctx)
                       (take 59)) ; a panel's worth; the explorer has the rest
          nodes   (vec (cons eid others))
          index   (zipmap nodes (range))
          label   (fn [rel] (let [a (str rel)] (or (get-in schema [a ":graph/label"]) a)))]
      {"facts"   (vec (remove nil?
                              [(when (there? (:entity/type p)) {"text" (str (:entity/type p)) "kind" "type"})
                               (when (there? (:entity/role p)) {"text" (str/join ", " (many (:entity/role p))) "kind" "roles"})
                               (when (or (there? (:person/born p)) (there? (:person/died p)))
                                 {"text" (str (if (some? (:person/born p)) (:person/born p) "?") "–"
                                              (if (some? (:person/died p)) (:person/died p) "?"))
                                  "kind" "years"})
                               (when (there? (:work/year p)) {"text" (str (:work/year p)) "kind" "years"})
                               (when (there? (:entity/aliases p))
                                 {"text" (str/join " · " (many (:entity/aliases p))) "kind" "aliases"})]))
       "groups"  (vec (for [[l eids] groups]
                        {"label" l
                         "entities" (mapv present (by-title ctx (distinct eids)))}))
       "stats"   stats
       "history" (vec (for [[_ date op title] history] {"date" (str date) "op" (str op) "title" (str title)}))
       "ego"     {"nodes" (mapv present nodes)
                  "edges" (->> triples
                               (keep (fn [[a rel b]] (when (and (index a) (index b))
                                                       [(index a) (index b) (label rel)])))
                               distinct sort
                               (mapv (fn [[i j l]] {"from" i "to" j "label" l})))
                  "explore" {"query" ego-q "inputs" [ref]}}})))

;; ------------------------------------------------------------------ the schema

(defn schema-view
  "The graph's attributes, for the framework's :schema component (the screen
  /ui/schema, which the wiki has from the framework): read here, not edited —
  the schema is graph/schema.json, changed with the code and the pages that
  explain it. An attribute marked sensitive is left out. Portable: the server
  and the browser's renderer give the same answer."
  [snapshot]
  (when (map? (:schema snapshot))
    {"editable" false
     "attributes"
     (vec (for [[ident spec] (sort-by key (:schema snapshot))
                :when (not (true? (get spec ":graph/sensitive")))]
            {"ident"  ident
             "kind"   (if (= ":db.type/ref" (get spec ":db/valueType")) "ref" "value")
             "many"   (= ":db.cardinality/many" (get spec ":db/cardinality"))
             "unique" (some? (get spec ":db/unique"))
             "layer"  (get spec ":graph/layer" "")
             "doc"    (get spec ":graph/doc" "")
             "own"    false}))}))

(defn query-presets
  "The example queries (wiki.graph.core/presets) as the framework's :query component
  is given them (its :query-presets): the explorer at /graph offers them. Portable."
  []
  (mapv (fn [{:keys [name q inputs view]}]
          (cond-> {"name" name "q" q}
            (seq inputs) (assoc "inputs" (vec inputs))
            view         (assoc "view" view)))
        g/presets))

;; ----------------------------------------------------------------- the host
;;
;; The framework draws an object's link and a graph's node as the wiki would:
;; at the ref's address under its namespace, in its namespace's colour.

(mg/adapt! {:href   href
            :link-attr :node/links-to
            :colors (fn [] {"wiki" "var(--oxblood)" "wp" "#3f6b8a" "rldev" "#3f6b8a" "osdev" "#3f6b8a" "lm" "#3f6b8a"
                            "source" "var(--brass)" "raw" "#7a6a4a" "ann" "#5d7a3f" "fact" "#6b4f7a" "log" "#8a7d64"
                            "tx" "#8a7d64"})})
