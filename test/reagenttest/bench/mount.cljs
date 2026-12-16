(ns reagenttest.bench.mount
  "Mount/unmount scenarios for the benchmark page (reagenttest.bench.page).

  - table-*: a table of rows x cols cell components. Each row derefs a
    cursor, each cell derefs a shared ratom and a cursor, so every component
    render and every cursor creates a Reaction (watching nil on first run).
  - reactions: React-free. Creates n reactions that each deref k ratoms,
    runs them, then disposes them. Isolates Reaction dependency tracking.
  - reactions-update: React-free. n reactions that each deref k ratoms, of
    which `changing` depend on a switch ratom. Times toggling the switch, so
    every reaction re-runs with a different set of derefed atoms. With
    :reorder, the same atoms are derefed in a different order instead.

  Each *-once fn returns a Promise of {:mount ms, :unmount ms}."
  (:require ["react-dom" :as react-dom]
            [reagent.core :as r]
            [reagent.dom.client :as rdomc]
            [reagent.ratom :as ratom]))

(defn- now [] (js/performance.now))

;;; Table

(defonce selected (r/atom nil))
(defonce data (r/atom nil))

(defn init-data! [rows cols]
  (reset! data (vec (for [i (range rows)]
                      {:label (str "row " i)
                       :cells (vec (for [j (range cols)] (* i j)))}))))

(defn- cell [i j]
  (let [v @(r/cursor data [i :cells j])
        sel @selected]
    [:td {:class (when (= sel [i j]) "selected")} v]))

(defn- row [i cols]
  (let [label @(r/cursor data [i :label])]
    (into [:tr [:th label]]
          (for [j (range cols)]
            ^{:key j} [cell i j]))))

(defn- table [rows cols]
  [:table
   (into [:tbody]
         (for [i (range rows)]
           ^{:key i} [row i cols]))])

(defn- macrotask
  "Promise resolved on the next task (after pending microtasks), without
  setTimeout's clamping."
  []
  (js/Promise.
   (fn [resolve]
     (let [ch (js/MessageChannel.)]
       (set! (.-onmessage (.-port1 ch)) (fn [_] (resolve nil)))
       (.postMessage (.-port2 ch) nil)))))

