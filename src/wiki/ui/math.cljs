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
  (:require [wiki.math :as math]))

(defn typeset!
  "Typeset the math co.fwoar.markdown drew under `root`. That parser runs on the
  server too, where there is no KaTeX, so it draws a formula as its TeX in
  `<span class=\"math\">` (data-display=\"block\" for a displayed one), the same
  on both sides; this finishes it in the browser, once."
  [^js root]
  (doseq [^js el (array-seq (.querySelectorAll root "span.math"))
          :when (not (.getAttribute el "data-typeset"))]
    (let [tex (.-textContent el)]
      (set! (.-innerHTML el) (math/html tex (= "block" (.getAttribute el "data-display"))))
      (.setAttribute el "data-typeset" "1"))))

(set! (.-wikiTypesetMath js/window) typeset!)
