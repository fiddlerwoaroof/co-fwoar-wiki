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

(defn- b64url->bytes [s]
  (let [b64 (-> s (.replace (js/RegExp. "-" "g") "+") (.replace (js/RegExp. "_" "g") "/"))
        b64 (str b64 (.repeat "=" (mod (- 4 (mod (count b64) 4)) 4)))
        bin (js/atob b64)
        out (js/Uint8Array. (count bin))]
    (dotimes [i (count bin)] (aset out i (.charCodeAt bin i)))
    out))

(defn decode
  "Token text -> {:id :caveats :sig}, or nil if it is not a token."
  [token]
  (try
    (when (and (string? token) (.startsWith token prefix))
      (let [m (js/JSON.parse (.decode (js/TextDecoder.) (b64url->bytes (subs token (count prefix)))))
            id (.-i m), cs (.-c m), sig (.-s m)]
        (when (and (string? id) (string? sig) (array? cs) (every? string? cs))
          {:id id :caveats (vec cs) :sig sig})))
    (catch :default _ nil)))

(defn- hex->bytes [s]
  (when (and (string? s) (even? (count s)) (re-matches #"[0-9a-fA-F]*" s))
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

(defn- holds?
  "Does one caveat hold for a notification about `share` at `now` (ms)? Unknown
  caveats fail closed, as in wiki.cap."
  [caveat share now]
  (let [[_ kind arg] (re-matches #"(\S+)\s*(.*)" caveat)
        items (set (remove #(= "" %) (map #(.trim %) (.split (or arg "") ","))))]
    (case kind
      "allow"  (contains? items "sync")
      "share"  (= (.trim (or arg "")) share)
      "before" (let [t (js/Date.parse (.trim (or arg "")))] (and (not (js/isNaN t)) (< now t)))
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
