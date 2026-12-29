(ns wiki.ui-store
  "Where a knowledge base keeps its moldable UIs (wiki.ui), and the `ui` command.

    ui/<name>.edn             a UI document, shown by the viewer at /ui/<name>
    ui/components/<tag>.edn   a composite component, available to every document

  Both are an overlay: the program comes with its documents and views
  (libs/wiki/resources/wiki/ui/, over the framework's own), and a file under ui/ by the
  same name takes the place of one of them.

  Names and tags are plain ([A-Za-z0-9_-]+), so a name from a request can only
  ever address a file in those two directories."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            ;; (the wiki's graph: loaded for the host it gives the framework's)
            [wiki.graph.core]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss]
            [wiki.views :as views]
            [co.fwoar.moldable.builtin :as builtin]
            [co.fwoar.moldable.store :as store]
            [co.fwoar.moldable.ui :as ui]
            ;; the wiki's components, capabilities and commands: loaded for what it registers
            [wiki.ui])
  (:import (java.io File)))

;; ------------------------------------------- the framework's store, by its names
;;
;; The files under ui/ and the drawing of them are the framework's
;; (co.fwoar.moldable.store), told here where this knowledge base keeps them.

(def ^:private shipped
  "The UI documents and views the program comes with ({\"documents\" {name text}
  \"components\" {tag text}}): libs/wiki/resources/wiki/ui/, listed by its manifest."
  (delay
    (let [m    (json/read-str (slurp (io/resource "wiki/ui/manifest.json")))
          read (fn [k sub] (into (sorted-map) (for [n (get m k)
                                                    :let [r (io/resource (str "wiki/ui/" sub n ".edn"))]
                                                    :when r]
                                                [n (slurp r :encoding "UTF-8")])))]
      {"documents" (read "documents" "") "components" (read "components" "components/")})))

(defn- presents
  "A view's [type title], as its text says them, or nil."
  [text]
  (let [d (try (ui/parse text) (catch Exception _ nil))]
    (when (and (map? d) (:presents d)) [(:presents d) (:title d)])))

(defn builtin-documents
  "The documents a knowledge base has without making them: the framework's (browse,
  query, schema, import …) and the wiki's own (the page, the shell, search, review …),
  the wiki's in the place of the framework's of the same name."
  []
  (merge (builtin/documents) (get @shipped "documents")))

(defn builtin-components
  "The views a knowledge base has without making them: the wiki's own, and those of the
  framework's no view of the wiki's stands in for (by name, or by presenting the same
  type under the same title)."
  []
  (let [wiki (get @shipped "components")
        said (set (keep presents (vals wiki)))]
    (merge (into (sorted-map) (for [[n t] (builtin/components)
                                    :when (not (contains? said (presents t)))]
                                [n t]))
           wiki)))

;; Every document and view is the knowledge base's to change: one in ui/ takes the
;; place of the one the program comes with (designed and saved, an edited one is
;; written there), and taking the file away gives the program's back.
(store/configure! {:dir (fn [] (nss/file "ui"))
                   :declare-hint "add it to graph/types.json"
                   :builtin (builtin-documents)
                   :builtin-components (builtin-components)})

(def library store/library)
(def library-sources store/library-sources)
(def names store/names)
(def source store/source)
(def applicable store/applicable)
(def listing store/listing)
(def vocabulary store/vocabulary)
(def print-doc store/print-doc)
(def print-composite store/print-composite)
(def saved-file store/saved-file)
(def save! store/save!)
(def stylesheet store/stylesheet)

(def ^:dynamic *text*
  "What a drawing may read of a page's text: (fn [ref] -> its Markdown, or nil),
  for the components that draw a page (wiki.ui's :page capability). The server
  binds it to the reader's authority; unbound, no text is at hand."
  nil)

(def ^:dynamic *listing*
  "What a drawing may list of a folder: (fn [ref] -> [{:name :dir} ...], or nil),
  for wiki.ui's :listing capability. Bound like *text*."
  nil)

(def ^:dynamic *search*
  "What a drawing may search: (fn [q mode] -> wiki.web/search-view's answer), for
  wiki.ui's :search capability. The server binds it to the reader's authority."
  nil)

(def ^:dynamic *models*
  "The models a drawing may offer: (fn [] -> [[id label role] ...]), for wiki.ui's
  :models capability. The server binds it to its model registry."
  nil)

(def ^:dynamic *opens*
  "What a drawing may offer to open: (fn [address] -> can the reader open what it
  shows?), for the framework's :opens capability (a frame's links between screens).
  The server binds it for a reader who may open less than the whole knowledge base
  (a share link's); unbound, every address is offered."
  nil)

