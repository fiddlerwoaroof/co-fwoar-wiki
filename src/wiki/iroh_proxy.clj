(ns wiki.iroh-proxy
  "Localhost HTTP proxy bridging a desktop browser to a remote wiki's Iroh endpoint
  (`wiki serve --iroh`, ALPN moldable/http/1).

  All Iroh capability rules hold unchanged: paired proxy endpoints get their device
  token server-side; unpaired endpoints must supply a capability token (via --token,
  --token-file, WIKI_TOKEN, or browser Authorization/Cookie); anonymous loopback reads
  never leak because every forwarded request arrives over Iroh with its endpoint id."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cli :as cli]
            [wiki.devices :as devices]
            [wiki.env :as env]
            [wiki.namespaces :as nss])
  (:import (clojure.lang Reflector)
           (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io File InputStream OutputStream)
           (java.net InetSocketAddress)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption)
           (java.nio.file.attribute PosixFilePermissions)
           (java.util.concurrent Executors)))

(set! *warn-on-reflection* true)

(def cli-spec
  "Structured CLI specification for `wiki iroh-proxy`."
  {:doc "proxy localhost HTTP to a wiki server's Iroh endpoint (`serve --iroh`) for a desktop browser"
   :positionals [{:name "ticket" :doc "server endpoint ticket (defaults inside a checkout to its own server)"}]
   :options [{:long "--ticket" :arg "TICKET" :doc "server endpoint ticket"}
             {:long "--port" :arg "N" :type :long :doc "localhost HTTP port (default 8789; 0 for ephemeral)"}
             {:long "--bind" :arg "HOST" :doc "local bind address (default 127.0.0.1)"}
             {:long "--key" :arg "FILE" :doc "proxy endpoint secret key file (owner-only 0600)"}
             {:long "--pair" :arg "CODE" :doc "pairing code JSON from `wiki pair --text`"}
             {:long "--token" :arg "TOKEN" :doc "capability token for requests (prefer --token-file or WIKI_TOKEN)"}
             {:long "--token-file" :arg "FILE" :doc "file holding a capability token"}]})

(defn- iroh [sym]
  (or (requiring-resolve (symbol "co.fwoar.moldable-native.iroh" (name sym)))
      (throw (ex-info "Iroh needs co.fwoar/moldable-native on the classpath" {:wiki/error true}))))

(defn- owner-only! [^File f]
  (try (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString "rw-------"))
       (catch UnsupportedOperationException _ nil)))

