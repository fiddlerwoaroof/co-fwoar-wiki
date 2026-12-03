(ns wiki.graph.interop
  "The JS edge of the node CLI (wiki.graph.cli): Clojure data -> plain JS values,
  and loading a graph/db.json snapshot."
  (:require [datascript.core :as d]
            [goog.object :as gobj]
            [wiki.graph.core :as g]))

(defn ->js
  "Clojure data -> JS, spelling keywords the way the JSON files do: a namespaced
  keyword is \":ns/name\" (attributes, in any position); a plain keyword used as a
  map key is its name (our own record fields: :ref -> \"ref\"). Sets and seqs become
  arrays."
  [x]
  (cond
    (keyword? x) (str x)
    (symbol? x)  (str x)
    (map? x)     (let [o #js {}]
                   (doseq [[k v] x]
                     (gobj/set o
                               (cond
                                 (and (keyword? k) (nil? (namespace k))) (name k)
                                 (or (keyword? k) (symbol? k))           (str k)
                                 :else                                   (str k))
                               (->js v)))
                   o)
    (coll? x)    (let [a #js []]
                   (doseq [v x] (.push a (->js v)))
                   a)
    :else        x))

(defn load-db
  "A snapshot (the parsed graph/db.json, a JS object) -> db. It is either
  serialized ({db}) or, when the build host had no node, in replay form ({form:
  \"replay\", schema, namespaces, pipeline, llm_files}) — rebuilt here with the same
  build-db the snapshot CLI uses."
  [snap]
  (if (= "replay" (gobj/get snap "form"))
    (:db (g/build-db
          {:schema     (js->clj (gobj/get snap "schema"))
           :namespaces (js->clj (gobj/get snap "namespaces"))
           :pipeline   (js->clj (gobj/get snap "pipeline"))
           :llm-files  (for [f (js->clj (gobj/get snap "llm_files"))]
                         {:file      (get f "file")
                          :data      (get f "data")
                          :committed (get f "committed")})}))
    (d/from-serializable (gobj/get snap "db"))))
