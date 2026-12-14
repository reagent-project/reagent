(ns reagent.impl.input
  (:require [reagent.impl.component :as comp]
            [reagent.impl.batching :as batch]
            [reagent.impl.protocols :as p]
            [reagent.debug :refer-macros [dev? warn]]))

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

(def ^:dynamic *change*
  "While a controlled input's on-change runs: a JS object with the input node
  and its value before the change, for reject-change!."
  nil)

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
                    (has-selection-api? (.-type node))
                    (string? rendered-value)
                    (string? dom-value)))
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
    ;; Writing it would lose them.
    (when-not (and (some? (.-cljsPendingValues this))
                   (= rendered-value committed-value))
      (input-component-set-value this))))

;;; Settled hook (experimental)
;;
;; Opt-in revert of changes that :on-change rejects by keeping the state
;; unchanged, for apps written for the old revert (e.g. re-com's
;; :validation-regex, re-frame event handlers that validate). Reagent can't
;; tell a rejected change from state that is updated later, so it only
;; reverts once the app says its pending state updates have landed: the app
;; (or a library like re-frame) installs a function with
;; reagent.core/set-input-settled-fn!. Reagent calls (f done), and f calls
;; done once the app's queued updates have been applied. If f calls done
;; right away (synchronously), nothing is pending.
;;
;; After a change, the check waits for a flush that leaves Reagent's queues
;; empty (reactions and renders of the updates so far are done), then asks f.
;; If f calls done right away, Reagent's queues and the app's are both empty
;; now, so the rendered value is final: the check writes it if the input shows
;; something else. If f calls done later, the same holds if Reagent has
;; nothing queued at that moment (the updates changed nothing it renders, as
;; for a rejected change); otherwise the check starts over: the app's updates
;; queued more reactions and renders. So the revert happens at a moment
;; when everything the app reported is applied, never while an update the app
;; knows about is pending. Updates the app doesn't report (e.g. a setTimeout
;; in :on-change) can still be reverted too early, like the old revert.
;;
;; One check per input is in flight at a time. A newer change doesn't need a
;; check of its own: the check ends at a moment when all changes so far are
;; settled.

(defonce ^:private settled-fn nil)

;; Incremented when settled-fn changes. A check belongs to the settled-fn it
;; was started for: if that one is replaced (e.g. reagent.re-frame/uninstall!
;; drops the done callbacks it holds), the check is abandoned, and the next
;; change starts a new one.
(defonce ^:private settled-gen 0)

(defn set-settled-fn! [f]
  (set! settled-fn f)
  (set! settled-gen (inc settled-gen)))

(defn get-settled-fn [] settled-fn)

(defn- settle-check-pending?
  "A check of the current settled-fn is in flight for this input."
  [^clj this]
  (== settled-gen (.-cljsSettleCheck this)))

(defn- revert-if-diverged
  "Write the rendered value if the input shows something else. Changes
  rejected or transformed with reject-change! or transform-change! already
  match it."
  [^clj this]
  (when (.-cljsInputLive this)
    (set! (.-cljsPendingValues this) nil)
    (input-component-set-value this)))

(declare check-settled)

(defn- end-settle-check [^clj this]
  (set! (.-cljsSettleCheck this) nil))

