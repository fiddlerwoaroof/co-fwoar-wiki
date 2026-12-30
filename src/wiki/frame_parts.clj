(ns wiki.frame-parts
  "Slots a list makes, and what frame is part of what (ticket:38742847, facts#d80f909a,
  facts#b20e2eed): the pure half of the frame harness's dynamic slots and sub-frames.

  **A template** is a slot of a stereotype that says :slot/each, the slots whose items it is
  made for, and is no sub-frame's. Once those are filled a world has, in its place, one slot
  for each item, `<template>:<key>`. The key is the item's own name (`item-key`), not its
  place, so that a list filled again in another order, or with an item more, leaves the
  slots of the others as they are. **What slots there are is computed from the fills**
  (`layout`), never stored: the same fills lay out the same slots, in a run, a resume, a
  retry or the judge's reading.

    an outline     `outline` [{heading, covers, sources}]
    its levels     `expand`, each [outline expand], depth 2: `expand:history` is made for
                   the topic History, and `expand:history.origins` for an item it gives
    its leaves     `text`, each [outline expand]: an item that `expand` divided gives way
                   to the items under it, so there is one slot for each leaf, in the
                   outline's order

  `layout` answers the stereotype with its templates replaced by the slots they make, so
  that whatever reads a world's slots — its agenda, what is mandatory, the judge — reads
  them so; the stereotype itself (what is rendered, versioned and pinned) is its `base`."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.db :as d]))

(defn base
  "The stereotype a laid-out one (`layout`) was made of; any other, itself."
  [st]
  (or (::base (meta st)) st))

(defn template?
  "Is `slot` one that makes slots of a world, never asked itself?"
  [slot]
  (boolean (and (seq (get slot "each")) (nil? (get slot "frame")) (nil? (get slot "made_from")))))

(defn program-run?
  "Is `slot` filled by the harness and not asked of the model: by a sub-frame, or by a
  program function?"
  [slot]
  (boolean (or (get slot "frame") (get slot "computed"))))

(defn plain?
  "Has `st` no slot that is made, delegated or computed?"
  [st]
  (not-any? #(or (seq (get % "each")) (program-run? %)) (get (base st) "slots")))

;; ------------------------------------------------------------------ items and keys

(defn- slug [s]
  (let [t (-> (str s) str/lower-case (str/replace #"[^\p{L}\p{N}]+" "-") (str/replace #"^-+|-+$" ""))
        t (subs t 0 (min 60 (count t)))]
    (if (= "" t) "item" (str/replace t #"-+$" ""))))

(defn item-key
  "What an item is called, as part of a slot's name: its ref, heading, name, title, id or
  question, else its text."
  [item]
  (slug (if (map? item)
          (or (some #(let [v (get item %)] (when-not (str/blank? (str v)) v)) ["ref" "heading" "name" "title" "id" "question"])
              "item")
          item)))

(defn items
  "A fill's value as the items a template is made for."
  [v]
  (cond (sequential? v) (vec v)
        (or (nil? v) (and (string? v) (str/blank? v))) []
        :else [v]))

(defn keyed
  "The items of a fill -> [[key item n]], n from 1; a key met before is numbered on."
  [v]
  (loop [[it & more :as left] (items v) n 1 seen {} out []]
    (if (empty? left)
      out
      (let [k (item-key it) c (inc (get seen k 0))]
        (recur more (inc n) (assoc seen k c) (conj out [(if (= 1 c) k (str k "-" c)) it n]))))))

(defn takes?
  "Is `slot` made for `item`, by its \"only\"?"
  [slot item]
  (every? (fn [[f v]] (contains? (set (if (sequential? v) v [v])) (get item f))) (get slot "only")))

;; ------------------------------------------------------------------ the layout

(defn- done-slots [rec]
  (into (set (map #(get % "slot") (get rec "fills"))) (map #(get % "slot") (get rec "open"))))

(defn- under? [path other] (and (< (count path) (count other)) (= path (subvec other 0 (count path)))))

(defn- in-order [entries]
  (sort-by (fn [e] (str/join "." (map #(format "%04d" %) (:pos e)))) entries))

(defn made
  "The slots each template of `st` makes by a world's record `rec`: {template {:ready?
  whether every slot it is made for is done with, :complete? whether every slot it makes
  is besides, :made [{:name :path :item :source :n}]}}, those in the outline's order.
  :source and :n say which item of which slot each is made for."
  [st rec]
  (let [slots (into (array-map) (map (juxt #(get % "name") identity)) (get (base st) "slots"))
        fills (into {} (map (juxt #(get % "slot") #(get % "value"))) (get rec "fills"))
        done  (done-slots rec)
        memo  (atom {})
        below (fn [{:keys [name path pos]}]
                (for [[k it n] (keyed (get fills name))]
                  {:path (conj path k) :pos (conj pos n) :item it :source name :n n}))]
    (letfn [(of [t above]
              (or (@memo t)
                  (let [r (work t above)] (swap! memo assoc t r) r)))
            (named [t es]
              ;; (an item of one list called as one of another is numbered on)
              (loop [[e & more] es seen {} out []]
                (if (nil? e)
                  out
                  (let [n (str t ":" (str/join "." (:path e))) c (inc (get seen n 0))]
                    (recur more (assoc seen n c) (conj out (assoc e :name (if (= 1 c) n (str n "-" c)))))))))
            (work [t above]
              (let [slot  (slots t)
                    self? (some #{t} (get slot "each"))
                    srcs  (remove #(or (= t %) (contains? above %)) (get slot "each"))
                    infos (for [s srcs]
                            (if (some-> (slots s) template?)
                              (let [i (of s (conj above t))]
                                {:done? (:complete? i) :entries (mapcat below (:made i))})
                              {:done? (contains? done s) :entries (below {:name s :path [] :pos []})}))
                    ready? (every? :done? infos)
                    all    (mapcat :entries infos)
                    leaves (remove (fn [e] (some #(under? (:path e) (:path %)) all)) all)
                    depth  (if self? (or (get slot "depth") 1) Long/MAX_VALUE)
                    fit    (fn [es] (named t (filter #(and (<= (count (:path %)) depth) (takes? slot (:item %))) es)))
                    made   (when ready?
                             (loop [level (fit leaves) out []]
                               (if (empty? level)
                                 (vec (in-order out))
                                 (recur (when self? (fit (mapcat below level))) (into out level)))))]
                {:ready? ready? :made (vec made)
                 :complete? (and ready? (every? #(contains? done (:name %)) made))}))]
      (into (array-map) (for [[n s] slots :when (template? s)] [n (of n #{})])))))

(defn layout
  "The stereotype `st` as a world whose record is `rec` has it: each template replaced by
  the slots it makes (each the template's map under its own name, with \"made_from\",
  \"item\", \"source\"), or left as it is (\"waits\") until the slots it is made for are
  done with. \"after\" names the slots made where it named their template. `st` itself
  where it has no template."
  [st rec]
  (let [st (base st)]
    (if (not-any? template? (get st "slots"))
      st
      (let [m     (made st rec)
            names (fn [n] (if-let [{:keys [ready? made]} (m n)]
                            (if ready? (map :name made) [n])
                            [n]))
            after (fn [slot] (distinct (concat (get slot "after") (get slot "each"))))
            one   (fn [slot]
                    (let [n (get slot "name") {:keys [ready? made] :as t} (m n)]
                      (cond
                        (nil? t) [(let [a (after slot)] (cond-> slot (seq a) (assoc "after" (vec (mapcat names a)))))]
                        (not ready?) [(assoc slot "waits" true)]
                        :else
                        (for [{nm :name :keys [item source] k :n} made]
                          (-> (dissoc slot "each" "depth" "only")
                              (assoc "name" nm "made_from" n "item" item "source" [source k]
                                     "after" (vec (distinct (concat (mapcat names (remove #{n} (after slot)))
                                                                    (when (str/starts-with? source (str n ":")) [source]))))))))))]
        (with-meta (assoc st "slots" (vec (mapcat one (get st "slots")))) {::base st})))))

;; ------------------------------------------------------------------ what is part of what

(defn within
  "The world's frame `w` (an entity) and those it is a part of, upward: the frame whose slot
  it fills (:frame/fills), and so on -> [eid]."
  [db w]
  (loop [w w out []]
    (if (or (nil? w) (some #{w} out))
      out
      (recur (d/q '[:find ?p . :in $ ?w :where [?w :frame/fills ?s] [?s :slot/of ?p]] db w) (conj out w)))))

(defn parts
  "The refs of the frames that fill the slots of the frame `ref` in `db`, those retired
  left out -> [[slot-name part-ref]]."
  [db ref]
  (vec (sort (d/q '[:find ?n ?r :in $ ?w
                    :where [?f :node/ref ?w] [?s :slot/of ?f] [?s :slot/name ?n] [?p :frame/fills ?s] [?p :node/ref ?r]
                    (not [?p :frame/retired true])]
                  db ref))))
