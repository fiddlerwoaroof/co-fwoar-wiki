(ns wiki.frame-instructions
  "Verification's findings written as instructions to the world verified (ticket:af120791,
  [[facts#07c27751]]: \"verification steps would output results in a format that works as
  a prompt inside the world\"). Each finding — a fault a verifying world found, or a
  deterministic check of the world's frame that fails — is said as an instruction
  addressed to the world: the slot and item it is on, what is wrong, the source's words
  and where they are, and what to do. A world restarted in place (`frame retry`,
  wiki.frame-retry) is given this text as it is, never a session's paraphrase of it.

  Portable and pure: a finding is a JSON-shaped map, the words are the harness's
  (`templates`, the \"retry\" of resources/wiki/frame.json), and the same findings make
  the same text on either side. A finding:

    {\"from\" \"fault\"  \"n\" its number in the verification's faults (from 1)
     \"slot\" \"item\" (from 1) \"ref\"   where it is in the world verified (a slot nil
                                     where it could not be placed)
     \"kind\" \"what\"                  the fault's kind and what is wrong
     \"claim\" \"source\" \"at\" \"quote\" the claim it is of, the source read, where, its words
     \"correction\" {\"old\" \"new\"}     the exact correction the verification proposes, if any}
    {\"from\" \"check\" \"slot\" \"item\" \"ref\" \"validator\" \"grade\" \"message\" \"rows\"}"
  (:require [clojure.string :as str]))

(defn fill-in
  "`template` with each {key} replaced by `m`'s value for it, in one pass: what a value
  holds is never read as a placeholder (a page's text may hold braces). A {key} `m` has
  no value for stays as it is."
  [template m]
  (let [t (str template)]
    (loop [from 0 out []]
      (let [i (str/index-of t "{" from)
            j (when i (str/index-of t "}" (inc i)))]
        (if (and i j)
          (let [k (subs t (inc i) j)]
            (if (contains? m k)
              (recur (inc j) (conj out (subs t from i) (str (get m k))))
              (recur (inc i) (conj out (subs t from (inc i))))))
          (apply str (conj out (subs t from))))))))

(defn- blank? [v] (str/blank? (str (if (nil? v) "" v))))

(defn- row-text [r] (if (sequential? r) (str/join " " (map str r)) (str r)))

(defn reopened
  "The slots `findings` are on, in the order first named: the slots a restart reopens."
  [findings]
  (vec (distinct (remove blank? (map #(get % "slot") findings)))))

(defn- where-text [templates {:strs [slot item ref]}]
  (cond
    (blank? slot) (get templates "unplaced")
    :else (str (fill-in (get templates "slot") {"slot" slot})
               (cond (and (some? item) (not (blank? ref))) (fill-in (get templates "item") {"item" item "ref" ref})
                     (some? item) (fill-in (get templates "item_n") {"item" item})
                     (not (blank? ref)) (fill-in (get templates "item_ref") {"ref" ref})))))

(defn finding-text
  "One finding, the `n`th of the list, as the world is told it."
  [templates n f]
  (let [where (where-text templates f)]
    (if (= "check" (get f "from"))
      (fill-in (get templates "check")
               {"n" n "where" where "validator" (get f "validator") "grade" (get f "grade")
                "message" (get f "message")
                "rows" (str/join "; " (map row-text (get f "rows")))})
      (let [{:strs [kind what claim source at quote correction]} f
            todo (get-in templates ["todo" (str kind)] (get-in templates ["todo" "other"]))]
        (fill-in (get templates "fault")
                 {"n" n "where" where "kind" (or kind "other") "what" what
                  "claim" (if (blank? claim) "" (fill-in (get templates "claim") {"claim" claim}))
                  "source" (cond
                             (blank? source) ""
                             (blank? quote) (fill-in (get templates "source_nothing") {"source" source "at" (if (blank? at) "" (str ", " at))})
                             :else (fill-in (get templates "source") {"source" source "at" (if (blank? at) "" (str ", " at)) "quote" quote}))
                  "todo" todo
                  "correction" (if (and (map? correction) (not (blank? (get correction "old"))))
                                 (fill-in (get templates "correction") {"old" (get correction "old") "new" (get correction "new")})
                                 "")})))))

(defn instructions
  "The instructions a world restarted in place is given, as one text: a head naming the
  verification and the slots reopened, then each finding (`finding-text`), numbered,
  then what to do now. `templates` the harness's words, `verification` the verifying
  world's ref (nil where the findings are the checks alone), `findings` as above."
  [templates {:strs [verification findings]}]
  (let [slots (reopened findings)]
    (str (fill-in (get templates (if (blank? verification) "header_checks" "header"))
                  {"verification" verification "count" (count findings)
                   "slots" (if (seq slots) (str/join ", " (map #(str "`" % "`") slots)) (get templates "none"))})
         (apply str (map-indexed (fn [i f] (finding-text templates (inc i) f)) findings))
         (get templates "footer"))))