(defn- load-or-create-key ^bytes [^File f]
  (when-not (Files/exists (.toPath f) (make-array LinkOption 0))
    (when-let [parent (.getParentFile f)] (.mkdirs parent))
    (spit f "")
    (owner-only! f)
    (spit f (apply str (map #(format "%02x" %) ((iroh 'secret-key)))))
    (owner-only! f))
  (let [hex (str/trim (slurp f))]
    (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 hex)))))

(defn- resolve-key ^bytes [key-file pair?]
  (cond
    key-file (load-or-create-key (io/file key-file))
    (or pair? (.exists (nss/file ".wiki-iroh-proxy")))
    (load-or-create-key (nss/file ".wiki-iroh-proxy"))
    :else ((iroh 'secret-key))))

(defn- resolve-token [opts]
  (or (not-empty (str (get opts "--token" "")))
      (when-let [f (get opts "--token-file")]
        (not-empty (str/trim (slurp (io/file f)))))
      (some-> (env/get "WIKI_TOKEN") str/trim not-empty)))

(defn- parse-pair-code [raw]
  (when (seq raw)
    (try
      (let [m (json/read-str (str/trim raw))]
        (when-not (and (string? (m "ticket")) (string? (m "pair")))
          (throw (ex-info "pairing code must be JSON with \"ticket\" and \"pair\"" {:wiki/error true :exit 2})))
        m)
      (catch Exception e
        (if (:wiki/error (ex-data e))
          (throw e)
          (throw (ex-info (str "invalid pairing code: " (ex-message e)) {:wiki/error true :exit 2})))))))

(defn- local-server-ticket []
  (when (.exists (nss/file ".wiki-iroh"))
    (let [id (devices/server-id)]
      ((iroh 'id-ticket) id (devices/relay id)))))

(def ^:private hop-by-hop
  #{"connection" "keep-alive" "proxy-authenticate" "proxy-authorization"
    "te" "trailer" "transfer-encoding" "upgrade"})

(def ^:private signin-html
  "Minimal sign-in page shown on a 403 browser GET when no capability cookie is present,
  supporting both `#cap=<token>` URL fragments and interactive token entry."
  (str "<!doctype html><html><head><meta charset=\"utf-8\">"
       "<title>Sign in — wiki over Iroh</title>"
       "<style>body{font-family:system-ui,sans-serif;max-width:34rem;margin:4rem auto;padding:0 1rem;color:#222}"
       "input{width:100%;padding:.5rem;font:inherit;margin:.5rem 0}button{padding:.5rem 1rem;font:inherit}</style>"
       "</head><body><h1>Sign in required</h1>"
       "<p>This proxy is not paired for anonymous reads. Sign in with a capability token:</p>"
       "<form id=\"f\"><input id=\"tok\" type=\"password\" placeholder=\"wk1_...\" autocomplete=\"off\">"
       "<button type=\"submit\">Sign in</button></form>"
       "<p id=\"err\" style=\"color:#a00\"></p>"
       "<script>"
       "async function signIn(t){"
       "const r=await fetch('/api/session',{method:'POST',headers:{'Content-Type':'application/json','Authorization':'Bearer '+t},body:JSON.stringify({token:t})});"
       "if(r.ok){location.reload();return;}"
       "const j=await r.json().catch(()=>({error:'Sign-in failed'}));"
       "document.getElementById('err').textContent=j.error||('HTTP '+r.status);"
       "}"
       "(function(){const m=/^#cap=(.+)$/.exec(location.hash);"
       "if(m){history.replaceState(null,'',location.pathname+location.search);signIn(decodeURIComponent(m[1]));}})();"
       "document.getElementById('f').addEventListener('submit',e=>{e.preventDefault();const t=document.getElementById('tok').value.trim();if(t)signIn(t);});"
       "</script></body></html>"))

(defn- drain-body! [body]
  (when (instance? InputStream body)
    (try (.close ^InputStream body) (catch Exception _ nil))))

(defn- copy-body! [^HttpExchange ex status method body]
  (let [bodyless? (or (= "HEAD" (str/upper-case method)) (#{204 304} (long status)))]
    (if bodyless?
      (do (drain-body! body)
          (.sendResponseHeaders ex (int status) -1))
      (do (.sendResponseHeaders ex (int status) 0)
          (with-open [^OutputStream out (.getResponseBody ex)]
            (cond
              (instance? InputStream body)
              (with-open [^InputStream in body]
                (let [buf (byte-array 8192)]
                  (loop []
                    (let [n (.read in buf)]
                      (when-not (neg? n)
                        (.write out buf 0 n)
                        (.flush out)
                        (recur))))))
              (bytes? body) (when (pos? (alength ^bytes body)) (.write out ^bytes body) (.flush out))
              (string? body) (let [bs (.getBytes ^String body StandardCharsets/UTF_8)]
                               (when (pos? (alength bs)) (.write out bs) (.flush out)))))))))

(defn proxy-handler
  "An HttpHandler forwarding requests via `exchange-fn` (fn [{:keys [method target headers body]}]
  -> {:status :headers :body <InputStream|bytes|String>}). If `:token` is provided and
  the incoming request has no Authorization or Cookie header, injects `Authorization: Bearer <token>`."
  ^HttpHandler [exchange-fn {:keys [token]}]
  (reify HttpHandler
    (handle [_ ex]
      (let [method  (.getRequestMethod ex)
            uri     (.getRequestURI ex)
            target  (let [p (or (not-empty (.getRawPath uri)) "/")
                          q (.getRawQuery uri)]
                      (cond-> p q (str "?" q)))
            headers (reduce (fn [m [^String k vs]]
                              (let [lk (str/lower-case k)]
                                (if (or (hop-by-hop lk) (= "content-length" lk))
                                  m
                                  (assoc m lk (str/join ", " vs)))))
                            {} (.entrySet (.getRequestHeaders ex)))
            has-client-auth? (or (contains? headers "authorization") (contains? headers "cookie"))
            headers (cond-> headers
                      (and token (not has-client-auth?)) (assoc "authorization" (str "Bearer " token)))
            body    (with-open [^InputStream in (.getRequestBody ex)] (.readAllBytes in))]
        (try
          (let [{:keys [status headers body]} (exchange-fn {:method method :target target :headers headers :body body})
                status (long (or status 502))]
            (if (and (= 403 status)
                     (= "GET" (str/upper-case method))
                     (not has-client-auth?)
                     (some-> (.getFirst (.getRequestHeaders ex) "Accept") str/lower-case (str/includes? "text/html")))
              (do (drain-body! body)
                  (.set (.getResponseHeaders ex) "Content-Type" "text/html; charset=utf-8")
                  (.set (.getResponseHeaders ex) "Cache-Control" "no-store")
                  (copy-body! ex 403 method signin-html))
              (do (let [resp-headers (.getResponseHeaders ex)]
                    (doseq [[k v] headers
                            :let [lk (str/lower-case (name k))]
                            :when (and (not (hop-by-hop lk)) (not= "content-length" lk))
                            v (if (sequential? v) v [v])]
                      (.add resp-headers (name k) (str v))))
                  (copy-body! ex status method body))))
          (catch Throwable t
            (let [bs (.getBytes (str "Bad Gateway: " (or (ex-message t) (.getName (class t)))) StandardCharsets/UTF_8)]
              (.set (.getResponseHeaders ex) "Content-Type" "text/plain; charset=utf-8")
              (copy-body! ex 502 method bs))))))))

(defn- ticket->addr
  "The address a ticket names. The Iroh binding is looked up as this is called: it comes with
  co.fwoar/moldable-native, which a knowledge base that serves only over HTTP does not have,
  and this namespace is loaded with every command."
  [^String ticket]
  (try (-> (Class/forName "computer.iroh.EndpointTicket")
           (Reflector/getStaticField "Companion")
           (Reflector/invokeInstanceMethod "fromString" (object-array [(str/trim ticket)]))
           (Reflector/invokeInstanceMethod "endpointAddr" (object-array 0)))
       (catch ClassNotFoundException _
         (throw (ex-info "an endpoint ticket is read by the Iroh binding: add co.fwoar/moldable-native to deps.edn" {:wiki/error true :exit 2})))
       (catch Exception e
         (throw (ex-info (str "invalid endpoint ticket: " (ex-message e)) {:wiki/error true :exit 2})))))

(defn start!
  "Start the localhost Iroh HTTP proxy -> {:port :bind :url :endpoint-id :stop}."
  [{:keys [ticket key-bytes pair token port bind] :or {port 8789 bind "127.0.0.1"}}]
  (let [endpoint-fn (iroh 'endpoint)
        await-fn    (iroh 'await)
        alpn        @(iroh 'alpn)
        ep-id-fn    (iroh 'endpoint-id)
        exchange-fn (iroh 'exchange-stream)
        ep          (endpoint-fn {:secret-key key-bytes :alpns [alpn] :preset :n0})
        id          (ep-id-fn key-bytes)
        addr        (ticket->addr ticket)
        conn-atom   (atom nil)
        connect!    (fn [] (await-fn ep "connect" addr (.getBytes ^String alpn StandardCharsets/UTF_8)))
        with-conn   (fn [req]
                      (let [idemp? (#{"GET" "HEAD"} (str/upper-case (str (:method req))))
                            get-c  #(locking conn-atom
                                      (or @conn-atom (reset! conn-atom (connect!))))]
                        (try
                          (exchange-fn (get-c) req)
                          (catch Throwable t
                            (locking conn-atom (reset! conn-atom nil))
                            (if idemp?
                              (exchange-fn (get-c) req)
                              (throw t))))))
        _           (when pair
                      (let [{:keys [status body]} (with-conn {:method "POST" :target "/api/pair"
                                                              :headers {"authorization" (str "Bearer " (pair "pair"))
                                                                        "content-type" "application/json"}
                                                              :body (.getBytes (json/write-str {"name" "iroh-proxy"}) StandardCharsets/UTF_8)})
                            resp-str (with-open [^InputStream in body] (String. (.readAllBytes in) StandardCharsets/UTF_8))]
                        (when-not (= 200 status)
                          (.close ^java.lang.AutoCloseable ep)
                          (throw (ex-info (str "pairing failed (HTTP " status "): " resp-str) {:wiki/error true :exit 1})))))
        server      (HttpServer/create (InetSocketAddress. ^String bind (int port)) 0)
        actual-port (.getPort (.getAddress server))]
    (.createContext server "/" (proxy-handler with-conn {:token token}))
    (.setExecutor server (Executors/newVirtualThreadPerTaskExecutor))
    (.start server)
    {:port actual-port
     :bind bind
     :url (str "http://" bind ":" actual-port "/")
     :endpoint-id id
     :stop (fn []
             (.stop server 0)
             (when-let [c @conn-atom]
               (try (.close ^java.lang.AutoCloseable c) (catch Exception _ nil)))
             (try (await-fn ep "shutdown") (catch Exception _ nil))
             (.close ^java.lang.AutoCloseable ep))}))

(defn run
  "CLI entry point for `bin/wiki iroh-proxy`."
  [args]
  (cli/handle!
   "iroh-proxy" cli-spec args
   (fn [{:keys [pos opts]}]
     (let [pair   (parse-pair-code (opts "--pair"))
           ticket (or (opts "--ticket")
                      (first pos)
                      (when pair (pair "ticket"))
                      (local-server-ticket))
           _      (when-not (seq ticket)
                    (throw (ex-info "give an endpoint ticket (--ticket / positional / --pair) or run inside a checkout with .wiki-iroh"
                                    {:wiki/error true :exit 2})))
           port   (or (opts "--port") 8789)
           bind   (or (opts "--bind") "127.0.0.1")
           key    (resolve-key (opts "--key") (boolean pair))
           token  (resolve-token opts)
           proxy  (start! {:ticket ticket :key-bytes key :pair pair :token token :port port :bind bind})
           done   (promise)]
       (println (str "iroh-proxy listening on " (:url proxy)))
       (println (str "proxy endpoint " (:endpoint-id proxy)
                     (if pair " (paired)" " — pair with `wiki device add` or pass --token/--token-file/WIKI_TOKEN")))
       (flush)
       (.addShutdownHook (Runtime/getRuntime)
                         (Thread. ^Runnable (fn []
                                              ((:stop proxy))
                                              (deliver done 0))))
       @done))))
