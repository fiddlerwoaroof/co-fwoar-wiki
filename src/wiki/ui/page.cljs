(ns wiki.ui.page
  "What a script adds to a page drawn by components (ui/page.edn): the behaviour
  of the viewer's page — the rail, the notes in the margin, annotating — ported
  from the hand-written viewer (viewer/app.js), which it must match exactly
  (test/ui/e2e.mjs holds both to the same checks).

  Nothing here draws a page. The components draw it, on the server; this
  attaches to what they drew, in three ways:

    commands    a gadget names its command (data-command; a double click's,
                data-double-command) and the command loop runs it. The effects
                that only move what is on the screen are done here: `fold!`,
                `scroll-to!`, `focus-note!`, `show-mark!`, `edit-note!`,
                `trash-note!`.
    behaviours  an invisible component leaves a mark naming what it asks for,
                and the script looks for the mark: scroll-observer,
                note-placement, annotate-selection. Without the mark, nothing
                here acts — a page the hand-written viewer drew is left to it.
    live data   a behaviour may be a data source whose rows are made here (the
                heading being read, as the page scrolls): it publishes them
                under the name its mark carries, and whatever a component drew
                to follow that name (data-follows, rows with data-key) is
                marked.

  The one thing drawn here is what a reader has just made — a note filed, a
  note edited — and that is drawn by the component's own code (wiki.ui/
  draw-component) and the program's own Markdown engine."
  (:require [clojure.string :as str]
            [wiki.markdown.wiki :as markdown]
            [co.fwoar.moldable.ui :as ui]
            [co.fwoar.moldable.dom :as dom :refer [$ $$ esc]]
            [co.fwoar.moldable.live :refer [apply-folds! observe-scroll!]]
            [wiki.ui.math :as math]))

(defn- asked
  "The mark an invisible component left for a behaviour, or nil."
  [behaviour]
  ($ (str "[data-behaviour=\"" behaviour "\"]")))

(defn- soon
  "f, run at most once a frame however often it is asked for."
  [f]
  (let [waiting (atom false)]
    (fn [& _]
      (when-not @waiting
        (reset! waiting true)
        (js/requestAnimationFrame (fn [] (reset! waiting false) (f)))))))

(defn- page-y "Where an element's top is in the page." [el]
  (+ (.-top (.getBoundingClientRect el)) (.-scrollY js/window)))

(defn- flash! [el]
  (.remove (.-classList el) "flash")
  (.getBoundingClientRect el) ; the animation starts again only once the class is seen gone
  (.add (.-classList el) "flash"))

