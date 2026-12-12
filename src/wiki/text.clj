(ns wiki.text
  "Text primitives with the exact semantics the Python scripts had.

  The backend is being ported from Python, and its outputs (graph transactions,
  the search index, ...) are compared byte for byte against the Python ones. Java
  and Python disagree in small ways that show up in that comparison — which
  characters are whitespace, what ends a line, what a regex `\\w` is, whether a
  string is indexed by code point — so the ported code goes through these helpers
  rather than the nearest clojure.string function."
  (:require [clojure.string :as str])
  (:import (java.nio ByteBuffer)
           (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)
           (java.nio.file Files)))

(defn space?
  "str.isspace(): Unicode whitespace, including no-break spaces (which
  Character/isWhitespace excludes)."
  [^long cp]
  (or (Character/isWhitespace (int cp))
      (Character/isSpaceChar (int cp))
      (= cp 0x85)))

(defn strip
  "str.strip(): trim Unicode whitespace from both ends."
  ^String [^String s]
  (let [n (count s)
        start (loop [i 0]
                (if (and (< i n) (space? (.codePointAt s i)))
                  (recur (+ i (Character/charCount (.codePointAt s i))))
                  i))
        end (loop [j n]
              (if (and (> j start) (space? (.codePointBefore s j)))
                (recur (- j (Character/charCount (.codePointBefore s j))))
                j))]
    (subs s start end)))

(defn strip-chars
  "str.strip(chars) for a set of characters."
  ^String [^String s chars]
  (let [cs (set chars)
        n (count s)
        start (loop [i 0] (if (and (< i n) (cs (.charAt s i))) (recur (inc i)) i))
        end (loop [j n] (if (and (> j start) (cs (.charAt s (dec j)))) (recur (dec j)) j))]
    (subs s start end)))

(defn rstrip-chars
  "str.rstrip(chars)."
  ^String [^String s chars]
  (let [cs (set chars)]
    (loop [j (count s)]
      (if (and (pos? j) (cs (.charAt s (dec j))))
        (recur (dec j))
        (subs s 0 j)))))

