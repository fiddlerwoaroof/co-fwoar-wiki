(ns wiki.ui
  "What the wiki adds to the moldable UI framework (co.fwoar.moldable.ui): the
  capabilities a component here may need (a page read and drawn, a piece of
  Markdown, what the graph says of a page, a folder's listing, a search, the
  models), its own commands and effects, and the components that draw a wiki —
  a page's Markdown, its notes, backlinks and place in the graph, sources,
  search results, Ask, and the frame's own parts.

  Loading this namespace registers them; a document is read, checked and drawn
  by the framework. Portable, as the framework is."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.ui :as m :refer [attr-json behaviour-mark command-attr esc live-name register! rows-of value-mark value? view-props]]
            [co.fwoar.markdown :as engine]
            [co.fwoar.moldable.graph :as g]
            [co.fwoar.moldable.markdown-data :as markdown-data]
            [co.fwoar.moldable.markdown-presentations :as markdown-presentations]
            [co.fwoar.moldable.views :as mv]
            [co.fwoar.moldable.db :as d]
            [co.fwoar.moldable.files]
            [co.fwoar.moldable.layout]
            [co.fwoar.moldable.progress]
            [co.fwoar.moldable.platform :as platform]
            [wiki.coverage :as coverage]
            [wiki.frame-rules :as frame-rules]
            [wiki.journal-months :as journal-months]
            [wiki.markdown.wiki :as markdown]
            [wiki.standoff :as standoff]
            [wiki.task-run-ui]
            [wiki.value-ui]
            [wiki.views :as views]
            [wiki.wikitext :as wikitext]))

;; ------------------------------------------------- the wiki's commands and effects

(def ^:private list-open
  "When a command on a shared list applies: while it is open."
  {:enabled-by "The list is closed: its links open nothing, and nothing more is done to it."
   :query (quote [:find ?l . :in $ ?l :where [?l :shared-list/status "open"]]) :inputs [[:arg :list]]})

(def ^:private list-to-send
  "When a shared list is brought in step: while it is open, or its closing waits to be sent."
  {:enabled-by "The list is closed, there as here: there is nothing to bring in step."
   :query (quote [:find ?l . :in $ ?l :where (or [?l :shared-list/status "open"] [?l :shared-list/unsent true])]) :inputs [[:arg :list]]})

(def ^:private link-given
  "When a command on a link to a shared list applies: to one given out, not this wiki's own."
  {:enabled-by "This wiki's own link is never given out, and ends only with the list."
   :query (quote [:find ?k . :in $ ?k :where [?k :shared-link/role _] (not [?k :shared-link/own true])]) :inputs [[:arg :link]]})

