(ns wiki.lists
  "Shared lists, at home: the side that grants (wiki.edge.lists is the other, on the
  Worker; co.fwoar.moldable.shared-list is the list itself).

    list key                         this wiki's public key, for the Worker's HOME_KEY
    list create NAME                 a new list, with a room of its own on the Worker (who has
                                     a link to it is shown its name)
    list link LIST --edit [--for WHO] [--until TIME]
    list link LIST --claim [--until TIME]
                                     a link to it, printed: who has it may edit the list,
                                     or mark what is on it as claimed
    list unlink LIST LINK            end a link, and every one narrowed from it
    list show [LIST]                 the lists; or one, with its items and links
    list add LIST TITLE, list remove LIST ITEM
    list sync LIST                   bring the two copies level, and the record home
    list log LIST [--claims]         what was done to it, and by which link
    list close LIST                  end it, and every link to it

  The same moves are the owner's moldable UI's (ui/lists.edn, the commands list-*:
  `act!`, by POST /api/list, needing `share`; facts#5ff2da5e), done by the same functions
  here. A link's address is answered to the command that makes it or asks for it, alone:
  the graph the UI draws from has no token (wiki.peers), and the drawing none.

  **Home is where authority is.** It holds every grant there is and says them all,
  signed, each time one changes; the room holds a copy and can make none. It names there
  the one peer that decides claims: the room, by the id of its own key. A statement is
  kept here before it is sent, so that one that did not arrive is sent again (`sync`),
  and what it ends is ended late and not never.

  **Claims are kept from who runs this** unless asked for (`log --claims`): the list may
  be theirs. And so a link to claim is one for everybody, given out with no word of whom
  it is for: were each person given their own, a claim would name its maker.

  Local state, never committed: .wiki-home (the signing key: with it anyone could grant,
  and without it a list's grants can never be changed again, so keep a copy) and
  .wiki-lists/ (for each list <id>.json, which holds its links' tokens, and <id>.log, the
  record brought home, an entry a line)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [co.fwoar.moldable.cap :as mcap]
            [co.fwoar.moldable.shared-list :as shared]
            [wiki.cap :as cap]
            [wiki.cli :as cli]
            [wiki.edge :as edge]
            [wiki.namespaces :as nss]
            [wiki.peers :as peers]
            [wiki.text :as text])
  (:import (java.io File IOException RandomAccessFile)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.security KeyFactory KeyPairGenerator Signature)
           (java.security.spec PKCS8EncodedKeySpec X509EncodedKeySpec)
           (java.time Duration Instant)
           (java.time.format DateTimeParseException)
           (java.util UUID)))

(defn- fail [& msg] (throw (ex-info (apply str msg) {:wiki/error true})))

(def ^:private replica "This copy's name in the stamps it makes; the room puts its own there." "home")

;; ------------------------------------------------------------------- signing

(defn- owner-only! [^File f mode]
  (try (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString mode))
       (catch UnsupportedOperationException _ nil)))

(defn- write-private! [^File f content]
  (when-not (.exists f)
    (try (Files/createFile (.toPath f) (into-array FileAttribute [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))]))
         (catch UnsupportedOperationException _ nil)))
  (text/spit-whole! f content)
  (owner-only! f "rw-------"))

(defn- home-key
  "This wiki's signing key, {\"id\" the public half \"key\" the private}, in hex: made the
  first time."
  []
  (let [f (nss/file peers/key-file)]
    (when-not (.isFile f)
      (let [pair (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))]
        (write-private! f (str (json/write-str
                                {"id"  (mcap/hex (byte-array (take-last 32 (.getEncoded (.getPublic pair)))))
                                 "key" (mcap/hex (.getEncoded (.getPrivate pair)))})
                               "\n"))))
    (json/read-str (slurp f))))

(defn- bytes-of ^bytes [kind said] (.getBytes (str kind "\n" said) StandardCharsets/UTF_8))

