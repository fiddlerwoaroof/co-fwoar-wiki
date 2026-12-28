;; The benchmark's test driver (wiki.bench.score/bug): run in a tree's own JVM with its
;; :test alias, it reads `.bench-spec.edn` ([[namespace [test …]] …]), runs each test by
;; name and writes `.bench-result.edn`: {"ns/test" {:result … :assertions [...]}}.
;;
;; A test file is required; where that fails it is read again form by form, so that one
;; test that names what the tree lacks does not take the file's other tests with it:
;; such a test "does not compile", and the rest run. Where the ns form itself fails
;; nothing of the file can run: "not loaded".
(require 'clojure.test 'clojure.java.io 'clojure.edn 'clojure.string)

(defn- bench-cut [s] (let [s (str s)] (if (> (count s) 400) (str (subs s 0 400) "…") s)))

;; A form is printed as it was read, but the reader numbers what it makes up (the
;; arguments of #(…), a syntax-quote's names) anew in every JVM: those numbers are left
;; out, so that an assertion's form is the same text in every tree.
(defn- bench-form [x]
  (-> (pr-str x)
      (clojure.string/replace #"\bp(\d+)__\d+#" "%$1")
      (clojure.string/replace #"__\d+__auto__" "__auto__")
      bench-cut))

(defn- bench-why [^Throwable t]
  (bench-cut (loop [^Throwable t t] (if-let [c (.getCause t)] (recur c) (str (.getName (class t)) ": " (.getMessage t))))))

(defn- bench-file [n]
  (let [base (-> (str n) (clojure.string/replace "-" "_") (clojure.string/replace "." "/"))]
    (some #(clojure.java.io/resource (str base %)) [".clj" ".cljc"])))

(defn- bench-load-forms!
  "Evaluate the namespace's file form by form -> {name why} for the forms that failed
  (a deftest's name, a helper's), or {:ns why} where its first form failed or it cannot
  be read."
  [n]
  (if-let [url (bench-file n)]
    (with-open [r (java.io.PushbackReader. (clojure.java.io/reader url))]
      (binding [*ns* *ns*]
        (loop [bad {} first? true]
          (let [form (try (read {:eof ::eof :read-cond :allow :features #{:clj}} r) (catch Throwable t [::unreadable t]))]
            (cond (= form ::eof) bad
                  (and (vector? form) (= ::unreadable (first form))) {:ns (bench-why (second form))}
                  :else (let [e (try (eval form) nil (catch Throwable t t))]
                          (if (and e first?)
                            {:ns (bench-why e)}
                            (recur (if e (assoc bad (when (and (seq? form) (symbol? (second form))) (name (second form))) (bench-why e)) bad)
                                   false))))))))
    {:ns "no such test file on the tree's test paths"}))

(defn- bench-run [v]
  (let [asserts (atom [])
        counters (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)
                           clojure.test/*test-out* (java.io.StringWriter.)
                           clojure.test/report
                           (fn [m]
                             (when (#{:pass :fail :error} (:type m))
                               (clojure.test/inc-report-counter (:type m))
                               (swap! asserts conj {:type (name (:type m))
                                                    :thrown (when (and (= :error (:type m)) (instance? Throwable (:actual m)))
                                                              (bench-why (:actual m)))
                                                    :expected (bench-form (:expected m))
                                                    :message (some-> (:message m) bench-cut)
                                                    :contexts (vec (reverse clojure.test/*testing-contexts*))})))]
                   (try (clojure.test/test-vars [v]) @clojure.test/*report-counters*
                        (catch Throwable _ {:error 1})))]
    {:result (if (and (zero? (:fail counters 0)) (zero? (:error counters 0)) (pos? (:pass counters 0))) "pass" "fail")
     :assertions @asserts}))

(let [spec (clojure.edn/read-string (slurp ".bench-spec.edn"))
      res  (atom {})]
  (doseq [[n names] spec]
    (let [bad (when (try (require n) nil (catch Throwable t t)) (bench-load-forms! n))]
      (doseq [t names]
        (swap! res assoc (str n "/" t)
               (cond (contains? bad :ns) {:result "not loaded" :why (:ns bad)}
                     (contains? bad (str t)) {:result "does not compile" :why (get bad (str t))}
                     :else (if-let [v (ns-resolve n t)] (bench-run v) {:result "missing"}))))))
  (spit ".bench-result.edn" (pr-str @res))
  (println) (println "BENCH-RESULT written")
  (shutdown-agents)
  (System/exit 0))
