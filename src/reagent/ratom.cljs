(ns reagent.ratom
  (:refer-clojure :exclude [atom])
  (:require-macros [reagent.ratom])
  (:require [reagent.impl.util :as util]
            [reagent.debug :refer-macros [warn dev?]]
            [reagent.impl.batching :as batch]
            [goog.object :as obj]))

(declare flush!)

(declare ^:dynamic *ratom-context*)
(defonce ^boolean debug false)
(defonce ^:private generation 0)
;; Incremented when a reaction starts running and when a ratom or reaction
;; changes. A change older than a reaction's current or last run was already
;; seen by that run, see Reaction _handle-change. RAtom and Reaction must set
;; changedAt wherever they notify watches, or a stale changedAt would hide the
;; change from watchers that ran after it: with changed! for a change from
;; outside the reaction graph (reset!, -notify-watches), with tick! when a
;; reaction's run changes its value.
(defonce ^:private clock 0)

(defn- tick! [] (set! clock (inc clock)))
;; The clock value of the latest change from outside the reaction graph. A
;; reaction that ran or was checked after it is up to date, see Reaction
;; _refresh.
(defonce ^:private last-change 0)

(defn- changed! [] (set! last-change (tick!)))
;; Number of notify-changed! and flush! calls in progress. While none is and
;; the queue is empty, a change has reached every reaction it makes dirty, so
;; a clean reaction is up to date and needn't check, see Reaction _refresh.
(defonce ^:private propagating 0)
;; Number of reaction runs in progress (deref-capture). While a reaction
;; runs, a run! notified by a reaction it derefs is deferred, see Reaction
;; _handle-change.
(defonce ^:private runs-in-progress 0)
;; When a run! (auto-run true) that a change makes stale runs:
;; - No reaction is running (e.g. reset! or swap! from an event handler, or
;;   from a run! body: notify-changed! sets runs-in-progress to 0 while it
;;   notifies): synchronously, inside the notification, before swap!
;;   returns.
;; - A reaction is running (it derefed a reaction whose run notified the
;;   run!, during a flush!, a notification or a render): deferred to
;;   pending-runs, so it never sees a reaction in the middle of its run.
;;   run-deferred! runs them when the outermost run, notify-changed! or
;;   flush! ends, whichever is last. A deref in between runs it early.
;;   One that throws doesn't stop the others; the first error is thrown
;;   after them, from swap!, flush! or the outermost run.
;; - If an exception skipped all of those, the flush batch/schedule asked
;;   for when the first one was deferred runs them. A flush! that ends with
;;   deferred runs left asks for another.
;; A run! that throws while running synchronously throws out of the
;; notification, and the atom's later watches aren't notified of that
;; change. That is a known gap, the same as before these rules, left as is
;; to keep error handling off the path of every swap! (#736). The next
;; change reaches them.

(defonce ^:private -running (clojure.core/atom 0))

(defn ^boolean reactive? []
  (some? *ratom-context*))

;;; Utilities

(defn running []
  (+ @-running))

(defn- ^number arr-len [x]
  (if (nil? x) 0 (alength x)))

(defn- ^boolean arr-eq [x y]
  (let [len (arr-len x)]
    (and (== len (arr-len y))
         (loop [i 0]
           (or (== i len)
               (if (identical? (aget x i) (aget y i))
                 (recur (inc i))
                 false))))))

(defn- in-context
  "When f is executed, if (f) derefs any ratoms, they are then added to 'obj.captured'(*ratom-context*).

  See function notify-deref-watcher! to know how *ratom-context* is updated"
  [obj f]
  (binding [*ratom-context* obj]
    (f)))

(declare watch-derefs-of-failed-run)

(defn- deref-capture
  "Returns `(f)`, run with r as *ratom-context*.  Calls `_update-watching` on r with any
  `deref`ed atoms captured while f runs, if any differ from the
  `watching` field of r.  Clears the `dirty?` flag on r.

  Inside '_update-watching' along with adding the ratoms in 'r.watching' of reaction,
  the reaction is also added to the list of watches on each ratoms f derefs."
  [f ^clj r]
  (set! (.-captured r) nil)
  (set! (.-runAt r) (tick!))
  (when (dev?)
    (set! (.-ratomGeneration r) (set! generation (inc generation))))
  ;; Like in-context, with running? (see Reaction _handle-change) set in the
  ;; same try, which is cheaper than nesting a try in binding.
  (let [was-running (.-running? r)
        outer *ratom-context*
        res (try
              (set! (.-running? r) true)
              (set! *ratom-context* r)
              (set! runs-in-progress (inc runs-in-progress))
              (f)
              (catch :default e
                (watch-derefs-of-failed-run r)
                (throw e))
              (finally
                (set! runs-in-progress (dec runs-in-progress))
                (set! *ratom-context* outer)
                (set! (.-running? r) was-running)))
        c (.-captured r)]
    (set! (.-dirty? r) false)
    ;; Optimize common case where derefs occur in same order
    (when-not (arr-eq c (.-watching r))
      (._update-watching r c))
    ;; Succeeded: see watch-derefs-of-failed-run.
    (when (some? (.-okWatching r))
      (set! (.-okWatching r) nil))
    res))

(defn- notify-deref-watcher!
  "Add `derefed` to the `captured` field of `*ratom-context*`.

  See also `in-context`"
  [derefed]
  (when-some [^clj r *ratom-context*]
    (let [c (.-captured r)]
      (if (nil? c)
        (set! (.-captured r) (array derefed))
        (.push c derefed)))))

(defn- check-watches [old new]
  (when debug
    (swap! -running + (- (count new) (count old))))
  new)

(defn- add-w [^clj this key f]
  (let [w (.-watches this)]
    (set! (.-watches this) (check-watches w (assoc w key f)))
    (set! (.-watchesArr this) nil)))

(defn- remove-w [^clj this key]
  (let [w (.-watches this)]
    (set! (.-watches this) (check-watches w (dissoc w key)))
    (set! (.-watchesArr this) nil)))

;; RAtom and Reaction set changedAt (changed! or tick!) before calling this,
;; see clock.
;; It isn't set here because RCursor and Wrapper also notify through this, and
;; reactions never watch them (their -deref doesn't register them with
;; notify-deref-watcher!; a cursor's inner Reaction is registered instead), so
;; nothing reads changedAt on them.
(defn- notify-w
  ([this old new] (notify-w this old new nil))
  ([^clj this old new skip]
   (let [w (.-watchesArr this)
         a (if (nil? w)
             ;; Copy watches to array for speed
             (->> (.-watches this)
                  (reduce-kv #(doto %1 (.push %2) (.push %3)) #js[])
                  (set! (.-watchesArr this)))
             w)
         len (alength a)]
     (loop [i 0]
       (when (< i len)
         (let [k (aget a i)]
           (when-not (identical? k skip)
             ((aget a (inc i)) k this old new)))
         (recur (+ 2 i)))))))

;; Auto-run reactions notified while another reaction was running, run once
;; none runs and the change has propagated, see Reaction _handle-change.
(defonce ^:private pending-runs nil)
(declare run-pending!)

(defn- run-deferred!
  "Runs the pending auto-run reactions, unless a reaction is running or a
  change is propagating: they run when that ends (the outermost run, the
  outermost notify-changed! or flush!). Counted in propagating meanwhile,
  so a run! notified by one of them is deferred to this same loop and the
  ones that end don't start another. Throws the first error once all ran."
  []
  (when (and (zero? runs-in-progress) (zero? propagating))
    (set! propagating 1)
    (let [e (try (run-pending!)
                 (finally (set! propagating 0)))]
      (when (some? e)
        (throw e)))))

;; notify-w for a change from outside the reaction graph (the caller stamps it
;; with changed!), counted in propagating while the watches run. Runs the
;; pending auto-run reactions after the outermost one. A change made inside a
;; reaction's run (e.g. swap! in a run! body) notifies like one made outside
;; of any: runs-in-progress is 0 meanwhile, so its run!s run synchronously.
;; Those deferred meanwhile run when the outer run ends, as they would have.
(defn- notify-changed! [this old new]
  (let [rip runs-in-progress]
    (set! runs-in-progress 0)
    (set! propagating (inc propagating))
    (try
      (notify-w this old new)
      (finally
        (set! propagating (dec propagating))
        (set! runs-in-progress rip)))
    (when (some? pending-runs)
      (run-deferred!))))

(defn- pr-atom [a writer opts s v]
  (-write writer (str "#object[reagent.ratom." s " "))
  #_{:clj-kondo/ignore [:private-call]}
  (pr-writer (binding [*ratom-context* nil] v) writer opts)
  (-write writer "]"))

;;; Queueing

(defonce ^:private rea-queue nil)

(defn- rea-enqueue [r]
  (when (nil? rea-queue)
    (set! rea-queue #js [])
    (batch/schedule))
  (.push rea-queue r))

;;; Atom

(defprotocol IReactiveAtom)

(deftype RAtom [^:mutable state meta validator ^:mutable watches
                ^:mutable changedAt]
  IAtom
  IReactiveAtom

  IEquiv
  (-equiv [o other] (identical? o other))

  IDeref
  (-deref [this]
    (notify-deref-watcher! this)
    state)

  IReset
  (-reset! [a new-value]
    (when-not (nil? validator)
      (assert (validator new-value) "Validator rejected reference state"))
    (let [old-value state]
      (set! state new-value)
      (when-not (nil? watches)
        (set! changedAt (changed!))
        (notify-changed! a old-value new-value))
      new-value))

  ISwap
  (-swap! [a f]          (-reset! a (f state)))
  (-swap! [a f x]        (-reset! a (f state x)))
  (-swap! [a f x y]      (-reset! a (f state x y)))
  (-swap! [a f x y more] (-reset! a (apply f state x y more)))

  IWithMeta
  (-with-meta [_ new-meta] (RAtom. state new-meta validator watches changedAt))

  IMeta
  (-meta [_] meta)

  IPrintWithWriter
  (-pr-writer [a w opts] (pr-atom a w opts "RAtom" {:val (-deref a)}))

  IWatchable
  (-notify-watches [this old new]
    (set! changedAt (changed!))
    (notify-changed! this old new))
  (-add-watch [this key f]        (add-w this key f))
  (-remove-watch [this key]       (remove-w this key))

  IHash
  (-hash [this] (goog/getUid this)))

(defn atom
  "Like clojure.core/atom, except that it keeps track of derefs."
  ([x] (->RAtom x nil nil nil 0))
  ([x & {:keys [meta validator]}] (->RAtom x meta validator nil 0)))

;;; track

(declare make-reaction)

(defn- cached-reaction [f ^clj o k ^clj obj destroy]
  (let [m (.-reagReactionCache o)
        m (if (nil? m) {} m)
        r (m k nil)]
    (cond
      (some? r) (-deref r)
      (nil? *ratom-context*) (f)
      :else (let [^Reaction r (make-reaction f)
                  _ (set! (.-on-dispose r)
                          (fn [x]
                            ;; Removes the cache entry only if it's still this
                            ;; reaction. A disposed reaction that someone still
                            ;; holds can be derefed again and disposed again
                            ;; later; by then it's no longer in the cache,
                            ;; which may hold a newer reaction for k.
                            (when (identical? r (get (.-reagReactionCache o) k))
                              (when debug (swap! -running dec))
                              (as-> (.-reagReactionCache o) _
                                (dissoc _ k)
                                (set! (.-reagReactionCache o) _))
                              (when (and (some? obj)
                                         (identical? r (.-reaction obj)))
                                (set! (.-reaction obj) nil)))
                            ;; x is the value of this run, e.g. with-let
                            ;; values whose finally hasn't run yet.
                            (when (some? destroy)
                              (destroy x))))
                  v (-deref r)]
              (set! (.-reagReactionCache o) (assoc m k r))
              (when debug (swap! -running inc))
              (when (some? obj)
                (set! (.-reaction obj) r))
              v))))

(deftype Track [f args ^:mutable reaction]
  IReactiveAtom

  IDeref
  (-deref [this]
    (if-some [r reaction]
      (-deref r)
      (cached-reaction #(apply f args) f args this nil)))

  IEquiv
  (-equiv [_ ^clj other]
    (and (instance? Track other)
         (= f (.-f other))
         (= args (.-args other))))

  IHash
  (-hash [_] (hash [f args]))

  IPrintWithWriter
  (-pr-writer [a w opts] (pr-atom a w opts "Track" {:val (-deref a)
                                                    :f f})))

(defn make-track [f args]
  (Track. f args nil))

(defn make-track! [f args]
  (let [t (make-track f args)
        r (make-reaction #(-deref t)
                         :auto-run true)]
    @r
    r))

(defn track [f & args]
  {:pre [(ifn? f)]}
  (make-track f args))

(defn track! [f & args]
  {:pre [(ifn? f)]}
  (make-track! f args))

;;; cursor

(deftype RCursor [ratom path ^:mutable reaction
                  ^:mutable state ^:mutable watches meta]
  IAtom
  IReactiveAtom

  IEquiv
  (-equiv [_ ^clj other]
    (and (instance? RCursor other)
         (= path (.-path other))
         (= ratom (.-ratom other))))

  Object
  (_peek [this]
    (binding [*ratom-context* nil]
      (-deref this)))

  (_set-state [this oldstate newstate]
    (when-not (identical? oldstate newstate)
      (set! state newstate)
      (when (some? watches)
        (notify-w this oldstate newstate))))

  IDeref
  (-deref [this]
    (let [oldstate state
          newstate (if-some [r reaction]
                     (-deref r)
                     (let [f (if (satisfies? IDeref ratom)
                               #(get-in @ratom path)
                               #(ratom path))]
                       (cached-reaction f ratom path this nil)))]
      (._set-state this oldstate newstate)
      newstate))

  IReset
  (-reset! [this new-value]
    (let [oldstate state]
      (._set-state this oldstate new-value)
      (if (satisfies? IDeref ratom)
        (if (= path [])
          (reset! ratom new-value)
          (swap! ratom assoc-in path new-value))
        (ratom path new-value))
      new-value))

  ISwap
  (-swap! [a f]          (-reset! a (f (._peek a))))
  (-swap! [a f x]        (-reset! a (f (._peek a) x)))
  (-swap! [a f x y]      (-reset! a (f (._peek a) x y)))
  (-swap! [a f x y more] (-reset! a (apply f (._peek a) x y more)))

  IWithMeta
  (-with-meta [_ new-meta] (RCursor. ratom path reaction
                                     state watches new-meta))

  IMeta
  (-meta [_] meta)

  IPrintWithWriter
  (-pr-writer [a w opts] (pr-atom a w opts "RCursor" {:val (-deref a)
                                                      :path path}))
  IWatchable
  (-notify-watches [this old new] (notify-w this old new))
  (-add-watch [this key f]        (add-w this key f))
  (-remove-watch [this key]       (remove-w this key))

  IHash
  (-hash [_] (hash [ratom path])))

(defn cursor
  [^clj src path]
  (assert (or (satisfies? IReactiveAtom src)
              (and (ifn? src)
                   (not (vector? src))))
          (str "src must be a reactive atom or a function, not "
               (pr-str src)
               " while attempting to get path: "
               (pr-str path)))
  (->RCursor src path nil nil nil nil))

;;; with-let support

(defn with-let-destroy [^Reaction v]
  (when-some [f (.-destroy v)]
    (f)))

(defn with-let-values [key]
  (if-some [c *ratom-context*]
    (cached-reaction (fn [] #js []) c key nil with-let-destroy)
    #js []))

;;;; reaction

(defprotocol IDisposable
  (dispose! [this])
  (add-on-dispose! [this f]))

(defprotocol IRunnable
  (run [this]))

;; When a reaction's derefed atoms change, the old and new arrays are diffed
;; with indexOf while (* old-count new-count) is at most this, and with JS
;; Sets above it. In Chrome and Firefox indexOf is still faster at 256 deps
;; (the bench page's diff group, test/reagenttest/bench/diff.cljs, puts the
;; break-even in Chrome between 256 and 512), so 256x256 stays below it.
(def ^:private ^:const linear-diff-max 65536)

(defn- handle-reaction-change [^clj this sender old new]
  (._handle-change this sender old new))

;; Fields of a Reaction javascript object
;; - auto_run
;; - captured
;; - changedAt
;; - caught
;; - f
;; - ratomGeneration
;; - okWatching
;; - refreshing?
;; - runAt
;; - running?
;; - state
;; - watches
;; - watching
(deftype Reaction [f ^:mutable state ^:mutable ^boolean dirty? ^boolean nocache?
                   ^:mutable watching ^:mutable watches ^:mutable auto-run
                   ^:mutable caught ^:mutable runAt ^:mutable changedAt
                   ^:mutable ^boolean running? ^:mutable okWatching
                   ^:mutable ^boolean refreshing?]
  IAtom
  IReactiveAtom

  IWatchable
  (-notify-watches [this old new]
    (set! changedAt (changed!))
    (notify-changed! this old new))
  (-add-watch [this key f]        (add-w this key f))
  (-remove-watch [this key]
    (let [was-empty (empty? watches)]
      (remove-w this key)
      (when (and (not was-empty)
                 (empty? watches)
                 (nil? auto-run))
        (dispose! this))))

  IReset
  (-reset! [a newval]
    (assert (fn? (.-on-set a)) "Reaction is read only; on-set is not allowed")
    (let [oldval state]
      (set! state newval)
      (.on-set a oldval newval)
      (set! changedAt (changed!))
      (notify-changed! a oldval newval)
      newval))

  ISwap
  (-swap! [a f]          (-reset! a (f (._peek-at a))))
  (-swap! [a f x]        (-reset! a (f (._peek-at a) x)))
  (-swap! [a f x y]      (-reset! a (f (._peek-at a) x y)))
  (-swap! [a f x y more] (-reset! a (apply f (._peek-at a) x y more)))

  Object
  (_peek-at [this]
    (binding [*ratom-context* nil]
      (-deref this)))

  (_handle-change [this sender oldval newval]
    (when-not (or (identical? oldval newval)
                  dirty?
                  ;; This reaction started its current or last run after
                  ;; the change, so it saw newval. changedAt is undefined
                  ;; for senders that don't set it, which never compares <.
                  (< (.-changedAt ^clj sender) runAt)
                  ;; This reaction is running and hasn't derefed sender in
                  ;; this run yet, so it gets newval when it does, e.g. when
                  ;; _refresh of a reaction it derefs ran sender. Running
                  ;; it again now would nest the run inside itself.
                  (and running?
                       (or (nil? (.-captured this))
                           (== -1 (.indexOf (.-captured this) sender)))))
      (if (nil? auto-run)
        (do
          (set! dirty? true)
          (rea-enqueue this))
        (if (true? auto-run)
          (if (and (pos? runs-in-progress)
                   (not running?))
            ;; Another reaction is running (e.g. it derefed sender, which
            ;; ran and notified this), so a reaction this one derefs may be
            ;; mid-run and hold its old value. Runs once no reaction runs
            ;; and the change has propagated instead, see run-deferred!.
            ;; dirty? makes a deref in between run it.
            (do (set! dirty? true)
                (if (nil? pending-runs)
                  (do (set! pending-runs #js [this])
                      ;; Runs them if an exception skips the usual places.
                      (batch/schedule))
                  (.push pending-runs this)))
            (._run this false))
          (auto-run this)))))

  (_update-watching [this derefed]
    (if (nil? watching)
      (do (set! watching derefed)
          (dotimes [i (alength derefed)]
            (-add-watch (aget derefed i) this handle-reaction-change)))
      ;; Diff the old and new derefed atoms. Watches are added before old
      ;; ones are removed, so a shared upstream reaction isn't disposed in
      ;; between. An atom derefed several times may get -add-watch or
      ;; -remove-watch more than once, which is harmless: watches are a map
      ;; keyed by this reaction.
      (let [old-arr watching
            new-arr (if (nil? derefed) (array) derefed)
            n-old (alength old-arr)
            n-new (alength new-arr)]
        (set! watching derefed)
        (if (<= (* n-old n-new) linear-diff-max)
          ;; Usually only a few atoms: linear search beats building Sets.
          (do (dotimes [i n-new]
                (let [w (aget new-arr i)]
                  (when (== -1 (.indexOf old-arr w))
                    (-add-watch w this handle-reaction-change))))
              (dotimes [i n-old]
                (let [w (aget old-arr i)]
                  (when (== -1 (.indexOf new-arr w))
                    (-remove-watch w this)))))
          ;; Linear search would be O(n*m); Sets keep it linear.
          (let [new (js/Set. new-arr)
                old (js/Set. old-arr)]
            (dotimes [i n-new]
              (let [w (aget new-arr i)]
                (when-not (.has old w)
                  (-add-watch w this handle-reaction-change))))
            (dotimes [i n-old]
              (let [w (aget old-arr i)]
                (when-not (.has new w)
                  (-remove-watch w this)))))))))

  ;; A clean reaction can still be stale when a ratom changed after its last
  ;; run: the ratom may not have notified it yet (an auto-run reaction it
  ;; notified earlier is running), or a reaction it derefs is dirty but
  ;; hasn't run, so this one hasn't been notified (#568). Brings the
  ;; dependencies up to date, in deref order, which marks this dirty if any
  ;; of them changed. Otherwise moves runAt forward, so this is checked at
  ;; most once per change. Only while a change is still propagating: after
  ;; it, every reaction that it made stale is dirty.
  (_refresh [this]
    (when (and (not dirty?)
               (< runAt last-change)
               (or (pos? propagating) (some? rea-queue)))
      (when-some [w watching]
        (let [n (alength w)]
          (set! refreshing? true)
          (try
            (loop [i 0]
              (when (< i n)
                (let [^clj s (aget w i)]
                  ;; A running dependency counts as current: it gives its
                  ;; cached value, as before. Running it here would nest
                  ;; its run in itself, e.g. when it derefs this reaction,
                  ;; which its last run derefed (a cycle), and loop
                  ;; forever. So does one that is being refreshed: two
                  ;; clean reactions that watch each other would refresh
                  ;; each other forever.
                  (when (and (instance? Reaction s)
                             (not (.-running? s))
                             (not (.-refreshing? s)))
                    (._refresh s)
                    (._queued-run s))
                  (cond
                    dirty? nil
                    (< runAt (.-changedAt s)) (set! dirty? true)
                    :else (recur (inc i))))))
            (finally
              (set! refreshing? false)))))
      (when-not dirty?
        (set! runAt (tick!)))))

  ;; Runs a dirty reaction from the queue, or from _refresh of a reaction
  ;; that derefs it. Like -deref, an auto-run reaction's error is thrown
  ;; instead of kept as caught: it isn't rethrown from later derefs, and
  ;; it stays dirty, so a deferred run runs it again.
  (_queued-run [this]
    (when (and dirty? (some? watching))
      (._run this (nil? auto-run))))

  (_try-capture [this f]
    (try
      (set! caught nil)
      (deref-capture f this)
      (catch :default e
        (set! state e)
        (set! caught e)
        (set! dirty? false)
        ;; The new state, so watchers are notified even when the old state
        ;; was false.
        e)))

  (_run [this check]
    (._run-skip this check nil))

  ;; Like _run, but doesn't notify the watch keyed by skip (see -deref).
  (_run-skip [this check skip]
    (let [oldstate state
          res (if check
                (._try-capture this f)
                (deref-capture f this))]
      (when-not nocache?
        (set! state res)
        ;; Use = to determine equality from reactions, since
        ;; they are likely to produce new data structures.
        (when-not (or (nil? watches)
                      (= oldstate res))
          (set! changedAt (tick!))
          (notify-w this oldstate res skip)))
      (when (some? pending-runs)
        (run-deferred!))
      res))

  (_set-opts [this {:keys [auto-run on-set on-dispose no-cache]}]
    (when (some? auto-run)
      (set! (.-auto-run this) auto-run))
    (when (some? on-set)
      (set! (.-on-set this) on-set))
    (when (some? on-dispose)
      (set! (.-on-dispose this) on-dispose))
    (when (some? no-cache)
      (set! (.-nocache? this) no-cache)))

  IRunnable
  (run [this]
    (flush!)
    (._run this false))

  IDeref
  (-deref [this]
    (let [non-reactive (nil? *ratom-context*)]
      (if (and non-reactive (nil? auto-run))
        (do
          (flush!)
          ;; E.g. a plain watch fn derefing this while a change propagates
          ;; (#568). Runs it like the queue does, if that made it dirty.
          (._refresh this)
          (._queued-run this)
          (when-some [e caught]
            (throw e))
          (when dirty?
            (let [oldstate state]
              (set! state (f))
              (when-not (or (nil? watches) (= oldstate state))
                (set! changedAt (tick!))
                (notify-w this oldstate state)))))
        (let [ctx *ratom-context*]
          (when non-reactive
            (flush!))
          ;; Before _refresh and the run, which may throw: the derefer may
          ;; catch the error and must re-run when this reaction recovers.
          (notify-deref-watcher! this)
          ;; Before checking caught: the error may be stale too. Also
          ;; outside of a reaction, e.g. a plain watch fn derefing a track!
          ;; while a change propagates (#568).
          (._refresh this)
          (let [;; The reaction derefing this one gets the new value from
                ;; this deref, so it needn't be notified of the change,
                ;; unless it already derefed this one earlier in the same
                ;; run: then this isn't first in captured only as its last
                ;; item, which notify-deref-watcher! just added.
                skip (when (and dirty?
                                (some? ctx)
                                (let [c (.-captured ^clj ctx)]
                                  (== (.indexOf c this) (dec (alength c)))))
                       ctx)]
            (when dirty?
              ;; A plain reaction runs with _try-capture, so an error is
              ;; kept like in flush! and it doesn't run again for the same
              ;; change. An auto-run reaction's error is thrown, like from
              ;; its other runs, and it runs again on the next deref.
              (._run-skip this (nil? auto-run) skip))
            (when-some [e caught]
              (throw e))))))
    state)

  IDisposable
  (dispose! [this]
    (let [s state
          wg watching]
      (set! watching nil)
      (set! state nil)
      (set! auto-run nil)
      (set! dirty? true)
      ;; Like a new reaction: a later deref runs f again instead of
      ;; rethrowing an error caught before dispose.
      (set! caught nil)
      (set! okWatching nil)
      (when (some? wg)
        (dotimes [i (alength wg)]
          (-remove-watch (aget wg i) this)))
      (when (some? (.-on-dispose this))
        (.on-dispose this s))
      (when-some [a (.-on-dispose-arr this)]
        (dotimes [i (alength a)]
          ((aget a i) this)))))

  (add-on-dispose! [this f]
    ;; f is called with the reaction as argument when it is no longer active
    (if-some [a (.-on-dispose-arr this)]
      (.push a f)
      (set! (.-on-dispose-arr this) (array f))))

  IEquiv
  (-equiv [o other] (identical? o other))

  IPrintWithWriter
  (-pr-writer [a w opts] (pr-atom a w opts "Reaction" {:val (-deref a)}))

  IHash
  (-hash [this] (goog/getUid this)))

(defn- requeue-rest!
  "Puts the reactions in q from index i on back in front of the queue. They
  are still dirty, so they would ignore later changes if dropped."
  [^js q i]
  (let [left (.slice q i)]
    (if (nil? rea-queue)
      (do (set! rea-queue left)
          (batch/schedule))
      (set! rea-queue (.concat left rea-queue)))))

(defn- dispose-unwatched!
  "Disposes the plain reactions in c that nothing watches, e.g. those a
  run!'s first run derefed before it threw: nothing else would dispose
  them, and they would keep watching their atoms. With failed-only, only
  those that threw themselves."
  [c ^boolean failed-only]
  (dotimes [i (alength c)]
    (let [^clj x (aget c i)]
      (when (and (instance? Reaction x)
                 (nil? (.-auto-run x))
                 (some? (.-watching x))
                 (empty? (.-watches x))
                 (or (not failed-only)
                     (some? (.-caught x))))
        (dispose! x)))))

(defn- watch-derefs-of-failed-run
  "Makes r also watch what its run derefed before it threw, so it re-runs and
  recovers when that changes: what its last successful run derefed, which
  the run may not have reached, so that isn't disposed while r fails, and
  what the failed run derefed. Not what earlier failed runs derefed, so
  the watches don't grow while r keeps failing. Only for a reaction that
  something holds: a plain reaction is held by its derefer, which watches
  it despite the error, and a run! by whoever disposes it. For a new run!
  (e.g. its first run threw) or run-in-reaction's reaction (a component's
  first render, no f yet), which watch nothing, disposes what the run
  derefed instead, if nothing else watches it. A render disposes only the
  reactions that threw themselves: a component that suspends (Suspense)
  also throws from its render, and React renders it again later, when
  e.g. a track that made the Promise must still be the same."
  [^Reaction r]
  (let [c (.-captured r)
        w (.-watching r)]
    (if (and (some? (.-f r))
             (or (some? w) (nil? (.-auto-run r))))
      (let [base (if-some [ok (.-okWatching r)]
                   ok
                   (let [ok (if (nil? w) (array) w)]
                     (set! (.-okWatching r) ok)
                     ok))
            new (if (nil? c)
                  base
                  (let [u (aclone base)]
                    (dotimes [i (alength c)]
                      (let [x (aget c i)]
                        (when (== -1 (.indexOf u x))
                          (.push u x))))
                    u))]
        (when-not (or (arr-eq new w)
                      (and (nil? w) (zero? (alength new))))
          (._update-watching r new)))
      (when (some? c)
        (dispose-unwatched! c (not (true? (.-auto-run r))))))))

(defn- run-pending!
  "Runs the auto-run reactions _handle-change deferred, unless something
  ran them in between. One that throws doesn't stop the others: returns the
  first error, for the caller to throw once it's done."
  []
  (loop [err nil]
    (let [p pending-runs]
      (if (nil? p)
        err
        (do (set! pending-runs nil)
            (recur
             (let [n (alength p)]
               (loop [i 0
                      err err]
                 (if (< i n)
                   (let [^Reaction r (aget p i)]
                     (recur
                      (inc i)
                      (if (and (.-dirty? r) (some? (.-watching r)))
                        (try
                          (._run r false)
                          err
                          (catch :default e
                            ;; Clean, so the next change runs it again.
                            (set! (.-dirty? r) false)
                            (if (nil? err) e err)))
                        err)))
                   err)))))))))

(defn flush! []
  (when-not (and (nil? rea-queue) (nil? pending-runs))
    (set! propagating (inc propagating))
    (let [err (try
                (loop [err nil]
                  (let [q rea-queue]
                    (when-not (nil? q)
                      (set! rea-queue nil)
                      (dotimes [i (alength q)]
                        (let [^Reaction r (aget q i)]
                          (try
                            (._queued-run r)
                            (catch :default e
                              ;; A run! watching r threw. The rest run in
                              ;; the next flush.
                              (requeue-rest! q (inc i))
                              (throw e)))))))
                  ;; Not inside a reaction's run (e.g. a non-reactive deref
                  ;; in it), which the deferred runs wait for.
                  (let [err (if (zero? runs-in-progress)
                              (let [e (run-pending!)]
                                (if (nil? err) e err))
                              err)]
                    (if (nil? rea-queue)
                      err
                      (recur err))))
                (finally
                  (set! propagating (dec propagating))
                  ;; Deferred runs are left when an exception ended this
                  ;; flush before them (or a reaction is running, and they
                  ;; run after it). This may have been the frame scheduled
                  ;; for them, so ask for another.
                  (when (some? pending-runs)
                    (batch/schedule))))]
      (when (some? err)
        (throw err)))))

(set! batch/ratom-flush flush!)

(defn make-reaction
  "Creates a Reaction from a function.

  - :auto-run - starts running the reaction immediately, and runs again when
  atoms deferenced in the function change.
  - :on-set - runs when reaction value is updated, before notifying watchers.
  - :on-dispose - runs when the reaction is disposed, with its last value.
  A reaction that is used again after dispose and then disposed again runs
  it again, so it should work when called more than once."
  [f & {:keys [auto-run on-set on-dispose]}]
  (let [reaction (->Reaction f nil true false nil nil nil nil 0 0 false nil false)]
    (._set-opts reaction {:auto-run auto-run
                          :on-set on-set
                          :on-dispose on-dispose})
    reaction))

(def ^:private temp-reaction (make-reaction nil))

(defn run-in-reaction
  "Evaluates `f` and returns the result.  If `f` calls `deref` on any ratoms,
   creates a new Reaction that watches those atoms and calls `run` whenever
   any of those watched ratoms change.  Also, the new reaction is added to
   list of 'watches' of each of the ratoms. The `run` parameter is a function
   that should expect one argument.  It is passed `obj` when run.  The `opts`
   are any options accepted by a Reaction and will be set on the newly created
   Reaction. Sets the newly created Reaction to the `key` on `obj`."
  [f obj key run opts]
  (let [r temp-reaction
        res (deref-capture f r)]
    (when-not (nil? (.-watching r))
      (set! temp-reaction (make-reaction nil))
      (._set-opts r opts)
      (set! (.-f r) f)
      (set! (.-auto-run r) #(run obj))
      (obj/set obj key r))
    (when (some? pending-runs)
      (run-deferred!))
    res))

(defn check-derefs [f]
  (let [ctx (js-obj)
        res (in-context ctx f)]
    [res (some? (.-captured ctx))]))

;;; wrap

(deftype Wrapper [^:mutable state callback ^:mutable ^boolean changed
                  ^:mutable watches]

  IAtom

  IDeref
  (-deref [this]
    (when (dev?)
      (when (and changed (some? *ratom-context*))
        (warn "derefing stale wrap: "
              (pr-str this))))
    state)

  IReset
  (-reset! [this newval]
    (let [oldval state]
      (set! changed true)
      (set! state newval)
      (when (some? watches)
        (notify-w this oldval newval))
      (callback newval)
      newval))

  ISwap
  (-swap! [a f]          (-reset! a (f state)))
  (-swap! [a f x]        (-reset! a (f state x)))
  (-swap! [a f x y]      (-reset! a (f state x y)))
  (-swap! [a f x y more] (-reset! a (apply f state x y more)))

  IEquiv
  (-equiv [this ^clj other]
    (and (instance? Wrapper other)
         ;; If either of the wrappers have changed, equality
         ;; cannot be relied on.
         (not changed)
         (not (.-changed other))
         (= state (.-state other))
         (= callback (.-callback other))))

  IWatchable
  (-notify-watches [this old new] (notify-w this old new))
  (-add-watch [this key f]        (add-w this key f))
  (-remove-watch [this key]       (remove-w this key))

  IPrintWithWriter
  (-pr-writer [a w opts] (pr-atom a w opts "Wrapper" {:val (-deref a)})))

(defn make-wrapper [value callback-fn args]
  (->Wrapper value
             (util/make-partial-fn callback-fn args)
             false nil))

#_(do
    (defn ratom-perf []
      (set! debug false)
      (dotimes [_ 10]
        (let [nite 100000
              a (atom 0)
              f (fn []
                  (quot @a 10))
              mid (make-reaction f)
              res (track! (fn []
                            ;; (with-let [x 1])
                            ;; @(track f)
                            (inc @mid)))]
          @res
          (time (dotimes [x nite]
                  (swap! a inc)
                  (flush!)))
          (dispose! res))))
    (ratom-perf))
