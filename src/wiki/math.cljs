(ns wiki.math
  "TeX -> MathML, by KaTeX (an npm dependency compiled into the bundles that need it):
  what the browser draws in place of a formula (wiki.ui.math) and what the native apps
  lay out themselves (wiki.native offers it to its port). It needs no page: the native
  core runs it in JavaScriptCore."
  (:require ["katex" :as katex]
            [clojure.string :as str]))

(def ^:private double-struck
  ;; the letters Unicode keeps outside the mathematical block
  {"C" "ℂ" "H" "ℍ" "N" "ℕ" "P" "ℙ" "Q" "ℚ" "R" "ℝ" "Z" "ℤ"})

(defn- offset-char
  "The character `c` moved to the alphabet that starts at code point `base`
  (A–Z, then a–z if the alphabet has them), or nil when `c` is not in it."
  [c upper lower digit]
  (let [n (.charCodeAt c 0)]
    (cond
      (and upper (<= 65 n 90))  (js/String.fromCodePoint (+ upper (- n 65)))
      (and lower (<= 97 n 122)) (js/String.fromCodePoint (+ lower (- n 97)))
      (and digit (<= 48 n 57))  (js/String.fromCodePoint (+ digit (- n 48))))))

(defn variant-char
  "One character in a mathematical alphabet (`bold`, `double-struck`) as the
  Unicode character that is that letter, or nil. Browsers' MathML no longer
  draws the `mathvariant` attribute KaTeX writes, so `\\mathbb{R}` and
  `\\mathbf{1}` would otherwise show as plain letters."
  [variant c]
  (case variant
    "bold"          (offset-char c 0x1D400 0x1D41A 0x1D7CE)
    "double-struck" (or (double-struck c) (offset-char c 0x1D538 0x1D552 0x1D7D8))
    nil))

(defn- unicode-variants [markup]
  (str/replace markup #"<(mi|mn) mathvariant=\"(bold|double-struck)\">([A-Za-z0-9])</(mi|mn)>"
               (fn [[whole tag variant c]]
                 (if-let [u (variant-char variant c)]
                   (str "<" tag " mathvariant=\"normal\">" u "</" tag ">")
                   whole))))

(defn html
  "TeX -> MathML markup; an error in the TeX is shown in place (the source, in
  red, with the message as its title), never thrown."
  [tex display?]
  (unicode-variants
   (.renderToString katex tex #js {:displayMode (boolean display?)
                                   :output "mathml"
                                   :throwOnError false})))
