(ns wiki.graph.api
  "The viewer's graph functions (GET /api/graph?fn=NAME&args=[...]) over a
  snapshot {:db :built :stats :schema}. Portable: the server answers with it
  (wiki.web), and so does the share edge mirror's Worker over a share's cut-down
  snapshot (src/wiki/edge/), so a mirrored share's graph panels and explorer give
  the laptop's answers.

  Results are spelled as the node CLI spells them (wiki.graph.interop/->js): a
  namespaced keyword is \":ns/name\" wherever it appears, a plain keyword used as a
  map key is its name, sets and seqs are vectors."
  (:require [co.fwoar.moldable.db :as d]
            [wiki.graph.checks :as checks]
            [wiki.journal-months :as journal-months]
            [co.fwoar.moldable.api :as api]
            [wiki.graph.core :as g]
            ;; loaded for what it tells the framework of the wiki's objects
            [wiki.views]))

(def ->json api/->json)

(defn- stats-of [db]
  (let [s (g/stats db)]
    {"datoms" (:datoms s) "nodes" (:nodes s) "wiki_pages" (:wiki-pages s) "typed_pages" (:typed-pages s)}))

(defn graph-call
  "Run one of the viewer's graph functions -> a JSON-ready result: the
  framework's (co.fwoar.moldable.api/graph-call: q, execute, pull, describe,
  queryInputs, render) and the wiki's own:
    meta                 {built stats schema presets refs [[ref eid] ...]}
    relations ref opts   {eid rels} (opts: {skip [\":attr\" ...]})
    checks opts          the health report (opts: {only [ids]})
    presets              the explorer's example queries [{name q} ...]
    journal-step j p by  the page of the month after (by \"newer\") or before
                         (\"older\") the one page p of journal j shows, or nil
                         at that end (wiki.journal-months/step)
  `snapshot` is {:db :built :stats :schema}; `grant` is what a query may call
  beyond datascript's built-ins. An unknown function throws ex-info with
  :status 400."
  [snapshot fname args grant]
  (api/graph-call
   snapshot fname args grant
   {"meta"      (fn [{:keys [db built stats schema]} _]
                  {"built"   built
                   "stats"   (merge stats (stats-of db))
                   "schema"  schema
                   "presets" (->json g/presets)
                   "refs"    (vec (d/q '[:find ?r ?e :where [?e :node/ref ?r]] db))})
    "relations" (fn [{:keys [db]} args]
                  (->json (g/relations db (first args)
                                       {:skip (map g/kw (get (second args) "skip"))})))
    "presets"   (fn [_ _] (->json g/presets))
    "journal-step" (fn [{:keys [db]} [journal page by]] (journal-months/step db (str journal) (str page) (str by)))
    "checks"    (fn [{:keys [db]} args]
                  (->json (checks/run db {:only (seq (get (first args) "only"))})))}))