(def ^:dynamic *coverage*
  "What a drawing may be told of what a share link would cover: (fn [ref depth] ->
  wiki.share/preview's answer), for wiki.ui's :coverage capability. The server binds
  it for a request that may share; unbound, nothing is known."
  nil)

(def ^:dynamic *neighbours*
  "The documents most like one, for a drawing: (fn [ref] -> wiki.neighbours/of's
  answer), for wiki.ui's :neighbours capability. The server binds it to the reader's
  authority; unbound, none are shown."
  nil)

(def ^:dynamic *uncovered*
  "The sources no page covers, for a drawing: (fn [] -> wiki.neighbours/uncovered's
  answer), for wiki.ui's :uncovered capability. Bound like *neighbours*."
  nil)

(def ^:dynamic *source-coverage*
  "How the wiki cites its sources, for a drawing: (fn [] -> wiki.source-coverage/said's
  answer), for wiki.ui's :source-coverage capability. The server binds it for a reader
  who may read the whole graph; unbound, the measure is not shown."
  nil)

(def ^:dynamic *collisions*
  "Where the plans that wait meet, for a drawing: (fn [] -> wiki.frame-collisions/said's
  answer), for wiki.ui's :collisions capability. Bound like *source-coverage*."
  nil)

(def ^:dynamic *history*
  "What a drawing may read of the graph's past: (fn [ref-or-reference] ->
  wiki.graph.temporal/history-view), for the framework's :history capability. The server
  binds it to the reader's authority; unbound, no history is shown."
  nil)

(def ^:dynamic *as-of*
  "The graph as it was, for a document drawn as of a moment (:ui/as-of): (fn [moment] ->
  a snapshot), cut down to the reader. The server binds it; unbound, only the present is
  held."
  nil)

