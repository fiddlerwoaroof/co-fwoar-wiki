(ns wiki.ui.edit
  "A page's source edited in the browser: the editor the ✎ edit button opens in
  the page's place (CodeMirror, viewer/editor.js — a module loaded the first
  time it is wanted), ported from the hand-written viewer (viewer/app.js's
  enterEdit, saveEdit and cancelEdit), which it must match exactly.

  The editor is how the browser asks for a page's text. Saving is the command
  page-save, the one a port's sheet runs: `save` (the button, ⌘S) runs it with
  the page, what the editor holds and what the source was read with, and its
  effect (`save-page!`) writes it — whichever way the command was given its
  values. So there is one writing of a page, and the server's refusals (a save
  over a change made meanwhile, unbalanced note markers) are said the same way:
  in the editor's own line while it is open, in a sheet otherwise."
  (:require [co.fwoar.moldable.client :as client]
            [co.fwoar.moldable.dom :as dom :refer [$ esc enc]]
            [wiki.ui.page :as page]))

(defn- editing "What is being edited — {ref mtime ctrl materialized}, the viewer's — or nil." []
  (when (exists? js/state) (unchecked-get js/state "editing")))

(defn- say!
  "The editor's own line: what a save is doing, or why it was refused."
  [text err?]
  (when-let [msg ($ "#editor-msg")]
    (dom/text! msg text)
    (set! (.-className msg) (if err? "editor-msg err" "editor-msg"))))

(defn- close!
  "The editor put away (what it held is gone)."
  []
  (when-let [ed (editing)]
    (js-invoke (unchecked-get ed "ctrl") "destroy")
    (unchecked-set js/state "editing" nil)))

(defn discard!
  "Leave the editor without saving: the page as it was."
  []
  (close!)
  (js/route))

(defn save!
  "Save what the editor holds: the command page-save, with the values the editor
  has — it asks in no sheet."
  []
  (when-let [ed (editing)]
    (say! "saving…" false)
    (client/run-accepted!
     ["page-save"
      (unchecked-get ed "ref")
      {"value" (js-invoke (unchecked-get ed "ctrl") "getValue")}
      {"value" (js/JSON.stringify #js {:mtime (unchecked-get ed "mtime")
                                       :materialized (unchecked-get ed "materialized")})}]
     ($ "#editor-save"))))

(defn save-page!
  "What the command page-save does (its effect, save-page): `text` is written as
  the source of the page `ref`; `base` is what it was read with ({\"mtime\"
  \"materialized\"}, so a save over a change made meanwhile is refused). Saved,
  the editor (where it is this page's) is put away and `show-again` — (fn []) ->
  a promise of whether the state changed — shows what there now is; what the
  save warned of is then said in a sheet. A refusal is said in the editor's line,
  which stays open, or in a sheet where no editor is. -> a promise of whether
  the state changed."
  [ref text base show-again]
  (let [here? (fn [] (= ref (some-> (editing) (unchecked-get "ref"))))]
    (-> (dom/post-json "/api/save-page" {:ref ref :text text
                                         :base_mtime (get base "mtime")
                                         :materialized (get base "materialized")})
        (.then (fn [out]
                 (when (here?) (close!))
                 (-> (show-again)
                     (.then (fn [changed?]
                              (when-let [warnings (seq (get out "warnings"))]
                                (js/setTimeout #(page/tell! "Saved — with warnings" (vec warnings)) 30))
                              changed?)))))
        (.catch (fn [e]
                  (if (here?)
                    (say! (.-message e) true)
                    (page/tell! "Save this page" (.-message e)))
                  false)))))

(defn edit!
  "Open the editor on the page `ref`, in the article's place: its source as the
  server gives it to edit (GET /api/page-src: the text, when it was written, the
  notes materialized in it), under a bar that says what is edited and holds
  `discard` and `save`. What stops it opening is said in a sheet (`at`: the
  element the command came from, if any)."
  ([ref] (edit! ref nil))
  ([ref at]
  (-> (js/ensureEditor)
      (.catch (fn [_] (throw (js/Error. "the editor failed to load"))))
      (.then (fn [_]
               (-> (dom/fetch-json (str "/api/page-src?ref=" (enc ref)))
                   (.catch (fn [e] (throw (js/Error. (str "could not open the editor: " (.-message e)))))))))
      (.then (fn [data]
               ;; the editor has the article: no page's command applies while it is open
               (js/leaveDocument)
               (js/drawArticle
                (str "<div class=\"editor-bar\">\n"
                     "       <span class=\"editor-where mono\">editing " (esc ref) "</span>\n"
                     "       <span class=\"editor-msg\" id=\"editor-msg\"></span>\n"
                     "       <span class=\"editor-actions\">\n"
                     "         <button id=\"editor-cancel\">discard</button>\n"
                     "         <button id=\"editor-save\">save ⌘S</button>\n"
                     "       </span>\n"
                     "     </div>\n"
                     "     <div id=\"editor-mount\" class=\"editor-mount\"></div>")
                false)
               (let [ctrl (js-invoke (unchecked-get js/window "WikiEditor") "open"
                                     #js {:mount ($ "#editor-mount")
                                          :doc (get data "text")
                                          :onSave save!
                                          :onCancel discard!})]
                 (unchecked-set js/state "editing"
                                #js {:ref ref
                                     :mtime (get data "mtime")
                                     :ctrl ctrl
                                     :materialized (clj->js (or (get data "materialized") []))})
                 (dom/on! ($ "#editor-save") "click" (fn [_] (save!)))
                 (dom/on! ($ "#editor-cancel") "click" (fn [_] (discard!))))))
      (.catch (fn [e] (page/tell! "Edit this page" (.-message e) at))))))
