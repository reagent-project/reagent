(ns reagenttest.testinputsettled
  "Tests for reagent.core/set-input-settled-fn! (see
  notes/controlled-inputs.md, \"Settled hook\"). Without a hook, the
  behavior is tested by reagenttest.testinput.

  Most tests use re-frame with reagent.re-frame/install!, with re-frame's
  real (async) event queue.
  Some use a fake hook that holds done until the test releases it, to pin
  down the order of events."
  (:require [clojure.test :refer-macros [is testing]]
            [clojure.string :as string]
            [promesa.core :as p]
            [re-frame.core :as rf]
            [re-frame.db :as rf-db]
            [re-frame.loggers :as rf-loggers]
            [reagent.core :as r]
            [reagent.debug :as d]
            [reagent.impl.input :as input]
            [reagent.re-frame :as settled]
            [reagenttest.utils :as u]))

;;; Helpers (copied from reagenttest.testinput)

(defn- set-native-value! [node v]
  (.call (.-set (js/Object.getOwnPropertyDescriptor (js/Object.getPrototypeOf node) "value"))
         node v))

(defn- type-text! [node s]
  (let [v (.-value node)
        start (.-selectionStart node)
        end (.-selectionEnd node)
        pos (+ start (count s))]
    (set-native-value! node (str (subs v 0 start) s (subs v end)))
    (.setSelectionRange node pos pos)
    (.dispatchEvent node (js/InputEvent. "input" #js {:bubbles true}))))

(defn- set-cursor! [node pos]
  (.setSelectionRange node pos pos))

(defn- spy-writes! [node]
  (let [writes (atom [])
        desc (or (js/Object.getOwnPropertyDescriptor node "value")
                 (js/Object.getOwnPropertyDescriptor (js/Object.getPrototypeOf node) "value"))]
    (js/Object.defineProperty
     node "value"
     #js {:configurable true
          :get (fn [] (this-as this (.call (.-get desc) this)))
          :set (fn [v]
                 (this-as this
                   (swap! writes conj v)
                   (.call (.-set desc) this v)))})
    writes))

(defn- with-focused-input [comp f]
  (u/with-render* comp u/*test-compiler*
    (fn [div]
      (.appendChild (.-body js/document) div)
      (-> (p/do
            (let [node (.querySelector div "input, textarea")]
              (.focus node)
              (f node)))
          (p/finally (fn [] (.remove div)))))))

(defn- with-hook
  "Install settled-fn (default: reagent.re-frame/install!) while the promise
  from (f) runs."
  ([f] (with-hook nil f))
  ([settled-fn f]
   (reset! rf-db/app-db {})
   (if settled-fn
     (r/set-input-settled-fn! settled-fn)
     (settled/install!))
   (-> (p/do (f))
       (p/finally (fn []
                    (if settled-fn
                      (r/set-input-settled-fn! nil)
                      (settled/uninstall!)))))))

(defn- wait-until
  "Promise of the milliseconds until (pred) is true, checked on every
  macrotask (rAF runs in between). Rejects after timeout ms."
  ([pred] (wait-until pred 2000))
  ([pred timeout]
   (let [start (js/performance.now)]
     (p/create
      (fn [resolve reject]
        (letfn [(check []
                  (let [t (- (js/performance.now) start)]
                    (cond (pred) (resolve t)
                          (> t timeout) (reject (js/Error. "wait-until timed out"))
                          :else (js/setTimeout check 0))))]
          (check)))))))

(defn- frames
  "Promise resolved after n animation frames."
  [n]
  (if (pos? n)
    (p/then (p/create (fn [resolve _] (js/requestAnimationFrame resolve)))
            (fn [_] (frames (dec n))))
    (p/resolved nil)))

(defn- held-hook
  "A fake hook: while busy, holds done until (release!). Returns
  [settled-fn release!]."
  []
  (let [busy (atom true)
        waiting (atom [])]
    [(fn [done]
       (if @busy
         (swap! waiting conj done)
         (done)))
     (fn release! []
       (reset! busy false)
       (let [ws @waiting]
         (reset! waiting [])
         (doseq [done ws] (done))))]))

(defn- text [] (::text @rf-db/app-db ""))

(rf/reg-sub ::text (fn [db] (::text db "")))

(rf/reg-event-db ::set (fn [db [_ v]] (assoc db ::text v)))

(rf/reg-event-db
 ::set-digits
 ;; Validation in the event handler: a non-digit change leaves the db
 ;; unchanged, the handler never sees the input.
 (fn [db [_ v]]
   (if (re-matches #"\d*" v)
     (assoc db ::text v)
     db)))

(rf/reg-event-fx
 ::set-slow
 ;; The db is updated after n more trips through the event queue, each one
 ;; a later tick: a busy queue.
 (fn [{:keys [db]} [_ n v]]
   (if (pos? n)
     {:fx [[:dispatch [::set-slow (dec n) v]]]}
     {:db (assoc db ::text v)})))

(defn- rf-input [event]
  (fn []
    [:input {:type "text"
             :value @(rf/subscribe [::text])
             :on-change #(rf/dispatch (conj event (.. % -target -value)))}]))

;;; Synchronous state

(u/deftest ^:dom settled-sync-rejection-reverted
  ;; on-change keeps a ratom unchanged: with the hook, the next flush that
  ;; leaves Reagent's queues empty writes the rendered value back, with the
  ;; cursor where the key was typed.
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (set-cursor! node 1)
              (type-text! node "x")
              (is (= "1x2" (.-value node)) "not reverted during on-change")
              (r/flush)
              (is (= "12" @state (.-value node)))
              (is (= 1 (.-selectionStart node) (.-selectionEnd node)))
              (testing "accepted typing is never written"
                (let [writes (spy-writes! node)]
                  (type-text! node "3")
                  (r/flush)
                  (type-text! node "4")
                  (type-text! node "5")
                  (r/flush)
                  (is (= "13452" @state (.-value node)))
                  (is (= [] @writes)))))))))))

(u/deftest ^:dom settled-sync-rejection-then-typing
  ;; Keys typed after a rejected one, before the revert, are part of a text
  ;; that the app rejects as a whole (it validates the whole text): the
  ;; revert removes them too. Typing after the revert works.
  (let [state (r/atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (type-text! node "1")
              (type-text! node "x")
              (type-text! node "2")
              (r/flush)
              (is (= "1" @state (.-value node)))
              (type-text! node "2")
              (r/flush)
              (is (= "12" @state (.-value node))))))))))

(u/deftest ^:dom settled-re-com-style-input
  ;; Like re-com's input-text with :validation-regex: the input renders an
  ;; internal ratom, on-change doesn't reset! it for an invalid change.
  (let [model (r/atom "12")
        input-text (fn [{:keys [model on-change validation-regex]}]
                     (let [internal (r/atom @model)]
                       (fn [_]
                         [:input {:type "text"
                                  :value @internal
                                  :on-change (fn [e]
                                               (let [v (.. e -target -value)]
                                                 (when (re-find validation-regex v)
                                                   (reset! internal v)
                                                   (on-change v))))}])))
        c (fn []
            [input-text {:model model
                         :on-change #(reset! model %)
                         :validation-regex #"^\d*$"}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (set-cursor! node 1)
              (type-text! node "x")
              (p/let [ms (wait-until #(= "12" (.-value node)))]
                (is (= "12" @model (.-value node)))
                (is (= 1 (.-selectionStart node)))
                (is (< ms 200) "reverted within a few frames")
                (type-text! node "3")
                (p/let [_ (frames 2)]
                  (is (= "132" @model (.-value node))))))))))))

(u/deftest ^:dom settled-reject-change-and-transform-change
  ;; r/reject-change! and r/transform-change! already wrote the value: the
  ;; check writes nothing.
  (let [state (r/atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (string/upper-case (.. e -target -value))]
                                    (if (re-find #"\d" v)
                                      (r/reject-change! e)
                                      (do (r/transform-change! e v)
                                          (reset! state v)))))}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (let [writes (spy-writes! node)]
                (type-text! node "a")
                (type-text! node "1")
                (r/flush)
                (type-text! node "b")
                (r/flush)
                (p/let [_ (frames 2)]
                  (is (= "AB" @state (.-value node)))
                  (is (= ["A" "A" "AB"] @writes) "only on-change wrote the node"))))))))))

;;; re-frame

(u/deftest ^:dom settled-reframe-handler-rejects-key
  ;; Validation in a re-frame event handler (db unchanged): reverted once the
  ;; queue is idle and the render is done.
  (u/async
    (with-hook
      (fn []
        (with-focused-input [(rf-input [::set-digits])]
          (fn [node]
            (type-text! node "1")
            (p/let [_ (wait-until #(= "1" (text)))
                    _ (frames 2)
                    _ (set-cursor! node 0)
                    _ (type-text! node "x")
                    ms (wait-until #(= "1" (.-value node)))]
              (is (= 0 (.-selectionStart node)) "cursor where the key was typed")
              (is (< ms 200) "reverted within a few frames")
              (type-text! node "2")
              (p/let [_ (wait-until #(= "21" (text)))
                      _ (frames 2)]
                (is (= "21" (.-value node)))))))))))

(u/deftest ^:dom settled-reframe-rejection-then-typing
  ;; A rejected key, then more typing before the queue runs: the db stays at
  ;; the last accepted text and so does the input. Typing after the revert
  ;; works.
  (u/async
    (with-hook
      (fn []
        (with-focused-input [(rf-input [::set-digits])]
          (fn [node]
            (type-text! node "1")
            (type-text! node "x")
            (type-text! node "2")
            (p/let [_ (wait-until #(= "1" (.-value node)))
                    _ (frames 2)]
              (is (= "1" (text) (.-value node)))
              (type-text! node "2")
              (p/let [_ (wait-until #(= "12" (text)))
                      _ (frames 2)]
                (is (= "12" (.-value node)))))))))))

(rf/reg-event-db ::throw (fn [_ _] (throw (js/Error. "settled test: handler throws"))))

(u/deftest ^:dom settled-reframe-handler-throws
  ;; A handler throws while a check waits for the queue: re-frame goes idle
  ;; without post-event callbacks. The hook notices the
  ;; idle queue anyway and the rejected key is reverted.
  (let [onerror (.-onerror js/window)]
    ;; re-frame rethrows the handler's exception on a later tick.
    (set! (.-onerror js/window)
          (fn [msg & args]
            (if (string/includes? (str msg) "settled test: handler throws")
              true
              (when onerror (.apply onerror js/window (into-array (cons msg args)))))))
    (u/async
      (-> (with-hook
            (fn []
              (with-focused-input [(rf-input [::set-digits])]
                (fn [node]
                  (type-text! node "1")
                  (p/let [_ (wait-until #(= "1" (text)))
                          _ (frames 2)
                          _ (type-text! node "x")
                          ;; :flush-dom pauses the queue until after the
                          ;; next render, so the hook is waiting for it
                          ;; when the handler throws.
                          _ (rf/dispatch ^:flush-dom [::throw])
                          ms (wait-until #(= "1" (.-value node)))]
                    (is (= "1" (text)))
                    (is (< ms 1000) "reverted after the queue went idle")
                    (type-text! node "2")
                    (p/let [_ (wait-until #(= "12" (text)))
                            _ (frames 2)]
                      (is (= "12" (.-value node)))))))))
          (p/finally (fn [] (set! (.-onerror js/window) onerror)))))))

(u/deftest ^:dom settled-reframe-busy-queue-no-lost-keys
  ;; Fast typing while the db is updated several ticks later: renders of
  ;; lagging values come in between, the hook says the queue is busy, and
  ;; nothing is written.
  (u/async
    (with-hook
      (fn []
        (with-focused-input [(rf-input [::set-slow 3])]
          (fn [node]
            (let [writes (spy-writes! node)
                  typed "abcdefghijklmnop"]
              (p/do
                ((fn step [cs]
                   (when cs
                     (type-text! node (first cs))
                     ;; Sometimes a render between keys, sometimes a frame
                     ;; or a macrotask (re-frame runs its queue then).
                     (when (zero? (mod (count cs) 3))
                       (r/flush))
                     (p/then (if (even? (count cs)) (frames 1) (p/delay 0))
                             (fn [_] (step (next cs))))))
                 (seq typed))
                (wait-until #(= typed (text)))
                (frames 3)
                (is (= typed (text) (.-value node)))
                (is (= [] @writes))))))))))

(u/deftest ^:dom settled-reframe-keys-before-queue-runs
  ;; All keys are typed, with renders in between, before re-frame processes
  ;; any event.
  (u/async
    (with-hook
      (fn []
        (with-focused-input [(rf-input [::set-slow 1])]
          (fn [node]
            (let [writes (spy-writes! node)]
              (doseq [ch "abcdef"]
                (type-text! node ch)
                (r/flush))
              (p/do
                (wait-until #(= "abcdef" (text)))
                (frames 3)
                (is (= "abcdef" (.-value node)))
                (is (= [] @writes))))))))))

(u/deftest ^:dom settled-reframe-transform-change
  ;; r/transform-change! with re-frame and the hook: no extra writes.
  (let [c (fn []
            [:input {:type "text"
                     :value @(rf/subscribe [::text])
                     :on-change (fn [e]
                                  (let [v (string/upper-case (.. e -target -value))]
                                    (r/transform-change! e v)
                                    (rf/dispatch [::set-slow 2 v])))}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (let [writes (spy-writes! node)]
                (type-text! node "a")
                (r/flush)
                (type-text! node "b")
                (p/do
                  (frames 1)
                  (type-text! node "c")
                  (wait-until #(= "ABC" (text)))
                  (frames 3)
                  (is (= "ABC" (.-value node)))
                  (is (= ["A" "AB" "ABC"] @writes)))))))))))

;;; Fake hook: order of events

(u/deftest ^:dom settled-waits-for-done
  ;; Nothing is written while the hook holds done. When done is called with
  ;; nothing queued in Reagent, the check writes right away; with work
  ;; queued (the app's updates changed state), it flushes and asks again.
  (let [state (r/atom "12")
        other (r/atom 0)
        c (fn []
            @other
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (let [[settled-fn release!] (held-hook)]
        (with-hook settled-fn
          (fn []
            (with-focused-input [c]
              (fn [node]
                (type-text! node "x")
                (r/flush)
                (r/flush)
                (is (= "12x" (.-value node)) "hook busy: not reverted")
                (release!)
                (is (= "12" (.-value node)) "nothing queued: reverted right away")))))))))

(u/deftest ^:dom settled-done-with-work-queued
  ;; Like settled-waits-for-done, with the app's update changing state that
  ;; is rendered: the check flushes and asks again.
  (let [state (r/atom "12")
        other (r/atom 0)
        c (fn []
            @other
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (let [[settled-fn release!] (held-hook)]
        (with-hook settled-fn
          (fn []
            (with-focused-input [c]
              (fn [node]
                (type-text! node "x")
                (r/flush)
                (swap! other inc)
                (release!)
                (is (= "12x" (.-value node)) "work queued: waits for a flush")
                (r/flush)
                (is (= "12" (.-value node)))))))))))

(u/deftest ^:dom settled-no-diverged-warning-while-waiting
  ;; The development-build warning doesn't fire for an input whose check is
  ;; still waiting for the hook: the check will revert it.
  (when (d/dev?)
    (let [state (r/atom "12")
          [settled-fn release!] (held-hook)
          c (fn []
              [:input {:type "text"
                       :value @state
                       :on-change (fn [e]
                                    (let [v (.. e -target -value)]
                                      (when (re-matches #"\d*" v)
                                        (reset! state v))))}])]
      (u/async
        (with-hook settled-fn
          (fn []
            (with-focused-input [c]
              (fn [node]
                (type-text! node "x")
                (r/flush)
                (binding [input/*diverged-check-delay* 0]
                  (.blur node))
                (p/let [w (p/do (p/delay 0) (d/track-warnings r/flush))]
                  (is (nil? (:warn w)))
                  (release!)
                  (r/flush)
                  (is (= "12" (.-value node))))))))))))

(u/deftest ^:dom settled-fn-replaced-while-waiting
  ;; A settled-fn replaced (e.g. by reagent.re-frame/uninstall!) while it
  ;; holds done: the check is abandoned, the next change starts one with the
  ;; new settled-fn, and the old done does nothing.
  (let [state (r/atom "12")
        [held-fn release!] (held-hook)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (with-hook held-fn
        (fn []
          (with-focused-input [c]
            (fn [node]
              (set-cursor! node 1)
              (type-text! node "x")
              (r/flush)
              (is (= "1x2" (.-value node)) "held: not reverted")
              (r/set-input-settled-fn! (fn [done] (done)))
              (type-text! node "y")
              (r/flush)
              (is (= "12" (.-value node)) "new settled-fn reverts")
              (let [writes (spy-writes! node)]
                (release!)
                (r/flush)
                (is (= [] @writes) "old done does nothing")))))))))

(u/deftest ^:dom settled-clear-to-earlier-typed-value
  ;; Without a hook, a clear from the app to a value typed earlier ("", a
  ;; Backspace) while the state lags behind isn't written
  ;; (reagenttest.testinput/async-on-change-clear-to-earlier-typed-value).
  ;; With the hook, the check after the typing writes it once the app's
  ;; queue is done.
  (letfn [(run [rendered-x?]
            (let [state (r/atom "")
                  queue (atom [])
                  process! (fn []
                             (doseq [v @queue] (reset! state v))
                             (reset! queue []))
                  [settled-fn release!] (held-hook)
                  c (fn []
                      [:input {:type "text"
                               :value @state
                               :on-change #(swap! queue conj (.. % -target -value))}])]
              (with-hook settled-fn
                (fn []
                  (with-focused-input [c]
                    (fn [node]
                      (type-text! node "x")
                      (when rendered-x?
                        (process!)
                        (r/flush))
                      (.setSelectionRange node 0 1)
                      (type-text! node "")
                      (type-text! node "h")
                      (type-text! node "i")
                      (r/flush)
                      (process!)
                      (reset! state "")
                      (r/flush)
                      (is (= "hi" (.-value node)) "not yet: the app's queue is busy")
                      (release!)
                      (r/flush)
                      (is (= "" @state (.-value node)) "the clear is written")))))))]
    (u/async
      (p/do (run false)
            (run true)))))

(u/deftest settled-install-and-uninstall
  (let [other (fn [done] (done))
        warns (atom [])
        loggers (rf-loggers/get-loggers)]
    (rf/set-loggers! {:warn (fn [& args] (swap! warns conj args))})
    (try
      (testing "install! twice (e.g. hot reload): no re-frame overwrite warning"
        (settled/install!)
        (settled/install!)
        (is (identical? settled/settled (input/get-settled-fn)))
        (is (= [] @warns)))
      (testing "uninstall! leaves a settled-fn installed since in place"
        (r/set-input-settled-fn! other)
        (settled/uninstall!)
        (is (identical? other (input/get-settled-fn)))
        (r/set-input-settled-fn! nil))
      (testing "install! after uninstall!"
        (settled/install!)
        (is (identical? settled/settled (input/get-settled-fn)))
        (settled/uninstall!)
        (is (nil? (input/get-settled-fn)))
        (settled/uninstall!)
        (is (= [] @warns) "no re-frame warnings"))
      (finally
        (rf/set-loggers! loggers)
        (r/set-input-settled-fn! nil)))))

;;; Known limit

(u/deftest ^:dom settled-unreported-async-update-loses-keys
  ;; KNOWN LIMIT (asserts the bad behavior): an update the hook doesn't know
  ;; about, here a setTimeout in on-change, looks like a rejection. The check
  ;; reverts before it lands, and the late render of the older value is
  ;; written over the key typed since, like the old timed revert.
  (let [state (r/atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (js/setTimeout #(reset! state v) 30)))}])]
    (u/async
      (with-hook
        (fn []
          (with-focused-input [c]
            (fn [node]
              (type-text! node "a")
              (r/flush)
              (is (= "" (.-value node)) "reverted too early")
              (type-text! node "b")
              (p/let [_ (p/delay 100)
                      _ (frames 2)]
                (is (= "b" @state (.-value node)) "the typed \"a\" is lost")))))))))
