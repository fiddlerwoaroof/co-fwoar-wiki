;; (what co.fwoar.moldable.client knew of the wiki)
(ns wiki.ui.shell
  "The wiki in the browser, on the moldable UI framework's client: what its own
  effects do (a note brought to attention, a search, a reply recorded, a file
  uploaded, a page handed to a model), what an address shows (a page by its
  views, a search's results, a note on its page), and what it adds to a drawn UI
  (typeset formulas, the Ask view's stream).

  Loading it registers all of that with the client (`effect!`, `on-draw!`,
  `on-attach!`) and the wiki's components, capabilities and commands (wiki.ui)."
  (:require [clojure.string :as str]
            [co.fwoar.moldable.ui :as ui]
            [co.fwoar.moldable.interact :as interact]
            [wiki.namespaces :as nss]
            [wiki.ui]
            [wiki.ui.ask :as ask]
            [wiki.ui.edit :as edit]
            [co.fwoar.moldable.client :as client :refer [plain rt run-command! ui-path value-text]]
            [co.fwoar.moldable.dom :as dom :refer [$ esc]]
            [wiki.ui.local :as local]
            [wiki.ui.math :as math]
            [co.fwoar.moldable.follow]
            [co.fwoar.moldable.live :as live]
            [co.fwoar.moldable.plugins :as plugins]
            [wiki.ui.page :as page]
            [wiki.ui.preview :as preview]
            [wiki.coverage :as coverage]
            [wiki.ui.share :as share]
            [wiki.ui.task-run :as task-run]
            [wiki.ui.upload :as upload]
            [wiki.views :as views]
            [wiki.write-effects]
            [co.fwoar.moldable.outbox :as outbox]
            [co.fwoar.moldable.route :as route]
            [co.fwoar.moldable.sse :as sse]
            [co.fwoar.moldable.views :as mv]))

(declare show-page show-annotation show-refine-setup show-search show-similar show-lost!)

(def ^:private shell-places
  ["article" "toc" "ann-index" "margin-notes" "backlinks" "graph-panel" "page-behaviours"])

(defn- remember-places!
  "Snapshot the initial contents of the shell's places once before `dom/draw!`
  reconciles against them (called after `app.js` extracts SSR datalog blocks)."
  []
  (doseq [id shell-places]
    (when-let [el ($ (str "#" id))]
      (when-not (dom/drawn? el) (dom/remember! el)))))

(defn- reconcile-place! [id html]
  (when-let [el ($ (str "#" id))]
    (when-not (dom/drawn? el) (dom/remember! el))
    (dom/draw! el (or html ""))))

(defn- draw-places!
  "Reconcile what the shell's places show via `dom/draw!`, clearing any omitted
  region cleanly and refreshing the rail's visibility; the frame's gadgets are
  drawn as their commands stand (co.fwoar.moldable.client/enablement!)."
  ([regions] (draw-places! regions {:reveal? false :scroll? true}))
  ([regions {:keys [reveal? scroll?] :or {reveal? false scroll? true}}]
   (preview/hide!)
   (when-let [art ($ "#article")]
     (if reveal?
       (do (.remove (.-classList art) "reveal")
           (.getBoundingClientRect art)
           (reconcile-place! "article" (get regions "article" ""))
           (.add (.-classList art) "reveal"))
       (do (.remove (.-classList art) "reveal")
           (reconcile-place! "article" (get regions "article" "")))))
   (doseq [id ["page-behaviours" "margin-notes" "graph-panel" "backlinks" "toc" "ann-index"]]
     (reconcile-place! id (get regions id "")))
   (doseq [id ["toc" "ann-index"]]
     (when-let [el ($ (str "#" id))]
       (set! (.-hidden el) (str/blank? (get regions id "")))))
   (when scroll? (.scrollTo js/window #js {:top 0}))
   ;; the frame's gadgets as their commands now stand (what is shown has changed)
   (client/enablement!)))

(defn sync-models!
  "Populate `state.models` from the shell's server-drawn `:model-registry` mark."
  []
  (when (exists? js/state)
    (unchecked-set js/state "models"
                   (or (some-> ($ "[data-behaviour=\"model-registry\"]")
                               (dom/data "models")
                               not-empty
                               js/JSON.parse)
                       #js {:default "" :models #js []}))))

;; ------------------------------------------------------------------- the host
;;
;; The framework's client runs in the hand-written viewer's page: everything
;; that names a property of a viewer object goes through a string, so advanced
;; compilation cannot rename it.

(declare watch-rebuild! describe-ref unchanged! wrote!)

(dom/host!
 {:mount   "#article"
  :api     "/api"
  :href    (fn [ref] (js-invoke js/NS "href" ref))
  :path    (fn [pathname] (js/wikiPath pathname))
  :title!  (fn [title] (set! (.-title js/document) (str title " — llm-wiki")))
  :set-content! (fn [html] (draw-places! {"article" html} {:reveal? true :scroll? true}))
  ;; a UI, or the designer, has the article: the kicker says so, and the page's backlinks go
  :showing! (fn [{:keys [label]}]
              (dom/text! ($ "#kicker") label)
              (reconcile-place! "backlinks" ""))
  ;; the shell tidies before another view shows: an open editor, the search box, what
  ;; came underneath the view being left
  :leaving! (fn []
              (unchanged!)
              (.dispatchEvent js/window (js/CustomEvent. "wiki:navigate")))
  ;; a command of the reader's own wrote (the framework's change, schema, facts)
  :wrote!   (fn [ref] (wrote! ref))
  :lost!    (fn [path] (show-lost! path))
  :scroll-to-fragment! (fn [id] (js/scrollToFragment id))
  :current  (fn [] (js->clj (unchecked-get js/state "current")))
  :current! (fn [m] (unchecked-set js/state "current" (clj->js m)))
  ;; a view an inspector did not work out, drawn here from its data
  :view-html local/view-html
  :ui-page (fn [name given]
             (if (seq js/WIKI_BASE)
               (local/page name given)
               (-> (dom/fetch-json (ui-path name given))
                   (.then (fn [ui] (when (get ui "rebuilding") (watch-rebuild!)) ui)))))})

;; the knowledge base's plugins that run here (plugins/*.cljs, *.cljc): each its own
;; script, added once; a share has none
(when-not (seq js/WIKI_BASE) (plugins/load!))

;; what the rest of the viewer reaches by name
;; The viewer's start is in flight (`client/busy!`) from this script's loading to the end
;; of the first route app.js's boot asks for (once the catalog and the session are
;; here): till then the page is not drawn as it will be, and `client/when-drawn` says so.
(defonce ^:private booting
  (let [booted (atom nil)]
    (client/busy! (js/Promise. (fn [resolve] (reset! booted resolve))))
    booted))

(defn- route!
  "What the address names, shown (`route/dispatch!`); the first time, the end of the
  viewer's start."
  []
  (let [p (route/dispatch!)]
    (when-let [booted @booting] (reset! booting nil) (booted p))
    p))

(unchecked-set js/window "route" route!)
(unchecked-set js/window "markActive" route/current!)
(unchecked-set js/window "drawArticle"
               (fn [html & [reveal?]]
                 (draw-places! {"article" (str html)}
                               {:reveal? (if (nil? reveal?) true (boolean reveal?))
                                :scroll? true})))
(unchecked-set js/window "showLost" (fn [what] (show-lost! what)))
(unchecked-set js/window "syncShellModels" sync-models!)
;; what this session may do (GET /api/session, asked once at boot, after a capability
;; handed over in the address has been traded for a cookie): the commands that need an
;; operation it lacks are not enabled, and their gadgets go (and a table made here — a
;; view drawn in the browser — says them as the server's does)
(defn- operations! [ops]
  (set! ui/*operations* (vec ops))
  (client/operations! (vec ops)))
(unchecked-set js/window "sessionOperations" (fn [ops] (operations! (js->clj ops))))

;; the session as the server answered it: a promise of `{:ops [...] :home ref-or-nil}`,
;; `:home` the page that was shared when this is inside a share
(defonce ^:private session (atom nil))

(defn- read-session!
  "Ask what this session may do and hand it to the command loop. A server that does not
  answer leaves a session that may do nothing."
  []
  (let [asked (-> (js/fetch "/api/session")
                  (.then (fn [res] (.json res)))
                  (.then (fn [answer]
                           (let [answer (js->clj answer)]
                             {:ops  (vec (get answer "ops"))
                              :home (get-in answer ["share" "root"])})))
                  (.catch (fn [_] {:ops [] :home nil})))]
    (reset! session asked)
    (.then asked (fn [said] (operations! (:ops said))))
    asked))
(unchecked-set js/window "readSession" read-session!)

(defn- share-home!
  "Inside a share, \"/\" is the page that was shared, not the index (which is always at
  /index): the server sends a visitor on from the share's root, and this does the same
  for a link followed inside the viewer (the wordmark). Says whether it took the
  navigation."
  []
  (if-not (seq js/WIKI_BASE)
    false
    (do (.then (or @session (read-session!))
               (fn [{:keys [home]}]
                 (.replaceState js/history nil "" (if home (js-invoke js/NS "href" home) "/index"))
                 (route/dispatch!)))
        true)))

;; the editor has the article: the page is not what is showing while it is open
;; (what then stands in the article — the editor — is under the table the frame's
;; panes hold there: its gadgets name the commands of the frame's :page table)
(declare article-table)
(unchecked-set js/window "leaveDocument" (fn [] (client/leave!) (swap! rt assoc :table (article-table)) (client/enablement!)))
(reset! page/node-click (fn [box eid ev] (client/node-click! box eid ev)))

;; ------------------------------------------------------- what is added to a drawing

(client/on-draw! ::formulas (fn [root] (math/typeset! root))) ; a :markdown component's formulas
;; a UI that asks the wiki a question does so once it is in place
(client/on-draw! ::ask (fn [_] (js/setTimeout (fn [] (ask/attach! js/document)) 0)))

;; ----------------------------------------------------------------- the effects

;; A link's card and a note's (wiki.ui.preview): what the page view's :hover
;; translators run (facts#3dd5fc81)
(client/effect! "link-card" (fn [[page] at] (preview/page-card! (str (plain page)) at) false))
(client/effect! "note-card" (fn [_ at] (preview/note-card! at) false))

;; those that only move what is on the screen (wiki.ui.page)
(client/effect! "focus-note"       (fn [[a] _] (page/focus-note! (plain a)) false))
(client/effect! "show-mark"        (fn [[a] _] (page/show-mark! (plain a)) false))
(client/effect! "edit-in-place"    (fn [[a] _] (page/edit-note! (plain a)) false))
;; the in-place editors' own buttons: gadgets, as any are
(client/effect! "leave-in-place"   (fn [[a] _] (page/leave-note! (plain a)) false))
(client/effect! "open-note-panel"  (fn [[a] _] (page/open-panel! (str (plain a))) false))
(client/effect! "close-note-panel" (fn [_ _] (page/close-panel!) false))
(client/effect! "leave-editor"     (fn [_ _] (edit/discard!) false))
(client/effect! "trash-and-reload" (fn [[a] _] (.then (page/trash-note! (plain a)) (fn [_] false))))
;; a note or record written from a sheet: filed, companions refreshed, and
;; updated in place via dom/draw! without reloading the window
;; ---- a rebuild of the graph under way. The server waits for none: what it draws
;; meanwhile is drawn over the graph as it was, and says so ("rebuilding"). The one watch
;; follows POST /api/rebuild-events, a stream that ends with the rebuild, and what is showing is
;; then asked for again — and not drawn over what is shown (facts#8d71877c): where it
;; differs, a discreet note in the frame's `changed` place says the page has changed,
;; beside a gadget naming the global table's `reload`, which shows it where it stands —
;; nothing scrolled, nothing revealed anew. Which of keeping, drawing and noting it is
;; the framework's to say (interact/underneath), as it is a native port's. A share has no
;; such route, and nothing is rebuilt behind it.
;; What the reader wrote themself — a page saved from its editor, a note filed, a ticket
;; moved, a `change` — is the exception (facts#fb0046ce): each such write is held here by
;; what was shown (`written`, interact/wrote) until the rebuild that follows has ended,
;; and what that rebuild brings to it is drawn again whole, not noted (interact/rebuilt).
(declare refresh-companions! adopt-page!)
(defonce ^:private rebuild-watch (atom nil)) ; the one rebuild stream followed ({:abort}), or nil
(defonce ^:private came (atom nil)) ; what came underneath what is shown: {:ref :ui} of a page, {} of a UI, or nil
(defonce ^:private written (atom [])) ; the reader's own writes, by what was shown (interact/wrote)

(defn- shown-key
  "What is shown, as the reader's writes are held by: a page by its ref, a UI by its name."
  ([] (let [cur (dom/current)]
        (if (= "ui" (get cur "kind")) ["ui" (str (get cur "name"))] (shown-key (get cur "ref")))))
  ([ref] ["page" (str ref)]))

(defn- wrote!
  "A command of the reader's own has written, with what is shown (or the page `ref`, about
  to be shown): held until the rebuild it began has ended, which is followed."
  [ref]
  (swap! written interact/wrote (if (seq (str ref)) (shown-key ref) (shown-key)))
  (watch-rebuild!))

(defn- unchanged!
  "Nothing is waiting underneath what is shown: the note goes."
  []
  (reset! came nil)
  (when-let [el ($ "#changed")]
    (when-not (.-hidden el)
      (reconcile-place! "changed" "")
      (set! (.-hidden el) true))))

(defn- note-changed!
  "What is shown has changed underneath it: `waiting` is what came (`came`), and the
  note says so, in the framework's words, beside the gadget that shows it."
  [waiting]
  (reset! came waiting)
  (when-let [el ($ "#changed")]
    (let [{:strs [text command label]} interact/changed-note]
      (reconcile-place! "changed" (str "<p class=\"changed-note\"><span class=\"changed-text\">" (esc text) "</span> "
                                       "<button type=\"button\" class=\"changed-reload\" data-command=\"" (esc (js/JSON.stringify #js [command])) "\">"
                                       (esc label) "</button></p>"))
      (set! (.-hidden el) false))))

(def ^:private page-places
  "The places a page's view fills, compared with what came to say whether it changed."
  ["article" "toc" "ann-index" "margin-notes" "backlinks" "graph-panel" "page-behaviours"])

(defn- page-again
  "The page `ref` drawn again over the graph as it now is -> a promise of the server's
  answer, or nil where what came cannot stand for it (another page shown meanwhile, or a
  drawing still waiting on something)."
  [ref]
  (-> (client/busy! (dom/fetch-json (ui-path (get (describe-ref ref) "ui") {"page" ref})))
      (.then (fn [ui]
               (let [article (get-in ui ["regions" "article"])]
                 (when (and (= ref (get (dom/current) "ref"))
                            (seq article) (not (str/includes? article "ui-waiting")))
                   ui))))
      (.catch (fn [_] nil))))

(defn- offer-again!
  "A rebuild has ended: what is showing, asked for again, and kept, drawn or said to
  have changed as the framework says (interact/underneath) — told whether it is the
  reader's own doing (`own`: the rebuild a write of theirs began). Not while its source
  is being edited. A UI document's drawing is not asked for: it is said to have changed,
  and its reload draws it again by its difference — or, the reader's own, drawn so now."
  [own]
  (let [cur  (dom/current)
        kind (get cur "kind")
        ref  (get cur "ref")]
    (cond
      (and (exists? js/state) (unchecked-get js/state "editing")) nil
      (= "ui" kind)
      ;; (a UI that follows a source shows work going on: it is watched, and drawn)
      (case (interact/underneath {"shown" true "whole" true "own" own
                                  "follows" (some? ($ "[data-follow]"))})
        "note" (note-changed! {})
        "draw" (do (unchanged!) (client/redraw! false))
        nil)
      (and ref (= "page" (get cur "view")))
      (.then (page-again ref)
             (fn [ui]
               (when ui
                 (when (get ui "rebuilding") (watch-rebuild!))
                 (let [regions (get ui "regions")
                       same    (every? (fn [id] (if-let [el ($ (str "#" id))]
                                                  (dom/drawn-as? el (get regions id ""))
                                                  true))
                                       page-places)]
                   (case (interact/underneath {"shown" true "whole" true "same" same "own" own})
                     "note" (note-changed! {:ref ref :ui ui})
                     "draw" (do (unchanged!) (adopt-page! ref ui {:quiet? true}))
                     nil))))))))

(defn- reload!
  "The `reload` command's effect: what is shown, as it now is — what came underneath it,
  drawn where it stands; with nothing waiting, asked for again and drawn so. -> a promise
  of false (no UI state changed)."
  []
  (let [{waiting :ref ui :ui} @came
        cur (dom/current)
        ref (get cur "ref")]
    (unchanged!)
    (cond
      (= "ui" (get cur "kind")) (.then (js/Promise.resolve (client/redraw! false)) (fn [_] false))
      (and waiting ui (= waiting ref)) (do (adopt-page! ref ui {:quiet? true}) (js/Promise.resolve false))
      (and ref (= "page" (get cur "view")))
      (.then (page-again ref) (fn [ui] (when ui (adopt-page! ref ui {:quiet? true})) false))
      :else (js/Promise.resolve false))))

(client/effect! "reload" (fn [_ _] (reload!)))

(defn- watch-rebuild!
  "Follow the graph's rebuild to its end, as a Server-Sent Event (POST
  /api/rebuild-events; ticket:691155aa); if one was under way, ask for what is shown
  again and offer it (`offer-again!`). At its end the reader's own writes are let go
  of, whether one was under way or not (interact/rebuilt): what comes after is not theirs."
  []
  (when (and (not (seq js/WIKI_BASE)) (nil? @rebuild-watch))
    (reset! rebuild-watch
            (sse/follow! "/api/rebuild-events" {}
                            (fn [{:strs [type rebuilt]}]
                              (when (= "end" type)
                                (reset! rebuild-watch nil)
                                (let [{:strs [own] held "written"} (interact/rebuilt @written (shown-key))]
                                  (reset! written held)
                                  (when rebuilt
                                    (-> (js/Promise.resolve (refresh-companions!))
                                        (.then (fn [_] (offer-again! own))))))))
                            {:on-error (fn [_] (reset! rebuild-watch nil))
                             :on-end   (fn [] (reset! rebuild-watch nil))}))))

(defn- refresh-companions! []
  (preview/forget!)
  (when (exists? js/state)
    (some-> (unchecked-get js/state "texts") .clear)
    (-> (js/Promise.all #js [(-> (dom/fetch-json "/catalog.json")
                                 (.then (fn [c] (unchecked-set js/state "idx" (clj->js c))))
                                 (.catch (fn [_] nil)))
                             (-> (dom/fetch-json "/backlinks.json")
                                 (.then (fn [b] (unchecked-set js/state "backlinks" (clj->js b))))
                                 (.catch (fn [_] nil)))])
        (.catch (fn [_] nil)))))

(defn- show-again!
  "After something was written from a command: what the viewer keeps of the
  wiki is read again, and what is showing is drawn again — a UI by the command
  loop (-> a promise of true), a page by its route (false). The graph is rebuilt
  after a write and nothing waits for that: it is drawn once more when the
  rebuild has ended (watch-rebuild!) — the reader's own write, drawn and not noted
  (`wrote!`; `wrote?` false where nothing was written: a refusal)."
  ([] (show-again! true))
  ([wrote?]
  (if wrote? (wrote! nil) (watch-rebuild!))
  (-> (js/Promise.resolve (refresh-companions!))
      (.then (fn [_]
               (if (= "ui" (get (dom/current) "kind"))
                 true
                 (do (route/dispatch!) false)))))))

(defn- filed!
  "Write `body` to the server's route `path`, then show what there now is. A
  refusal is said in a sheet headed `what`."
  [what path body]
  (-> (dom/post-json path body)
      (.then (fn [_] (show-again!)))
      (.catch (fn [e] (page/tell! what (.-message e)) false))))

(defn- written!
  "`filed!`, of an effect that writes (its arguments plain): the route and the body are
  the request the effect asks of the server (wiki.write-effects), said once for every
  side. The browser sends it at once."
  [what effect]
  (let [{:strs [route body]} (outbox/request effect)]
    (filed! what (str "/api/" route) body)))
;; a ticket filed from its sheet: the server records it, and the fact it cites
(client/effect! "file-ticket"  (fn [[a b] _] (written! "File a ticket" ["file-ticket" (value-text a) (value-text b)])))
;; a ticket taken, done or dropped and a review item resolved (the commands of the
;; documents `tickets` and `review`): the object and what was said of the move — who
;; takes it, what was done, why not. The server refuses as the command line does (a
;; ticket someone has does not start), and that is said in a sheet
(doseq [[effect what] [["start-ticket" "Start the ticket"]
                       ["finish-ticket" "Close the ticket as done"]
                       ["drop-ticket" "Drop the ticket"]
                       ["resolve-review" "Resolve the question"]]]
  (client/effect! effect (fn [[a b] _] (written! what [effect (str (plain a)) (value-text b)]))))
;; a world's plan checked and recorded, applied, and cleaned up after (below; the commands of the
;; view frame-plan): the world is all the server is told — what is applied is the plan
;; as recorded and decided on, under the request's token narrowed to it (wiki.frame-write)
(client/effect! "frame-check" (fn [[w] _] (filed! "Check the plan" "/api/frame-check" {:world (str (plain w))})))

;; a world restarted in place from what its verification found (POST /api/frame-retry,
;; wiki.frame-retry): the world and the model the reader chose in the sheet; with no model
;; named nothing is asked. It runs on the server as a task run of its own, said when begun
(client/effect! "frame-retry"
                (fn [[w model] at]
                  (let [world (str (plain w)) model (str/trim (value-text model))]
                    (if (str/blank? model)
                      (do (page/tell! "Retry from its verification" "choose the model to ask first" at) false)
                      (-> (dom/post-json (str js/WIKI_BASE "/api/frame-retry") {:world world :model model})
                          (.then (fn [{:strs [id]}]
                                   (page/tell! "Retry from its verification"
                                               [(str "begun as task-run:" id ": " world " is asked again with what its verification found, then verified again")
                                                "Its steps are followed in Run a task; Check the plan once it has ended"])
                                   false))
                          (.catch (fn [e] (page/tell! "Retry from its verification" (.-message e)) false)))))))

;; a world or a task run that stopped, resumed where it stopped (POST /api/frame-resume,
;; wiki.frame-resume): the world's frame or the run, and the model the reader chose in the
;; sheet; with no model named nothing is asked. It runs on the server as the run's own job
;; (its id kept), or a task run of its own for a world no run names, said when begun
(client/effect! "frame-resume"
                (fn [[x model] at]
                  (let [ref (str (plain x)) model (str/trim (value-text model))
                        body (if (str/starts-with? ref "task-run:") {:run ref :model model} {:world ref :model model})]
                    (if (str/blank? model)
                      (do (page/tell! "Resume" "choose the model to ask first" at) false)
                      (-> (dom/post-json (str js/WIKI_BASE "/api/frame-resume") body)
                          (.then (fn [{:strs [id]}]
                                   (page/tell! "Resume"
                                               [(str "resumed as task-run:" id ": only what was left is asked, then it goes on up to your approval of the plan")
                                                "Its steps are followed in Run a task and in the world's Progress"])
                                   false))
                          (.catch (fn [e] (page/tell! "Resume" (.-message e)) false)))))))

;; cleanup after a world was applied (POST /api/frame-cleanup): it runs on the server's
;; own thread (embeddings take minutes); its steps are followed as they come, as
;; Server-Sent Events (POST /api/frame-cleanup-events; ticket:691155aa), then said in a
;; sheet, each with what it did — and where it stopped, why
(defn- cleanup-said! [world]
  (let [steps (atom [])]
    (sse/follow! (str js/WIKI_BASE "/api/frame-cleanup-events") {:world world}
                    (fn [{:strs [type status] :as ev}]
                      (case type
                        "step" (swap! steps conj ev)
                        "end"  (page/tell! (str "Cleanup of " world (if (= "done" status) ": done" ": stopped"))
                                           (vec (for [{:strs [n name status said]} @steps] (str n " " name " (" status "): " said))))
                        nil))
                    {:on-error (fn [m] (page/tell! "Clean up after the run" m))})))
;; applying a world's plan: the approval is the run's only click, and its cleanup begins
;; by itself on the server (ticket:99c6f1c2) — followed here as when begun by hand
(client/effect! "frame-apply"
                (fn [[w] _]
                  (let [world (str (plain w))]
                    (-> (dom/post-json "/api/frame-apply" {:world world})
                        (.then (fn [{:strs [cleanup]}]
                                 (cond
                                   (get cleanup "refused") (page/tell! "Clean up after the run" (get cleanup "refused"))
                                   ;; (a page that follows the cleanup itself — the run's —
                                   ;; shows its steps in place: ticket:8f3f4434)
                                   (and cleanup (not ($ "[data-behaviour=\"frame-cleanup\"]"))) (cleanup-said! world))
                                 (show-again!)))
                        (.catch (fn [e] (page/tell! "Apply the plan" (.-message e)) false))))))
(client/effect! "frame-cleanup"
                (fn [[a] _]
                  (let [world (str (plain a))]
                    (-> (dom/post-json "/api/frame-cleanup" {:world world})
                        (.then (fn [_]
                                 (if ($ "[data-behaviour=\"frame-cleanup\"]")
                                   (do (task-run/follow-cleanup! world true) false)
                                   (do (cleanup-said! world) false))))
                        (.catch (fn [e] (page/tell! "Clean up after the run" (.-message e)) false))))))
;; a note rewritten, a passage marked: one effect each, whichever way the command
;; was given its values — the card's own editor and the selection's panel, or a
;; sheet. Where the note is on the page being read it is shown in place
;; (wiki.ui.page); elsewhere what is showing is drawn again
(client/effect! "rewrite-note"
                (fn [[a b] _]
                  (-> (page/rewrite-note! (str (plain a)) (value-text b))
                      (.then (fn [elsewhere?] (if elsewhere? (show-again!) false))))))
(client/effect! "annotate"
                (fn [[a b c] _] (page/file-passage! (str (plain a)) (value-text b) (value-text c) "annotation" show-again!)))
;; a page's source written: one effect, whether the editor or a sheet gave the text
(client/effect! "save-page"
                (fn [[a b c] _]
                  (let [base (try (js->clj (js/JSON.parse (value-text c))) (catch :default _ {}))]
                    (edit/save-page! (str (plain a)) (value-text b) (if (map? base) base {}) show-again!))))
;; a share link made (POST /api/share): copied, and said in a sheet with the link —
;; to copy by hand where the clipboard is refused — and how it is withdrawn. Its
;; mode left empty, the server chooses one; its depth left empty, the page alone.
(client/effect! "share-page"
                (fn [[page mode depth without expires note] _]
                  (-> (dom/post-json "/api/share" {:ref (plain page) :mode (value-text mode)
                                                   :depth (let [d (js/parseInt (value-text depth) 10)] (if (js/isNaN d) 0 d))
                                                   :without (vec (sort (coverage/read-written (value-text without))))
                                                   :expires (value-text expires) :note (value-text note)})
                      (.then (fn [out]
                               (let [link (str (or (get out "base") (.-origin js/location)) (get out "path"))
                                     n    (count (get out "pages"))
                                     what (if (= "page" (get out "mode"))
                                            "a plain page"
                                            (str n " page" (when (not= 1 n) "s") ", in the viewer"))]
                                 (-> (js/Promise.resolve nil)
                                     (.then (fn [_] (.writeText (.-clipboard js/navigator) link)))
                                     (.then (fn [_] true) (fn [_] false))
                                     (.then (fn [copied?]
                                              (-> (client/ask!
                                                   {:title "Share this page"
                                                    :html (str "<p class=\"ui-notice\">" (esc (str what (if copied? ": the link is copied" ": the share link")))
                                                               "</p><p class=\"share-result\"><input class=\"mono share-url\" readonly"
                                                               " aria-label=\"share link\" value=\"" (esc link) "\" /></p>"
                                                               "<p class=\"share-hint\">Anyone with this link can read what it covers, without signing in."
                                                               " Withdraw it with <code>bin/wiki share --revoke</code>.</p>")
                                                    :describing? true}
                                                   nil)
                                                  (.catch (fn [_] nil)))
                                              (some-> ($ "dialog.ui-describing[open] .share-url") .select)
                                              false))))))
                      (.catch (fn [e] (page/tell! "Share this page" (str "could not create the link: " (.-message e))) false)))))
;; the owner's shared lists (POST /api/list, wiki.lists/act!: the commands list-*, the
;; document `lists`): what is done, the list, thing or link it is done to, and what its sheet
;; gave. What was done is said and what is showing drawn again. A link made or asked for
;; comes in the answer alone: copied, and shown once in a sheet (to copy by hand where the
;; clipboard is refused), never drawn and never kept; so is the whole record with its
;; claims, asked for. What the Worker or Cloudflare refused is said as it was refused
(defn- shown-once!
  "Say what a command on a list answered: its address, copied and shown once; its lines."
  [{:strs [said address lines]}]
  (cond
    address
    (-> (js/Promise.resolve nil)
        (.then (fn [_] (.writeText (.-clipboard js/navigator) address)))
        (.then (fn [_] true) (fn [_] false))
        (.then (fn [copied?]
                 (-> (client/ask!
                      {:title "A link to the list"
                       :html (str "<p class=\"ui-notice\">" (esc (str said (if copied? ": copied" ""))) "</p>"
                                  "<p class=\"share-result\"><input class=\"mono share-url\" readonly"
                                  " aria-label=\"the link\" value=\"" (esc address) "\" /></p>"
                                  "<p class=\"share-hint\">Whoever has it may do what it says: give it only to whom it is for."
                                  " It is not shown again here; end it from the list's links.</p>")
                       :describing? true}
                      nil)
                     (.catch (fn [_] nil)))
                 (some-> ($ "dialog.ui-describing[open] .share-url") .select))))
    lines (page/tell! said (if (seq lines) lines ["nothing was done to it yet"]))
    :else nil))
(client/effect! "shared-list"
                (fn [[op object & values] _]
                  (-> (dom/post-json "/api/list" {:op (value-text op) :object (value-text object)
                                                  :values (mapv value-text values)})
                      (.then (fn [out] (shown-once! out) (show-again!)))
                      (.catch (fn [e] (page/tell! "Lists" (.-message e)) (show-again! false))))))
;; in the sheet that asks for a share's values: a page of what it would cover is
;; left out, or put back (wiki.ui.share)
(client/effect! "share-leave-out" (fn [[page] at] (share/toggle! (value-text page) at) false))
(client/effect! "highlight"
                (fn [[a b c] _] (page/file-passage! (str (plain a)) (value-text b) (value-text c) "highlight" show-again!)))
(client/effect! "facet"            (fn [[a] at] (page/facet! at (str (plain a))) false))
;; of a streamed answer (wiki.ui.ask)
(client/effect! "ask-refine"       (fn [_ _] (ask/refine!) false))
(client/effect! "ask-file"         (fn [[a] _] (ask/file! (value-text a)) false))
;; a page handed to a model: the model and the note are values (a sheet gave them)
(client/effect! "refine"
                (fn [[a b c] _]
                  (js/runPageRefine (str (plain a)) #js {:model (value-text b) :instruction (str/trim (value-text c))})
                  false))

;; what an address shows (the route table's commands)
(client/effect! "show-home"       (fn [_ _] (when-not (share-home!) (show-page "index")) false))
(client/effect! "show-page"       (fn [[a] _] (show-page (str (plain a))) false))
(client/effect! "show-similar"    (fn [[a] _] (show-similar (str (plain a))) false))
;; the graph explorer is the UI document `graph`: run by name (the Go menu, its keys),
;; this goes to the address the route table gives it, which shows it
(client/effect! "show-graph"
                (fn [_ _]
                  (route/go! (or (:path (route/path-for (route/table) "show-ui" {"name" "graph"})) "/ui/graph"))
                  false))
;; a query explored: the explorer's address for it
(client/effect! "wiki/explore-query"
                (fn [[a b] _]
                  (set! (.-href js/location)
                        (str js/WIKI_BASE (mv/explorer-href (value-text a) (if (seq (value-text b)) [(value-text b)] []) "graph")))
                  false))
(client/effect! "show-annotation" (fn [[a] _] (show-annotation (str (plain a))) false))

;; the sidebar's search
(client/effect! "search"
                (fn [[a] _]
                  (let [q (str/trim (str (plain a)))]
                    (if (= q "") (route/dispatch!) (show-search q))
                    false)))
;; A question is put to the model named, and to no other: with none named nothing
;; is asked (the command that issues this asks for what it lacks first).
(client/effect! "ask-with"
                (fn [[a m] _]
                  (let [q     (str/trim (str (plain a)))
                        model (str/trim (str (plain m)))]
                    ;; (a session that may not ask has no such command: it is not enabled)
                    (when (and (seq q) (seq model)) (js/askQuestion q #js {:model model}))
                    false)))
(client/effect! "search-mode"
                (fn [[a] _]
                  (let [mode (str (plain a))
                        box  ($ "#search")]
                    (when (not= mode (unchecked-get js/state "searchMode"))
                      (unchecked-set js/state "searchMode" mode)
                      (live/publish! "search/mode" [[mode]])
                      (when box
                        (set! (.-placeholder box) (case mode "lexical" "consult the catalog…" "semantic" "ask in meaning…" "ask the whole memex…"))
                        (if (seq (str/trim (.-value box))) (show-search (str/trim (.-value box))) (route/dispatch!))))
                    false)))
(client/effect! "toggle-catalog"
                (fn [_ _] (js/setCatalogOpen (not (some-> ($ ".stacks") .-classList (.contains "catalog-open")))) false))
;; the top bar's buttons: each acts on the page being shown — what the showing
;; view's `page` slot holds, which is what its command's :when was asked about
(defn- page-shown [] (some-> (get-in @rt [:state "page"]) str not-empty))
(client/effect! "edit-current"   (fn [_ at] (when-let [ref (page-shown)] (edit/edit! ref at)) false))
(client/effect! "refine-current" (fn [_ _] (when-let [ref (page-shown)] (show-refine-setup ref)) false))
;; (the page is shared by the command a port runs: it asks, in its sheet, for the rest)
;; what is like it: the address of that view (inside a share the address is the share's)
(client/effect! "similar-current"
                (fn [_ _]
                  (when-let [ref (page-shown)]
                    (dom/navigate! (str "/similar" (js-invoke js/NS "href" ref))))
                  false))
;; the month after or before the one a journal's page shows: the graph says which it is
;; (wiki.journal-months/step, the graph function journal-step), and that page is shown
(client/effect! "journal-step"
                (fn [[journal by] _]
                  (let [args [(str (plain journal)) (or (page-shown) (str (plain journal))) (str (plain by))]]
                    (-> (dom/fetch-json (dom/api "graph?fn=journal-step&args=" (js/encodeURIComponent (js/JSON.stringify (clj->js args)))))
                        (.then (fn [out] (when-let [ref (not-empty (str (get out "result")))] (show-page ref)) false))
                        (.catch (fn [_] false))))))
(client/effect! "share-current"  (fn [_ at] (when-let [ref (page-shown)] (run-command! ["share-page" ref] {} at)) false))

;; what the reader typed in reply to an object, recorded as a fact by the
;; server (it answers once the graph has it, so the redraw shows it)
(client/effect! "reply"
                (fn [[a b] at]
                  (let [{:strs [route body lacks]} (outbox/request ["reply" (plain a) (value-text b)])
                        box  (some-> at (dom/closest ".ui-reply"))
                        note (some-> box ($ ".ui-reply-note"))
                        say  (fn [s] (when note (dom/text! note s)))]
                    (if lacks
                      (do (say lacks) false)
                      (do (say "recording…")
                          (-> (dom/post-json (str "/api/" route) body)
                              (.then (fn [out]
                                       (wrote! nil)
                                       (when-let [area (some-> box ($ "textarea"))] (set! (.-value area) ""))
                                       (say (str "recorded as " (get out "cite")))
                                       true))
                              (.catch (fn [e] (say (str "not recorded: " (.-message e))) false))))))))

;; files held by a :files gadget (the upload box's: components/upload.edn) uploaded
;; for ingest: each file is sent, then the batch is filed in raw/ under the name
;; given and queued (wiki.ui.upload). The files are those held by the gadget the command was given by
;; (`client/files-given`: the one its button's view holds the files in); what becomes
;; of them is said under them (the gadget's live `said`). While they are sent another
;; press sends nothing (and leaves what is said of them). What could not be done rejects: only a command done has the
;; box cleared (the framework clears an accepting view once its command is done)
(client/effect! "upload-files"
                (fn [[files name note model] at]
                  (let [live  (client/files-given at :files (value-text files))
                        held  (when live (client/files-held live))
                        say   (fn [s] (when live (client/files-said! live s)))
                        refuse (fn [s] (say s) (js/Promise.reject (js/Error. s)))]
                    (cond
                      ;; nothing is sent: where files would be chosen, it says so
                      (empty? held) (refuse "choose files first")
                      ;; (a second press while they are sent: refused, the line saying how
                      ;; far they have got left as it is)
                      (not (client/files-sending! live true)) (js/Promise.reject (js/Error. "already uploading"))
                      :else
                      (-> (upload/file! held {:name (value-text name) :note (value-text note) :say say
                                              :model (str/trim (str (value-text model)))})
                          (.then (fn [out]
                                   (say (str "filed " (str/join ", " (get out "paths"))
                                             (let [{:strs [id error]} (get out "run")]
                                               (cond id    (str " — its ingest is under way (task-run:" id
                                                                "), up to the plan's approval: follow it in Run a task")
                                                     error (str " — queued for ingest; not begun: " error)
                                                     :else " — queued for ingest"))
                                             (when-let [why (get out "uncommitted")] (str " (not committed: " why ")"))))
                                   ;; the server answers once the graph has the request:
                                   ;; the page is drawn again, the queue showing it
                                   true))
                          (.catch (fn [e] (refuse (str "not filed: " (.-message e)))))
                          (.finally (fn [] (client/files-sending! live false))))))))

;; ------------------------------------------------------------ what an address shows

(defn- describe-ref [ref]
  ;; the viewer's registry is a script's own `const NS`: a global name, but not a
  ;; property of the window, so it is read as the name it is
  (binding [nss/*namespaces* (some-> (when (exists? js/NS) js/NS)
                                     (unchecked-get "registry")
                                     not-empty
                                     (js->clj :keywordize-keys true))]
    (views/describe-ref ref)))

(defn- catalog-title [path]
  (or (some-> (unchecked-get js/state "idx") (unchecked-get "docs") (unchecked-get path)
              (unchecked-get "title"))
      path))

(defn- shown-as
  "How the viewer shows a ref by its view: derived from `wiki.views/describe-ref`
  plus the browser's catalog title and scroll arrival."
  [raw]
  (let [{:strs [ref kind ns rest ui path kicker annotatable] named "title" :as described} (describe-ref raw)
        ns-obj (when ns (js-invoke js/NS "byName" ns))
        ;; what the frame marks for it — the part of the viewer, the page — is said
        ;; once, for the browser and a native port's core alike
        {:strs [part] marked "ref"} (views/shows described)]
    (assoc
     (case kind
      "index"
      {:ui ui :path kicker :title (catalog-title path)
       :current {:kind kind :path path :ns nil :rest nil :ref nil :view "page"}}

      ;; the log — its newest month — or one month of it (log:2026-12)
      "log"
      {:ui ui :path kicker :title named
       :current {:kind kind :path path :ns nil :rest nil :ref nil :view "page"}}

      ;; the facts, likewise a month at a time
      "facts"
      {:ui ui :path kicker :title named
       :current {:kind "facts" :view "page"}
       ;; a fact named in the address (#<id>) is brought into view and flashed. An
       ;; address from before the facts were a file a month (/facts#<id>) names no
       ;; month: where the fact is not on this page the server is asked for the text
       ;; of the month that holds it, whose line for the fact gives the month to show
       :arrive (fn []
                 (let [id (some-> (.-hash js/location) (subs 1) js/decodeURIComponent not-empty)]
                   (if (or (nil? id) (.getElementById js/document (str "fact-" id)) (not= "facts" ref))
                     (js/scrollToLocationHash (fn [id] (str "fact-" id)) #js {:behavior "smooth" :block "center"} true)
                     (-> (js/fetch (str js/WIKI_BASE "/api/markdown?ref=" (dom/enc (str "facts#" id))))
                         (.then (fn [^js r] (when (.-ok r) (.json r))))
                         (.then (fn [^js out]
                                  (when-let [[_ month] (some->> (some-> out .-text str/split-lines)
                                                                (some #(when (str/starts-with? % (str id " ")) %))
                                                                (re-find #"^[^ ]+ ([0-9]{4}-[0-9]{2})"))]
                                    (.replaceState js/history nil "" (str js/WIKI_BASE "/facts:" month "#" (dom/enc id)))
                                    (dom/route!))))
                         (.catch (fn [_] nil))))))}

      "federated"
      {:ui ui :path kicker :title nil
       :current {:kind "federated" :ns ns-obj :rest rest :ref ref :path path :view "page"}}

      "raw"
      {:ui ui :path kicker :title path
       :current {:kind "raw" :ns ns-obj :rest rest :ref ref :path path
                 :annotatable annotatable :view "page"}}

      "source"
      {:ui ui :path kicker :title (if (= "source" ui) rest path)
       :current {:kind "source" :ns ns-obj :rest rest :ref ref :path path :view "page"}}

      {:ui ui :path kicker :title (catalog-title path)
       :current {:kind "page" :path path :ns ns-obj :rest rest :ref ref :view "page"}})
     :active [part marked])))

(defn- adopt-page!
  "A page drawn by its UI document (ui/page.edn, ui/source.edn), in the viewer's
  shell: `ui` is nil where it arrived drawn (the shell carries its command
  table), or the server's answer for it — its regions are then reconciled into
  the shell's places via `dom/draw!`. The viewer is told what page is showing,
  so what acts on the current page (edit, share, refine) does, and the page's
  behaviour is attached to what its components drew (wiki.ui.page)."
  ([ref ui] (adopt-page! ref ui nil))
  ([ref ui {:keys [quiet?]}]
  ;; drawn over a graph being rebuilt (or arrived drawn, which does not say): asked once
  ;; more after, and offered (`offer-again!`). Arriving afresh, nothing is waiting under it
  (when-not quiet? (unchanged!))
  (when (or (nil? ui) (get ui "rebuilding")) (watch-rebuild!))
  (when-not (unchecked-get js/state "models") (sync-models!))
  (let [{:keys [path title current active arrive] ui-name :ui} (shown-as ref)
        art   ($ "#article")
        ui    (or ui (some-> ($ "#page-ui") .-textContent not-empty js/JSON.parse js->clj))]
    (dom/current! current)
    (dom/text! ($ "#kicker") path)
    (when title (set! (.-title js/document) (str title " — llm-wiki")))
    (if-let [regions (get ui "regions")]
      (draw-places! regions {:reveal? (not quiet?) :scroll? (not quiet?)})
      ;; a page that arrived drawn: snapshot its SSR places
      ;; so future navigations diff cleanly; open at top unless fragment/ann scrolls
      (do (preview/hide!)
          (remember-places!)
          (set! (.-scrollRestoration js/history) "manual")
          (.scrollTo js/window #js {:top 0})))
    ;; a page whose title is its drawn heading (a federated page's)
    (when-not title
      (set! (.-title js/document) (str (some-> ($ art "h1") .-textContent) " — llm-wiki")))
    ;; (its commands that say :when came answered with the drawing: what acts on
    ;; the page shown — edit, share, refine — is enabled by them)
    (swap! rt merge {:name ui-name :table (get ui "table") :state (get ui "state" {"page" ref})
                     :context "command" :accepting nil :tested {}
                     :holds (get-in ui ["tested" "commands"] {}) :draw nil :source nil})
    ;; the server draws a formula as its TeX; it is typeset here (before the notes
    ;; are placed: it changes heights)
    (math/typeset! art)
    (math/typeset! ($ "#margin-notes"))
    (page/behave!)
    (page/hydrate-blocks! art (:ref current))
    (js/markActive (first active) (second active))
    (when-not quiet? (if arrive (arrive) (js/scrollToLocationHash))))))

(defn- drawn-page
  "A page as its own address serves it — the shell with the page's view drawn in
  it — read back as what GET /api/ui/<name> answers: {\"regions\" \"table\"
  \"state\"}, or nil when the shell came without this page drawn. It is how a
  share link follows a link: the page's address is all a share serves of it,
  and all its mirror keeps, so nothing else is asked for."
  [ref html]
  (let [doc (.parseFromString (js/DOMParser.) html "text/html")
        art (.querySelector doc "#article")]
    (when (and art (= ref (.getAttribute art "data-drawn")))
      (merge (some-> (.querySelector doc "#page-ui") .-textContent not-empty js/JSON.parse js->clj)
             {"regions" (into {} (for [id ["article" "toc" "ann-index" "margin-notes" "backlinks" "graph-panel" "page-behaviours"]
                                       :let [el (.querySelector doc (str "#" id))]
                                       :when el]
                                   [id (.-innerHTML el)]))}))))

(defn show-annotation
  "A note's own address (/ann:<id>): the page it is on, at the note. The address
  becomes the page's, without a step in the history."
  [id]
  (let [page-ref (some-> (unchecked-get js/state "idx") (unchecked-get "docs")
                         (unchecked-get (str "annotations/" id ".md")) (unchecked-get "pages") (aget 0))]
    (if-not page-ref
      (show-lost! (str "ann:" id))
      (do (.replaceState js/history nil "" (get (describe-ref (str page-ref "#ann:" id)) "href"))
          (show-page page-ref)))))

(defn show-lost!
  "Show the missing/unrenderable-file view via the `:lost` component and `draw-places!`."
  [what]
  (dom/current! {:kind "lost"})
  (client/leave!) ; no page is showing: what acts on one does not apply
  (dom/text! ($ "#kicker") "not on the shelf")
  (js/markActive nil nil)
  (draw-places! {"article" (ui/draw-component :lost {:object (str what)} {})}
                {:reveal? true :scroll? true}))

(defonce ^{:private true
           :doc "How many pages have been asked for: an answer is drawn only if no page was
  asked for after it."}
  pages-asked (atom 0))

(defonce ^{:private true
           :doc "The request for what the article is to show — a page, the results of a
  search, the pages like one — last made (`dom/supersede!`): the next one aborts it."}
  article-asking (atom nil))

(defn show-page
  "The viewer's route for a page — a wiki page (ui/page.edn), a source
  (ui/source.edn), every other kind — which app.js calls as showPage. The view
  is drawn by the server. On a first load it arrived in the shell (the article
  says which page was drawn): it is adopted as it is, and nothing is asked for.
  When a link is followed the drawing is asked of the server (in a share, of the
  page's own address) and reconciled into the shell's places. A page there is
  nothing to draw of is said to be missing.

  The answer is drawn only if this is still the page asked for: none was asked
  for after it, and what the viewer shows is what it showed then (whatever
  shows itself says so: `dom/current!`). A slow answer for a page left meanwhile
  — for another page, the list of UIs, the graph — would be drawn over what was
  opened since, and the viewer told it shows that page. (The address does not
  say: a command that shows a page puts its address in the bar afterwards.)

  And the request for a page is aborted when the next thing is asked for — a
  page, a search, the pages like one: it ends there, where it would have run on
  for an answer nobody draws."
  [ref]
  (let [{:strs [ref] ui-name "ui"} (describe-ref ref)
        signal  (dom/supersede! article-asking)
        art     ($ "#article")
        turn    (swap! pages-asked inc)
        showing (fn [] (unchecked-get js/state "current"))
        shown   (showing)
        still?  (fn [] (and (= turn @pages-asked) (identical? shown (showing))))]
    (if (some #{".."} (str/split ref #"[:/]"))
      (show-lost! ref) ; no path climbs out of its folder
    (if (= ref (.getAttribute art "data-drawn"))
      (do (.removeAttribute art "data-drawn")
          (adopt-page! ref nil))
      (do
        (.removeAttribute art "data-drawn")
        ;; (in flight until its answer is here: `client/when-drawn`)
        (-> (client/busy!
             (if (seq js/WIKI_BASE)
               ;; in a share: the page's own address, drawn
               (-> (js/fetch (str (.-pathname js/location) (.-search js/location)) #js {:signal signal})
                   (.then (fn [r] (if (.-ok r) (.text r) (throw (js/Error. "not found")))))
                   (.then (fn [html] (drawn-page ref html))))
               (dom/fetch-json (ui-path ui-name {"page" ref}) {:signal signal})))
            (.then (fn [ui]
                     ;; drawn, and its text was at hand (a file that is not text has no view)
                     (let [article (get-in ui ["regions" "article"])]
                       (when (still?)
                         (if (and (seq article) (not (str/includes? article "ui-waiting")))
                           (adopt-page! ref ui)
                           (show-lost! ref))))))
            ;; (aborted: something else was asked for, and it is that which shows)
            (.catch (fn [e] (when (and (not (dom/aborted? e)) (still?)) (show-lost! ref))))))))))

(defonce ^:private search-seq (atom 0)) ; the latest search asked for: an older answer is dropped

(defn show-search
  "The viewer's search results by their view, ui/search.edn (in the preview, as
  something is typed in the search box): the server looks and draws the cards,
  which are reconciled into `#article` via `dom/draw!`. It says it is looking
  meanwhile, and drops an answer that a later search or another page has
  overtaken."
  [q]
  (let [seq    (swap! search-seq inc)
        signal (dom/supersede! article-asking) ; the search typed before this, or a page on its way, ends here
        mode   (let [m (unchecked-get js/state "searchMode")] (if (#{"hybrid" "semantic" "lexical"} m) m "hybrid"))
        stale? (fn [] (or (not= seq @search-seq) (not= "search" (get (dom/current) "kind"))))]
    (dom/current! {:kind "search" :view "page"})
    (client/leave!) ; the page that was showing is not, from now
    (dom/text! ($ "#kicker") (get {"hybrid" "fused retrieval" "semantic" "semantic resonance" "lexical" "catalog lookup"} mode))
    (set! (.-title js/document) (str "“" q "” — llm-wiki"))
    (js/markActive nil nil)
    (draw-places! {"article" (str "<div class=\"results-head\">divining for <em>" (esc q) "</em>…</div>")}
                  {:reveal? true :scroll? true})
    ;; in a share the view is drawn here, from the share's own search: its mirror
    ;; answers a search but draws nothing
    (-> (client/busy!
         (if (not-empty js/WIKI_BASE) ; (`seq` is this search's number here)
           (local/page "search" {"q" (str "=" q) "mode" (str "=" mode)})
           (dom/fetch-json (ui-path "search" {"q" (str "=" q) "mode" (str "=" mode)}) {:signal signal})))
        (.then (fn [ui]
                 (when-not (stale?)
                   (draw-places! {"article"         (get-in ui ["regions" "article"] "")
                                  "page-behaviours" (get-in ui ["regions" "page-behaviours"] "")}
                                 {:reveal? true :scroll? true})
                   (swap! rt merge {:name "search" :table (get ui "table") :state (get ui "state" {})
                                    :context "command" :accepting nil :tested {}
                                    :holds (get-in ui ["tested" "commands"] {}) :draw nil :source nil}))))
        (.catch (fn [e]
                  (when-not (or (dom/aborted? e) (stale?))
                    (draw-places! {"article" (str "<p class=\"no-results\">search unavailable: " (esc (.-message e)) "</p>")}
                                  {:reveal? true :scroll? true})))))))

(defn show-similar
  "The pages most like one, by their view, ui/similar.edn, at its own address
  (/similar/<ref>): the server draws it, and inside a share — whose mirror keeps
  files and draws nothing — it is drawn here, from the share's own neighbours.json
  (wiki.ui.local): what is like the page among the pages the share covers. An
  answer another address has overtaken is dropped."
  [ref]
  (let [{:strs [ref]} (describe-ref ref)
        here?  (fn [] (let [cur (dom/current)] (and (= "similar" (get cur "kind")) (= ref (get cur "ref")))))
        signal (dom/supersede! article-asking)
        given  {"of" ref}]
    (dom/current! {:kind "similar" :ref ref :view "page"})
    (client/leave!) ; the page that was showing is not, from now
    (dom/text! ($ "#kicker") "similar pages")
    (set! (.-title js/document) "Similar pages — llm-wiki")
    (js/markActive nil nil)
    (-> (client/busy!
         (if (seq js/WIKI_BASE)
           (local/page "similar" given)
           (dom/fetch-json (ui-path "similar" given) {:signal signal})))
        (.then (fn [ui]
                 (when (here?)
                   (draw-places! {"article"         (get-in ui ["regions" "article"] "")
                                  "page-behaviours" (get-in ui ["regions" "page-behaviours"] "")}
                                 {:reveal? true :scroll? true})
                   (swap! rt merge {:name "similar" :table (get ui "table") :state (get ui "state" {})
                                    :context "command" :accepting nil :tested {}
                                    :holds (get-in ui ["tested" "commands"] {}) :draw nil :source nil}))))
        (.catch (fn [e] (when (and (not (dom/aborted? e)) (here?)) (show-lost! (str "similar/" ref))))))))

;; what the hand-written viewer and the end-to-end test reach by name
(unchecked-set js/window "showPage" show-page)
(unchecked-set js/window "showSearchView" show-search)


(defn- article-table
  "The table of a UI drawn here in the article with none of its own (the Ask view):
  what the frame's panes hold there, as the server wrote it beside the frame's
  (#shell-ui's \"article\"), else the table every UI has."
  []
  (or (some-> ($ "#shell-ui") .-textContent not-empty js/JSON.parse js->clj (get "article"))
      (ui/table {})))

(defn show-ask
  "The viewer's Ask view by its components (app.js calls it as showAskView, in
  the preview): the frame is drawn here by the :ask component, with no request,
  and the answer streamed into it (wiki.ui.ask). Its gadgets run on the command
  table every UI has."
  [q opts]
  (let [opts (js->clj (or opts #js {}))]
    ;; (no model named: nothing is asked, and nothing that is showing is left)
    (when (seq (str (get opts "model")))
      (swap! rt merge {:name "ask" :table (article-table) :state {"q" q "model" (str (get opts "model"))}
                       :context "command" :accepting nil :tested {} :holds {} :draw nil :source nil})
      (ask/ask! q opts))))
(unchecked-set js/window "showAskView" show-ask)

(defn show-refine-setup
  "Refining a page, in the preview (app.js calls it as showRefineSetupView from
  the page's refine button): the command refine-page is issued with the page,
  and asks for its model and note in a sheet over the page."
  [ref]
  (when-not (get-in @rt [:table "commands" "refine-page"])
    (swap! rt assoc :table (article-table)))
  (run-command! ["refine-page" ref]))
(unchecked-set js/window "showRefineSetupView" show-refine-setup)
(unchecked-set js/window "uiTestState"
               (fn [] (clj->js (assoc (select-keys @rt [:state :context :tested :holds])
                                      :files (into {} (for [[live fs] @client/held-files] [live (mapv #(.-name %) fs)]))
                                      ;; what a mouse resting does, in the table in force
                                      :hover (vec (for [t (get-in @rt [:table "translators"]) :when (= "hover" (get t "gesture"))]
                                                    [(get t "from") (first (get t "command"))]))))))

;; one root command listener on the shell (after `on-attach!` hooks are registered)
;; handles every gadget and presentation across its places and recalls #ask-model on mount
;; and the two contexts on the screen (facts#84690bb9): the frame's, on the shell, and
;; the shown UI's, on each place a UI fills — the frame's own presentations (its
;; sidebar) are answered by the frame's table, what a page drew by the page's
(when-let [shell ($ "#shell")]
  (client/context! shell :frame)
  (doseq [id shell-places] (client/context! ($ (str "#" id)) :shown))
  (client/hear! shell))
