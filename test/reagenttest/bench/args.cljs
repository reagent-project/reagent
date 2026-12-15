(ns reagenttest.bench.args
  "Component argument count scenarios for the benchmark page
  (reagenttest.bench.page): n leaf components with k arguments each, in one
  parent. Checks the cost of passing the arguments to the render fn: both
  compilers call it through reagent.impl.component/call-render, which uses
  .call for up to 6 arguments and .apply for more. (Before it, the class
  compiler used .apply from 5 arguments and the function component
  compiler cljs.core/apply for all.)

  The leaves add up their arguments, so the work besides passing them is
  the same. The first argument is a counter the parent derefs, so on each
  update every leaf re-renders with new arguments.

  Each fn returns a Promise of {:mount ms, :update ms}: :update is the time
  for `updates` re-renders of all the leaves."
  (:require ["react-dom" :as react-dom]
            [reagent.core :as r]
            [reagent.dom.client :as rdomc]))

(defonce ^:private tick (r/atom 0))

(defn- leaf1 [a] [:span a])
(defn- leaf2 [a b] [:span (+ a b)])
(defn- leaf4 [a b c d] [:span (+ a b c d)])
(defn- leaf5 [a b c d e] [:span (+ a b c d e)])
(defn- leaf6 [a b c d e f] [:span (+ a b c d e f)])
(defn- leaf7 [a b c d e f g] [:span (+ a b c d e f g)])
(defn- leaf8 [a b c d e f g h] [:span (+ a b c d e f g h)])

(def arg-counts [1 2 4 5 6 7 8])

(defn- parent [n k]
  (let [t @tick]
    ;; into builds a static list of children, as if the n leaves were
    ;; written out in the :div, so they need no React keys
    (into [:div]
          (for [i (range n)]
            (case k
              1 [leaf1 t]
              2 [leaf2 t i]
              4 [leaf4 t i i i]
              5 [leaf5 t i i i i]
              6 [leaf6 t i i i i i]
              7 [leaf7 t i i i i i i]
              8 [leaf8 t i i i i i i i])))))

(defn args-once [container compiler n k updates]
  (let [root (rdomc/create-root container)
        t0 (js/performance.now)
        _ (react-dom/flushSync #(rdomc/render root [parent n k] compiler))
        t1 (js/performance.now)]
    (dotimes [_ updates]
      (swap! tick inc)
      (react-dom/flushSync r/flush))
    (let [t2 (js/performance.now)]
      (rdomc/unmount root)
      (js/Promise.resolve {:mount (- t1 t0) :update (- t2 t1)}))))