(defn- post!
  "POST JSON -> a promise of [ok? answer], the answer a map with string keys."
  [url body]
  (-> (js/fetch url #js {:method "POST"
                         :headers #js {"Content-Type" "application/json"}
                         :body (js/JSON.stringify (clj->js body))})
      (.then (fn [res]
               (-> (.json res)
                   (.catch (fn [_] #js {}))
                   (.then (fn [out] [(.-ok res) (js->clj out)])))))))

;; ---------------------------------------------------------------------- notes

(defn- mark-of [id] ($ (str "#article mark.ann[data-ann=\"" (js/CSS.escape id) "\"]")))
(defn- card-of [id] ($ (str "#margin-notes .ann-card[data-ann=\"" (js/CSS.escape id) "\"]")))

(defn place-notes!
  "note-placement: each card level with its mark, or just under the card before
  it; the margin made as tall as its cards."
  []
  (when (asked "note-placement")
    (when-let [margin ($ "#margin-notes")]
      (let [cards (array-seq (.-children margin))]
        (if (empty? cards)
          (set! (.. margin -style -minHeight) "")
          (let [top0   (page-y ($ "#article"))
                bottom (reduce (fn [prev card]
                                 (let [m   (some-> (dom/data card "ann") mark-of)
                                       ;; a card with no mark stacks in order
                                       top (max (if m (- (page-y m) top0) 0) prev)]
                                   (.setProperty (.-style card) "--top" (str top "px"))
                                   (+ top (.-offsetHeight card) 14)))
                               0 cards)]
            (set! (.. margin -style -minHeight) (str bottom "px"))))))))

(defn- clear-active! []
  (doseq [m ($$ js/document "#article mark.ann.active")] (dom/class! m "active" false)))

(defn focus-note!
  "Bring a note to attention: its mark active and flashed, its card flashed (it
  sits behind the rail: the flash is what makes it findable), its row of the
  index the active one."
  [id]
  (let [m (mark-of id) card (card-of id)]
    (clear-active!)
    (doseq [a ($$ ($ "#ann-index") "a")] (dom/class! a "active" (= id (dom/data a "ann"))))
    (when m (dom/class! m "active" true) (flash! m))
    (when card (flash! card))
    (when-let [el (or m card)] (.scrollIntoView el #js {:behavior "smooth" :block "center"}))))

(defn show-mark!
  "From a note's card: its mark the active one, flashed, brought into view."
  [id]
  (let [m (mark-of id) card (card-of id)]
    (when (and m card (not (.contains (.-classList card) "editing")))
      (clear-active!)
      (dom/class! m "active" true)
      (flash! m)
      (.scrollIntoView m #js {:behavior "smooth" :block "center"}))))

(defn note-html
  "A piece of Markdown drawn in the browser — a note, an answer as it streams —
  its wikilinks as the viewer's links."
  [text]
  (if (str/blank? text)
    ""
    (markdown/html
     (markdown/parse text)
     {:wikilink (fn [target label]
                  (str "<a class=\"wl" (when-not (js-invoke js/NS "exists" target) " missing") "\" href=\""
                       (esc (js-invoke js/NS "href" target)) "\">"
                       (esc (if (seq label) label (js-invoke js/NS "label" target))) "</a>"))})))

(defn- rebuild-index!
  "The rail's note index, drawn again from the cards there are — by the
  component that drew it."
  []
  (when-let [idx ($ "#ann-index")]
    (let [cards (vec ($$ ($ "#margin-notes") ".ann-card[data-ann]"))
          rows  (vec (for [card cards :let [id (dom/data card "ann")]]
                       [id
                        (if (.contains (.-classList card) "highlight") "highlight" "annotation")
                        (str/trim (or (some-> (mark-of id) .-textContent) ""))
                        ;; a note whose quote is not found on the page
                        (nil? (mark-of id))]))
          ;; a row with no marked text says its note
          note  (fn [ref]
                  {:text (str/trim (or (some-> (card-of (subs ref 4)) ($ ".ann-note") .-textContent) ""))})]
      (dom/html! idx (ui/draw-component :note-index
                                        {:source (ui/rows-source :notes ["id" "kind" "text" "orphan"] rows)}
                                        {:page note}))
      (set! (.-hidden idx) (empty? rows))
      (apply-folds!))))

(defn- element [tag class]
  (doto (.createElement js/document tag) (-> .-className (set! class))))

(defn edit-note!
  "Open a note's card for editing where it is: its text as written in a box
  that grows with it (a hidden copy of the text gives the card its height; the
  box lies over it), the drawn note kept under it for `discard`."
  [id]
  (when-let [card (card-of id)]
    (when-not ($ card "textarea")
      (let [raw     (or (dom/data card "source") "")
            label   ($ card ".ann-label span")
            before  (.-textContent label)
            note    ($ card ".ann-note")
            wrap    (element "div" "ann-edit-wrap")
            sizer   (element "div" "ann-edit-sizer")
            area    (element "textarea" "ann-edit-text")
            actions (element "div" "ann-actions")
            sync    (fn [& _]
                      ;; the last line counts once it has something on it
                      (set! (.-textContent sizer) (str (.-value area) "​\n"))
                      (place-notes!))
            restore (fn []
                      (dom/class! card "editing" false)
                      (.remove wrap)
                      (.remove actions)
                      (dom/class! note "ann-edit-hidden" false)
                      (dom/text! label before)
                      (place-notes!))]
        (dom/class! card "editing" true)
        (dom/text! label "editing annotation")
        (dom/class! note "ann-edit-hidden" true)
        (.append wrap sizer area)
        (dom/html! actions "<button class=\"ann-edit-cancel\">discard</button>\n     <button class=\"ann-edit-save\">file it</button>")
        (.append card wrap actions)
        (set! (.-value area) raw)
        (dom/on! area "input" sync)
        (sync)
        (.focus area)
        (.setSelectionRange area (count (.-value area)) (count (.-value area)))
        (dom/on! ($ actions ".ann-edit-cancel") "click"
                 (fn [ev] (.stopPropagation ev) (restore)))
        (dom/on! ($ actions ".ann-edit-save") "click"
                 (fn [ev]
                   (.stopPropagation ev)
                   (let [edited (str/trim (.-value area))]
                     (when (seq edited)
                       (-> (post! "/api/edit-annotation" {:id id :note edited})
                           (.then (fn [[ok? out]]
                                    (if ok?
                                      (do (dom/data! card "source" edited)
                                          (dom/html! note (note-html edited))
                                          (math/typeset! note)
                                          (restore)
                                          (rebuild-index!))
                                      (js/alert (or (get out "error") "edit failed"))))))))))))))

(defn trash-note!
  "Move a note to trash/ and load the page again. (The command that issues it
  asks first: its :confirm.)"
  [id]
  (-> (post! "/api/trash-annotation" {:id id})
      (.then (fn [[ok? out]]
               (if ok?
                 (.reload js/location)
                 (js/alert (or (get out "error") "trash failed")))))))

(defn- add-card!
  "The card of a note just filed, drawn by the component that draws the
  others and put among them in the order of the marks."
  [id kind text note]
  (let [margin ($ "#margin-notes")
        html   (ui/draw-component :margin-notes
                                  {:source (ui/rows-source :notes ["id" "kind" "text"] [[id kind text]])}
                                  {:page (fn [_] {:html (note-html note) :source note})})
        card   (.-firstElementChild (.-content (doto (.createElement js/document "template") (dom/html! html))))
        order  (distinct (map #(dom/data % "ann") ($$ js/document "#article mark.ann")))
        after  (some card-of (rest (drop-while #(not= id %) order)))]
    (if after (.insertBefore margin card after) (.append margin card))
    (math/typeset! card)))

;; ----------------------------------------------------------------- annotating

(defonce ^:private pending (atom nil)) ; {:text :range :kind}: what was selected, kept — the selection is gone by the time it is filed

(defn- coarse? [] (.-matches (.matchMedia js/window "(pointer: coarse)")))

(defn- on-selection
  "annotate-selection: text selected in the article raises the toolbar — above
  it, or under it on a touch screen, where the system's own menu is above."
  []
  (let [panel ($ "#ann-panel") toolbar ($ "#sel-toolbar")]
    (when (and (asked "annotate-selection") panel toolbar (.-hidden panel))
      (js/setTimeout
       (fn []
         (let [sel  (.getSelection js/window)
               text (if sel (str/trim (.toString sel)) "")
               in?  (and sel (pos? (.-rangeCount sel))
                         (.contains ($ "#article") (.-commonAncestorContainer (.getRangeAt sel 0))))]
           (if (or (str/blank? text) (not in?))
             (set! (.-hidden toolbar) true)
             (let [range (.getRangeAt sel 0)
                   rect  (.getBoundingClientRect range)]
               (set! (.. toolbar -style -top)
                     (str (if (coarse?)
                            (+ (.-scrollY js/window) (.-bottom rect) 12)
                            (- (+ (.-scrollY js/window) (.-top rect)) 40))
                          "px"))
               (set! (.. toolbar -style -left)
                     (str (+ (.-scrollX js/window) (.-left rect) (/ (.-width rect) 2)) "px"))
               (reset! pending {:text text :range (.cloneRange range)})
               (set! (.-hidden toolbar) false)))))
       0))))

(defn- open-panel! [kind]
  (when-let [{:keys [text]} @pending]
    (swap! pending assoc :kind kind)
    (set! (.-hidden ($ "#sel-toolbar")) true)
    (dom/text! ($ "#ann-quote") (str "“" (if (> (count text) 140) (str (subs text 0 140) "…") text) "”"))
    (let [area ($ "#ann-text")]
      (set! (.-value area) "")
      (set! (.-placeholder area)
            (if (= "highlight" kind) "optional note (markdown + wikilinks ok)…" "margin note (markdown + wikilinks ok)…"))
      (dom/text! ($ "#ann-save") (if (= "highlight" kind) "highlight it" "file it"))
      (set! (.-hidden ($ "#ann-panel")) false)
      (.focus area))))

(defn- file-note!
  "File what the panel holds, and show it in place: the mark where the text
  was selected, its card, its row."
  []
  (let [note (str/trim (.-value ($ "#ann-text")))
        {:keys [text range kind]} @pending
        page (some-> (asked "annotate-selection") (dom/data "page"))]
    (when (and @pending page (or (seq note) (= "highlight" kind)))
      (let [article    ($ "#article")
            occurrence (js/countOccurrenceForSelection article text range)]
        (-> (post! "/api/annotate" {:page page :text text :note note :occurrence occurrence :kind kind})
            (.then
             (fn [[ok? out]]
               (if-not ok?
                 (dom/text! ($ "#ann-quote") (str "⚠ " (or (get out "error") "annotation failed")))
                 (let [id   (get out "id")
                       kind (get out "kind")
                       path (str "annotations/" id ".md")]
                   (set! (.-hidden ($ "#ann-panel")) true)
                   ;; what the viewer knows there is: the catalog and the texts at hand
                   (unchecked-set (-> js/state (unchecked-get "idx") (unchecked-get "docs")) path
                                  (clj->js {:title (subs (or (not-empty (first (str/split note #"\n"))) id) 0
                                                         (min 60 (count (or (not-empty (first (str/split note #"\n"))) id))))
                                            :pages [page] :kind kind
                                            ;; a page annotated by quotation: its anchor
                                            :anchors (if (some-> js/state (unchecked-get "current") (unchecked-get "ns")
                                                                 (unchecked-get "standoff"))
                                                       [{:page page :quote text :occurrence occurrence}]
                                                       [])}))
                   (.set (unchecked-get js/state "texts") path (if (seq note) note "\n"))
                   (reset! pending nil)
                   (if-not (js/anchorQuote article id text occurrence)
                     (.reload js/location) ; the mark could not be placed here
                     (do (add-card! id kind text note)
                         (place-notes!)
                         (rebuild-index!)
                         (when (str/starts-with? (.-hash js/location) "#ann:")
                           (focus-note! (js/decodeURIComponent (subs (.-hash js/location) 5)))))))))))))))

;; ------------------------------------------------------------- search results

(defn facet!
  "Of a search's results, show only those of one kind (\"\": all of them): `at`
  is the button, among the others of its bar."
  [at kind]
  (when-let [bar (dom/closest at ".g-facets")]
    (doseq [b ($$ bar "button")] (dom/class! b "active" (= b at)))
    (doseq [card ($$ (.-parentElement bar) ".result-card")]
      (set! (.-hidden card) (boolean (and (seq kind) (not= kind (dom/data card "facet"))))))))

;; ------------------------------------------------------------------ attaching

(defn- rebuild-toc!
  "The rail's heading index, made from the headings the script has just drawn
  (a federated page's are known only then) — by the component that draws it.
  Each heading is given an id, as the viewer gives them: its text in lower case
  with hyphens, numbered where it repeats."
  []
  (let [toc      ($ "#toc")
        headings ($$ ($ "#article") "h2, h3")
        used     (atom #{})
        rows     (vec (for [h headings]
                        (let [given (.-id h)
                              id    (if (or (str/blank? given) (contains? @used given))
                                      (let [base (-> (str/lower-case (.-textContent h))
                                                     (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-|-$" ""))
                                            base (if (str/blank? base) "section" base)]
                                        (first (remove @used (cons base (map #(str base "-" %) (iterate inc 2))))))
                                      given)]
                          (set! (.-id h) id)
                          (swap! used conj id)
                          [(if (= "H3" (.-tagName h)) 3 2) id (str/trim (.-textContent h))])))
        observer (asked "scroll-observer")]
    (when toc
      (dom/html! toc (ui/draw-component :contents
                                        {:source  (ui/rows-source :sections ["level" "id" "text"] rows)
                                         :follows {:live (some-> observer (dom/data "live"))}}
                                        {}))
      (set! (.-hidden toc) (< (count rows) 2))
      ;; what watches the scroll is told which headings there now are
      (when observer (dom/data! observer "ids" (str/join " " (map second rows))))
      (apply-folds!)
      (observe-scroll!))))

(defn- hydrate-wikitext!
  "A federated page arrives with its wikitext undrawn: draw it (the viewer's
  wtf_wikipedia, in the browser), mark in it the notes anchored to the page,
  put their cards in the order of the marks — those whose quote is not there
  first, and saying so — and make the heading index. -> a promise."
  [box]
  (let [text    (or (some-> ($ box ".wikitext-source") .-textContent) "")
        anchors (vec (for [a ($$ box ".standoff-anchor")]
                       {:id (dom/data a "ann") :quote (.-textContent a)
                        :occurrence (js/parseInt (or (dom/data a "occurrence") "1") 10)}))
        article ($ "#article")
        margin  ($ "#margin-notes")]
    (-> (js/renderWikitext text (dom/data box "ns") (dom/data box "slug"))
        (.then
         (fn [html]
           (when (.-isConnected box) ; still this page
             (set! (.-outerHTML box) html)
             (let [orphans (vec (distinct (for [{:keys [id quote occurrence]} anchors
                                                :when (not (js/anchorQuote article id quote occurrence))]
                                            id)))
                   marked  (distinct (map #(dom/data % "ann") ($$ article "mark.ann")))]
               (doseq [id orphans]
                 (some-> (card-of id) ($ ".ann-label span") (dom/text! "⚠ quote not found on this page")))
               (doseq [id (concat orphans (remove (set orphans) marked))]
                 (when-let [card (card-of id)] (.append margin card)))
               (rebuild-index!)
               (rebuild-toc!)
               (place-notes!)
               (when (str/starts-with? (.-hash js/location) "#ann:")
                 (focus-note! (js/decodeURIComponent (subs (.-hash js/location) 5))))
               (js/scrollToLocationHash))))))))

(defn behave!
  "Attach to a page just put in place what its marks ask for."
  []
  (doseq [box ($$ js/document "[data-hydrate=\"wikitext\"]")]
    (.removeAttribute box "data-hydrate")
    (hydrate-wikitext! box))
  (apply-folds!)
  (place-notes!)
  (observe-scroll!)
  ;; a graph that came drawn is made one that can be dragged (graph.js)
  (doseq [box ($$ js/document "[data-hydrate=\"graph\"]")]
    (.removeAttribute box "data-hydrate")
    (dom/hydrate-view! box {:src "" :inputs [] :view "graph"} nil))
  (when (and (asked "note-placement") (str/starts-with? (.-hash js/location) "#ann:"))
    (focus-note! (js/decodeURIComponent (subs (.-hash js/location) 5)))))

(defonce ^{:doc "Set by co.fwoar.moldable.client: (fn [command at]) runs a command of the table."}
  run-command (atom nil))

(defn- gadget-at
  "The gadget a click on `target` is for, among the shell's places a page's
  components fill — or nil: a link, a button or a box inside a gadget is its
  own."
  [target attr]
  (when-let [gadget (dom/closest target (str "[" attr "]"))]
    (when (dom/closest gadget "#toc, #ann-index, #margin-notes, #article .g-facets, #article .ask-actions, #article .ask-refine")
      (let [inner (dom/closest target "a[href], button, textarea, input, select")]
        (when (or (nil? inner) (= inner gadget) (not (.contains gadget inner)))
          gadget)))))

(defn- issue! [ev gadget attr]
  (.preventDefault ev)
  (.stopPropagation ev)
  (when-let [run @run-command]
    (run (js->clj (js/JSON.parse (.getAttribute gadget attr))) gadget)))

(defonce ^{:doc "The listeners, installed once; each acts only where a page's marks ask for it."}
  listeners
  (let [place (soon place-notes!)
        rest  (atom nil)]
    (.addEventListener js/window "resize" (fn [_] (place-notes!)))
    ;; the article's entrance animation holds its blocks low until it ends
    (.addEventListener js/document "animationend"
                       (fn [ev] (when (dom/closest (.-target ev) "#article") (place))))
    (.addEventListener js/document "mouseup" (fn [_] (on-selection)))
    ;; a touch screen has no mouse-up after a selection is made or adjusted: the
    ;; selection itself is watched, once it rests
    (.addEventListener js/document "selectionchange"
                       (fn [_]
                         (when (coarse?)
                           (js/clearTimeout @rest)
                           (reset! rest (js/setTimeout on-selection 350)))))
    ;; in the capture phase: these clicks are this script's, before the
    ;; hand-written viewer's own handlers for the same elements
    (.addEventListener
     js/document "click"
     (fn [ev]
       (let [target (.-target ev)]
         ;; a gadget of the shell's own (the top bar's buttons, the sidebar's) issues
         ;; its command whatever is showing
         (when-let [gadget (some-> (dom/closest target "[data-command]")
                                   (as-> g (when (dom/closest g "#doc-actions, .stacks > .search-modes, .stacks > .catalog-toggle") g)))]
           (issue! ev gadget "data-command"))
         (when ($ "#page-behaviours [data-behaviour]")
           (cond
             ;; the toolbar and the panel
             (and (asked "annotate-selection") (dom/closest target "#sel-toolbar, #ann-panel"))
             (cond
               (dom/closest target "#ann-btn")       (do (.stopPropagation ev) (open-panel! "annotation"))
               (dom/closest target "#highlight-btn") (do (.stopPropagation ev) (open-panel! "highlight"))
               (dom/closest target "#ann-cancel")    (do (.stopPropagation ev) (set! (.-hidden ($ "#ann-panel")) true))
               (dom/closest target "#ann-save")      (do (.stopPropagation ev) (file-note!)))

             ;; a mark: its card is brought to attention
             (and (asked "note-placement") (dom/closest target "#article mark.ann[data-ann]"))
             (let [m (dom/closest target "#article mark.ann[data-ann]")
                   id (dom/data m "ann")]
               (when (= m (mark-of id))
                 (when-let [card (card-of id)]
                   (.stopPropagation ev)
                   (flash! card)
                   (.scrollIntoView card #js {:behavior "smooth" :block "nearest"}))))

             :else
             (when-let [gadget (gadget-at target "data-command")]
               (issue! ev gadget "data-command"))))))
     true)
    ;; a gadget that is typed in: its text is the last argument of the command it
    ;; names — as it is typed (data-typing-command, once the typing rests), and
    ;; when Enter is pressed (data-enter-command)
    (let [resting (atom nil)
          issue-text! (fn [gadget attr]
                        (when-let [run @run-command]
                          (run (conj (js->clj (js/JSON.parse (.getAttribute gadget attr)))
                                     {"value" (.-value gadget)})
                               gadget)))]
      (.addEventListener
       js/document "input"
       (fn [ev]
         (when-let [gadget (some-> (.-target ev) (dom/closest "[data-typing-command]"))]
           (js/clearTimeout @resting)
           (reset! resting (js/setTimeout #(issue-text! gadget "data-typing-command") 130)))))
      (.addEventListener
       js/document "keydown"
       (fn [ev]
         (when (= "Enter" (.-key ev))
           (when-let [gadget (some-> (.-target ev) (dom/closest "[data-enter-command]"))]
             (when (seq (str/trim (.-value gadget)))
               (.preventDefault ev)
               (js/clearTimeout @resting) ; what was being typed is not also looked for
               (.blur gadget)
               (issue-text! gadget "data-enter-command")))))))
    (.addEventListener
     js/document "dblclick"
     (fn [ev]
       (when ($ "#page-behaviours [data-behaviour]")
         (when-let [gadget (gadget-at (.-target ev) "data-double-command")]
           (issue! ev gadget "data-double-command"))))
     true)
    true))
