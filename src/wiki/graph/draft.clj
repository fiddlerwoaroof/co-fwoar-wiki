(ns wiki.graph.draft
  "Draft, validate, and file an LLM-layer graph transaction
  (graph/llm/NNNN-<slug>.json): the per-ingest step of the graph store.

  For a set of target refs (wiki pages, or ann: operator notes), a model is given
  the pages, the graph's current facts about them, the llm-layer vocabulary
  (graph/schema.json) and the valid refs; it answers with a JSON array of changes
  — entity maps adding facts, [\":db/retract\", ...] vectors removing wrong ones.
  The draft is dry-run against the whole graph and, with --write, filed under the
  next number with a tx-metadata entity (:tx/label, :tx/date, :tx/cites,
  :tx/basis = the targets). Listing a page in :tx/basis marks it reviewed, so
  filing a draft clears it from the stale queue even when nothing changed.

    draft-graph-tx REF [REF...]   explicit refs
                   --stale        pages edited since their facts were written
                   --untyped      pages with no LLM facts
                   --notes        operator notes not yet read into the graph
                   --max N        cap the batch (default 12)
                   --model ID     ask this model (a models.json id) for the draft
                   --response FILE|-  skip the model: validate and file a
                                  transaction drafted elsewhere

  **With neither --model nor --response no model is asked**: the targets are
  listed (one a line) and nothing else is done — a request goes only to a model
  the person named (ticket:44aab663). `--stale` alone is thus a listing.
                   --write        file it (else print the draft)
                   --label TEXT   :tx/label (default \"review: <targets>\")
                   --slug SLUG    filename slug (default from the label)
                   --cite facts#ID   add to :tx/cites (repeatable)
                   --chars N      page characters sent per target (default 12000)

  Port of scripts/draft_graph_tx.py. Its dry run was a node subprocess; here it is
  the same check (wiki.graph.core/build-db) in-process."
  (:require [clj-yaml.core :as yaml]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.annotations :as ann]
            [wiki.ask :as ask]
            [wiki.cli :as cli]
            [wiki.files :as files]
            [wiki.graph.checks :as checks]
            [wiki.graph.core :as g]
            [wiki.graph.derived :as derived]
            [wiki.graph.pipeline :as pipeline]
            [wiki.graph.store :as store]
            [wiki.models :as models]
            [wiki.namespaces :as nss]
            [wiki.pyjson :as pyjson]
            [wiki.text :as text])
  (:import (java.time LocalDate)))

(def ^:private system-prompt
  (delay (get (json/read-str (slurp (io/resource "wiki/draft.json"))) "system")))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))
(defn- note [& xs] (binding [*out* *err*] (println (apply str xs))))

(def cli-spec
  "Structured CLI specification for `wiki draft-graph-tx`."
  {:doc "draft, validate and file an LLM-layer graph transaction"
   :positionals [{:name "REF" :repeat true :doc "target refs"}]
   :options [{:long "--stale" :key :stale :doc "include stale wiki pages"}
             {:long "--untyped" :key :untyped :doc "include untyped wiki pages"}
             {:long "--notes" :key :notes :doc "include untyped annotations"}
             {:long "--max" :key :max :arg "N" :type :long :default 12 :doc "maximum targets"}
             {:long "--model" :key :model :arg "ID" :doc "the model to ask (a models.json id); without it or --response the targets are only listed"}
             {:long "--response" :key :response :arg "FILE|-" :doc "read JSON reply from file or stdin"}
             {:long "--write" :key :write :doc "write validated transaction to graph/llm/"}
             {:long "--label" :key :label :arg "T" :doc ":tx/label value"}
             {:long "--slug" :key :slug :arg "S" :doc "transaction filename slug"}
             {:long "--cite" :key :cite :arg "facts#ID" :repeat true :doc "supporting fact ref (repeatable)"}
             {:long "--chars" :key :chars :arg "N" :type :long :default 12000 :doc "character limit per target"}]})

(defn- parse-args [args]
  (let [{:keys [pos opts]} (cli/parse "draft-graph-tx" cli-spec args)]
    (assoc opts :refs pos :cite (vec (:cite opts)))))