(defn- signed
  "What home says, as the Worker takes it: {\"said\" text \"sig\" hex}."
  [kind what]
  (let [said (json/write-str what :escape-slash false :escape-unicode false)
        k    (.generatePrivate (KeyFactory/getInstance "Ed25519")
                               (PKCS8EncodedKeySpec. (mcap/unhex (get (home-key) "key"))))
        s    (doto (Signature/getInstance "Ed25519") (.initSign k) (.update (bytes-of kind said)))]
    {"said" said "sig" (mcap/hex (.sign s))}))

(defn- said-by?
  "Did the peer with this id sign `said`, as a text of this `kind`?"
  [id kind said sig]
  (try
    (let [k (.generatePublic (KeyFactory/getInstance "Ed25519")
                             (X509EncodedKeySpec. (mcap/unhex (str "302a300506032b6570032100" id))))]
      (.verify (doto (Signature/getInstance "Ed25519") (.initVerify k) (.update (bytes-of kind said)))
               (mcap/unhex sig)))
    (catch Exception _ false)))

;; -------------------------------------------------------------- what is kept here

(defn- dir ^File []
  (let [d (nss/file peers/dir)]
    (when-not (.isDirectory d) (.mkdirs d) (owner-only! d "rwx------"))
    d))

(defn- list-file ^File [id] (File. (dir) (str id ".json")))
(defn- log-file ^File [id] (File. (dir) (str id ".log")))

(defn- save! [l]
  (write-private! (list-file (get l "id")) (str (json/write-str l :escape-slash false) "\n"))
  l)

