(ns wiki.ui.edit
  "A page's source edited in the browser: the editor the ✎ edit button opens in
  the page's place (CodeMirror, viewer/editor.js — a module loaded the first
  time it is wanted), ported from the hand-written viewer (viewer/app.js's
  enterEdit, saveEdit and cancelEdit), which it must match exactly.

  The editor is how the browser asks for a page's text: the view that accepts the
  command page-save in place. Its `save` button is a gadget that accepts it
  (`data-accept-command`: the framework reads what the editor holds and what the
  source was read with, as it reads a sheet's fields; ⌘S presses it), `discard`
  one naming editor-discard, and the command's effect (`save-page!`) writes it —
  whichever way the command was given its values. So there is one writing of a page, and the server's refusals (a save
  over a change made meanwhile, unbalanced note markers) are said the same way:
  in the editor's own line while it is open, in a sheet otherwise."
  (:require [co.fwoar.moldable.dom :as dom :refer [$ esc enc]]
            [co.fwoar.moldable.outbox :as outbox]
            [wiki.write-effects]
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
  "Save what the editor holds, as its `save` button does (⌘S in the editor): the
  button is the gadget that accepts the command page-save in place."
  []
  (when (editing)
    (some-> ($ "#editor-save") .click)))

(defn save-page!
  "What the command page-save does (its effect, save-page): `text` is written as
  the source of the page `ref`; `base` is what it was read with ({\"mtime\"
  \"materialized\"}, so a save over a change made meanwhile is refused). Saved,
  the editor (where it is this page's) is put away and `show-again` — (fn []) ->
  a promise of whether the state changed — shows what there now is; what the
  save warned of is then said in a sheet. A refusal is said in the editor's line,
  which stays open, or in a sheet where no editor is. -> a promise of whether
  the state changed, rejected where the save was refused."
  [ref text base show-again]
  (let [here? (fn [] (= ref (some-> (editing) (unchecked-get "ref"))))
        ;; (the route and the body are the request the effect asks: wiki.write-effects)
        {:strs [route body]} (outbox/request ["save-page" ref text base])]
    (when (here?) (say! "saving…" false))
    (-> (dom/post-json (str "/api/" route) body)
        (.then (fn [out]
                 (when (here?) (close!))
                 (-> (show-again)
                     (.then (fn [changed?]
                              (when-let [warnings (seq (get out "warnings"))]
                                (js/setTimeout #(page/tell! "Saved — with warnings" (vec warnings)) 30))
                              changed?)))))
        ;; refused, it is said — and the command was not done: rejected, so whatever
        ;; accepted it keeps what it held
        (.catch (fn [e]
                  (if (here?)
                    (say! (.-message e) true)
                    (page/tell! "Save this page" (.-message e)))
                  (throw e))))))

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
                     ;; gadgets: `discard` names editor-discard; `save` accepts
                     ;; page-save in place — the page it has, the text read from the
                     ;; editor and what it was read with from the field beside it
                     "       <span class=\"editor-actions\">\n"
                     "         <button id=\"editor-cancel\" data-command=\"" (esc (js/JSON.stringify #js ["editor-discard"])) "\">discard</button>\n"
                     "         <button id=\"editor-save\" data-accept-command=\"" (esc (js/JSON.stringify #js ["page-save" ref]))
                     "\" data-accept-args=\"" (esc (js/JSON.stringify #js {:text "page-text" :base "page-base"})) "\">save ⌘S</button>\n"
                     "       </span><input type=\"hidden\" id=\"editor-base\" data-live=\"page-base\">\n"
                     "     </div>\n"
                     "     <div id=\"editor-mount\" class=\"editor-mount\" data-live=\"page-text\"></div>")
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
                 ;; what the editor holds is read as any live source is: by `value`
                 (js/Object.defineProperty ($ "#editor-mount") "value"
                                           #js {:configurable true
                                                :get (fn [] (js-invoke ctrl "getValue"))})
                 (set! (.-value ($ "#editor-base"))
                       (js/JSON.stringify #js {:mtime (get data "mtime")
                                               :materialized (clj->js (or (get data "materialized") []))})))))
      (.catch (fn [e] (page/tell! "Edit this page" (.-message e) at))))))
