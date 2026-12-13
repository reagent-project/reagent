(ns reagenttest.bench.as-element
  "as-element scenarios for the benchmark page (reagenttest.bench.page):
  turning n hello-world Hiccup elements into React elements with the class
  compiler, the function component compiler and a defc component.

  Each fn returns a Promise of {:create ms}."
  (:require [reagent.core :as r]
            [reagent.impl.protocols :as p]
            [reagent.impl.template :as tmpl]))

(defn- hello-world-component []
  [:h1 "Hello world"])

(r/defc hello-world-defc []
  [:h1 "Hello world"])

(def ^:private functional-compiler (r/create-compiler {:function-components true}))

(defn- time-create [compiler el n]
  (let [t0 (js/performance.now)]
    (dotimes [_ n]
      (p/as-element compiler el))
    (js/Promise.resolve {:create (- (js/performance.now) t0)})))

(defn class-once [n]
  (time-create tmpl/class-compiler [hello-world-component] n))

(defn functional-once [n]
  (time-create functional-compiler [hello-world-component] n))

(defn defc-once [n]
  (time-create tmpl/class-compiler [hello-world-defc] n))
