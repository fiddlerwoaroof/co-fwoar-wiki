(ns wiki.ui.local
  "The UI renderer in the browser.

  wiki.ui draws a UI as a pure function of (document, library, state, graph
  snapshot), and is portable; this gives it those four here, so the browser
  draws what the server would have drawn — the same code, the same HTML. It is
  the ground for the viewer being built from UIs: a first page load drawn by the
  server and a later one drawn here cannot differ.

    the snapshot    GET /graph.json (graph/db.json; in a share, the share's own
                    cut-down graph.json), loaded into datascript once
    the library     GET /api/ui's \"library\": the composite components as written
    the namespaces  GET /namespaces.json, bound as wiki.namespaces/*namespaces*

  What a component cannot do here is what only the server has: a query that
  calls a granted function (wiki/search over the search index). A document that
  needs one draws its failure, as it would anywhere the grant is missing.

  A capability a component is handed (wiki.ui's :needs) is answered here from
  what any reader may ask for, a share link's reader included — the addresses
  a share serves and its mirror keeps:

    :text      a page's Markdown   GET /api/markdown; in a share the page's own
                                   file (/<ref>?source=true: wiki.forms), which is what
                                   a share serves
    :listing   a folder's entries  GET /api/source-ls, /api/raw-ls
    :search    a search's hits     GET /api/search, shaped by wiki.views/search-hits
                                   with the catalog (/catalog.json), the graph, and
                                   the text of a hit that came without a passage
    :neighbours what is like a page GET /api/neighbours?ref=; in a share its own
                                   neighbours.json — a file, which its mirror keeps:
                                   what is like each covered page among the covered
    :uncovered the sources no page GET /api/neighbours?uncovered=1 (not in a share,
               covers              which covers pages and serves no such list)
    :source-coverage, :collisions  GET /api/coverage, /api/collisions: what the server
                                   works out of the files (not in a share)

  One view of an object, apart from its UI (`view-html`: an inspector's tab), is
  drawn from less, by the framework (co.fwoar.moldable.local): the view's data,
  which the server answers with (POST /api/ui-view) — the part of the graph its
  own drawing of the view read, and what its capabilities answered. Nothing else
  is fetched for it, the whole graph least of all.

  Inside a share (WIKI_BASE) the documents and components to draw with come
  from the share's own /ui.json, since /api/ui is not served there. `page` is
  then what GET /api/ui/<name> answers, made here: it is how a share shows a
  view the server is not there to draw (its search results, a link's card, the
  pages most like one).

  `render` is exported as window.uiLocalRender for the browser test, which
  compares it with the server's drawing of every UI."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.local :as mlocal]
            [co.fwoar.moldable.snapshot :as sent]
            [co.fwoar.moldable.ui :as ui]
            [shadow.cljs.modern :refer [js-await]]
            [wiki.forms :as forms]
            [wiki.markdown.wiki :as markdown]
            [wiki.namespaces :as nss]
            [wiki.refs :as refs]
            [wiki.ui :as wiki-ui]
            [wiki.views :as views]))

(defonce ^:private loaded (atom nil)) ; a promise of {:snapshot :library :namespaces}

(defn- fetch-json [url]
  (-> (js/fetch url)
      (.then (fn [^js r] (if (.-ok r) (.json r) (throw (js/Error. (str url " answered " (.-status r)))))))))

(defn- share? [] (boolean (seq (unchecked-get js/window "WIKI_BASE"))))

(defn load!
  "Fetch what drawing needs (once) -> a promise of it."
  []
  (or @loaded
      (reset! loaded
              (js-await [snap (fetch-json "/graph.json")]
                ;; in a share: its own listing, the documents it may draw and their components
                (js-await [listing (fetch-json (if (share?) "/ui.json" "/api/ui"))]
                  (js-await [nss (fetch-json "/namespaces.json")]
                    {:snapshot   (sent/load-snapshot snap)
                     :library    (sent/load-library (.-library ^js listing))
                     :documents  (js->clj (or (.-documents ^js listing) #js {}))
                     :namespaces (js->clj nss :keywordize-keys true)}))))))

(defonce ^:private texts (atom {})) ; ref -> a page's Markdown text, or :none

(defn- file-text
  "A ref's file, at the ref's own address (wiki.forms) -> a promise of its text, or nil."
  [ref]
  (-> (js/fetch (str "/" (str/join "/" (map views/url-encode (str/split ref #"/"))) forms/source-query))
      (.then (fn [^js r] (when (.-ok r) (.text r))))
      (.catch (fn [_] nil))))

(defn- fetch-text!
  "A page's Markdown into `texts` -> a promise. In a share it is the page's own
  file that is read: a share serves the files of the pages it covers (its mirror
  keeps them) and no /api/markdown."
  [ref namespaces]
  (if (share?)
    (-> (file-text (str (get (binding [nss/*namespaces* namespaces] (views/describe-ref ref)) "ref")))
        (.then (fn [text] (swap! texts assoc ref (if (string? text) text :none)))))
    (-> (js/fetch (str "/api/markdown?ref=" (views/url-encode ref)))
        (.then (fn [^js r] (if (.-ok r) (.json r) nil)))
        (.then (fn [^js out] (swap! texts assoc ref (if out (.-text out) :none))))
        (.catch (fn [_] (swap! texts assoc ref :none))))))

(defonce ^:private listings (atom {})) ; folder ref -> its entries, or :none

(defn- fetch-listing!
  "A folder's entries into `listings` -> a promise."
  [ref]
  (let [[_ ns path] (re-matches #"(source|raw):(.*)" ref)
        url (str "/api/" (if (= "raw" ns) "raw-ls" "source-ls") "/"
                 (str/join "/" (map views/url-encode (remove str/blank? (str/split (or path "") #"/")))))]
    (-> (js/fetch url)
        (.then (fn [^js r] (if (.-ok r) (.json r) nil)))
        (.then (fn [^js out]
                 (swap! listings assoc ref
                        (if out
                          (mapv (fn [^js e] {:name (.-name e) :dir (.-dir e)}) (array-seq (.-entries out)))
                          :none))))
        (.catch (fn [_] (swap! listings assoc ref :none))))))

(defonce ^:private searches (atom {})) ; [q mode] -> what the cards show (wiki.views/search-hits), or :none
(defonce ^:private catalog (atom nil)) ; a promise of the catalog's documents, by path
(defonce ^:private models-cache (atom :unloaded)) ; [[id label role default?] ...], or :unloaded

(defn- fetch-models!
  "Fetch available models into `models-cache` -> a promise."
  []
  (if (share?)
    (do (reset! models-cache []) (js/Promise.resolve []))
    (-> (fetch-json "/api/models")
        (.then (fn [out]
                 (reset! models-cache (wiki-ui/available-models (js->clj out)))))
        (.catch (fn [_] (reset! models-cache []))))))

(defn- fetch-search!
  "A search's hits, shaped as the cards show them, into `searches` -> a promise.
  A hit that came without a passage is shown by a snippet of its text, which is
  fetched with it."
  [[q mode :as k] {:keys [snapshot namespaces]}]
  (let [docs (or @catalog
                 (reset! catalog (-> (fetch-json "/catalog.json")
                                     (.then (fn [c] (get (js->clj c) "docs")))
                                     (.catch (fn [_] {})))))]
    (-> (js/fetch (str "/api/search?" (js/URLSearchParams. #js {:q q :mode mode :n "12"})))
        (.then (fn [^js r] (if (.-ok r) (.json r) (throw (js/Error. "no search")))))
        (.then (fn [out]
                 (let [out   (js->clj out)
                       bare  (for [h (get out "hits") :when (not (get h "chunk"))] (get h "path"))]
                   (js-await [docs docs]
                     (js-await [texts (js/Promise.all (clj->js (map (fn [path] (file-text (binding [nss/*namespaces* namespaces] (refs/ref-for-path (nss/all) path)))) bare)))]
                       (let [text (zipmap bare (array-seq texts))]
                         (swap! searches assoc k
                                (assoc (binding [nss/*namespaces* namespaces]
                                         (views/search-hits out {:docs docs :db (:db snapshot) :text text}))
                                       :mode mode))))))))
        (.catch (fn [_] (swap! searches assoc k :none))))))

(defonce ^:private neighbours (atom {}))   ; ref -> [{"ref" "title" "similarity" "linked"} ...], or :none
(defonce ^:private shared-neighbours (atom nil)) ; in a share: a promise of its neighbours.json's {ref [...]}
(defonce ^:private uncovered (atom :unloaded))   ; [{"ref" "title" "similarity" "closest"} ...], :none, or :unloaded

(defn- fetch-neighbours!
  "What is like a document into `neighbours` -> a promise. In a share it is the
  share's own file that is read, once: every covered page's neighbours among the
  covered pages (a share answers no /api/neighbours, and its mirror works nothing
  out)."
  [ref]
  (-> (if (share?)
        (-> (or @shared-neighbours
                (reset! shared-neighbours
                        (-> (fetch-json "/neighbours.json")
                            (.then (fn [out] (get (js->clj out) "neighbours")))
                            (.catch (fn [_] {})))))
            (.then (fn [by-ref] (get by-ref ref))))
        (-> (js/fetch (str "/api/neighbours?" (js/URLSearchParams. #js {:ref ref})))
            (.then (fn [^js r] (if (.-ok r) (.json r) nil)))
            (.then (fn [out] (when out (get (js->clj out) "neighbours"))))))
      (.then (fn [found] (swap! neighbours assoc ref (if (vector? found) found :none))))
      (.catch (fn [_] (swap! neighbours assoc ref :none)))))

(defn- fetch-uncovered!
  "The sources no page covers into `uncovered` -> a promise (none in a share)."
  []
  (if (share?)
    (do (reset! uncovered :none) (js/Promise.resolve nil))
    (-> (js/fetch "/api/neighbours?uncovered=1")
        (.then (fn [^js r] (if (.-ok r) (.json r) nil)))
        (.then (fn [out]
                 (let [found (when out (get (js->clj out) "uncovered"))]
                   (reset! uncovered (if (vector? found) found :none)))))
        (.catch (fn [_] (reset! uncovered :none))))))

(defonce ^:private worked-out (atom {})) ; "coverage" | "collisions" -> the server's answer, or :none

(defn- fetch-worked-out!
  "What the server works out of the files — how the sources are cited (\"coverage\"),
  where the plans that wait meet (\"collisions\") — into `worked-out` -> a promise
  (none in a share, which serves neither)."
  [what]
  (if (share?)
    (do (swap! worked-out assoc what :none) (js/Promise.resolve nil))
    (-> (js/fetch (str "/api/" what))
        (.then (fn [^js r] (if (.-ok r) (.json r) nil)))
        (.then (fn [out]
                 (let [found (when out (get (js->clj out) what))]
                   (swap! worked-out assoc what (if (coll? found) found :none)))))
        (.catch (fn [_] (swap! worked-out assoc what :none))))))

(def ^:private output-cache (ui/make-output-cache))

(defonce ^:private framed* (atom nil)) ; [text document]

(defn- framed
  "A UI document (its EDN text) as the frame shows it: with the command tables of the
  panes it is put in (co.fwoar.moldable.ui/in-frame), as the server reads it. The
  frame is the one the documents name `shell` (a share's), else the one the server
  wrote beside the frame's table (#shell-ui's \"frame\")."
  [source documents]
  (let [doc  (ui/parse source)
        text (or (get documents "shell")
                 (some-> (js/document.getElementById "shell-ui") .-textContent not-empty
                         js/JSON.parse (unchecked-get "frame")))
        f    (when (and (string? text) (seq text))
               (if (= text (first @framed*))
                 (second @framed*)
                 (let [d (try (ui/parse text) (catch :default _ nil))]
                   (reset! framed* [text d])
                   d)))]
    (if f (ui/in-frame doc f) doc)))

(defn- drawn
  "Draw a UI document (its EDN text) in a state ({slot value}) with `draw`
  (co.fwoar.moldable.ui/render or /panes, which take the same arguments) -> a
  promise of what it gives.

  Drawing is synchronous and a page's text is fetched, so a document that draws
  pages is drawn, the texts it asked for and did not have are fetched, and it is
  drawn again — until it asks for none it lacks."
  ([draw source state] (drawn draw source state nil 0))
  ([draw source state extra] (drawn draw source state extra 0))
  ([draw source state extra round]
   (js-await [{:keys [snapshot library namespaces] :as loaded} (load!)]
     (let [missing (volatile! #{})
           unlisted (volatile! #{})
           unsearched (volatile! #{})
           unmodeled (volatile! false)
           unlikened (volatile! #{})
           uncovered? (volatile! false)
           unworked (volatile! #{})
           worked (fn [what]
                    (fn []
                      (let [found (get @worked-out what)]
                        (cond (= :none found) nil
                              (some? found) found
                              :else (do (vswap! unworked conj what) nil)))))
           out (binding [nss/*namespaces* namespaces]
                 (draw snapshot (framed source (:documents loaded))
                            (merge
                             {:library library
                              :cache output-cache
                              :cap-version [(count @texts) (count @listings) (count @searches)
                                            (if (vector? @models-cache) (count @models-cache) -1)
                                            (count @neighbours) (if (= :unloaded @uncovered) -1 0)
                                            (count @worked-out)]
                              ;; the graph's attributes, as the server gives them
                              :schema (fn [] (views/schema-view snapshot))
                              :query-presets views/query-presets
                              :models (fn []
                                        (if (= :unloaded @models-cache)
                                          (do (vreset! unmodeled true) nil)
                                          @models-cache))
                              :state (into {} (for [[k v] state] [(keyword k) v]))
                              :text (fn [ref]
                                      (let [t (get @texts ref)]
                                        (cond (string? t) t
                                              (= :none t) nil
                                              :else (do (vswap! missing conj ref) nil))))
                              :listing (fn [ref]
                                         (let [l (get @listings ref)]
                                           (cond (vector? l) l
                                                 (= :none l) nil
                                                 :else (do (vswap! unlisted conj ref) nil))))
                              :neighbours (fn [ref]
                                            (let [found (get @neighbours ref)]
                                              (cond (vector? found) found
                                                    (= :none found) nil
                                                    :else (do (vswap! unlikened conj ref) nil))))
                              :uncovered (fn []
                                           (let [found @uncovered]
                                             (cond (vector? found) found
                                                   (= :none found) nil
                                                   :else (do (vreset! uncovered? true) nil))))
                              :source-coverage (worked "coverage")
                              :collisions (worked "collisions")
                              :search (fn [q mode]
                                        (let [found (get @searches [q mode])]
                                          (cond (map? found) found
                                                (= :none found) nil
                                                :else (do (vswap! unsearched conj [q mode]) nil))))}
                             extra)))]
       (if (or (and (empty? @missing) (empty? @unlisted) (empty? @unsearched) (not @unmodeled)
                    (empty? @unlikened) (not @uncovered?) (empty? @unworked))
               (>= round 4))
         out
         (js-await [_ (js/Promise.all (clj->js (concat (map #(fetch-text! % namespaces) @missing) (map fetch-listing! @unlisted)
                                                         (map #(fetch-search! % loaded) @unsearched)
                                                         (when @unmodeled [(fetch-models!)])
                                                         (map fetch-neighbours! @unlikened)
                                                         (when @uncovered? [(fetch-uncovered!)])
                                                         (map fetch-worked-out! @unworked))))]
           (drawn draw source state extra (inc round))))))))

(defn render-records
  "Draw a UI document (its EDN text) into an output-record tree given `state`
  and `known` ({uid token}) -> a promise as co.fwoar.moldable.ui/render-records."
  ([source state] (render-records source state nil))
  ([source state known]
   (drawn ui/render-records source state {:known-tokens (or known {})})))

(defn render
  "Draw a UI document (its EDN text) in a state ({slot value}) -> a promise of
  {:title :html :problems :state}, as co.fwoar.moldable.ui/render."
  [source state]
  (drawn ui/render source state))

(defn panes
  "A UI document (its EDN text) in a state as its pane tree -> a promise of what
  co.fwoar.moldable.ui/panes gives: the same tree GET /api/ui/<name>?format=panes
  answers, made here."
  [source state]
  (drawn ui/panes source state))

(defn page
  "What GET /api/ui/<name>?state= answers — {\"name\" \"regions\" \"html\" \"state\"
  \"table\"} — made here: the document drawn in the browser, from what any reader
  may ask for -> a promise of it. For a view the server is not there to draw: a
  share link's, whose mirror keeps files and answers a search but draws nothing."
  [name given]
  (js-await [{:keys [snapshot documents library]} (load!)]
    (js-await [source (if-let [text (get documents name)]
                        (js/Promise.resolve text)
                        (-> (fetch-json (str "/api/ui/" (views/url-encode name)))
                            (.then (fn [^js out] (.-source out)))))]
      (js-await [{:keys [html state regions]} (render source given)]
        (let [table (ui/table (framed source documents) (:db snapshot) library)]
          {"name"    name
           "html"    html
           "regions" (into {} (for [[k v] regions] [(cljs.core/name k) v]))
           "state"   (ui/plain (or state {}))
           "table"   table
           ;; (and one that asks about the object it is given, for what its gadgets give)
           "tested"  {"commands" (ui/enabled-commands snapshot (framed source documents) state library
                                                      (ui/gadget-objects table [html regions]))}})))))

(defn page-records
  "Incremental record-tree counterpart of `page` -> {\"name\" \"records\"
  \"regions\" \"state\" \"table\"} for `replay/replay-into!`."
  [name given known]
  (js-await [{:keys [snapshot documents library]} (load!)]
    (js-await [source (if-let [text (get documents name)]
                        (js/Promise.resolve text)
                        (-> (fetch-json (str "/api/ui/" (views/url-encode name)))
                            (.then (fn [^js out] (.-source out)))))]
      (js-await [{:keys [records state regions]} (render-records source given known)]
        (let [table (ui/table (framed source documents) (:db snapshot) library)]
          {"name"    name
           "records" records
           "regions" (into {} (for [[k v] regions] [(cljs.core/name k) v]))
           "state"   (ui/plain (or state {}))
           "table"   table
           ;; (and one that asks about the object it is given, for what its gadgets give)
           "tested"  {"commands" (ui/enabled-commands snapshot (framed source documents) state library
                                                      (ui/gadget-objects table [records regions]))}})))))

(defonce ^:private namespaces* (atom nil)) ; a promise of namespaces.json

(defn- namespaces! []
  (or @namespaces*
      (reset! namespaces* (-> (fetch-json "/namespaces.json")
                              (.then (fn [nss] (js->clj nss :keywordize-keys true)))))))

(defn view-html
  "One view of an object apart from its UI — what an :inspector's panel holds for a
  view it did not work out — drawn here -> a promise of the HTML (nil where the
  object has no such view). `asked`: {:name (the UI) :source (a designer's working
  copy, or \"\") :state :object :view :type}.

  It is the framework's (co.fwoar.moldable.local/view-html: the server is asked for
  **the view's data** — POST /api/ui-view — and the view is drawn from that, the
  same code over the same answers), with the namespaces bound that the wiki's
  components resolve refs by.

  In a share there is no such address: the view is drawn from what the share
  serves, as its other views are (`drawn`)."
  [{:keys [name source state object view type] :as asked}]
  (if (share?)
    (let [as (when (ui/value? object) (some-> (not-empty type) keyword))]
      (js-await [{:keys [documents]} (load!)]
        (when-let [text (or (not-empty source) (get documents name))]
          (js-await [out (drawn (fn [snapshot doc opts] (ui/view-drawing snapshot doc opts object view as)) text state)]
            (:html out)))))
    (js-await [nss (namespaces!)]
      (mlocal/view-html asked {:around (fn [draw] (binding [nss/*namespaces* nss] (draw)))}))))

(defn ^:export view-html-js
  "For JavaScript and the browser test: ({name, source, state, object, view, type})
  -> a promise of the HTML."
  [asked]
  (view-html (js->clj asked :keywordize-keys true)))

(set! (.-uiLocalViewHtml js/window) view-html-js)

(defn ^:export page-records-js
  "For JavaScript and tests: (name, state object, known tokens object) -> a
  promise of what `page-records` gives, as a JavaScript object."
  [name given known]
  (js-await [out (page-records name (js->clj (or given #js {})) (js->clj (or known #js {})))]
    (clj->js out)))

(set! (.-uiLocalPageRecords js/window) page-records-js)

(defn ^:export page-js
  "For JavaScript and the browser test: (name, state object) -> a promise of
  what `page` gives, as a JavaScript object."
  [name given]
  (js-await [out (page name (js->clj (or given #js {})))]
    (clj->js out)))

(set! (.-uiLocalPage js/window) page-js)

(defn ^:export render-js
  "For JavaScript: (source, state object) -> a promise of the HTML."
  [source state]
  (js-await [out (render source (js->clj (or state #js {})))]
    (:html out)))

(set! (.-uiLocalRender js/window) render-js)

(defn ^:export panes-js
  "For JavaScript and the browser test: (source, state object) -> a promise of
  the pane tree, as a JavaScript object."
  [source state]
  (js-await [out (panes source (js->clj (or state #js {})))]
    (clj->js out)))

(set! (.-uiLocalPanes js/window) panes-js)

;; co.fwoar.markdown in the browser: the text of a document -> the HTML the server
;; draws from the same text (GET /api/markdown), for the browser test to compare
(set! (.-wikiMarkdownHtml js/window) (fn [text] (markdown/html (markdown/parse text))))
