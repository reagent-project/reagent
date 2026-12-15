(ns reagent.impl.input
  (:require [reagent.impl.component :as comp]
            [reagent.impl.batching :as batch]
            [reagent.impl.protocols :as p]))

;; <input type="??" >
;; The properites 'selectionStart' and 'selectionEnd' only exist on some inputs
;; See: https://html.spec.whatwg.org/multipage/forms.html#do-not-apply
(def these-inputs-have-selection-api #{"text" "textarea" "password" "search"
                                       "tel" "url"})

(defn ^boolean has-selection-api?
  [input-type]
  (contains? these-inputs-have-selection-api input-type))

(declare input-component-set-value)

(def ^:dynamic *force-set-dom-value* false)

(defn get-true-active-element []
  ;; For controlled inputs `input-node-set-value` tries to do some heurestics to
  ;; preserve the cursor position. But before doing so, it tries to find the active
  ;; element in the document.
  ;;
  ;; Unfortunately, if an input element is inside a shadow dom, the
  ;; activeElement points to the shadow root instead of the input element. This
  ;; messes up the cursor perservation logic.
  ;;
  ;; But the saving grace here is that active input element can still be found
  ;; by querying for the `.activeElement`` on the shadow-root.
  (loop [active-element (.-activeElement js/document)]
    (if-let [shadow-root (.-shadowRoot active-element)]
      (recur (.-activeElement shadow-root))
      active-element)))

(defn- set-cursor-from-end!
  "Put the cursor offset characters from the end of value, the node's new
  value. A negative position ends up at the end of the text: the setters
  take an unsigned long and clamp it to the length."
  [node value offset]
  (let [pos (- (count value) offset)]
    (set! (.-selectionStart node) pos)
    (set! (.-selectionEnd node) pos)
    ;; With the cursor at the end of a text that overflows the input, Chrome
    ;; scrolls only until the caret position is inside, cutting off the caret
    ;; and part of the last character (#595). Scroll to the end, as typing
    ;; does natively. The setter clamps to the scroll range, which includes
    ;; padding. In right-to-left text the end is on the left, where
    ;; scrollLeft is negative.
    (when (and (== (.-selectionStart node) (.. node -value -length))
               (> (.-scrollWidth node) (.-clientWidth node)))
      (set! (.-scrollLeft node)
            (if (= "rtl" (.-direction (js/getComputedStyle node)))
              (- (.-scrollWidth node))
              (.-scrollWidth node))))))

(defn input-node-set-value
  [node rendered-value dom-value ^clj component {:keys [on-write]}]
  (if (or (not (and (identical? node (get-true-active-element))
                    (has-selection-api? (.-type node))))
          *force-set-dom-value*)
    ;; just set the value, no need to worry about a cursor
    (do
      (set! (.-cljsDOMValue component) rendered-value)
      (set! (.-value node) rendered-value)
      (when (fn? on-write)
        (on-write rendered-value)))

    ;; Setting "value" (below) moves the cursor position to the
    ;; end which gives the user a jarring experience.
    ;;
    ;; But repositioning the cursor within the text, turns out to
    ;; be quite a challenge because changes in the text can be
    ;; triggered by various events like:
    ;; - a validation function rejecting a user inputted char
    ;; - the user enters a lower case char, but is transformed to
    ;;   upper.
    ;; - the user selects multiple chars and deletes text
    ;; - the user pastes in multiple chars, and some of them are
    ;;   rejected by a validator.
    ;; - the user selects multiple chars and then types in a
    ;;   single new char to repalce them all.
    ;; Coming up with a sane cursor repositioning strategy hasn't
    ;; been easy ALTHOUGH in the end, it kinda fell out nicely,
    ;; and it appears to sanely handle all the cases we could
    ;; think of.
    ;; So this is just a warning. The code below is simple
    ;; enough, but if you are tempted to change it, be aware of
    ;; all the scenarios you have handle.
    (let [node-value (.-value node)]
      (if (not= node-value dom-value)
        ;; IE has not notified us of the change yet, so check again later.
        ;; Issue #566: Also setup force flag, so that cljsDOMValue will be set
        ;; to dom elements current value, even if the input is activeElement.
        ;; This fixes cases where input is focused from the code, before React
        ;; render is called and input-component-set-value and
        ;; input-node-set-value would be called infinitely.
        (batch/do-after-render #(binding [*force-set-dom-value* true]
                                  (input-component-set-value component)))
        (let [existing-offset-from-end (- (count node-value)
                                          (.-selectionStart node))]
          (set! (.-cljsDOMValue component) rendered-value)
          (set! (.-value node) rendered-value)
          (when (fn? on-write)
            (on-write rendered-value))
          (set-cursor-from-end! node rendered-value existing-offset-from-end))))))

(defn input-component-set-value [^clj this]
  (when (.-cljsInputLive this)
    (let [rendered-value (.-cljsRenderedValue this)
          dom-value (.-cljsDOMValue this)
          ;; Default to the root node within this component
          node (.-inputEl this)]
      (if (= rendered-value dom-value)
        ;; State has caught up with the DOM.
        (set! (.-cljsPendingValues this) nil)
        (let [pending (.-cljsPendingValues this)
              i (if (some? pending) (.indexOf pending rendered-value) -1)]
          (if (>= i 0)
            ;; The rendered value is one that on-change already reported, but
            ;; the user has typed more since: the state lags behind the DOM,
            ;; e.g. because on-change updates the state on a later tick (like
            ;; re-frame dispatch). Writing it would lose the newer input, so
            ;; only forget the values up to it.
            (.splice pending 0 (inc i))
            (do (set! (.-cljsPendingValues this) nil)
                (input-node-set-value node rendered-value dom-value this {}))))))))

(defn input-component-did-update [^clj this]
  (let [rendered-value (.-cljsRenderedValue this)
        committed-value (.-cljsCommittedValue this)]
    (set! (.-cljsCommittedValue this) rendered-value)
    ;; A render that didn't change the value (e.g. a parent re-rendered) while
    ;; on-change values are pending carries state that lags behind the DOM:
    ;; its value was rendered before the user typed the pending values.
    ;; Writing it would lose them. A rejected change is still reverted by the
    ;; check scheduled in input-handle-change.
    (when-not (and (some? (.-cljsPendingValues this))
                   (= rendered-value committed-value))
      (input-component-set-value this))))

(defn input-handle-change [^clj this on-change e]
  (let [v (-> e .-target .-value)]
    (set! (.-cljsDOMValue this) v)
    (when (nil? (.-cljsPendingValues this))
      (set! (.-cljsPendingValues this) #js []))
    (.push (.-cljsPendingValues this) v))
  (try
    (on-change e)
    (finally
      ;; Make sure the DOM is updated even if the input isn't re-rendered,
      ;; in case on-change wants to keep the value unchanged.
      ;; Check after a macrotask, scheduled after on-change, so that state
      ;; updated on a later tick (setTimeout, re-frame dispatch) is rendered
      ;; first. Only the check of the latest change runs, so it isn't done
      ;; before the state for that change had a chance to update.
      (let [n (inc (or (.-cljsChangeCount this) 0))]
        (set! (.-cljsChangeCount this) n)
        (js/setTimeout (fn []
                         (batch/do-after-render
                          (fn []
                            (when (== n (.-cljsChangeCount this))
                              (input-component-set-value this)))))
                       0)))))

(defn input-render-setup
  [^clj this ^js jsprops]
  ;; Don't rely on React for updating "controlled inputs", since it
  ;; doesn't play well with async rendering (misses keystrokes).
  (when (and (some? jsprops)
             (.hasOwnProperty jsprops "onChange")
             (.hasOwnProperty jsprops "value"))
    (let [v (.-value jsprops)
          ;; The value as the DOM has it, i.e. what React would write to the
          ;; node for it: the typed values it is compared with are strings,
          ;; and a :value doesn't need to be one (e.g. a parsed number).
          value (cond
                  (string? v) v
                  (nil? v) ""
                  :else (str v))
          on-change (.-onChange jsprops)
          original-ref-fn (.-ref jsprops)]
      (when-not (.-cljsInputLive this)
        ;; set initial value
        (set! (.-cljsInputLive this) true)
        (set! (.-cljsDOMValue this) value)
        (set! (.-cljsCommittedValue this) value))
      (when-not (.-reagentRefFn this)
        (set! (.-reagentRefFn this)
              (cond
                ;; ref fn
                (fn? original-ref-fn)
                (fn [el]
                  (set! (.-inputEl this) el)
                  (original-ref-fn el))

                ;; react/createRef object
                (and original-ref-fn (.hasOwnProperty original-ref-fn "current"))
                (fn [el]
                  (set! (.-inputEl this) el)
                  (set! (.-current original-ref-fn) el))

                :else
                (fn [el]
                  (set! (.-inputEl this) el)))))
      (set! (.-cljsRenderedValue this) value)
      (js-delete jsprops "value")
      ;; React converts the initial value itself.
      (set! (.-defaultValue jsprops) (if (nil? v) "" v))
      (set! (.-onChange jsprops) #(input-handle-change this on-change %))
      (set! (.-ref jsprops) (.-reagentRefFn this)))))

(defn input-mount [^clj this]
  ;; React 18+ StrictMode unmounts and remounts the component right after
  ;; mounting it, without rendering in between (#688). Mark the input live
  ;; again, without resetting the DOM value like the first render does: the
  ;; user may have typed already. The ref fn is only set up for controlled
  ;; inputs.
  (when (some? (.-reagentRefFn this))
    (set! (.-cljsInputLive this) true)))

(defn input-unmount [^clj this]
  (set! (.-cljsInputLive this) nil))

(defn ^boolean input-component? [x]
  (case x
    ("input" "textarea") true
    false))

(def input-spec
  {:display-name "ReagentInput"
   :component-did-mount input-mount
   :component-did-update input-component-did-update
   :component-will-unmount input-unmount
   :reagent-render
   (fn [argv component jsprops first-child compiler]
     (let [this comp/*current-component*]
       (input-render-setup this jsprops)
       (p/make-element compiler argv component jsprops first-child)))})
