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
            [wiki.namespaces :as nss]
            [co.fwoar.moldable.ui :as ui]
            [co.fwoar.moldable.client :as client]
            [co.fwoar.moldable.dom :as dom :refer [$ $$ esc]]
            [co.fwoar.moldable.live :refer [apply-folds! observe-scroll!]]
            [co.fwoar.moldable.outbox :as outbox]
            [wiki.write-effects]
            [wiki.ui.math :as math]))

(defn- asked
  "The mark an invisible component left for a behaviour, or nil."
  [behaviour]
  ($ (str "[data-behaviour=\"" behaviour "\"]")))

(defn- soon
  "f, run at most once a frame however often it is asked for — in flight
  (`client/busy!`) from when it is asked for to when it has run."
  [f]
  (let [waiting (atom false)]
    (fn [& _]
      (when-not @waiting
        (reset! waiting true)
        (client/busy!
         (js/Promise.
          (fn [resolve]
            (js/requestAnimationFrame
             (fn [] (reset! waiting false) (try (f) (finally (resolve nil))))))))))))

(defn- animating!
  "What the page is animating that will end (an article's entrance, a flash) is
  in flight till it has (`client/busy!`): the notes are placed once it is over."
  []
  (doseq [^js a (.getAnimations js/document)
          ;; (one paused, or with no end, would never say it had ended)
          :when (and (= "running" (.-playState a))
                     (js/isFinite (.-endTime (.getComputedTiming (.-effect a)))))]
    (client/busy! (.-finished a))))

(defn- page-y "Where an element's top is in the page." [el]
  (+ (.-top (.getBoundingClientRect el)) (.-scrollY js/window)))

(defn- flash! [el]
  (.remove (.-classList el) "flash")
  (.getBoundingClientRect el) ; the animation starts again only once the class is seen gone
  (.add (.-classList el) "flash"))

(defn- post!
  "POST JSON to a route that writes (a note, a passage marked) -> a promise of [ok?
  answer], the answer a map with string keys. Written, it is the reader's own write
  (`dom/wrote!`: what its rebuild brings is drawn, not noted — facts#fb0046ce)."
  [url body]
  (-> (js/fetch url #js {:method "POST"
                         :headers #js {"Content-Type" "application/json"}
                         :body (js/JSON.stringify (clj->js body))})
      (.then (fn [res]
               (when (.-ok res) (dom/wrote!))
               (-> (.json res)
                   (.catch (fn [_] #js {}))
                   (.then (fn [out] [(.-ok res) (js->clj out)])))))))

(defn- write!
  "`post!`, of an effect that writes (its arguments plain): the route and the body are
  the request the effect asks of the server (wiki.write-effects), said once for every
  side — with `over`, what only the page knows of it, in the body's place for it."
  ([effect] (write! effect nil))
  ([effect over]
   (let [{:strs [route body]} (outbox/request effect)]
     (post! (str "/api/" route) (merge body over)))))

;; ------------------------------------------------------------------- telling

(defn tell!
  "Say something to the reader in a sheet over the page — a write the server
  refused, what a save warned of — where the browser's own alert() once did:
  `title`, and `text` (a string, or one for each paragraph). `at` is the element
  it is about, if there is one. The sheet only shows: it is closed, not answered."
  ([title text] (tell! title text nil))
  ([title text at]
   (-> (client/ask! {:title title
                     :html (apply str (for [line (if (string? text) [text] text)]
                                        (str "<p class=\"ui-notice\">" (esc line) "</p>")))
                     :describing? true}
                    at)
       (.catch (fn [_] nil))) ; closed: nothing waits on it
   nil))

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
  "A piece of Markdown drawn in the browser, its wikilinks as the viewer's links: a
  note, or — already parsed — an answer as it streams (`answer-html`)."
  [text]
  (if (and (string? text) (str/blank? text))
    ""
    (markdown/html
     (if (string? text) (markdown/parse text) text)
     {:wikilink (fn [target label]
                  (str "<a class=\"wl" (when-not (js-invoke js/NS "exists" target) " missing") "\" href=\""
                       (esc (js-invoke js/NS "href" target)) "\">"
                       (esc (if (seq label) label (js-invoke js/NS "label" target))) "</a>"))})))

(defn answer-html
  "An answer drawn in the browser as it streams: a text that is no page, read as the
  server reads one (wiki.markdown.wiki/text-dialect)."
  [text]
  (if (str/blank? text) "" (note-html (markdown/parse-text text))))

