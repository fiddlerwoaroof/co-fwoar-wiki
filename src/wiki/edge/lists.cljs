(ns wiki.edge.lists
  "Shared lists on the Worker: one Durable Object for each (`ListRoom`, index.mjs), which
  holds a copy of the list that is always there and grants its claims
  (co.fwoar.moldable.shared-room: what is asked, and what is answered).

    POST /lists/<list>  {said: <text>, sig: <hex>}
         every grant there is to a list, as the laptop says them and signs. The text is
         JSON, {list, n, title, grants: [<token> …], authority: {claims: <peer id>}}, or
         {list, n, closed: true} to end it.
    POST /lists/<list>/peer  {said: <text>, sig: <hex>}
         the room's own peer id, for the laptop to name: {list, until}.
    POST /lists/<list>/log  {said: <text>, sig: <hex>}
         what was done to a list, for the laptop and nobody else. The text is JSON,
         {list, after, until, claims}: the entries past the number `after`, asked for
         until a time (ms) no more than ten minutes off. Answered {said, sig}, signed by
         the room.
    GET /l/<link>       the page (wiki.ui.list, wiki.list-page): the same for every link,
                        since what it opens is said after the #, which is not sent.
    POST /l/<link>      a request of the room. Authorization: Bearer <token>, the link's own.

  **Authority is never the room's to say.** Who may do what is the laptop's, which holds
  every grant; the room keeps the last statement of them, and its signature, and can make
  none: the Worker has the laptop's public key (HOME_KEY) and no other. The statement is
  checked as it comes and whenever it is read back, is whole (a grant left out is ended),
  and is numbered: an earlier one sent again is refused, after the list is closed too.

  **The room is the authority on claims because the laptop says so, and on nothing else.**
  Each room is a peer: it makes a key of its own, its public half being its id (64 hex
  characters), one for each list so that none tells of another. A statement that lets
  anyone claim names, under `authority`, the id of the peer that decides claims; a room
  takes none that names another, or nobody. No link is told of it. What the room says of
  claims to the laptop it signs, so that it can be held to it.

  **A grant is a token of the wiki's** (wiki.cap: a macaroon), minted for each link, and
  the link is /l/<the token's id>#<the token>: what follows the # is never sent in an
  address, so it is in no log and no referrer. Who holds one can narrow it and pass that
  on (`before <time>`) without asking anyone; here it is checked against the one in the
  statement, so nothing comes to more than the laptop granted. (To check what was narrowed
  takes the token itself, not a hash of it: the room holds the links' tokens.)

    allow list-edit | list-claim   what it opens: operations of shared lists and of
                                   nothing else (the wiki's own keeper has neither)
    before <time>                  until when; without one, it does not run out
    note <text>                    says nothing here

  Any other caveat is one this does not know, and the token opens nothing. A token is read
  by who holds it, so one granted may have only the first two: never the list's name, nor
  whom it was for.

  **What is done is recorded with the doing**: in one write, so that neither is there
  without the other. An entry says when, by which link, by what caveats its holder had
  added, and what was there before (shared-room/changes); the laptop's statements are in
  it too. It outlives the list, and no link is told there is one. **Claims are left out
  unless asked for** (`claims: true`), and that they were: who asks may be the one they
  are to surprise. An entry of a claim says the link and no more of who: what a holder
  wrote in a `note` is left out of it. The record is the room's word, signed: that it is complete
  nothing here can prove.

  **No link tells of another.** Each has an address of its own, unrelated to the list's and
  to every other link's, and is an object of its own that knows only which room it leads to: the
  list's id is never sent to who follows it. What it may do there is the room's to say, so
  a grant ended is ended at once. A link that is not there, one whose token is wrong and one
  whose list is gone are answered alike."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.shared-room :as room]
            [wiki.edge.macaroon :as macaroon]))

(def ^:private piece "Characters in one stored value (Cloudflare keeps 2 MB in one)." 500000)

(def most-characters "What a room may come to, and a request." 4000000)

;; ------------------------------------------------- what the laptop says of grants

(def ^:private most-grants "Each link is a subrequest, and an invocation may make only so many." 40)

(defn- unhex [s] (js/Uint8Array.from (into-array (map #(js/parseInt % 16) (re-seq #".." s)))))

(defn- caveat "A caveat -> [kind argument]." [text]
  (rest (re-matches #"(\S+)\s*(.*)" (str/trim text))))

(defn- grant? [token]
  (let [{:keys [id caveats]} (when (string? token) (macaroon/decode token))]
    (and (string? id) (re-matches #"[A-Za-z0-9_-]{16,100}" id)
         (some #(= "allow" (first (caveat %))) caveats)
         (every? #(contains? #{"allow" "before"} (first (caveat %))) caveats))))

(defn- role
  "What caveats leave open at `now`: the room's role, or nil."
  [caveats now]
  (let [parsed (map caveat caveats)
        allows (for [[kind arg] parsed :when (= kind "allow")] (set (map str/trim (str/split arg #","))))
        holds? (fn [[kind arg]]
                 (case kind
                   ("allow" "note") true
                   "before" (let [t (js/Date.parse arg)] (and (not (js/isNaN t)) (< now t)))
                   false))]
    (when (and (seq allows) (every? holds? parsed))
      (some (fn [[op role]] (when (every? #(contains? % op) allows) role))
            [["list-edit" "edit"] ["list-claim" "claim"]]))))

(defn- claims? "Could anyone claim by this grant, or by one narrowed from it, whenever?" [token]
  (= "claim" (role (conj (filterv #(not= "before" (first (caveat %))) (:caveats (macaroon/decode token)))
                         "allow list-claim")
                   0)))

(defn- ^:async signed?
  "Did the laptop sign `said`, as a text of this `kind`? One kind is never taken for another."
  [home-key kind said sig]
  (when (and (string? home-key) (re-matches #"[0-9a-f]{64}" home-key)
             (string? said) (string? sig) (re-matches #"[0-9a-f]{128}" sig))
    (let [k (await (.importKey js/crypto.subtle "raw" (unhex home-key) #js {:name "Ed25519"} false #js ["verify"]))]
      (await (.verify js/crypto.subtle "Ed25519" k (unhex sig) (.encode (js/TextEncoder.) (str kind "\n" said)))))))

(def ^:private soon-enough "How far off the end of a request of the laptop's may be, in ms." 600000)

(defn- ^:async asked
  "What the laptop asks of `list` in `said`, where it is the laptop that asks, and now; or nil."
  [home-key kind list said sig]
  (when (await (signed? home-key kind said sig))
    (let [{:strs [until] about "list" :as request} (js->clj (js/JSON.parse said))
          now (js/Date.now)]
      (when (and (= about list) (number? until) (< now until (+ now soon-enough))) request))))

(defn ^:async statement
  "What the laptop says of a list's grants, where `said` is signed by it and is a
  statement -> {:list :n :closed? :grants {id token}
  :title what it is called, :claims-by the id of the peer that decides claims, or nil}, else nil."
  [home-key said sig]
  (when (await (signed? home-key "wiki grants" said sig))
    (let [{:strs [list n title closed grants authority]} (js->clj (js/JSON.parse said))
          grants (if closed [] grants)]
      (when (and (string? list) (pos-int? n) (vector? grants) (<= (count grants) most-grants)
                 (every? grant? grants)
                 (or (nil? title) (and (string? title) (<= (count title) 200)))
                 (or (nil? authority)
                     (and (map? authority) (= #{"claims"} (set (keys authority)))
                          (string? (get authority "claims")))))
        (let [by-id (into {} (map (juxt (comp :id macaroon/decode) identity)) grants)]
          (when (and (= (count by-id) (count grants)) (not (contains? by-id list)))
            {:said said :list list :n n :title title :closed? (true? closed) :grants by-id
             :claims-by (get authority "claims")}))))))

;; ------------------------------------------------------------- what is held

(defn- ^:async load! [^js object]
  (let [storage (.-storage (.-ctx object))
        n       (or (await (.get storage "chunks")) 0)
        parts   (loop [i 0, out []]
                  (if (< i n) (recur (inc i) (conj out (await (.get storage (str "room:" i))))) out))]
    {:granted (when-let [^js g (await (.get storage "granted"))]
                (await (statement (.-HOME_KEY (.-env object)) (.-said g) (.-sig g))))
     :logged (or (await (.get storage "logged")) 0)
     :room (if (seq parts) (js->clj (js/JSON.parse (apply str parts))) room/empty-room)}))

(defn- ^:async held!
  "What the object holds, read once: the one read is waited for by all who ask meanwhile."
  [^js object]
  (when-not (.-loading object)
    (set! (.-loading object) (.then (load! object) (fn [h] (set! (.-held object) h)))))
  (await (.-loading object)))

(defn- ^:async keep!
  "Store `entries`; where that fails, what is in memory was never so: it is read again."
  [^js object entries]
  (try
    (await (.put (.-storage (.-ctx object)) (clj->js entries)))
    (catch :default e
      (set! (.-loading object) nil)
      (throw e))))

(defn- entries [text]
  (let [n (js/Math.ceil (/ (count text) piece))]
    (into {"chunks" n} (for [i (range n)] [(str "room:" i) (subs text (* i piece) (min (count text) (* (inc i) piece)))]))))

;; ------------------------------------------------------------ the room as a peer

(defn- hex [buffer]
  (apply str (map #(.padStart (.toString % 16) 2 "0") (js/Array.from (js/Uint8Array. buffer)))))

(defn- ^:async make-self! [^js object]
  (or (await (.get (.-storage (.-ctx object)) "self"))
      (let [^js pair (await (.generateKey js/crypto.subtle #js {:name "Ed25519"} true #js ["sign" "verify"]))
            self #js {:id  (hex (await (.exportKey js/crypto.subtle "raw" (.-publicKey pair))))
                      :key (await (.exportKey js/crypto.subtle "pkcs8" (.-privateKey pair)))}]
        (await (.put (.-storage (.-ctx object)) #js {:self self}))
        self)))

(defn- ^:async self!
  "The room's id and key, made the first time they are asked for, and once."
  [^js object]
  (when-not (.-self object)
    (set! (.-self object) (.catch (make-self! object) (fn [e] (set! (.-self object) nil) (throw e)))))
  (await (.-self object)))

(defn- ^:async sign [^js object kind said]
  (let [^js self (await (self! object))
        k (await (.importKey js/crypto.subtle "pkcs8" (.-key self) #js {:name "Ed25519"} false #js ["sign"]))]
    (hex (await (.sign js/crypto.subtle "Ed25519" k (.encode (js/TextEncoder.) (str kind "\n" said)))))))

(defn ^:async peer!
  "The room's peer id, where it is the laptop that asks; or nil."
  [^js object list said sig]
  (when (await (asked (.-HOME_KEY (.-env object)) "wiki peer" list said sig))
    (let [^js self (await (self! object))] (.-id self))))

;; -------------------------------------------------------------- what was done

(defn- packed
  "Changes, as many together as one stored value may hold."
  [changes]
  (loop [out [], now [], size 0, changes changes]
    (if-let [c (first changes)]
      (let [n (count (js/JSON.stringify (clj->js c)))]
        (if (and (seq now) (> (+ size n) piece))
          (recur (conj out now) [c] n (rest changes))
          (recur out (conj now c) (+ size n) (rest changes))))
      (cond-> out (seq now) (conj now)))))

(defn- record
  "The entries to store for `changes` made by `who`, after the `logged` there are."
  [logged who changes]
  (let [at      (.toISOString (js/Date.))
        batches (map-indexed (fn [i did] [(+ logged i 1) did]) (packed changes))]
    (into {"logged" (+ logged (count batches))}
          (for [[n did] batches]
            [(str "log:" n) (js/JSON.stringify (clj->js (merge who {"n" n "at" at "did" did})))]))))

(def ^:private most-entries "Entries looked at for one answer." 100)

(defn ^:async log!
  "The record of `list` as the laptop asks for it, as #js {:said :sig}: JSON text,
  {list, by: the room's id, after, entries, last: the number to ask after next, more},
  and the room's signature. Nil where it is not the laptop that asks, now."
  [^js object list said sig]
  (when-let [{:strs [after claims]} (await (asked (.-HOME_KEY (.-env object)) "wiki log" list said sig))]
    (await (held! object))
    (let [logged   (:logged (.-held object))
          ^js self (await (self! object))]
      (when (nat-int? after)
        (loop [n after, size 0, out []]
          (if (or (>= n logged) (>= (- n after) most-entries) (> size most-characters))
            (let [answer (js/JSON.stringify (clj->js {"list" list "by" (.-id self) "after" after
                                                      "entries" out "last" n "more" (< n logged)}))]
              #js {:said answer :sig (await (sign object "wiki record" answer))})
            (let [text  (await (.get (.-storage (.-ctx object)) (str "log:" (inc n))))
                  entry (if text (js->clj (js/JSON.parse text)) {"n" (inc n) "did" [{"did" "lost"}]})
                  entry (cond-> entry (not (true? claims)) (update "did" #(vec (remove room/of-a-claim? %))))]
              (recur (inc n) (+ size (count text)) (cond-> out (seq (get entry "did")) (conj entry))))))))))

;; ---------------------------------------------------------------- what is asked

(defn- ^:async role-by
  "The role `token` has by `link` in a statement, and the caveats its holder came with
  beyond those granted -> [role added], or nil."
  [granted link token]
  (when-let [base (get-in granted [:grants link])]
    (when-let [caveats (await (macaroon/narrowed base token))]
      [(role caveats (js/Date.now)) (vec (drop (count (:caveats (macaroon/decode base))) caveats))])))

(defn- answer!
  "Do what `request` asks of the room as it is now -> a promise of the answer, as JSON
  text. Nothing is waited for before it is decided and held."
  [^js object link [role added] request]
  (let [{:keys [room logged granted] :as held} (.-held object)
        said           #(js/JSON.stringify (clj->js %))
        [after answer] (room/ask room role request)
        answer         (cond-> answer (and role (:title granted)) (assoc "title" (:title granted)))
        text           (when (not= after room) (said after))]
    (cond
      (nil? text) (js/Promise.resolve (said answer))
      (> (count text) most-characters) (js/Promise.resolve (said {"status" 413 "error" "the list is full"}))
      :else
      (let [did   (room/changes room after)
            ;; (a note is where somebody's name would be)
            added (cond->> added (some room/of-a-claim? did) (filterv #(not= "note" (first (caveat %)))))
            done  (record logged (cond-> {"link" link} (seq added) (assoc "narrowed" added)) did)]
        (set! (.-held object) (assoc held :room after :logged (get done "logged")))
        (.then (keep! object (merge (entries text) done)) (fn [_] (said answer)))))))

(defn ^:async ask!
  "A request of the room by who came by `link` with `token` -> its answer, as JSON text.
  What a token opens takes a while to work out: where the grants changed meanwhile it is
  worked out again, so that nothing is done by a link already ended (spec/lists, Recheck),
  and two claims made at once are decided one after the other."
  [^js object link token text]
  (await (held! object))
  (let [request (js->clj (js/JSON.parse text))]
    (loop []
      (let [granted (:granted (.-held object))
            opens   (await (role-by granted link token))]
        (if (identical? granted (:granted (.-held object)))
          (await (answer! object link opens request))
          (recur))))))

(defn ^:async grants!
  "The laptop's statement of every grant to `list`, kept in place of the one before ->
  #js {:links those there are :ended those there were and are no more}, or nil where it
  is not the laptop's, is of another list, is no later than the one held (but for that
  one itself, said again where it was not all carried out), or leaves claims to any peer
  but this room, or to none where it lets them be made."
  [^js object list said sig]
  (await (held! object))
  (when-let [now (await (statement (.-HOME_KEY (.-env object)) said sig))]
    (let [^js self (await (self! object))
          {was :granted :keys [logged] :as held} (.-held object)]
      (when (and (= list (:list now))
                 (if-let [by (:claims-by now)]
                   (= by (.-id self))
                   (not-any? claims? (vals (:grants now))))
                 (or (> (:n now) (:n was 0)) (= said (:said was))))
        (let [done (when (not= said (:said was))
                     (record logged {"home" true}
                             [{"did" (if (:closed? now) "close" "grant") "statement" (:n now)
                               "links" (vec (sort (keys (:grants now))))}]))]
          (set! (.-held object) (cond-> (assoc held :granted now :logged (get done "logged" logged))
                                  (:closed? now) (assoc :room room/empty-room)))
          ;; (a closed list keeps the statement that closed it and the record, nothing else)
          (await (keep! object (cond-> (merge {"granted" {:said said :sig sig}} done)
                                 (:closed? now) (assoc "chunks" 0)))))
        #js {:links (clj->js (vec (keys (:grants now))))
             :ended (clj->js (vec (remove (:grants now) (keys (:grants was)))))}))))

;; ------------------------------------------------------------------- a link

(defn ^:async link! "Make this object a link, to `list`." [^js object list]
  (await (keep! object {"link" list}))
  nil)

(defn ^:async leads "The list this link leads to, or nil." [^js object]
  (await (.get (.-storage (.-ctx object)) "link")))

(defn ^:async unlink! [^js object] (await (.deleteAll (.-storage (.-ctx object)))) nil)
