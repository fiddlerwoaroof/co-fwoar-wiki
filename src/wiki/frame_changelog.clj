(ns wiki.frame-changelog
  "A stereotype's changelog (ticket:9fc5c1ac; the spec's changelog entities, 4.7, and what
  an upgrade reads, VER-4): the difference between two readings of a frame — two
  `wiki.frame/frame-map`s — slot by slot. **Computed from the two readings, never stored
  beside them**: it is cheap, and a stored copy would go stale.

  What is compared is whatever keys the readings have, so an attribute added to a slot or
  a frame (its validators, say) is diffed without a change here. A reading is through the
  frame rules, so what a frame inherits is compared too: a change to a prototype shows on
  every sub-stereotype, and `attribute` says which frame of the chain it came from.

  Pure functions of plain data (no JVM call): portable, should the browser want it."
  (:require [clojure.string :as str]))

(def ^:private frame-skip
  "A frame map's keys that are not what it says: where it was read from and how."
  #{"id" "ref" "changed_in" "pin" "slots" "then"})

(def ^:private slot-skip
  "A slot map's keys that are not fields: its name, and where its filler comes from (said
  beside the change of the filler instead)."
  #{"name" "from"})

(defn- fields
  "The keys of `old` and `new` whose values differ, but `skip`'s, sorted ->
  [{\"field\" k \"old\" a \"new\" b}] (an absent side left out)."
  [old new skip]
  (vec (for [k (sort (distinct (concat (keys old) (keys new))))
             :when (not (skip k))
             :let [a (get old k) b (get new k)]
             :when (not= a b)]
         (cond-> {"field" k} (some? a) (assoc "old" a) (some? b) (assoc "new" b)))))

(defn- slot-fields
  "How slot `a` became slot `b`, field by field; a filler's change says where each side's
  came from (\"old_from\", \"new_from\": the frame it is inherited from, absent where it is
  the frame's own), and a filler that stayed but now comes from elsewhere is a change of
  \"from\"."
  [a b]
  (let [fs     (fields a b slot-skip)
        filler #{"default" "value"}
        fs     (mapv (fn [f]
                       (if (filler (get f "field"))
                         (cond-> f
                           (get a "from") (assoc "old_from" (get a "from"))
                           (get b "from") (assoc "new_from" (get b "from")))
                         f))
                     fs)]
    (if (and (not-any? #(filler (get % "field")) fs) (not= (get a "from") (get b "from")))
      (conj fs (cond-> {"field" "from"} (get a "from") (assoc "old" (get a "from")) (get b "from") (assoc "new" (get b "from"))))
      fs)))

(defn- slot-names [fr] (map #(get % "name") (get fr "slots")))

(def ^:private link-fields
  "What a difference pointer or refinement link says (`wiki.frame/frame-map`'s \"differs\"
  and \"refines\"): its label, its condition, its rank, and the frame it is the own of."
  ["why" "when" "rank" "from"])

(defn links-change
  "How a frame's difference pointers or refinement links changed, by the stereotype each
  leads to -> {\"added\" [link] \"removed\" [link] \"changed\" [{\"to\" \"changes\"
  [{\"field\" \"old\" \"new\"}]}]}, a field one of `link-fields`."
  [old new]
  (let [by  (fn [ls] (into (sorted-map) (for [l (when (sequential? ls) ls) :when (map? l)] [(get l "to") l])))
        o   (by old)
        n   (by new)]
    {"added"   (vec (for [[k l] n :when (not (contains? o k))] l))
     "removed" (vec (for [[k l] o :when (not (contains? n k))] l))
     "changed" (vec (for [[k l] n
                          :let [a (o k)]
                          :when a
                          :let [fs (vec (for [f link-fields
                                              :let [x (get a f) y (get l f)]
                                              :when (not= x y)]
                                          (cond-> {"field" f} (some? x) (assoc "old" x) (some? y) (assoc "new" y))))]
                          :when (seq fs)]
                      {"to" k "changes" fs}))}))

(def ^:private link-keys "A frame map's keys that hold links." #{"differs" "refines"})

(defn changelog
  "The difference between two readings of a frame, `old` and `new` (either may be nil:
  the frame was not there) ->
  {\"frame\"   [{\"field\" \"old\" \"new\"}]            what the frame says changed (of its
                                                   pointers and links, \"links\": `links-change`)
   \"added\"   [slot map]                            slots `new` has and `old` has not
   \"removed\" [slot map]                            slots `old` has and `new` has not
   \"changed\" [{\"name\" n \"changes\" [{\"field\" \"old\" \"new\" (\"old_from\" \"new_from\")}]}]
   \"count\"   the number of changes}
  Slots are in `new`'s order (a removed one in `old`'s)."
  [old new]
  (let [by-name (fn [fr] (into {} (map (juxt #(get % "name") identity)) (get fr "slots")))
        os      (by-name old)
        ns'     (by-name new)
        ;; a change of the pointers or links says which were added, removed and changed
        frame   (mapv (fn [f] (if (link-keys (get f "field"))
                                (assoc f "links" (links-change (get f "old") (get f "new")))
                                f))
                      (fields old new frame-skip))
        added   (vec (for [n (slot-names new) :when (not (contains? os n))] (ns' n)))
        removed (vec (for [n (slot-names old) :when (not (contains? ns' n))] (os n)))
        changed (vec (for [n (slot-names new)
                           :let [a (os n)]
                           :when a
                           :let [fs (slot-fields a (ns' n))]
                           :when (seq fs)]
                       {"name" n "changes" fs}))]
    {"frame" frame "added" added "removed" removed "changed" changed
     "count" (+ (count frame) (count added) (count removed) (reduce + 0 (map #(count (get % "changes")) changed)))}))

(defn- same-change? [f g]
  (= (select-keys f ["field" "old" "new"]) (select-keys g ["field" "old" "new"])))

(defn attribute
  "A frame's changelog `log`, each change marked with the frame of its chain it came from
  (\"origin\"): the farthest of `ancestors` — [[ref changelog]], its prototypes' changelogs
  over the same two moments, nearest first — whose own changelog shows the same change;
  else `ref`, the frame's own."
  [log ref ancestors]
  (let [origin (fn [shows?] (or (last (keep (fn [[r l]] (when (shows? l) r)) ancestors)) ref))
        slot-of (fn [l n] (some #(when (= n (get % "name")) %) (get l "changed")))]
    (-> log
        (update "frame" (fn [fs] (mapv (fn [f] (assoc f "origin" (origin (fn [l] (some #(same-change? f %) (get l "frame")))))) fs)))
        (update "added" (fn [ss] (mapv (fn [s] (assoc s "origin" (origin (fn [l] (some #(= (get s "name") (get % "name")) (get l "added")))))) ss)))
        (update "removed" (fn [ss] (mapv (fn [s] (assoc s "origin" (origin (fn [l] (some #(= (get s "name") (get % "name")) (get l "removed")))))) ss)))
        (update "changed"
                (fn [cs]
                  (mapv (fn [{n "name" :as c}]
                          (update c "changes"
                                  (fn [fs] (mapv (fn [f] (assoc f "origin" (origin (fn [l] (some #(same-change? f %) (get (slot-of l n) "changes")))))) fs))))
                        cs))))))

;; ------------------------------------------------------------------ as text

(defn- shown [v]
  (cond (nil? v) "(none)"
        (string? v) (let [one (str/replace v #"\s+" " ")]
                      (str "“" (if (> (count one) 160) (str (subs one 0 157) "…") one) "”"))
        :else (pr-str v)))

(defn- from-note [ref origin]
  (when (and origin (not= origin ref)) (str " — from " origin)))

(defn- validator-change
  "How a slot's or frame's validators changed, as a person reads it: by name, added,
  removed and changed, each with its grade (what each checks is the stereotype's to show)."
  [old new]
  (let [by   (fn [vs] (into (sorted-map) (for [v (when (sequential? vs) vs) :when (map? v)] [(get v "name") v])))
        o    (by old)
        n    (by new)
        name (fn [v] (str (get v "name") " (" (get v "grade") (when-let [w (get v "when")] (str ", " w)) ")"))
        part (fn [label vs] (when (seq vs) (str label " " (str/join ", " (map name vs)))))]
    (str/join "; " (remove nil? [(part "added" (for [[k v] n :when (not (contains? o k))] v))
                                 (part "removed" (for [[k v] o :when (not (contains? n k))] v))
                                 (part "changed" (for [[k v] n :when (and (contains? o k) (not= v (o k)))] v))]))))

(defn- link-text
  "How a frame's pointers or links changed (`links-change`), as a person reads it."
  [{:strs [added removed changed]}]
  (let [one  (fn [l] (str (get l "to") " (" (shown (get l "why"))
                          (when (get l "when") ", when its condition holds")
                          (when-let [r (get l "rank")] (str ", rank " r))
                          (when-let [f (get l "from")] (str ", of " f)) ")"))
        part (fn [label xs f] (when (seq xs) (str label " " (str/join "; " (map f xs)))))]
    (str/join "; " (remove nil? [(part "added" added one)
                                 (part "removed" removed one)
                                 (part "changed" changed
                                       (fn [{:strs [to changes]}]
                                         (str to ": " (str/join ", " (for [{:strs [field old new]} changes]
                                                                       (str field " " (shown old) " → " (shown new)))))))]))))

(defn- change-line [ref {:strs [field old new old_from new_from origin links]}]
  (cond
    links
    (str "- `" field "` (" (if (= "differs" field) "difference pointers" "refinement links") "): "
         (link-text links) (from-note ref origin) "\n")
    (and (= "validators" field) (every? #(or (nil? %) (and (sequential? %) (every? map? %))) [old new]))
    (str "- `validators`: " (validator-change old new) (from-note ref origin) "\n")
    :else
    (str "- `" field "`: " (shown old) (when old_from (str " (from " old_from ")"))
         " → " (shown new) (when new_from (str " (from " new_from ")"))
         (from-note ref origin) "\n")))

(defn- moment [{:strs [commit asked version absent]}]
  (str (cond commit (str "commit " (subs commit 0 (min 8 (count commit))))
             asked  asked
             :else  "now")
       (when version (str " (version " version ")"))
       (when absent " (not there)")))

(defn render
  "A changelog as Markdown: `log` as `changelog` (and `attribute`) made it, with
  \"ref\", \"from\" and \"to\" (each {\"commit\" \"asked\" \"version\" \"absent\"}) and perhaps
  \"world\" and \"note\" said of it."
  [{:strs [ref from to world note frame added removed changed] :as log}]
  (str "# Changelog of " ref "\n\n"
       (when world (str "The stereotype of " world ", from its pin to now.\n\n"))
       "From " (moment from) " to " (moment to) ": "
       (let [n (get log "count")] (if (zero? n) "no changes" (str n " change" (when (not= 1 n) "s"))))
       ".\n"
       (when note (str "\n" note "\n"))
       (when (seq frame)
         (str "\n## The frame\n\n" (apply str (map #(change-line ref %) frame))))
       (when (seq added)
         (str "\n## Slots added\n\n"
              (apply str (for [s added]
                           (str "- `" (get s "name") "`" (when-let [q (get s "question")] (str ": " (shown q)))
                                (from-note ref (get s "origin")) "\n")))))
       (when (seq removed)
         (str "\n## Slots removed\n\n"
              (apply str (for [s removed] (str "- `" (get s "name") "`" (from-note ref (get s "origin")) "\n")))))
       (apply str (for [{:strs [name changes]} changed]
                    (str "\n## Slot `" name "`\n\n" (apply str (map #(change-line ref %) changes)))))))
