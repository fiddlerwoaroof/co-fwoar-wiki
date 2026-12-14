(ns wiki.models
  "The Ask/Query model registry (models.json at the knowledge-base root), shared by
  the `ask` command and the viewer's model picker. No secrets live there — each
  entry names a `key_env` and the API key is read from the environment at call
  time. See models.json's `_comment` for the field reference.

  Port of scripts/ask_models.py."
  (:require [wiki.env :as env]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [wiki.namespaces :as nss]))

(defn load-models []
  (try (json/read-str (slurp (nss/file "models.json")))
       (catch Exception _ {"default" "" "models" []})))

(defn api-key
  "The API key for a registry entry: the value of the environment variable its
  \"key_env\" names (wiki.env), or nil for a keyless (local) backend."
  [m]
  (some-> (get m "key_env") env/get))

(defn available?
  "Usable now? Needs an api_base; keyed (remote) backends also need their key env
  var set and an explicit model id (local llama.cpp may auto-detect)."
  [m]
  (boolean (and (not-empty (get m "api_base"))
                (or (not (get m "key_env"))
                    (and (api-key m)
                         (not-empty (get m "model")))))))

(defn payload
  "The model list for a picker (no secrets — just availability)."
  []
  (let [reg (load-models)]
    {"default" (get reg "default" "")
     "models"  (vec (for [m (get reg "models") :when (not-empty (get m "id"))]
                      (array-map "id" (get m "id")
                                 "label" (or (not-empty (get m "label")) (get m "id"))
                                 "role" (get m "role" "review")
                                 "note" (get m "note" "")
                                 "available" (available? m))))}))

(defn model-id?
  "True if the string names a registry entry (vs. a raw model slug)."
  [id]
  (let [id (str/trim (or id ""))]
    (boolean (some #(= id (get % "id")) (get (load-models) "models")))))

(defn- fail [& msg]
  (throw (ex-info (apply str msg) {:wiki/error true})))

(defn resolve-model
  "Registry entry by id (or the default). Throws if unknown or unusable."
  [id]
  (let [reg (load-models)
        id  (str/trim (or (not-empty id) (get reg "default" "")))
        m   (first (filter #(= id (get % "id")) (get reg "models")))]
    (cond
      (nil? m) (fail "unknown model '" id "' (see models.json)")
      (not (available? m)) (fail "model '" id "' is unavailable — set its API key ("
                                 (or (get m "key_env") "None") ") and a model id")
      :else m)))

(defn- connection
  "Endpoint, model and key for a registry entry."
  [m]
  (cond-> {:api-base (get m "api_base")
           :model    (not-empty (get m "model")) ; nil -> the engine auto-detects (local)
           :api-key  (or (api-key m) "")}
    ;; a named model provider (wiki.plugin/provider!); else one is found by api_base
    (not-empty (get m "provider")) (assoc :provider (get m "provider"))))

(defn delegate-for
  "The fast-model delegate (for the ask_gemma tool), unless the chosen model is the
  delegate. -> {:api-base :model :api-key :label} or nil."
  [chosen-id]
  (let [reg (load-models)
        did (get reg "delegate" "")]
    (when (and (not= did "") (not= did chosen-id))
      (some (fn [m]
              (when (and (= did (get m "id")) (available? m))
                (assoc (connection m) :label (or (not-empty (get m "label")) did))))
            (get reg "models")))))

(defn ask-options
  "Translate a registry id into wiki.ask/ask options: endpoint, model, key,
  per-model context tuning, the tools toggle, backend extra_body, and the delegate."
  [id]
  (let [m    (resolve-model id)
        tval (get m "tools")]
    (cond-> (connection m)
      (some? (get m "top"))            (assoc :top (get m "top"))
      (some? (get m "per_doc_chars"))  (assoc :per-doc-chars (get m "per_doc_chars"))
      (some? (get m "max_tokens"))     (assoc :max-tokens (get m "max_tokens"))
      (some? (get m "temperature"))    (assoc :temperature (get m "temperature"))
      (some? (get m "max_tool_steps")) (assoc :max-tool-steps (get m "max_tool_steps"))
      (false? tval)                    (assoc :use-tools false) ; a backend that chokes on tools
      (false? (get m "images"))        (assoc :images false) ; a model that cannot see images
      (sequential? tval)               (assoc :allowed-tools tval) ; a named subset
      (seq (get m "extra_body"))       (assoc :extra-body (get m "extra_body"))
      (delegate-for (get m "id"))      (assoc :delegate (delegate-for (get m "id"))))))
