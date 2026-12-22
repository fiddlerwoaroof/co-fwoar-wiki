;; see the docstring
(ns wiki.coverage
  "What a share link would cover, shaped and drawn: the pages within a number of
  links of the page shared, as a graph laid out in columns by distance and, under
  it, the same pages as a checklist. A page left out takes with it the pages that
  were reachable only through it.

  `preview` is what the server works out (wiki.share/preview; POST
  /api/share-preview): {\"root\" ref \"depth\" n \"nodes\" [{\"ref\" \"title\"
  \"depth\"} ...] \"edges\" [[from to] ...]}. `without` is the set of refs left out.

  Portable, and of whole numbers and halves only, so the server (the first
  drawing, in the sheet that asks for the command share-page's values) and the
  browser (wiki.ui.share: each drawing after a page is left out or the depth
  changes) draw the same thing."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.ui :as m :refer [attr-json esc]]))

(def draw-max "Beyond this many pages the graph is unreadable; the list remains." 250)

(def depths
  "How far a share may follow links, as the menu offers it: [value label]."
  [["0" "0 — just this page"] ["1" "1 step"] ["2" "2 steps"] ["3" "3 steps"]])

(defn written
  "A set of pages as written: a ref a line, in order."
  [refs]
  (str/join "\n" (sort (distinct (remove str/blank? (map str refs))))))

(defn read-written
  "The pages a text names, a ref a line -> a set."
  [text]
  (set (remove str/blank? (map str/trim (str/split (str text) #"\n")))))

(defn- raw? [ref] (str/starts-with? (str ref) "raw:"))

(defn shared
  "The pages still in: reachable from the root within the depth, never through a
  page left out -> {ref distance}. As wiki.share/closure has it, a raw file reached
  is a citation (the preview's only edges to raw files are to those that are text):
  nothing is reached through it, and those the last pages reached cite come with
  them, one step further (facts#4742a609)."
  [{:strs [root depth edges]} without]
  (let [without (set without)
        links   (reduce (fn [m [a b]] (update m a (fnil conj []) b)) {} edges)
        step    (fn [out frontier d keep?]
                  (reduce (fn [[out found] b]
                            (if (or (contains? out b) (contains? without b) (not (keep? b)))
                              [out found]
                              [(assoc out b d) (conj found b)]))
                          [out []]
                          (mapcat #(get links % []) (remove #(and (not= root %) (raw? %)) frontier))))]
    (if-not root
      {}
      (loop [out {root 0}, frontier [root], d 1]
        (cond
          (empty? frontier) out
          (> d (or depth 0)) (first (step out frontier d raw?))
          :else (let [[out found] (step out frontier d any?)]
                  (recur out found (inc d))))))))

(defn states
  "Each page of the preview as \"in\", \"out\" (left out) or \"dropped\" (no longer
  reachable) -> {ref state}."
  [preview without]
  (let [in      (shared preview without)
        without (set without)]
    (into {} (for [{:strs [ref]} (get preview "nodes")]
               [ref (cond (contains? in ref) "in" (contains? without ref) "out" :else "dropped")]))))

(defn line
  "How many pages are in, left out and no longer reachable, in a line."
  [preview without]
  (let [nodes   (get preview "nodes")
        known   (set (map #(get % "ref") nodes))
        in      (count (shared preview without))
        left    (count (filter known (set without)))
        dropped (- (count nodes) in left)]
    (str in " page" (when (not= 1 in) "s") " shared"
         (when (pos? left) (str " · " left " left out"))
         (when (pos? dropped) (str " · " dropped " no longer reachable")))))

(defn summary
  "That line, and where there is something to prune, how (in a browser: a click)."
  [preview without]
  (str (line preview without)
       (when (> (count (get preview "nodes")) 1) " · click a page to leave it out")))

(defn- by-title [nodes]
  (sort-by (fn [{:strs [title ref]}] [(str/lower-case (str title)) (str title) (str ref)]) nodes))

(defn- half
  "Half of a whole number, as written: 7 -> \"3.5\", -4 -> \"-2\"."
  [n]
  (let [a (if (neg? n) (- n) n)]
    (str (when (neg? n) "-") (quot a 2) (when (odd? a) ".5"))))

(defn- toggle
  "The command a page's node or row issues: it is left out, or put back."
  [ref]
  (str " data-command=\"" (attr-json ["share-leave-out" {"value" ref}]) "\""))

(defn- graph
  "The graph: a column for each distance from the page, left to right. Within a
  column pages are ordered by where the pages linking to them sit in the column
  before, so links cross less; rows are evenly spaced, so labels never overlap."
  [{:strs [root nodes edges]} state]
  (let [max-depth (reduce max 0 (map #(get % "depth") nodes))
        width     720
        row       15
        step      (quot (- width 230) (max 1 max-depth)) ; room for the last labels
        depth-of  (into {} (map (juxt #(get % "ref") #(get % "depth"))) nodes)
        parents   (reduce (fn [m [a b]] (update m b (fnil conj []) a)) {} edges)
        ;; ref -> [x, twice its y]
        placed    (loop [d 0, at {}, rows {}]
                    (if (> d max-depth)
                      at
                      (let [col    (filter #(= d (get % "depth")) nodes)
                            weight (fn [{:strs [ref]}]
                                     (let [ps (keep #(when (= (dec d) (depth-of %)) (rows %)) (parents ref))]
                                       (if (seq ps) (/ (double (reduce + ps)) (count ps)) 0.0)))
                            col    (sort-by (fn [{:strs [title ref] :as n}]
                                              [(weight n) (str/lower-case (str title)) (str title) (str ref)])
                                            col)
                            n      (count col)]
                        (recur (inc d)
                               (into at (map-indexed (fn [k {:strs [ref]}]
                                                       [ref [(+ 16 (* d step)) (* row (- (* 2 k) (dec n)))]])
                                                     col))
                               (into rows (map-indexed (fn [k {:strs [ref]}] [ref k]) col))))))
        ys        (map second (vals placed))
        top       (- (reduce min 0 ys) 28)
        height    (+ (- (reduce max 0 ys) top) 28)]
    (str "<svg viewBox=\"0 " (half top) " " width " " (half height) "\" class=\"share-svg\">"
         (apply str (for [[a b] edges
                          :let [[x1 y1] (placed a) [x2 y2] (placed b)]
                          :when (and x1 x2)]
                      (str "<line x1=\"" x1 "\" y1=\"" (half y1) "\" x2=\"" x2 "\" y2=\"" (half y2) "\""
                           " class=\"share-edge" (when-not (and (= "in" (state a)) (= "in" (state b))) " off") "\""
                           " data-a=\"" (esc a) "\" data-b=\"" (esc b) "\"></line>")))
         (apply str (for [{:strs [ref title]} nodes
                          :let [[x y] (placed ref) root? (= ref root) title (str title)]]
                      (str "<g transform=\"translate(" x "," (half y) ")\""
                           " class=\"share-node " (state ref) (when root? " root") "\""
                           (when-not root? (toggle ref)) ">"
                           "<circle r=\"" (if root? "8" "5.5") "\"></circle>"
                           "<title>" (esc title) "</title>"
                           "<text x=\"10\" y=\"4\">" (esc (if (> (count title) 30) (str (subs title 0 28) "…") title)) "</text>"
                           "</g>")))
         "</svg>")))

(defn- checklist
  "The same pages as a list, by distance from the page; those beyond the depth are
  the raw files the last pages cite, headed so (facts#4742a609)."
  [{:strs [root nodes depth]} state]
  (let [max-depth (reduce max 0 (map #(get % "depth") nodes))]
    (apply str
           (for [d (range (inc max-depth))
                 :let [group (by-title (filter #(= d (get % "depth")) nodes))]
                 :when (seq group)]
             (str "<div class=\"share-list-head mono\">"
                  (cond (zero? d)            "this page"
                        (> d (or depth 0))   (str "cited · " (count group))
                        :else                (str d " step" (when (> d 1) "s") " away · " (count group)))
                  "</div>"
                  (apply str (for [{:strs [ref title]} group
                                   :let [root? (= ref root)]]
                               (str "<label class=\"share-item " (state ref) "\" title=\"" (esc ref) "\">"
                                    "<input type=\"checkbox\"" (when root? " disabled") (when (= "in" (state ref)) " checked")
                                    (when-not root? (toggle ref)) " /> <span>" (esc (str title)) "</span></label>"))))))))

(defn drawing
  "What a share would cover, drawn: the graph (left out where there is only the
  page itself, and said to be too large to draw past `draw-max` pages) and the
  checklist. `preview` nil: nothing is known yet."
  [preview without]
  (let [nodes (get preview "nodes")
        state (states preview without)
        n     (count nodes)]
    (str "<div class=\"share-graph\"" (when (< n 2) " hidden") ">"
         (cond (< n 2) ""
               (> n draw-max) (str "<p class=\"share-hint\">" n " pages is too many to draw — prune from the list below, or follow fewer links.</p>")
               :else (graph preview state))
         "</div>"
         "<div class=\"share-list\">" (checklist preview state) "</div>")))
