(ns reagenttest.testwithlet)

(defmacro generated-with-let
  "Expands to a with-let whose finally clause is built with syntax-quote,
  so it is a seq, not a list."
  [bindings body fin]
  `(reagent.core/with-let ~bindings
     ~body
     (~'finally ~fin)))
