(ns wiki.graph.store
  "In-process access to the graph snapshot (graph/db.json) from the JVM backend —
  what scripts/graph_store.py reached by shelling out to node."
  (:require [clojure.data.json :as json]
            [co.fwoar.moldable.db :as d]
            [wiki.graph.core :as g]
            [wiki.namespaces :as nss]))

(defn load-db
  "The snapshot's db, or nil when graph/db.json is missing."
  []
  (let [f (nss/file "graph" "db.json")]
    (when (.exists f)
      (let [snap (json/read-str (slurp f))]
        (if (= "replay" (get snap "form"))
          (:db (g/build-db {:schema     (get snap "schema")
                            :namespaces (get snap "namespaces")
                            :pipeline   (get snap "pipeline")
                            :llm-files  (for [f (get snap "llm_files")]
                                          {:file (get f "file") :data (get f "data")
                                           :committed (get f "committed")})}))
          ;; a node-written snapshot carries no set settings; drop nils so
          ;; datascript's defaults apply
          (d/from-serializable (into {} (remove (comp nil? val)) (get snap "db"))))))))

(defn edges
  "Every ref-valued edge between nodes as [from-ref \":attr\" to-ref] — typed LLM
  relations plus links, citations and annotation anchors. [] without a snapshot."
  []
  (if-let [db (load-db)]
    (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))
          attrs  (set (for [[a spec] schema
                            :when (and (= ":db.type/ref" (get spec ":db/valueType"))
                                       (#{"llm" "pipeline"} (get spec ":graph/layer"))
                                       (not (#{":log/mentions" ":source/extracted-from"} a)))]
                        (g/kw a)))]
      (vec (for [[a rel b] (d/q '[:find ?a ?rel ?b
                                  :in $ ?attrs
                                  :where
                                  [?x ?rel ?y]
                                  [(contains? ?attrs ?rel)]
                                  [?x :node/ref ?a]
                                  [?y :node/ref ?b]]
                                db attrs)]
             [a (str rel) b])))
    []))
