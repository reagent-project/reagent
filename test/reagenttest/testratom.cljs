(ns reagenttest.testratom
  (:require [clojure.test :as t :refer-macros [is deftest testing]]
            [reagent.ratom :as rv :refer-macros [run! reaction]]
            [reagent.debug :as debug :refer-macros [dbg dev?]]
            [reagent.core :as r]
            [reagent.impl.batching :as batch]
            [goog.object :as gobj]))

(defn fixture [f]
  (r/flush)
  (set! rv/debug true)
  (f)
  (set! rv/debug false))

(t/use-fixtures :once fixture)

(defn running []
  (rv/running))

(def testite 10)

(defn dispose [v]
  (rv/dispose! v))

(def perf-check 0)
(defn ratom-perf []
  (dbg "ratom-perf")
  (set! rv/debug false)
  (dotimes [_ 10]
    (let [nite 100000
          a (rv/atom 0)
          mid (reaction (quot @a 10))
          res (run!
               (inc @mid))]
      (time (dotimes [x nite]
              (swap! a inc)
              (rv/flush!)))
      (dispose res))))

(enable-console-print!)
;; (ratom-perf)

(deftest basic-ratom
  (let [runs (running)
        start (rv/atom 0)
        sv (reaction @start)
        comp (reaction @sv (+ 2 @sv))
        c2 (reaction (inc @comp))
        count (rv/atom 0)
        out (rv/atom 0)
        res (reaction
             (swap! count inc)
             @sv @c2 @comp)
        const (run!
               (reset! out @res))]
    (is (= @count 1) "constrain ran")
    (is (= @out 2))
    (reset! start 1)
    (r/flush)
    (is (= @out 3))
    (is (<= 2 @count 3))
    (dispose const)
    (is (= (running) runs))))

(deftest double-dependency
  (let [runs (running)
        start (rv/atom 0)
        c3-count (rv/atom 0)
        c1 (reaction @start 1)
        c2 (reaction @start)
        c3 (rv/make-reaction
            (fn []
              (swap! c3-count inc)
              (+ @c1 @c2))
            :auto-run true)]
    (r/flush)
    (is (= @c3-count 0))
    (is (= @c3 1))
    (is (= @c3-count 1) "t1")
    (swap! start inc)
    (r/flush)
    (is (= @c3-count 2) "t2")
    (is (= @c3 2))
    (is (= @c3-count 2) "t3")
    (dispose c3)
    (is (= (running) runs))))

(deftest repeated-deref
  ;; The same atom/reaction derefed several times is captured several times
  (let [runs (running)
        a (rv/atom 1)
        b (rv/atom 10)
        mid (reaction (* 2 @a))
        res (rv/make-reaction
             #(+ @a @mid @a @mid (if (odd? @a) @b 0))
             :auto-run true)]
    (is (= 16 @res))
    (is (= 2 (count (.-watches a))) "one watch each from mid and res")
    (is (= 1 (count (.-watches mid))))
    (is (= 1 (count (.-watches b))))
    (testing "dependencies change"
      (swap! a inc)
      (r/flush)
      (is (= 12 @res))
      (is (empty? (.-watches b)) "b no longer derefed")
      (is (= 2 (count (.-watches a))))
      (swap! a inc)
      (r/flush)
      (is (= 28 @res))
      (is (= 1 (count (.-watches b))) "b derefed again"))
    (dispose res)
    (is (empty? (.-watches a)))
    (is (empty? (.-watches b)))
    (is (nil? (.-watching mid)) "mid disposed")
    (is (= runs (running)))))

(deftest many-derefs-change
  ;; Enough derefs (600 per run, 300 atoms and @shift each time) that the old
  ;; and new atoms are diffed with Sets, not indexOf
  (let [runs (running)
        atoms (vec (for [i (range 301)] (rv/atom i)))
        shift (rv/atom 0)
        res (rv/make-reaction
             #(reduce + (for [i (range 300)] @(atoms (+ i @shift))))
             :auto-run true)
        watched (fn [] (keep-indexed (fn [i ^clj a] (when (seq (.-watches a)) i)) atoms))]
    (is (= (reduce + (range 300)) @res))
    (is (= (range 300) (watched)))
    (swap! shift inc)
    (r/flush)
    (is (= (reduce + (range 1 301)) @res))
    (is (= (range 1 301) (watched)) "atom 0 unwatched, atom 300 watched")
    (is (every? (fn [^clj a] (= 1 (count (.-watches a)))) (subvec atoms 1)))
    (dispose res)
    (is (empty? (watched)))
    (is (empty? (.-watches shift)))
    (is (= runs (running)))))

(deftest auto-run-derefs-atom-and-its-reaction
  ;; https://github.com/reagent-project/reagent/issues/696
  (let [runs (running)
        a (rv/atom 1)
        b (reaction (* 2 @a))
        log (atom [])
        r1 (run! (swap! log conj [@a @b]))]
    (is (= [[1 2]] @log))
    (swap! a inc)
    (is (= [[1 2] [2 4]] @log) "runs once, synchronously")
    (r/flush)
    (is (= [[1 2] [2 4]] @log))
    (testing "dependency derefed first"
      (let [log2 (atom [])
            r2 (run! (swap! log2 conj [@b @a]))]
        (swap! a inc)
        (r/flush)
        (is (= [[4 2] [6 3]] @log2))
        (dispose r2)))
    (dispose r1)
    (is (= runs (running)))))

(deftest auto-run-rerun-when-derefed-reaction-changes-during-run
  ;; A reaction derefed twice in one run that changes in between still
  ;; triggers another run, so a run sees the changed value.
  (let [runs (running)
        a (rv/atom 1)
        trigger (rv/atom 0)
        b (reaction (* 2 @a))
        log (atom [])
        r1 (run!
            (let [t @trigger
                  x @b]
              (when (and (= t 1) (= x 2))
                (swap! a inc))
              (swap! log conj [x @b])))]
    (is (= [[2 2]] @log))
    (swap! trigger inc)
    (r/flush)
    (is (= 4 @b))
    ;; The rerun is nested inside the run that changed b, so it's logged
    ;; before that run's own entry.
    (is (= [[2 2] [4 4] [2 4]] @log) "a run sees b after the change")
    (dispose r1)
    (is (= runs (running)))))

