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

(defn- change-check!
  "Let the check that restores the rendered value after a change run: it is
  scheduled after on-change to run after the next render."
  []
  (r/flush))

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

            (p/do
              (change-check!)
              (testing "state equal to the typed text is never written to the node"
                (is (= [] @writes))))))))))

;;; on-change that changes the typed text: the workaround writes the rendered
;;; value and restores the cursor.

(u/deftest ^:dom on-change-rejects-key
  ;; Documented behavior: if on-change doesn't update the state, the input
  ;; goes back to the rendered value.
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
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "1x2" (.-value node)))
          (change-check!)
          (is (= "12" @state (.-value node)) "restored after the next render")
          (is (= 1 (.-selectionStart node)) "cursor stays where the key was typed")

          (type-text! node "3")
          (change-check!)
          (is (= "132" @state (.-value node)))
          (is (= 2 (.-selectionStart node))))))))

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
;;
;; Known limit (#676): the check after a change runs after the next render,
;; and takes a state that hasn't caught up yet for a rejected change: it
;; writes the older value into the node, and a key typed before the state
;; update is lost. Inputs work when the state is updated before the next
;; render.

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
  ;; Known limit (#676): a render (animation frame) between the keystroke
  ;; and the state update reverts the node to the older state.
  (let [[state dispatch! process!] (async-state "")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(dispatch! (.. % -target -value))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (type-text! node "a")
          (r/flush)
          (is (= "" (.-value node)) "typed key is reverted")
          (type-text! node "b")
          (process!)
          (r/flush)
          (is (= "b" @state (.-value node)) "the first key is lost"))))))

(u/deftest ^:dom async-on-change-external-change-while-pending
  ;; A new value from elsewhere (e.g. a reset button) is written right away.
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

(u/deftest ^:dom strict-mode-rejects-first-key
  (let [state (r/atom "12")
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state v))))}])]
    (u/async
      (with-focused-input [c] (strict)
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (is (= "1x2" (.-value node)))
          (p/do
            (change-check!)
            (is (= "12" @state (.-value node)) "first key after mount is reverted")
            (is (= 1 (.-selectionStart node)))))))))

;;; A :value that isn't a string
;;
;; E.g. a parsed number. The DOM has strings, so values are compared as the
;; DOM would show them.

(u/deftest ^:dom sync-number-value-no-writes
  ;; The rendered number equals the typed text: nothing to write.
  (let [state (r/atom nil)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (js/parseInt (.. % -target -value) 10))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (let [writes (spy-writes! node)]
            (type-keys! node "12" r/flush)
            (p/do
              (change-check!)
              (is (= 12 @state))
              (is (= "12" (.-value node)))
              (is (= [] @writes) "state equal to the typed text isn't written"))))))))

(u/deftest ^:dom number-value-new-value-keeps-cursor
  ;; A new value from the app is written, and the cursor keeps its distance
  ;; from the end, like with a string value.
  (let [state (r/atom 1234)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change #(reset! state (js/parseInt (.. % -target -value) 10))}])]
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

(u/deftest ^:dom number-value-rejects-key
  ;; on-change keeps the state unchanged: the rendered number is restored,
  ;; with the cursor where the key was typed, like with a string value.
  (let [state (r/atom 12)
        c (fn []
            [:input {:type "text"
                     :value @state
                     :on-change (fn [e]
                                  (let [v (.. e -target -value)]
                                    (when (re-matches #"\d*" v)
                                      (reset! state (js/parseInt v 10)))))}])]
    (u/async
      (with-focused-input [c]
        (fn [node]
          (set-cursor! node 1)
          (type-text! node "x")
          (p/do
            (change-check!)
            (is (= 12 @state))
            (is (= "12" (.-value node)) "restored")
            (is (= 1 (.-selectionStart node)) "cursor stays where the key was typed")
            (type-text! node "3")
            (change-check!)
            (is (= 132 @state))
            (is (= "132" (.-value node)))))))))
