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
  (:refer-clojure :exclude [get]))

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
