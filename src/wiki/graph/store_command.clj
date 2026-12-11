(ns wiki.graph.store-command
  "`wiki store`: the clone's Datahike store and its branches (wiki.graph.branches). The
  program does not depend on Datahike, so the command is declared here and what it does is
  loaded when it is run, where Datahike is on the classpath."
  (:require [clojure.java.io :as io]
            [wiki.cli :as cli]))

(def cli-spec
  "Structured CLI specification for `wiki store`."
  {:doc "the clone's Datahike store: its branches, where each is, what is retired (needs Datahike: clojure -M:datahike:run store)"
   :subcommands
   [["status"  {:default? true
                :doc "the store's id, each branch's store and the commit it is at, what is retired and until when, and what this checkout reads"
                :positionals [] :options []}]
    ["cut"     {:doc "make the store of the branch checked out, beginning where its line leaves a store that is here"
                :positionals []
                :options [{:long "--again" :doc "the branch has a store that can no longer be brought along: retire it and make it again"}]}]
    ["sweep"   {:doc "retire the store of every git branch that is gone: kept for 90 days, not deleted"
                :positionals [] :options []}]
    ["collect" {:doc "remove the retired branches kept for more than 90 days, and the store's commits older than that"
                :positionals [] :options []}]]})

(defn command
  "wiki store — see `cli-spec`."
  [args]
  (cli/handle!
   "store" cli-spec args
   (fn [parsed]
     (when-not (io/resource "datahike/api.cljc")
       (cli/fail 1 "Datahike is not on the classpath: run this as `clojure -M:datahike:run store` in the knowledge base"))
     ((requiring-resolve 'wiki.graph.branches/command) parsed))))