(deftest notify-paths-reach-watchers-that-ran-after-earlier-changes
  ;; Every path that notifies watches has to stamp the change for the
  ;; already-seen check in _handle-change; a stale stamp would hide the
  ;; change from watchers that ran after the previous one.
  (let [runs (running)]
    (testing "reset! and swap! on a writable reaction"
      (let [a (rv/atom 0)
            b (rv/make-reaction #(deref a) :on-set (fn [_ _]))
            log (atom [])
            r (run! (swap! log conj @b))]
        (reset! b 10)
        (r/flush)
        (is (= [0 10] @log))
        (swap! b inc)
        (r/flush)
        (is (= [0 10 11] @log))
        (dispose r)))
    (testing "reset! on a writable reaction whose on-set resets its source"
      ;; on-set resets a, which marks b dirty; b's rerun in the flush gives
      ;; its current value and doesn't notify, so r only sees the change
      ;; through -reset!'s notify.
      (let [a (rv/atom 0)
            b (rv/make-reaction #(+ 5 @a)
                                :on-set (fn [_ newv] (reset! a (- newv 5))))
            seen (atom [])
            r (run! (swap! seen conj @b))]
        (is (= [5] @seen))
        (reset! b 20)
        (r/flush)
        (is (= 20 @b))
        (is (= 20 (last @seen)) "r sees b's new value")
        (dispose r)))
    (testing "-notify-watches on a ratom"
      (let [a (rv/atom 0)
            n (atom 0)
            r (run! @a (swap! n inc))]
        (-notify-watches a 0 1)
        (is (= 2 @n))
        (dispose r)))
    (testing "-notify-watches on a reaction"
      (let [a (rv/atom 0)
            b (reaction @a)
            n (atom 0)
            r (run! @b (swap! n inc))]
        (-notify-watches b 0 1)
        (is (= 2 @n))
        (dispose r)))
    (testing "non-reactive deref of a dirty reaction with watches"
      ;; A disposed reaction keeps its watches, and a non-reactive deref
      ;; recomputes it outside a run and notifies them.
      (let [a (rv/atom 0)
            b (reaction @a)
            log (atom [])
            r (run! (swap! log conj @b))]
        (dispose b)
        (reset! a 5)
        (is (= 5 @b))
        (r/flush)
        (is (= [0 5] @log))
        (dispose r)))
    (is (= runs (running)))))

;; https://github.com/reagent-project/reagent/issues/568
;; z derefs b only when x > 0. When it starts to, the watch of a (b's
;; dependency) on x is added after z's, so a change to x marks z dirty first.
(deftest reaction-derefs-clean-reaction-with-dirty-dependency
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (+ @x 10))
        b (reaction (- @a 10))
        seen (atom [])
        z (reaction (let [xv @x]
                      (if (pos? xv)
                        (let [bv @b]
                          (swap! seen conj [xv bv])
                          (+ xv bv))
                        xv)))
        r (run! @z)]
    (swap! x inc)
    (r/flush)
    (is (= 2 @z))
    (swap! x inc)
    (r/flush)
    (is (= 4 @z))
    (is (= [[1 1] [2 2]] @seen) "z never sees a stale b")
    (dispose r)
    (is (= runs (running)))))

(deftest auto-run-derefs-clean-reaction-with-dirty-dependency
  ;; Same as above, but the auto-run reaction runs synchronously when x
  ;; changes, before x has notified a.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (+ @x 10))
        b (reaction (- @a 10))
        seen (atom [])
        r (run! (let [xv @x]
                  (when (pos? xv)
                    (swap! seen conj [xv @b]))))]
    (swap! x inc)
    (is (= [[1 1]] @seen))
    (swap! x inc)
    (is (= [[1 1] [2 2]] @seen) "runs once, synchronously, with b up to date")
    (r/flush)
    (is (= [[1 1] [2 2]] @seen))
    (dispose r)
    (is (= runs (running)))))

(deftest deref-before-flush-sees-queued-change
  ;; Between a change and the flush, a reaction whose dependency is queued
  ;; is clean but stale; a reactive deref (that doesn't flush first, unlike
  ;; run!) brings it up to date.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (+ @x 10))
        b (reaction (- @a 10))
        r1 (run! @b)]
    (swap! x inc)
    (is (= [1 true] (rv/check-derefs #(deref b))))
    (r/flush)
    (is (= 1 @b))
    (dispose r1)
    (is (= runs (running)))))

(deftest throwing-auto-run-during-notification
  ;; An exception from a run! running inside an atom's notification is
  ;; thrown out of swap!. Later changes reach the atom's watches again.
  ;; The atom's later watches aren't notified of the change that threw:
  ;; a known gap, the same on master, left as is in
  ;; https://github.com/reagent-project/reagent/pull/736
  (let [runs (running)
        x (rv/atom 0)
        t (run! (when (= 1 @x) (throw (js/Error. "boom"))))
        seen (atom [])
        r (run! (swap! seen conj @x))]
    (is (thrown-with-msg? js/Error #"boom" (swap! x inc)))
    (r/flush)
    (is (= [0] @seen) "r isn't notified of the change that threw (#736)")
    (swap! x inc)
    (r/flush)
    (is (= [0 2] @seen))
    (dispose t)
    (dispose r)
    (is (= runs (running)))))

(deftest refreshed-auto-run-dependency-doesnt-rerun-derefer-inside-its-run
  ;; o derefs ar, a run! of a. Bringing ar up to date runs a, which runs ar
  ;; (auto-run), which notifies o while o is still running. o hasn't derefed
  ;; ar yet in this run, so it gets the new value from the deref and mustn't
  ;; run again nested inside itself.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction @x)
        ar (run! (inc @a))
        seen (atom [])
        depth (atom 0)
        max-depth (atom 0)
        o (run! (swap! depth inc)
                (swap! max-depth max @depth)
                (let [xv @x]
                  (when (pos? xv)
                    (swap! seen conj [xv @ar])))
                (swap! depth dec))]
    (swap! x inc)
    (swap! x inc)
    (r/flush)
    (is (= [[1 2] [2 3]] @seen) "one run per change, with ar up to date")
    (is (= 1 @max-depth) "o never runs inside its own run")
    (dispose o)
    (dispose ar)
    (is (= runs (running)))))

(deftest reaction-with-caught-error-refreshes-before-rethrowing
  ;; e threw for the previous value of m. When x changes, o runs before m
  ;; does: e is clean and holds the old error, but m (and so e) has
  ;; recovered, so o must get the new value, not the old error.
  (let [runs (running)
        x (rv/atom 0)
        m (reaction (inc @x))
        e (reaction (let [v @m]
                      (if (= v 2) (throw (js/Error. "two")) v)))
        seen (atom [])
        o (run! (let [xv @x]
                  (swap! seen conj [xv (try @e (catch :default _ :err))])))]
    (is (= [[0 1]] @seen))
    (swap! x inc)
    (r/flush)
    (is (= [[0 1] [1 :err]] @seen))
    (swap! x inc)
    (r/flush)
    (is (= [[0 1] [1 :err] [2 3]] @seen) "no run sees the stale error")
    (dispose o)
    (is (= runs (running)))))

(deftest reaction-that-throws-notifies-watchers
  ;; The state of a reaction that throws is the error, so its watchers are
  ;; notified even when its previous value was false.
  (let [runs (running)
        x (rv/atom false)
        e (reaction (if @x (throw (js/Error. "boom")) false))
        seen (atom [])
        o (run! (swap! seen conj (try @e (catch :default _ :err))))]
    (is (= [false] @seen))
    (reset! x true)
    (r/flush)
    (is (= [false :err] @seen))
    (dispose o)
    (is (= runs (running)))))

(deftest reaction-whose-first-run-threw-recovers
  ;; b's first run throws, so it has no successful run to take its
  ;; dependencies from. It still watches a and recovers when a changes.
  (let [runs (running)
        a (rv/atom 0)
        b (reaction (if (zero? @a) (throw (js/Error. "zero")) @a))
        log (atom [])
        c (run! (swap! log conj (try @b (catch :default _ :err))))]
    (is (= [:err] @log))
    (reset! a 2)
    (r/flush)
    (is (= [:err 2] @log))
    (dispose c)
    (is (= runs (running)))))

(deftest reaction-that-threw-watches-what-it-derefed-before-throwing
  ;; b starts to deref y only when sw is true, and then throws. It watches
  ;; y from that run, not only sw from its last successful run, so it
  ;; recovers when y changes.
  (let [runs (running)
        sw (rv/atom false)
        y (rv/atom 0)
        b (reaction (if @sw
                      (if (zero? @y) (throw (js/Error. "zero")) @y)
                      :off))
        log (atom [])
        c (run! (swap! log conj (try @b (catch :default _ :err))))]
    (is (= [:off] @log))
    (reset! sw true)
    (r/flush)
    (is (= [:off :err] @log))
    (reset! y 3)
    (r/flush)
    (is (= [:off :err 3] @log))
    (dispose c)
    (is (= runs (running)))))

