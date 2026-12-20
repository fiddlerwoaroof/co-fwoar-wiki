(ns wiki.ui.preview
  "A link's card and a footnote's, shown by the commands a :hover translator runs
  (facts#3dd5fc81): the page view's table (ui/page.edn) says a page's link or a note's
  reference shows its card when the mouse rests on it, and nothing else does — a view
  whose links are its data has no such translator, so no card. When to show is the
  command loop's (co.fwoar.moldable.client, the :hover gesture); this namespace has
  the card: what it shows, where, and when it goes.

  A page's card is what the view ui/preview.edn draws of the page (its kind, category
  and date, its title, its summary, its opening) — the one a native port shows —
  asked of the server, or in a share drawn in the browser from what the share serves
  (the host's :ui-page). A footnote's is the note's own text, from the page's notes,
  without its back-link: nothing is asked.

  Dismissal is belt and braces, because a card that outlives its link is the classic
  failure: one card element, ever; every asynchronous step is checked against a
  generation, so a slow answer for a link the pointer has left never shows; leaving
  the link hides after a short grace, which coming into the card cancels (its links
  can be followed, its text scrolled); a watchdog checks, from the last place the
  pointer was, that it is still over the link or the card, on every move, every
  scroll and while the card is up — a link drawn away under a still pointer, a page
  scrolled under it; and it hides on Escape, a press outside the card, the window's
  losing the pointer or the focus, the tab hidden, a resize, and whenever a view is
  drawn (`hide!`, the shell's)."
  (:require [co.fwoar.moldable.dom :as dom :refer [$ esc]]))

(def ^:private hide-ms "The grace to travel from the link to the card." 220)

(defonce ^:private st
  (atom {:card nil :link nil :gen 0 :hide 0 :poll 0 :x -1 :y -1}))

(defonce ^:private previews (atom {})) ; ref -> a promise of the card's HTML, or of nil

(defn link-preview
  "The card of the page `ref` -> a promise of its HTML, or of nil where the view has
  no card to show (a page whose text is not at hand). Kept, until something is
  written."
  [ref]
  (or (get @previews ref)
      (let [card (-> (dom/ui-page "preview" {"page" ref})
                     (.then (fn [ui]
                              (let [box (doto (.createElement js/document "div") (dom/html! (str (get ui "html"))))]
                                (when ($ box ".lp-title")
                                  (some-> (.-firstElementChild box) .-innerHTML))))))]
        (swap! previews assoc ref card)
        (.catch card (fn [_] (swap! previews dissoc ref) nil))
        card)))
(unchecked-set js/window "linkPreview" link-preview)

(defn forget!
  "Something was written: the cards kept are asked for again."
  []
  (reset! previews {}))

(defn- over?
  "Is the last place the pointer was over `el` (or in it)?"
  [el]
  (let [{:keys [x y]} @st]
    (boolean (and el (.-isConnected el) (>= x 0)
                  (when-let [hit (.elementFromPoint js/document x y)]
                    (or (= hit el) (.contains el hit)))))))

(defn- shown? [] (some-> (:card @st) .-hidden not))

(defn- over-link-or-card? []
  (or (over? (:link @st)) (and (shown?) (over? (:card @st)))))

(defn hide!
  "Put the card away, and forget what it was for."
  []
  (let [{:keys [card hide poll]} @st]
    (js/clearTimeout hide)
    (js/clearInterval poll)
    (swap! st #(-> % (update :gen inc) (assoc :link nil)))
    (when card
      (set! (.-hidden card) true)
      (.remove (.-classList card) "lp-in"))))

(defn- hide-soon! []
  (js/clearTimeout (:hide @st))
  (swap! st assoc :hide (js/setTimeout #(when-not (over-link-or-card?) (hide!)) hide-ms)))

(defn- watchdog
  "The pointer moved, the page scrolled, or time passed while a card is up: if the
  pointer is over neither the link nor the card, it goes. One whose link was drawn
  away goes at once, wherever the pointer is: what it was for is gone."
  []
  (let [{:keys [link]} @st]
    (when (or link (shown?))
      (cond
        (and link (not (.-isConnected link))) (hide!)
        (not (over-link-or-card?))            (if (shown?) (hide-soon!) (hide!))))))

(defn- card []
  (or (:card @st)
      (let [c (.createElement js/document "div")]
        (set! (.-className c) "lp-card")
        (set! (.-hidden c) true)
        (.setAttribute c "role" "tooltip")
        (.addEventListener c "mouseenter" #(js/clearTimeout (:hide @st)))
        (.addEventListener c "mouseleave" #(hide-soon!))
        (.appendChild (.-body js/document) c)
        (swap! st assoc :card c)
        c)))

(defn- place!
  "Beside its link: below it where there is room, else above; in the page's
  coordinates, so the card scrolls with its link."
  [c el]
  (let [r     (.getBoundingClientRect el)
        vw    (.-clientWidth (.-documentElement js/document))
        vh    (.-innerHeight js/window)
        w     (min 420 (- vw 24))
        style (.-style c)]
    (set! (.-width style) (str w "px"))
    (set! (.-maxHeight style) "")
    (let [h     (min (.-scrollHeight c) 360)
          below (- vh (.-bottom r))
          top   (if (or (>= below (+ h 12)) (>= below (.-top r))) (+ (.-bottom r) 8) (- (.-top r) 8 h))
          left  (max 12 (min (.-left r) (- vw w 12)))]
      (set! (.-top style) (str (+ (max 8 top) (.-scrollY js/window)) "px"))
      (set! (.-left style) (str (+ left (.-scrollX js/window)) "px"))
      (set! (.-maxHeight style) "360px"))))

(defn- reveal! [c el html]
  (dom/html! c (str html "<div class=\"lp-fade\" aria-hidden=\"true\"></div>"))
  (set! (.-hidden c) false)
  (.remove (.-classList c) "lp-in")
  (place! c el)
  (.-offsetWidth c)
  (.add (.-classList c) "lp-in")
  ;; while it is up, checked now and then too: what is under a still pointer can be
  ;; drawn again, and then no event comes
  (js/clearInterval (:poll @st))
  (swap! st assoc :poll (js/setInterval watchdog 400)))

(defn- begin!
  "A card is wanted for `el`: what was showing goes, and the generation it is
  shown under."
  [el]
  (js/clearTimeout (:hide @st))
  (swap! st #(-> % (update :gen inc) (assoc :link el)))
  (:gen @st))

(defn- here?
  "Does `el` link to the address being shown (a page's link to itself)?"
  [el]
  (when-let [href (and (= "A" (.-tagName el)) (.getAttribute el "href"))]
    (= (.-pathname (js/URL. href (.-href js/location))) (.-pathname js/location))))

(defn page-card!
  "Show the card of the page `ref` beside `el`, the presentation the pointer rests on."
  [ref el]
  (when (and el (seq ref) (not (here? el)))
    (let [gen (begin! el)]
      (-> (link-preview ref)
          (.then (fn [html]
                   ;; nothing to show; or the pointer has moved on, or the link was drawn away
                   (when (and html (= gen (:gen @st)) (.-isConnected el) (over? el))
                     (reveal! (card) el html))))
          (.catch (fn [_] nil))))))

(defn note-card!
  "Show beside `el` (a note's reference) the note's own text, from the page's notes
  — without its back-link or its ids."
  [el]
  (let [a  (if (dom/matches? el "a[data-footnote-ref]") el ($ el "a[data-footnote-ref]"))
        id (some-> a (.getAttribute "href") (subs 1) js/decodeURIComponent)
        li (some-> id (->> (.getElementById js/document)))]
    (when (and li (.closest li ".footnotes") (over? el))
      (begin! el)
      (let [body (.cloneNode li true)]
        (doseq [x (.querySelectorAll body "[data-footnote-backref]")] (.remove x))
        (doseq [x (.querySelectorAll body "[id]")] (.removeAttribute x "id"))
        (reveal! (card) el
                 (str "<div class=\"lp-meta mono\">note " (esc (.trim (.-textContent a))) "</div>"
                      "<div class=\"lp-body lp-note\">" (.-innerHTML body) "</div>"))))))

;; What the pointer and the window do, heard once: where the pointer is (a mouse's;
;; a finger never has a card), and what puts a card away.
(defonce heard
  (let [doc js/document
        mouse? (fn [ev] (or (not (.-pointerType ev)) (= "mouse" (.-pointerType ev))))]
    (.addEventListener doc "pointermove"
                       (fn [ev] (when (mouse? ev) (swap! st assoc :x (.-clientX ev) :y (.-clientY ev)) (watchdog)))
                       #js {:passive true})
    (.addEventListener doc "pointerout"
                       (fn [ev]
                         (when-let [link (and (mouse? ev) (:link @st))]
                           (when (and (.contains link (.-target ev)) (not (.contains link (.-relatedTarget ev))))
                             (if (shown?) (hide-soon!) (hide!))))))
    (.addEventListener js/window "scroll" watchdog #js {:passive true :capture true})
    (.addEventListener doc "pointerdown"
                       (fn [ev] (when-not (some-> (:card @st) (.contains (.-target ev))) (hide!)))
                       true)
    (.addEventListener doc "keydown" (fn [ev] (when (= "Escape" (.-key ev)) (hide!))))
    ;; the pointer left the window altogether
    (.addEventListener doc "mouseout" (fn [ev] (when-not (.-relatedTarget ev) (swap! st assoc :x -1 :y -1) (hide!))))
    (.addEventListener js/window "blur" hide!)
    (.addEventListener js/window "popstate" hide!)
    (.addEventListener doc "visibilitychange" #(when (.-hidden doc) (hide!)))
    (.addEventListener js/window "resize" hide!)
    true))