(m/extend-table!
 {:effects
  {:show-annotation    {:doc "show a note on its page" :arity 1}
   :search             {:doc "look for what is typed" :arity 1}
   :wiki/explore-query {:doc "open a Datalog query and its input in the graph explorer" :arity 2}
   :ask-with           {:doc "ask a question with a chosen model" :arity 2}
   :search-mode        {:doc "choose how to look" :arity 1}
   :toggle-catalog     {:doc "open or close the catalog" :arity 0}
   :edit-current       {:doc "edit the shown page" :arity 0}
   :refine-current     {:doc "refine the shown page" :arity 0}
   :share-current      {:doc "share the shown page" :arity 0}
   :similar-current    {:doc "show what is like the shown page" :arity 0}
   ;; the month after or before the one a journal's page shows (wiki.journal-months/step)
   :journal-step       {:doc "go to the month after (\"newer\") or before (\"older\") the one shown of a journal" :arity 2}
   :show-similar       {:doc "show the documents most like one" :arity 1}
   :reply              {:doc "record a reply to it as a fact" :arity 2}
   :file-ticket        {:doc "file a ticket: the work asked for, recorded as a fact" :arity 2}
   :start-ticket       {:doc "take a ticket: it is being done, by who is named" :arity 2}
   :finish-ticket      {:doc "close a ticket as done, saying what was done" :arity 2}
   :drop-ticket        {:doc "close a ticket as dropped, saying why" :arity 2}
   :resolve-review     {:doc "mark a review item resolved, saying what was done about it" :arity 2}
   ;; the apply view's (frame-plan, wiki.frame-write): a world's plan checked and
   ;; recorded (or, once applied, its post-apply validators run), applied under the
   ;; capability made of it, and handed to cleanup (POST /api/frame-cleanup: the cleanup
   ;; command's route, registered beside this)
   :frame-check        {:doc "check a world's plan and record it, or, once it is applied, what was applied" :arity 1}
   :frame-apply        {:doc "apply a world's accepted steps under the capability made of them" :arity 1}
   :frame-cleanup      {:doc "clean up after a world was applied, on the server, and say each step" :arity 1}
   ;; a world restarted in place from what its verification found, asking the model
   ;; named (POST /api/frame-retry, wiki.frame-retry; ticket:aa09dd2d)
   :frame-retry        {:doc "restart a world from what its verification found, asking the model named, and verify it again" :arity 2}
   ;; a world or a task run that stopped, taken up where it stopped, asking the model named
   ;; (POST /api/frame-resume, wiki.frame-resume; ticket:0c0ebf86)
   :frame-resume       {:doc "resume a stopped world or task run where it stopped, asking the model named, up to the approval of its plan" :arity 2}
   :focus-note         {:doc "bring the note to attention" :arity 1}
   ;; a page's card, and a note's, beside what the pointer rests on (wiki.ui.preview;
   ;; what ui/page.edn's :hover translators run, facts#3dd5fc81)
   :link-card          {:doc "show the page's card beside its link" :arity 1}
   :note-card          {:doc "show the note beside its reference" :arity 1}
   :show-mark          {:doc "show the text it marks" :arity 1}
   :edit-in-place      {:doc "edit the note where it is" :arity 1}
   :leave-in-place     {:doc "leave the note being edited where it is as it was" :arity 1}
   :open-note-panel    {:doc "open the panel a note on what is selected is written in" :arity 1}
   :close-note-panel   {:doc "put the panel a note is written in away" :arity 0}
   :leave-editor       {:doc "leave the page editor without saving" :arity 0}
   :rewrite-note       {:doc "rewrite the note" :arity 2}
   :annotate           {:doc "annotate a passage of a page" :arity 3}
   :highlight          {:doc "highlight a passage of a page" :arity 3}
   :save-page          {:doc "save a page's source" :arity 3}
   :share-page         {:doc "create a share link for a page" :arity 6}
   :share-leave-out    {:doc "leave a page out of the share being made, or put it back" :arity 1}
   ;; the owner's shared lists (POST /api/list, wiki.lists/act!): what is done — create,
   ;; add, remove, link-edit, link-claim, address, unlink, sync, claims, close — the list,
   ;; item or link it is done to, and the values its sheet gave. A link's address comes
   ;; only in the answer, and is shown once and copied, never drawn
   :shared-list        {:doc "do something to a shared list: make it, put a thing on it or take one off, make or end a link, bring it in step, close it" :arity #{2 3 4 5}}
   :upload-files       {:doc "upload chosen files for ingest, and with a model, begin their ingest" :arity 4}
   :trash-and-reload   {:doc "move the note to the trash" :arity 1}
   :facet              {:doc "show only results of this kind" :arity 1}
   :ask-refine         {:doc "hand the answer to another model" :arity 0}
   :ask-file           {:doc "file the answer as a wiki page" :arity 1}
   :refine             {:doc "refine the page with a model" :arity 3}}
  :commands
  {:show-annotation {:unlisted true :doc "Show a note on its page" :args [[:id :any]] :do [[:show-annotation :id]]}
   ;; the sidebar's search: what is typed is looked for; Enter puts it to a model
   :search          {:doc "Look for what is typed" :args [[:text :any]] :do [[:search :text]]}
   ;; a query explored (the graph panel's neighbourhood): its text and the input it
   ;; is run with, in the explorer
   :explore-graph   {:unlisted true :doc "Explore in the graph" :args [[:query :any] [:input :any]]
                     :do [[:wiki/explore-query :query :input]]}
   ;; a question and the model to put it to, both asked in a sheet: the models shown,
   ;; one chosen, before anything is asked (a port has no picker in a top bar)
   ;; (no :sheet: the search box supplies both — what was typed and the model its
   ;; picker shows — and asks at once; run with either lacking, it asks in the sheet)
   ;; (its toolbar group is its own: the browser's frame has the search box for it and
   ;; leaves the group out of its bar — shell.edn's :toolbar :without — a native
   ;; port's toolbar has it)
   :ask             {:doc "Ask the wiki" :args [[:question :any] [:model :any "model"]]
                     :do [[:ask-with :question :model]] :ops ["ask"]
                     :id "wiki.ask" :menu "Go" :toolbar "ask" :label "Ask" :symbol "questionmark.bubble" :keys "cmd+k"}
   :search-mode     {:unlisted true :doc "Choose how to look" :args [[:mode :any]] :do [[:search-mode :mode]]}
   :toggle-catalog  {:doc "Open or close the catalog" :args [] :do [[:toggle-catalog]]}
   ;; the framework's, said again of what they apply to: an object with an address of
   ;; its own (the computed type `addressed`, graph/types.json) — not a frame, its slots
   ;; or its task, which have none. A type, not a :when: a presentation carries its
   ;; types wherever it is drawn (a page, a share), so nothing has to be asked
   :open            {:doc "Open the page" :args [[:object :addressed]] :do [[:navigate :object]]}
   :open-window     {:doc "Open in a new window" :args [[:object :addressed]] :do [[:open-window :object]]
                     :menu "Object" :label "Open in New Window"}
   ;; the framework's change of an object, and its move that asks for a value (what the
   ;; :moves gadget offers), said again with the operation the wiki's keeper asks of the
   ;; token narrowed to the object (`change`): a session that may not change anything is
   ;; offered no change it could not make (co.fwoar.moldable.interact/enabled?)
   :change          (assoc (get-in m/global-table [:commands :change]) :ops ["change"])
   :move            (assoc (get-in m/global-table [:commands :move]) :ops ["change"])
   ;; (what is done with the page the main column shows — the bar's Edit, Share,
   ;; Refine, Annotate, Highlight, the notes, the editor, the link cards — is the
   ;; frame's table :page, in ui/shell.edn, which the main column holds)
   :show-similar    {:unlisted true :doc "Show the pages most like one" :args [[:page :any]] :do [[:show-similar :page]]}
   :reply           {:doc "Reply: what you say is recorded as a fact" :args [[:object :entity] [:text :any]]
                     :do [[:reply :object :text]] :ops ["annotate"]}
   ;; a ticket filed from a page (the tickets board's button): its title and what it
   ;; asks for, asked in a sheet; what is said is recorded as a fact the ticket cites
   :file-ticket     {:doc "File a ticket" :args [[:title :any] [:detail :any]] :sheet true
                     :do [[:file-ticket :title :detail]] :ops ["annotate"]}
   ;; a share link made from a sheet: how it is shown (the page alone as a plain
   ;; document — "page" — or in the viewer, with the pages around it — "viewer"; left
   ;; empty, the server chooses), how many links away it reaches, the pages left out
   ;; of those (a ref a line), until when, a note
   :share-page      {:doc "Share this page"
                     :args [[:page :entity] [:mode :any] [:depth :any] [:without :any] [:expires :any] [:note :any]] :sheet true
                     :do [[:share-page :page :mode :depth :without :expires :note]] :ops ["share"]}
   ;; in that sheet: a page of what the link would cover, left out or put back
   ;; (the :share-coverage component's nodes and rows name it)
   :share-leave-out {:unlisted true :doc "Leave a page out of the share, or put it back" :args [[:page :any]]
                     :do [[:share-leave-out :page]] :ops ["share"]}
   ;; the owner's shared lists (wiki.lists, ui/lists.edn; facts#5ff2da5e): every move of
   ;; `wiki list` on a list, a thing on it or a link to it, for who may make links. A list
   ;; closed is done with: nothing more is done to it. What a sheet asks for is asked by a
   ;; view that accepts the command (components/shared-*-values.edn). A link's address is
   ;; never drawn: made or asked for, it is answered to the command alone, shown once and
   ;; copied; what was claimed is shown only when asked for, and kept nowhere
   :list-add        {:doc "Put something on the list" :args [[:list :shared-list] [:title :any] [:link :any] [:note :any]] :sheet true
                     :do [[:shared-list "add" :list :title :link :note]] :ops ["share"] :when list-open}
   :list-link-edit  {:doc "Make a link to edit the list, for somebody: who has it may change what is on it, and is never told of claims"
                     :args [[:list :shared-list] [:for :any] [:until :any]] :sheet true
                     :do [[:shared-list "link-edit" :list :for :until]] :ops ["share"] :when list-open}
   :list-link-claim {:doc "Make the link to claim what is on the list: one for everybody, since one made for somebody would tell you what they claimed"
                     :args [[:list :shared-list] [:until :any]] :sheet true
                     :do [[:shared-list "link-claim" :list :until]] :ops ["share"] :when list-open}
   :list-sync       {:doc "Bring this copy of the list and the Worker's level, send what waits to be sent, and bring the record home"
                     :args [[:list :shared-list]] :do [[:shared-list "sync" :list]] :ops ["share"] :when list-to-send}
   :list-claims     {:doc "Show what was claimed: the whole record, claims and all, read now and kept nowhere"
                     :args [[:list :shared-list]] :do [[:shared-list "claims" :list]] :ops ["share"] :when list-open
                     :confirm "What was claimed is shown once and kept nowhere. The list may be yours: see what others mean to give you?"}
   :list-close      {:doc "Close the list: end it on the Worker, and every link to it"
                     :args [[:list :shared-list]] :do [[:shared-list "close" :list]] :ops ["share"] :when list-open
                     :confirm "Close this list? Every link to it will open nothing, and it cannot be opened again."}
   :list-remove     {:doc "Take it off the list" :args [[:item :shared-item]] :do [[:shared-list "remove" :item]] :ops ["share"]
                     :confirm "Take this off the list, here and for everybody with a link?"}
   :list-address    {:doc "Copy the link: its address is shown once, and copied, to give to whom it is for"
                     :args [[:link :shared-link]] :do [[:shared-list "address" :link]] :ops ["share"] :when link-given}
   :list-unlink     {:doc "End the link, and every one narrowed from it"
                     :args [[:link :shared-link]] :do [[:shared-list "unlink" :link]] :ops ["share"] :when link-given
                     :confirm "End this link? Whoever has it, or one narrowed from it, can no longer open the list."}
   ;; files a port holds (dropped or chosen there: a value of the kind "files", asked
   ;; for through the view that edits one) uploaded for ingest, under a name and a note
   ;; (the upload box, components/upload.edn, accepts it where it stands)
   :upload-files    {:unlisted true :doc "Upload for ingest: filed in raw/, and with a model chosen, its ingest begun at once (up to the plan's approval)"
                     :args [[:files :any "files"] [:name :any] [:note :any] [:model :any "model"]] :sheet true
                     :do [[:upload-files :files :name :note :model]] :ops ["ingest"]}
   ;; cleanup after a world was applied (wiki.frame-cleanup): the fact, the
   ;; transactions, the index, the log, the embeddings and the commits, on the server,
   ;; each step said when it has ended. It writes the journals and commits: asked first
   :frame-cleanup   {:unlisted true :doc "Clean up after the run: record, commit, index, embed and log what applying it wrote"
                     :args [[:world :frame]] :confirm "Clean up after this world: file its transactions, log it, embed its pages and commit them?"
                     :do [[:frame-cleanup :world]] :ops ["edit"]}
   :facet           {:unlisted true :doc "Show only the results of one kind" :args [[:kind :any]] :do [[:facet :kind]]}
   :ask-refine      {:unlisted true :doc "Refine the answer with another model" :args [] :do [[:ask-refine]] :ops ["ask"]}
   ;; the name is a value: asked for in a sheet (a view :accepts it), a suggestion offered
   ;; always asked in a sheet: the name it arrives with is only proposed
   :ask-file        {:unlisted true :doc "Save to the wiki" :args [[:page :any]] :sheet true :do [[:ask-file :page]] :ops ["file"]}
   ;; its model and note are values: asked for in a sheet (a view :accepts it)
   :refine-page     {:doc "Refine the page" :args [[:page :entity] [:model :any] [:note :any]]
                     :do [[:refine :page :model :note]] :ops ["ask"]}}})

;; ------------------------------------------------------- a page, read and drawn

(defn- source-ref? [ref] (str/starts-with? (str ref) "source:"))

(defn- file-ref? "A source or a raw file: shown as it stands." [ref]
  (or (source-ref? ref) (str/starts-with? (str ref) "raw:")))

(def ^:private edge-space
  "Whitespace at a text's ends, as JavaScript's trim() takes it off."
  "[ \\t\\n\\r\\f\\u000b\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+")

(defn- edge-trim
  "A text with the whitespace at its ends off, as JavaScript's trim() does it."
  [s]
  (-> (str s)
      (str/replace (re-pattern (str "^" edge-space)) "")
      (str/replace (re-pattern (str edge-space "$")) "")))

(defn- plain-split
  "A plain-text extraction's pages, split at its `--- page N ---` markers: [[N text]
  ...], each page's text starting on the line under its marker (what is before the
  first marker is not shown) -> nil where it has no markers."
  [text]
  (let [lines  (str/split (str text) #"\n" -1)
        marker (fn [line] (second (re-matches #"--- page ([0-9]+) ---" line)))]
    (when (some marker lines)
      (for [[n body] (reduce (fn [pages line]
                               (if-let [n (marker line)]
                                 (conj pages [n []])
                                 (if (empty? pages)
                                   pages
                                   (update-in pages [(dec (count pages)) 1] conj line))))
                             [] lines)]
        [n (edge-trim (str/join "\n" (cons "" body)))]))))

(defn- plain-pages
  "A plain-text extraction drawn: preformatted, split at its `--- page N ---`
  markers into pages under dividers (`plain-split`); without markers, the text as
  it is."
  [text]
  (if-let [pages (plain-split text)]
    (apply str
           (for [[n body] pages]
             (str "<div class=\"source-page mono\">page " n "</div>\n                 "
                  "<pre class=\"source-text\">" (esc body) "</pre>")))
    (str "<pre class=\"source-text\">" (esc text) "</pre>")))

(defn- plain-doc
  "A plain-text file as data for a native port, as `plain-pages` draws it: each page
  under its divider (a source's extraction), else the text whole. Its text is a
  `pre` with \"text\" true — a text kept as it was laid out, not code: a port draws
  it as prose to read and select (and annotate, as the browser's selection is)."
  [text pages?]
  (let [text-block (fn [t] ["pre" {"info" "" "text" true} t])
        pages      (when pages? (plain-split text))]
    (into ["doc" {"finish" [] "languages" []}]
          (if pages
            (mapcat (fn [[n body]] [["html" {} (str "<div class=\"source-page mono\">page " n "</div>")]
                                   (text-block body)])
                    pages)
            [(text-block (str text))]))))

(defn- href-of
  "Where a link to `target` goes, in a drawing over `db`. A fact's is the page of
  the month that holds it — which its timestamp names, and its ref alone does not:
  without the graph the link goes to the facts' newest month."
  ([db target] (href-of db target nil))
  ([db target e]
   ;; (`e`: the entity `target` names, where the caller has it)
   (let [target (str target)]
    (or (when (and db (str/starts-with? target "facts#"))
          (when-let [t (:fact/time (or e (d/entity db [:node/ref target])))]
            (str (views/href (str "facts:" (subs (str t) 0 7))) "#" (subs target 6))))
        (views/href target)))))

(defn- page-presentation
  "What a link to a page presents, in a drawing over `db`: the page itself, as any
  presentation of an entity (its type, its computed types, its id), so what can be
  done with the page — open, inspect, describe — can be done from the link; nil
  where the graph has no such page. What is an object of its own at a place on a
  page (a fact, facts#<id>; an entry of the log) is presented, and not the page."
  [db lattice target]
  (when db
    ;; (the entity read once, for all that is asked of it here)
    (let [whole (d/entity db [:node/ref (str target)])
          base  (if whole (str target) (first (str/split (str target) #"#" 2)))
          e     (or whole (d/entity db [:node/ref base]))]
      (when (and e (:node/exists e))
        (let [type (g/primary-type db e)
              also (g/extra-types db @lattice e type)]
          ;; "href": where the link goes (a section of the page), for a port to follow
          (cond-> {"type" type "object" base "eid" (:db/id e)
                   "title" (views/label target) "href" (href-of db target whole)}
            (seq also) (assoc "also" (vec also))))))))

(defn- ref-presentation
  "What a component's link to `target` presents in a drawing over `db`: when the
  graph knows `target` as a node, its full entity presentation; otherwise a fallback
  entity presentation keyed by `target` and its namespace/special type."
  [db lattice target & [fallback-title]]
  (let [base  (first (str/split (str target) #"#" 2))
        title (or (not-empty fallback-title) (views/label target))]
    (or (when-let [p (page-presentation db lattice target)]
          (if (not-empty fallback-title) (assoc p "title" title) p))
        (when-let [eid (when db (d/entid db [:node/ref base]))]
          (let [type (g/primary-type db eid)
                also (g/extra-types db @lattice eid type)]
            (cond-> {"type" type "object" base "eid" eid
                     "title" title "href" (href-of db target)}
              (seq also) (assoc "also" (vec also)))))
        {"type"   (views/fallback-presentation-type base)
         "object" base
         "title"  title
         "href"   (href-of db target)})))

(defn- default-present
  "Fallback presentation resolver when `:wiki-meta` is omitted (e.g. `draw-component`)."
  [ref & [title]]
  (ref-presentation nil nil ref title))

(defn- pres-attrs-str
  "Render `markdown-presentations/html-attributes` for `p` as HTML attribute pairs."
  [p]
  (apply str (for [[k v] (when p (markdown-presentations/html-attributes p))]
               (str " " k "=\"" (esc v) "\""))))

(defn- markdown-opts
  "How Markdown is drawn in a UI over a graph: a query block as its result (the
  page `ref` its input), a wikilink as the viewer's link, marked missing where
  the graph has no such page; each part of the document a presentation
  (co.fwoar.moldable.markdown-presentations), a wikilink or internal link of the
  page it names."
  [snapshot ref]
  (let [db      (:db snapshot)
        lattice (delay (when db (g/type-lattice db)))
        ;; what a link presents is asked of the graph once for each place it names: a
        ;; long page names the same few pages hundreds of times
        seen    (volatile! {})
        once    (fn [k f] (if-let [[_ v] (find @seen k)] v (let [v (f)] (vswap! seen assoc k v) v)))
        present (fn [_ [tag attrs]]
                  (case tag
                    :wikilink (once [:wikilink (:ref attrs)] #(page-presentation db lattice (:ref attrs)))
                    :a        (once [:a (:href attrs)]
                                    #(when-let [r (views/ref-of-href (:href attrs))]
                                       (ref-presentation db lattice r)))
                    ;; a note's reference: the note, by its id (its card is the
                    ;; page view's :hover, ui/page.edn)
                    :fnref    (when (seq (:id attrs))
                                {"type" "footnote" "object" (:id attrs) "value" true "title" "note"})
                    nil))]
    {:query-block (fn [info query] (views/block snapshot query info ref))
     :present present
     :attributes (markdown-presentations/attributes present)
     :wikilink (fn [target label]
                 (let [base   (first (str/split target #"#" 2))
                       eid    (when db (d/entid db [:node/ref base]))
                       known? (or (#{"index" "log" "facts"} base)
                                  (boolean (and eid (:node/exists (d/entity db eid)))))]
                   (str "<a class=\"wl" (when-not known? " missing") "\" href=\"" (esc (href-of db target)) "\">"
                        (esc (if (seq label) label (views/label target))) "</a>")))}))

(defn- page-doc
  "A page's tree as data for a native port (co.fwoar.moldable.markdown-data), with
  what only the wiki can say resolved as the HTML drawing resolves it: a wikilink
  with its address, its label and whether the graph has the page; a query block as
  its result, drawn (an island in the document); a heading with the id the HTML
  gives it, so the heading index can scroll to it; each part with what it presents,
  as the HTML's are."
  [tree opts]
  (let [{:keys [languages]} (second tree)
        draw-opts (assoc opts :languages (set languages))
        tree      (markdown/with-heading-ids tree)
        present   (markdown-presentations/presentation-of (:present opts))]
    (markdown-data/data
     tree
     {:presentation (fn [node] (present draw-opts node))
      :node (fn [[tag attrs :as node]]
              (case tag
                :wikilink (let [{:keys [ref label]} attrs
                                ;; the page it names, where the graph has it: found once,
                                ;; with the address and the label a link to it has
                                p (present draw-opts node)]
                            ["wikilink" (cond-> {"ref" ref
                                                 "label" (cond (seq label) label
                                                               p (get p "title")
                                                               :else (views/label ref))
                                                 "href" (if p (get p "href") (views/href ref))
                                                 ;; (a page the graph has is not missing)
                                                 "missing" (if p
                                                             false
                                                             (str/includes? ((:wikilink opts) ref label)
                                                                            "class=\"wl missing\""))}
                                          p (assoc "presentation" (into (sorted-map) p)))])
                :pre      (let [html (engine/draw draw-opts node)]
                            (when-not (str/starts-with? html "<pre")
                              ["island" {"html" html}]))
                nil))})))

(def ^:private docs
  "The trees for a native port made lately over the graph last drawn from, [[graph
  tree ref whole? doc] ...], the latest first: a drawing is made again whenever
  anything on the page changes, and a page's tree over the same graph is the
  same value (as its parse is kept, wiki.markdown.wiki/parse). Only one graph's
  are kept, so no graph is held here after another is drawn from."
  (atom []))

(defn- page-doc-of
  "`page-doc`, kept: the same parsed tree (not an equal one: comparing two would
  cost what is saved) over the same graph is made into data once. `ref` is the
  page a query block in it asks about; `opts` are `markdown-opts`' for it."
  [snapshot tree ref opts]
  (let [db     (:db snapshot)
        whole? (contains? opts :query-block)
        same?  (fn [[d t r w]] (and (identical? d db) (identical? t tree) (= r ref) (= w whole?)))]
    (or (some (fn [kept] (when (same? kept) (nth kept 4))) @docs)
        (let [doc (page-doc tree opts)]
          (swap! docs #(into [[db tree ref whole? doc]] (comp (filter (fn [kept] (identical? db (first kept)))) (take 7)) %))
          doc))))

(def ^:private read-trees
  "What is read off the trees parsed lately, [[tree {:headings :marks :mark-texts
  :text}] ...], the latest first: a page's tree is the same value from one drawing
  to the next (its parse is kept), and walking it four times over for these is most
  of what drawing a long page again would cost."
  (atom []))

(defn- read-tree
  "A tree's headings, marks, the texts its marks cover and its own text — read once
  for the same tree (not an equal one: comparing two would cost what is saved)."
  [tree]
  (or (some (fn [kept] (when (identical? tree (first kept)) (second kept))) @read-trees)
      (let [read {:headings   (markdown/headings tree)
                  :marks      (markdown/marks tree)
                  :mark-texts (markdown/mark-texts tree)
                  :text       (markdown/text-of tree)}]
        (swap! read-trees #(into [[tree read]] (take 63) %))
        read)))

(defn- grant-page
  "A Markdown document, read and drawn for the :page capability, or nil. (A
  source that is plain text is drawn too, preformatted.)"
  [{:keys [snapshot] :as env} ref]
  (when-let [text (when-let [text-of (:text (:given env))] (text-of ref))]
    (cond
      ;; a federated page: parsed and drawn on the server via wiki.wikitext
      (views/federated ref)
      (let [held      (platform/read-json text)
            [ns slug] (views/federated ref)
            wikitext  (str (get held "wikitext"))
            tree      (markdown/parse (wikitext/markdown wikitext (str ns) (str slug)))
            opts      (dissoc (markdown-opts snapshot ref) :query-block)
            read      (read-tree tree)]
        {:headings   (:headings read)
         :marks      []
         :mark-texts []
         :kind       nil
         :text       (:text read)
         :source     wikitext
         :html       (delay (markdown/html tree opts))
         :doc        (delay (page-doc-of snapshot tree ref opts))
         :federated  {:ns ns :slug slug :title (get held "title") :url (get held "url")
                      :revision (get held "revision") :fetched (get held "fetched")}})

      (and (file-ref? ref) (not (re-find #"\.[mM][dD]$" ref)))
      ;; plain text: preformatted — an extraction a page at a time, a raw file whole
      {:headings [] :marks [] :mark-texts [] :kind nil :text text :source text
       :html (delay (if (source-ref? ref)
                      (plain-pages text)
                      (str "<pre class=\"source-text\">" (esc text) "</pre>")))
       :doc  (delay (plain-doc text (source-ref? ref)))}

      :else
    (let [;; a source is drawn as it stands, its page markers as dividers (one parse of
          ;; the whole, so a footnote resolves across a page break)
          tree (markdown/parse-of
                ref (cond
                      (source-ref? ref)
                      (str/replace text #"(?m)^--- page (\d+) ---$"
                                   "\n\n<div class=\"source-page mono\">page $1</div>\n\n")
                      ;; a raw file is drawn as it stands
                      (file-ref? ref) text
                      :else (markdown/strip-frontmatter text)))
          opts (markdown-opts snapshot ref)
          read (read-tree tree)]
      {:headings (:headings read)
       :marks    (:marks read)
       ;; each mark with what its note is: a highlight where the note's own
       ;; frontmatter says so (the note is a page too, read as this one is)
       :mark-texts (mapv (fn [{:keys [id] :as mark}]
                           (assoc mark :kind (if (= "highlight"
                                                    (:kind (m/page-of env :page (str "ann:" id) #(grant-page env %))))
                                               "highlight"
                                               "annotation")))
                         (:mark-texts read))
       ;; what its frontmatter says it is (a highlight), for a note
       :kind     (markdown/frontmatter-value text "kind")
       :text     (:text read)
       ;; as written, for a gadget that edits it (a note's text)
       :source   (markdown/strip-frontmatter text)
       :html (delay (markdown/html tree opts))
       :doc  (delay (page-doc-of snapshot tree ref opts))}))))

;; --------------------------------------------- the capabilities the wiki grants

;; The frame rules, as the rule set a view asks for with [:rules :frame] (the frame
;; harness's inheritance, wiki.frame-rules): the same rules on every side that draws.
(g/rules! :frame frame-rules/rules)
;; the journals' months, as their commands ask with [:rules :journal] (wiki.journal-months)
(g/rules! :journal journal-months/rules)

(defn available-models
  "The model registry as the server says it (GET /api/models: {\"default\" id
  \"models\" [{\"id\" \"label\" \"role\" \"available\"} ...]}) -> the models that can
  be asked, in its order, as the :models capability gives them: [[id label role
  default?] ...] — default? for the one it names. What every side that draws makes
  of the registry: the server of its own, the browser and the native core of the
  answer they were sent."
  [{:strs [models default]}]
  (vec (for [m models :when (get m "available")]
         [(get m "id") (get m "label") (get m "role") (= default (get m "id"))])))

(m/capability! :models
  "(fn []) -> the models that can be asked, each [id label role], or nil where that is not known (the server knows; a UI drawn in the browser does not)."
  (fn [env] (fn [] (when-let [models (:models (:given env))] (models)))))

(m/capability! :search
  "(fn [q mode]) -> a search of the whole knowledge base — \"hybrid\", \"semantic\" or \"lexical\" — with what a result card shows of each hit (wiki.web/search-view), or nil where there is no search to ask."
  (fn [env] (fn [q mode] (when-let [search (:search (:given env))] (search q mode)))))

(m/capability! :listing
  "(fn [ref]) -> what a folder of sources or raw files holds: [{:name :dir} ...], its folders first, or nil when it is not at hand. It comes from whoever is drawing (`render`'s :listing), under the reader's authority."
  (fn [env] (fn [ref] (when-let [listing (:listing (:given env))] (listing ref)))))

(m/capability! :markdown
  "(fn [text]) -> a piece of Markdown drawn, as a page's is (its wikilinks the viewer's links, marked missing where the graph has no such page): for a component that holds text and not a page — a fact's line of facts.md, a ticket's detail. An object named by its bare ref (ticket:<id>) is a link to it, and a tag is drawn as written (wiki.markdown.wiki/text-dialect). (fn [text ref]): a piece of the page `ref`, read as that page is."
  ;; a piece of text is not a page: a query written in it stays the code it is
  (fn [{:keys [snapshot]}]
    (let [draw (fn [tree] (markdown/html tree (dissoc (markdown-opts snapshot nil) :query-block)))]
      (fn
        ([text] (draw (markdown/parse-text (str text))))
        ([text ref] (draw (markdown/parse-of ref (str text))))))))

(m/capability! :markdown-doc
  "(fn [text]) or (fn [text ref]) -> a piece of Markdown as the tree a native port draws, read as :markdown reads it (its wikilinks the pages they name): for a component that holds text and not a page — an answer."
  (fn [{:keys [snapshot]}]
    (let [doc (fn [tree] (page-doc-of snapshot tree nil (dissoc (markdown-opts snapshot nil) :query-block)))]
      (fn
        ([text] (doc (markdown/parse-text (str text))))
        ([text ref] (doc (markdown/parse-of ref (str text))))))))

(m/capability! :describe
  "(fn [ref]) -> what the graph says of a page, as data and drawn presentations (wiki.views/page-panel): its facts, its typed relations by label, its statistics, its history, its neighbourhood drawn — or nil where the graph has no such node."
  (fn [{:keys [snapshot]}] (fn [ref] (views/page-panel snapshot ref))))

(m/capability! :describe-data
  "(fn [ref]) -> what the graph says of a page as data for a port (wiki.views/page-panel-data): its facts, its typed relations as presentations, its statistics, its history, its neighbourhood as nodes and edges for the port to lay out — or nil where the graph has no such node."
  (fn [{:keys [snapshot]}] (fn [ref] (views/page-panel-data snapshot ref))))

(m/capability! :page
  "(fn [ref]) -> the Markdown document a ref names, read and drawn: {:html (its wikilinks as the viewer's links, marked missing where the graph has no such page; its query blocks as their results; its annotation marks with their kind) :headings [{:level :id :text} ...] :marks [annotation id ...] :mark-texts [{:id :text} ...] :kind (a note's) :text (as a reader would read it out) :source (its Markdown, for a gadget that edits it)}, or nil when its text is not at hand. The text comes from whoever is drawing (`render`'s :text): the server reads the file, under the reader's authority; the browser has fetched it."
  ;; read once per drawing, however many components show the page
  (fn [env] (fn [ref] (m/page-of env :page ref #(grant-page env %)))))

(m/capability! :coverage
  "(fn [ref depth]) -> what a share link for a page would cover, following that many links (wiki.share/preview: {\"root\" \"depth\" \"nodes\" [{\"ref\" \"title\" \"depth\"} ...] \"edges\" [[from to] ...]}), or nil where that is not known: the server works it out for a session that may share, a UI drawn in the browser asks it (POST /api/share-preview)."
  (fn [env] (fn [ref depth] (when-let [cover (:coverage (:given env))] (cover ref depth)))))

(m/capability! :wiki-meta
  "Graph-derived metadata and entity presentation resolver for wiki components: {:categories [...] :present (fn [ref & [title]]) :title (fn [ref]) -> what the graph calls it, or nil}."
  (fn [{:keys [snapshot]}]
    (let [db      (:db snapshot)
          lattice (delay (when db (g/type-lattice db)))
          cats    (or (not-empty (get-in (:schema snapshot) [":node/category" ":graph/values"]))
                      ["Concepts" "Entities" "Recipes" "Sources" "Meta"])]
      {:categories cats
       :present    (fn [ref & [title]]
                     (ref-presentation db lattice ref title))
       :title      (fn [ref]
                     (when-let [eid (when db (d/entid db [:node/ref (str ref)]))]
                       (not-empty (:node/title (d/entity db eid)))))})))

;; What is like what. The vectors are the server's to read (wiki.neighbours, from
;; embeddings/ as committed: nothing is embedded for a drawing and no model is
;; asked), so both are given by whoever draws, under the reader's authority; a
;; browser asks an address for them (GET /api/neighbours; in a share its own
;; neighbours.json) and draws again when they arrive.

(m/capability! :neighbours
  "(fn [ref]) -> the documents most like one, by their embeddings as committed — the measure of `wiki connections` — [{\"ref\" \"title\" \"similarity\" (text, three decimals) \"linked\" (whether the graph joins the two already)} ...], the most like first; [] where none is like enough; nil where that is not at hand (no vectors for it, or none here). It comes from whoever is drawing (`render`'s :neighbours), under the reader's authority: a document the reader may not read is never named."
  (fn [env] (fn [ref] (when-let [neighbours (:neighbours (:given env))] (neighbours ref))))
  {:arrives? true})

(m/capability! :uncovered
  "(fn []) -> the extracted and raw documents least like any wiki page — material no page yet covers (`wiki connections --discover`) — [{\"ref\" \"title\" \"similarity\" (to its closest page; text) \"closest\" {\"ref\" \"title\"} \"linked\" (whether the graph joins the two already)} ...], the least covered first; nil where that is not at hand. It comes from whoever is drawing (`render`'s :uncovered), under the reader's authority."
  (fn [env] (fn [] (when-let [uncovered (:uncovered (:given env))] (uncovered))))
  {:arrives? true})

(defn- like-link
  "A document named in a list of what is like what, as data: where it is, what it
  is called, and what it presents."
  [present ref title]
  {"ref" ref "href" (views/href ref) "title" (str title) "presentation" (present ref (str title))})

(defn- like-link-html [{:strs [href title presentation]}]
  (str "<a class=\"wl\" href=\"" (esc href) "\"" (pres-attrs-str presentation) ">" (esc title) "</a>"))

;; ------------------------------------------------------------ the components

(register! :neighbours-of
  {:kind :control
   :doc "the documents most like one, by their embeddings (what `wiki connections` reports of a page): each a link, with how like it is and whether the two are linked yet — one not yet linked is a link that may be worth adding. Nothing is embedded to draw it: the vectors are the ones committed"
   :props {:object {:type :object :doc "the document (in a view of an object): a ref, or [:state slot]"}
           :slot   {:type :slot :doc "the slot that holds the document, in place of :object"}
           :title  {:type :string :doc "a heading: with one it is a panel like a view, and lines up with the views beside it; the document is named after it, a link"}}
   :needs #{:neighbours :wiki-meta}
   :prepare (fn [{:keys [neighbours wiki-meta]} {:keys [slot object title]} _]
              (let [held    (or (when (string? object) object)
                                (let [v (:value slot)] (when (and (string? v) (not (value? v))) v)))
                    present (or (:present wiki-meta) default-present)
                    found   (when (seq held) (neighbours held))]
                (cond-> (cond
                          (not (seq held)) {}
                          (nil? found)     {"of" held "empty" "nothing is known to be like it here: it has no embedding, or none is at hand"}
                          ;; (known, and none: it says so with no items, where one not known has no "items")
                          (empty? found)   {"of" held "empty" "nothing is like enough" "items" []}
                          :else {"of" held
                                 "items" (vec (for [{:strs [ref similarity linked] t "title"} found]
                                                (assoc (like-link present ref t)
                                                       "similarity" (str similarity)
                                                       "linked" (boolean linked))))})
                  title (assoc "title" title)
                  ;; what the list is of, said in its heading
                  (and title (seq held))
                  (assoc "subject" (like-link present held
                                              (or (when-let [named (:title wiki-meta)] (named held))
                                                  (get (present held) "title")))))))
   :html (fn [{:strs [empty items title subject]} _ _ _]
           (let [body (str "<div class=\"ui-neighbours ui-part\">"
                           (cond
                             empty (str "<p class=\"g-empty\">" (esc empty) "</p>")
                             (seq items)
                             (str "<ul class=\"ui-list\">"
                                  (apply str (for [{:strs [similarity linked] :as item} items]
                                               (str "<li>" (like-link-html item)
                                                    " <span class=\"ui-note\">" (esc similarity)
                                                    (when-not linked " · not linked") "</span></li>")))
                                  "</ul>")
                             :else "")
                           "</div>")]
             (if title
               (str "<section class=\"ui-panel\"><header class=\"ui-view-head\"><h3 class=\"ui-title\">" (esc title)
                    (when subject (str " " (like-link-html subject)))
                    "</h3></header>"
                    "<div class=\"ui-panel-body\">" body "</div></section>")
               body)))})

(register! :uncovered-sources
  {:kind :control
   :doc "the extracted and raw documents least like any wiki page — ingested material no page yet covers (`wiki connections --discover`) — the least covered first: each a link, with the page closest to it, how like the two are, and whether the graph joins them yet"
   :props {:title {:type :string :doc "a heading: with one it is a panel like a view"}}
   :needs #{:uncovered :wiki-meta}
   :prepare (fn [{:keys [uncovered wiki-meta]} {:keys [title]} _]
              (let [present (or (:present wiki-meta) default-present)
                    found   (uncovered)]
                (cond-> (cond
                          (nil? found)   {"empty" "not shown here: there are no embeddings at hand"}
                          (empty? found) {"empty" "no sources" "items" []}
                          :else {"items" (vec (for [{:strs [ref similarity closest linked] t "title"} found]
                                                (assoc (like-link present ref t)
                                                       "similarity" (str similarity)
                                                       "linked" (boolean linked)
                                                       "closest" (like-link present (get closest "ref") (get closest "title")))))})
                  title (assoc "title" title))))
   :html (fn [{:strs [empty items title]} _ _ _]
           (let [body (str "<div class=\"ui-uncovered ui-part\">"
                           (if empty
                             (str "<p class=\"g-empty\">" (esc empty) "</p>")
                             (str "<ul class=\"ui-list\">"
                                  (apply str (for [{:strs [similarity closest linked] :as item} items]
                                               (str "<li>" (like-link-html item)
                                                    " <span class=\"ui-note\">" (esc similarity) " · closest: "
                                                    (like-link-html closest) (when-not linked " · not linked") "</span></li>")))
                                  "</ul>"))
                           "</div>")]
             (if title
               (str "<section class=\"ui-panel\"><header class=\"ui-view-head\"><h3 class=\"ui-title\">" (esc title) "</h3></header>"
                    "<div class=\"ui-panel-body\">" body "</div></section>")
               body)))})

(defn like-said
  "What a pane tree's panes say is like what, as the drawing was given it: the
  answers of the :neighbours and :uncovered capabilities read back out of every
  :neighbours-of and :uncovered-sources pane in `tree` -> {\"neighbours\" {ref
  [{\"ref\" \"title\" \"similarity\" \"linked\"} ...]} \"uncovered\" [{\"ref\"
  \"title\" \"similarity\" \"closest\" {\"ref\" \"title\"} \"linked\"} ...]}, each key only
  where a pane says it (one that was given nothing says nothing); nil where none
  does. Given back as those capabilities' answers, the same panes are drawn: it
  is what a port keeps to draw them where the vectors are not (wiki.native)."
  [tree]
  (let [named (fn [item] (select-keys item ["ref" "title"]))
        panes (filter #(and (map? %) (#{"neighbours-of" "uncovered-sources"} (get % "tag")) (vector? (get % "items")))
                      (tree-seq coll? #(if (map? %) (vals %) %) (get tree "root")))]
    (not-empty
     (reduce (fn [said {:strs [tag of items]}]
               (if (= tag "neighbours-of")
                 (cond-> said
                   (seq of) (assoc-in ["neighbours" of]
                                      (mapv #(assoc (named %) "similarity" (get % "similarity") "linked" (boolean (get % "linked"))) items)))
                 (assoc said "uncovered"
                        (mapv #(assoc (named %) "similarity" (get % "similarity") "closest" (named (get % "closest"))
                                     "linked" (boolean (get % "linked")))
                              items))))
             {} panes))))

;; ------------------------------------------------- what is worked out, and given

;; How much of the sources the wiki cites (wiki.source-coverage: `wiki coverage`) and
;; where the plans that wait meet (wiki.frame-collisions: `wiki frame collisions`)
;; are in no attribute of the graph: each is a pass over files, made by the server
;; and given by whoever draws, as what is like what is. A browser asks an address
;; for them (GET /api/coverage, /api/collisions) and draws again when they arrive.

(m/capability! :source-coverage
  "(fn []) -> how the wiki cites each of its sources (`wiki coverage`): [{\"ref\" \"title\" (the document's path) \"shelf\" (its folder) \"status\" (unit, place, whole, folder or uncited: the most exact way a page cites it) \"kind\" (what its units are) \"units\" \"cited\" (units cited) \"pages\" (how many wiki pages cite it)} ...], the least cited first; nil where that is not at hand. It comes from whoever is drawing (`render`'s :source-coverage), under the reader's authority."
  (fn [env] (fn [] (when-let [coverage (:source-coverage (:given env))] (coverage))))
  {:arrives? true})

(m/capability! :collisions
  "(fn []) -> where the plans of the worlds that wait to be applied meet (`wiki frame collisions`, of every world chosen or recorded as a part of a work and not applied: wiki.frame-collisions/said): {\"worlds\" \"tasks\" \"pages\" \"stale\" \"planned_twice\" \"additions\" \"works\" \"order\" \"conflicts\" \"reviews_repeated\"}; nil where that is not at hand. It comes from whoever is drawing (`render`'s :collisions), under the reader's authority."
  (fn [env] (fn [] (when-let [collisions (:collisions (:given env))] (collisions))))
  {:arrives? true})

(def coverage-statuses
  "How a document may be cited, the least exact first, with what each is called."
  [["uncited" "never cited"] ["folder" "by a folder only"] ["whole" "whole"]
   ["place" "by a place of its own"] ["unit" "by unit"]])

(defn coverage-shelves
  "The documents of a measure by shelf -> [[shelf documents never-cited by-folder whole
  by-place by-unit units cited] ...], by shelf."
  [documents]
  (vec (for [[shelf ds] (sort-by key (group-by #(get % "shelf") documents))
             :let [n (frequencies (map #(get % "status") ds))]]
         (into [shelf (count ds)]
               (concat (for [[status] coverage-statuses] (n status 0))
                       [(reduce + (map #(get % "units") ds)) (reduce + (map #(get % "cited") ds))])))))

(def coverage-shown "How many documents a list of the measure shows at most." 200)

(defn- plain-slot
  "What a slot holds as the plain value it is (a menu's choice), or nil."
  [slot]
  (let [v (:value slot)]
    (when (and (string? v) (seq v))
      (if (value? v) (subs v (count value-mark)) v))))

(register! :coverage-report
  {:kind :behaviour
   :doc "invisible: how the wiki cites its sources (`wiki coverage`), as data for tables, figures and menus — its figures, the documents by folder, and the ways a document may be cited"
   :props {}
   :needs #{:source-coverage}
   :provides
   (let [docs  (fn [{:keys [source-coverage]}] (or (source-coverage) []))
         count-of (fn [status] (fn [ctx _ _] [[(count (filter #(= status (get % "status")) (docs ctx)))]]))]
     {:documents {:doc "how many documents there are" :columns ["documents"]
                  :rows (fn [ctx _ _] [[(count (docs ctx))]])}
      :uncited   {:doc "how many no page cites" :columns ["documents"] :rows (count-of "uncited")}
      :folder    {:doc "how many are cited only by a link to their folder" :columns ["documents"] :rows (count-of "folder")}
      :whole     {:doc "how many are cited whole, with no place" :columns ["documents"] :rows (count-of "whole")}
      :place     {:doc "how many are cited by a place of the source's own division" :columns ["documents"] :rows (count-of "place")}
      :unit      {:doc "how many are cited by unit: a page, a section, lines" :columns ["documents"] :rows (count-of "unit")}
      :shelves   {:doc "the documents by folder: how many, and how many cited each way; the units they hold and how many are cited"
                  :columns ["folder" "documents" "never cited" "by folder" "whole" "by place" "by unit" "units" "units cited"]
                  :rows (fn [ctx _ _] (coverage-shelves (docs ctx)))}
      :statuses  {:doc "the ways a document may be cited, the least exact first" :columns ["status"]
                  :rows (fn [_ _ _] (mapv (comp vector first) coverage-statuses))}})
   :render (fn [_ _ _] "")})

(register! :coverage-documents
  {:kind :control
   :doc "the documents of the sources, the least cited first — each a link, with how it is cited, how many of its units are, and by how many pages — of one folder and one way of being cited where the slots hold them (`wiki coverage --list --under --status`)"
   :props {:title  {:type :string :doc "a heading: with one it is a panel like a view"}
           :shelf  {:type :slot :doc "the slot that holds the folder whose documents are listed (none: every folder's)"}
           :status {:type :slot :doc "the slot that holds how the documents listed are cited: uncited, folder, whole, place or unit (none: every way)"}}
   :needs #{:source-coverage :wiki-meta}
   :prepare (fn [{:keys [source-coverage wiki-meta]} {:keys [title shelf status]} _]
              (let [present (or (:present wiki-meta) default-present)
                    found   (source-coverage)
                    shelf   (plain-slot shelf)
                    status  (plain-slot status)
                    called  (into {} coverage-statuses)
                    of      (cond->> found
                              shelf  (filter #(= shelf (get % "shelf")))
                              status (filter #(= status (get % "status"))))]
                (cond-> (cond
                          (nil? found) {"empty" "not shown here: the measure is the server's to make"}
                          (empty? of)  {"empty" "no such documents" "items" []}
                          :else {"items" (vec (for [{:strs [ref kind units cited pages] t "title" s "status"} (take coverage-shown of)]
                                                (assoc (like-link present ref t)
                                                       "status" (called s s)
                                                       "units" (str cited " of " units " " kind (when (not= 1 units) "s"))
                                                       "pages" pages)))
                                 "more" (max 0 (- (count of) coverage-shown))})
                  title  (assoc "title" title)
                  shelf  (assoc "shelf" shelf)
                  status (assoc "status" (called status status)))))
   :html (fn [{:strs [empty items title more shelf status]} _ _ _]
           (let [body (str "<div class=\"ui-coverage ui-part\">"
                           (if empty
                             (str "<p class=\"g-empty\">" (esc empty) "</p>")
                             (str "<ul class=\"ui-list\">"
                                  (apply str (for [{:strs [units pages] s "status" :as item} items]
                                               (str "<li>" (like-link-html item)
                                                    " <span class=\"ui-note\">" (esc s) " · " (esc units) " · "
                                                    pages " page" (when (not= 1 pages) "s") "</span></li>")))
                                  "</ul>"
                                  (when (pos? more) (str "<p class=\"ui-note\">and " more " more: choose a folder or a way of being cited</p>"))))
                           "</div>")]
             (if title
               (str "<section class=\"ui-panel\"><header class=\"ui-view-head\"><h3 class=\"ui-title\">" (esc title)
                    (when shelf (str " · " (esc shelf))) (when status (str " · " (esc status)))
                    "</h3></header>"
                    "<div class=\"ui-panel-body\">" body "</div></section>")
               body)))})

(register! :plan-collisions
  {:kind :control
   :doc "where the plans of the worlds that wait to be applied meet (`wiki frame collisions`): the worlds in an order that applies them all, each a link with what its task asks; each page more than one of them edits, with what each pair comes to — independent, ordered (which first) or a conflict; the edits and additions that do not apply even alone; the new pages two worlds propose; the review items that repeat one another"
   :props {:title {:type :string :doc "a heading: with one it is a panel like a view"}}
   :needs #{:collisions :wiki-meta}
   :prepare (fn [{:keys [collisions wiki-meta]} {:keys [title]} _]
              (let [present (or (:present wiki-meta) default-present)
                    found   (collisions)
                    link    (fn [ref] (like-link present ref (or (when-let [named (:title wiki-meta)] (named ref)) ref)))
                    {:strs [worlds tasks pages stale planned_twice additions order conflicts reviews_repeated]} found]
                (cond-> (cond
                          (nil? found)    {"empty" "not shown here: the plans are the server's to compare"}
                          (empty? worlds) {"empty" "no world waits to be applied" "worlds" []}
                          :else
                          {"worlds"    (vec (for [w (or order worlds)] (assoc (link w) "task" (let [t (str (get tasks w))] (if (> (count t) 160) (str (subs t 0 159) "…") t)))))
                           "ordered"   (some? order)
                           "conflicts" (or conflicts 0)
                           "pages"     (vec (for [{:strs [ref pairs]} pages]
                                              {"page"  (link ref)
                                               "pairs" (vec (for [{:strs [a b overlap verdict first a_then_b b_then_a]} pairs]
                                                              {"a" (link a) "b" (link b) "verdict" verdict
                                                               "first" (when first (link first))
                                                               "refused" (vec (case verdict
                                                                                "ordered"  (if (= first a) b_then_a a_then_b)
                                                                                "conflict" (distinct (concat a_then_b b_then_a))
                                                                                []))
                                                               "overlap" (boolean overlap)}))}))
                           "stale"     (vec (for [{:strs [world step ref occurrences why]} stale]
                                              {"world" (link world) "step" (str step) "page" (link ref)
                                               "why" (cond why (str why)
                                                           (nil? occurrences) "no such page"
                                                           :else (str "its old text occurs " occurrences " times, not once"))}))
                           "waits"     (vec (for [{:strs [world step ref after]} additions :when after]
                                              {"world" (link world) "step" (str step) "page" (link ref) "after" (link after)}))
                           "twice"     (vec (for [{:strs [ref worlds]} planned_twice]
                                              {"page" (link ref) "worlds" (mapv link worlds)}))
                           "reviews"   (vec (for [{:strs [a b about likeness]} reviews_repeated]
                                              {"a" (link (get a "world")) "b" (link (get b "world"))
                                               "question" (str (get a "question")) "likeness" (str likeness)
                                               "about" (mapv str about)}))})
                  title (assoc "title" title))))
   :html (fn [{:strs [empty worlds ordered conflicts pages stale waits twice reviews title]} _ _ _]
           (let [part (fn [heading items draw]
                        (when (seq items)
                          (str "<h4>" (esc heading) "</h4><ul class=\"ui-list\">"
                               (apply str (for [i items] (str "<li>" (draw i) "</li>")))
                               "</ul>")))
                 note (fn [& s] (str " <span class=\"ui-note\">" (esc (apply str s)) "</span>"))
                 body (str "<div class=\"ui-collisions ui-part\">"
                           (if empty
                             (str "<p class=\"g-empty\">" (esc empty) "</p>")
                             (str "<p class=\"ui-note\">" (count worlds) " world" (when (not= 1 (count worlds)) "s") " · "
                                  (count pages) " page" (when (not= 1 (count pages)) "s") " more than one of them edits · "
                                  conflicts " conflict" (when (not= 1 conflicts) "s") "</p>"
                                  (part (if ordered "The worlds, in an order that applies" "The worlds: no order applies every ordered pair")
                                        worlds
                                        (fn [{:strs [task] :as w}] (str (like-link-html w) (when (seq task) (note task)))))
                                  (part "Pages more than one world edits" pages
                                        (fn [{:strs [page pairs]}]
                                          (str (like-link-html page)
                                               "<ul class=\"ui-list\">"
                                               (apply str (for [{:strs [a b verdict first refused overlap]} pairs]
                                                            (str "<li>" (like-link-html a) " and " (like-link-html b)
                                                                 (note verdict
                                                                       (when (seq refused) (str ": refused after the other, " (str/join ", " refused)))
                                                                       (when overlap " · the texts they replace overlap"))
                                                                 (when first (str " first: " (like-link-html first)))
                                                                 "</li>")))
                                               "</ul>")))
                                  (part "Does not apply even alone" stale
                                        (fn [{:strs [world step page why]}]
                                          (str (like-link-html world) (note step) " to " (like-link-html page) (note why))))
                                  (part "Additions that wait for the world that plans their page" waits
                                        (fn [{:strs [world step page after]}]
                                          (str (like-link-html world) (note step) " adds to " (like-link-html page)
                                               ", planned by " (like-link-html after))))
                                  (part "New pages more than one world proposes" twice
                                        (fn [{:strs [page worlds]}]
                                          (str (like-link-html page) ": " (str/join ", " (map like-link-html worlds)))))
                                  (part "Review items that repeat one another" reviews
                                        (fn [{:strs [a b question likeness about]}]
                                          (str (like-link-html a) " and " (like-link-html b)
                                               (note question " (" likeness ")"
                                                     (when (seq about) (str " · about " (str/join ", " about)))))))))
                           "</div>")]
             (if title
               (str "<section class=\"ui-panel\"><header class=\"ui-view-head\"><h3 class=\"ui-title\">" (esc title) "</h3></header>"
                    "<div class=\"ui-panel-body\">" body "</div></section>")
               body)))})

(register! :contents
  {:kind :view
   :doc "a heading index, as the viewer's rail shows it: a row per heading of the source (level, id, text), each a link that scrolls to it, under a label that folds the list away (nothing for fewer than two). Given a live source to follow — the id being read — the script marks that row and keeps it in sight in the index's own scroll (facts#cfa487f0)"
   :props {:source  {:type :source :required true :doc "the headings: level, id, text — a Markdown block's :sections"}
           :follows {:type :source :doc "a live source of the ids to mark as active: a :scroll-observer's :reading"}}
   ;; the headings (none for fewer than two), each with the command a click on it
   ;; issues, and the live source naming the id being read
   :prepare (fn [_ {:keys [source follows]} _]
              (let [headings (rows-of source)]
                (cond-> {"headings" (if (< (count headings) 2)
                                      []
                                      (vec (for [[level id text] headings]
                                             {"level" level "id" (str id) "text" (str text)
                                              "command" ["scroll-to" (str id)]})))}
                  (:live follows) (assoc "follows" (:live follows)))))
   :html (fn [{:strs [headings follows]} _ _ _]
           (if (empty? headings)
             ""
             (str "<div class=\"rail-label\">On this page<button class=\"rail-collapse\" type=\"button\""
                  (command-attr ["fold" "toc"]) ">▾</button></div>"
                  "<div class=\"rail-scroll\"><ul" (when follows (str " data-follows=\"" (esc follows) "\" data-keep-in-view")) ">"
                  (apply str (for [{:strs [level id text command]} headings]
                               (str "<li class=\"toc-l" level "\"><a href=\"#" (esc id) "\" data-key=\"" (esc id) "\""
                                    (command-attr command) ">" (esc text) "</a></li>")))
                  "</ul></div>")))})

(register! :wordmark
  {:kind :control
   :doc "the viewer's wordmark, a link home, over a line saying what this is"
   :props {:sub {:type :string :doc "the line under it (default: a personal memex)"}}
   :prepare (fn [_ {:keys [sub]} _] {"title" "llm·wiki" "href" "/" "sub" (or sub "a personal memex")})
   :html (fn [{:strs [href sub]} _ _ _]
           (str "<header id=\"wordmark\" class=\"wordmark\">"
                "<a href=\"" (esc href) "\"><span class=\"wm-llm\">llm</span><span class=\"wm-dot\">·</span>"
                "<span class=\"wm-wiki\">wiki</span></a>"
                "<div class=\"wm-sub\">" (esc sub) "</div></header>"))})

(register! :search-box
  {:kind :control
   :doc "the viewer's search: a box whose text is looked for as it is typed (the command search) and put to a model on Enter (the command ask), the ways to look — each a button naming search-mode, the one in use marked — and the model to ask with, filled from :models (and recalled via localStorage). It provides, live, the way in use as :mode"
   :props {:models  {:type :source :doc "the models that can be asked: id, label, role (:model-registry's :models)"}
           :initial {:type :source :doc "the model to begin on: id (:model-registry's :default)"}}
   :provides {:mode {:doc "the way of looking in use (made in the browser)" :columns ["mode"] :live true :rows (fn [_ _ _] [])}}
   ;; a port asks the server's search (GET /api/search) itself
   :prepare (fn [_ {:keys [as models initial]} _]
              (let [ms (when models
                         (vec (for [[id label] (rows-of models)]
                                {"id" (str id) "label" (str label)})))
                    default-id (when models
                                 (or (some-> (ffirst (rows-of initial)) str not-empty)
                                     (get (first ms) "id")
                                     ""))]
                (cond-> {"placeholder" "consult the catalog…"}
                  as     (assoc "live" (live-name as :mode))
                  models (assoc "models" ms "default" default-id))))
   :html (fn [{:strs [placeholder live models default]} _ _ _]
           (let [mode (fn [id k label active?]
                        (str "<button id=\"" id "\" data-mode=\"" k "\"" (when active? " class=\"active\"") " role=\"tab\""
                             (when live (str " data-follows=\"" (esc live) "\""))
                             " data-key=\"" k "\"" (command-attr ["search-mode" k]) ">" label "</button>"))]
             (str "<div class=\"searchbox\"><span class=\"search-glyph\" aria-hidden=\"true\">⌕</span>"
                  "<input id=\"search\" type=\"search\" placeholder=\"" (esc placeholder) "\" autocomplete=\"off\""
                  " spellcheck=\"false\" aria-label=\"Search the wiki\""
                  " data-typing-command=\"" (attr-json ["search"]) "\" data-enter-command=\"" (attr-json ["ask"]) "\" data-enter-with=\"ask-model\"></div>"
                  "<div class=\"search-modes\" role=\"tablist\" aria-label=\"Search mode\">"
                  (mode "mode-hybrid" "hybrid" "hybrid" true)
                  (mode "mode-semantic" "semantic" "semantic" false)
                  (mode "mode-lexical" "lexical" "catalog" false)
                  "</div>"
                  "<div class=\"search-hint mono\">type to search<span class=\"ask-only\" hidden data-when-command=\"ask\"> · <kbd>↵</kbd> to ask</span></div>"
                  "<div class=\"ask-model-row ask-only mono\" hidden data-when-command=\"ask\"><label for=\"ask-model\">ask with</label>"
                  "<select id=\"ask-model\" class=\"ask-model\" aria-label=\"Ask model\" data-field=\"ask-model\" data-remember=\"ask-model\">"
                  (apply str (for [{:strs [id label]} models]
                               (str "<option value=\"" (esc id) "\"" (when (= id default) " selected") ">"
                                    (esc label) "</option>")))
                  "</select></div>")))})

(register! :catalog-toggle
  {:kind :control
   :doc "the button that opens and closes the sidebar's catalog where the window is narrow"
   :props {}
   ;; what a narrow window needs in the browser: a port has its own sidebar's toggle
   :prepare (fn [_ _ _] {})
   :html (fn [_ _ _ _]
           (str "<button id=\"catalog-toggle\" class=\"catalog-toggle\" aria-expanded=\"false\" aria-controls=\"catalog\""
                (command-attr ["toggle-catalog"]) ">▸ browse catalog</button>"))})

(def ^:private chips-shown "How many of a relation's entities show before the rest fold away." 10)

(register! :graph-panel
  {:kind :control
   :presents :entity
   :doc "a page's place in the graph, as the viewer shows it under the page: what kind of thing it is, its typed relations by label (a long group folds its rest away), its statistics, its last log entries, and its neighbourhood as a graph with a link to explore it (nothing where the graph has no such node)"
   :props {:object {:type :object :required true :doc "the page: a ref, or [:state slot] for the one a slot holds"}}
   :needs #{:describe :describe-data}
   ;; for a port: the same as data — the relations as presentations (each with its
   ;; translators), the neighbourhood as nodes and edges it lays out, and the command
   ;; that opens it in the explorer
   :pane (fn [{:keys [describe-data]} {:keys [object]} _]
           (if-let [d (when object (describe-data object))]
             (assoc d "explore" ["explore-graph" {"value" (str (get-in d ["ego" "explore" "query"]))} {"value" (str object)}])
             {}))
   :render (fn [{:keys [describe]} {:keys [object]} _]
             (if-let [{:keys [facts groups stats history ego]} (when object (describe object))]
               (str "<div class=\"bl-label\">in the graph</div>"
                    (when (seq facts) (str "<div class=\"gp-facts\">" (str/join " · " facts) "</div>"))
                    (if (seq groups)
                      (str "<dl class=\"gp-rels\">"
                           (apply str
                                  (for [[label links] groups]
                                    (str "<dt>" (esc label) "</dt><dd>"
                                         (if (<= (count links) (+ chips-shown 2))
                                           (apply str links)
                                           (str (apply str (take chips-shown links))
                                                "<details class=\"gp-more\"><summary class=\"mono\">+" (- (count links) chips-shown)
                                                " more</summary>" (apply str (drop chips-shown links)) "</details>"))
                                         "</dd>")))
                           "</dl>")
                      "<p class=\"gp-none\">No typed relations yet — the LLM layer hasn't described this page (<code>graph/llm/</code>).</p>")
                    "<div class=\"gp-stats mono\">" (str/join " · " (map esc stats)) "</div>"
                    (when (seq history)
                      (str "<div class=\"gp-history mono\">"
                           (apply str (for [[date op title] history]
                                        (str "<div><span class=\"gp-date\">" (esc date) "</span> " (esc op) " · " (esc title) "</div>")))
                           "</div>"))
                    ;; the graph comes drawn; the script makes it one that can be dragged
                    "<div class=\"gp-ego\"" (when (:html ego) " data-hydrate=\"graph\"") ">" (:html ego) "</div>"
                    "<a class=\"dl-open mono\" href=\"" (esc (:href ego)) "\">explore neighbourhood →</a>")
               ""))})

(defn- anchored
  "A :standoff's children drawn and its anchors marked in them, once per drawing
  -> wiki.standoff/anchor's answer, with :kinds {id kind}."
  [{:keys [draw once]} {:keys [source]} children]
  (once [:standoff (:name source)]
        (fn []
          (let [rows (for [[ann quote occurrence kind] (rows-of source) :when (map? ann)]
                       {:id (str/replace (str (:ref ann)) #"^ann:" "") :quote (str quote)
                        :occurrence occurrence :kind (str kind)})]
            (assoc (standoff/anchor (apply str (map draw children)) rows)
                   :kinds (into {} (map (juxt :id :kind) rows)))))))

(register! :standoff
  {:kind :container
   :doc "its children, with the notes that are anchored to the page by quotation marked in what they drew: each anchor's quote, found in the text as it reads, wrapped in marks (the page's file is never touched). It provides the notes it marked, and those whose quote is no longer there"
   :props {:source {:type :source :required true
                    :doc "the anchors, one per row: the annotation, the quote, which occurrence of it, the annotation's kind"}}
   :provides
   {:notes {:doc "the notes anchored here: first those whose quote was not found, then the rest in the order of their marks — id, kind, the text marked, and whether it was not found"
            :columns ["id" "kind" "text" "orphan"]
            :rows (fn [ctx props children]
                    (let [{:keys [marks orphans kinds]} (anchored ctx props children)
                          kind (fn [id] (if (= "highlight" (kinds id)) "highlight" "annotation"))]
                      (concat (for [id orphans] [id (kind id) "" true])
                              (for [{:keys [id text]} marks] [id (kind id) text false]))))}}
   ;; for a port: its children's panes, the Markdown document among them with the
   ;; marks put in its tree (read after what is drawn before it, as the drawing is);
   ;; where a child is drawn as HTML instead, the whole is drawn so, marked
   :pane (fn [{:keys [draw pane] :as ctx} {:keys [source] :as props} children]
           (let [panes (mapv pane children)
                 at    (first (keep-indexed (fn [i p] (when (get p "doc") i)) panes))]
             (if (and at (every? #(or (get % "doc") (not (get % "html"))) panes))
               (let [rows (for [[ann quote occurrence] (rows-of source) :when (map? ann)]
                            {:id (str/replace (str (:ref ann)) #"^ann:" "") :quote (str quote) :occurrence occurrence})
                     prefix (standoff/text-of (apply str (map draw (take at children))))
                     {:keys [doc]} (standoff/anchor-doc prefix (get-in panes [at "doc"]) rows)]
                 {"children" (assoc-in panes [at "doc"] doc)})
               {"children" [] "html" (:html (anchored ctx props children))})))
   :render (fn [ctx props children] (:html (anchored ctx props children)))})

(defn- crumbs-data
  "The ancestors of a file or folder, each a link where the reader can open it:
  [{\"ref\" \"href\" \"title\" ...} ...]. `opens` is the :opens capability (nil: all of
  them); one it does not hold (a folder, in a share) is its name alone: {\"title\"}."
  [prefix root segs present opens]
  (let [link (fn [ref href title]
               (if (or (nil? opens) (opens href))
                 {"ref" ref "href" href "title" title "presentation" (present ref title)}
                 {"title" title}))]
    (vec (cons (link prefix (str "/" prefix) root)
               (for [i (range (dec (count segs)))
                     :let [ref (str prefix (str/join "/" (take (inc i) segs)))]]
                 (link ref (views/href ref) (nth segs i)))))))

(defn- crumbs-html
  "The path back through a file's or a folder's folders, drawn from `crumbs-data`
  plus the final segment `leaf` (nil at the namespace root)."
  [crumbs leaf]
  (str "<nav class=\"raw-crumbs mono\">"
       (str/join "<span class=\"sep\">/</span>"
                 (concat (for [{:strs [href title presentation]} crumbs]
                           (if href
                             (str "<a class=\"wl\" href=\"" (esc href) "\"" (pres-attrs-str presentation) ">" (esc title) "</a>")
                             (str "<span>" (esc title) "</span>")))
                         (when (some? leaf)
                           [(str "<span>" (esc leaf) "</span>")])))
       "</nav>"))

(register! :folder
  {:kind :control
   :doc "a folder of sources or of raw files, as the viewer lists it: the path back, its name as the title, and a link to each thing in it, folders first"
   :props {:object {:type :object :required true :doc "the folder: a source: or raw: ref, or [:state slot] for the one a slot holds"}}
   :needs #{:listing :wiki-meta :opens}
   :prepare (fn [{:keys [listing wiki-meta opens]} {:keys [object]} _]
              (let [raw?    (str/starts-with? (str object) "raw:")
                    prefix  (if raw? "raw:" "source:")
                    root    (if raw? "raw" "sources")
                    segs    (vec (remove str/blank? (str/split (subs (str object) (count prefix)) #"/")))
                    held    (when object (listing object))
                    present (or (:present wiki-meta) default-present)
                    link    (fn [ref title]
                              {"ref" ref
                               "href" (views/href ref)
                               "title" title
                               "presentation" (present ref title)})]
                (if (nil? held)
                  {"waiting" ["listing"]}
                  (cond-> {"title"   (str (or (last segs) root) "/")
                           "crumbs"  (crumbs-data prefix root segs present opens)
                           "entries" (vec (for [{:keys [name dir]} held]
                                            (assoc (link (str prefix (str/join "/" (conj segs name))) (str name (when dir "/")))
                                                   "dir" (boolean dir))))}
                    (seq segs) (assoc "leaf" (last segs))))))
   :html (fn [{:strs [waiting title crumbs leaf entries]} _ _ _]
           (if waiting
             "<div class=\"ui-markdown ui-waiting\"></div>"
             (str (crumbs-html crumbs leaf)
                  "<h1>" (esc title) "</h1>\n    <div class=\"raw-listing\">"
                  (if (empty? entries)
                    "<p class=\"no-results\">empty directory</p>"
                    (apply str
                           (for [{:strs [href dir presentation] entry-title "title"} entries]
                             (str "<a class=\"raw-entry" (when dir " dir") "\" href=\"" (esc href) "\""
                                  (pres-attrs-str presentation) ">\n              "
                                  (esc entry-title) "</a>"))))
                  "</div>")))})

(defn- anchored-wikitext
  "A :wikitext page's drawn body with its standoff anchors marked, once per drawing
  -> wiki.standoff/anchor's answer, with :kinds {id kind} and :rows [...], or nil
  when the page is not at hand."
  [{:keys [once page]} {:keys [object anchors]}]
  (when-let [{:keys [html]} (when object (page object))]
    (once [:wikitext (str object)]
          (fn []
            (let [rows (vec (for [[ann quote occurrence kind] (when anchors (rows-of anchors)) :when (map? ann)]
                              {:id (str/replace (str (:ref ann)) #"^ann:" "") :quote (str quote)
                               :occurrence occurrence :kind (str kind)}))
                  body (if (delay? html) @html (str html))]
              (assoc (standoff/anchor body rows)
                     :kinds (into {} (map (juxt :id :kind) rows))
                     :rows  rows))))))

(register! :wikitext
  {:kind :control
   :doc "a federated wiki's page, as the viewer shows it: its title, where it came from and when, and its text drawn from wikitext on the server with standoff notes anchored in it. It provides those notes for the rail and the margin and its headings for the table of contents"
   :props {:object  {:type :object :required true :doc "the page: a wp: (or other federated) ref, or [:state slot] for the one a slot holds"}
           :anchors {:type :source :doc "the anchors on the page, one per row: the annotation, the quote, which occurrence, the annotation's kind"}}
   :needs #{:page}
   :provides
   {:notes    {:doc "the notes anchored to the page, in the order of their marks (those whose quote was not found first)"
               :columns ["id" "kind" "text" "orphan"]
               :rows (fn [ctx {:keys [anchors] :as props} _]
                       (if-let [{:keys [kinds marks orphans]} (anchored-wikitext ctx props)]
                         (let [kind (fn [id] (if (= "highlight" (kinds id)) "highlight" "annotation"))]
                           (concat (for [id orphans] [id (kind id) "" true])
                                   (for [{:keys [id text]} marks] [id (kind id) text false])))
                         (distinct (for [[ann _ _ kind] (when anchors (rows-of anchors)) :when (map? ann)]
                                     [(str/replace (str (:ref ann)) #"^ann:" "")
                                      (if (= "highlight" (str kind)) "highlight" "annotation") "" false]))))}
    :sections {:doc "the headings a table of contents lists: the second and third level"
               :columns ["level" "id" "text"]
               :rows (fn [{:keys [page]} {:keys [object]} _]
                       (for [{:keys [level id text]} (:headings (when object (page object))) :when (#{2 3} level)]
                         [level id text]))}}
   :prepare (fn [{:keys [page] :as ctx} {:keys [object] :as props} _]
              (if-let [{:keys [federated doc]} (when object (page object))]
                (let [{:keys [ns slug title url revision fetched]} federated
                      shown    (fn [x] (if (or (nil? x) (= "" x) (false? x)) "?" (str x)))
                      anchored (anchored-wikitext ctx props)
                      rows     (:rows anchored)]
                  (cond-> {"title"     (str (if (seq title) title slug))
                           "wiki"      (str ns)
                           "url"       (str url)
                           "revision"  (shown revision)
                           "fetched"   (shown fetched)
                           :body-html  (:html anchored)}
                    doc (assoc "doc" (delay (let [d (if (delay? doc) @doc doc)]
                                              (if (seq rows)
                                                (:doc (standoff/anchor-doc "" d rows))
                                                d))))))
                {"waiting" ["page"]}))
   :html (fn [{:strs [waiting title url revision fetched] :keys [body-html]} _ _ _]
           (if waiting
             "<div class=\"ui-markdown ui-waiting\"></div>"
             (str "<h1>" (esc title) "</h1>\n     <div class=\"meta-card\">\n"
                  "       <div><span class=\"k\">source</span><a class=\"ext\" href=\"" (esc (if (seq url) url "#"))
                  "\" target=\"_blank\" rel=\"noopener\">" (esc url) "</a></div>\n"
                  "       <div><span class=\"k\">revision</span>" (esc revision) "\n"
                  "            <span class=\"k\" style=\"margin-left:1.2rem\">fetched</span>" (esc fetched) "</div>\n"
                  "     </div>\n"
                  body-html)))})

(def ^:private search-heads
  "A search's words, by mode: what leads the results, and what is said of none."
  {"hybrid"   ["fused findings for" "Nothing surfaced, lexical or semantic."]
   "semantic" ["resonances for" "No semantic echoes found."]
   "lexical"  ["findings for" "The catalog holds no card for that. Try other terms."]})

(defn- esc4
  "The viewer's own escapeHtml: & < > \" (an apostrophe is left)."
  [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn- stretch
  "A stretch of a document around the first of the terms found in it, as text: 90
  characters before, 170 from it."
  [text terms]
  (let [raw   (str/replace (str text) (re-pattern edge-space) " ")
        lower (str/lower-case raw)
        found (keep #(str/index-of lower %) terms)
        pos   (if (seq found) (apply min found) 0)
        start (max 0 (- pos 90))]
    (str (when (pos? start) "…") (subs raw start (min (count raw) (+ pos 170))) "…")))

(defn- mark-terms
  "Escape `text` and wrap words containing any of `terms` in <mark>."
  [text terms]
  (reduce (fn [snip t]
            (str/replace snip (re-pattern (str "(?i)([a-z0-9]*" t "[a-z0-9]*)")) "<mark>$1</mark>"))
          (esc4 text) terms))

(register! :search-results
  {:kind :control
   :doc "what a search of the knowledge base finds, as the viewer shows it: a line saying what was looked for, a card for each hit — score, title, where it is, how it ranked, a passage or a snippet with the terms marked — and, where the hits are of several kinds, buttons to show one kind (nothing while there is nothing to look for)"
   :props {:query {:type :slot :required true :doc "the slot holding what to look for"}
           :mode  {:type :slot :doc "the slot holding how: \"hybrid\" (the default), \"semantic\" or \"lexical\""}}
   :needs #{:search :wiki-meta}
   :prepare (fn [{:keys [search wiki-meta]} {:keys [query mode]} _]
              (let [strip (fn [v] (let [v (str v)] (if (value? v) (subs v (count value-mark)) v)))
                    q     (strip (:value query))
                    mode  (let [m (strip (:value mode))] (if (search-heads m) m "hybrid"))
                    [head none] (search-heads mode)
                    present (or (:present wiki-meta) default-present)]
                (if-not (re-find #"[^ \t\n\r]" q)
                  {}
                  (let [{:keys [hits error lexical-only] :as found} (search q mode)
                        terms (vec (re-seq #"[a-z0-9]+" (str/lower-case q)))]
                    (cond
                      (nil? found) {"empty" "search unavailable: there is no search to ask here"}
                      error {"empty" (str "semantic search unavailable: " error ".")}
                      :else
                      (cond-> {"head" head "query" q "terms" terms
                               "hits" (vec (for [{:keys [ref ann on title heading preview text score ranks facet]} hits
                                                 :let [p-ref (if ann (str "ann:" ann) ref)]]
                                             (cond-> {"title" (str title) "score" (platform/fixed score (if (= "hybrid" mode) 4 3))
                                                      "path" (if ann (str "annotation · on " (or on "unanchored")) (str ref))
                                                      "href" (cond (and ann ref) (str (views/href ref) "#ann:" (views/url-encode ann))
                                                                   ann "/"
                                                                   :else (views/href ref))
                                                      "text" (if (some? preview) (str preview) (stretch text terms))
                                                      "facet" (str facet)}
                                               ann (assoc "ann" true)
                                               (some? preview) (assoc "preview" true)
                                               ref (assoc "ref" ref)
                                               heading (assoc "heading" heading)
                                               (seq p-ref) (assoc "presentation" (present p-ref (str title)))
                                               (= "hybrid" mode)
                                               (assoc "ranks" (str/join " · " (remove nil? [(when-let [r (get ranks "bm25")] (str "bm25 #" (inc r)))
                                                                                            (when-let [r (get ranks "vec")] (str "vec #" (inc r)))]))))))}
                        (empty? hits) (assoc "empty" none)
                        lexical-only (assoc "note" (str "lexical only — " lexical-only))))))))
   :html (fn [{:strs [head query terms hits empty note]} _ _ _]
           (cond
             (and (nil? head) (nil? empty)) ""
             (nil? head) (str "<p class=\"no-results\">" (esc4 empty) "</p>")
             :else
             (let [kinds  (when (>= (count hits) 3) (map #(get % "facet") hits))
                   groups (sort-by (comp - second)
                                   (reduce (fn [acc k]
                                             (if (some #(= k (first %)) acc)
                                               (mapv (fn [[g n]] (if (= g k) [g (inc n)] [g n])) acc)
                                               (conj acc [k 1])))
                                           [] kinds))]
               (str "<div class=\"results-head\">" head " <em>" (esc4 query) "</em></div>"
                    (when (>= (count groups) 2)
                      (str "<div class=\"g-facets mono\"><button class=\"active\" data-facet=\"\"" (command-attr ["facet" ""]) ">all "
                           (count hits) "</button>"
                           (apply str (for [[k n] groups]
                                        (str "<button data-facet=\"" (esc4 k) "\"" (command-attr ["facet" k]) ">" (esc4 k) " " n "</button>")))
                           "</div>"))
                    (when note (str "<p class=\"g-more mono\">" (esc4 note) "</p>"))
                    (if (empty? hits)
                      (str "<p class=\"no-results\">" empty "</p>")
                      (apply str
                             (for [{:strs [ann title heading score path href text facet preview ranks presentation]} hits]
                               (str "<div class=\"result-card" (when ann " ann-result") "\""
                                    (when kinds (str " data-facet=\"" (esc4 facet) "\"")) ">\n"
                                    "      <span class=\"score\">" score "</span>\n"
                                    "      <div class=\"r-title\"><a href=\"" href "\"" (pres-attrs-str presentation) ">" (esc4 title) "</a>"
                                    (when heading (str " › " (esc4 heading))) "</div>\n"
                                    "      <div class=\"r-path\">" (esc4 path)
                                    (when (seq ranks) (str " <span class=\"prov\">" ranks "</span>"))
                                    "</div>\n"
                                    "      <p class=\"r-snippet\">" (if preview (esc4 text) (mark-terms text terms)) "</p>\n"
                                    "    </div>"))))))))})

(register! :ask
  {:kind :island
   :doc "the frame of an answer to a question put to the wiki, as the viewer shows it: the question, and the places the script fills as the answer streams — the pages it was seeded from, the model's thinking, the pages it read, a reviewer's notes, the answer, its cost, and what can be done with it"
   :props {:query {:type :slot :required true :doc "the slot holding the question"}}
   :render (fn [_ {:keys [query]} _]
             (let [q (let [v (str (:value query))] (if (value? v) (subs v (count value-mark)) v))]
               (str "<div class=\"ask\">\n"
                    "    <div class=\"results-head\">query · <em>" (esc4 q) "</em></div>\n"
                    "    <div id=\"ask-chain\" class=\"ask-chain mono\" hidden></div>\n"
                    "    <div id=\"ask-cands\" class=\"ask-cands\"></div>\n"
                    "    <details id=\"ask-reasoning\" class=\"ask-reasoning\" hidden>\n"
                    "      <summary>thinking…</summary>\n"
                    "      <pre id=\"ask-reasoning-body\" class=\"ask-reasoning-body\"></pre>\n"
                    "    </details>\n"
                    "    <ul id=\"ask-tools\" class=\"ask-tools\" hidden></ul>\n"
                    "    <details id=\"ask-commentary\" class=\"ask-reasoning ask-commentary\" hidden>\n"
                    "      <summary>reviewer notes</summary>\n"
                    "      <div id=\"ask-commentary-body\" class=\"ask-commentary-body\"></div>\n"
                    "    </details>\n"
                    "    <div id=\"ask-answer\" class=\"ask-answer\"></div>\n"
                    "    <div id=\"ask-status\" class=\"ask-status mono\"></div>\n"
                    "    <div id=\"ask-metrics\" class=\"ask-metrics mono\" hidden></div>\n"
                    "    <div id=\"ask-actions\" class=\"ask-actions\" hidden></div>\n"
                    "  </div>")))})

(register! :ask-stream
  {:kind :behaviour
   :doc "invisible: the question in its slot is put to the wiki and the answer streamed into the :ask frame of this UI (the viewer's script) — by the model in its other slot, and not before one is there"
   :props {:query {:type :slot :required true :doc "the slot holding the question"}
           :model {:type :slot :required true :doc "the slot holding the model to ask: nothing is asked while it is empty"}}
   :render (fn [_ {:keys [query model]} _]
             (let [plain (fn [slot] (let [v (str (:value slot))] (if (value? v) (subs v (count value-mark)) v)))]
               (behaviour-mark "ask" {:q (plain query) :model (plain model)})))})

(defn- model-options
  "The <option>s of a menu of models (rows: id, label, role), one preselected: a
  deeper \"review\" model other than `current`, else any other, else the first."
  [models current]
  (let [pick (or (some (fn [[id _ role]] (when (and (= "review" role) (not= id current)) id)) models)
                 (some (fn [[id]] (when (not= id current) id)) models)
                 (ffirst models)
                 "")]
    (apply str (for [[id label] models]
                 (str "<option value=\"" (esc4 id) "\"" (when (= id pick) " selected") ">" (esc4 label) "</option>")))))

(register! :ask-actions
  {:kind :island
   :doc "what can be done with a streamed answer, as the viewer offers it: hand it to another model — a menu of those available, a note of what the pass should attend to — or file it as a page. One model per row of the source: its id, its label, its role"
   :props {:source  {:type :source :required true :doc "the models that can take the answer: id, label, role"}
           :current {:type :value :doc "the id of the model that wrote the answer: another is offered first"}
           :suggest {:type :value :doc "the page name to propose when the answer is filed"}}
   :render (fn [_ {:keys [source current suggest]} _]
             (let [models (rows-of source)]
               (str "\n    <div class=\"ask-refine\">\n      <span class=\"ask-label\">refine with</span>\n"
                    "      <select id=\"ask-refine-model\" class=\"ask-model\">"
                    ;; a model that did not write it is offered first
                    (model-options models current)
                    "</select>\n"
                    "      <input id=\"ask-refine-note\" class=\"ask-refine-note\" type=\"text\"\n"
                    "             placeholder=\"optional: what should this pass focus on?\">\n"
                    "      <button id=\"ask-refine-go\" class=\"ask-btn\"" (command-attr ["ask-refine"]) ">refine →</button>\n"
                    "    </div>\n    <div class=\"ask-file\">\n"
                    "      <button id=\"ask-file-go\" class=\"ask-btn ask-btn-file\"" (command-attr ["ask-file" (str value-mark suggest)]) ">save to wiki ↓</button>\n"
                    "    </div>")))})

(defn- catalog-groups
  "The catalog's drawers: [[category pages] ...], the categories in the order given
  (any other following, by name), each one's pages in the order of their refs."
  [source order]
  (let [rows   (for [[category page] (rows-of source) :when (map? page)] [(str category) page])
        known  (vec order)
        groups (group-by first rows)
        labels (concat (filter groups known) (sort (remove (set known) (keys groups))))]
    (for [label labels]
      [label (sort-by (comp str :ref) (distinct (map second (groups label))))])))

(register! :catalog-drawers
  {:kind :view
   :doc "the viewer's sidebar catalog: a drawer for each category, in the order given, and in it a link to each page of that category by its title, in the order of their refs. One page per row of the source: its category, the page"
   :props {:source {:type :source :required true :doc "the catalogued pages: category, page"}
           :order  {:type :value :doc "the categories, in the order of their drawers (any other follows, by name; defaults to the schema's categories)"}
           :follows {:type :source :doc "a live source of what is being shown, keyed by a page's ref: the :router's :current — the page's link is then marked"}}
   :needs #{:wiki-meta}
   :prepare (fn [{:keys [wiki-meta]} {:keys [source order follows]} _]
              (let [order   (or order (:categories wiki-meta))
                    present (or (:present wiki-meta) default-present)]
                (cond-> {"drawers" (vec (for [[label pages] (catalog-groups source order)]
                                          {"label" label
                                           "pages" (vec (for [{:keys [ref title]} pages
                                                              :let [t (if (seq title) title ref)]]
                                                          {"ref" ref
                                                           "href" (views/href ref)
                                                           "title" t
                                                           "presentation" (present ref t)}))}))}
                  (:live follows) (assoc "follows" (:live follows)))))
   :html (fn [{:strs [drawers follows]} _ _ _]
           (str "<div id=\"catalog\" class=\"catalog\">"
            (apply str
                  (for [{:strs [label pages]} drawers]
                    (str "\n      <div class=\"drawer\""
                         (when follows (str " data-follows=\"" (esc4 follows) "\"")) ">\n        <div class=\"drawer-label\">" (esc4 label) "</div>\n        "
                         ;; each page presented in the link view (facts#9e3c514b): a
                         ;; presentation of the page, drawn as the sidebar's links are
                         (apply str (for [{:strs [ref href title presentation]} pages]
                                      (mv/presentation-html :link presentation
                                                            {:href href :label title
                                                             :attributes [["data-ref" ref] ["data-key" ref]]})))
                         "\n      </div>")))
            "</div>"))})

(register! :grain
  {:kind :behaviour
   :doc "decoration, nothing a reader reads: the paper's grain over the window, as the viewer's stylesheet draws it. No other port draws it"
   :props {}
   :render (fn [_ _ _] "<div class=\"grain\" aria-hidden=\"true\"></div>")})

(register! :annotation-tools
  {:kind :behaviour
   :doc "invisible until a passage is selected: the toolbar the :annotate-selection behaviour raises over a selection (annotate, highlight) and the sheet a note is written in. In the frame, once; a port has its own selection menu"
   :props {}
   :render (fn [_ _ _]
             ;; its buttons are gadgets: the two of the toolbar open the panel, which is
             ;; the view that accepts annotate or highlight in place (`data-accepts`) —
             ;; the note is read from its box (`data-live`), and *file it* is given the
             ;; command, with the page and the passage, as the panel is opened
             (str "<div id=\"sel-toolbar\" class=\"sel-toolbar\" hidden>"
                  "<button id=\"ann-btn\" class=\"sel-btn\"" (command-attr ["note-panel" "annotation"]) ">✎ annotate</button>"
                  "<button id=\"highlight-btn\" class=\"sel-btn sel-btn-highlight\"" (command-attr ["note-panel" "highlight"]) ">🖌 highlight</button></div>"
                  "<div id=\"ann-panel\" data-accepts hidden><div id=\"ann-quote\" class=\"ann-quote mono\"></div>"
                  "<textarea id=\"ann-text\" data-live=\"note\" placeholder=\"margin note (markdown + wikilinks ok)…\"></textarea>"
                  "<div class=\"ann-actions\"><button id=\"ann-cancel\"" (command-attr ["note-panel-close"]) ">discard</button>"
                  "<button id=\"ann-save\">file it</button></div></div>"))})

(register! :model-registry
  {:kind :behaviour
   :doc "invisible: it provides the models that can be asked — id, label, role, in the registry's own order — for a menu to choose among, and which of them a menu begins with: the registry's default, or the first that reviews"
   :props {}
   :needs #{:models}
   :provides {:models   {:doc "the models available, as the registry lists them: id, label, role" :columns ["id" "label" "role"]
                         :rows (fn [{:keys [models]} _ _] (mapv #(vec (take 3 %)) (or (models) [])))}
              :optional-models {:doc "same as :models, headed by an empty choice (use the main model)" :columns ["id" "label" "role"]
                                :rows (fn [{:keys [models]} _ _]
                                        (into [["" "same as model" ""]]
                                              (map #(vec (take 3 %)) (or (models) []))))}
              :default  {:doc "the model the registry names as its default, where it can be asked" :columns ["id"]
                         :rows (fn [{:keys [models]} _ _]
                                 (vec (for [[id _ _ default?] (or (models) []) :when default?] [id])))}
              :reviewer {:doc "the first model that reviews" :columns ["id"]
                         :rows (fn [{:keys [models]} _ _]
                                 (vec (take 1 (for [[id _ role] (or (models) []) :when (= "review" role)] [id]))))}}
   :render (fn [{:keys [models]} _ _]
             (if-let [rows (seq (and models (models)))]
               (let [default-id (or (first (for [[id _ _ default?] rows :when default?] id)) "")
                     payload    {"default" default-id
                                 "models"  (mapv (fn [[id label role]]
                                                   {"id" id "label" label "role" role "available" true})
                                                 rows)}
                     attr-val   (attr-json payload)]
                 (str "<span data-behaviour=\"model-registry\" data-models=\"" attr-val "\" hidden></span>"))
               ""))})

(register! :colophon
  {:kind :control
   :doc "the sidebar's colophon: how many documents are indexed, over bm25 + embeddings"
   :props {:source {:type :source :required true :doc "the count of indexed documents (one row, one number)"}}
   :prepare (fn [_ {:keys [source]} _]
              (let [n (long (or (ffirst (rows-of source)) 0))]
                {"count" n
                 "text"  (str n " docs · bm25 + embeddings")}))
   :html (fn [{:strs [text]} _ _ _]
           (str "<footer id=\"stats\" class=\"colophon\">" (esc text) "</footer>"))})

(register! :lost
  {:kind :control
   :doc "what the viewer shows when there is no card or text view for an address; offers a raw binary file as itself"
   :props {:object {:type :value :required true :doc "the missing ref or path"}}
   :prepare (fn [_ {:keys [object]} _]
              (let [what (str object)
                    raw  (when-let [[_ path] (re-matches #"raw:(.*\.[A-Za-z0-9]+)" what)]
                           (str "/raw/" (str/join "/" (map views/url-encode (remove str/blank? (str/split path #"/"))))))]
                (cond-> {"what" what}
                  raw (assoc "href" raw))))
   :html (fn [{:strs [what href]} _ _ _]
           (str "<div class=\"lost\">No card found for <code>" (esc what) "</code>."
                (when href
                  (str " <a class=\"ext\" href=\"" (esc href) "\" target=\"_blank\" rel=\"noopener\">Open the file itself</a>."))
                "</div>"))})

(register! :raw-frame
  {:kind :control
   :doc "a raw file that is not text, as the viewer shows it: the path back, and the file itself in a frame — a PDF in the browser's own viewer, a web page sandboxed"
   :props {:object {:type :object :required true :doc "the raw file: a raw: ref, or [:state slot] for the one a slot holds"}}
   :needs #{:wiki-meta :opens}
   ;; what a port needs to draw it itself: the path back, the file's address on the
   ;; server and what kind of file it is (a PDF a port draws natively)
   :prepare (fn [{:keys [wiki-meta opens]} {:keys [object]} _]
              (let [path (str/replace (str object) #"^raw:" "")
                    segs (vec (remove str/blank? (str/split path #"/")))]
                {"ref"    (str object)
                 "crumbs" (crumbs-data "raw:" "raw" segs (or (:present wiki-meta) default-present) opens)
                 "leaf"   (last segs)
                 "title"  (str (last segs))
                 "path"   (str "/raw/" (str/join "/" (map views/url-encode segs)))
                 "kind"   (cond (re-find #"(?i)\.pdf$" path)   "pdf"
                                (re-find #"(?i)\.html?$" path) "html"
                                :else                           "file")}))
   :html (fn [{:strs [crumbs leaf title path kind]} _ _ _]
           ;; a PDF's frame has no sandbox: sandboxing disables the browser's PDF viewer
           (str (crumbs-html crumbs leaf)
                "\n        <iframe class=\"raw-frame\" src=\"" (esc path)
                "\" title=\"" (esc title) "\"" (when (= "html" kind) " sandbox") "></iframe>"))})

(register! :source-title
  {:kind :control
   :doc "the head of a source's or a raw file's page, as the viewer shows it: the path back through its folders, and its name as the title (a source: its whole name, and the path only for one in a folder; a raw file: its last part)"
   :props {:object {:type :object :required true :doc "the source or raw file: a ref, or [:state slot] for the one a slot holds"}}
   :needs #{:wiki-meta :opens}
   :prepare (fn [{:keys [wiki-meta opens]} {:keys [object]} _]
              (let [raw?   (str/starts-with? (str object) "raw:")
                    prefix (if raw? "raw:" "source:")
                    name   (subs (str object) (count prefix))
                    segs   (vec (remove str/blank? (str/split name #"/")))]
                (cond-> {"title" (if raw? (str (last segs)) name)}
                  (or raw? (str/includes? name "/"))
                  (assoc "crumbs" (crumbs-data prefix (if raw? "raw" "sources") segs (or (:present wiki-meta) default-present) opens)
                         "leaf"   (last segs)))))
   :html (fn [{:strs [title crumbs leaf]} _ _ _]
           (str (when crumbs (crumbs-html crumbs leaf))
                "<h1>" (esc title) "</h1>"))})

(register! :journal-pages
  {:kind :view
   :doc "the months of a journal (the log, the facts), each a link to that month's page, newest first, the one shown marked (nothing where there is one month only). One month per row of the source"
   :props {:source  {:type :source :required true :doc "the months that have a page: one \"YYYY-MM\" per row"}
           :journal {:type :string :required true :doc "which journal: \"log\" or \"facts\""}
           :title   {:type :string :doc "a title to head the page with, where what is shown below has none (a month of the log is entries only)"}
           :object  {:type :object :doc "the page shown: the journal itself (its newest month) or one month of it (log:2026-12)"}}
   :prepare (fn [_ {:keys [source journal object title]} _]
              (let [months (->> (when-not (:waiting source) (rows-of source))
                                (map (comp str first))
                                (filter #(re-matches #"[0-9]{4}-[0-9]{2}" %))
                                distinct sort reverse vec)
                    named  (second (str/split (str object) #":" 2))
                    shown  (or (when (some #{named} months) named) (first months))]
                {"title"  (str title)
                 "months" (vec (for [m months]
                                 {"month" m "ref" (str journal ":" m)
                                  "href" (views/href (str journal ":" m))
                                  "current" (= m shown)}))}))
   :html (fn [{:strs [title months]} _ _ _]
           (str
            (when (seq title) (str "<h1>" (esc title) "</h1>"))
            (when (> (count months) 1)
             (str "<nav class=\"journal-pages mono\" aria-label=\"Months\">"
                  (apply str (for [{:strs [month href current]} months]
                               (str "<a href=\"" (esc href) "\"" (when current " class=\"current\" aria-current=\"page\"") ">"
                                    (esc month) "</a>")))
                  "</nav>"))))})

(register! :facts
  {:kind :control
   :doc "one month of the facts as the viewer shows it: a row for each line — its id and timestamp, and the prompt drawn as Markdown — under the title and a note of what the file is"
   :props {:object {:type :object :required true :doc "the facts: the ref facts (the newest month) or one month's (facts:2026-12)"}}
   :needs #{:page :markdown :markdown-doc}
   :prepare (fn [{:keys [page markdown-doc]} {:keys [object]} _]
              (if-let [{:keys [source]} (when object (page object))]
                {"title" "Facts"
                 "note"  "Append-only ground truth: operator prompts incorporated into the wiki, cited from pages as [[facts#<id>]]."
                 "facts" (vec (for [line (str/split (str source) #"\n")
                                    :when (re-find #"[^ \t\n\r]" line)
                                    ;; <id> <timestamp>: <the prompt>
                                    :let [[_ id stamp body] (re-matches #"([^ \t\r\f]+)[ \t]+([0-9T:.+Z-]+):[ \t]+([\s\S]*)" line)
                                          text (if id body line)]]
                                (cond-> {"id"     (str id)
                                         "anchor" (str "fact-" id)
                                         "cite"   (str "facts#" id)
                                         "time"   (str stamp)
                                         "text"   text}
                                  markdown-doc (assoc "doc" (delay (markdown-doc text))))))}
                {"waiting" ["page"]}))
   :html (fn [{:strs [waiting title facts]} {:keys [markdown]} _ _]
           (if waiting
             "<div class=\"ui-markdown ui-waiting\"></div>"
             (str "<h1>" (esc title) "</h1>\n    <p class=\"facts-note\">Append-only ground truth: operator prompts incorporated into the wiki,\n"
                  "    cited from pages as <code>[[facts#&lt;id&gt;]]</code>.</p>"
                  (apply str
                         (for [{:strs [id anchor cite time text]} facts]
                           (str "<div class=\"fact-row\" id=\"" (esc anchor) "\">\n"
                                "      <div class=\"fact-meta mono\"><span class=\"fact-line\""
                                (when (seq id) (str " id=\"" (esc id) "\""))
                                ">" (esc cite) "</span>" (esc time) "</div>\n"
                                "      <div class=\"fact-body\">" (markdown text) "</div>\n"
                                "    </div>"))))))})

(register! :note-placement
  {:kind :behaviour
   :doc "invisible: the margin's cards are set level with their marks (and again when the window or the article changes), a click on a mark brings its card to attention, and a note named in the address (#ann:<id>) is brought to attention when the page opens"
   :props {}
   :render (fn [_ _ _] (behaviour-mark "note-placement"))})

(register! :annotate-selection
  {:kind :behaviour
   :doc "invisible: text selected in the page raises the viewer's toolbar — annotate, highlight — and what is filed from it appears in place: its mark, its card, its row"
   :props {:object {:type :object :required true :doc "the page annotated: a ref, or [:state slot] for the one a slot holds"}}
   :pane (fn [_ {:keys [object]} _] (cond-> {} (some? object) (assoc "object" (str object))))
   :render (fn [_ {:keys [object]} _] (behaviour-mark "annotate-selection" {:page object}))})

(def ^:private note-props
  {:source {:type :source :required true
            :doc "the notes: id, kind, the text marked, and whether its quote was not found — a Markdown block's :notes, or a :standoff's"}})

(defn- blank? [s] (not (re-find #"[^ \t\n\r]" (str s))))

(defn- note-line
  "What a note's row in the index says: the text it marks, else (a highlight's note
  is usually blank) the note, else its id."
  [page id text]
  (let [text (edge-trim text)]
    (cond (not (blank? text)) text
          :else (let [note (:text (page (str "ann:" id)))] (if (blank? note) id note)))))

(register! :note-index
  {:kind :view
   :doc "the index of a page's notes and highlights, as the viewer's rail shows it: how many, and a row for each — a glyph by kind, the text it marks, a link that brings the note to attention (nothing where there are none)"
   :props note-props
   :needs #{:page :wiki-meta}
   :prepare (fn [{:keys [page wiki-meta]} {:keys [source]} _]
              (let [present (or (:present wiki-meta) default-present)]
                {"notes" (vec (for [[id kind text orphan?] (rows-of source)
                                    :let [id   (str id)
                                          line (note-line page id text)]]
                                {"id" id
                                 "kind" (if (= "highlight" kind) "highlight" "annotation")
                                 "text" line
                                 "orphan" (boolean orphan?)
                                 "command" ["focus-note" id]
                                 "presentation" (present (str "ann:" id) line)}))}))
   :html (fn [{:strs [notes]} _ _ _]
           (if (empty? notes)
             ""
             (str "<div class=\"rail-label\"><span>Notes<span class=\"rail-count\">" (count notes) "</span></span>"
                  "<button class=\"rail-collapse\" type=\"button\"" (command-attr ["fold" "notes"]) ">▾</button></div>"
                  "<div class=\"rail-scroll\"><ul>"
                  (apply str
                         (for [{:strs [id kind text orphan command presentation]} notes
                               :let [highlight? (= "highlight" kind)]]
                           (str "<li class=\"" (if highlight? "highlight" "annotation") (when orphan " orphan") "\">"
                                "<a href=\"#ann:" (esc (views/url-encode id)) "\" data-ann=\"" (esc id) "\""
                                (pres-attrs-str presentation)
                                (command-attr command) ">"
                                "<span class=\"ann-index-glyph\" aria-hidden=\"true\">" (cond orphan "⚠" highlight? "🖌" :else "✎") "</span>"
                                "<span class=\"ann-index-text\">" (esc text) "</span></a></li>")))
                  "</ul></div>")))})

(register! :margin-notes
  {:kind :view
   :doc "a page's notes and highlights as the cards of the viewer's margin, one for each row of the source: its kind, the two tools (edit, trash), and the note drawn from its Markdown. The script the :note-placement component asks for sets each level with its mark"
   :props note-props
   :needs #{:page :wiki-meta}
   ;; each note's card as data — its kind, the note as a document (drawn as any
   ;; Markdown is), the command a click on the card issues, and its tools: the
   ;; browser's ✎ and ✕, the first rewriting the note in a sheet on a port
   :prepare (fn [{:keys [page wiki-meta]} {:keys [source]} _]
              (let [present (or (:present wiki-meta) default-present)]
                {"notes" (vec (for [[id kind _ orphan?] (rows-of source)
                                    :let [{:keys [doc] text :source} (page (str "ann:" id))
                                          id (str id)]]
                                (cond-> {"id" id
                                         "kind" (str kind)
                                         "orphan" (boolean orphan?)
                                         "command" ["note-mark" id]
                                         "presentation" (present (str "ann:" id) (str "ann:" id))
                                         "tools" [{"label" "edit this note" "symbol" "pencil"
                                                   "command" ["note-rewrite" id {"value" (str/replace (str text) #"\n$" "")}]}
                                                  {"label" "move to trash" "symbol" "trash"
                                                   "command" ["note-trash" id]}]}
                                  (nil? text)                   (assoc "missing" true)
                                  (and doc (not (blank? text))) (assoc "doc" (delay (let [d (if (delay? doc) @doc doc)] (when (some? d) d)))))))}))
   :html (fn [{:strs [notes]} {:keys [page]} _ _]
           (apply str
                  (for [{:strs [id kind orphan command missing tools presentation]} notes
                        :let [{:keys [html source]} (page (str "ann:" id))
                              trash-cmd (get-in tools [1 "command"])]]
                    (str "<aside class=\"ann-card" (when (= "highlight" kind) " highlight") "\" data-ann=\"" (esc id) "\""
                         " data-source=\"" (esc (str/replace (str source) #"\n$" "")) "\""
                         (pres-attrs-str presentation)
                         (command-attr command)
                         " data-double-command=\"" (attr-json ["note-edit" id]) "\">"
                         "<div class=\"ann-label\"><span>" (if orphan "⚠ quote not found on this page" (esc kind))
                         "</span><span class=\"ann-tools\">"
                         "<button class=\"ann-edit\" title=\"edit this note\" aria-label=\"edit this note\""
                         (command-attr ["note-edit" id]) ">✎</button>"
                         "<button class=\"ann-trash\" title=\"move to trash/\" aria-label=\"move to trash\""
                         (command-attr trash-cmd) ">✕</button></span></div>"
                         "<div class=\"ann-note\">"
                         (cond missing "<p><em>annotation file missing</em></p>"
                               (blank? source) ""
                               :else (if (delay? html) @html html))
                         "</div></aside>"))))})

(register! :backlinks
  {:kind :view
   :doc "the pages that cite a page, as the viewer shows them under it: a label and a link to each by its title, in the order of their refs (nothing where there are none). One page per row of the source"
   :props view-props
   ;; each citing page as a presentation of it, in the order of their refs, once each
   :prepare (fn [_ {:keys [source]} _]
              {"pages" (->> (when-not (:waiting source)
                              (try (:rows (m/data-cells source))
                                   (catch #?(:clj Exception :cljs :default) _ nil)))
                            (keep (fn [[p]] (when (and (map? p) (get p "object")) p)))
                            (sort-by #(str (get % "object")))
                            (partition-by #(get % "object"))
                            (mapv first))})
   :html (fn [{:strs [pages]} _ _ _]
           (if (empty? pages)
             ""
             (str "<div class=\"bl-label\">cited by</div>"
                  (apply str (for [{:strs [object title] :as p} pages]
                               (str "<a href=\"" (esc (views/href object)) "\"" (pres-attrs-str p) ">"
                                    (esc (if (seq title) title object)) "</a>"))))))})

(def ^:private excerpt-chars "How much of a page a preview shows (characters of Markdown)." 720)

(defn excerpt
  "A page's opening, as a link's preview shows it (the browser's card, wiki.ui.preview): its
  blocks before its Sources, without headings, code, footnotes, annotation marks or
  footnote references, until the budget is spent."
  [src]
  (let [body   (-> (str src)
                   (str/replace #"\[\[[<>]ann:[^\]]+\]\]" "")
                   (str/replace #"\[\^[^\]]+\]" "")
                   (str/split #"(?m)^##\s+Sources\b")
                   first)
         blocks (->> (str/split (str body) #"\n\s*\n")
                     (map str/trim)
                     (remove #(or (= "" %) (str/starts-with? % "#") (str/starts-with? % "```")
                                  (str/starts-with? % "[^"))))]
    (loop [[b & more] blocks out [] used 0]
      (if (or (nil? b) (>= used excerpt-chars))
        (str/join "\n\n" out)
        (recur more (conj out b) (+ used (count b)))))))

(defn section-under
  "The part of a Markdown text under the heading that has `id` (`headings`: the text's own,
  in order, as wiki.markdown.wiki/headings lists them) — down to the next heading of its
  level or above — or nil: where no heading has the id, or the text's headings are not all
  lines that begin with `#` outside a fenced block (so that they cannot be counted off)."
  [src headings id]
  (let [headings (vec (remove #(= "footnote-label" (:id %)) headings))
        lines    (str/split (str src) #"\n")
        marks    (loop [i 0 fence nil out []]
                   (if (>= i (count lines))
                     out
                     (let [line  (nth lines i)
                           t     (str/triml line)
                           tick  (cond (str/starts-with? t "```") "```" (str/starts-with? t "~~~") "~~~")
                           level (count (take-while #(= \# %) t))]
                       (cond
                         (and fence tick (= fence tick)) (recur (inc i) nil out)
                         fence (recur (inc i) fence out)
                         tick  (recur (inc i) tick out)
                         (and (<= 1 level 6) (or (= level (count t)) (= \space (nth t level))))
                         (recur (inc i) nil (conj out [i level]))
                         :else (recur (inc i) nil out)))))
        at       (first (keep-indexed (fn [k h] (when (= id (:id h)) k)) headings))]
    (when (and at (= (count marks) (count headings)))
      (let [[line level] (nth marks at)
            end (or (some (fn [[l lv]] (when (and (> l line) (<= lv level)) l)) marks) (count lines))]
        (str/join "\n" (subvec (vec lines) (inc line) end))))))

(register! :link-preview
  {:kind :view
   :doc "what a link to a page shows before it is followed (the viewer's link card): its kind, category and date, its title, its summary in the catalog, and its opening paragraphs. One page: the first row of the source, [page summary category date type]"
   :props {:object {:type :object :required true :doc "the page: a ref, or [:state slot] for the one a slot holds"}
           :source {:type :source :required true :doc "the page's catalog entry: [page summary category date type]"}}
   :needs #{:page :markdown :markdown-doc}
   :prepare (fn [{:keys [page markdown-doc]} {:keys [object source]} _]
              (let [[{:keys [title]} summary category date type] (first (rows-of source))
                    held (page (str object))
                    src (:source held)
                    ;; an entry of the log is a place on its month's page
                    ;; (log:2026-12#<its heading's id>): what is under that heading, not
                    ;; the month's opening
                    [month anchor] (str/split (str object) #"#" 2)
                    src (or (when (and anchor (str/starts-with? month "log:") (not (blank? src)))
                              (section-under src (:headings held) anchor))
                            src)
                    ex  (when-not (blank? src) (excerpt src))]
                (cond-> {"title"  (str (if (blank? title) object title))
                         "href"   (views/href (str object))
                         "meta"   (vec (remove blank? (map str [type category date])))
                         :excerpt (or ex "")}
                  (not (blank? summary)) (assoc "summary" (str summary))
                  (not (blank? src))     (assoc "doc" (delay (markdown-doc ex (str object)))))))
   :html (fn [{:strs [title href meta summary] :keys [excerpt]} {:keys [markdown]} {:keys [object]} _]
           (str "<div class=\"lp-meta mono\">" (esc (str/join " · " meta)) "</div>"
                "<a class=\"lp-title\" href=\"" (esc href) "\">" (esc title) "</a>"
                (when summary (str "<p class=\"lp-summary\">" (esc summary) "</p>"))
                "<div class=\"lp-body\">" (markdown (str excerpt) (str object)) "</div>"))})

(register! :reply
  {:kind :control
   :doc "a box to answer in: what is typed is recorded as a fact about an object (of a review item, its answer) when the button is pressed"
   :props {:object      {:type :object :required true :doc "what the reply is about"}
           :label       {:type :string :doc "a label above the box"}
           :placeholder {:type :string :doc "what to show while it is empty"}
           :button      {:type :string :doc "the button's text (default: Reply)"}}
   :prepare (fn [_ {:keys [object label placeholder button]} _]
              (cond-> {"form" (m/submit-form (str "reply:" object)
                                             ["reply" (str object)]
                                             (or button "Reply")
                                             :label label
                                             :placeholder placeholder
                                             :lines 3)}
                (not object) (assoc "hidden" true)))
   :html (fn [{:strs [form hidden]} _ _ _]
           (m/form-html form {:class "ui-reply" :hidden? hidden :note-class "ui-reply-note mono"}))})

;; Sharing a page: what the sheet of the command share-page chooses among, and what
;; the link would cover.

(defn- plain-document?
  "Can a ref be shown as a plain page, outside the viewer: a wiki page, or a
  Markdown or plain-text file (wiki.share/standalone?)."
  [ref]
  (let [ref (str/lower-case (str ref))]
    (boolean (or (not (str/includes? ref ":"))
                 (some #(str/ends-with? ref %) [".md" ".markdown" ".txt" ".text" ".rst" ".org"])))))

(register! :share-options
  {:kind :behaviour
   :doc "invisible: it provides what sharing a page chooses among, in the order to offer it — how the link shows the page (alone as a plain document, where the page can be one; in the viewer with the pages around it) and when the link expires, with the usual expiry"
   :props {:page {:type :string :doc "the page to be shared"}}
   :provides {:modes    {:doc "how a link may show the page: value, label" :columns ["mode" "label"]
                         :rows (fn [_ {:keys [page]} _]
                                 (cond->> [["viewer" "in the viewer — this page and the pages it links to, and nothing else"]]
                                   (plain-document? page)
                                   (cons ["page" "this page only — a plain page; links to other pages become text"])
                                   true vec))}
              :expiries {:doc "when a link may expire: value, label" :columns ["expires" "label"]
                         :rows (fn [_ _ _] [["1d" "in a day"] ["7d" "in a week"] ["30d" "in 30 days"] ["" "never"]])}
              :usual    {:doc "the expiry a link is usually given" :columns ["expires"]
                         :rows (fn [_ _ _] [["7d"]])}}
   :render (fn [_ _ _] "")})

(register! :share-coverage
  {:kind :control
   :doc "what a share link for a page would cover, to prune: a menu of how many links to follow, and the pages within that many of the page — as a graph in columns by distance and as a checklist. A page clicked is left out, with whatever was reachable only through it. It provides the depth chosen (:depth) and the pages left out (:value, a ref a line), both held in the browser; given :mode, it is shown only while that source's value is \"viewer\""
   :props {:page  {:type :string :doc "the page to be shared"}
           :mode  {:type :source :doc "how the link shows the page (a menu's choice): the coverage is hidden unless it is \"viewer\""}
           :value {:type :string :doc "the pages left out to begin with, as written: a ref a line"}}
   :needs #{:coverage}
   :provides {:depth {:doc "how many links the share follows (read in the browser)" :columns ["depth"] :live true
                      :rows (fn [_ _ _] [["1"]])}
              :value {:doc "the pages left out, as written: a ref a line (read in the browser)" :columns ["value"] :live true
                      :rows (fn [_ {:keys [value]} _] [[(coverage/written (coverage/read-written value))]])}}
   ;; the menu is a gadget of the usual kind; the pages are one of a class of its own:
   ;; what the link would cover one link away, and the pages left out, under their
   ;; live names. (A port asks POST /api/share-preview when another depth is chosen.)
   :prepare (fn [{cover :coverage} {:keys [page mode value as]} _]
              (let [page    (some-> page str not-empty)
                    without (coverage/read-written value)
                    preview (when page (try (cover page 1) (catch #?(:clj Exception :cljs :default) _ nil)))
                    how     (when mode (some-> (rows-of mode) ffirst str))]
                (cond-> {"depth"  {"label"  "follow links"
                                   "gadget" (m/gadget "option-pane"
                                                      :options (vec (for [[v text] coverage/depths] {"value" v "text" text}))
                                                      :value "1"
                                                      :live (when as (live-name as :depth)))}
                         "gadget" (m/gadget "share-coverage"
                                            :root page
                                            :preview preview
                                            :summary (if preview (coverage/summary preview without) "")
                                            :value (coverage/written without)
                                            :live (when as (live-name as :value)))}
                  (:live mode) (assoc "follows" (:live mode))
                  (and how (not= "viewer" how)) (assoc "hidden" true))))
   :html (fn [{:strs [depth gadget follows hidden]} _ _ _]
           (let [{:strs [root preview summary value live]} gadget
                 chosen (get-in depth ["gadget" "value"])
                 dlive  (get-in depth ["gadget" "live"])]
             (str "<div class=\"share-coverage\" data-share-coverage"
                  (when root (str " data-root=\"" (esc root) "\""))
                  (when follows (str " data-follows-mode=\"" (esc follows) "\""))
                  (when preview (str " data-preview=\"" (attr-json preview) "\""))
                  (when hidden " hidden") ">"
                  ;; the pages left out, as written: what the script keeps up to date and a reader takes
                  "<input type=\"hidden\" class=\"share-coverage-value\"" (when live (str " data-live=\"" (esc live) "\""))
                  " value=\"" (esc value) "\" />"
                  "<div class=\"share-row\"><label>" (esc (get depth "label")) " "
                  "<select class=\"share-depth\"" (when dlive (str " data-live=\"" (esc dlive) "\"")) ">"
                  (apply str (for [{v "value" text "text"} (get-in depth ["gadget" "options"])]
                               (str "<option value=\"" (esc v) "\"" (when (= v chosen) " selected") ">" (esc text) "</option>")))
                  "</select></label>"
                  "<span class=\"mono share-summary\">" (esc summary) "</span></div>"
                  "<div class=\"share-coverage-drawing\">" (coverage/drawing preview (coverage/read-written value)) "</div>"
                  "</div>")))})