(defn- ask-settled [^clj this gen]
  (cond
    ;; Abandoned: settled-fn was replaced since the check started.
    (not (== gen settled-gen)) nil

    (or (nil? settled-fn) (not (.-cljsInputLive this)))
    (end-settle-check this)

    :else
    ;; JS object: done may be called synchronously (settled now) or later
    ;; (start over), and only once.
    (let [state #js {:sync true :called false}]
      (settled-fn (fn done []
                    (when-not (.-called state)
                      (set! (.-called state) true)
                      (when (and (not (.-sync state))
                                 (== gen settled-gen))
                        ;; Settled now. If Reagent has nothing queued (the
                        ;; updates changed nothing it renders, e.g. a
                        ;; rejected change), the rendered value is final;
                        ;; otherwise flush and ask again.
                        (if (batch/idle?)
                          (do (end-settle-check this)
                              (revert-if-diverged this))
                          (check-settled this gen))))))
      (set! (.-sync state) false)
      (when (.-called state)
        (end-settle-check this)
        (revert-if-diverged this)))))

(defn- check-settled [^clj this gen]
  (batch/do-when-idle #(ask-settled this gen)))

(defn- schedule-settled-check [^clj this]
  (when-not (settle-check-pending? this)
    (set! (.-cljsSettleCheck this) settled-gen)
    (check-settled this settled-gen)))

(defn input-handle-change [^clj this on-change e]
  ;; The DOM is the truth while the user types: the typed value is only
  ;; replaced when the input renders a new value that on-change didn't report.
  ;; If on-change keeps the state unchanged (rejects the change), the typed
  ;; text stays: Reagent can't tell that apart from state that is updated
  ;; later (e.g. re-frame dispatch while the event queue is busy), and
  ;; restoring the rendered value then would lose keys (#676). To reject or
  ;; transform a change, on-change calls reject-change! or transform-change!,
  ;; or sets the node's value itself.
  (let [node (.-target e)
        v (.-value node)
        previous (.-cljsDOMValue this)
        cursor (when (has-selection-api? (.-type node))
                 (.-selectionStart node))]
    (set! (.-cljsDOMValue this) v)
    (when (nil? (.-cljsPendingValues this))
      (set! (.-cljsPendingValues this) #js []))
    (.push (.-cljsPendingValues this) v)
    (try
      ;; Properties set with set!, not a #js literal: its quoted keys would
      ;; not match the renamed property names under advanced compilation.
      (binding [*change* (let [c #js {}]
                           (set! (.-node c) node)
                           (set! (.-previous c) previous)
                           c)]
        (on-change e))
      (finally
        ;; Also if on-change throws: it may have written the node first.
        (let [nv (.-value node)]
          (when-not (identical? nv v)
            ;; on-change wrote the node: that's the text in the DOM now, and
            ;; what on-change reported instead of the typed value. A later
            ;; render of it (e.g. transformed async state) is the state
            ;; catching up, not a new value.
            (set! (.-cljsDOMValue this) nv)
            (when-some [pending (.-cljsPendingValues this)]
              (if (= nv (.-cljsRenderedValue this))
                ;; The state already has it (e.g. a rejected change with sync
                ;; state). nil means nothing is pending, see
                ;; input-component-did-update.
                (set! (.-cljsPendingValues this) nil)
                (aset pending (dec (.-length pending)) nv)))
            ;; Writing the value moved the cursor to the end. Keep its
            ;; distance from the end instead, like input-node-set-value,
            ;; unless on-change moved the cursor itself. A cursor that
            ;; on-change put at the end looks the same as the browser's
            ;; jump, so it is moved too (documented).
            (when (and (some? cursor)
                       (== (count nv) (.-selectionStart node) (.-selectionEnd node)))
              (set-cursor-from-end! node nv (- (count v) cursor))))
          (when (some? settled-fn)
            (schedule-settled-check this)))))))

(defn- change-node
  "The input node of the change on-change is handling, if e is its event.
  Otherwise warns, naming f."
  [e f]
  (let [c *change*
        node (.-target e)]
    (if (and (some? c) (identical? node (.-node c)))
      node
      (do (warn f " was called outside the :on-change of a controlled :input "
                "or :textarea (one with :value and :on-change). It does "
                "nothing.")
          nil))))

(defn transform-change!
  "Write v into the input as the result of the change being handled.
  input-handle-change then treats it as a value on-change wrote, and as the
  value on-change reported."
  [e v]
  (when-some [node (change-node e "transform-change!")]
    (set! (.-value node) v)))

(defn reject-change!
  "Put the value the input had before the change being handled back into the
  input, like transform-change! with that value."
  [e]
  (when-some [node (change-node e "reject-change!")]
    (let [^js c *change*]
      (set! (.-value node) (.-previous c)))))

(def ^:dynamic *diverged-check-delay*
  "Milliseconds after an input loses focus before the development-build check
  for text that its :value never caught up with."
  1000)

(defn- check-diverged
  "Development builds: warn once per input if, some time after it lost focus,
  it still shows text that its :value doesn't have. That's usually an
  on-change that rejects or transforms a change by keeping the state
  unchanged, which Reagent no longer reverts (#676). Only warns, never writes
  the value: a slow state update would look the same."
  [^clj this]
  (js/setTimeout
   (fn []
     (batch/do-after-render
      (fn []
        (let [node (.-inputEl this)]
          (when (and (.-cljsInputLive this)
                     (some? node)
                     (not (.-cljsDivergedWarned this))
                     ;; With a settled hook, a check that will revert the
                     ;; text is still waiting for the app's updates.
                     (not (settle-check-pending? this))
                     (not (identical? node (get-true-active-element)))
                     (not= (.-value node) (str (.-cljsRenderedValue this))))
            (set! (.-cljsDivergedWarned this) true)
            (warn "A controlled " (.toLowerCase (.-tagName node))
                  (when-some [id (not-empty (or (not-empty (.-id node)) (.-name node)))]
                    (str " (" id ")"))
                  " shows " (pr-str (.-value node)) " but its :value is "
                  (pr-str (.-cljsRenderedValue this)) ". Reagent doesn't put "
                  "the :value back when :on-change keeps the state unchanged. "
                  "To reject a change, call reagent.core/reject-change! in "
                  ":on-change. For code written for the old revert (e.g. "
                  "re-com's :validation-regex), see "
                  "reagent.core/set-input-settled-fn!. (Development builds "
                  "only; it can also be state that is updated slowly.)"))))))
   *diverged-check-delay*))

(defn- input-handle-blur
  "Forget the pending on-change values once the input has lost focus. Values
  that the state never takes (e.g. a change on-change rejected by keeping the
  state unchanged) would otherwise stay pending, and a later new value from
  the app that equals one of them would be taken for a lagging render and not
  written. Done after the next render, so that a render of the last typed
  value is still recognized; a render of an older value after that is
  written, and the later renders catch up. Skipped if the input has focus
  again by then."
  [^clj this]
  (batch/do-after-render
   (fn []
     (when-not (identical? (.-inputEl this) (get-true-active-element))
       (set! (.-cljsPendingValues this) nil))))
  (when (dev?)
    (check-diverged this)))

(defn input-render-setup
  [^clj this ^js jsprops]
  ;; Don't rely on React for updating "controlled inputs", since it
  ;; doesn't play well with async rendering (misses keystrokes).
  (when (and (some? jsprops)
             (.hasOwnProperty jsprops "onChange")
             (.hasOwnProperty jsprops "value"))
    (let [v (.-value jsprops)
          value (if (nil? v) "" v)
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
      (set! (.-defaultValue jsprops) value)
      (set! (.-onChange jsprops) #(input-handle-change this on-change %))
      ;; One wrapper per input, not a new fn each render: the latest
      ;; :on-blur is read from the instance.
      (set! (.-cljsOnBlur this) (.-onBlur jsprops))
      (when-not (.-reagentBlurFn this)
        (set! (.-reagentBlurFn this)
              (fn [e]
                (input-handle-blur this)
                (let [on-blur (.-cljsOnBlur this)]
                  (when (fn? on-blur)
                    (on-blur e))))))
      (set! (.-onBlur jsprops) (.-reagentBlurFn this))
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
