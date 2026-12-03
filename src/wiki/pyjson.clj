(ns wiki.pyjson
  "Write JSON exactly as Python's json.dumps does, so files the ported commands
  generate are byte-identical to the ones the Python scripts wrote: `, ` and `: `
  separators, Python's string escapes, and either the map's own key order or
  sorted keys."
  (:require [clojure.string :as str]))

(defn- write-string [^StringBuilder sb ^String s ascii?]
  (.append sb \")
  (dotimes [i (count s)]
    (let [c (.charAt s i)
          n (int c)]
      (case c
        \" (.append sb "\\\"")
        \\ (.append sb "\\\\")
        \newline (.append sb "\\n")
        \return (.append sb "\\r")
        \tab (.append sb "\\t")
        \backspace (.append sb "\\b")
        \formfeed (.append sb "\\f")
        (if (or (< n 0x20) (and ascii? (> n 0x7e)))
          (.append sb (format "\\u%04x" n))
          (.append sb c)))))
  (.append sb \"))

(defn- write-float
  "repr(float): the shortest digits that round-trip, in plain notation with a
  decimal point (Python switches to an exponent only outside 1e-4 .. 1e16)."
  [^StringBuilder sb ^double d]
  (let [mag (Math/abs d)]
    (when (or (Double/isNaN d) (Double/isInfinite d) (>= mag 1e16) (and (pos? mag) (< mag 1e-4)))
      (throw (ex-info "pyjson: float outside the plain-notation range" {:value d})))
    (let [s (.toPlainString (BigDecimal. (Double/toString d)))]
      (.append sb (if (str/includes? s ".") s (str s ".0"))))))

(defn- write [^StringBuilder sb x {:keys [ascii? sort-keys?] :as opts}]
  (cond
    (string? x)  (write-string sb x ascii?)
    (true? x)    (.append sb "true")
    (false? x)   (.append sb "false")
    (nil? x)     (.append sb "null")
    (integer? x) (.append sb (str x))
    (float? x)   (write-float sb x)
    (map? x)
    (do (when-not (or sort-keys? (< (count x) 2)
                      (instance? clojure.lang.PersistentArrayMap x))
          (throw (ex-info "pyjson: an unsorted map must be an array-map (key order is output)" {})))
        (.append sb "{")
        (loop [es (if sort-keys? (sort-by key x) (seq x)), first? true]
          (when-let [[k v] (first es)]
            (when-not first? (.append sb ", "))
            (write-string sb k ascii?)
            (.append sb ": ")
            (write sb v opts)
            (recur (next es) false)))
        (.append sb "}"))
    (or (sequential? x) (instance? java.util.List x))
    (do (.append sb "[")
        (loop [xs (seq x), first? true]
          (when xs
            (when-not first? (.append sb ", "))
            (write sb (first xs) opts)
            (recur (next xs) false)))
        (.append sb "]"))
    :else (throw (ex-info "pyjson: unsupported value" {:value x}))))

(defn ordered
  "json.dumps(x, ensure_ascii=False): keys in each map's own order (maps must be
  array-maps), non-ASCII written as is."
  [x]
  (str (write (StringBuilder.) x {:ascii? false :sort-keys? false})))

(defn sorted
  "json.dumps(x, sort_keys=True): keys sorted, non-ASCII escaped as \\uXXXX."
  [x]
  (str (write (StringBuilder.) x {:ascii? true :sort-keys? true})))

(defn- write-indented [^StringBuilder sb x level indent ascii?]
  (let [pad  (fn [n] (.append sb "\n") (dotimes [_ (* (long n) (long indent))] (.append sb " ")))
        many (fn [open close items write-item]
               (if (empty? items)
                 (.append sb (str open close))
                 (do (.append sb open)
                     (loop [xs (seq items), first? true]
                       (when xs
                         (when-not first? (.append sb ","))
                         (pad (inc level))
                         (write-item (first xs))
                         (recur (next xs) false)))
                     (pad level)
                     (.append sb close))))]
    (cond
      (map? x)
      (do (when-not (or (< (count x) 2) (instance? clojure.lang.PersistentArrayMap x))
            (throw (ex-info "pyjson: an unsorted map must be an array-map (key order is output)" {})))
          (many "{" "}" x (fn [[k v]]
                            (write-string sb k ascii?)
                            (.append sb ": ")
                            (write-indented sb v (inc level) indent ascii?))))
      (or (sequential? x) (instance? java.util.List x))
      (many "[" "]" x #(write-indented sb % (inc level) indent ascii?))
      :else (write sb x {:ascii? ascii? :sort-keys? false}))
    sb))

(defn indented
  "json.dumps(x, ensure_ascii=False, indent=1) by default: one item per line, keys
  in each map's own order. Options: :indent (spaces per level), :ascii? (escape
  non-ASCII, as json.dumps does unless told otherwise)."
  ([x] (indented x nil))
  ([x {:keys [indent ascii?] :or {indent 1 ascii? false}}]
   (str (write-indented (StringBuilder.) x 0 indent ascii?))))

(defn default
  "json.dumps(x): keys in each map's own order, non-ASCII escaped. A map too large
  to have kept its order is written with sorted keys instead."
  [x]
  (try
    (str (write (StringBuilder.) x {:ascii? true :sort-keys? false}))
    (catch clojure.lang.ExceptionInfo _
      (sorted x))))