(defn- wait-until
  "Resolves once (done?) is true, checking after microtasks and then on each
  task (React flushes passive effect cleanups on a scheduler task)."
  [done?]
  (-> (js/Promise.resolve nil)
      (.then (fn []
               (if (done?)
                 nil
                 (letfn [(step [n]
                           (cond
                             (done?) nil
                             (zero? n) (throw (js/Error. "Reactions not disposed after unmount"))
                             :else (.then (macrotask) #(step (dec n)))))]
                   (step 1000)))))))

(defn- cursors-disposed? []
  ;; Cursor reactions are cached on the ratom until disposed
  (empty? (.-reagReactionCache ^js data)))

(defn table-once
  "Mount is synchronous (flushSync). Unmount is timed until Reagent has
  disposed the reactions: it does that in a microtask after
  componentWillUnmount (class) or in the effect cleanup (fn components)."
  [container compiler rows cols]
  (let [root (rdomc/create-root container)
        t0 (now)
        _ (react-dom/flushSync #(rdomc/render root [table rows cols] compiler))
        t1 (now)]
    (rdomc/unmount root)
    (.then (wait-until cursors-disposed?)
           (fn [] {:mount (- t1 t0) :unmount (- (now) t1)}))))

(defn table-update-once
  "Resolves to {:update ms}: the time for `toggles` changes of the selected
  cell, each rendered synchronously. Every cell re-renders and derefs its
  cursor, a reaction that didn't change."
  [container compiler rows cols toggles]
  (let [root (rdomc/create-root container)
        _ (reset! selected nil)
        _ (react-dom/flushSync #(rdomc/render root [table rows cols] compiler))
        t0 (now)]
    (dotimes [i toggles]
      (reset! selected [i i])
      (r/flush))
    (let [t (- (now) t0)]
      (rdomc/unmount root)
      (.then (wait-until cursors-disposed?)
             (fn [] {:update t})))))

;;; Reactions only

(defn reactions-once [n k]
  (let [atoms (vec (repeatedly 100 #(r/atom 0)))
        t0 (now)
        rs (into-array
            (for [i (range n)]
              (let [deps (mapv #(atoms (mod (+ i (* % 37)) 100)) (range k))
                    rx (ratom/make-reaction
                        (fn [] (reduce (fn [acc a] (+ acc @a)) 0 deps))
                        :auto-run true)]
                (ratom/run rx)
                rx)))
        t1 (now)]
    (dotimes [i (alength rs)]
      (r/dispose! (aget rs i)))
    (js/Promise.resolve {:mount (- t1 t0) :unmount (- (now) t1)})))

;;; Reactions with changing dependencies

(defn reactions-update-once
  "Resolves to {:update ms}: the time for `toggles` changes of the switch.
  `changing` is the number of the k derefed atoms that depend on the switch,
  or :reorder to deref the same k atoms in reverse order on odd switch
  values (the derefs differ, the set of atoms doesn't)."
  [n k changing toggles]
  (let [pool-size 1000
        atoms (into-array (repeatedly pool-size #(r/atom 0)))
        switch (r/atom 0)
        rs (into-array
            (for [i (range n)]
              (let [rx (ratom/make-reaction
                        (fn []
                          (let [sw @switch]
                            (loop [j 0 acc 0]
                              (if (== j k)
                                acc
                                (let [idx (mod (if (= :reorder changing)
                                                 (+ (* i k) (if (odd? sw) (- k 1 j) j))
                                                 (+ (* i k) j
                                                    (if (< j (- k changing)) 0 (* sw 500))))
                                               pool-size)]
                                  (recur (inc j) (+ acc @(aget atoms idx))))))))
                        :auto-run true)]
                (ratom/run rx)
                rx)))
        t0 (now)]
    (dotimes [_ toggles]
      (swap! switch inc))
    (let [t (- (now) t0)]
      (dotimes [i (alength rs)]
        (r/dispose! (aget rs i)))
      (js/Promise.resolve {:update t}))))

;;; Reactions derefing clean reactions

(defn reactions-mid-once
  "Resolves to {:update ms}: the time for `toggles` changes of the switch.
  Each of the n auto-run reactions derefs the switch and k reactions of its
  own (each derefing one atom) that don't change, so every toggle reruns the
  n reactions and each derefs k clean reactions after a ratom change."
  [n k toggles]
  (let [pool-size 1000
        atoms (into-array (repeatedly pool-size #(r/atom 0)))
        switch (r/atom 0)
        rs (into-array
            (for [i (range n)]
              (let [mids (into-array
                          (for [j (range k)]
                            (let [a (aget atoms (mod (+ (* i k) j) pool-size))]
                              (ratom/make-reaction #(inc @a)))))
                    rx (ratom/make-reaction
                        (fn []
                          (loop [j 0 acc @switch]
                            (if (== j k)
                              acc
                              (recur (inc j) (+ acc @(aget mids j))))))
                        :auto-run true)]
                (ratom/run rx)
                rx)))
        t0 (now)]
    (dotimes [_ toggles]
      (swap! switch inc))
    (let [t (- (now) t0)]
      (dotimes [i (alength rs)]
        (r/dispose! (aget rs i)))
      (js/Promise.resolve {:update t}))))

;;; Glitch reruns (#568)

(defn glitch-diamond-once
  "Resolves to {:update ms}: the time for `toggles` changes of x. Each of
  the n rows has a reaction z that derefs x and, once x is positive, a
  chain x -> a -> b of its own, and z does `work` iterations of busywork.
  z's watch on x is added before a's, so a change of x reaches z first:
  without the #568 fix z runs twice per change, once with a stale b."
  [n work toggles]
  (let [x (r/atom 0)
        rs (into-array
            (for [_ (range n)]
              (let [a (ratom/make-reaction #(+ @x 10))
                    b (ratom/make-reaction #(- @a 10))
                    z (ratom/make-reaction
                       (fn []
                         (let [xv @x]
                           (if (pos? xv)
                             (loop [i 0 acc @b]
                               (if (== i work)
                                 acc
                                 (recur (inc i) (+ acc (bit-and i xv)))))
                             xv))))
                    obs (ratom/make-reaction #(deref z) :auto-run true)]
                (ratom/run obs)
                obs)))]
    ;; z starts to deref b only now, after its watch on x
    (swap! x inc)
    (ratom/flush!)
    (let [t0 (now)]
      (dotimes [_ toggles]
        (swap! x inc)
        (ratom/flush!))
      (let [t (- (now) t0)]
        (dotimes [i (alength rs)]
          (r/dispose! (aget rs i)))
        (js/Promise.resolve {:update t})))))

;;; swap! alone

(defn swap-once
  "Resolves to {:update ms}: the time for n swap!s of a ratom with `watches`
  no-op watches."
  [n watches]
  (let [a (r/atom 0)]
    (dotimes [i watches]
      (add-watch a i (fn [_ _ _ _])))
    (let [t0 (now)]
      (dotimes [_ n]
        (swap! a inc))
      (js/Promise.resolve {:update (- (now) t0)}))))
