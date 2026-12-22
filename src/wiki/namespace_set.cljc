(ns wiki.namespace-set
  "The namespaces of a knowledge base, made — not kept in a file (facts#b2d576b6,
  facts#e4f4be24). Three parts, in the order a ref is matched against them:

  - its **federated wikis** (wp:, lm: …): the graph's `namespace` entities, which an
    LLM-layer transaction asserts (`:namespace/prefix`, `:namespace/directory` …) —
    read here from the transactions themselves, in their order, the stage laid over
    them, since what a ref names must be known before the rest of the graph is derived;
  - **the program's**: `program` below (source:, raw:, ann:, the journals' months, and
    the wiki itself, the fallback with no prefix);
  - **the kinds of entity**: a namespace `<type>:` for each type of graph/types.json that
    is no other namespace, whose refs are graph entities (`:entities true`) — a ticket, a
    review item, a shared list — shown at their own address by their default view.

  A knowledge base that still has a namespaces.json of its own (one older than this, or a
  commit of the history a store replays) is read from it, the kinds of entity added.
  Portable and pure: the JVM (wiki.namespaces) and the node CLI (wiki.graph.cli) give it
  what they read. The records are JSON-shaped (string keys), as the file had them."
  (:require [clojure.string :as str]))

(def program
  "The program's own namespaces, in their order (the wiki last: it has no prefix)."
  [{"name" "source" "prefix" "source:" "directory" "sources" "suffix" "" "annotatable" true "standoff" true}
   {"name" "raw" "prefix" "raw:" "directory" "raw" "suffix" "" "annotatable" true "standoff" true}
   {"name" "ann" "prefix" "ann:" "directory" "annotations" "suffix" ".md" "annotatable" false "standoff" false}
   {"name" "log" "prefix" "log:" "directory" "log" "suffix" ".md" "annotatable" false "standoff" false}
   {"name" "facts" "prefix" "facts:" "directory" "facts" "suffix" ".md" "annotatable" false "standoff" false}
   {"name" "wiki" "prefix" "" "directory" "wiki" "suffix" ".md" "annotatable" true "standoff" false}])

(def ^:private attribute-keys
  "A namespace entity's attributes -> the record's keys."
  (array-map ":namespace/prefix" "prefix" ":namespace/directory" "directory" ":namespace/suffix" "suffix"
             ":namespace/annotatable" "annotatable" ":namespace/standoff" "standoff"
             ":namespace/federated" "federated" ":namespace/api" "api" ":namespace/page-url" "page_url"
             ":namespace/expand" "expand"))

(def ^:private entity-prefix "namespace:")

(defn- subject
  "The namespace an item of tx-data speaks of (its name), or nil."
  [x]
  (let [ref (cond (map? x)    (get x ":node/ref")
                  (vector? x) (let [e (second x)] (if (vector? e) (second e) e)))]
    (when (and (string? ref) (str/starts-with? ref entity-prefix))
      (subs ref (count entity-prefix)))))

(defn federated
  "The federated wikis the graph's transactions assert, folded in order (`datas`: each
  transaction's tx-data, JSON-shaped; the stage's last) -> records, in the order each was
  first asserted. A retraction (`[\":db/retract\" [\":node/ref\" \"namespace:wp\"] attr]`, with
  or without its value) takes the attribute away; a namespace left with no prefix is none."
  [datas]
  (let [[order by-name]
        (reduce (fn [[order m] x]
                  (if-let [n (subject x)]
                    [(if (some #{n} order) order (conj order n))
                     (cond
                       (map? x)
                       (update m n merge (into {} (for [[a k] attribute-keys :when (contains? x a)] [k (get x a)])))
                       (and (vector? x) (= ":db/retract" (first x)) (attribute-keys (nth x 2 nil)))
                       (update m n dissoc (attribute-keys (nth x 2)))
                       (and (vector? x) (= ":db/add" (first x)) (attribute-keys (nth x 2 nil)))
                       (update m n assoc (attribute-keys (nth x 2)) (nth x 3 nil))
                       :else m)]
                    [order m]))
                [[] {}]
                (mapcat #(if (sequential? %) % []) datas))]
    (vec (for [n order
               :let [r (get by-name n)]
               :when (seq (get r "prefix"))]
           ;; (keyed in the order the file had them)
           (into (array-map "name" n) (for [k (vals attribute-keys) :when (contains? r k)] [k (get r k)]))))))

(defn kinds
  "A namespace for each type (`types`: graph/types.json's \"types\") named by no namespace
  of `taken`: its refs `<type>:…` are graph entities."
  [types taken]
  (let [names (set (map #(get % "name") taken))
        pres  (set (keep #(not-empty (get % "prefix")) taken))]
    (vec (for [t (sort (keys types))
               :when (and (re-matches #"[a-z][a-z0-9-]*" t)
                          (not (names t)) (not (pres (str t ":"))))]
           {"name" t "prefix" (str t ":") "entities" true}))))

(defn compose
  "The namespaces, made: `legacy` a knowledge base's own namespaces.json (records), or nil;
  `datas` the graph's transactions' tx-data, in order; `types` graph/types.json's types.
  The wiki, which has no prefix, is last."
  [{:keys [legacy datas types]}]
  (let [base   (or (seq legacy) (concat (federated datas) program))
        [pre wiki] [(remove #(empty? (get % "prefix")) base) (filter #(empty? (get % "prefix")) base)]]
    (vec (concat pre (kinds types base) wiki))))
