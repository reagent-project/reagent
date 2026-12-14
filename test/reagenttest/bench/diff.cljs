(ns reagenttest.bench.diff
  "Dep diff scenario for the benchmark page (reagenttest.bench.page).

  Times the two branches of Reaction._update-watching in isolation: finding
  the atoms added and removed between the old and new derefed arrays with
  indexOf, and with JS Sets. Run at several dep counts, it shows where the
  two break even, which is what reagent.ratom/linear-diff-max is set from
  (128x128 at the time of writing).

  Uses 200 different array pairs per size, so the JIT can't specialize on
  one input. With one atom changed, most indexOf lookups hit halfway
  through the array; with all changed, every lookup scans all of it, which
  is the worst case for indexOf. Both approaches must find the same
  number of changes; the run fails otherwise.")

(defn- now [] (js/performance.now))

(def ^:private pool (into-array (for [i (range 4096)] #js {:id i})))

(defn- pairs
  "Array of [old new] arrays of k distinct objects. `changing` is :one (the
  last one replaced in new) or :all (new has none of old's)."
  [k changing]
  (into-array
   (for [c (range 200)]
     (let [old (into-array (for [j (range k)]
                             (aget pool (mod (+ (* c 7) j) 2048))))
           new (if (= :all changing)
                 (into-array (for [j (range k)]
                               (aget pool (+ 2048 (mod (+ (* c 7) j) 2048)))))
                 (doto (.slice old)
                   (aset (dec k) (aget pool (+ 2048 (mod c 2048))))))]
       #js [old new]))))

(def ^:private pairs-cache (atom {}))

(defn- cached-pairs [k changing]
  (or (get @pairs-cache [k changing])
      (get (swap! pairs-cache assoc [k changing] (pairs k changing))
           [k changing])))

(defn- diff-index-of
  "Number of atoms added and removed, found with indexOf."
  [old-arr new-arr]
  (let [n-old (alength old-arr)
        n-new (alength new-arr)
        added (loop [i 0 c 0]
                (if (== i n-new)
                  c
                  (recur (inc i)
                         (if (== -1 (.indexOf old-arr (aget new-arr i))) (inc c) c))))]
    (loop [i 0 c added]
      (if (== i n-old)
        c
        (recur (inc i)
               (if (== -1 (.indexOf new-arr (aget old-arr i))) (inc c) c))))))

(defn- diff-sets
  "Number of atoms added and removed, found with JS Sets."
  [old-arr new-arr]
  (let [new (js/Set. new-arr)
        old (js/Set. old-arr)
        n-old (alength old-arr)
        n-new (alength new-arr)
        added (loop [i 0 c 0]
                (if (== i n-new)
                  c
                  (recur (inc i)
                         (if (.has old (aget new-arr i)) c (inc c)))))]
    (loop [i 0 c added]
      (if (== i n-old)
        c
        (recur (inc i)
               (if (.has new (aget old-arr i)) c (inc c)))))))

(defn- run-diffs [f ps n]
  (let [np (alength ps)]
    (loop [i 0 c 0]
      (if (== i n)
        c
        (let [p (aget ps (mod i np))]
          (recur (inc i) (+ c (f (aget p 0) (aget p 1)))))))))

(defn diff-once
  "Resolves to {:index-of ms, :sets ms}: the time for the same number of
  diffs of k-atom arrays with each approach. The count is scaled with k to
  keep each phase in the tens of ms. `changing` is :one or :all."
  [k changing]
  (let [ps (cached-pairs k changing)
        n (max 200 (js/Math.ceil (/ 5e7 (+ (* k k) (* 50 k)))))
        t0 (now)
        a (run-diffs diff-index-of ps n)
        t1 (now)
        b (run-diffs diff-sets ps n)
        t2 (now)]
    (when-not (== a b)
      (throw (js/Error. (str "diff mismatch: indexOf " a ", Sets " b))))
    (js/Promise.resolve {:index-of (- t1 t0) :sets (- t2 t1)})))
