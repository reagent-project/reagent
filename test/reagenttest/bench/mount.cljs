(ns reagenttest.bench.mount
  "Mount/unmount scenarios for the benchmark page (reagenttest.bench.page).

  - table-*: a table of rows x cols cell components. Each row derefs a
    cursor, each cell derefs a shared ratom and a cursor, so every component
    render and every cursor creates a Reaction (watching nil on first run).
  - reactions: React-free. Creates n reactions that each deref k ratoms,
    runs them, then disposes them. Isolates Reaction dependency tracking.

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