(defn parts
  "The moldable UI itself as transaction data, for the graph's pipeline
  (co.fwoar.moldable.meta/transaction): this knowledge base's documents and
  views, the framework's, and every component, command and capability."
  []
  ((requiring-resolve 'co.fwoar.moldable.meta/transaction)
   (fn [ident kind _title]
     [[":node/ref" ident]
      [":entity/type" (str "ui-" kind)]])))

(defmacro ^:private drawing
  "Run `body` with the framework's drawings handed what this request may read:
  its text, listings, search and models, and — over `snapshot`, the graph it was
  given — the schema, to read (wiki.views/schema-view)."
  [snapshot & body]
  `(let [snapshot# ~snapshot]
     (binding [store/*given* {:text *text* :listing *listing* :search *search* :models *models*
                              :coverage *coverage* :opens *opens*
                              :history *history* :as-of *as-of*
                              :neighbours *neighbours* :uncovered *uncovered*
                              :source-coverage *source-coverage* :collisions *collisions*
                              :schema (fn [] (views/schema-view snapshot#))
                              :query-presets views/query-presets}]
       ~@body)))

(defn page         "co.fwoar.moldable.store/page, with what this request may read."         [snapshot & args] (drawing snapshot (apply store/page snapshot args)))
(defn page-records "co.fwoar.moldable.store/page-records, with what this request may read." [snapshot & args] (drawing snapshot (apply store/page-records snapshot args)))
(defn panes        "co.fwoar.moldable.store/panes, with what this request may read."        [snapshot & args] (drawing snapshot (apply store/panes snapshot args)))
(defn view         "co.fwoar.moldable.store/view, with what this request may read."         [snapshot & args] (drawing snapshot (apply store/view snapshot args)))
(defn accept  "co.fwoar.moldable.store/accept, with what this request may read." [snapshot & args] (drawing snapshot (apply store/accept snapshot args)))
(defn accept-panes "co.fwoar.moldable.store/accept-panes, with what this request may read." [snapshot & args] (drawing snapshot (apply store/accept-panes snapshot args)))
(defn editor  "co.fwoar.moldable.store/editor, with what this request may read." [snapshot & args] (drawing snapshot (apply store/editor snapshot args)))
(defn editor-panes "co.fwoar.moldable.store/editor-panes, with what this request may read." [snapshot & args] (drawing snapshot (apply store/editor-panes snapshot args)))
(def arg-specs "co.fwoar.moldable.store/arg-specs: a command's signature as a port sends it." store/arg-specs)
(defn draft   "co.fwoar.moldable.store/draft, with what this request may read."  [snapshot & args] (drawing snapshot (apply store/draft snapshot args)))

(defn list-dir
  "A directory under raw/ or sources/ -> {\"path\" \"entries\" [{\"name\" \"dir\"}]}:
  subdirectories first, then files, dotfiles hidden; refuses a path that escapes
  the base."
  [base rel]
  (let [base-dir (.getCanonicalFile (nss/file base))
        target   (.getCanonicalFile (if (= rel "") base-dir (java.io.File. base-dir (str rel))))]
    (cond
      (not (or (= target base-dir)
               (str/starts-with? (.getPath target) (str (.getPath base-dir) File/separator))))
      (throw (ex-info (str "path escapes " base "/") {}))
      (not (.isDirectory target))
      (throw (ex-info (str base "/" rel " is not a directory") {}))
      :else
      {"path" rel
       "entries" (->> (.listFiles target)
                      (remove #(str/starts-with? (.getName ^File %) "."))
                      (map (fn [^File f] {"name" (.getName f) "dir" (.isDirectory f)}))
                      (sort-by (fn [en] [(not (get en "dir")) (str/lower-case (get en "name"))]))
                      vec)})))

(defn folder-listing
  "A folder's entries by its ref (source:<path> or raw:<path>, the path empty for
  the root) -> [{:name :dir} ...], or nil when it is not a folder there is."
  [ref]
  (when-let [[_ ns path] (re-matches #"(source|raw):(.*)" (str ref))]
    (try
      (mapv (fn [e] {:name (get e "name") :dir (get e "dir")})
            (get (list-dir (if (= "raw" ns) "raw" "sources") (str/replace path #"^/+|/+$" "")) "entries"))
      (catch Exception _ nil))))

(defn file-text
  "A Markdown document's text by its ref, or nil: anything a ref may designate
  (wiki.namespaces/readable-file), with no further check — for the operator's
  own command line; the server lays a reader's authority over it."
  [ref]
  (let [[ns rest] (nss/split-ref (str ref))]
    (if (:federated ns)
      ;; a federated page, if it is cached (nothing is fetched here: the server fetches the one a request asks for by its address, wiki.server/pull-through!): what the
      ;; cache holds of it — its title, address, revision, when fetched — and its wikitext,
      ;; as JSON
      (when-let [rel (nss/rel-path ns rest)]
        (let [f    (nss/file rel)
              side (nss/file (str (subs rel 0 (- (count rel) (count (:suffix ns)))) ".json"))]
          (when (.isFile f)
            (json/write-str (assoc (if (.isFile side)
                                     (json/read-str (slurp side :encoding "UTF-8"))
                                     {"slug" rest "title" (str/replace rest "_" " ")})
                                   "wikitext" (slurp f :encoding "UTF-8"))))))
      (when-let [f (nss/readable-file ref)]
        ;; Markdown, or text a page view shows preformatted (a source's .txt, a raw note)
        (when (and (.isFile f) (re-find #"(?i)\.(md|txt|org|csv|tsv|json|edn|yaml|yml|tex)$" (.getName f)))
          (slurp f :encoding "UTF-8"))))))

(def attributes store/attributes)
(def ^{:doc "What an address is for, by the frame's route table (co.fwoar.moldable.store/route)."} route store/route)

(def look store/look)

(defn prompt
  "co.fwoar.moldable.store/prompt, with what this request may read and the wiki's
  engine (wiki.ui-prompt/propose: its prompts, its account of the graph, the
  model from models.json)."
  [snapshot source opts grant]
  (drawing snapshot (store/prompt snapshot source opts grant (requiring-resolve 'wiki.ui-prompt/propose))))

(def cli-spec
  "Structured CLI specification for `wiki ui`."
  {:doc "moldable UIs (ui/*.edn): list them, draw one as HTML, check them, list the components"
   :usage "[NAME [--state JSON] [--panes] | NAME --prompt TEXT [--model ID] [--write]] | --check | --vocabulary"
   :positionals [{:name "NAME" :doc "UI document name"}]
   :options [{:long "--state" :arg "JSON" :doc "initial state JSON map"}
             {:long "--panes" :doc "emit native pane tree JSON instead of HTML"}
             {:long "--prompt" :arg "TEXT" :doc "ask designer model for edits"}
             {:long "--model" :arg "ID" :doc "designer model id"}
             {:long "--write" :doc "save proposed changes to ui/"}
             {:long "--check" :doc "validate every UI document and composite component (a warning — a table with :views and no :sort — is listed and does not fail it)"}
             {:long "--vocabulary" :doc "print component vocabulary as JSON"}]})

(defn run
  "The ui command — see `cli-spec`. -> exit code."
  [args]
  (cli/handle!
   "ui" cli-spec args
   (fn [{:keys [pos opts]}]
     (binding [*text* file-text *listing* folder-listing ; the operator's own command line reads any page
               ;; …and searches the whole knowledge base (resolved when asked: the search loads the indexes)
               *search* (fn [q mode]
                          ((requiring-resolve 'wiki.web/search-view) q
                           {:mode mode :snapshot ((requiring-resolve 'wiki.web/load-snapshot))}))
               ;; …and is told what is like what, from the vectors committed (no model is asked)
               *neighbours* (fn [ref]
                              ((requiring-resolve 'wiki.neighbours/of) ref
                               {:db (:db ((requiring-resolve 'wiki.web/load-snapshot)))}))
               *uncovered* (fn []
                             ((requiring-resolve 'wiki.neighbours/uncovered)
                              {:db (:db ((requiring-resolve 'wiki.web/load-snapshot)))}))
               ;; …and what is worked out of the files: how the sources are cited, where plans meet
               *source-coverage* (fn []
                                   ((requiring-resolve 'wiki.source-coverage/said)
                                    (:db ((requiring-resolve 'wiki.web/load-snapshot))) {}))
               *collisions* (fn []
                              ((requiring-resolve 'wiki.frame-collisions/said)
                               (:db ((requiring-resolve 'wiki.web/load-snapshot)))))]
       (let [snapshot (delay ((requiring-resolve 'wiki.web/load-snapshot)))
             name     (first pos)]
         (cond
           (opts "--vocabulary")
           (do (println (json/write-str (vocabulary) :key-fn #(subs (str %) 1) :value-fn (fn [_ v] (if (keyword? v) (subs (str v) 1) v))))
               0)

           (opts "--check")
           (let [{:keys [components]} (library)
                 all   (drawing @snapshot (doall (store/check @snapshot)))
                 ;; a warning stops nothing: it is said, and counted apart
                 found (remove :warning all)
                 warns (filter :warning all)]
             (doseq [{:keys [file path message warning]} all]
               (println (str file ": " (str/join " " (map pr-str path)) " — " (when warning "warning: ") message)))
             (println (str (count (names)) " UI document(s), " (count components) " composite component(s), "
                           (count found) " problem(s)"
                           (when (seq warns) (str ", " (count warns) " warning(s)"))))
             (if (seq found) 1 0))

           ;; NAME --prompt TEXT: a model's proposal, printed (and with --write, saved)
           (and name (opts "--prompt"))
           (let [text (or (source name) (throw (ex-info (str "no UI named " name) {:wiki/error true})))
                 out  (prompt @snapshot text {:request (opts "--prompt") :model (opts "--model") :state {}} nil)]
             (binding [*out* *err*]
               (doseq [q (get out "looked")] (println "looked:" q))
               (doseq [c (get out "commands")] (println (json/write-str c)))
               (when-let [e (get out "error")] (println "could not be applied:" e) (println (get out "reply")))
               (println (str (count (get out "commands")) " command(s), " (count (get out "problems")) " problem(s)")))
             (println (get out "source"))
             (when (and (opts "--write") (not (get out "error")))
               (save! name (get out "source"))
               (binding [*out* *err*] (println (str "wrote ui/" name ".edn"))))
             (if (get out "error") 1 0))

           name
           (if-let [out ((if (opts "--panes") panes page)
                         @snapshot name (some-> (opts "--state") json/read-str) nil)]
             (do (println (if (opts "--panes") (json/write-str out) (get out "html"))) 0)
             (throw (ex-info (str "no UI named " name " (ui/" name ".edn)") {:wiki/error true})))

           :else
           (do (doseq [{:strs [name title]} (listing)] (println (str name "\t" title)))
               0)))))))
