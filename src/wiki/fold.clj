(ns wiki.fold
  "Unicode folding shared by the lexical index builder and every query path, so
  the same transformation runs at index time and search time.

  In order: lowercase; expand the multigraphs a reader would type either way —
  Latin ligatures and German umlauts — into two ASCII letters before any
  diacritic stripping (æ/ä -> ae, œ/ö -> oe, ü -> ue, ß -> ss; naive NFKD would
  turn ö into o + diaeresis and then lose the e); then NFKD and drop the remaining
  combining marks (é -> e, ﬁ -> fi). Tokenization ([a-z0-9]+) runs on top.

  Port of scripts/text_fold.py; keep in sync with viewer/fold.js."
  (:import (java.text Normalizer Normalizer$Form)
           (java.util Locale)))

(def ^:private multigraph
  {\ä "ae" \ö "oe" \ü "ue" \ß "ss" \æ "ae" \œ "oe"})

(def ^:private combining?
  "Does a code point have a non-zero canonical combining class
  (unicodedata.combining)? The JDK exposes no accessor for the class, but it does
  apply canonical ordering: placed after U+0345 (class 240, the highest in use), a
  character is moved in front of it by NFD exactly when its own class is non-zero
  and lower."
  (memoize
   (fn [^long cp]
     (or (= cp 0x345)
         (let [probe (str (String. (Character/toChars 0x345)) (String. (Character/toChars (int cp))))]
           (not= probe (Normalizer/normalize probe Normalizer$Form/NFD)))))))

(defn fold
  "Lowercase, expand ligature/umlaut multigraphs, strip remaining diacritics."
  ^String [^String s]
  (let [s  (.toLowerCase (Normalizer/normalize s Normalizer$Form/NFC) Locale/ROOT)
        sb (StringBuilder.)
        _  (doseq [c s] (.append sb (get multigraph c c)))
        s  (Normalizer/normalize (str sb) Normalizer$Form/NFKD)
        n  (count s)
        out (StringBuilder.)]
    (loop [i 0]
      (when (< i n)
        (let [cp (.codePointAt s i)]
          ;; ASCII is never a combining mark: skip the lookup for the common case
          (when (or (< cp 0x300) (not (combining? cp)))
            (.appendCodePoint out cp))
          (recur (+ i (Character/charCount cp))))))
    (str out)))

(defn tokenize
  "The index's terms for a text: [a-z0-9]+ runs of the folded text."
  [s]
  (re-seq #"[a-z0-9]+" (fold s)))