(deftest deferred-run-that-throws-recovers-and-others-still-run
  ;; q runs in the flush and derefs a, which runs and notifies t1 and t2
  ;; while q is running, so they're deferred. t1 throws: the error comes out
  ;; of the flush, t2 still runs, and t1 runs again on the next change.
  (let [runs (running)
        x (rv/atom 0)
        z (rv/atom 0)
        a (reaction (* 10 @x))
        runs1 (atom [])
        seen (atom [])
        t1 (run! (let [v @a]
                   (swap! runs1 conj v)
                   (when (= 10 v) (throw (js/Error. "boom")))))
        t2 (run! (swap! seen conj @a))
        q (reaction (when (pos? @z) @a))
        qr (run! @q)]
    (swap! z inc)
    (swap! x inc)
    (is (thrown-with-msg? js/Error #"boom" (r/flush)))
    (is (= [0 10] @runs1))
    (is (= [0 10] @seen) "t2 runs although t1 threw before it")
    (swap! x inc)
    (r/flush)
    (is (= [0 10 20] @runs1) "t1 runs again on the next change")
    (is (= [0 10 20] @seen))
    (dispose t1)
    (dispose t2)
    (dispose qr)
    (is (= runs (running)))))

(deftest deferred-runs-wait-for-the-running-reaction
  ;; y derefs rb, which runs and notifies d while y runs, so d is deferred.
  ;; A flush! inside y doesn't run d in the middle of y.
  (let [runs (running)
        x (rv/atom 0)
        rb (reaction (inc @x))
        log (atom [])
        d (run! (swap! log conj [:d @rb]))
        y (run! (let [v @x]
                  (when (pos? v)
                    (swap! log conj [:y-start v])
                    @rb
                    (rv/flush!)
                    (swap! log conj [:y-end v]))))]
    (reset! log [])
    (swap! x inc)
    (is (= [[:y-start 1] [:y-end 1] [:d 2]] @log))
    (dispose y)
    (dispose d)
    (is (= runs (running)))))

(deftest swap-inside-run-runs-dependent-run-synchronously
  ;; A swap! in a run! body notifies the run!s watching that atom before it
  ;; returns, as before: it's a change from outside the reaction graph.
  (let [runs (running)
        a (rv/atom 0)
        b (rv/atom 0)
        c (atom nil)
        obs (atom [])
        r2 (run! (reset! c @b))
        r1 (run! (when (pos? @a)
                   (swap! b inc)
                   (swap! obs conj @c)))]
    (swap! a inc)
    (is (= [1] @obs) "r2 ran inside r1's swap!")
    (dispose r1)
    (dispose r2)
    (is (= runs (running)))))

(deftest run-that-threw-on-deref-runs-again-on-next-deref
  ;; A run! derefed while dirty throws: the next deref runs it again
  ;; instead of rethrowing the old error.
  (let [x (rv/atom 0)
        r (rv/make-reaction #(if (zero? @x) (throw (js/Error. "zero")) @x)
                            :auto-run true)]
    (is (thrown-with-msg? js/Error #"zero" @r))
    (reset! x 1)
    (is (= 1 @r))
    (dispose r)))

(deftest failed-first-render-doesnt-watch
  ;; run-in-reaction (the first render of a component) that throws leaves
  ;; no watches behind on its shared reaction.
  (let [runs (running)
        a (rv/atom 0)
        obj #js {}]
    (is (thrown-with-msg? js/Error #"render"
                          (rv/run-in-reaction (fn [] @a (throw (js/Error. "render")))
                                              obj "rat" (fn [_]) {})))
    (is (= runs (running)))
    (is (= 2 (rv/run-in-reaction (fn [] (inc (swap! a inc))) obj "rat2" (fn [_]) {})))
    (is (nil? (gobj/get obj "rat2")) "no derefs, so no reaction")
    (is (= runs (running)))))

(deftest reaction-that-throws-keeps-dependencies-it-didnt-reach
  ;; r throws before it derefs late. It still watches late, so late isn't
  ;; disposed while r keeps failing.
  (let [runs (running)
        x (rv/atom 0)
        disposed (atom 0)
        late (rv/make-reaction (fn [] @x) :on-dispose #(swap! disposed inc))
        boom (rv/atom false)
        r (reaction (when @boom (throw (js/Error. "boom"))) @late)
        o (run! (try @r (catch :default _ :err)))]
    (reset! boom true)
    (r/flush)
    (is (= 0 @disposed))
    (reset! boom false)
    (r/flush)
    (is (= 0 @r))
    (dispose o)
    (is (= 1 @disposed))
    (is (= runs (running)))))

(deftest refreshed-deferred-run-throws-its-error
  ;; q runs in the flush and derefs a, which notifies t while q runs, so t
  ;; is deferred. q's change runs qr, which derefs w: bringing w up to date
  ;; runs t. t's error is thrown like from its other runs, not kept as a
  ;; caught error that later derefs of t would rethrow.
  (let [runs (running)
        x (rv/atom 0)
        z (rv/atom 0)
        a (reaction (* 10 @x))
        t (run! (let [v @a]
                  (when (= 10 v) (throw (js/Error. "boom")))
                  v))
        w (reaction @t)
        q (reaction (when (pos? @z) @a))
        seen (atom [])
        qr (run! (swap! seen conj [@q (try @w (catch :default _ :err))]))]
    (swap! z inc)
    (swap! x inc)
    (is (thrown-with-msg? js/Error #"boom" (r/flush)))
    (is (= :err (second (peek @seen))))
    (swap! x inc)
    (r/flush)
    (is (= 20 @t) "no stale error after t recovered")
    (is (= [20 20] (peek @seen)))
    (dispose qr)
    (dispose t)
    (is (= runs (running)))))

(deftest deref-before-flush-doesnt-nest-runs
  ;; A render derefs o while x's change is still queued. Bringing ar up to
  ;; date runs a, which notifies ar and, through it, r. They run after the
  ;; render, not inside it: r would deref o in the middle of o's run and
  ;; run it again nested inside itself.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction @x)
        ar (run! (inc @a))
        log (atom [])
        o (reaction (swap! log conj [:o-start @x])
                    (let [v @ar]
                      (swap! log conj :o-end)
                      v))
        r (run! (swap! log conj [:r @o @ar]))
        obj #js {}]
    (reset! log [])
    (swap! x inc)
    (is (= 2 (rv/run-in-reaction (fn [] @o) obj "rat" (fn [_]) {})))
    (is (= [[:o-start 1] :o-end [:r 2 2]] @log))
    (r/flush)
    (is (= [[:o-start 1] :o-end [:r 2 2]] @log) "nothing runs again")
    (dispose (gobj/get obj "rat"))
    (dispose r)
    (dispose ar)
    (is (= runs (running)))))

(deftest deferred-runs-dont-nest-in-each-other
  ;; x's change runs qr, which derefs a, which notifies d while qr runs, so
  ;; d is deferred until the swap!'s notification is done. Then d derefs m,
  ;; whose dependency b is still queued: running b notifies e, which must
  ;; wait until d is done instead of running inside it.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (* 10 @x))
        b (reaction (inc @x))
        m (reaction @b)
        log (atom [])
        d (run! (when (pos? @a)
                  (swap! log conj :d-start)
                  @m
                  (swap! log conj :d-end)))
        e (run! (let [v @b]
                  (when (> v 1)
                    (swap! log conj [:e v]))))
        qr (run! @x @a)]
    (swap! x inc)
    (is (= [:d-start :d-end [:e 2]] @log))
    (r/flush)
    (is (= [:d-start :d-end [:e 2]] @log) "nothing runs again")
    (dispose d)
    (dispose e)
    (dispose qr)
    (is (= runs (running)))))

(deftest flush-renders-and-runs-after-render-even-if-ratom-flush-throws
  ;; A run! that throws in the flush doesn't skip the frame's renders and
  ;; after-render fns.
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (* 10 @x))
        t (run! (when (= 10 @a) (throw (js/Error. "boom"))))
        ran (atom false)]
    (swap! x inc)
    (r/after-render #(reset! ran true))
    (is (thrown-with-msg? js/Error #"boom" (r/flush)))
    (is (true? @ran))
    (dispose t)
    (is (= runs (running)))))

(deftest flush-requeues-rest-when-run-throws
  ;; https://github.com/reagent-project/reagent/issues/731
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (* 10 @x))
        b (reaction (inc @x))
        t (run! (when (= 10 @a) (throw (js/Error. "boom"))))
        seen (atom [])
        o (run! (swap! seen conj @b))]
    (swap! x inc)
    (is (thrown-with-msg? js/Error #"boom" (r/flush)))
    (r/flush)
    (is (= [1 2] @seen) "b runs in the next flush")
    (swap! x inc)
    (r/flush)
    (is (= [1 2 3] @seen) "b runs on the next change")
    (dispose t)
    (dispose o)
    (is (= runs (running)))))

(deftest flush-throws-each-error-in-turn
  (let [runs (running)
        x (rv/atom 0)
        a (reaction (* 10 @x))
        b (reaction (inc @x))
        c (reaction (- @x))
        t1 (run! (when (= 10 @a) (throw (js/Error. "first"))))
        t2 (run! (when (= 2 @b) (throw (js/Error. "second"))))
        seen (atom [])
        o (run! (swap! seen conj @c))]
    (swap! x inc)
    (is (thrown-with-msg? js/Error #"first" (r/flush)))
    (is (thrown-with-msg? js/Error #"second" (r/flush)))
    (r/flush)
    (is (= [0 -1] @seen))
    (dispose t1)
    (dispose t2)
    (dispose o)
    (is (= runs (running)))))

;; A reaction's last run derefed c, which now derefs it: a cycle that
;; settles, since the reaction is running and gives its cached value.
(deftest latent-cycle-settles
  (let [runs (running)
        x (rv/atom false)
        bh (atom nil)
        c (reaction (if @x (do @@bh 1) 0))
        b (reaction (do @c 5))
        _ (reset! bh b)
        seen (atom [])
        o (run! (swap! seen conj @b))]
    (swap! x not)
    (r/flush)
    (is (= [5] @seen))
    (dispose o)
    ;; b and c watch each other, so disposing o leaves them, as before.
    (dispose c)
    (is (= runs (running)))))

(deftest latent-cycle-through-run-settles
  (let [runs (running)
        x (rv/atom false)
        bh (atom nil)
        seen (atom [])
        c (run! (swap! seen conj (if @x (+ 10 @@bh) 0)))
        b (reaction (inc (count @seen)))
        _ (reset! bh b)
        o (run! @b)]
    (swap! x not)
    (r/flush)
    (is (= 0 (first @seen)))
    (is (< (count @seen) 5) "doesn't loop")
    (dispose o)
    (dispose c)
    (is (= runs (running)))))

(deftest non-reactive-deref-during-notification-is-up-to-date
  ;; The watch on x runs before x notifies a, so b hasn't been notified
  ;; yet. Derefing b still gives the value for the new x.
  (let [runs (running)
        x (rv/atom 0)
        seen (atom [])
        bh (atom nil)
        _ (add-watch x :w (fn [_ _ _ n] (swap! seen conj [n @@bh])))
        a (reaction (inc @x))
        b (reaction (* 10 @a))
        _ (reset! bh b)
        o (run! @b)]
    (swap! x inc)
    (is (= [[1 20]] @seen))
    (r/flush)
    (is (= 20 @b))
    (remove-watch x :w)
    (dispose o)
    (is (= runs (running)))))

(deftest non-reactive-deref-of-track-and-run-during-notification-is-up-to-date
  ;; Like the above, with auto-run reactions.
  (let [runs (running)
        x (rv/atom 0)
        seen (atom [])
        h (atom nil)
        _ (add-watch x :w (fn [_ _ _ n]
                            (let [[t o] @h]
                              (swap! seen conj [n @t @o]))))
        a (reaction (inc @x))
        t (r/track! (fn [] (* 10 @a)))
        o (run! (* 100 @a))]
    (reset! h [t o])
    (swap! x inc)
    (is (= [[1 20 200]] @seen))
    (remove-watch x :w)
    (r/dispose! t)
    (dispose o)
    (is (= runs (running)))))

(deftest deferred-run-skipped-by-a-throw-runs-in-the-next-flush
  ;; z runs synchronously in x's notification, derefs b, whose run defers
  ;; o, and then throws: the deferred run is skipped, and the flush that
  ;; deferring it scheduled runs it.
  (let [runs (running)
        x (rv/atom 0)
        seen (atom [])
        bh (atom nil)
        z (run! (let [v @x]
                  (when (pos? v) @@bh)
                  (when (= v 1) (throw (js/Error. "z")))))
        b (reaction (inc @x))
        _ (reset! bh b)
        o (run! (swap! seen conj @b))]
    (is (thrown-with-msg? js/Error #"z" (swap! x inc)))
    (is (= [1] @seen))
    (r/flush)
    (is (= [1 2] @seen))
    (dispose z)
    (dispose o)
    (is (= runs (running)))))

;; Like the above, but the frame scheduled for the deferred run fails too,
;; before it gets to the deferred runs: a's change runs t, which throws out
;; of the flush. Another frame is scheduled, so o doesn't wait for some
;; unrelated change.
(deftest deferred-run-skipped-by-a-failing-flush-is-scheduled-again
  (let [runs (running)
        ^clj queue batch/render-queue
        x (rv/atom 0)
        seen (atom [])
        bh (atom nil)
        a (reaction (* 10 @x))
        t (run! (when (= 10 @a) (throw (js/Error. "t"))))
        z (run! (let [v @x]
                  (when (pos? v) @@bh)
                  (when (= v 1) (throw (js/Error. "z")))))
        b (reaction (inc @x))
        _ (reset! bh b)
        o (run! (swap! seen conj @b))]
    (is (thrown-with-msg? js/Error #"z" (swap! x inc)))
    (is (= [1] @seen) "o is deferred")
    ;; The frame
    (is (thrown-with-msg? js/Error #"t" (.run-queues queue)))
    (is (= [1] @seen) "the flush threw before the deferred runs")
    (is (true? (.-scheduled? queue)) "another frame is scheduled")
    (r/flush)
    (is (= [1 2] @seen))
    (dispose t)
    (dispose z)
    (dispose o)
    (is (= runs (running)))))

(deftest cursor-and-track-see-consistent-values
  ;; #568 through a cursor and track!: o starts to deref cx and mid when
  ;; flag changes, in the same change as x.
  (let [runs (running)
        a (r/atom {:x 1 :flag false})
        cx (r/cursor a [:x])
        t (r/track! (fn [] (* 2 @cx)))
        mid (reaction (inc @t))
        seen (atom [])
        o (run! (swap! seen conj (if (:flag @a) [@cx @mid] :off)))]
    (swap! a assoc :x 5 :flag true)
    (r/flush)
    (is (= [:off [5 11]] @seen))
    (dispose o)
    (r/dispose! t)
    (is (= runs (running)))))

(deftest throwing-reaction-watches-shrink-after-success
  ;; A reaction that keeps throwing watches what its last successful run
  ;; derefed and what its latest run derefed, and only what its run derefs
  ;; after it succeeds.
  (let [runs (running)
        sel (rv/atom 0)
        ok (rv/atom true)
        atoms (vec (repeatedly 5 #(rv/atom 0)))
        r1 (reaction (let [i @sel]
                       @(atoms i)
                       (if @ok i (throw (js/Error. "x")))))
        o (run! (try @r1 (catch :default _ nil)))]
    (reset! ok false)
    (r/flush)
    (dotimes [_ 4] (swap! sel inc) (r/flush))
    (is (= 4 (alength (.-watching r1))) "sel, ok, atom 0 and atom 4")
    (reset! ok true)
    (r/flush)
    (is (= 4 @r1))
    (is (= 3 (alength (.-watching r1))) "sel, atom 4 and ok")
    (dispose o)
    (is (= runs (running)))))

(deftest failing-reaction-watches-dont-grow
  ;; A reaction that keeps failing watches what its last successful run
  ;; derefed and what its latest failed run derefed, not what each failed
  ;; run derefed: here a new track for each value of x.
  (let [runs (running)
        x (rv/atom 0)
        r1 (reaction (let [v @x]
                       @(r/track (fn [v] (inc v)) v)
                       (throw (js/Error. "x"))))
        o (run! (try @r1 (catch :default _ nil)))]
    (swap! x inc)
    (r/flush)
    (let [after-one (running)]
      (dotimes [_ 20]
        (swap! x inc)
        (r/flush))
      (is (= 2 (alength (.-watching r1))) "x and the latest track")
      (is (= after-one (running))))
    (dispose o)
    (is (= runs (running)))))

(deftest throwing-first-run-disposes-what-it-derefed
  ;; A component's first render or a run!'s first run that throws watches
  ;; nothing, so nothing would dispose the reactions it derefed: b, which
  ;; also threw and watches what it derefed, or for a run!, c, which
  ;; succeeded. A render keeps c: it may have suspended, see
  ;; first-render-that-suspends-keeps-derefed-track.
  (let [runs (running)
        a (rv/atom 0)
        b (reaction (when (zero? @a) (throw (js/Error. "b"))) @a)
        c (reaction (inc @a))
        obj #js {}]
    (is (thrown-with-msg? js/Error #"b"
                          (rv/run-in-reaction (fn [] @b) obj "rat" (fn [_]) {})))
    (is (= runs (running)) "first render, derefed reaction threw")
    (is (thrown-with-msg? js/Error #"b" (run! @b)))
    (is (= runs (running)) "first run of a run!, derefed reaction threw")
    (is (thrown-with-msg? js/Error #"render"
                          (rv/run-in-reaction (fn [] @c (throw (js/Error. "render")))
                                              obj "rat" (fn [_]) {})))
    (is (= (inc runs) (running)) "first render threw: c is kept")
    (dispose c)
    (is (thrown-with-msg? js/Error #"run"
                          (run! @c (throw (js/Error. "run")))))
    (is (= runs (running)) "first run of a run! threw, derefed reaction didn't")
    (is (nil? (gobj/get obj "rat")))))

(deftest latent-cycle-deref-during-unrelated-change
  ;; b and c watch each other after x changed (as in latent-cycle-settles).
  ;; A change of y then runs o, which derefs b while neither b nor c is
  ;; dirty or running: refreshing them mustn't recurse forever.
  (let [runs (running)
        x (rv/atom false)
        y (rv/atom 0)
        bh (atom nil)
        c (reaction (if @x (do @@bh 1) 0))
        b (reaction (do @c 5))
        _ (reset! bh b)
        seen (atom [])
        o (run! (swap! seen conj [@y @b]))]
    (swap! x not)
    (r/flush)
    (is (nil? (try (swap! y inc) nil (catch :default e e))))
    (is (nil? (try (r/flush) nil (catch :default e e))))
    (is (= [[0 5] [1 5]] @seen))
    (dispose o)
    (dispose c)
    (is (= runs (running)))))

(deftest derefer-catching-error-from-refresh-keeps-dependency
  ;; t is deferred while q runs. q's change runs qr, whose swap! of k runs d
  ;; in the middle of the change. d derefs w: bringing w up to date runs t,
  ;; which throws out of the deref, and d catches it. d still depends on w,
  ;; so it runs again when t recovers.
  (let [runs (running)
        x (rv/atom 0)
        z (rv/atom 0)
        k (rv/atom 0)
        a (reaction (* 10 @x))
        t (run! (let [v @a]
                  (when (= 10 v) (throw (js/Error. "boom")))
                  v))
        w (reaction @t)
        q (reaction (when (pos? @z) @a))
        seen (atom [])
        d (run! @k (swap! seen conj (try @w (catch :default _ :err))))
        qr (run! (when (= 10 @q) (swap! k inc)))]
    (is (= [0] @seen))
    (swap! z inc)
    (swap! x inc)
    (is (thrown-with-msg? js/Error #"boom" (r/flush)))
    (is (= [0 :err] @seen))
    (swap! x inc)
    (r/flush)
    (is (= 20 @t))
    (is (= [0 :err 20] @seen) "d runs again when t recovers")
    (dispose d)
    (dispose qr)
    (dispose t)
    (is (= runs (running)))))

(deftest first-render-that-suspends-keeps-derefed-track
  ;; A component that suspends throws from its first render, and React
  ;; renders it again when the Promise resolves. The Promise made by the
  ;; track must be the same one then, or the component suspends forever.
  ;; The track derefs a ratom: one that derefs nothing isn't disposed.
  (let [calls (atom 0)
        user-id (rv/atom 1)
        load (fn []
               (swap! calls inc)
               @user-id
               (js/Promise. (fn [_ _])))
        tr (r/track load)
        obj #js {}
        render (fn [] (throw @tr))
        suspend (fn []
                  (try (rv/run-in-reaction render obj "rat" (fn [_]) {})
                       nil
                       (catch :default p p)))
        p1 (suspend)
        p2 (suspend)]
    (is (instance? js/Promise p1))
    (is (identical? p1 p2) "the retry gets the same Promise")
    (is (= 1 @calls))
    (some-> (.-reaction ^clj tr) dispose)))

(defn- lcg
  "Deterministic random ints: ((lcg seed) n) is in [0, n)."
  [seed]
  (let [s (atom (inc seed))]
    (fn [n]
      (swap! s #(mod (+ (* % 1103515245) 12345) 2147483648))
      (mod (quot @s 65536) n))))

;; Mid-graph nodes: 0 reaction, 1 run! (auto-run), 2 reaction that throws
;; for some values. Errors are read as -1. Some observers throw too. A
;; run! that throws out of swap! or flush may have stopped the rest of the
;; notification (one that runs synchronously does, as it always has), and
;; nothing promises consistent values after that: a seed stops checking
;; values and run counts at the first error that comes out of a step, but
;; keeps running its steps.
(deftest random-graphs-see-consistent-values
  ;; Random graphs of reactions with conditional derefs, observed by run!
  ;; reactions, some of which deref a reaction only conditionally. Some
  ;; nodes are run! reactions themselves, some throw. Every run of every
  ;; reaction must see the values a from-scratch computation from the atoms
  ;; gives, no observer runs nested inside itself, and no observer or node
  ;; runs more than once per change (unless a node threw: a reaction that
  ;; throws again has a new error as its value, and it still watches what it
  ;; derefed before, so it may notify its watchers more than once). A node
  ;; that lost its last watcher is disposed, and a later deref in the same
  ;; change runs it again, like a new one: that run isn't counted. After
  ;; each step that didn't throw, nothing is propagating, running or
  ;; deferred.
  ;; After the steps, a seed where nothing threw must be at rest and
  ;; consistent: nothing queued, and every watched reaction and every
  ;; observer clean, with the value the atoms give. A seed where something
  ;; threw must get there once the atoms have changed again without an
  ;; error.
  (let [runs (running)]
    (dotimes [seed 60]
      (let [rnd (lcg seed)
            n-atoms 3
            n-rx 8
            specs (vec (for [i (range n-rx)]
                         (let [k (+ n-atoms i)]
                           [(rnd k) (rnd k) (rnd k) (rnd 3)])))
            atoms (vec (repeatedly n-atoms #(rv/atom 0)))
            nodes (atom atoms)
            bad (atom [])
            threw (atom false)
            stopped (atom false)
            throws? (fn [kind v] (and (== kind 2) (== 3 (mod v 7))))
            calc (fn [get-val [p q r kind]]
                   (let [v (get-val p)
                         v (if (even? v)
                             (+ v (get-val q) 1)
                             (* 2 (get-val r)))]
                     (if (throws? kind v)
                       (throw (js/Error. "throws"))
                       v)))
            pure (fn pure [i]
                   (if (< i n-atoms)
                     (.-state ^clj (atoms i))
                     (try (calc pure (specs (- i n-atoms)))
                          (catch :default _ -1))))
            check (fn [k v]
                    (when-not (or @stopped (= v (pure k)))
                      (swap! bad conj [seed k v (pure k)]))
                    v)
            get-val (fn [i]
                      (try @(@nodes i)
                           (catch :default e
                             ;; A deferred observer's error comes out of the
                             ;; outermost run, i.e. this deref, after it.
                             (if (= "observer" (.-message e))
                               (try @(@nodes i)
                                    (catch :default _ -1))
                               -1))))
            node-runs (atom {})
            _ (dotimes [i n-rx]
                (let [k (+ n-atoms i)
                      spec (specs i)
                      h (volatile! nil)
                      f #(do (when (some? (.-watching ^clj @h))
                               (swap! node-runs update k inc))
                             (try (check k (calc get-val spec))
                                  (catch :default e
                                    (reset! threw true)
                                    (throw e))))
                      node (if (== 1 (peek spec))
                             (rv/make-reaction f :auto-run true)
                             (reaction (f)))]
                  (vreset! h node)
                  (when (== 1 (peek spec))
                    (deref node))
                  (swap! nodes conj node)))
            active (atom #{})
            run-counts (atom {})
            observe (fn [i f]
                      (when (contains? @active i)
                        (swap! bad conj [seed :nested i]))
                      (swap! active conj i)
                      (swap! run-counts update i inc)
                      (try (f)
                           (finally (swap! active disj i))))
            ;; An observer that throws (for some values) is a leaf: a run!
            ;; that threw has no value of its own to check.
            observe-throwing (fn [i f]
                               (observe i #(let [v (f)]
                                             (when (== 5 (mod v 17))
                                               (reset! threw true)
                                               (throw (js/Error. "observer")))
                                             v)))
            ;; What each observer's latest run saw, and what it observes:
            ;; [node atom], atom is nil for one that always derefs node.
            last-seen (atom {})
            obs-info (atom [])
            observers (vec (for [i (range 4)]
                             (let [k (+ n-atoms (rnd n-rx))
                                   c (rnd n-atoms)
                                   ob (if (zero? (rnd 3)) observe-throwing observe)
                                   always (zero? (rnd 2))
                                   seen! (fn [v] (swap! last-seen assoc i v) v)
                                   f (if always
                                       #(ob i (fn [] (seen! (check k (get-val k)))))
                                       #(ob i (fn [] (seen! (if (odd? @(atoms c))
                                                              (check k (get-val k))
                                                              0)))))]
                               (swap! obs-info conj [k (when-not always c)])
                               ;; Its first run may throw.
                               (doto (rv/make-reaction f :auto-run true)
                                 (-> deref (try (catch :default _)))))))
            step (fn [f]
                   (reset! run-counts {})
                   (reset! node-runs {})
                   (reset! threw false)
                   ;; A throwing run! throws out of swap! or flush.
                   (try (f)
                        (catch :default e
                          (if @threw
                            (reset! stopped true)
                            (throw e))))
                   (when-not @threw
                     (when-not (and (zero? @#'rv/propagating)
                                    (zero? @#'rv/runs-in-progress)
                                    (nil? @#'rv/pending-runs))
                       (swap! bad conj [seed :counters])))
                   (when-not (or @threw @stopped)
                     (doseq [[i n] @run-counts
                             :when (> n 1)]
                       (swap! bad conj [seed :runs i n]))
                     (doseq [[k n] @node-runs
                             :when (> n 1)]
                       (swap! bad conj [seed :node-runs k n]))))
            quiet? (fn [f] (try (f) true (catch :default _ false)))
            ;; What is wrong while nothing is going on: something left
            ;; queued or counted, or a reaction that something watches (or
            ;; an observer) that is dirty or whose value isn't what the
            ;; atoms give.
            stale (fn []
                    (concat
                     (when-not (and (zero? @#'rv/propagating)
                                    (zero? @#'rv/runs-in-progress)
                                    (nil? @#'rv/pending-runs)
                                    (nil? @#'rv/rea-queue))
                       [[seed :settle-counters]])
                     (for [i (range n-rx)
                           :let [k (+ n-atoms i)
                                 ^clj node (@nodes k)]
                           :when (some? (.-watching node))
                           :let [v (if (some? (.-caught node)) -1 (.-state node))]
                           :when (or (.-dirty? node) (not= v (pure k)))]
                       [seed :settle-node k v (pure k)])
                     (for [i (range (count observers))
                           :let [^clj o (observers i)
                                 [k c] (@obs-info i)]
                           :when (some? (.-watching o))
                           :let [expected (if (or (nil? c)
                                                  (odd? (.-state ^clj (atoms c))))
                                            (pure k)
                                            0)]
                           :when (or (.-dirty? o) (not= expected (@last-seen i)))]
                       [seed :settle-observer i (@last-seen i) expected])))]
        (dotimes [_ 30]
          (step #(swap! (atoms (rnd n-atoms)) + 1 (rnd 3)))
          (when (zero? (rnd 2))
            (step r/flush)))
        (step r/flush)
        (if-not @stopped
          (swap! bad into (stale))
          ;; After an error nothing promises consistent values right away:
          ;; a run! that throws inside a notification skips the rest of
          ;; the watches for that change (#736). But nothing is broken for
          ;; good: once every atom has changed again and nothing threw,
          ;; everything is consistent. A round where something throws, or
          ;; where a reaction whose watches were skipped didn't change,
          ;; doesn't count, so this tries a few.
          (loop [n 1]
            (let [quiet (and (every? true? (mapv (fn [a]
                                                   (quiet? #(swap! a + 1 (rnd 3))))
                                                 atoms))
                             (quiet? r/flush))
                  s (when quiet (stale))]
              (cond
                (and quiet (empty? s)) nil
                (< n 20) (recur (inc n))
                quiet (swap! bad into s)
                :else (swap! bad conj [seed :never-quiet])))))
        (dotimes [i n-rx]
          (let [k (+ n-atoms i)]
            (check k (get-val k))))
        (is (empty? @bad)
            (str "seed " seed ": [seed node seen expected], [seed :nested observer], [seed :runs observer n], [seed :node-runs node n], [seed :counters], [seed :settle-counters], [seed :settle-node node value expected], [seed :settle-observer observer seen expected] or [seed :never-quiet]: " (pr-str @bad)))
        (doseq [o observers] (dispose o))
        (doseq [n (subvec @nodes n-atoms)
                :when (some? (.-auto-run ^clj n))]
          (dispose n))))
    (is (= runs (running)))))

(deftest test-from-reflex
  (let [runs (running)]
    (let [!counter (rv/atom 0)
          !signal (rv/atom "All I do is change")
          co (run!
              ;;when I change...
              @!signal
              ;;update the counter
              (swap! !counter inc))]
      (is (= 1 @!counter) "Constraint run on init")
      (reset! !signal "foo")
      (r/flush)
      (is (= 2 @!counter)
          "Counter auto updated")
      (dispose co))
    (let [!x (rv/atom 0)
          !co (rv/make-reaction #(inc @!x) :auto-run true)]
      (is (= 1 @!co) "CO has correct value on first deref")
      (swap! !x inc)
      (is (= 2 @!co) "CO auto-updates")
      (dispose !co))
    (is (= runs (running)))))

(deftest test-unsubscribe
  (dotimes [x testite]
    (let [runs (running)
          a (rv/atom 0)
          a1 (reaction (inc @a))
          a2 (reaction @a)
          b-changed (rv/atom 0)
          c-changed (rv/atom 0)
          b (reaction
             (swap! b-changed inc)
             (inc @a1))
          c (reaction
             (swap! c-changed inc)
             (+ 10 @a2))
          res (run!
               (if (< @a2 1) @b @c))]
      (is (= @res (+ 2 @a)))
      (is (= @b-changed 1))
      (is (= @c-changed 0))

      (reset! a -1)
      (is (= @res (+ 2 @a)))
      (is (= @b-changed 2))
      (is (= @c-changed 0))

      (reset! a 2)
      (is (= @res (+ 10 @a)))
      (is (<= 2 @b-changed 3))
      (is (= @c-changed 1))

      (reset! a 3)
      (is (= @res (+ 10 @a)))
      (is (<= 2 @b-changed 3))
      (is (= @c-changed 2))

      (reset! a 3)
      (is (= @res (+ 10 @a)))
      (is (<= 2 @b-changed 3))
      (is (= @c-changed 2))

      (reset! a -1)
      (is (= @res (+ 2 @a)))
      (dispose res)
      (is (= runs (running))))))

(deftest maybe-broken
  (let [runs (running)]
    (let [runs (running)
          a (rv/atom 0)
          b (reaction (inc @a))
          c (reaction (dec @a))
          d (reaction (str @b))
          res (rv/atom 0)
          cs (run!
              (reset! res @d))]
      (is (= @res "1"))
      (dispose cs))
    ;; should be broken according to https://github.com/lynaghk/reflex/issues/1
    ;; but isnt
    (let [a (rv/atom 0)
          b (reaction (inc @a))
          c (reaction (dec @a))
          d (run! [@b @c])]
      (is (= @d [1 -1]))
      (dispose d))
    (let [a (rv/atom 0)
          b (reaction (inc @a))
          c (reaction (dec @a))
          d (run! [@b @c])
          res (rv/atom 0)]
      (is (= @d [1 -1]))
      (let [e (run! (reset! res @d))]
        (is (= @res [1 -1]))
        (dispose e))
      (dispose d))
    (is (= runs (running)))))

(deftest test-dispose
  (dotimes [x testite]
    (let [runs (running)
          a (rv/atom 0)
          disposed (rv/atom nil)
          disposed-c (rv/atom nil)
          disposed-cns (rv/atom nil)
          count-b (rv/atom 0)
          b (rv/make-reaction (fn []
                                (swap! count-b inc)
                                (inc @a))
                              :on-dispose #(reset! disposed true))
          c (rv/make-reaction #(if (< @a 1) (inc @b) (dec @a))
                              :on-dispose #(reset! disposed-c true))
          res (rv/atom nil)
          cns (rv/make-reaction #(reset! res @c)
                                :auto-run true
                                :on-dispose #(reset! disposed-cns true))]
      @cns
      (is (= @res 2))
      (is (= (+ 4 runs) (running)))
      (is (= @count-b 1))
      (reset! a -1)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed nil))
      (is (= @count-b 2))
      (is (= (+ 4 runs) (running)) "still running")
      (reset! a 2)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed true))
      (is (= (+ 2 runs) (running)) "less running count")

      (reset! disposed nil)
      (reset! a -1)
      (r/flush)
      ;; This fails sometimes on node. I have no idea why.
      (is (= 1 @res) "should be one again")
      (is (= @disposed nil))
      (reset! a 2)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed true))
      (dispose cns)
      (is (= @disposed-c true))
      (is (= @disposed-cns true))
      (is (= runs (running))))))

(deftest test-add-dispose
  (dotimes [x testite]
    (let [runs (running)
          a (rv/atom 0)
          disposed (rv/atom nil)
          disposed-c (rv/atom nil)
          disposed-cns (rv/atom nil)
          count-b (rv/atom 0)
          b (rv/make-reaction (fn []
                                (swap! count-b inc)
                                (inc @a)))
          c (rv/make-reaction #(if (< @a 1) (inc @b) (dec @a)))
          res (rv/atom nil)
          cns (rv/make-reaction #(reset! res @c)
                                :auto-run true)]
      (rv/add-on-dispose! b (fn [r]
                              (is (= r b))
                              (reset! disposed true)))
      (rv/add-on-dispose! c #(reset! disposed-c true))
      (rv/add-on-dispose! cns #(reset! disposed-cns true))
      @cns
      (is (= @res 2))
      (is (= (+ 4 runs) (running)))
      (is (= @count-b 1))
      (reset! a -1)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed nil))
      (is (= @count-b 2))
      (is (= (+ 4 runs) (running)) "still running")
      (reset! a 2)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed true))
      (is (= (+ 2 runs) (running)) "less running count")

      (reset! disposed nil)
      (reset! a -1)
      (r/flush)
      (is (= 1 @res) "should be one again")
      (is (= @disposed nil))
      (reset! a 2)
      (r/flush)
      (is (= @res 1))
      (is (= @disposed true))
      (dispose cns)
      (is (= @disposed-c true))
      (is (= @disposed-cns true))
      (is (= runs (running))))))

(deftest test-on-set
  (let [runs (running)
        a (rv/atom 0)
        b (rv/make-reaction #(+ 5 @a)
                            :auto-run true
                            :on-set (fn [oldv newv]
                                      (reset! a (+ 10 newv))))]
    @b
    (is (= 5 @b))
    (reset! a 1)
    (is (= 6 @b))
    (reset! b 1)
    (is (= 11 @a))
    (is (= 16 @b))
    (dispose b)
    (is (= runs (running)))))

(deftest non-reactive-deref
  (let [runs (running)
        a (rv/atom 0)
        b (rv/make-reaction #(+ 5 @a))]
    (is (= @b 5))
    (is (= runs (running)))

    (reset! a 1)
    (is (= @b 6))
    (is (= runs (running)))))

(deftest catching
  (let [runs (running)
        a (rv/atom false)
        catch-count (atom 0)
        b (reaction (if @a (throw (js/Error. "fail"))))
        c (run! (try @b (catch :default e
                          (swap! catch-count inc))))]
    (debug/track-warnings
     (fn []
       (is (= @catch-count 0))
       (reset! a false)
       (r/flush)
       (is (= @catch-count 0))
       (reset! a true)
       (r/flush)
       (is (= @catch-count 1))
       (reset! a false)
       (r/flush)
       (is (= @catch-count 1))))
    (dispose c)
    (is (= runs (running)))))

(deftest test-rswap
  (let [a (atom {:foo 1})]
    (is (nil? (r/rswap! a update-in [:foo] inc)))
    (is (= (:foo @a) 2))
    (is (nil? (r/rswap! a identity)))
    (is (= (:foo @a) 2))
    (is (nil? (r/rswap! a #(assoc %1 :foo %2) 3)))
    (is (= (:foo @a) 3))
    (is (nil? (r/rswap! a #(assoc %1 :foo %3) 0 4)))
    (is (= (:foo @a) 4))
    (is (nil? (r/rswap! a #(assoc %1 :foo %4) 0 0 5)))
    (is (= (:foo @a) 5))
    (is (nil? (r/rswap! a #(assoc %1 :foo %5) 0 0 0 6)))
    (is (= (:foo @a) 6))
    (let [disp (atom nil)
          f (fn [o v]
              (assert (= v :add))
              (if (< (:foo o) 10)
                (do
                  (is (nil? (@disp v)))
                  (update-in o [:foo] inc))
                o))
          _ (reset! disp #(r/rswap! a f %))]
      (@disp :add)
      (is (= (:foo @a) 10)))))

(deftest reset-in-reaction
  (let [runs (running)
        state (rv/atom {})
        c1 (reaction (get-in @state [:data :a]))
        c2 (reaction (get-in @state [:data :b]))
        rxn (rv/make-reaction
             #(let [cc1 @c1
                    cc2 @c2]
                (swap! state assoc :derived (+ cc1 cc2))
                nil)
             :auto-run true)]
    @rxn
    (is (= (:derived @state) 0))
    (swap! state assoc :data {:a 1, :b 2})
    (r/flush)
    (is (= (:derived @state) 3))
    (swap! state assoc :data {:a 11, :b 22})
    (r/flush)
    (is (= (:derived @state) 33))
    (dispose rxn)
    (is (= runs (running)))))

(deftest exception-recover
  (let [runs (running)
        state (rv/atom 1)
        count (rv/atom 0)
        r (run!
           (swap! count inc)
           (when (> @state 1)
             (throw (js/Error. "oops"))))]
    (is (= @count 1))
    (is (thrown? :default (do
                            (swap! state inc)
                            (rv/flush!))))
    (is (= @count 2))
    (swap! state dec)
    (rv/flush!)
    (is (= @count 3))
    (dispose r)
    (is (= runs (running)))))

(deftest exception-recover-indirect
  (let [runs (running)
        state (rv/atom 1)
        count (rv/atom 0)
        ref (reaction
             (when (= @state 2)
               (throw (js/Error. "err"))))
        r (run!
           (swap! count inc)
           @ref)]
    (is (= @count 1))
    (is (thrown? :default (do
                            (swap! state inc)
                            (rv/flush!))))
    (is (= @count 2))
    (is (thrown? :default @ref))
    (swap! state inc)
    (rv/flush!)
    (is (= @count 3))
    (dispose r)
    (is (= runs (running)))))

(deftest exception-caught-by-derefer-recovers
  ;; Derefing a reaction that threw still makes it a dependency, so a run!
  ;; that catches the error sees the reaction recover.
  (let [runs (running)
        a (rv/atom 1)
        b (reaction (if (zero? @a) (throw (js/Error. "zero")) @a))
        log (atom [])
        c (run! (swap! log conj (try @b (catch :default _ :err))))]
    (is (= [1] @log))
    (reset! a 0)
    (r/flush)
    (is (= [1 :err] @log))
    (reset! a 2)
    (r/flush)
    (is (= [1 :err 2] @log))
    (dispose c)
    (is (= runs (running)))))

(deftest exception-side-effect
  (let [runs (running)
        state (r/atom {:val 1})
        rstate (reaction @state)
        spy (atom nil)
        r1 (run! @rstate)
        r2 (let [val (reaction (:val @rstate))]
             (run!
              (reset! spy @val)
              (is (some? @val))))
        r3 (run!
            (when (:error? @rstate)
              (throw (js/Error. "Error detected!"))))]
    (swap! state assoc :val 2)
    (r/flush)
    (swap! state assoc :error? true)
    (is (thrown? :default (r/flush)))
    (r/flush)
    (r/flush)
    (dispose r1)
    (dispose r2)
    (dispose r3)
    (is (= runs (running)))))

(deftest exception-reporting
  (let [runs (running)
        state (r/atom {:val 1})
        rstate (reaction (:val @state))
        r1 (run!
            (when (= @rstate 13)
              (throw (js/Error. "fail"))))]
    (swap! state assoc :val 13)
    (is (thrown? :default
                 (r/flush)))
    (swap! state assoc :val 2)
    (r/flush)
    (dispose r1)
    (is (= runs (running)))))

(deftest ratom-with-meta
  (let [value {:val 1}
        meta-value {:meta-val 1}
        state (with-meta (r/atom value) meta-value)]
    (is (= (meta state) meta-value))
    (is (= @state value))))

(deftest rcursor-with-meta
  (let [value {:path {:val 1}}
        meta-value {:meta-val 1}
        state (with-meta (r/cursor (r/atom value) [:path]) meta-value)]
    (is (= (meta state) meta-value))
    (is (= @state (:path value)))))

(deftest print-ratom-test
  (let [x (r/atom {:foo 1})]
    (is (= "#object[reagent.ratom.RAtom {:val {:foo 1}}]"
           (pr-str x)))
    (is (= "#object[reagent.ratom.RCursor {:val 1, :path [:foo]}]"
           (pr-str (r/cursor x [:foo]))))
    (is (= "#object[reagent.ratom.Wrapper {:val 1}]"
           (pr-str (r/wrap (:foo @x) #(reset! x %)))))
    (is (= (if (dev?)
             "#object[reagent.ratom.Track {:val 1, :f #object[reagenttest$testratom$foo]}]"
             "#object[reagent.ratom.Track {:val 1, :f #object[Function]}]")
           (pr-str (r/track (fn foo [] (:foo @x))))))
    (is (= "#object[reagent.ratom.Reaction {:val 1}]"
           (pr-str (reaction (:foo @x)))))))

(deftest running-disposed-reactions
  (let [ra (r/atom 0)
        run-number (atom 0)
        disposed? (atom false)
        r1 (rv/make-reaction (fn []
                               (swap! run-number inc)
                               @ra)
                             :on-dispose (fn [] (reset! disposed? true)))]
    (is (= @run-number 0))
    @r1
    (is (= @run-number 1))
    (swap! ra inc)
    (is (= @run-number 1))
    @r1
    (is (= @run-number 2))
    (rv/dispose! r1)
    (is (true? @disposed?))

    (is (= @run-number 2))
    (swap! ra inc)
    ;; A disposed reaction is like a new one (#617): a deref outside a
    ;; reactive context runs f each time, without caching.
    (is (= 2 @r1))
    (is (= @run-number 3))
    @r1
    (is (= @run-number 4))))

(deftest disposed-reaction-is-reactivated-by-reactive-deref
  (let [runs (running)
        a (rv/atom 0)
        disposes (atom 0)
        b (rv/make-reaction #(deref a) :on-dispose #(swap! disposes inc))
        c (run! @b)]
    (dispose b)
    (is (= 1 @disposes))
    (dispose c)
    (let [log (atom [])
          c2 (run! (swap! log conj @b))]
      (swap! a inc)
      (r/flush)
      (is (= [0 1] @log) "b watches a again")
      (dispose c2)
      (is (= 3 @disposes)
          "on-dispose runs again each time b loses its last watcher"))
    (is (= runs (running)))))

(deftest disposed-run!-isnt-restarted
  (let [a (rv/atom 0)
        log (atom [])
        r (run! (swap! log conj @a))]
    (dispose r)
    (swap! a inc)
    (r/flush)
    (is (= [0] @log))
    (is (= {} (.-watches ^clj a)))))

(deftest disposed-reaction-forgets-caught-error
  (let [a (rv/atom 1)
        b (reaction (if (zero? @a) (throw (js/Error. "zero")) @a))]
    (add-watch b :test (fn [_ _ _ _]))
    (rv/run b)
    (reset! a 0)
    ;; The queued run of b catches the error.
    (r/flush)
    (is (some? (.-caught b)))
    (dispose b)
    (remove-watch b :test)
    (reset! a 5)
    (is (= 5 @b) "doesn't rethrow the error from before dispose")))

(deftest track-cache-keeps-newer-reaction-when-old-one-is-disposed-again
  (let [runs (running)
        a (rv/atom 0)
        f (fn [x] (+ x @a))
        t (r/track f 1)
        c1 (run! @t)
        old (.-reaction t)]
    (dispose c1)
    (is (nil? (.-reaction t)))
    (let [log (atom [])
          c2 (run! (swap! log conj @t))
          newer (.-reaction t)]
      (is (not (identical? old newer)))
      ;; Something still holding the old reaction derefs it, and the old
      ;; reaction is disposed again when that ends.
      (dispose (run! @old))
      (is (identical? newer (.-reaction t)))
      (swap! a inc)
      (r/flush)
      (is (= [1 2] @log))
      (dispose c2))
    (is (= runs (running)))))
