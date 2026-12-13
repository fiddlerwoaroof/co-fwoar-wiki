(ns wiki.env
  "The environment the program was started in, held as a map.

  `System/getenv` is called in exactly one kind of place: an entry point
  (`wiki.main/-main`, and dev/user.clj for a REPL), which hands what it read to
  `init!`. Everything else — which model server to use, a model's API key, the
  root secret, a federated wiki's cookie — asks here. So what the program is
  configured with is a value that can be seen, passed in (`(user/go {:env {…}})`
  lays a map over the process's own) and, in tests, left empty: code that has
  not been given an environment sees none.

  Names and values are strings, as in the process environment."
  (:refer-clojure :exclude [get])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defonce ^:private vars (atom {}))

(defn- strings [m] (into {} (for [[k v] m :when (some? v)] [(str k) (str v)])))

(defn init!
  "Set the environment (an entry point's call) -> the map."
  [m]
  (reset! vars (strings m)))

(defn merge!
  "Lay more variables over the environment (a nil value removes one) -> the map."
  [m]
  (swap! vars (fn [cur] (reduce (fn [acc [k v]] (if (nil? v) (dissoc acc (str k)) (assoc acc (str k) (str v))))
                                cur m))))

(defn all "The whole environment." [] @vars)

(defn get
  "A variable's value; nil (or `default`) when it is unset or empty."
  ([name] (get name nil))
  ([name default] (or (not-empty (clojure.core/get @vars (str name))) default)))

(defn read-file
  "KEY=VALUE lines of a file such as a knowledge base's .env (the one serve.sh
  sources) -> {name value}: an `export` before a name is allowed, a quoted value
  loses its quotes as in a shell, anything else is skipped. {} when there is no such
  file. Nothing is set."
  [path]
  (let [f (io/file path)]
    (if-not (.isFile f)
      {}
      (into {}
            (for [line (str/split-lines (slurp f))
                  :let [[_ k v] (re-matches #"\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*" line)]
                  :when k]
              [k (let [[_ double single] (re-matches #"\"(.*)\"|'(.*)'" v)] (or double single v))])))))

(defn under!
  "Lay variables under the environment: each is set only where it is not already
  (the process's own win) -> the names that were set."
  [m]
  (let [new (into {} (for [[k v] (strings m) :when (nil? (get k)) :when (not= "" v)] [k v]))]
    (swap! vars merge new)
    (sort (keys new))))
