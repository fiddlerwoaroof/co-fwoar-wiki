(ns wiki.pdf-markdown
  "In a page there is no PDFBox (java/org/ stands in for the little of it wiki.extract
  names), so no PDF is read: what wiki.extract calls of the program's own wiki.pdf-markdown
  says so.")

(defn- unread [] (throw (UnsupportedOperationException. "the wiki in a browser reads Markdown, text and HTML: PDFs need the installed wiki")))

(defn markdown [& _] (unread))
(defn glyph-sheet! [& _] (unread))