(defn lists
  "Every list this wiki has, the closed ones too, by name."
  []
  (->> (.listFiles (dir))
       (filter #(str/ends-with? (.getName ^File %) ".json"))
       (map #(json/read-str (slurp %)))
       (sort-by (juxt #(get % "name") #(get % "id")))))

(defn- one-of
  "The one of `things` whose id begins with `said`, or that `named?` it."
  [what things said named?]
  (let [found (or (seq (filter #(named? % said) things))
                  (filter #(str/starts-with? (get % "id") (str said)) things))]
    (case (count found)
      1 (first found)
      0 (fail "no " what " " said)
      (fail "more than one " what " " said ": " (str/join ", " (map #(get % "id") found))))))

(defn- the-list
  "The list `said` names; one closed only `waiting?` that its closing reach its room (which
  only `sync` sends)."
  ([said] (the-list said false))
  ([said waiting?]
   (let [l (one-of "list" (lists) (or said (fail "which list?")) #(= (get %1 "name") %2))]
     (when (and (get l "closed") (not (and waiting? (get l "waiting")))) (fail "that list is closed"))
     l)))

(defn- locked
  "Run `f` while no other process changes a list."
  [f]
  (with-open [file (RandomAccessFile. (File. (dir) ".lock") "rw")
              _    (.lock (.getChannel file))]
    (f)))

;; ---------------------------------------------------------------- the Worker

(def ^:private client
  (delay (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 10)) .build)))

(defn- worker []
  (get (or (edge/config) (fail "there is no Worker to share by (wiki edge setup --worker URL)")) "worker"))

(defn- post
  "-> [status, what was answered]; a Worker that cannot be reached answers 0."
  [path token body]
  (try
    (let [req (-> (HttpRequest/newBuilder (URI/create (str (worker) path)))
                  (.timeout (Duration/ofSeconds 30))
                  (.header "Content-Type" "application/json")
                  (cond-> token (.header "Authorization" (str "Bearer " token)))
                  (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))
                  .build)
          res (.send ^HttpClient @client req (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode res) (try (json/read-str (.body res)) (catch Exception _ nil))])
    (catch IOException _ [0 nil])))

(defn- why
  "What an answer that is not 200 says. One that is not the Worker's JSON never reached
  it: Cloudflare's zone refused it first (a WAF rule that lets only GET, HEAD and POST
  /sync through blocks every POST of a list's)."
  [[status answer]]
  (cond (zero? status) "the Worker cannot be reached"
        (nil? answer)  (str "Cloudflare refused it (" status ") before it reached the Worker: likely the zone's WAF rule,"
                            " which must let POST /lists/<id>, /lists/<id>/peer, /lists/<id>/log and /l/<id> through")
        :else          (str "the Worker answered " status (some->> (get answer "error") (str ", ")))))

(defn- soon [] (+ (System/currentTimeMillis) 300000))

(defn- peer-of [id]
  (let [[status answer :as a] (post (str "/lists/" id "/peer") nil (signed "wiki peer" {"list" id "until" (soon)}))]
    (if (= 200 status)
      (get answer "peer")
      (fail (why a) (when (and (= 403 status) answer) " (is this wiki's key, `wiki list key`, its HOME_KEY?)")))))

(defn- tell!
  "Send the statement that waits to be sent, if one does -> the list; it waits still where
  it did not arrive."
  [l]
  (if-let [waiting (get l "waiting")]
    (let [[status :as a] (post (str "/lists/" (get l "id")) nil waiting)]
      (if (= 200 status)
        (save! (dissoc l "waiting"))
        (fail "NOT DONE YET: " (why a) ". What was granted or ended here is not so there until"
              " `wiki list sync " (get l "id") "` succeeds")))
    l))

(defn- say!
  "Say every grant the list has, as a new statement: kept here first, then sent."
  [l]
  (let [n (inc (get l "n" 0))]
    (tell! (save! (assoc l "n" n
                         "waiting" (signed "wiki grants"
                                           (if (get l "closed")
                                             {"list" (get l "id") "n" n "closed" true}
                                             {"list" (get l "id") "n" n "title" (get l "name")
                                              "grants" (mapv #(get % "token") (get l "grants"))
                                              "authority" {"claims" (get l "peer")}})))))))

(defn- grant [role {:keys [whose until own?]}]
  (let [token (cap/mint (cond-> [(str "allow list-" role)] until (conj (str "before " until))))]
    (cond-> {"id" (:id (cap/decode token)) "role" role "token" token "at" (str (Instant/now))}
      whose (assoc "for" whose) until (assoc "until" until) own? (assoc "own" true))))

(defn- address [{:strs [id token]}] (str (worker) "/l/" id "#" token))

;; ------------------------------------------------------------------ in step

(defn- record!
  "Bring home what was done since it was last asked. Claims are not among it, nor asked for."
  [{:strs [id peer] :as l}]
  (loop [l l]
    (let [after (get l "logged" 0)
          [status {:strs [said sig]} :as a]
          (post (str "/lists/" id "/log") nil (signed "wiki log" {"list" id "after" after "until" (soon)}))
          _ (when-not (= 200 status) (fail "the record did not come: " (why a)))
          {:strs [entries last more] :as told} (json/read-str said)]
      (when-not (and (said-by? peer "wiki record" said sig) (= [id peer after] (map told ["list" "by" "after"])))
        (fail "what came is not this list's record, signed by the peer that keeps it"))
      (let [f (log-file id)]
        (when-not (.isFile f) (write-private! f ""))
        (spit f (apply str (map #(str (json/write-str % :escape-slash false) "\n") entries)) :append true))
      (let [l (save! (assoc l "logged" last))]
        (if more (recur l) l)))))

(defn- claims-too
  "The whole record, claims and all: read and not kept."
  [{:strs [id peer]}]
  (loop [after 0, out []]
    (let [[status {:strs [said sig]} :as a]
          (post (str "/lists/" id "/log") nil (signed "wiki log" {"list" id "after" after "until" (soon) "claims" true}))]
      (when-not (= 200 status) (fail "the record did not come: " (why a)))
      (let [{:strs [entries last more] :as told} (json/read-str said)]
        (when-not (and (said-by? peer "wiki record" said sig) (= [id peer after] (map told ["list" "by" "after"])))
          (fail "what came is not this list's record, signed by the peer that keeps it"))
        (if more (recur last (into out entries)) (into out entries))))))

(defn- sync!
  "Bring the two copies level -> the list as it then is. Of a list closed, only its
  closing is sent."
  [l]
  (let [{:strs [grants closed] :as l} (tell! l)]
    (if closed
      l
      (let [own (first (filter #(get % "own") grants))
            [status answer :as a] (post (str "/l/" (get own "id")) (get own "token") {"op" "sync" "list" (get l "list")})]
        (when-not (= 200 status) (fail "the list is not in step: " (why a)))
        (record! (save! (update l "list" shared/merge-lists (get answer "list"))))))))

(defn- change! [l f]
  (sync! (save! (update l "list" f))))

;; ------------------------------------------------------------------ what is done

(def ^:private plain peers/plain)
(def ^:private short-id peers/short-id)

(defn- create! [name]
  (when (str/blank? name) (fail "what is the list called?"))
  (when (> (count name) 200) (fail "that is too long a name"))
  (when (some #(and (= name (get % "name")) (not (get % "closed"))) (lists)) (fail "there is a list " name " already"))
  (let [id (str/replace (str (UUID/randomUUID)) "-" "")]
    (say! {"id" id "name" name "peer" (peer-of id) "list" shared/empty-list
           "grants" [(grant "edit" {:own? true})]})))

(defn- until-of [said]
  (when said
    (let [t (try (Instant/parse said)
                 (catch DateTimeParseException _ (fail "--until is a time, as 2026-12-31T18:00:00Z")))]
      (when-not (.isAfter t (Instant/now)) (fail "that time is past"))
      (str t))))

(defn- link!
  "A link made to the list (or, to claim until the same time, the one there is) ->
  [the list as it then is, the grant]."
  [l {edit "--edit" claim "--claim" whose "--for" until "--until"}]
  (when (= (boolean edit) (boolean claim)) (fail "a link is to --edit or to --claim"))
  (when (and claim whose) (fail "a link to claim is for everybody: one made for somebody would tell you what they claimed"))
  (let [until (until-of until)
        had   (when claim (first (filter #(and (= "claim" (get % "role")) (= until (get % "until"))) (get l "grants"))))
        g     (or had (grant (if edit "edit" "claim") {:whose whose :until until}))]
    [(if had (tell! l) (say! (update l "grants" conj g))) g]))

(defn- the-link [l said]
  (one-of "link" (remove #(get % "own") (get l "grants")) (or said (fail "which link?")) #(= (get %1 "for") %2)))

(defn- unlink!
  "End the grant `g` of the list, and every link narrowed from it -> the list."
  [l g]
  (say! (update l "grants" (fn [gs] (vec (remove #(= (get g "id") (get % "id")) gs))))))

(defn- add! [l fields]
  (when (str/blank? (get fields "title")) (fail "what is it?"))
  (change! l (fn [sl] (shared/add sl replica (str (UUID/randomUUID)) fields))))

(defn- remove! [l item]
  (change! l (fn [sl] (shared/remove-item sl replica (get item "id")))))

(defn- close! [l] (say! (assoc l "closed" true "grants" [])))

(defn- record
  "The record of the list brought home: an entry a line, claims not among it."
  [l]
  (let [l (record! l) f (log-file (get l "id"))]
    [l (if (.isFile f) (map json/read-str (remove str/blank? (str/split-lines (slurp f)))) [])]))

(defn- describe [l]
  (println (get l "name") (str "(" (get l "id") ")"))
  (println "  claims are decided by the peer" (get l "peer"))
  (when (get l "waiting") (println "  NOT YET SENT: its last change of grants (wiki list sync)"))
  (println "items:")
  (doseq [i (shared/items (get l "list"))] (println " " (short-id (get i "id")) (plain (get i "title"))))
  (println "links:")
  (doseq [g (get l "grants")]
    (println " " (short-id (get g "id")) (get g "role")
             (str/join " " (remove nil? [(if (get g "own") "(this wiki's own)" (get g "for"))
                                         (some->> (get g "until") (str "until "))])))))

(defn- print-entries [l entries]
  (doseq [{:strs [at who did]} (peers/entry-lines (get l "grants") entries)]
    (println (subs at 0 19) who did)))

;; ------------------------------------------------------------- from the owner's UI

(defn- by-ref
  "The open list, and the one of its items or links, a ref of the graph's names
  (wiki.peers: shared-list:<id>, shared-item:<id>/<h>, shared-link:<id>/<h>) -> [list thing]."
  ([ref] (by-ref ref false))
  ([ref waiting?]
  (let [[_ kind id] (re-matches #"(shared-list|shared-item|shared-link):([0-9a-f]+)(?:/[0-9a-f]+)?" (str ref))
        l (or (when id (first (filter #(= id (get % "id")) (lists)))) (fail "no list " (plain ref)))
        _ (when (and (get l "closed") (not (and waiting? (get l "waiting")))) (fail "that list is closed"))
        thing (case kind
                "shared-list" nil
                "shared-item" (or (first (filter #(= ref (peers/item-ref id (get % "id"))) (shared/items (get l "list"))))
                                  (fail "that is no longer on the list"))
                "shared-link" (or (first (filter #(= ref (peers/link-ref id (get % "id"))) (get l "grants")))
                                  (fail "that link has ended")))]
    [l thing])))

(defn act!
  "What the owner's UI asks of the lists (POST /api/list: the command `shared-list`,
  needing `share`), done as the command line does it -> {\"said\" what was done, and, of
  a link made or asked for, \"address\" its address (to be shown once and copied, never
  drawn), of the claims asked for, \"lines\" the whole record}. `object` is the list's ref,
  or its item's or its link's (a name, for `create`); `values` the texts its sheet gave."
  [op object values]
  (let [[a b c] (map #(some-> % str str/trim not-empty) values)
        name-of (fn [l] (plain (get l "name")))]
    (locked
     #(case op
        "create" (let [l (create! (str/trim (str object)))] {"said" (str "made the list " (name-of l)) "ref" (peers/list-ref (get l "id"))})
        "add"    (let [[l] (by-ref object)]
                   (add! l (into {} (remove (comp nil? val)) {"title" a "link" b "note" c}))
                   {"said" (str "put " (plain a) " on " (name-of l))})
        "remove" (let [[l item] (by-ref object)]
                   (remove! l item)
                   {"said" (str "took " (plain (get item "title")) " off " (name-of l))})
        "link-edit"  (let [[l] (by-ref object) [l g] (link! l {"--edit" true "--for" a "--until" b})]
                       {"said" (str "a link " (peers/link-title g) ", to " (name-of l)) "address" (address g)})
        "link-claim" (let [[l] (by-ref object) [l g] (link! l {"--claim" true "--until" a})]
                       {"said" (str "the link " (peers/link-title g) ", to " (name-of l)) "address" (address g)})
        "address" (let [[l g] (by-ref object)]
                    (when (or (nil? g) (get g "own")) (fail "this wiki's own link is not given out"))
                    {"said" (str "the link " (peers/link-title g) ", to " (name-of l)) "address" (address g)})
        "unlink" (let [[l g] (by-ref object)]
                   (when (or (nil? g) (get g "own")) (fail "this wiki's own link ends only with the list"))
                   (unlink! l g)
                   {"said" (str "ended the link " (peers/link-title g) ", and every one narrowed from it")})
        "sync"   (let [[l] (by-ref object true) l (sync! l)]
                   {"said" (if (get l "closed")
                             (str (name-of l) " is closed there too")
                             (str (name-of l) " is in step, and its record home"))})
        "claims" (let [[l] (by-ref object)]
                   {"said" (str "the whole record of " (name-of l) ", claims and all: read now, and kept nowhere")
                    "lines" (vec (for [{:strs [at by did]} (peers/entry-lines (get l "grants") (claims-too l))]
                                   (str (subs at 0 (min 19 (count at))) " " by " " did)))})
        "close"  (let [[l] (by-ref object)] (close! l) {"said" (str "closed " (name-of l) ": its links open nothing")})
        (fail "no such thing to do with a list: " (plain op))))))

(def ^:private list-arg {:name "LIST" :required true :doc "its name, or the beginning of its id"})

(def cli-spec
  "Structured CLI specification for `wiki list`."
  {:doc "lists kept here and on the Worker, shared by links that can edit them or claim what is on them"
   :subcommands
   [["show"   {:default? true :doc "the lists; or one, with its items and links"
               :positionals [(assoc list-arg :required false)] :options []}]
    ["key"    {:doc "this wiki's public key, for the Worker's HOME_KEY" :positionals [] :options []}]
    ["create" {:doc "a new list" :positionals [{:name "NAME" :required true :doc "what it is called"}] :options []}]
    ["link"   {:doc "make a link to a list, and print it: who has it may do what it says"
               :positionals [list-arg]
               :options [{:long "--edit" :doc "it may change the list, and is never told of claims"}
                         {:long "--claim" :doc "it may mark what is on it as claimed: one link, for everybody"}
                         {:long "--for" :arg "WHO" :doc "whom a link to edit is for: kept here, never sent"}
                         {:long "--until" :arg "TIME" :doc "when it runs out (2026-12-31T18:00:00Z); without, it does not"}]}]
    ["unlink" {:doc "end a link, and all that were narrowed from it"
               :positionals [list-arg {:name "LINK" :required true :doc "whom it is for, or the beginning of its id"}] :options []}]
    ["add"    {:doc "put something on a list" :positionals [list-arg {:name "TITLE" :required true :doc "what"}] :options []}]
    ["remove" {:doc "take something off a list"
               :positionals [list-arg {:name "ITEM" :required true :doc "its title, or the beginning of its id"}] :options []}]
    ["sync"   {:doc "bring this copy and the Worker's level, and the record home" :positionals [list-arg] :options []}]
    ["log"    {:doc "what was done to a list, when, and by which link" :positionals [list-arg]
               :options [{:long "--claims" :doc "what was claimed too: left out otherwise, since the list may be yours"}]}]
    ["close"  {:doc "end a list on the Worker, and every link to it" :positionals [list-arg] :options []}]]})

(defn run
  "The list command (see `cli-spec`). -> exit code."
  [args]
  (cli/handle!
   "list" cli-spec args
   (fn [{:keys [sub pos opts]}]
     (let [[said more] pos]
       (locked
        #(case sub
           "key"    (println (get (home-key) "id"))
           "create" (describe (create! said))
           "show"   (if said
                      (describe (the-list said))
                      (doseq [l (lists)] (println (short-id (get l "id")) (get l "name") (if (get l "closed") "(closed)" ""))))
           "link"   (println (address (second (link! (the-list said) opts))))
           "unlink" (let [l (the-list said) g (the-link l more)]
                      (unlink! l g)
                      (println "ended:" (short-id (get g "id")) (get g "for" "")))
           "add"    (describe (add! (the-list said) {"title" more}))
           "remove" (let [l (the-list said)]
                      (describe (remove! l (one-of "item" (shared/items (get l "list")) more (fn [i t] (= t (get i "title")))))))
           "sync"   (let [l (sync! (the-list said true))] (if (get l "closed") (println "closed") (describe l)))
           "log"    (let [l (the-list said)]
                      (if (opts "--claims")
                        (print-entries l (claims-too l))
                        (apply print-entries (record l))))
           "close"  (do (close! (the-list said))
                        (println "closed"))))
       0))))
