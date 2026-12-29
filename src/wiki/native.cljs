(ns wiki.native
  "The core the wiki's native apps run (WikiKit, in JavaScriptCore): the moldable
  native core (co.fwoar.moldable-native.api) with what the wiki adds — its objects
  (pages: an entity with a :node/ref), its components (wiki.ui) and its Markdown —
  so a page drawn on the device, with the server out of reach, is the pane tree the
  server would have drawn. It is what wiki.ui.local is to the browser, for a port.

  A drawing is handed what the server hands it (wiki.ui-store's `drawing`), from
  what the port keeps (its offline copy), through the host object the port sets on
  the global, `moldableHost`:

    text(ref)       a page's Markdown, or null where the copy lacks it (the page is
                    then drawn as it is wherever its text is not at hand)
    namespaces()    the knowledge base's namespaces.json, as its text (bound as
                    wiki.namespaces/*namespaces*, as the browser binds it)
    neighbours(ref) what the server last said is like a document (wiki.neighbours/of's
                    answer, as JSON text), or null where the copy holds none: the
                    :neighbours capability — the vectors are the server's, so offline
                    a document's neighbours are those it was last drawn with
    uncovered()     the sources no page covers, as the server last said them (JSON
                    text), or null: the :uncovered capability, kept the same way

  It offers its port (`moldableCore.offered`):

    mathml(tex, \"inline\" | \"block\")   a formula as MathML, by KaTeX (wiki.math),
                                       which the port lays out itself
    annotation-page(id)                the page a note is on (its ref), from the graph
                                       loaded, or null: what a note's own address
                                       (/ann:<id>) shows, as the browser finds it
    annotation-page-args(id)           the JSON [query, \"ann:<id>\"] for /api/graph?fn=q
                                       when the offline snapshot is not loaded yet
    shown-by(ref)                      the UI document that shows a ref, by its
                                       namespace and kind (wiki.views/shown-by, the
                                       server's rule)
    describe-ref(ref)                  everything a port asks of a ref (canonical ref,
                                       ui, href, path, kicker, label, title, ns, rest,
                                       annotatable), as JSON (wiki.views/describe-ref)
    command-table()                    the wiki's default command table as JSON, before
                                       a UI tree has loaded
    explore-object(ref)                its neighbourhood as the explorer runs it, as
                                       JSON {query, inputs} (the graph panel's
                                       \"explore neighbourhood\"), or null where the
                                       graph loaded has no such page
    explorer-href(query, input, view)  where a query is explored: the address of the
                                       document graph with that query, its one input
                                       (or none: empty) and its view, as the browser
                                       goes there (wiki.views/explorer-href)
    reaches(ref, shown, limit)         what a reader of the page `ref` is likely to open
                                       next, the likeliest first (wiki.ahead/reaches):
                                       `shown` the refs linked in what is drawn, in
                                       reading order, as a JSON array; then what the
                                       graph loaded says is near. JSON [{ref, why} …]:
                                       what the port fetches ahead
    copy-holds(name, state)            whether the copy holds all a drawing of the UI
                                       `name` in `state` (JSON) needs to be the server's
                                       (wiki.ahead/copy-holds?: not a UI only the server
                                       draws, its page's text at hand): \"true\" or
                                       \"false\" — what the port draws first from the copy
    share-coverage(preview, without)   what a share link would still cover with pages
                                       left out (wiki.coverage: the browser's own
                                       reckoning): `preview` what the server said the
                                       link would cover (wiki.share/preview, as JSON),
                                       `without` the refs left out, a JSON array. JSON
                                       {states {ref \"in\" | \"out\" | \"dropped\"}, line}:
                                       a page left out takes with it the pages reachable
                                       only through it, and the line counts each kind
    said(reference)                    a reference to a fact (said:COMMIT/ATTR/REF#VALUE,
                                       wiki.graph.said) resolved over the copy held, as
                                       JSON {reference, ref, attr, value, commit, held},
                                       while the assertion stands there; else null, and
                                       only the server (a store with history) can say
                                       what became of it

  What the wiki's own commands leave to its script in the browser (the similar
  pages of the page shown, at their address) it says in the framework's effects,
  for a port to do (`said`, co.fwoar.moldable-native.api/effects!).

  The graph's attributes are read from the graph loaded (wiki.views/schema-view).
  What only the server has — a folder's listing, a search — is not given, and
  what needs it draws its absence; so does what is like what, where the host
  kept no answer of the server's. The models that can be asked are what the
  server last said of them (GET /api/models), where the host kept its answer
  (`models`).

  The wiki's commands that write — a reply, a ticket filed or moved, a note, a
  passage marked, a page saved — are requests the device's outbox holds
  (wiki.write-effects; the core's `outboxEffect` and `outboxStep`): the port builds no
  body and sends none itself.

  scripts/build-native.sh compiles it into WikiKit's resources (wiki-core.js)."
  (:require [co.fwoar.moldable.ui :as ui]
            [co.fwoar.moldable-native.api :as api]
            [datascript.core :as d]
            [wiki.ahead :as ahead]
            [wiki.coverage :as coverage]
            [wiki.graph.core]
            [wiki.graph.said :as said]
            [wiki.journal-months :as journal-months]
            [wiki.math :as math]
            [wiki.namespaces :as nss]
            [wiki.ui]
            [wiki.views :as views]
            ;; (the wiki's effects that write, as requests: what `outboxEffect` reads)
            [wiki.write-effects]))

(defonce ^:private namespaces (atom [nil nil])) ; [the text the host gave, it read]

(defn- namespaces-now
  "The namespaces the host has (read again only when its text changes), or nil."
  []
  (when-let [text (api/host "namespaces")]
    (let [[had read] @namespaces]
      (if (= had text)
        read
        (let [read (try (js->clj (js/JSON.parse text) :keywordize-keys true) (catch :default _ nil))]
          (reset! namespaces [text read])
          read)))))

(defn- active-namespaces []
  (or (namespaces-now)
      (throw (ex-info "namespaces.json has not been provided to wiki-core" {}))))

(defn- kept
  "What the host kept of the server's answers under `name` (JSON text, asked with
  `args`) -> the answer as data, or nil where it kept none or it does not read."
  [name & args]
  (let [text (apply api/host name args)]
    (when (string? text)
      (try (js->clj (js/JSON.parse text)) (catch :default _ nil)))))

(api/configure!
 {:given  (fn [snapshot]
            {:text   (fn [ref] (let [t (api/host "text" ref)] (when (string? t) t)))
             ;; what is like what is worked out of the server's vectors: here it is
             ;; what the server last said, where the port kept it
             :neighbours (fn [ref] (let [found (kept "neighbours" ref)] (when (vector? found) found)))
             :uncovered  (fn [] (let [found (kept "uncovered")] (when (vector? found) found)))
             ;; the models that can be asked: the registry the server last sent
             ;; (GET /api/models), where the port kept it — a picker drawn here offers
             ;; what the browser's offers (facts#cfa487f0)
             :models     (fn [] (let [registry (kept "models")] (when (map? registry) (wiki.ui/available-models registry))))
             :schema (fn [] (views/schema-view snapshot))
             :query-presets views/query-presets})
  :around (fn [draw]
            (binding [nss/*namespaces* (active-namespaces)] (draw)))})

(api/offer! "mathml" (fn [tex display] (math/html tex (= display "block"))))

(def annotation-page-query
  "[:find [?r ...] :in $ ?a :where [?e :node/ref ?a] [?e :ann/on ?p] [?p :node/ref ?r]]")

(defn annotation-page
  "The page the annotation `id` is on (the first, by ref, of those it annotates) in
  the snapshot, or nil."
  [snapshot id]
  (when-let [db (:db snapshot)]
    (first (sort (d/q '[:find [?r ...] :in $ ?a
                        :where [?e :node/ref ?a] [?e :ann/on ?p] [?p :node/ref ?r]]
                      db (str "ann:" id))))))

(api/offer! "annotation-page" (fn [id] (annotation-page (api/snapshot) id)))

(api/offer! "annotation-page-args"
            (fn [id] (js/JSON.stringify #js [annotation-page-query (str "ann:" id)])))

(api/offer! "shown-by"
            (fn [ref] (binding [nss/*namespaces* (active-namespaces)] (views/shown-by ref))))

(api/offer! "describe-ref"
            (fn [ref]
              (binding [nss/*namespaces* (active-namespaces)]
                (js/JSON.stringify (clj->js (views/describe-ref ref))))))

;; what is being shown, for the frame's :router (its live :current): a page's
;; address is the wiki's to read — which part of the viewer a ref belongs to
(api/shows!
 (fn [[command page]]
   (case command
     "show-home"  (views/shows (views/describe-ref "index"))
     "show-page"  (views/shows (views/describe-ref (if (seq page) page "index")))
     "show-graph" {"part" "graph" "kind" "graph"}
     nil)))

(defn- plain-arg
  "An effect's argument as the loop bound it ({\"value\" text}, a presentation, or a
  literal) -> its text."
  [a]
  (str (if (map? a) (or (get a "value") (get a "object")) a)))

(defn said
  "The wiki's own effects that are not a port's to know, said as the framework's
  (co.fwoar.moldable-native.api/effects!) — what the browser's shell does for them
  in its script (wiki.ui.shell), said once for every port:

    similar-current      the address of what is like the page shown (the slot
                         `page`), /similar/<its address>, followed (`navigate` to
                         it): a row of the route table, show-similar, says what
                         that address shows
    show-similar ref     the view of the pages most like it, ui/similar.edn, in the
                         state {of ref} (`show-ui` with that state): drawn by the
                         server, or here from the neighbours the port kept
    journal-step j by    the month after (by \"newer\") or before (\"older\") the one
                         the journal j's page shows (the slot `page`), of the graph
                         held here (wiki.journal-months/step): that page shown
                         (`show-page`), nothing at that end

  nil for any other effect: the port does it as it is."
  [[effect & args] state]
  (case effect
    "similar-current"
    (let [shown (get state "page")]
      (if (seq (plain-arg shown))
        (let [{:strs [ref href]} (views/describe-ref (plain-arg shown))]
          [["navigate" {"object" ref "type" (views/fallback-presentation-type ref)
                        "href" (str "/similar" href)}]])
        []))
    "show-similar"
    (let [{:strs [ref]} (views/describe-ref (plain-arg (first args)))]
      [["show-ui" {"value" "similar"} {"of" ref}]])
    "journal-step"
    (let [[journal by] (map plain-arg args)
          shown        (plain-arg (get state "page"))
          to           (some-> (:db (api/snapshot))
                               (journal-months/step journal (if (seq shown) shown journal) by))]
      (if to [["show-page" to]] []))
    nil))

(api/effects! said)

(api/offer! "command-table"
            (fn [] (js/JSON.stringify (clj->js (ui/table {})))))

(api/offer! "explore-object"
            (fn [ref]
              (when-let [explore (get-in (views/page-panel-data (api/snapshot) ref) ["ego" "explore"])]
                (js/JSON.stringify (clj->js explore)))))

(api/offer! "explorer-href"
            (fn [query input view]
              (views/explorer-href (str query) (if (seq (str input)) [(str input)] []) (or (not-empty (str view)) "table"))))

(api/offer! "reaches"
            (fn [ref shown limit]
              (let [shown (try (js->clj (js/JSON.parse shown)) (catch :default _ []))
                    limit (let [n (js/parseInt limit 10)] (if (js/isNaN n) 24 n))]
                (js/JSON.stringify
                 (clj->js (ahead/reaches (:db (api/snapshot)) ref (filterv string? shown) limit))))))

(api/offer! "copy-holds"
            (fn [name state]
              (let [state (try (js->clj (js/JSON.parse state)) (catch :default _ {}))]
                (str (ahead/copy-holds? (str name) (if (map? state) state {})
                                        (fn [ref] (let [t (api/host "text" ref)] (when (string? t) t))))))))

(api/offer! "share-coverage"
            (fn [preview without]
              (let [preview (try (js->clj (js/JSON.parse preview)) (catch :default _ nil))
                    without (try (filterv string? (js->clj (js/JSON.parse without))) (catch :default _ []))]
                (when (map? preview)
                  (js/JSON.stringify
                   (clj->js {"states" (coverage/states preview without)
                             "line"   (coverage/line preview without)}))))))

(api/offer! "said"
            (fn [reference]
              (let [db (:db (api/snapshot))
                    found (when db (try (said/local db reference) (catch :default _ nil)))]
                (when found
                  (js/JSON.stringify
                   (clj->js (-> (select-keys found [:reference :ref :commit :held])
                                (assoc :attr (subs (str (:attr found)) 1)
                                       :value (said/shown (:value found))))))))))

(api/install!)
