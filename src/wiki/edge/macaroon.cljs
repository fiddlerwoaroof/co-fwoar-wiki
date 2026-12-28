(ns wiki.edge.macaroon
  "Checking the laptop's sync notifications in the Worker, with WebCrypto.

  Tokens are wiki.cap's: `wk1_` + unpadded base64url of JSON {\"i\" id, \"c\"
  caveats, \"s\" hex signature}, signed as an HMAC-SHA256 chain, sig0 =
  HMAC(root, id), sig(n) = HMAC(sig(n-1), caveat n). The Worker never holds the
  root secret. It holds the *sync base*, a token minted on the laptop with the one
  caveat `allow sync`; the laptop narrows that token for each notification, and
  the Worker checks the result by recomputing the chain from the base's
  signature over the added caveats. So a leaked base can forge notifications,
  and nothing else: the laptop grants nothing to `allow sync`.")

(def ^:private prefix "wk1_")

(defn- b64url->bytes
  "The bytes of unpadded or rightly padded base64url, or nil: wiki.cap's reader
  (java.util.Base64's URL decoder) takes no other alphabet, no white space, and no
  padding but what the length asks."
  [s]
  (when-let [[_ body pad] (re-matches #"([A-Za-z0-9_-]*)(=*)" s)]
    (let [needs (mod (- 4 (mod (count body) 4)) 4)]
      (when (and (not= 3 needs) (or (= "" pad) (= needs (count pad))))
        (let [b64 (-> body (.replace (js/RegExp. "-" "g") "+") (.replace (js/RegExp. "_" "g") "/"))
              bin (js/atob (str b64 (.repeat "=" needs)))
              out (js/Uint8Array. (count bin))]
          (dotimes [i (count bin)] (aset out i (.charCodeAt bin i)))
          out)))))

(def ^:private half-pair
  "Half of a surrogate pair: text that is signed differently on each platform."
  (js/RegExp. "[\\ud800-\\udbff](?![\\udc00-\\udfff])|(?<![\\ud800-\\udbff])[\\udc00-\\udfff]"))

(defn decode
  "Token text -> {:id :caveats :sig}, or nil if it is not a token. A text is read as
  wiki.cap reads it (co.fwoar.moldable.cap/decode, which says what a token's text is),
  so that one text names one token to both: strict base64url, strict UTF-8 with no
  byte-order mark dropped, one JSON object with nothing around it and no control
  character in it, strings with no half of a surrogate pair."
  [token]
  (try
    (when (and (string? token) (.startsWith token prefix))
      (when-let [bytes (b64url->bytes (subs token (count prefix)))]
        (let [text (.decode (js/TextDecoder. "utf-8" #js {:fatal true :ignoreBOM true}) bytes)]
          (when (and (.startsWith text "{") (.endsWith text "}")
                     (not (.test (js/RegExp. "[\\u0000-\\u001f]") text)))
            (let [m (js/JSON.parse text)
                  id (.-i m), cs (.-c m), sig (.-s m)]
              (when (and (string? id) (string? sig) (array? cs) (every? string? cs)
                         (not-any? #(.test half-pair %) (list* id sig (vec cs))))
                {:id id :caveats (vec cs) :sig sig}))))))
    (catch :default _ nil)))

(defn- hex->bytes
  "A signature's bytes — of pairs of lower-case hexadecimal digits, as the keeper writes
  one (co.fwoar.moldable.cap/hex) and as the server reads one: anything else is none."
  [s]
  (when (and (string? s) (even? (count s)) (re-matches #"[0-9a-f]*" s))
    (let [out (js/Uint8Array. (quot (count s) 2))]
      (dotimes [i (.-length out)] (aset out i (js/parseInt (subs s (* 2 i) (+ 2 (* 2 i))) 16)))
      out)))

(defn- ^:async hmac [key-bytes msg]
  (let [k (await (.importKey js/crypto.subtle "raw" key-bytes #js {:name "HMAC" :hash "SHA-256"}
                             false #js ["sign"]))]
    (js/Uint8Array. (await (.sign js/crypto.subtle "HMAC" k (.encode (js/TextEncoder.) msg))))))

(defn- ^:async chain
  "The signature after folding `caveats` into the HMAC chain from `k`."
  [k caveats]
  (loop [k k, cs caveats]
    (if (and k (seq cs))
      (recur (await (hmac k (first cs))) (rest cs))
      k)))

(defn- same-bytes? [a b]
  (and a b (= (.-length a) (.-length b))
       (zero? (reduce (fn [acc i] (bit-or acc (bit-xor (aget a i) (aget b i)))) 0 (range (.-length a))))))

;; A caveat is read as wiki.cap reads one (co.fwoar.moldable.cap/holds?), character for
;; character, so that the two never differ on what a caveat's kind or an item of its
;; list is: the JVM's two notions of white space are spelled out here, since
;; JavaScript's \\s and trim are a third.

(def ^:private splits "What Java's \\s matches: what ends a caveat's kind." " \t\n\u000b\f\r")

(def ^:private trimmed
  "What Character/isWhitespace says yes to, so what clojure.string/trim removes."
  (str " \t\n\u000b\f\r\u001c\u001d\u001e\u001f\u1680"
       "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000"))

(defn- among? [chars s i] (not (neg? (.indexOf chars (.charAt s i)))))

(defn- trim [s]
  (let [n (count s)
        a (loop [i 0] (if (and (< i n) (among? trimmed s i)) (recur (inc i)) i))
        b (loop [i n] (if (and (> i a) (among? trimmed s (dec i))) (recur (dec i)) i))]
    (subs s a b)))

(defn- kind-and-argument
  "A caveat -> [kind argument]: the kind ends at the first white space, the argument
  begins after that run of it (\"\" where there is none)."
  [caveat]
  (let [n (count caveat)
        i (loop [i 0] (if (and (< i n) (not (among? splits caveat i))) (recur (inc i)) i))
        j (loop [j i] (if (and (< j n) (among? splits caveat j)) (recur (inc j)) j))]
    [(subs caveat 0 i) (subs caveat j)]))

(defn instant-ms
  "An instant as the keeper writes one — yyyy-MM-ddTHH:mm:ss, a fraction of up to nine
  digits or none, Z — as milliseconds (what is finer is dropped), or nil. Nothing else
  is read: Date.parse reads a date alone, a time in the machine's own zone, a month and
  a day in words, the thirtieth of February; wiki.cap reads none of those."
  [s]
  (when-let [[_ seconds fraction] (re-matches #"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?Z" s)]
    (let [t (js/Date.parse (str seconds "Z"))]
      (when (and (not (js/isNaN t)) (= seconds (subs (.toISOString (js/Date. t)) 0 19)))
        (+ t (js/parseInt (subs (str (or fraction "") "000") 0 3) 10))))))

(defn- holds?
  "Does one caveat hold for a notification about `share` at `now` (ms)? Unknown
  caveats fail closed, as in wiki.cap, and so does a caveat of more than one line."
  [caveat share now]
  (let [[kind arg] (kind-and-argument caveat)
        items (fn [] (set (remove #(= "" %) (map trim (.split arg ",")))))]
    (case (if (.test (js/RegExp. "[\\r\\n]") caveat) nil kind)
      "allow"  (contains? (items) "sync")
      "share"  (= (trim arg) share)
      "before" (let [t (instant-ms (trim arg))] (and (some? t) (< now t)))
      "note"   true
      false)))

(defn ^:async narrowed
  "The caveats of `token-text` where it is `base-text` or narrowed from it, else nil.
  Whether they hold is the asker's to say."
  [base-text token-text]
  (let [base (decode base-text)
        t    (decode token-text)
        n    (count (:caveats base))]
    (when (and base t (= (:id t) (:id base)) (= (take n (:caveats t)) (:caveats base)))
      (let [sig (await (chain (hex->bytes (:sig base)) (drop n (:caveats t))))]
        (when (same-bytes? sig (hex->bytes (:sig t))) (:caveats t))))))

(defn ^:async check
  "Is `token-text` a sync token narrowed from `base-text` whose caveats all hold
  for a notification about `share` now? -> nil when it is, else the reason."
  [base-text token-text share]
  (let [base (decode base-text)
        t    (decode token-text)
        n    (count (:caveats base))]
    (cond
      (nil? base) "the Worker's SYNC_BASE is not a token"
      (nil? t) "not a token"
      (not= (:id t) (:id base)) "not narrowed from this Worker's sync base"
      (not= (take n (:caveats t)) (:caveats base)) "not narrowed from this Worker's sync base"
      :else
      (let [sig (await (chain (hex->bytes (:sig base)) (drop n (:caveats t))))]
        (cond
          (not (same-bytes? sig (hex->bytes (:sig t)))) "bad signature"
          ;; a notification names its share and expires
          (not-any? #(.startsWith % "share ") (:caveats t)) "no share caveat"
          (not-any? #(.startsWith % "before ") (:caveats t)) "no before caveat"
          (not-every? #(holds? % share (js/Date.now)) (:caveats t)) "a caveat does not hold"
          :else nil)))))

;; ------------------------------------------------- for the differential fuzzer
;; (test/wiki/cap_fuzz.clj, test/edge/cap-fuzz.mjs; wiki page share-edge-mirror, "The two
;; checks are fuzzed against each other"): what the check above makes of a token, piece by
;; piece, so each piece can be compared with what wiki.cap makes of the same text. Nothing
;; the Worker serves calls these. They are reached as properties of the exported check
;; (`checkToken.probe`, `checkToken.caveatHolds`): the build's exports stay as they are.

(defn ^:async probe
  "What `decode` and `narrowed` make of `token-text` against `base-text`, and whether each
  of its caveats holds for `share` at `now` (ms) -> a JS object {decoded {i c s} | null,
  narrowed, holds [boolean …] | null}."
  [base-text token-text share now]
  (let [t   (decode token-text)
        cs  (await (narrowed base-text token-text))]
    #js {:decoded  (when t #js {:i (:id t) :c (into-array (:caveats t)) :s (:sig t)})
         :narrowed (some? cs)
         :holds    (when t (into-array (map #(boolean (holds? % share now)) (:caveats t))))}))

(defn caveat-holds
  "Does one caveat hold for a notification about `share` at `now` (ms)?"
  [caveat share now]
  (boolean (holds? caveat share now)))

(set! (.-probe check) probe)
(set! (.-caveatHolds check) caveat-holds)
