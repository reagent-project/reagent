(ns reagenttest.bench.call-render
  "Render fn call scenario for the benchmark page (reagenttest.bench.page).

  Times the ways to call a render fn with the arguments from a Hiccup
  vector, without React, to pick how many arguments
  reagent.impl.component/call-render unrolls (#281):

  - :call: .call with each argument read with nth at a fixed index (the
    unrolled cases, without call-render's start offset)
  - :array: one preallocated array filled with nth, then .apply (the
    call-render fallback)
  - :call-render: call-render itself on the Hiccup vector from index 1, as
    the class compiler calls it
  - :call-render-fn: call-render on the argument subvec from index 0, as the
    function component compiler called it before it kept the whole Hiccup
    vector (#717); now it calls it like :call-render
  - :old-apply: .apply on (.slice (into-array v) 1), the class compiler's
    fallback before call-render
  - :core-apply: cljs.core/apply on the argument subvec, the function
    component compiler's call before call-render

  Uses 200 different vectors per argument count. All approaches must return
  the same sum; the run fails otherwise."
  (:require [reagent.impl.component :as comp]))

(defn- now [] (js/performance.now))

(def ^:private render-fns
  {1 (fn [a] a)
   2 (fn [a b] (+ a b))
   3 (fn [a b c] (+ a b c))
   4 (fn [a b c d] (+ a b c d))
   5 (fn [a b c d e] (+ a b c d e))
   6 (fn [a b c d e f] (+ a b c d e f))
   7 (fn [a b c d e f g] (+ a b c d e f g))
   8 (fn [a b c d e f g h] (+ a b c d e f g h))})

(def arg-counts (vec (sort (keys render-fns))))

(defn- call-unrolled [f c v]
  (case (count v)
    2 (.call f c (nth v 1))
    3 (.call f c (nth v 1) (nth v 2))
    4 (.call f c (nth v 1) (nth v 2) (nth v 3))
    5 (.call f c (nth v 1) (nth v 2) (nth v 3) (nth v 4))
    6 (.call f c (nth v 1) (nth v 2) (nth v 3) (nth v 4) (nth v 5))
    7 (.call f c (nth v 1) (nth v 2) (nth v 3) (nth v 4) (nth v 5) (nth v 6))
    8 (.call f c (nth v 1) (nth v 2) (nth v 3) (nth v 4) (nth v 5) (nth v 6)
             (nth v 7))
    9 (.call f c (nth v 1) (nth v 2) (nth v 3) (nth v 4) (nth v 5) (nth v 6)
             (nth v 7) (nth v 8))))

(defn- call-array [f c v]
  (let [n (dec (count v))
        args (make-array n)]
    (dotimes [i n]
      (aset args i (nth v (inc i))))
    (.apply f c args)))

(defn- call-render-class [f c v]
  (comp/call-render f c v 1))

(defn- call-render-fn [f c argv]
  (comp/call-render f c argv 0))

(defn- call-old-apply [f c v]
  (.apply f c (.slice (into-array v) 1)))

(defn- call-core-apply [f _c argv]
  (apply f argv))

(defn- vectors
  "200 Hiccup vectors [f a1 .. ak] and their argument subvecs."
  [k]
  (let [f (render-fns k)
        vs (into-array (for [i (range 200)]
                         (into [f] (range i (+ i k)))))]
    {:vs vs
     :argvs (into-array (map #(subvec % 1) vs))}))

(def ^:private vectors-cache (atom {}))

(defn- cached-vectors [k]
  (or (get @vectors-cache k)
      (get (swap! vectors-cache assoc k (vectors k)) k)))

(defn- run-calls [call vs n]
  (let [c #js {}
        nv (alength vs)]
    (loop [i 0 sum 0]
      (if (== i n)
        sum
        (let [v (aget vs (mod i nv))]
          (recur (inc i) (+ sum (call (nth v 0) c v))))))))

(defn- run-argvs
  "Like run-calls, but calls (call f c argv) with the argument subvec."
  [call vs argvs n]
  (let [c #js {}
        nv (alength vs)]
    (loop [i 0 sum 0]
      (if (== i n)
        sum
        (let [j (mod i nv)
              f (nth (aget vs j) 0)]
          (recur (inc i) (+ sum (call f c (aget argvs j)))))))))

(defn call-render-once
  "Resolves to {phase ms}: the time for n calls of a k-argument render fn
  with each approach."
  [k n]
  (let [{:keys [vs argvs]} (cached-vectors k)
        phases [[:call #(run-calls call-unrolled vs n)]
                [:array #(run-calls call-array vs n)]
                [:call-render #(run-calls call-render-class vs n)]
                [:call-render-fn #(run-argvs call-render-fn vs argvs n)]
                [:old-apply #(run-calls call-old-apply vs n)]
                [:core-apply #(run-argvs call-core-apply vs argvs n)]]
        results (mapv (fn [[phase f]]
                        (let [t0 (now)
                              sum (f)]
                          [phase (- (now) t0) sum]))
                      phases)
        sums (set (map #(nth % 2) results))]
    (when-not (== 1 (count sums))
      (throw (js/Error. (str "call-render mismatch: " (pr-str results)))))
    (js/Promise.resolve (into {} (map (fn [[phase t]] [phase t])) results))))
