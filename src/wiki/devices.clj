(ns wiki.devices
  "Native devices, reaching the server over Iroh (co.fwoar.moldable-native.iroh).

  A device is known by its Iroh endpoint id, which the connection proves (the public
  half of the device's secret key). The id grants nothing itself: it selects the
  device's capability from the registry, `.wiki-devices` — {endpoint-id {\"token\"
  \"added\"}} — and the transport presents that token for every request on the
  connection. What a device may do and what it is called are what its token says
  (`allow`, `note device <name>`) and are written nowhere else, so nothing beside
  the token can disagree with it: `device modify` mints it a new one. Each device's token carries `endpoint <id>`, so it holds for that
  device's connection and nowhere else, and `cap revoke` (or `device remove`) takes a
  lost device away. The registry is a secret, like `.wiki-secret`: never committed,
  never printed.

  Pairing is the one step that needs a person. `wiki pair` shows the operator, on their
  own screen, a QR code holding the server's ticket and a pairing token: it allows only
  `pair`, once, for ten minutes, and names the operations the device will get
  (`mode device <ops>`). The device connects and presents it to POST /api/pair; the
  server records the endpoint, mints the device's own token into the registry, and
  revokes the pairing token. The device never holds a bearer token.

  The server's own key is `.wiki-iroh` (a secret too): with it, anyone could pose as
  this server to the devices paired with it.

  The relay the running endpoint is at home on is `.wiki-iroh-relay` ({\"id\" \"relay\"}),
  written by `serve --iroh` as it learns it. `wiki pair` puts it in the code's ticket, so
  a device goes straight to the relay, from anywhere, instead of waiting on discovery;
  and the device keeps that ticket as its server. Not a secret (the ticket says it to
  whoever scans it), but this machine's: never committed."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.namespaces :as nss])
  (:import (java.nio.file Files LinkOption)
           (java.nio.file.attribute PosixFilePermissions)
           (java.time Instant)))

(defn- granted
  "The operations a device is given: those the operator names, and none by default —
  a device reads only if `read` is granted explicitly (`--allow read,annotate`)."
  [ops]
  (or (seq ops)
      (throw (ex-info "name what the device may do: --allow read (and annotate, edit … as wanted)"
                      {:wiki/error true :status 400}))))

(defn- registry-file [] (nss/file ".wiki-devices"))

(defn- owner-only! [f]
  (try (Files/setPosixFilePermissions (.toPath (io/file f)) (PosixFilePermissions/fromString "rw-------"))
       (catch UnsupportedOperationException _ nil)))

(defn- write-secret! [f text]
  (let [f (io/file f)]
    (when-not (.exists f) (spit f "") (owner-only! f))
    (spit f text)
    (owner-only! f)))

(defn all
  "The registry: {endpoint-id {\"token\" \"added\"}}."
  []
  (let [f (registry-file)]
    (if (.exists f) (json/read-str (slurp f)) {})))

(defn- save!
  "Write the registry: of each device only its token and when it was paired (a
  registry from before held its name and operations too, copies of what the token
  says that could differ from it)."
  [m]
  (write-secret! (registry-file)
                 (json/write-str (into (sorted-map) (map (fn [[id e]] [id (select-keys e ["token" "added"])])) m)
                                 :indent true)))

(defn token
  "The capability a paired endpoint's requests carry, or nil for one not paired."
  [endpoint-id]
  (get-in (all) [endpoint-id "token"]))

(defn ops
  "The operations a paired endpoint's token allows it, in the keeper's order; none
  for an endpoint not paired or a token that is no longer this server's."
  [endpoint-id]
  (let [t (some-> (token endpoint-id) cap/decode)]
    (if (and t (cap/authentic? t))
      (vec (cap/allowed-ops (:caveats t) {:endpoint endpoint-id}))
      [])))

(defn device-name
  "What a paired endpoint is called: its token's `note device <name>`."
  [endpoint-id]
  (some (fn [c] (second (re-matches #"note device (.*)" c)))
        (:caveats (some-> (token endpoint-id) cap/decode))))

(defn- described
  "What is said of a paired endpoint, without its token."
  [endpoint-id]
  {"name" (device-name endpoint-id) "ops" (ops endpoint-id) "added" (get-in (all) [endpoint-id "added"])})

(defn- endpoint-id? [s]
  (boolean (re-matches #"[0-9a-f]{64}" (str s))))

(defn add!
  "Pair an endpoint: mint its token (its operations, bound to the endpoint) into the
  registry -> what is recorded of it, without the token."
  [endpoint-id {:keys [ops name added]}]
  (when-not (endpoint-id? endpoint-id)
    (throw (ex-info "an endpoint id is 64 hexadecimal characters" {:status 400})))
  (let [ops   (vec (granted ops))
        unknown (remove (set cap/ops) ops)]
    (when (seq unknown) (throw (ex-info (str "no such operation: " (str/join ", " unknown)) {:status 400})))
    (when (some #{"pair"} ops) (throw (ex-info "a device is not given `pair`" {:status 400})))
    (let [name  (or (not-empty (str name)) (subs endpoint-id 0 10))
          t     (cap/mint [(str "allow " (str/join "," ops)) (str "endpoint " endpoint-id) (str "note device " name)])
          entry {"token" t "added" (or added (str (Instant/now)))}]
      ;; a device paired again replaces its old token, which is revoked
      (when-let [old (token endpoint-id)] (some-> (cap/decode old) :id cap/revoke!))
      (save! (assoc (all) endpoint-id entry))
      (described endpoint-id))))

(defn modify!
  "Give a paired endpoint a new token with `ops` (and `name`, else the one it has):
  the old token is revoked, and the device's next request carries the new one -> what
  is recorded of it, or nil for an endpoint not paired."
  [endpoint-id {:keys [ops name]}]
  (when-let [entry (get (all) endpoint-id)]
    (add! endpoint-id {:ops ops
                       :name (or (not-empty (str name)) (device-name endpoint-id))
                       :added (get entry "added")})))

(defn remove!
  "Unpair an endpoint: revoke its token and forget it -> whether it was paired."
  [endpoint-id]
  (if-let [t (token endpoint-id)]
    (do (some-> (cap/decode t) :id cap/revoke!)
        (save! (dissoc (all) endpoint-id))
        true)
    false))

(defn- refuse [message]
  (throw (ex-info message {:wiki/error true :status 400})))

(defn- called
  "A paired device as a person reads it: its name, and as much of its id as `list` prints."
  [endpoint-id]
  (str (device-name endpoint-id) " (" (subs endpoint-id 0 16) "…)"))

(defn find-device
  "The endpoint id of the paired device a person named: by its name, by its whole id, or
  by the beginning of it as `list` prints it (with its … or without). Throws, saying which
  devices there are, where it names none or more than one."
  [text]
  (let [said   (str/trim (str text))
        prefix (str/lower-case (str/trim (str/replace said "…" "")))
        ids    (sort (keys (all)))
        named  (filter #(= (str/lower-case said) (str/lower-case (str (device-name %)))) ids)
        begun  (when (re-matches #"[0-9a-f]{4,64}" prefix) (filter #(str/starts-with? % prefix) ids))
        ;; a whole id is that device, whatever another is called
        found  (or (seq (filter #(= prefix %) ids)) (distinct (concat named begun)))
        listed (fn [ids] (str/join ", " (map called ids)))]
    (cond
      (= 1 (count found)) (first found)
      (seq found)         (refuse (str "more than one device is " (pr-str said) ": " (listed found)
                                       ". Give more of the id."))
      (empty? ids)        (refuse "no paired devices")
      :else               (refuse (str "no paired device is " (pr-str said) ". Paired: " (listed ids))))))

(defn allowing
  "The operations `--allow` asks for a device that has `held`: those it names; or, where
  each is written with a +, those besides what it has (`+design`). nil for none named."
  [held text]
  (when-let [asked (seq (remove str/blank? (map str/trim (str/split (str text) #","))))]
    (let [more (filter #(str/starts-with? % "+") asked)]
      (cond
        (empty? more)                    (vec asked)
        (= (count more) (count asked))   (vec (distinct (concat held (map #(subs % 1) more))))
        :else (refuse "write every operation with a + (added to what the device has), or none (all it is to have)")))))

(defn pairing-token
  "A token that pairs one device, once, before `expires` (an Instant), with `ops`."
  [{:keys [ops expires]}]
  (cap/mint ["allow pair" "once" (str "before " (or expires (.plusSeconds (Instant/now) 600)))
             (str "mode device " (str/join "," (granted ops))) "note pairing"]))

(defn pair!
  "The device at `endpoint-id` presents a pairing token -> what is recorded of it.
  The token must be this server's, unrevoked, allow `pair` and hold while spent; it
  is revoked as it is used."
  [token-text endpoint-id device-name]
  (let [t (some-> token-text cap/decode)]
    (cond
      (not (endpoint-id? endpoint-id)) (throw (ex-info "pairing is over Iroh: the device's endpoint is not known" {:status 400}))
      (not (and t (cap/authentic? t))) (throw (ex-info "invalid, used or revoked pairing token" {:status 401}))
      (not (cap/permits? t {:op "pair" :spend true})) (throw (ex-info "this token does not pair a device" {:status 403}))
      :else
      (let [ops (some (fn [c] (when-let [[_ ops] (re-matches #"mode device (.*)" c)] (str/split ops #","))) (:caveats t))]
        ;; spent before it is used: a second presentation finds it revoked
        (cap/revoke! (:id t))
        (add! endpoint-id {:ops ops :name device-name})))))

;; ------------------------------------------------------------ the server's key

(defn iroh-key
  "The server's Iroh secret key (32 bytes), from .wiki-iroh, made with `generate`
  (fn [] -> bytes) and kept (readable by its owner only) the first time."
  ^bytes [generate]
  (let [f (nss/file ".wiki-iroh")]
    (when-not (Files/exists (.toPath f) (make-array LinkOption 0))
      (write-secret! f (apply str (map #(format "%02x" %) (generate)))))
    (let [hex (str/trim (slurp f))]
      (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 hex))))))

(defn- iroh [sym]
  (or (requiring-resolve (symbol "co.fwoar.moldable-native.iroh" (name sym)))
      (throw (ex-info "Iroh needs co.fwoar/moldable-native on the classpath" {}))))

(defn server-id "This server's endpoint id." [] ((iroh 'endpoint-id) (iroh-key (iroh 'secret-key))))

;; ------------------------------------------------------------ QR, in a terminal

(defn qr-lines
  "Text as a QR code drawn in a terminal: two rows of modules to a line, in half
  blocks, with its quiet zone."
  [text]
  (let [writer (com.google.zxing.qrcode.QRCodeWriter.)
        m      (.encode writer ^String text com.google.zxing.BarcodeFormat/QR_CODE 0 0
                        {com.google.zxing.EncodeHintType/MARGIN (int 2)})
        w (.getWidth m) h (.getHeight m)
        dark? (fn [x y] (and (< y h) (.get m x y)))]
    (for [y (range 0 h 2)]
      (apply str (for [x (range w)]
                   (case [(dark? x y) (dark? x (inc y))]
                     [true true] " " [true false] "▄" [false true] "▀" [false false] "█"))))))

;; ------------------------------------------------------------ the commands

;; ------------------------------------------------------------ the server's relay

(defn- relay-file [] (nss/file ".wiki-iroh-relay"))

(defn note-relay!
  "The relay the endpoint `id` is at home on, as `serve --iroh` learns it."
  [id relay]
  (let [f (relay-file)]
    (when-not (= {"id" id "relay" relay} (try (json/read-str (slurp f)) (catch Exception _ nil)))
      (spit f (str (json/write-str {"id" id "relay" relay}) "\n")))))

(defn relay
  "The relay this server's endpoint `id` was last at home on, or nil (never served, or
  the key changed since)."
  [id]
  (let [{r "relay" i "id"} (try (json/read-str (slurp (relay-file))) (catch Exception _ nil))]
    (when (and (= id i) (string? r) (seq r)) r)))

(def pair-spec
  "Structured CLI specification for `wiki pair`."
  {:doc "a QR code, on your own screen, that pairs one device with this server over Iroh (needs `serve --iroh`)"
   :positionals []
   :options [{:long "--allow" :arg "OPS" :doc "comma-separated operations granted to the device"}
             {:long "--expires" :arg "WHEN" :doc "expiry interval or ISO instant (default: 10m)"}
             {:long "--text" :doc "also print the pairing code payload as text"}]})

(def cli-spec
  "Structured CLI specification for `wiki device`."
  {:doc "the devices paired over Iroh: each endpoint's own capability, kept in .wiki-devices"
   :subcommands
   [["list"   {:default? true
               :doc "list paired devices"
               :positionals []
               :options []}]
    ["add"    {:doc "pair an endpoint id directly"
               :positionals [{:name "ENDPOINT-ID" :required true :doc "64-hex endpoint id"}]
               :options [{:long "--allow" :arg "OPS" :doc "comma-separated operations"}
                         {:long "--name" :arg "NAME" :doc "human-readable device label"}]}]
    ["modify" {:doc "give a paired device a new token with these operations (the old one is revoked)"
               :positionals [{:name "DEVICE" :required true :doc "its name, or its id or the beginning of it, as `list` prints them"}]
               :options [{:long "--allow" :arg "OPS" :doc "comma-separated operations: all the device is to have, or each with a + to add to those it has (+design)"}
                         {:long "--name" :arg "NAME" :doc "a new label (default: the one it has)"}]}]
    ["remove" {:doc "unpair a device and revoke its token"
               :positionals [{:name "DEVICE" :required true :doc "its name, or its id or the beginning of it, as `list` prints them"}]
               :options []}]
    ["ticket" {:doc "this server's ticket (its endpoint id and relay; no credential), for a device paired by `add`"
               :positionals []
               :options []}]]})

(defn pairing-code
  "What `wiki pair` shows: the server's ticket and a pairing token, as the JSON text
  a device reads (MoldableIroh's PairingCode)."
  [ticket opts]
  (json/write-str {"ticket" ticket "pair" (pairing-token opts)}))

(defn server-ticket
  "This server's ticket: its endpoint id and the relay it was last at home on. It says
  where the server is and grants nothing — what `wiki pair` puts in its code, without
  the pairing token."
  []
  (let [id (server-id)]
    ((iroh 'id-ticket) id (relay id))))

(defn pair-command
  "wiki pair --allow OPS [--expires WHEN] [--text]."
  [args]
  (cli/handle!
   "pair" pair-spec args
   (fn [{:keys [opts]}]
     (let [ops     (some-> (opts "--allow") (str/split #","))
           expires (some-> (opts "--expires") cap/expiry)
           id      (server-id)
           via     (relay id)
           ticket  (server-ticket)
           payload (pairing-code ticket {:ops ops :expires expires})]
       (run! println (qr-lines payload))
       (println)
       (when (opts "--text")
         (println "The code as text (it pairs a device just as the QR code does):")
         (println payload)
         (println))
       (println "Scan this with the wiki's app to pair it with this server (endpoint" (subs id 0 10) "…).")
       (println (if via
                  (str "It names the relay the server was last at home on, " via ", so a device reaches it from anywhere.")
                  "It names no relay (`wiki serve --iroh` has not run yet): a device finds the server by discovery."))
       (println "It pairs one device, once, within" (if expires (str "until " expires) "ten minutes")
                "— and only while `wiki serve --iroh` is running. Keep it off screens others can see.")
       0))))

(defn run
  "wiki device — see `cli-spec`."
  [args]
  (cli/handle!
   "device" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (case sub
       "list"
       (do (doseq [[id {:strs [added]}] (sort-by key (all))]
             (println (subs id 0 16) "…" (device-name id) (str "[" (str/join "," (ops id)) "]") added))
           (when (empty? (all)) (println "no paired devices"))
           0)
       "add"
       (do (println (pr-str (add! (first pos) {:ops (some-> (opts "--allow") (str/split #","))
                                               :name (opts "--name")})))
           0)
       "modify"
       (let [id     (find-device (first pos))
             before (ops id)
             ;; a new name alone leaves what it may do as it is
             asked  (or (allowing before (opts "--allow")) (when (opts "--name") before))
             entry  (modify! id {:ops asked :name (opts "--name")})]
         (println (str (called id) " may now: " (str/join "," (get entry "ops"))))
         (println "In effect on the device's next request; an app that is open may need to be opened again.")
         0)
       "remove"
       (let [id (find-device (first pos))
             said (called id)]
         (remove! id)
         (println (str said " removed, and its token revoked"))
         0)
       "ticket"
       (do (println (server-ticket)) 0)))))