(defn clip-words
  "Character slice [offset, ~offset+limit) snapped to the nearest word boundary,
  counting code points. The cut lands on whitespace, at whichever boundary (just
  before or just after offset+limit) is closer, so a word is never split; a run of
  non-whitespace longer than the limit is hard-cut at the target.
  -> [slice start end total]; end < total means more remains, and a follow-up read
  resumes at end."
  [^String s offset limit]
  (let [cps    (.toArray (.codePoints s))
        total  (alength cps)
        start  (min (max 0 (long offset)) total)
        target (+ start (max 1 (long limit)))
        sub    (fn [a b] (strip (String. cps (int a) (int (- b a)))))]
    (if (>= target total)
      [(sub start total) start total total]
      (let [back  (loop [b target] (if (and (> b start) (not (space? (aget cps (dec b))))) (recur (dec b)) b))
            fwd   (loop [f target] (if (and (< f total) (not (space? (aget cps f)))) (recur (inc f)) f))
            cands (cond-> [] (> back start) (conj back) (< fwd total) (conj fwd))
            end   (if (seq cands)
                    (apply min-key #(Math/abs (long (- % target))) (reverse cands))
                    target)]
        [(sub start end) start end total]))))

(def ^:private line-break
  #"\r\n|[\n\r\u000b\u000c\u001c\u001d\u001e\u0085\u2028\u2029]")

(defn splitlines
  "str.splitlines(): split on every line boundary Python recognises; no trailing
  empty line."
  [^String s]
  (if (= s "")
    []
    (let [parts (str/split s line-break -1)]
      (if (= "" (peek parts)) (pop parts) parts))))

(defn cp-count
  "len(s): the number of code points."
  ^long [^String s]
  (.codePointCount s 0 (count s)))

(defn cp-take
  "s[:n], counting code points."
  ^String [^String s ^long n]
  (if (<= (cp-count s) n)
    s
    (subs s 0 (.offsetByCodePoints s 0 n))))

(defn truncate
  "Python's `(s[:n] + \"…\") if len(s) > n else s`."
  ^String [^String s ^long n]
  (if (> (cp-count s) n) (str (cp-take s n) "…") s))

(def ^:dynamic *kept*
  "Where a history is replayed (wiki.graph.replay): an atom {path {what value}} of what
  was learned of a file — its text, what is extracted from it — kept while the file does
  not change, the replay forgetting a file's when a commit changes it. nil elsewhere:
  nothing is kept."
  nil)

(defn kept
  "What `compute` learns of the file `f` (`what` names it): kept, where a replay keeps
  what it learns (`*kept*`), else computed."
  [^java.io.File f what compute]
  (if-let [a *kept*]
    (let [k [(.getPath f) what]
          v (get-in @a k ::none)]
      (if (identical? v ::none)
        (let [v (compute)] (swap! a assoc-in k v) v)
        v))
    (compute)))

(defn kept-all
  "As `kept`, for what is learned of several files together: kept while none of them
  changes."
  [files what compute]
  (if-let [a *kept*]
    (let [ks    (mapv (fn [^java.io.File f] [(.getPath f) what]) files)
          held  (map #(get-in @a % ::none) ks)
          token (first held)]
      (if (and (seq ks) (not (identical? token ::none)) (every? #(identical? token %) held))
        (second token)
        (let [token [(Object.) (compute)]]
          (swap! a (fn [m] (reduce #(assoc-in %1 %2 token) m ks)))
          (second token))))
    (compute)))

(defn read-text
  "Path.read_text(encoding=\"utf-8\", errors=\"replace\"): decode UTF-8 and apply
  universal newlines (\\r\\n and \\r become \\n)."
  ^String [^java.io.File f]
  (kept f :text
        #(-> (String. (Files/readAllBytes (.toPath f)) StandardCharsets/UTF_8)
             (str/replace "\r\n" "\n")
             (str/replace "\r" "\n"))))

(defn- read-strict [^java.io.File f]
  (try
    (-> (.newDecoder StandardCharsets/UTF_8)
        (.onMalformedInput CodingErrorAction/REPORT)
        (.onUnmappableCharacter CodingErrorAction/REPORT)
        (.decode (ByteBuffer/wrap (Files/readAllBytes (.toPath f))))
        str
        (str/replace "\r\n" "\n")
        (str/replace "\r" "\n"))
    (catch CharacterCodingException _ nil)
    (catch java.io.IOException _ nil)))

(defn read-text-strict
  "Path.read_text(encoding=\"utf-8\"): as read-text, but nil when the file is not
  valid UTF-8 (where Python raises UnicodeDecodeError) or cannot be read."
  [^java.io.File f]
  (kept f :strict #(read-strict f)))

;; Regex fragments. In a Python str pattern \w, \s and \d are Unicode-aware, `$`
;; and `.` treat only \n as a line break; Java's defaults differ on all counts.
(def word-class
  "Python's \\w: letters, numbers and underscore (no combining marks)."
  "[\\p{L}\\p{N}_]")

(def word-re (re-pattern (str word-class "+")))

(defn word-count
  "len(re.findall(r\"\\w+\", s))."
  ^long [^String s]
  (count (re-seq word-re s)))

(defn squeeze
  "re.sub(r\"\\s+\", \" \", s)."
  ^String [^String s]
  (str/replace s #"(?U)\s+" " "))

(defn title-of
  "A document's title: its first `# ` heading, else the start of its first
  non-heading line, else `fallback`."
  [^String text fallback]
  (or (some (fn [line]
              (cond
                (str/starts-with? line "# ") (strip (subs line 2))
                (and (not= "" (strip line)) (not (str/starts-with? line "#")))
                (cp-take (strip line) 60)))
            (splitlines text))
      fallback))

(defn spit-whole!
  "Write `content` to file `f` so that a reader never finds it half-written: to a file
  beside it, then moved into its place. For what is written while requests are being
  answered (a rebuild's files: nothing waits for a rebuild)."
  [^java.io.File f content]
  (let [tmp (java.io.File. (.getParentFile (.getAbsoluteFile f)) (str "." (.getName f) ".writing"))]
    (spit tmp content :encoding "UTF-8")
    (try (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                   (into-array java.nio.file.CopyOption
                                               [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
         (catch java.nio.file.AtomicMoveNotSupportedException _
           (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                     (into-array java.nio.file.CopyOption
                                                 [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))))
    nil))
