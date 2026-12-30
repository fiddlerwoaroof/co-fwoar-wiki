(ns wiki.frame-rules
  "The frame rules: how a frame of the frame harness inherits from its prototypes, as
  Datalog rules (the operator's decision: inheritance is Datalog rules,
  frame-store-harness-for-llm-agents). One text, read on every side: the harness
  gives it to a world's graph_query (wiki.frame), and wiki.ui registers it as the
  rule set :frame, which a view asks for with `[:rules :frame]` among a source's
  inputs (co.fwoar.moldable.graph/rules!).

    (frame-chain ?f ?p)               the frame and its prototypes, up the chain
    (frame-attr ?f ?a ?v ?from)       an attribute of the frame: its own, else the
                                      nearest prototype's; ?from the frame it is of
    (slot-attr ?f ?name ?a ?v ?from)  the same for an attribute of a slot
    (slot-value ?f ?name ?v ?from)    a slot's filler, its own else inherited
    (frame-slot ?f ?name)             the frame's slots, its own and inherited
    (open-slot ?f ?name)              a slot nothing in the chain fills
    (slot-order ?f ?name ?o)          a slot's place, its own or inherited; a slot
                                      with none comes last (1000000)
    (slot-type ?f ?name ?t)           the presentation type its filler is (:slot/type), its
                                      own, else its prototype's where it gives the slot no
                                      shape of its own either (another shape is another type)
    (slot-validator ?f ?name ?vn ?v)  a validator ?v of the frame's slot ?name, named
                                      ?vn: the nearest frame's in the chain that has one
                                      of that name on that slot (a sub-stereotype's of
                                      the same name overrides its prototype's; one of a
                                      new name is added)
    (frame-validator ?f ?vn ?v)       the same for a validator of the frame itself
    (slot-proposal ?f ?name ?p)       the proposal prototype ?p of the frame's slot ?name:
                                      the one that :frame/proposes what the slot makes
                                      (its :slot/makes, its own or inherited)
    (slot-template ?f ?name)          a slot a world has none of itself: one it makes for
                                      each item of a list (:slot/each), and no sub-frame's
    (frame-part ?f ?p)                the frame and every frame that is part of it: those
                                      that fill its slots (:frame/fills), and theirs
    (item-validator ?f ?name ?vn ?v)  a validator ?v of each item the slot makes: its
                                      proposal prototype's (and that one's prototypes'),
                                      unless the slot has one of that name (a
                                      slot-validator of the same name overrides it)

  A world's slot made from a template (:slot/made-from, ticket:38742847) inherits it: what
  it does not say itself — its question, type, validators — is what the template's name
  gives in the same frame, so slot-attr, slot-type and slot-validator read through it
  (but :slot/each, which makes a template of a slot). open-slot leaves a template out, and
  a slot retired.

  An attribute given as a constant is bound to a variable before a not-join
  (datascript refuses a constant among a not-join's variables). A rule is never called
  with `_` for an argument, here or in a query that uses these: Datahike then finds
  nothing; name the variable instead (`?unused`)."
  (:require [clojure.edn :as edn]))

(def text
  "The rules as EDN text: what a graph_query's % is given."
  "[[(frame-chain ?f ?p) [(identity ?f) ?p]]
 [(frame-chain ?f ?p) [?f :frame/prototype ?q] (frame-chain ?q ?p)]
 [(frame-attr ?f ?a ?v ?from) [?f ?a ?v] [(identity ?f) ?from]]
 [(frame-attr ?f ?a ?v ?from) [?f :frame/prototype ?p] (frame-attr ?p ?a ?v ?from) [(identity ?a) ?attr] (not-join [?f ?attr] [?f ?attr _])]
 [(slot-attr ?f ?name ?a ?v ?from) [?s :slot/of ?f] [?s :slot/name ?name] [?s ?a ?v] [(identity ?f) ?from]]
 [(slot-attr ?f ?name ?a ?v ?from) [?f :frame/prototype ?p] (slot-attr ?p ?name ?a ?v ?from) [(identity ?a) ?attr] (not-join [?f ?name ?attr] [?s :slot/of ?f] [?s :slot/name ?name] [?s ?attr _])]
 [(slot-attr ?f ?name ?a ?v ?from) [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/made-from ?t] (slot-attr ?f ?t ?a ?v ?from) [(not= ?a :slot/each)] [(identity ?a) ?attr] (not-join [?s ?attr] [?s ?attr _])]
 [(slot-value ?f ?name ?v ?from) [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/value ?v] [(identity ?f) ?from]]
 [(slot-value ?f ?name ?v ?from) [?f :frame/prototype ?p] (slot-value ?p ?name ?v ?from) (not-join [?f ?name] [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/value _])]
 [(frame-slot ?f ?name) (frame-chain ?f ?p) [?s :slot/of ?p] [?s :slot/name ?name]]
 [(open-slot ?f ?name) (frame-slot ?f ?name) (not-join [?f ?name] (slot-value ?f ?name ?unused1 ?unused2)) (not-join [?f ?name] (slot-template ?f ?name)) (not-join [?f ?name] [?r :slot/of ?f] [?r :slot/name ?name] [?r :slot/retired true])]
 [(slot-template ?f ?name) (slot-attr ?f ?name :slot/each ?unused8 ?unused9) (not-join [?f ?name] (slot-attr ?f ?name :slot/frame ?unused10 ?unused11))]
 [(frame-part ?f ?p) [(identity ?f) ?p]]
 [(frame-part ?f ?p) [?s :slot/of ?f] [?q :frame/fills ?s] (frame-part ?q ?p)]
 [(slot-order ?f ?name ?o) (slot-attr ?f ?name :slot/order ?o ?unused3)]
 [(slot-order ?f ?name ?o) (frame-slot ?f ?name) (not-join [?f ?name] [?s :slot/of ?p] [?s :slot/name ?name] [?s :slot/order _] (frame-chain ?f ?p)) (not-join [?f ?name] [?m :slot/of ?f] [?m :slot/name ?name] [?m :slot/made-from ?unused12]) [(ground 1000000) ?o]]
 [(slot-type ?f ?name ?t) [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/type ?t]]
 [(slot-type ?f ?name ?t) [?f :frame/prototype ?p] (slot-type ?p ?name ?t) (not-join [?f ?name] [?s :slot/of ?f] [?s :slot/name ?name] (or [?s :slot/type _] [?s :slot/shape _]))]
 [(slot-type ?f ?name ?t) [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/made-from ?m] (slot-type ?f ?m ?t)]
 [(slot-validator ?f ?name ?vn ?v) [?s :slot/of ?f] [?s :slot/name ?name] [?s :slot/made-from ?m] (slot-validator ?f ?m ?vn ?v)]
 [(slot-validator ?f ?name ?vn ?v) [?s :slot/of ?f] [?s :slot/name ?name] [?v :validator/of ?s] [?v :validator/name ?vn]]
 [(slot-validator ?f ?name ?vn ?v) [?f :frame/prototype ?p] (slot-validator ?p ?name ?vn ?v) (not-join [?f ?name ?vn] [?s :slot/of ?f] [?s :slot/name ?name] [?x :validator/of ?s] [?x :validator/name ?vn])]
 [(frame-validator ?f ?vn ?v) [?v :validator/of ?f] [?v :validator/name ?vn] [?f :frame/kind ?unused5]]
 [(frame-validator ?f ?vn ?v) [?f :frame/prototype ?p] (frame-validator ?p ?vn ?v) (not-join [?f ?vn] [?x :validator/of ?f] [?x :validator/name ?vn])]
 [(slot-proposal ?f ?name ?p) (slot-attr ?f ?name :slot/makes ?k ?unused6) [?p :frame/proposes ?k]]
 [(item-validator ?f ?name ?vn ?v) (slot-proposal ?f ?name ?p) (frame-validator ?p ?vn ?v) (not-join [?f ?name ?vn] (slot-validator ?f ?name ?vn ?unused7))]]")

(def rules "The rules as data." (edn/read-string text))
