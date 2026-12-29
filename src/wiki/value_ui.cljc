(ns wiki.value-ui
  "A structured value drawn by the type it is declared to be (ticket:247384d5,
  facts#e9a72cb3): the invisible component `:typed-value`, which is given a value (JSON
  text) and the types the graph declares, as rows, and provides its drawing as Markdown
  (`:markdown`) and its type's JSON Schema (`:schema`) for a `:markdown` block to draw.
  What either says is co.fwoar.moldable.value-types'; here is only how the wiki writes a
  ref (a link) and plain text (escaped)."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.json :as json]
            [co.fwoar.moldable.platform :as platform]
            [co.fwoar.moldable.ui :refer [register! rows-of]]
            [co.fwoar.moldable.value-types :as vt]))

(def ^:private special
  "The characters that begin a construct of Markdown wherever they stand."
  (set "\\`*_[]<>$|~#&"))

(defn escape
  "Plain text as Markdown that reads as it: a character that could begin a construct
  escaped, a line's own indentation dropped."
  [s]
  (str/join "\n" (for [line (str/split-lines (str s))]
                   (apply str (mapcat (fn [c] (if (special c) ["\\" c] [c])) (str/triml line))))))

(defn link
  "A ref as a link to what it names; one the wiki's syntax cannot hold, as text."
  [r]
  (let [r (str r) r (if (and (str/starts-with? r "[[") (str/ends-with? r "]]")) (subs r 2 (- (count r) 2)) r)]
    (if (or (= "" r) (some #{\[ \] \newline} r)) (escape r) (str "[[" r "]]"))))

(defn- types-given [{:keys [types isa fields choices]}]
  (vt/types-of {:types (rows-of types) :isa (rows-of isa) :fields (rows-of fields) :choices (rows-of choices)}))

(defn- json-of
  "The JSON a text holds, or the text."
  [text]
  (try (let [v (platform/read-json (str text))] (if (coll? v) v text))
       (catch #?(:clj Exception :cljs :default) _ text)))

(defn- typed-markdown [{:keys [source type] :as props}]
  (let [text  (ffirst (rows-of source))
        value (json-of text)]
    (when (some? text)
      (let [expr (ffirst (rows-of type))
            ;; a value that is no object or list is the text it is: Markdown, as a model wrote it
            text? (not (coll? value))]
        (if (and text? (nil? expr))
          (str text)
          (vt/as-markdown (types-given props) expr value {:link link :escape escape}))))))

(defn- schema-markdown [{:keys [type] :as props}]
  (when-let [s (vt/json-schema (types-given props) (ffirst (rows-of type)))]
    (str "```json\n" (json/pretty s) "\n```")))

(register! :typed-value
  {:kind :behaviour
   :doc "invisible: it is given a value (JSON text), the type it is, and the types declared, and provides the value drawn as Markdown by that type, and the type's JSON Schema"
   :props {:source  {:type :source :doc "the value: JSON text, its first row's first column"}
           :name    {:type :source :doc "what holds the value, by name: planned_pages"}
           :type    {:type :source :doc "the type expression the value is of: existing-check, [planned-page]; none where nothing declares one"}
           :types   {:type :source :required true :doc "the declared types: name, base, doc"}
           :isa     {:type :source :required true :doc "their supertypes: name, supertype"}
           :fields  {:type :source :required true :doc "their fields: type, order, name, what it holds, optional, doc"}
           :choices {:type :source :required true :doc "their choices: type, order, value, label"}}
   :provides {:called   {:doc "the name of what holds it, in words" :columns ["name"]
                         :rows (fn [_ {:keys [name]} _] (if-let [n (ffirst (rows-of name))] [[(vt/in-words n)]] []))}
              :markdown {:doc "the value drawn as Markdown, by its type" :columns ["markdown"]
                         :rows (fn [_ props _] (if-let [m (typed-markdown props)] [[m]] []))}
              :schema   {:doc "the type's JSON Schema, in a fenced block" :columns ["markdown"]
                         :rows (fn [_ props _] (if-let [m (schema-markdown props)] [[m]] []))}}
   :render (fn [_ _ _] "")})
