(ns wiki.ui-prompt
  "Prompting a model to change a moldable UI (the wiki page moldable-ui): the
  framework's engine (co.fwoar.moldable.prompt) as the wiki uses it — with the
  wiki's prompts (resources/wiki/ui.json), what the wiki tells a model of its
  graph (graph/schema.json's attributes and docs, the entity types) and the
  model named in models.json."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.db :as d]
            [wiki.ask :as ask]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [co.fwoar.moldable.prompt :as prompt]))

(def ^:private config (delay (json/read-str (slurp (io/resource "wiki/ui.json")))))

(defn- schema-text
  "The graph's attributes with their docs, and how many pages there are of each
  entity type: what a query may be written against."
  [{:keys [db]}]
  (let [schema (json/read-str (slurp (nss/file "graph" "schema.json")))]
    (str (str/join "\n" (for [[attr m] schema :when (not= "meta" (get m ":graph/layer"))]
                          (str "- " attr
                               (when (= ":db.type/ref" (get m ":db/valueType")) " (→ entity)")
                               (when (= ":db.cardinality/many" (get m ":db/cardinality")) " (many)")
                               " — " (get m ":graph/doc" ""))))
         "\n\nEntity types (:entity/type values) and how many wiki pages have each: "
         (str/join ", " (for [[t n] (sort-by (comp - second)
                                             (d/q '[:find ?t (count ?e) :where [?e :entity/type ?t]] db))]
                          (str t " " n)))
         ;; every kind of thing, supertypes and computed types included: what
         ;; [?e :entity/isa "…"] may name, and how many there are of each
         "\n\nKinds of thing ([?e :entity/isa \"kind\"]; a kind includes its subkinds) and how many of each: "
         (str/join ", " (for [[t n] (sort-by (comp - second)
                                             (d/q '[:find ?t (count ?e) :where [?e :entity/isa ?t]] db))]
                          (str t " " n))))))

(defn- call-model
  "One completion from a models.json model -> its text. Throws when the model
  spends its whole budget without answering."
  [model-id msgs]
  (let [m     (models/resolve-model (or model-id ""))
        base  (get m "api_base")
        key   (or (models/api-key m) "")
        parts (volatile! [])
        usage (volatile! nil)]
    (ask/chat-stream {:api-base base
                      :provider (not-empty (get m "provider"))
                      :model (or (not-empty (get m "model")) (ask/detect-model base key))
                      :api-key key
                      :messages msgs
                      :temperature 0.1
                      :max-tokens (let [n (get m "max_tokens")] (if (number? n) (long n) 6000))
                      :extra-body (merge (when-not (get m "key_env") (get @config "local_extra_body"))
                                         (get m "extra_body"))}
                     (fn [[kind payload]]
                       (case kind
                         "content" (vswap! parts conj payload)
                         "usage"   (vreset! usage payload)
                         nil)))
    (let [text (str/trim (apply str @parts))]
      (when (str/blank? text)
        (throw (ex-info (str "the model gave no answer"
                             (when-let [n (get @usage "completion_tokens")]
                               (str " (it used " n " tokens, perhaps all on reasoning)")))
                        {:wiki/error true})))
      text)))

(def parse-commands prompt/parse-commands)

(defn messages
  "The conversation for one request (co.fwoar.moldable.prompt/messages), with the
  wiki's prompts and its account of the graph."
  [snapshot doc library opts]
  (binding [prompt/*config* @config]
    (prompt/messages snapshot doc library (assoc opts :schema-text schema-text))))

(defn propose
  "Ask a model for the commands that carry out `request` on a document
  (co.fwoar.moldable.prompt/propose). `ask-fn` (default: the model from
  models.json that opts' :model names) takes the messages and returns the reply;
  tests pass their own."
  ([snapshot doc library opts] (propose snapshot doc library opts nil))
  ([snapshot doc library {:keys [model] :as opts} ask-fn]
   (prompt/propose snapshot doc library (assoc opts :config @config :schema-text schema-text)
                   (or ask-fn #(call-model model %)))))

(defn explain
  "A model's plain account of what a Datalog query finds
  (co.fwoar.moldable.prompt/explain), the attributes' docs from graph/schema.json."
  ([query inputs model] (explain query inputs model nil))
  ([query inputs model ask-fn]
   (let [schema (delay (json/read-str (slurp (nss/file "graph" "schema.json"))))]
     (prompt/explain query inputs model (or ask-fn #(call-model model %))
                     {:config @config
                      :attr-doc (fn [attr] (when (contains? @schema attr) (get-in @schema [attr ":graph/doc"] "")))}))))
