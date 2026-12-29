(ns wiki.browser
  "The program in a page: `wiki.server` itself, compiled to WebAssembly (browser/build.clj),
  answering the requests the page's service worker passes on (site/sw.js). Its files are
  in memory; what it writes is told to the page, which keeps it (site/engine.js)."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [co.fwoar.moldable.models :as models]
            [co.fwoar.moldable.plugin :as plugin]
            [org.httpkit.server :as http]
            [wiki.env :as env]
            [wiki.namespaces :as nss]
            [wiki.server :as server]
            ;; found by name while the program runs (requiring-resolve), so compiled in
            [co.fwoar.moldable.meta] [plugins.openrouter]
            [wiki.frame] [wiki.frame-cleanup] [wiki.frame-collisions] [wiki.frame-judge] [wiki.frame-promote]
            [wiki.frame-resume] [wiki.frame-retry] [wiki.frame-upgrade] [wiki.frame-verify] [wiki.frame-work]
            [wiki.frame-write] [wiki.graph.present] [wiki.graph.store] [wiki.neighbours] [wiki.share]
            [wiki.source-coverage] [wiki.ui-prompt] [wiki.ui-store] [wiki.web])
  (:import (java.io ByteArrayInputStream File InputStream)
           (wiki.browser.host Host Page))
  (:gen-class))

(set! *warn-on-reflection* true)

(def ^:private root (io/file "/kb"))

(defn- latin1 ^String [^bytes bs] (String. bs "ISO-8859-1"))
(defn- octets ^bytes [^String s] (.getBytes s "ISO-8859-1"))

;; ------------------------------------------------------------------ files

(def ^:private known "path -> [modified length] of every file the page has." (atom {}))

(def ^:private made "Made from the other files." #{"graph/db.json" "search-index.json" "index.md"})

(defn- files []
  (let [base (inc (count (str root)))]
    (into {} (for [^File f (file-seq root)
                   ;; (not one still being written, to be moved into place)
                   :when (and (.isFile f) (not (str/ends-with? (.getName f) ".tmp")))]
               [(subs (str f) base) [(.lastModified f) (.length f)]]))))

(defn- keep!
  "Tell the page every file written or removed since it was last told."
  []
  (let [was @known now (files)]
    (reset! known now)
    (doseq [[path stamp] (sort-by (comp some? made key) now) ; (what is made of the others after them)
            :when (not= stamp (was path))]
      (Page/say "file" (json/write-str {:path path}) (latin1 (java.nio.file.Files/readAllBytes (.toPath (io/file root path)))) true))
    (doseq [path (keys was) :when (not (now path))]
      (Page/say "gone" (json/write-str {:path path}) "" false))))

(defn- put! "A file of the site's or one kept, written when it was (`at`, ms)." [{:strs [path body at]}]
  (let [f (io/file root path)]
    (io/make-parents f)
    (java.nio.file.Files/write (.toPath f) (octets body) ^"[Ljava.nio.file.OpenOption;" (make-array java.nio.file.OpenOption 0))
    (.setLastModified f (long at))))

(defn- behind?
  "Is the graph older than a file it is made from? The page was closed before it was made
  again, or the site has a new version."
  []
  (let [of   (files)
        at   (fn [path] (long (first (of path [0]))))]
    (boolean (some (fn [path] (and (not (made path)) (> (long (at path)) (long (at "graph/db.json"))))) (keys of)))))

;; ------------------------------------------------------------------ requests

(def ^:private gone "The requests whose reader has gone." (atom #{}))

(defn- say-body! [id body]
  (let [head (json/write-str {:id id})]
    (cond
      (nil? body)                 nil
      (string? body)              (Page/say "body" head body false)
      (bytes? body)               (Page/say "body" head (latin1 body) true)
      (instance? File body)       (Page/say "body" head (latin1 (java.nio.file.Files/readAllBytes (.toPath ^File body))) true)
      (instance? InputStream body) (with-open [in ^InputStream body] (Page/say "body" head (latin1 (.readAllBytes in)) true))
      :else                       (doseq [part body] (say-body! id part)))))

(defn- say-head! [id {:keys [status headers]}]
  (Page/say "head" (json/write-str {:id id :status (or status 200) :headers headers}) "" false))

(defn- channel [id]
  (reify http/Channel
    (write! [_ data]
      (if (@gone id)
        false
        (do (if (map? data) (do (say-head! id data) (say-body! id (:body data))) (say-body! id data)) true)))
    (end! [_] (swap! gone disj id) (Page/say "end" (json/write-str {:id id}) "" false))))

(defn- answer! [{:strs [id method uri query headers body]}]
  (let [ch   (channel id)
        resp (try (@http/handler (cond-> {:request-method (keyword (str/lower-case method)) :uri uri :query-string query
                                          :headers headers :remote-addr "127.0.0.1" :scheme :http :async-channel ch}
                                   body (assoc :body (ByteArrayInputStream. (octets body)))))
                  (catch Throwable e
                    (.printStackTrace e)
                    {:status 500 :headers {"Content-Type" "text/plain; charset=utf-8"} :body (str e)}))]
    (when-not (identical? ch (:body resp))
      (http/send! ch resp)
      (http/close ch))))

;; ------------------------------------------------------------------ the page's messages

;; A provider is a plugin the framework loads by its name when its key is given. Nothing is
;; compiled here: the ones there are were compiled in, and loading one runs it again.
(alter-var-root #'clojure.core/load
                (fn [load]
                  (fn [& paths]
                    (if (= paths ["/plugins/openrouter"]) (plugins.openrouter__init/load) (apply load paths)))))

(defn- configure!
  "The key the person gave, or none. (No page is summarized by a model as it is read: here
  that would be asked for with a visitor's own key.)"
  [given]
  (env/init! (assoc given "WIKI_SUMMARIES" "off"))
  (models/activate! given))

(defn- start! [{:strs [env]}]
  (let [t (System/currentTimeMillis)]
    (alter-var-root #'nss/*root* (constantly root))
    (reset! known (files))
    ;; compiled in, the provider was registered as the program's own, which would keep its
    ;; plugin from registering it when there is a key
    (swap! @#'plugin/registry update :things (partial filterv #(not= [:provider "openrouter"] [(:kind %) (:id %)])))
    (configure! env)
    (server/start! {:port 8788 :auth? false :nrepl? false :edge-notify? false})
    (when (behind?) (server/reindex!))
    (Page/say "ready" (json/write-str {:ms (- (System/currentTimeMillis) t)}) "" false)
    ;; what is written is kept soon after, whoever wrote it
    (loop [] (Host/sleep 700) (keep!) (recur))))

(defn- hear! [{:strs [op] :as m}]
  (case op
    "file"    (put! m)
    "start"   (Host/spawn #(start! m))
    "env"     (configure! (get m "env"))
    "request" (Host/spawn #(answer! m))
    "gone"    (swap! gone conj (get m "id"))))

(defn -main [& _]
  (Host/install)
  (Host/spawn (fn [] (loop [] (hear! (json/read-str (Page/next))) (recur)))))
