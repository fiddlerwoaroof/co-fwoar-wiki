(ns wiki.ui.math
  "LaTeX math in Markdown: `$…$` inline and `$$…$$` as a block, rendered by
  KaTeX (an npm dependency compiled into this bundle) as MathML, which browsers
  draw themselves — no stylesheet or fonts to ship.

  The Markdown engine (wiki.markdown.wiki) finds the math — the inline form is
  strict, since a dollar sign is also money — and draws it as its TeX in an
  element this script then typesets in place (`typeset!`), wherever Markdown is
  shown: pages, sources, facts, notes, answers.

  The server's own rendering (wiki.render: the page a crawler or a reader
  without scripts gets) leaves the source as written."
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

(defn typeset!
  "Typeset the math co.fwoar.markdown drew under `root`. That parser runs on the
  server too, where there is no KaTeX, so it draws a formula as its TeX in
  `<span class=\"math\">` (data-display=\"block\" for a displayed one), the same
  on both sides; this finishes it in the browser, once."
  [^js root]
  (doseq [^js el (array-seq (.querySelectorAll root "span.math"))
          :when (not (.getAttribute el "data-typeset"))]
    (let [tex (.-textContent el)]
      (set! (.-innerHTML el) (html tex (= "block" (.getAttribute el "data-display"))))
      (.setAttribute el "data-typeset" "1"))))

(set! (.-wikiTypesetMath js/window) typeset!)
