(ns wiki.ui.ask
  "The Ask view's behaviour: a question put to the wiki (POST /api/ask) and its
  answer streamed into the frame the :ask component drew. (It was ported from
  the hand-written viewer's askQuestion, since deleted: viewer/app.js's
  askQuestion now only calls this.)

  The frame and the toolbar that follows an answer are components (wiki.ui: :ask,
  :ask-actions), drawn here by their own code, since nothing of them needs the
  server. What streams is the script's: the pages the answer was seeded from, the
  model's thinking, each page it reads, a reviewer's notes, the answer (its
  Markdown drawn as it grows, by the program's own engine), and what it cost.
  The toolbar's two buttons are gadgets: `ask-refine` hands the answer to
  another model, `ask-file` files it as a page."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.client :as client]
            [co.fwoar.moldable.ui :as ui]
            [co.fwoar.moldable.dom :as dom :refer [$]]
            [wiki.ui.math :as math]
            [wiki.ui.page :as page]))

(defonce ^:private abort (atom nil)) ; the stream in flight: a new question ends it

(defonce ^{:doc "The answer in hand: {:question :model :label :answer :chain :draft-ref}."}
  asked (atom nil))

(defn- models
  "The model registry the viewer loaded (/api/models), as data."
  []
  (js->clj (or (some-> js/state (unchecked-get "models") (unchecked-get "models")) #js [])))

(defn- model-label [id]
  (some #(when (= id (get % "id")) (get % "label")) (models)))

(defn- escape
  "The viewer's escapeHtml: & < > \" (an apostrophe is left)."
  [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(defn- markdown! [el text]
  (dom/html! el (page/answer-html text))
  (math/typeset! el))

(defn- actions!
  "The toolbar under a finished answer, drawn by its component."
  []
  (when-let [box ($ "#ask-actions")]
    (when @asked
      (set! (.-hidden box) false)
      (dom/html! box (ui/draw-component
                      :ask-actions
                      {:source  (ui/rows-source :models ["id" "label" "role"]
                                                (vec (for [m (models) :when (get m "available")]
                                                       [(get m "id") (get m "label") (get m "role")])))
                       :current (:model @asked)
                       ;; the name to propose for the page: the refined page's own, else from the question
                       :suggest (let [{:keys [draft-ref question]} @asked]
                                  (if (seq draft-ref)
                                    draft-ref
                                    (->> (str/split (-> (str/lower-case (or question ""))
                                                        (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-+|-+$" ""))
                                                    #"-")
                                         (take 8) (str/join "-"))))}
                      {})))))

(defn- on-event!
  "One event of the stream, shown. `run` is this stream's own state: {:answer
  :commentary :metrics :started :queued}."
  [run ev]
  (let [status ($ "#ask-status")
        reasoning ($ "#ask-reasoning")
        commentary ($ "#ask-commentary")
        metrics! (fn [done?]
                   (let [m (:metrics @run)
                         n (fn [k] (.toLocaleString (get m k)))
                         bits (cond-> []
                                (and m (get m "total_tokens") (not= 0 (get m "total_tokens")))
                                (conj (str (n "total_tokens") " tok"
                                           (when (and (get m "prompt_tokens") (not= 0 (get m "prompt_tokens")))
                                             (str " (" (n "prompt_tokens") " in / " (n "completion_tokens") " out)"))))
                                (and m (get m "cost") (not= 0 (get m "cost")))
                                (conj (str "$" (.toFixed (get m "cost") 4)))
                                (and m (> (get m "calls" 0) 1))
                                (conj (str (get m "calls") " calls"))
                                done?
                                (conj (str (.toFixed (/ (- (.now js/performance) (:started @run)) 1000) 1) "s")))]
                     (when (seq bits)
                       (let [el ($ "#ask-metrics")]
                         (set! (.-hidden el) false)
                         (dom/text! el (str/join " · " bits))))))
        answer! (fn []
                  (swap! run assoc :queued false)
                  (when-let [el ($ "#ask-answer")] (markdown! el (:answer @run))))]
    (case (get ev "type")
      "meta"
      (do (dom/html! ($ "#ask-cands")
                     (str "<span class=\"ask-label\">seeded from</span>"
                          (apply str (for [c (get ev "candidates")]
                                       (str "<a href=\"/" (js/encodeURIComponent (get c "ref")) "\">" (escape (get c "title")) "</a>")))))
          (dom/text! status (str (get ev "model") " · reading the wiki…")))

      "reasoning"
      (let [body ($ "#ask-reasoning-body")]
        (set! (.-hidden reasoning) false)
        (set! (.-open reasoning) true)
        (set! (.-textContent body) (str (.-textContent body) (get ev "text")))
        (set! (.-scrollTop body) (.-scrollHeight body)))

      "tool_call"
      (let [tools ($ "#ask-tools")
            args  (get ev "arguments")
            arg   (or (not-empty (get args "ref")) (not-empty (get args "query")) "")
            tool  (get ev "name")
            link  (fn [ref] (str "<a href=\"/" (js/encodeURIComponent ref) "\">" (escape ref) "</a>"))
            li    (.createElement js/document "li")]
        (set! (.-hidden tools) false)
        (set! (.-id li) (str "tc-" (get ev "id")))
        (set! (.-className li) "ask-tool")
        (dom/html! li (str "<span class=\"ask-tool-time mono\">" (subs (.toTimeString (js/Date.)) 0 8) "</span> "
                           "<span class=\"ask-tool-verb\">"
                           (case tool "read_page" "read" "search_wiki" "search" "ask_gemma" "ask·gemma" tool)
                           "</span> "
                           (case tool
                             "read_page" (link arg)
                             "ask_gemma" (str (link (or (get args "ref") "")) " <code>" (escape (or (get args "prompt") "")) "</code>")
                             (str "<code>" (escape arg) "</code>"))
                           " <span class=\"ask-tool-stat\">…</span>"))
        (.appendChild tools li))

      "tool_result"
      (when-let [stat ($ (str "#tc-" (js/CSS.escape (get ev "id")) " .ask-tool-stat"))]
        (dom/text! stat (if (some? (get ev "chars")) (str (.toLocaleString (get ev "chars")) " chars") "done")))

      "answer"
      (do (swap! run update :answer str (get ev "text"))
          (when @asked (swap! asked assoc :answer (:answer @run)))
          (dom/text! status "")
          ;; drawn at most once a frame, however fast it streams
          (when-not (:queued @run)
            (swap! run assoc :queued true)
            (js/requestAnimationFrame answer!)))

      "commentary"
      (do (swap! run update :commentary str (get ev "text"))
          (set! (.-hidden commentary) false)
          (set! (.-open commentary) true)
          (markdown! ($ "#ask-commentary-body") (:commentary @run))
          (dom/text! status "reviewing…"))

      "metrics" (do (swap! run assoc :metrics ev) (metrics! false))
      "notice"  (dom/text! status (get ev "message"))
      "error"   (dom/html! status (str "<span class=\"ask-err\">✗ " (escape (get ev "message")) "</span>"))

      "done"
      (do
        ;; a reviewer that never submitted an answer left it in its notes: that is the answer
        (when (and (str/blank? (:answer @run)) (not (str/blank? (:commentary @run))))
          (swap! run assoc :answer (:commentary @run))
          (set! (.-hidden commentary) true))
        (answer!)
        (dom/text! status "")
        (.removeAttribute reasoning "open") ; the thoughts fold away, still there
        (dom/text! ($ reasoning "summary") "reasoning")
        (set! (.-open commentary) false)
        (metrics! true)
        (when @asked (swap! asked assoc :answer (:answer @run)))
        (when-not (str/blank? (:answer @run)) (actions!)))

      nil)))

(defn stream!
  "Put a question to the wiki and stream the answer into the :ask frame on the
  page. `opts`: {\"model\" \"draft\" \"draftRef\" \"priorLabel\" \"instruction\"} —
  a draft makes it a review: a deeper model grounds and improves it."
  [q opts]
  (when-let [c @abort] (.abort c))
  (let [ctrl   (js/AbortController.)
        run    (atom {:answer "" :commentary "" :metrics nil :queued false :started (.now js/performance)})
        status ($ "#ask-status")
        body   (into {} (remove (comp (fn [v] (or (nil? v) (= "" v))) val)
                                {"q" q "model" (get opts "model") "draft" (get opts "draft")
                                 "draft_ref" (get opts "draftRef") "prior_model" (get opts "priorLabel")
                                 "instruction" (get opts "instruction")}))
        fail   (fn [e]
                 (when-not (= "AbortError" (.-name e))
                   (dom/html! status (str "<span class=\"ask-err\">✗ " (escape (.-message e)) "</span>"))))
        frames (fn frames [buf]
                 ;; whole frames are taken off the front; what is left waits for more
                 (let [i (.indexOf buf "\n\n")]
                   (if (neg? i)
                     buf
                     (do (when-let [line (some #(when (str/starts-with? % "data:") %) (str/split (subs buf 0 i) #"\n"))]
                           (try (on-event! run (js->clj (js/JSON.parse (str/trim (subs line 5)))))
                                (catch :default _ nil))) ; a malformed frame is passed over
                         (recur (subs buf (+ i 2)))))))]
    (reset! abort ctrl)
    (dom/text! status "consulting the wiki…")
    ;; (the whole stream is the page's work, to its last frame: until it ends, the page
    ;; is not done drawing — what a test waits for)
    (client/busy!
     (-> (js/fetch "/api/ask" #js {:method "POST"
                                  :headers #js {"Content-Type" "application/json"}
                                  :body (js/JSON.stringify (clj->js body))
                                  :signal (.-signal ctrl)})
        (.then (fn [res]
                 (when (or (not (.-ok res)) (nil? (.-body res)))
                   (throw (js/Error. (str "server returned " (.-status res)))))
                 (let [reader  (.getReader (.-body res))
                       decoder (js/TextDecoder.)]
                   ((fn pump [buf]
                      (-> (.read reader)
                          (.then (fn [chunk]
                                   (when-not (.-done chunk)
                                     (pump (frames (str buf (.decode decoder (.-value chunk) #js {:stream true}))))))))) 
                    ""))))
        (.catch fail)
        (.finally (fn [] (when (= ctrl @abort) (reset! abort nil))))))))

(defn ask!
  "The viewer's Ask view: the question shown in its frame, and the answer
  streamed into it. `opts` as `stream!`, and \"chain\": the models (or the page)
  the draft has passed through. The model is `opts`' \"model\" and no other: with
  none named nothing is asked (whoever calls says which; no picker is looked for)."
  [q opts]
  (when-let [model (not-empty (str (get opts "model")))]
   (let [label (or (model-label model) model)
        chain (conj (vec (get opts "chain")) label)]
    (dom/current! {:kind "ask" :view "page"})
    (reset! asked {:question q :model model :label label :answer "" :chain chain
                   :draft-ref (or (get opts "draftRef") "")})
    (dom/text! ($ "#kicker") "query")
    (set! (.-title js/document) (str "“" q "” — llm-wiki"))
    (dom/html! ($ "#backlinks") "")
    (js/markActive nil nil)
    (dom/set-content! (ui/draw-component :ask {:query {:value (str "=" q)}} {}))
    ;; what the frame's gadgets need of the shell: a mark that this UI is showing
    (when-let [pb ($ "#page-behaviours")]
      (when-not (dom/drawn? pb) (dom/remember! pb))
      (dom/draw! pb (ui/behaviour-mark "ask" {:asked "1"})))
    (when (> (count chain) 1)
      (let [c ($ "#ask-chain")]
        (set! (.-hidden c) false)
        (dom/text! c (str "↪ " (str/join " → " chain)))))
    (stream! q (assoc opts "model" model)))))

(defn refine!
  "Hand the answer in hand to the model chosen beside the button, with the note
  typed there: a further pass over the same question."
  []
  (when-let [{:keys [question answer draft-ref label chain]} @asked]
    (ask! question {"model" (some-> ($ "#ask-refine-model") .-value)
                    "draft" answer
                    "draftRef" draft-ref ; the same page across passes
                    "priorLabel" label
                    "instruction" (str/trim (or (some-> ($ "#ask-refine-note") .-value) ""))
                    "chain" chain})))

(defn file!
  "File the answer in hand as a page of the wiki (POST /api/file-answer) under
  `ref` — a refined page's own name saves over it — and open it."
  [ref]
  (when-let [{:keys [question answer draft-ref label]} @asked]
    (let [ref (str/trim (str ref))]
      (when (and (seq ref) (not (str/blank? answer)))
        (let [btn ($ "#ask-file-go")
              reset (fn [] (when btn (set! (.-disabled btn) false) (dom/text! btn "save to wiki ↓")))]
          (when btn (set! (.-disabled btn) true) (dom/text! btn "saving…"))
          (-> (js/fetch "/api/file-answer"
                        #js {:method "POST"
                             :headers #js {"Content-Type" "application/json"}
                             :body (js/JSON.stringify
                                    (clj->js {:ref ref
                                              :title (let [t (str/replace ref "-" " ")]
                                                       (str (str/upper-case (subs t 0 (min 1 (count t)))) (subs t (min 1 (count t)))))
                                              :question question
                                              :answer answer
                                              :model label
                                              ;; saving over the refined page overwrites it
                                              :overwrite (= ref draft-ref)}))})
              (.then (fn [res]
                       (-> (.json res)
                           (.then (fn [out]
                                    (when-not (.-ok res)
                                      (throw (js/Error. (or (unchecked-get out "error") (str "HTTP " (.-status res))))))
                                    (doseq [w (array-seq (or (unchecked-get out "warnings") #js []))]
                                      (js/console.warn "file-answer:" w))
                                    (.pushState js/history nil "" (str "/" (js/encodeURIComponent (unchecked-get out "ref"))))
                                    (js/route))))))
              (.catch (fn [e]
                        (page/tell! "Save to the wiki" (str "Could not file the answer: " (.-message e)) btn)
                        (reset)))))))))

(defn attach!
  "A UI shown alone that holds the :ask-stream behaviour: its question, once
  there is one and a model has been chosen in that UI, is put to that model —
  once. (The mark carries both; no picker elsewhere on the page is read.)"
  [root]
  (when-let [mark ($ root "[data-behaviour=\"ask\"]")]
    (let [q     (dom/data mark "q")
          model (dom/data mark "model")]
      (when (and (seq q) (seq model) (nil? (dom/data mark "asked")))
        (dom/data! mark "asked" "1")
        (reset! asked {:question q :model model :label (or (model-label model) model)
                       :answer "" :chain [] :draft-ref ""})
        (stream! q {"model" model})))))
