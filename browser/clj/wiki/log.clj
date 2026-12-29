(ns wiki.log "The program's logging in a page, whose console holds what is printed: no library logs there.")
(defn route! ([]) ([_level]))
(defmacro quietly [_level & body] `(do ~@body))