(defn- pick-targets
  "The explicit refs, then those the chosen health checks report; deduplicated and capped."
  [{:keys [refs stale untyped notes] max-n :max}]
  (let [only (cond-> [] stale (conj "stale") untyped (conj "untyped") notes (conj "untyped-notes"))
        found (when (seq only)
                (if-let [db (store/load-db)]
                  (mapcat #(map :ref (:items %)) (checks/run db {:only only}))
                  (fail "graph/db.json missing — run: wiki build-graph")))]
    (vec (take max-n (distinct (concat refs found))))))

(defn- target-context
  "A target's text for the model: a page (truncated to `chars`), or an operator
  note with where it is anchored."
  [ref chars]
  (let [[ns _] (nss/split-ref ref)
        f (nss/file (or (nss/resolve-rel ref) (fail "bad ref: " ref)))
        _ (when-not (.isFile f) (fail "no such page: " ref))]
    (if (= "ann" (:name ns))
      (let [{:keys [anchors body kind]} (ann/read-annotation f)
            where (str/join "; " (for [a anchors :when (map? a)]
                                   (str (or (get a "page") "None") ": \""
                                        (text/cp-take (str (or (get a "quote") "")) 300) "\"")))]
        (str "### [[" ref "]] (operator " kind "; anchored at " (if (= where "") "inline markers" where) ")\n"
             (text/strip body)))
      (let [s (text/read-text f)
            n (text/cp-count s)]
        (str "### [[" ref "]]\n"
             (if (> n chars)
               (str (text/cp-take s chars) "\n[… truncated at " chars " of " n " chars]")
               s))))))

(defn- vocabulary
  "The llm-layer attributes, one per line, in schema.json's own order."
  []
  (let [raw    (slurp (nss/file "graph" "schema.json"))
        schema (json/read-str raw)]
    (str/join "\n"
              (for [[_ attr] (re-seq #"(?m)^  \"(:[^\"]+)\": \{" raw)
                    :let [spec (get schema attr)]
                    :when (= "llm" (get spec ":graph/layer"))]
                (str "- " attr " ("
                     (if (= ":db.type/ref" (get spec ":db/valueType")) "ref" "value")
                     (when (= ":db.cardinality/many" (get spec ":db/cardinality")) ", many")
                     "): " (get spec ":graph/doc" ""))))))

(defn- valid-refs []
  (str/join "\n"
            (for [[path meta] (sort-by key (get (derived/current "catalog.json") "docs"))
                  :when (and (str/starts-with? path "wiki/") (str/ends-with? path ".md"))]
              (str (subs path 5 (- (count path) 3)) " — " (get meta "title" "")))))

(defn- current-facts
  "{ref {\":attr\" [values]}} — what the graph already says about the targets."
  [targets]
  (let [db    (or (store/load-db) (fail "graph/db.json missing — run: wiki build-graph"))
        vocab (g/vocabulary (json/read-str (slurp (nss/file "graph" "schema.json"))))
        facts (g/llm-facts db vocab targets)]
    (apply array-map
           (mapcat (fn [r] (when-let [f (get facts r)]
                             [r (apply array-map (mapcat (fn [[a vs]] [(str a) (vec (sort-by str vs))])
                                                         (sort-by (comp str key) f)))]))
                   targets))))

(defn build-messages [targets chars]
  [{"role" "system" "content" @system-prompt}
   {"role" "user"
    "content" (str/join "\n\n"
                        [(str "## Vocabulary (llm layer)\n" (vocabulary))
                         (str "## Valid wiki refs\n" (valid-refs))
                         (str "## Current graph facts for the targets\n"
                              (pyjson/indented (current-facts targets)))
                         (str "## Targets\n" (str/join "\n\n" (map #(target-context % chars) targets)))
                         "Return the JSON array of changes now."])}])

(defn- call-model [model-id messages]
  (let [m (models/resolve-model (or model-id ""))]
    (ask/chat-once (get m "api_base") (not-empty (get m "model"))
                   (or (models/api-key m) "")
                   messages
                   {:temperature 0.1 :max-tokens (let [n (get m "max_tokens")] (if (number? n) (long n) 4000))
                    :provider (not-empty (get m "provider"))})))

(defn- ordered
  "Parsed JSON with every object's key order kept (they are written back out)."
  [x]
  (cond (map? x) (apply array-map (mapcat (fn [[k v]] [k (ordered v)]) x))
        (sequential? x) (mapv ordered x)
        :else x))

(defn parse-changes
  "The JSON array in a model's reply (tolerating a code fence and prose around it)."
  [s]
  (let [s (-> (text/strip s) (str/replace #"(?U)\A```(?:json)?\s*|\s*```\z" ""))
        a (.indexOf s "[") b (.lastIndexOf s "]")]
    (when (or (neg? a) (neg? b)) (fail "no JSON array in the response"))
    (let [array (subs s a (inc b))
          ;; strict JSON first; then the YAML reader (a superset) only to keep key order
          _    (try (json/read-str array)
                    (catch Exception e (fail "the response is not valid JSON: " (ex-message e))))
          data (yaml/parse-string array :keywords false)]
      (when-not (sequential? data) (fail "response is not a JSON array"))
      (ordered data))))

(defn- subject-of [item]
  (cond (map? item) (get item ":node/ref")
        (and (sequential? item) (>= (count item) 2) (sequential? (second item)) (= 2 (count (second item))))
        (second (second item))))

(defn- next-number []
  (inc (reduce max -1 (keep #(some-> (re-find #"^(\d{4})-" %) second parse-long) (files/children "graph/llm")))))

(defn- slugify [s]
  (let [slug (text/cp-take (text/strip-chars (str/replace (str/lower-case s) #"[^a-z0-9]+" "-") "-") 48)]
    (if (= slug "") "review" slug)))

(defn- dry-run
  "Apply a candidate transaction on top of everything -> [ok? report-lines]: its
  own warnings and its datom count, writing nothing."
  [rel tx]
  (let [times   (into {} (pipeline/llm-times))
        inputs  {:schema     (json/read-str (slurp (nss/file "graph" "schema.json")))
                 :namespaces (json/read-str (slurp (nss/file "namespaces.json")))
                 :pipeline   (json/read-str (slurp (nss/file "graph" "transactions.json")))
                 :llm-files  (vec (for [f (pipeline/llm-files)]
                                    {:file f :data (json/read-str (slurp (nss/file f))) :committed (times f)}))}
        base    (g/build-db inputs)
        cand    (g/build-db (update inputs :llm-files conj
                                    {:file rel :data tx :committed (str (java.time.Instant/now))}))
        fresh   (remove (set (:warnings base)) (:warnings cand))
        report  (first (filter #(= rel (:file %)) (:llm-report cand)))]
    [(boolean (and report (empty? fresh)))
     (conj (mapv #(str "warning: " %) fresh)
           (if report
             (str rel ": " (:datoms report) " datoms, " (:minted report) " minted, " (count fresh) " warning(s)")
             (str rel ": not applied")))]))

(defn run
  "The draft-graph-tx command (see the namespace docstring). -> exit code."
  [args]
  (let [o       (parse-args args)
        targets (pick-targets o)]
    (cond
      (empty? targets)
      (do (println "no targets (nothing stale/untyped, and no refs given)") 0)
      ;; no model was named and no reply given: list, and ask nothing
      (not (or (not-empty (:model o)) (:response o)))
      (do (run! println targets)
          (note "(" (count targets) " target(s) listed; no model was asked — name one with --model ID, "
                "or give a drafted reply with --response FILE)")
          ;; a listing was asked for by a selector; refs alone asked for a draft
          (if (or (:stale o) (:untyped o) (:notes o)) 0 2))
      :else
      (let [_       (note "targets (" (count targets) "): " (str/join ", " targets))
            raw     (cond (= "-" (:response o)) (slurp *in*)
                          (:response o) (slurp (:response o))
                          :else (call-model (:model o) (build-messages targets (:chars o))))
            keep    (vec (remove nil?
                                 (for [item (parse-changes raw)]
                                   (cond
                                     ;; the tx-metadata is written here, not by the model
                                     (and (map? item) (= "datomic.tx" (get item ":db/id"))) nil
                                     (not (some #{(subject-of item)} targets))
                                     (do (note "dropped (subject " (if-let [s (subject-of item)] (str "'" s "'") "None")
                                               " is not a target): " (text/cp-take (pyjson/default item) 120))
                                         nil)
                                     :else item))))
            label   (or (:label o)
                        (str "review: " (str/join ", " (take 6 targets)) (when (> (count targets) 6) " …")))
            tx      (conj keep (array-map ":db/id" "datomic.tx" ":tx/label" label
                                          ":tx/date" (str (LocalDate/now)) ":tx/cites" (:cite o)
                                          ":tx/basis" (mapv (fn [r] [":node/ref" r]) targets)))
            body    (str "[\n" (str/join ",\n" (map pyjson/ordered tx)) "\n]\n")
            rel     (str "graph/llm/" (format "%04d" (next-number)) "-" (or (:slug o) (slugify label)) ".json")
            [ok? report] (dry-run rel tx)]
        (run! note report)
        (note (count (filter map? keep)) " entity map(s), " (count (filter sequential? keep))
              " retraction(s), basis " (count targets))
        (cond
          (not (:write o)) (do (print body) (flush) (note "(dry run — pass --write to file it)") 0)
          (not ok?) (fail "not filed: the dry run reported warnings or failed (see above)")
          :else (do (spit (nss/file rel) body)
                    (note "filed " rel " — rebuild with build-index")
                    0))))))
