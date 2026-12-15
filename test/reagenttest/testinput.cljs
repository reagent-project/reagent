(ns reagenttest.testinput
  "Tests for the controlled input workaround in reagent.impl.input.

  Typing is simulated by setting the DOM value with the native setter
  (bypassing React's value tracker, like a real keystroke does) and dispatching
  an `input` event, which React turns into `onChange`.

  The render queue is flushed manually with `r/flush`, so tests decide exactly
  when Reagent renders relative to keystrokes and state updates. A real browser
  can run the render queue (requestAnimationFrame) at any of these points.

  Real, trusted input (caret movement in email/number inputs, IME
  composition, scrolling of a full input, typing speed) is tested with
  Playwright in `e2e/inputs.spec.js`. These tests cover what that can't pin
  down: exact orderings of keystrokes, renders and state updates, and that
  Reagent doesn't write node.value at all when the state follows the typed
  text. They also run in CI, the e2e specs don't."
  (:require [clojure.test :refer-macros [is testing]]
            [clojure.string :as string]
            [promesa.core :as p]
            [reagent.core :as r]
            [reagent.debug :as d]
            [reagent.impl.input :as input]
            [reagenttest.utils :as u]))

;;; Helpers

(defn- native-value-setter [node]
  (.-set (js/Object.getOwnPropertyDescriptor (js/Object.getPrototypeOf node) "value")))

(defn- set-native-value! [node v]
  (.call (native-value-setter node) node v))

(defn- type-text!
  "Simulate user typing text s at the current selection, replacing the
  selected text."
  [node s]
  (let [v (.-value node)
        start (.-selectionStart node)
        end (.-selectionEnd node)
        pos (+ start (count s))]
    (set-native-value! node (str (subs v 0 start) s (subs v end)))
    (.setSelectionRange node pos pos)
    (.dispatchEvent node (js/InputEvent. "input" #js {:bubbles true}))))

(defn- type-keys!
  "Type each character of s separately, calling (between) after each key."
  [node s between]
  (doseq [c s]
    (type-text! node c)
    (between)))

(defn- set-cursor! [node pos]
  (.setSelectionRange node pos pos))

(defn- spy-writes!
  "Record every value Reagent (or anyone else) writes through node.value.
  Simulated typing uses the prototype setter and isn't recorded. Returns an
  atom with the written values."
  [node]
  (let [writes (atom [])
        ;; React defines its own value property on the instance to track the
        ;; value, wrap that one.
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

(defn- with-focused-input
  "Render comp into a container attached to the document, focus the first
  input or textarea and call (f node), which can return a promise. The
  container needs to be in the document for focus and so for the cursor
  handling of the workaround. options are passed to `u/with-render*`."
  ([comp f] (with-focused-input comp u/*test-compiler* f))
  ([comp options f]
   (u/with-render* comp options
     (fn [div]
       (.appendChild (.-body js/document) div)
       (-> (p/do
             (let [node (.querySelector div "input, textarea")]
               (.focus node)
               (f node)))
           (p/finally (fn [] (.remove div))))))))

(defn- async-state
  "State container that applies updates later, like re-frame's dispatch,
  which runs the event handler on a later tick. Returns [state dispatch!
  process!], process! applies the queued updates in order. Updates for which
  (accept? v) is false are dropped, like an event handler that keeps the db
  unchanged."
  ([init] (async-state init (constantly true)))
  ([init accept?]
   (let [state (r/atom init)
         queue (atom [])]
     [state
      (fn dispatch! [v] (swap! queue conj v))
      (fn process! []
        (let [q @queue]
          (reset! queue [])
          (doseq [v q]
            (when (accept? v)
              (reset! state v)))))])))

;;; Synchronous on-change, the case the workaround was written for

(u/deftest ^:dom sync-on-change-typing
  (let [state (r/atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (testing "render after every key"
              (type-keys! node "abc" r/flush)
              (is (= "abc" @state (.-value node))))

            (testing "several keys between renders"
              (type-keys! node "def" (fn []))
              (r/flush)
              (is (= "abcdef" @state (.-value node))))

            (testing "typing in the middle keeps the cursor"
              (set-cursor! node 3)
              (type-keys! node "XY" r/flush)
              (is (= "abcXYdef" @state (.-value node)))
              (is (= 5 (.-selectionStart node) (.-selectionEnd node))))

            (testing "state equal to the typed text is never written to the node"
              (is (= [] @writes)))))))))

;;; on-change that changes the typed text: the workaround writes the rendered
;;; value and restores the cursor.

(u/deftest ^:dom on-change-rejects-key
  ;; If on-change keeps the state unchanged, the typed text stays in the
  ;; input: Reagent can't tell that apart from state that is updated later
  ;; (#676). The next new value is written.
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
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (set-cursor! node 1)
            (type-text! node "x")
            (r/flush)
            (is (= "12" @state))
            (is (= "1x2" (.-value node)) "rejected key stays")
            (swap! other inc)
            (r/flush)
            (is (= "1x2" (.-value node)) "re-render with the same value doesn't restore it")
            (is (= [] @writes))
            (reset! state "5")
            (r/flush)
            (is (= "5" (.-value node)) "new value is written")))))))

(u/deftest ^:dom on-change-restores-value
  ;; To reject a change, on-change can put the current value back into the
  ;; input itself.
  (let [state (r/atom "12")
        other (r/atom 0)
        c (fn []
            @other
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-matches #"\d*" v)
                                      (reset! state v)
                                      (set! (.. e -target -value) @state))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "x")
          (is (= "12" @state (.-value node)))
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "12" @state (.-value node)))
          (is (= 1 (.-selectionStart node) (.-selectionEnd node))
              "cursor stays where the key was typed")
          (swap! other inc)
          (r/flush)
          (is (= "12" (.-value node)))
          (let [writes (spy-writes! node)]
            (type-text! node "3")
            (r/flush)
            (is (= "132" @state (.-value node)))
            (is (= [] @writes) "state equal to the typed text isn't written")))))))

(u/deftest ^:dom on-change-restores-value-textarea
  ;; Same as on-change-restores-value, with a textarea.
  (let [state (r/atom "12")
        c (fn []
            [:textarea {:value @state
                        :on-change (fn [e]
                                     (let [v (.. e -target -value)]
                                       (if (re-matches #"\d*" v)
                                         (reset! state v)
                                         (set! (.. e -target -value) @state))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "12" @state (.-value node)))
          (is (= 1 (.-selectionStart node) (.-selectionEnd node))
              "cursor stays where the key was typed")
          (type-text! node "3")
          (r/flush)
          (is (= "132" @state (.-value node)))
          (is (= 2 (.-selectionStart node) (.-selectionEnd node))))))))

(u/deftest ^:dom on-change-reject-change
  ;; r/reject-change! puts the value before the change back into the input.
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-matches #"\d*" v)
                                      (reset! state v)
                                      (r/reject-change! e))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "12" @state (.-value node)))
          (is (= 1 (.-selectionStart node) (.-selectionEnd node))
              "cursor stays where the key was typed")
          (type-text! node "3")
          (r/flush)
          (is (= "132" @state (.-value node)))
          (is (= 2 (.-selectionStart node) (.-selectionEnd node))))))))

(u/deftest ^:dom reject-change-outside-on-change
  ;; Outside on-change there is no change to reject: nothing happens.
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "3")
          (let [w (d/track-warnings #(r/reject-change! #js {:target node}))]
            (is (= "123" @state (.-value node)))
            (when (d/dev?)
              (is (= 1 (count (:warn w)))))))))))

;;; Development-build warning for text that :value never caught up with

(defn- blur-and-check!
  "Blur node and run the diverged check scheduled by the blur right away.
  Returns a promise of the warnings it logged."
  [node]
  (binding [input/*diverged-check-delay* 0]
    (.blur node))
  (p/do
    (p/delay 0)
    (d/track-warnings r/flush)))

(u/deftest ^:dom diverged-warning-for-kept-state
  ;; on-change keeps the state unchanged: the typed text stays, and
  ;; development builds warn once after the input loses focus.
  (when (d/dev?)
    (let [state (r/atom "12")
          c (fn []
              [:input {:type "text"
                       :value @state
                       :on-change (fn [e]
                                    (let [v (.. e -target -value)]
                                      (when (re-matches #"\d*" v)
                                        (reset! state v))))}])]
      (u/async
        (with-focused-input [c]
          (fn [node]
            (type-text! node "x")
            (r/flush)
            (p/let [w (blur-and-check! node)]
              (is (= "12x" (.-value node)) "the warning doesn't write the value")
              (is (= 1 (count (:warn w))))
              (is (re-find #"reject-change!" (first (:warn w))))
              (.focus node)
              (p/let [w (blur-and-check! node)]
                (is (nil? (:warn w)) "warns only once")))))))))

(u/deftest ^:dom no-diverged-warning
  ;; No warning when on-change rejects with r/reject-change!, or when async
  ;; state has caught up by the time of the check.
  (when (d/dev?)
    (let [[state dispatch! process!] (async-state "")
          c (fn []
              [:input {:type "text"
                       :value @state
                       :on-change (fn [e]
                                    (let [v (.. e -target -value)]
                                      (if (re-find #"\d" v)
                                        (r/reject-change! e)
                                        (dispatch! v))))}])]
      (u/async
        (with-focused-input [c]
          (fn [node]
            (type-text! node "a")
            (type-text! node "1")
            (is (= "a" (.-value node)))
            (binding [input/*diverged-check-delay* 0]
              (.blur node))
            ;; the state update arrives before the check
            (process!)
            (p/let [w (p/do (p/delay 0) (d/track-warnings r/flush))]
              (is (= "a" @state (.-value node)))
              (is (nil? (:warn w))))))))))

;;; r/transform-change!

(u/deftest ^:dom on-change-transform-change
  ;; r/transform-change! writes the transformed value with the cursor at the
  ;; same distance from the end.
  (let [state (r/atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (string/upper-case (.. e -target -value))]
                                    (r/transform-change! e v)
                                    (reset! state v)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-keys! node "ab" r/flush)
          (is (= "AB" @state (.-value node)))
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "AXB" (.-value node)) "written during on-change")
          (is (= 2 (.-selectionStart node) (.-selectionEnd node)))
          (r/flush)
          (is (= "AXB" @state (.-value node))))))))

(u/deftest ^:dom on-change-transform-change-to-current-state
  ;; The transformed value equals the current state, so nothing is rendered:
  ;; r/transform-change! shows it anyway.
  (let [state (r/atom "12345")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (string/replace (.. e -target -value) "0" "")]
                                    (r/transform-change! e v)
                                    (reset! state v)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (set-cursor! node 2)
          (type-text! node "0")
          (r/flush)
          (is (= "12345" @state (.-value node)))
          (is (= 2 (.-selectionStart node) (.-selectionEnd node)))
          (type-text! node "9")
          (r/flush)
          (is (= "129345" @state (.-value node))))))))

(u/deftest ^:dom transform-change-outside-on-change
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [w (d/track-warnings #(r/transform-change! #js {:target node} "x"))]
            (is (= "12" @state (.-value node)))
            (when (d/dev?)
              (is (= 1 (count (:warn w)))))))))))

(u/deftest ^:dom on-change-transforms-value-unicode
  ;; Cursor position is counted in UTF-16 code units by both the Selection
  ;; API and `count`, characters outside the BMP (emoji) take two units.
  (let [state (r/atom "😀ab😀cd")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (string/upper-case (.. % -target -value)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          ;; after "😀ab"
          (set-cursor! node 4)
          (type-text! node "x")
          (r/flush)
          (is (= "😀ABX😀CD" @state (.-value node)))
          (is (= 5 (.-selectionStart node)))

          (type-text! node "😀")
          (r/flush)
          (is (= "😀ABX😀😀CD" @state (.-value node)))
          (is (= 7 (.-selectionStart node))))))))

(u/deftest ^:dom state-changed-from-outside
  (let [state (r/atom "foo")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "x")
          (r/flush)
          (is (= "foox" (.-value node)))
          ;; e.g. a reset button
          (reset! state "")
          (r/flush)
          (is (= "" (.-value node)))
          (type-text! node "a")
          (r/flush)
          (is (= "a" @state (.-value node))))))))

;;; Asynchronous on-change (#676, re-frame dispatch)
;;
;; The state is updated on a later tick than the change event. Reagent can
;; render between the keystroke and the state update, with a state that is
;; older than the text in the node. The real-timing version of these is
;; "fast typing (#676)" in e2e/inputs.spec.js.

(u/deftest ^:dom async-on-change-state-catches-up-before-render
  ;; Baseline: state is updated before every render.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-keys! node "abc" (fn [] (process!) (r/flush)))
            (is (= "abc" @state (.-value node)))
            (is (= [] @writes))))))))

(u/deftest ^:dom async-on-change-render-before-state-update
  ;; Render (animation frame) runs between the keystroke and the state
  ;; update. Reagent mustn't put the old state into the node, as the user can
  ;; type the next key before the state catches up: "a", render, "b" would
  ;; end up as "b".
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (r/flush)
            (is (= "a" (.-value node)) "typed key stays in the node")
            (type-text! node "b")
            (process!)
            (r/flush)
            (is (= "ab" @state (.-value node)))
            (is (= [] @writes))))))))

(u/deftest ^:dom async-on-change-render-with-lagging-state
  ;; The scenario from #676: state update for key n-1 triggers a render,
  ;; while key n is already in the node but not yet in the state. The render
  ;; mustn't write the text after key n-1 into the node, or key n+1 is
  ;; appended to that and key n is lost.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            ;; state = "a", node = "ab"
            (type-text! node "b")
            (r/flush)
            (type-text! node "c")
            (process!)
            (r/flush)
            (is (= "abc" @state (.-value node)) "no lost keys")
            (is (= [] @writes))))))))

(u/deftest ^:dom async-on-change-rerender-with-lagging-state
  ;; #676 (comment): something else re-renders the input (e.g. its parent,
  ;; when a background request finishes) after a key that isn't in the state
  ;; yet. The render has the value that was already rendered before the key,
  ;; which on-change no longer lists as pending, and mustn't be written.
  (let [[state dispatch! process!] (async-state "")
        other (r/atom 0)
        c (fn []
            @other
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            (r/flush)
            ;; state = "a", node = "ab"
            (type-text! node "b")
            (swap! other inc)
            (r/flush)
            (is (= "ab" (.-value node)) "typed key stays in the node")
            (type-text! node "c")
            (process!)
            (r/flush)
            (is (= "abc" @state (.-value node)) "no lost keys")
            (is (= [] @writes))))))))

(u/deftest ^:dom async-on-change-external-change-while-pending
  ;; Only a render that keeps the value unchanged is ignored while on-change
  ;; values are pending (see async-on-change-rerender-with-lagging-state). A
  ;; new value from elsewhere (e.g. a reset button) is written right away.
  (let [[state dispatch!] (async-state "ab")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "c")
            (reset! state "")
            (r/flush)
            (is (= "" (.-value node)))
            (is (= [""] @writes))))))))

(u/deftest ^:dom async-on-change-fast-typing
  ;; Same as above with more keys and a render after every key, state lags
  ;; one key behind.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])
        text "abcdefghij"]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (doseq [ch text]
            ;; previous key reaches the state, then new key is typed before
            ;; the render
            (process!)
            (type-text! node ch)
            (r/flush))
          (process!)
          (r/flush)
          (is (= text @state (.-value node))))))))

(u/deftest ^:dom async-on-change-rejects-key
  ;; As with sync on-change (on-change-rejects-key), a change that the state
  ;; never takes stays in the input, also when the input re-renders: it looks
  ;; the same as state that lags behind.
  (let [[state dispatch! process!] (async-state "ab" #(not (re-find #"\d" %)))
        other (r/atom 0)
        c (fn []
            @other
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "1")
            (process!)
            (swap! other inc)
            (r/flush)
            (p/do
              (p/delay 0)
              (r/flush)
              (is (= "ab" @state))
              (is (= "ab1" (.-value node)))
              (is (= [] @writes)))))))))

(u/deftest ^:dom async-on-change-restores-value
  ;; Async on-change that validates before dispatching and puts the last
  ;; accepted value back into the input. The restored value is newer than the
  ;; state: the lagging renders before it catches up mustn't be written, and
  ;; values typed after it still reach the input.
  (let [[state dispatch! process!] (async-state "")
        accepted (atom "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-find #"\d" v)
                                      (set! (.. e -target -value) @accepted)
                                      (do (reset! accepted v)
                                          (dispatch! v)))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            (type-text! node "b")
            (type-text! node "1")
            (is (= "ab" (.-value node)) "rejected key is removed")
            (is (= ["ab"] @writes) "only on-change wrote the node")
            ;; state = "a", lags behind "ab"
            (r/flush)
            (is (= "ab" (.-value node)) "lagging render isn't written")
            (process!)
            (r/flush)
            (is (= "ab" @state (.-value node)))
            (type-text! node "c")
            (r/flush)
            (process!)
            (r/flush)
            (is (= "abc" @state (.-value node)))
            (is (= ["ab"] @writes))
            (reset! state "")
            (r/flush)
            (is (= "" (.-value node)) "new value is written")))))))

(u/deftest ^:dom async-on-change-reject-change
  ;; r/reject-change! with async state: the value before the change is newer
  ;; than the state, and lagging renders don't overwrite it. After the app
  ;; sets a value, that is the value before the next change.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-find #"\d" v)
                                      (r/reject-change! e)
                                      (dispatch! v))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            (type-text! node "b")
            (type-text! node "1")
            (is (= "ab" (.-value node)) "rejected key is removed")
            ;; state = "a", lags behind "ab"
            (r/flush)
            (is (= "ab" (.-value node)) "lagging render isn't written")
            (process!)
            (r/flush)
            (is (= "ab" @state (.-value node)))
            (is (= ["ab"] @writes) "only reject-change! wrote the node")
            (reset! state "")
            (r/flush)
            (is (= "" (.-value node)))
            (type-text! node "2")
            (is (= "" (.-value node)) "value set by the app is restored")))))))

(u/deftest ^:dom async-on-change-pending-cleared-on-blur
  ;; Values the state never takes stay pending while the input has focus.
  ;; After it loses focus they are forgotten, so a new value from the app that
  ;; equals one of them is written instead of taken for a lagging render.
  (let [[state dispatch! process!] (async-state "" #(not (re-find #"\d" %)))
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "1")
          (type-text! node "2")
          (process!)
          (r/flush)
          (is (= "" @state))
          (is (= "12" (.-value node)))
          (.blur node)
          (r/flush)
          (reset! state "1")
          (r/flush)
          (is (= "1" (.-value node)) "new value from the app is written"))))))

(u/deftest ^:dom controlled-input-on-blur
  ;; Reagent wraps :on-blur of a controlled input; the wrapper calls the
  ;; :on-blur of the latest render.
  (let [state (r/atom "")
        label (r/atom :first)
        blurs (atom [])
        c (fn []
            (let [l @label]
              [:input {:type "text"
                       :value @state
                       :on-change #(reset! state (.. % -target -value))
                       :on-blur #(swap! blurs conj l)}]))]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (.blur node)
          (reset! label :second)
          (r/flush)
          (.focus node)
          (.blur node)
          (is (= [:first :second] @blurs)))))))

(u/deftest ^:dom async-on-change-transform-change
  ;; Async state with r/transform-change!: renders of transformed values that
  ;; lag behind the input aren't written over keys typed since (without it,
  ;; "A" isn't a reported value and would be written).
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (string/upper-case (.. e -target -value))]
                                    (r/transform-change! e v)
                                    (dispatch! v)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            (type-text! node "b")
            ;; state = "A", lags behind "AB"
            (r/flush)
            (is (= "AB" (.-value node)) "lagging transformed render isn't written")
            (type-text! node "c")
            (process!)
            (r/flush)
            (is (= "ABC" @state (.-value node)))
            (is (= ["A" "AB" "ABC"] @writes) "only transform-change! wrote the node")
            (reset! state "")
            (r/flush)
            (is (= "" (.-value node)) "new value is written")))))))

(u/deftest ^:dom async-on-change-transform
  ;; Async state can still transform the value, once the state has caught up
  ;; with the typed text the transformed value should be shown.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (string/upper-case (.. % -target -value)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "a")
          (r/flush)
          (type-text! node "b")
          (process!)
          (r/flush)
          (is (= "AB" @state (.-value node))))))))

;;; StrictMode (#688)
;;
;; In development builds React 18+ StrictMode unmounts and remounts the
;; component right after mounting (componentDidMount, componentWillUnmount,
;; componentDidMount). The workaround must still work after that.

(defn- strict
  "Test options for rendering in StrictMode. StrictMode has to be at the root:
  React doesn't remount components inside a StrictMode element that is
  mounted inside a non-strict tree."
  []
  (assoc u/*test-compiler* :strict? true :strict-mode? true))

(u/deftest ^:dom strict-mode-new-value-after-first-key
  ;; The input must still be live after StrictMode's remount: a new value is
  ;; written to the node.
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (.. % -target -value))}])]
    (u/async
      (with-focused-input [c] (strict)
        (fn [node]
          (type-text! node "3")
          (r/flush)
          (is (= "123" @state (.-value node)))
          (reset! state "")
          (r/flush)
          (is (= "" (.-value node)) "first new value after mount is written"))))))

(u/deftest ^:dom strict-mode-async-on-change-lagging-state
  ;; The first render after mount has state that lags behind the node.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c] (strict)
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "a")
            (process!)
            (type-text! node "b")
            (type-text! node "c")
            ;; state = "a", node = "abc"
            (r/flush)
            (is (= "abc" (.-value node)))
            ;; state update for "b" arrives, "c" is still on the way
            (reset! state "ab")
            (r/flush)
            (is (= "abc" (.-value node)))
            (type-text! node "d")
            (r/flush)
            (process!)
            (r/flush)
            (is (= "abcd" @state (.-value node)) "no lost keys")
            (is (= [] @writes))))))))

(u/deftest ^:dom strict-mode-restores-value-after-first-key
  ;; on-change puts the value back on the first key after StrictMode's
  ;; remount: the cursor is kept and later values are still written.
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-matches #"\d*" v)
                                      (reset! state v)
                                      (set! (.. e -target -value) @state))))}])]
    (u/async
      (with-focused-input [c] (strict)
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "12" @state (.-value node)))
          (is (= 1 (.-selectionStart node) (.-selectionEnd node)))
          (type-text! node "3")
          (r/flush)
          (is (= "132" @state (.-value node)))
          (reset! state "")
          (r/flush)
          (is (= "" (.-value node)) "new value is written"))))))

;;; A :value that isn't a string
;;
;; E.g. a parsed number. The DOM has strings, so values are compared as the
;; DOM would show them.

(u/deftest ^:dom async-on-change-number-value-lagging-state
  ;; The pending values are the typed strings: the rendered number 1 has to
  ;; be found among ["1" "12"], or the lagging render is taken for a new
  ;; value from the app and written over the newer text (lost keys).
  (let [state (r/atom nil)
        queue (atom [])
        process-one! (fn []
                       (when-some [v (first @queue)]
                         (swap! queue subvec 1)
                         (reset! state v)))
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (swap! queue conj (js/parseInt (.. e -target -value) 10)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "1")
            (type-text! node "2")
            ;; The update for "1" lands after "2" was typed.
            (process-one!)
            (r/flush)
            (is (= "12" (.-value node)) "lagging 1 isn't written over 12")
            (type-text! node "3")
            (process-one!)
            (r/flush)
            (process-one!)
            (r/flush)
            (is (= 123 @state))
            (is (= "123" (.-value node)) "no lost keys")
            (is (= [] @writes) "nothing written")))))))

(u/deftest ^:dom sync-number-value-no-writes
  ;; The rendered number equals the DOM string: nothing to write.
  (let [state (r/atom nil)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (reset! state (js/parseInt (.. e -target -value) 10)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-text! node "1")
            (r/flush)
            (type-text! node "2")
            (r/flush)
            (is (= 12 @state))
            (is (= "12" (.-value node)))
            (is (= [] @writes) "state equal to the typed text isn't written")))))))

(u/deftest ^:dom number-value-typed-text-differs
  ;; Typed text that parses to the number the state already has ("1." for 1)
  ;; stays, with sync and lagging state: the render of 1 is the state
  ;; catching up with the typed "1", not a new value. Text that parses to
  ;; another number ("01" after "0") is replaced with it, as before.
  (letfn [(run [sync?]
            (let [[state dispatch! process!] (async-state nil)
                  c (fn []
                      [:input {:type "text"
                               :value @state
                               :on-change (fn [e]
                                            (dispatch! (js/parseFloat (.. e -target -value)))
                                            (when sync?
                                              (process!)))}])]
              (with-focused-input [c]
                (fn [node]
                  (let [writes (spy-writes! node)]
                    (type-text! node "1")
                    (when sync? (r/flush))
                    (type-text! node ".")
                    (process!)
                    (r/flush)
                    (is (= 1 @state))
                    (is (= "1." (.-value node)) "the typed point stays")
                    (type-text! node "5")
                    (process!)
                    (r/flush)
                    (is (= 1.5 @state))
                    (is (= "1.5" (.-value node)))
                    (is (= [] @writes) "nothing written")
                    (.setSelectionRange node 0 3)
                    (type-text! node "0")
                    (process!)
                    (r/flush)
                    (type-text! node "1")
                    (process!)
                    (r/flush)
                    (is (= 1 @state))
                    (is (= "1" (.-value node)) "01 is replaced with the new value 1")
                    (is (= ["1"] (map str @writes))))))))]
    (u/async
      (p/do (run true)
            (run false)))))

(u/deftest ^:dom number-value-new-value-keeps-cursor
  ;; A new value from the app is written, and the cursor keeps its distance
  ;; from the end, like with a string value.
  (let [state (r/atom 1234)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (reset! state (js/parseInt (.. e -target -value) 10)))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (is (= "1234" (.-value node)))
          (set-cursor! node 2)
          (reset! state 91234)
          (r/flush)
          (is (= "91234" (.-value node)))
          (is (= 3 (.-selectionStart node)) "cursor keeps its distance from the end")
          (reset! state nil)
          (r/flush)
          (is (= "" (.-value node)) "nil is the empty string"))))))

(u/deftest ^:dom number-value-reject-change
  (let [state (r/atom 12)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (if (re-matches #"\d*" v)
                                      (reset! state (js/parseInt v 10))
                                      (r/reject-change! e))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (r/flush)
          (is (= 12 @state))
          (is (= "12" (.-value node)) "rejected")
          (is (= 1 (.-selectionStart node)))
          (type-text! node "3")
          (r/flush)
          (is (= 132 @state))
          (is (= "132" (.-value node))))))))

(defn- type-then-clear!
  "With state that lags behind: the user types a value that ends in \"\" (a
  Backspace over all text), then \"hi\", and the app clears the state after
  the queued updates (e.g. an Enter handler). With rendered-x?, \"x\" was
  rendered before, so the clear renders a new value; otherwise the clear
  renders the same value as the last render."
  [node state process! rendered-x?]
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
  (r/flush))

(u/deftest ^:dom async-on-change-clear-to-earlier-typed-value
  ;; KNOWN LIMIT (asserts the bad behavior): while the state lags behind, a
  ;; new value from the app that equals a value typed earlier looks like the
  ;; state catching up, so it isn't written: it can't be told apart from a
  ;; lagging render of the earlier "": Reagent sees the same values.
  (letfn [(run [rendered-x?]
            (let [[state dispatch! process!] (async-state "")
                  c (fn []
                      [:input {:type "text"
                               :value @state
                               :on-change #(dispatch! (.. % -target -value))}])]
              (with-focused-input [c]
                (fn [node]
                  (type-then-clear! node state process! rendered-x?)
                  (is (= "" @state))
                  (is (= "hi" (.-value node)) "the clear isn't written")))))]
    (u/async
      (p/do (run false)
            (run true)))))