(defn- browser-namespaces []
  (some-> (when (exists? js/NS) js/NS)
          (unchecked-get "registry")
          not-empty
          (js->clj :keywordize-keys true)))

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
      (when-not (dom/drawn? idx) (dom/remember! idx))
      (binding [nss/*namespaces* (browser-namespaces)]
        (dom/draw! idx (ui/draw-component :note-index
                                         {:source (ui/rows-source :notes ["id" "kind" "text" "orphan"] rows)}
                                         {:page note})))
      (set! (.-hidden idx) (empty? rows))
      (apply-folds!))))

(defn- element [tag class]
  (doto (.createElement js/document tag) (-> .-className (set! class))))

(defonce ^:private editing (atom {})) ; note id -> (fn []) that closes the editor its card holds

(declare rewrite-note-as!)

(defn rewrite-note!
  "What the command note-rewrite does (its effect, rewrite-note): the note's new
  text is sent, and where its card is on the page it is drawn there again — the
  editor it was written in closed, the index made again — without the page being
  loaded again. -> a promise of true where the note is not on the page (whoever
  asked draws what it shows again), false otherwise; a refusal is said in a sheet."
  [id text]
  (let [here? (contains? @editing id)
        ;; (written in the card's own box: as it was trimmed there, and nothing filed
        ;; while the box is empty)
        text  (if here? (str/trim (str text)) text)]
    (if (and here? (str/blank? text))
      (js/Promise.resolve false)
      (rewrite-note-as! id text))))

(defn- rewrite-note-as!
  [id text]
  (-> (write! ["rewrite-note" id text])
      (.then (fn [[ok? out]]
               (let [card (card-of id)]
                 (cond
                   (not ok?) (do (tell! "Rewrite this note" (or (get out "error") "edit failed") card) false)
                   (nil? card) true
                   :else (let [note ($ card ".ann-note")]
                           (dom/data! card "source" text)
                           (dom/html! note (note-html text))
                           (math/typeset! note)
                           (if-let [close (get @editing id)] (close) (place-notes!))
                           (rebuild-index!)
                           false)))))))

(defn edit-note!
  "Open a note's card for editing where it is: its text as written in a box
  that grows with it (a hidden copy of the text gives the card its height; the
  box lies over it), the drawn note kept under it for `discard`. While it is open
  the card is the view that accepts the command note-rewrite in place
  (`data-accepts`): the box holds the text (`data-live`), `file it` is the gadget
  that accepts it (`data-accept-command`: the framework reads the box and runs
  the command, which asks in no sheet), and `discard` a gadget naming
  note-edit-discard. Nothing here listens for either."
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
                      (swap! editing dissoc id)
                      (.removeAttribute card "data-accepts")
                      (dom/class! card "editing" false)
                      (.remove wrap)
                      (.remove actions)
                      (dom/class! note "ann-edit-hidden" false)
                      (dom/text! label before)
                      (place-notes!))]
        (swap! editing assoc id restore)
        (dom/class! card "editing" true)
        (.setAttribute card "data-accepts" "")
        (.setAttribute area "data-live" "text")
        (dom/text! label "editing annotation")
        (dom/class! note "ann-edit-hidden" true)
        (.append wrap sizer area)
        (dom/html! actions (str "<button class=\"ann-edit-cancel\" data-command=\""
                                (esc (js/JSON.stringify (clj->js ["note-edit-discard" id])))
                                "\">discard</button>\n     <button class=\"ann-edit-save\" data-accept-command=\""
                                (esc (js/JSON.stringify (clj->js ["note-rewrite" id])))
                                "\">file it</button>"))
        (.append card wrap actions)
        (set! (.-value area) raw)
        (dom/on! area "input" sync)
        (sync)
        (.focus area)
        (.setSelectionRange area (count (.-value area)) (count (.-value area)))))))

(defn leave-note!
  "What the command note-edit-discard does (its effect): the note being edited
  where it is is left as it was — its editor closed, the drawn note shown again."
  [id]
  (when-let [close (get @editing id)] (close)))

(defn trash-note!
  "Move a note to trash/ and load the page again. (The command that issues it
  asks first: its :confirm.) -> a promise of its end, so the command is in
  flight till the page is being loaded again."
  [id]
  (-> (write! ["trash-and-reload" id])
      (.then (fn [[ok? out]]
               (if ok?
                 (.reload js/location)
                 (tell! "Move a note to the trash" (or (get out "error") "trash failed") (card-of id)))))))

(defn- add-card!
  "The card of a note just filed, drawn by the component that draws the
  others and put among them in the order of the marks."
  [id kind text note]
  (let [margin ($ "#margin-notes")
        html   (binding [nss/*namespaces* (browser-namespaces)]
                 (ui/draw-component :margin-notes
                                    {:source (ui/rows-source :notes ["id" "kind" "text"] [[id kind text]])}
                                    {:page (fn [_] {:html (note-html note) :source note})}))
        card   (.-firstElementChild (.-content (doto (.createElement js/document "template") (dom/html! html))))
        order  (distinct (map #(dom/data % "ann") ($$ js/document "#article mark.ann")))
        after  (some card-of (rest (drop-while #(not= id %) order)))]
    (if after (.insertBefore margin card after) (.append margin card))
    (math/typeset! card)))

;; ----------------------------------------------------------------- annotating

(defonce ^:private pending (atom nil)) ; {:text :range :kind}: what was selected, kept — the selection is gone by the time it is filed

(defn- coarse? [] (.-matches (.matchMedia js/window "(pointer: coarse)")))

(defn- raise-toolbar!
  "The selection's toolbar raised over what is selected in the article, or put
  away where nothing there is."
  [toolbar]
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

(defn- on-selection
  "annotate-selection: text selected in the article raises the toolbar — above
  it, or under it on a touch screen, where the system's own menu is above —
  once the selection has been made (a moment after the event). In flight
  (`client/busy!`) till then."
  []
  (let [panel ($ "#ann-panel") toolbar ($ "#sel-toolbar")]
    (when (and (asked "annotate-selection") panel toolbar (.-hidden panel))
      (client/busy!
       (js/Promise.
        (fn [resolve]
          (js/setTimeout (fn [] (try (raise-toolbar! toolbar) (finally (resolve nil)))) 0)))))))

(defn open-panel!
  "What the command note-panel does (its effect; the selection toolbar's two
  buttons name it): the panel a note on what is selected is written in, for an
  annotation or a highlight (`kind`). The panel is the view that accepts the
  command in place: *file it* is given the command — annotate, or highlight —
  with the page and the passage selected, and the framework reads the note from
  the panel's box when it is pressed (`data-accept-command`)."
  [kind]
  (when-let [{:keys [text]} @pending]
    (let [page (some-> (asked "annotate-selection") (dom/data "page"))
          save ($ "#ann-save")
          area ($ "#ann-text")]
      (swap! pending assoc :kind kind :page page)
      (set! (.-hidden ($ "#sel-toolbar")) true)
      (dom/text! ($ "#ann-quote") (str "“" (if (> (count text) 140) (str (subs text 0 140) "…") text) "”"))
      (set! (.-value area) "")
      (set! (.-placeholder area)
            (if (= "highlight" kind) "optional note (markdown + wikilinks ok)…" "margin note (markdown + wikilinks ok)…"))
      (dom/text! save (if (= "highlight" kind) "highlight it" "file it"))
      (if page
        (.setAttribute save "data-accept-command"
                       (js/JSON.stringify (clj->js [(if (= "highlight" kind) "highlight" "annotate") page {"value" text}])))
        (.removeAttribute save "data-accept-command"))
      (set! (.-hidden ($ "#ann-panel")) false)
      (.focus area))))

(defn close-panel!
  "What the command note-panel-close does (its effect): the panel put away."
  []
  (when-let [panel ($ "#ann-panel")] (set! (.-hidden panel) true)))

(defn file-passage!
  "What the commands annotate and highlight do (their effects): a passage of a
  page is marked, with a note or as a highlight (`kind`).

  Where the passage is what was selected in the page being read, the selection
  says what the command's arguments cannot — which occurrence of the words it is
  — and what is filed is shown in place: the mark where the text was selected,
  its card, its row. A refusal is said in the panel. (There an annotation needs a
  note: with none in the panel nothing is filed, and the panel stays.)

  Otherwise (the command run from somewhere else: a passage typed in its sheet)
  the server finds the first occurrence, and `elsewhere` — (fn []) -> whether the
  state changed, or a promise of it — shows what there now is; a refusal is said
  in a sheet. -> a promise of whether the state changed."
  [page text note kind elsewhere]
  (let [article ($ "#article")
        sel     (let [p @pending]
                  (when (and p (= text (:text p)) (= page (:page p)) (= kind (:kind p))
                             (= page (some-> (asked "annotate-selection") (dom/data "page"))))
                    p))
        note    (if sel (str/trim (str note)) (str note))
        occurrence (if sel (js/countOccurrenceForSelection article text (:range sel)) 1)]
   (if (and sel (not= "highlight" kind) (str/blank? note))
    (js/Promise.resolve false)
    ;; (which occurrence of the words was selected is the selection's to say)
    (-> (write! [(if (= "highlight" kind) "highlight" "annotate") page text note] {"occurrence" occurrence})
        (.then
         (fn [[ok? out]]
           (cond
             (and (not ok?) sel)
             (do (dom/text! ($ "#ann-quote") (str "⚠ " (or (get out "error") "annotation failed"))) false)

             (not ok?)
             (do (tell! (if (= "highlight" kind) "Highlight a passage" "Annotate a passage")
                        (or (get out "error") "annotation failed"))
                 false)

             (nil? sel) (elsewhere)

             :else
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
                       (focus-note! (js/decodeURIComponent (subs (.-hash js/location) 5))))))
               false))))))))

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

(defonce ^{:doc "Set by wiki.ui.shell: (fn [box eid ev]) runs a graph node click through the command loop."}
  node-click (atom nil))

(defn- interactive!
  "What the server drew of a query in `box` made interactive (co.fwoar.moldable.force:
  a graph dragged, a table sorted by its headings), a click on a node handed to the
  command loop; a graph's simulation is stopped when `owner` is evicted."
  [owner box what]
  (some-> (dom/hydrate-view! box what (fn [eid ev] (when-let [f @node-click] (f owner eid ev))))
          (.then (fn [^js sim] (when (and sim (.-stop sim)) (dom/on-evict! owner (fn [] (.stop sim))))))))

(defn hydrate-blocks!
  "A page's ```datalog blocks, which arrive drawn (wiki.views/block): each made
  interactive once. `ref` is the page's: a block whose query takes `?page` is
  sorted again over it."
  [art ref]
  (doseq [b ($$ art ".dl-block:not(.ui-view)")
          :let [out ($ b ".dl-out")]
          :when (and out (not (dom/data b "hydrated")))]
    (dom/data! b "hydrated" "1")
    (interactive! b out {:src (dom/data b "q") :inputs [] :view (dom/data b "view")
                         :opts {:height 380 :page ref}})))

(defn behave!
  "Attach to a page just put in place what its marks ask for."
  []
  (apply-folds!)
  (place-notes!)
  (observe-scroll!)
  ;; a graph that came drawn is made one that can be dragged (co.fwoar.moldable.force)
  (doseq [box ($$ js/document "[data-hydrate=\"graph\"]")]
    (.removeAttribute box "data-hydrate")
    (interactive! box box {:src "" :inputs [] :view "graph"}))
  (when (and (asked "note-placement") (str/starts-with? (.-hash js/location) "#ann:"))
    (focus-note! (js/decodeURIComponent (subs (.-hash js/location) 5))))
  (animating!))

(defonce ^{:doc "The listeners, installed once; each acts only where a page's behaviours ask for it.
  Generic gadget and presentation events belong to the single root listener on `#shell`
  (`co.fwoar.moldable.client/hear!`); only `note-placement` and `annotate-selection`
  page-specific behaviours stay here."}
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
    ;; in the capture phase: clicking an annotation mark, where note-placement is
    ;; active on the page (the selection's toolbar and panel are gadgets: the one
    ;; command loop hears them)
    (.addEventListener
     js/document "click"
     (fn [ev]
       (let [target     (.-target ev)
             unmodified (not (or (.-altKey ev) (.-metaKey ev) (.-ctrlKey ev) (.-shiftKey ev)
                                 (not= 0 (.-button ev)) (some? (:accepting @client/rt))))]
         (when ($ "#page-behaviours [data-behaviour]")
           (cond
             ;; a mark: its card is brought to attention
             (and unmodified (asked "note-placement") (dom/closest target "#article mark.ann[data-ann]"))
             (let [m  (dom/closest target "#article mark.ann[data-ann]")
                   id (dom/data m "ann")]
               (when (= m (mark-of id))
                 (when-let [card (card-of id)]
                   (.stopPropagation ev)
                   (flash! card)
                   (.scrollIntoView card #js {:behavior "smooth" :block "nearest"}))))))))
     true)
    true))
