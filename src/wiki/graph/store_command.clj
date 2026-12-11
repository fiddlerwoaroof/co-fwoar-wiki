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
    ["forward" {:doc "bring the store of the branch checked out to its head by replaying its line: from where it is (a fast-forward), or, where it cannot go on, from where another store reaches the line or from the beginning; the clone's store is made where there is none"
                :positionals []
                :options [{:long "--branch" :arg "NAME" :doc "the git branch whose store it is (default: the one checked out)"}
                          {:long "--to" :arg "REV" :doc "the commit to bring it to (default: the branch's head)"}
                          {:long "--check" :doc "compare the store at the end with what the commit's files say, derived again"}
                          {:long "--quiet" :doc "no line for each commit"}]}]
    ["bring"   {:doc "bring the store of the branch checked out to the head of its line, a commit at a time: every merge is compared first (a conflict: nothing is applied, exit 1), and a store whose branch main was merged into is rewound, the state it leaves kept for 90 days"
                :positionals [] :options []}]
    ["conflicts" {:doc "before a merge: what merging REV and the branch checked out would conflict on in the graph (exit 1 if anything); nothing is written"
                  :positionals [{:name "REV" :required true :doc "the other branch, or a commit"}]
                  :options []}]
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
     (if (= "forward" (:sub parsed))
       ((requiring-resolve 'wiki.graph.forward/command) parsed)
       ((requiring-resolve 'wiki.graph.branches/command) parsed)))))
