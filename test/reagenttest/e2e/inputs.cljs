(ns reagenttest.e2e.inputs
  "Test page for the Playwright specs in e2e/. Each scenario renders one
  labelled controlled input with a data-testid, and a <pre> showing the
  current state (data-testid \"<id>-state\"). The :note and :known-issue
  texts are for trying the inputs by hand; the specs don't read them."
  (:require ["react" :as react]
            [clojure.string :as str]
            [re-com.input-text :as re-com]
            [re-frame.core :as rf]
            [reagent.core :as r]
            [reagent.dom.client :as rdomc]
            [reagent.re-frame :as settled]))

(defonce state (r/atom {}))

;; Inputs with :rerender? deref tick, so they re-render on every animation
;; frame while one of them is focused, like a parent that re-renders when a
;; background request finishes. The ticker only runs while such an input has
;; focus, so it doesn't affect the timing of the other scenarios.
(defonce tick (r/atom 0))

(defonce ^:private ticker (atom nil))

(defn- start-ticker! []
  (when-not @ticker
    (letfn [(step []
              (swap! tick inc)
              (reset! ticker (js/requestAnimationFrame step)))]
      (step))))

(defn- stop-ticker! []
  (when-some [id @ticker]
    (js/cancelAnimationFrame id)
    (reset! ticker nil)))

(defn- later
  "Run f on a later tick, like re-frame dispatch does, or after delay ms,
  like a re-frame event queue that is busy for longer than a frame."
  [f delay]
  (js/setTimeout f (or delay 0)))

(defn- js-text-field
  "Like a text field from a JS component library: a React component that
  renders input-component itself, so Reagent's controlled input workaround
  isn't applied to it, unless input-component is Reagent's :input (like
  Material UI's inputComponent option)."
  [input-component]
  (r/adapt-react-class (fn [props] (react/createElement input-component props))))

(defn controlled-input
  [{:keys [id tag type transform async? delay rerender? style accept? restore?
           reject-change? transform-change? skip-composing? note known-issue]
    :or {tag :input transform identity accept? (constantly true)}}]
  (when rerender? @tick)
  (let [v (get @state id "")
        update! (fn [x] (when (accept? x) (swap! state assoc id (transform x))))
        store! (fn [x] (swap! state assoc id x))]
    [:div {:style {:margin "12px 0"}}
     [:label {:for id :style {:display "inline-block" :width 160}} id]
     [tag {:id id
           :data-testid id
           :type type
           :style style
           :value v
           :on-focus (when rerender? start-ticker!)
           :on-blur (when rerender? stop-ticker!)
           :on-change (fn [e]
                        (let [x (.. e -target -value)]
                          (cond
                            ;; Changing the text of an IME composition
                            ;; breaks it: store it as typed, the next change
                            ;; after the composition transforms it.
                            (and skip-composing? (.. e -nativeEvent -isComposing))
                            (if async? (later #(store! x) delay) (store! x))
                            (and reject-change? (not (accept? x)))
                            (r/reject-change! e)
                            transform-change?
                            (let [t (transform x)]
                              (r/transform-change! e t)
                              (if async?
                                (later #(update! t) delay)
                                (update! t)))
                            async? (later #(update! x) delay)
                            (and restore? (not (accept? x)))
                            ;; Reject by putting the current value back into
                            ;; the input. Not v: the state can be newer than
                            ;; the last render.
                            (set! (.. e -target -value) (get @state id ""))
                            :else (update! x))))}]
     [:pre {:data-testid (str id "-state") :style {:display "inline" :margin-left 8}}
      v]
     [:div {:style {:margin-left 160 :font-size "0.85em" :color "#555"}}
      note]
     (when known-issue
       [:div {:style {:margin-left 160 :font-size "0.85em" :color "#a40"}}
        [:strong "Known issue: "] known-issue])]))

;;; Inputs with re-frame state. With ?settled in the URL, the page calls
;;; reagent.re-frame/install!, which installs the settled hook.
;;;
;;; The scenarios that reject or transform in the event handler, or in
;;; re-com's way (not updating the rendered state), show what old apps do.
;;; They are not the recommended way: reject or transform in :on-change with
;;; r/reject-change! / r/transform-change! (as reject-change-async and
;;; upper-transform-change-async do), which works with async state, without
;;; the hook and without losing keys.

(def settled?
  (and (exists? js/location)
       (.has (js/URLSearchParams. (.-search js/location)) "settled")))

(rf/reg-sub ::value (fn [db [_ id]] (get-in db [::values id] "")))

(defn- busy! [ms]
  (let [end (+ (js/performance.now) ms)]
    (while (< (js/performance.now) end))))

(rf/reg-event-fx
 ::set
 ;; Handlers take busy-ms each and the db is updated after hops more trips
 ;; through the event queue: a busy queue. Values with digits are rejected
 ;; by leaving the db unchanged if reject-digits?.
 ;; With upper?, the handler stores the value upper-cased (a transform in
 ;; the event handler).
 (fn [{:keys [db]} [_ id v {:keys [hops busy-ms reject-digits? upper?] :as opts}]]
   (when busy-ms (busy! busy-ms))
   (cond
     (pos? (or hops 0))
     {:fx [[:dispatch [::set id v (assoc opts :hops (dec hops))]]]}
     (and reject-digits? (re-find #"[0-9]" v)) {}
     :else {:db (assoc-in db [::values id] (if upper? (str/upper-case v) v))})))

(def ^:private not-recommended
  (str " Not recommended: reject or transform in on-change with "
       "r/reject-change! / r/transform-change! instead."))

(defn rf-input [{:keys [id opts note known-issue]}]
  (let [v @(rf/subscribe [::value id])]
    [:div {:style {:margin "12px 0"}}
     [:label {:for id :style {:display "inline-block" :width 160}} id]
     [:input {:id id
              :data-testid id
              :type "text"
              :value v
              :on-change #(rf/dispatch [::set id (.. % -target -value) opts])}]
     [:pre {:data-testid (str id "-state") :style {:display "inline" :margin-left 8}}
      v]
     [:div {:style {:margin-left 160 :font-size "0.85em" :color "#555"}}
      note]
     (when known-issue
       [:div {:style {:margin-left 160 :font-size "0.85em" :color "#a40"}}
        [:strong "Known issue: "] known-issue])]))

(defn re-com-input
  "re-com's input-text (re-com 2.29.6) with :model from a re-frame
  subscription, :on-change dispatching. re-com renders an internal ratom: a
  change that fails :validation-regex doesn't update it."
  [{:keys [id opts re-com-args note known-issue]}]
  (let [v @(rf/subscribe [::value id])]
    [:div {:style {:margin "12px 0"}}
     [:label {:for id :style {:display "inline-block" :width 160}} id]
     [:div {:style {:display "inline-block" :width 200}}
      (into [re-com/input-text
             :model v
             :on-change #(rf/dispatch [::set id % opts])
             :attr {:id id :data-testid id}]
            cat
            re-com-args)]
     [:pre {:data-testid (str id "-state") :style {:display "inline" :margin-left 8}}
      v]
     [:div {:style {:margin-left 160 :font-size "0.85em" :color "#555"}}
      note]
     (when known-issue
       [:div {:style {:margin-left 160 :font-size "0.85em" :color "#a40"}}
        [:strong "Known issue: "] known-issue])]))

(def re-com-scenarios
  [{:id "re-com-regex"
    :re-com-args {:validation-regex #"^[^0-9]*$" :change-on-blur? false}
    :note (str "re-com input-text, :validation-regex (no digits), "
               ":change-on-blur? false. With ?settled a digit is removed; "
               "without, it stays."
               not-recommended)}
   {:id "re-com-regex-busy"
    :re-com-args {:validation-regex #"^[^0-9]*$" :change-on-blur? false}
    :opts {:hops 3 :busy-ms 4}
    :note (str "re-com-regex with the busy queue of rf-busy." not-recommended)}
   {:id "re-com-regex-blur"
    :re-com-args {:validation-regex #"^[^0-9]*$"}
    :note (str "re-com-regex with the default :change-on-blur? true: the "
               "model is updated on blur or Enter."
               not-recommended)}
   {:id "re-com-upper" :opts {:upper? true}
    :re-com-args {:change-on-blur? false}
    :note (str "re-com input-text, the re-frame event handler upper-cases "
               "the value."
               not-recommended)}
   {:id "re-com-on-alter"
    :re-com-args {:on-alter str/upper-case :change-on-blur? false}
    :note (str "re-com input-text with :on-alter upper-casing: re-com writes "
               "the input during on-change, like r/transform-change!.")}
   {:id "re-com-reject-handler" :opts {:reject-digits? true}
    :re-com-args {:change-on-blur? false}
    :note (str "re-com input-text without :validation-regex, the re-frame "
               "event handler rejects values with digits."
               not-recommended)}])

(def rf-scenarios
  [{:id "rf-reject" :opts {:reject-digits? true}
    :note (str "re-frame event handler rejects values with digits, leaving "
               "the db unchanged. With ?settled the digit is removed once "
               "the event queue is idle; without, it stays."
               not-recommended)}
   {:id "rf-busy" :opts {:hops 3 :busy-ms 4}
    :note (str "re-frame, each change takes 4 events of 4 ms each: a busy "
               "queue. Type fast: no keys are lost, also with ?settled.")}
   {:id "rf-reject-busy" :opts {:hops 3 :busy-ms 4 :reject-digits? true}
    :note (str "rf-reject with the busy queue of rf-busy." not-recommended)}
   {:id "rf-upper" :opts {:upper? true}
    :note (str "re-frame event handler upper-cases the value (a transform "
               "in the handler, not in on-change)."
               not-recommended)
    :known-issue (str "fast typing loses keys, with or without ?settled: the "
                      "upper-cased value from the handler isn't a value "
                      "on-change reported, so it is written over keys typed "
                      "since (matrix row 11).")}
   {:id "rf-upper-reject" :opts {:upper? true :reject-digits? true}
    :note (str "re-frame event handler upper-cases the value and rejects "
               "values with digits, leaving the db unchanged."
               not-recommended)
    :known-issue (str "fast typing loses keys, with or without ?settled: the "
                      "upper-cased value from the handler isn't a value "
                      "on-change reported, so it is written over keys typed "
                      "since (matrix row 11).")}
   {:id "rf-upper-reject-busy" :opts {:hops 3 :busy-ms 4 :upper? true :reject-digits? true}
    :note (str "rf-upper-reject with the busy queue of rf-busy." not-recommended)
    :known-issue (str "fast typing loses keys, with or without ?settled: the "
                      "upper-cased value from the handler isn't a value "
                      "on-change reported, so it is written over keys typed "
                      "since (matrix row 11).")}])

(def mid-text
  "Type some text, move the cursor left with the arrow keys and type more: ")

(def scenarios
  [{:id "text-sync"
    :note (str mid-text "the new text goes at the cursor.")}
   {:id "email-sync" :type "email"
    :note (str mid-text "the new text goes at the cursor.")}
   {:id "number-sync" :type "number"
    :note (str mid-text "the new digits go at the cursor.")}
   {:id "email-lower-sync" :type "email" :transform str/lower-case
    :note "on-change lower-cases the value."
    :known-issue (str "typing an upper-case letter in the middle moves the cursor "
                      "to the end. Email inputs have no Selection API, so Reagent "
                      "can't restore the cursor after writing the lower-cased value.")}
   {:id "number-nozero-sync" :type "number" :transform #(str/replace % "0" "")
    :note "on-change drops zeros."
    :known-issue (str "a typed 0 stays in the input: dropping it keeps the "
                      "state unchanged, like a rejected change.")}
   {:id "upper-sync" :transform str/upper-case
    :note (str "on-change upper-cases the value. " mid-text
               "the cursor stays after the new text.")
    :known-issue (str "IME composition text that upper-casing changes (e.g. "
                      "pinyin letters) breaks the composition. Skip the "
                      "transform while e.isComposing, as upper-ime-sync does.")}
   {:id "textarea-sync" :tag :textarea
    :note (str mid-text "the new text goes at the cursor.")}
   {:id "textarea-upper-sync" :tag :textarea :transform str/upper-case
    :note (str "on-change upper-cases the value. " mid-text
               "the cursor stays after the new text.")}
   {:id "narrow-sync" :style {:width "80px"}
    :note "Type past the width: the cursor and the last letter stay visible."}
   {:id "narrow-upper-sync" :transform str/upper-case :style {:width "80px"}
    :note (str "on-change upper-cases the value. Type letters past the width: "
               "the cursor and the last letter stay visible (#595).")}
   {:id "narrow-upper-rtl-sync" :transform str/upper-case
    :style {:width "80px" :direction "rtl" :padding "0 12px"}
    :note (str "Same as narrow-upper-sync, right-to-left and with padding: "
               "the end of the text, on the left, stays visible.")}
   {:id "ime-sync"
    :note (str "Type with an IME, e.g. Korean (리에이전트) or Chinese pinyin "
               "(ni hao → 你好): no doubled or leftover letters.")}
   {:id "upper-ime-sync" :transform str/upper-case :skip-composing? true
    :note (str "on-change upper-cases the value, except while an IME "
               "composes (e.isComposing): type pinyin (ni hao → 你好), no "
               "leftover letters. Without the check (upper-sync), the "
               "composition breaks.")}
   {:id "upper-ime-transform-change-async" :async? true :transform str/upper-case
    :transform-change? true :skip-composing? true
    :note (str "Same as upper-ime-sync, with r/transform-change! and the "
               "state updated on a later tick.")}
   {:id "ime-async" :async? true
    :note (str "on-change updates the state on a later tick, like re-frame "
               "dispatch. Type with an IME: no doubled or leftover letters.")}
   {:id "text-async" :async? true
    :note (str "on-change updates the state on a later tick, like re-frame "
               "dispatch. Type fast: no keys are lost.")}
   {:id "text-async-rerender" :async? true :rerender? true
    :note (str "on-change updates the state on a later tick, and the input "
               "re-renders on every frame while focused, with the state "
               "that lags behind. Type fast: no keys are lost.")}
   {:id "textarea-async-rerender" :tag :textarea :async? true
    :rerender? true
    :note "Same as text-async-rerender, with a textarea."}
   {:id "text-async-slow" :async? true :delay 50
    :note (str "on-change updates the state 50 ms later, longer than a frame, "
               "like a busy re-frame event queue. Type fast: no keys are lost.")}
   {:id "textarea-async-slow" :tag :textarea :async? true :delay 50
    :note "Same as text-async-slow, with a textarea."}
   {:id "reject-sync" :accept? #(not (re-find #"[0-9]" %))
    :note "on-change rejects values with digits, keeping the state unchanged."
    :known-issue (str "the typed digit stays in the input, but not in the "
                      "state. Reagent can't tell a rejected change from state "
                      "that is updated later. Call r/reject-change! in "
                      "on-change, as reject-change-sync does.")}
   {:id "reject-restore-sync" :accept? #(not (re-find #"[0-9]" %)) :restore? true
    :note (str "on-change rejects values with digits and puts the current "
               "value back into the input: a typed digit disappears.")}
   {:id "reject-change-sync" :accept? #(not (re-find #"[0-9]" %)) :reject-change? true
    :note (str "on-change rejects values with digits with r/reject-change!: "
               "a typed digit disappears.")}
   {:id "reject-change-async" :async? true :delay 50
    :accept? #(not (re-find #"[0-9]" %)) :reject-change? true
    :note (str "Same as reject-change-sync, with the state updated 50 ms "
               "later. Type fast: digits disappear and no keys are lost.")}
   {:id "reject-async" :async? true :accept? #(not (re-find #"[0-9]" %))
    :note "Same as reject-sync, with the state updated on a later tick."
    :known-issue (str "the typed digit stays in the input, but not in the "
                      "state. The later update can't put the value back: "
                      "validate in on-change and call r/reject-change!, as "
                      "reject-change-async does.")}
   {:id "upper-async" :async? true :transform str/upper-case
    :note (str "on-change upper-cases the value on a later tick. " mid-text
               "the cursor stays after the new text.")
    :known-issue (str "very fast typing loses keys: Reagent can't tell a "
                      "lagging upper-cased value from a new value set by the "
                      "app. Call r/transform-change! in on-change, as "
                      "upper-transform-change-async does.")}
   {:id "upper-transform-change-async" :async? true :transform str/upper-case
    :transform-change? true
    :note (str "on-change upper-cases the value with r/transform-change! and "
               "updates the state on a later tick. Type fast: no keys are "
               "lost. " mid-text "the cursor stays after the new text.")}
   {:id "js-text-sync" :tag (js-text-field "input")
    :note (str "The <input> is rendered by a JS component (like a component "
               "library), so Reagent's workaround isn't applied. " mid-text
               "the new text should go at the cursor.")
    :known-issue (str "the cursor jumps to the end after each key, fast typing "
                      "loses keys and IME input doubles letters (e.g. Korean "
                      "리에이전트 becomes ㄹ리링리에엥…), even with synchronous "
                      "state.")}
   {:id "js-reagent-text-sync"
    :tag (js-text-field (r/reactify-component (fn [props] [:input props])))
    :note (str "The same JS component, rendering Reagent's :input passed to it "
               "(like Material UI's inputComponent option), so the workaround "
               "applies. " mid-text "the new text goes at the cursor.")}])

(defn page []
  [:div
   [:h1 "Reagent controlled input e2e"]
   [:p "Each input shows the stored state on its right. The notes say what to
   try; known issues are expected to fail (the e2e specs mark them with
   test.fail)."]
   (for [s scenarios]
     ^{:key (:id s)} [controlled-input s])
   [:h2 "re-frame"]
   [:p (if settled?
         "Settled hook installed (?settled): changes that on-change or an event
         handler rejects by keeping the state unchanged are reverted once
         re-frame's queue is idle. Updates the hook doesn't know about (the
         setTimeout of the *-async scenarios above) can be reverted too early."
         "No settled hook. Add ?settled to the URL to install it.")]
   (for [s rf-scenarios]
     ^{:key (:id s)} [rf-input s])
   [:h2 "re-com input-text"]
   (for [s re-com-scenarios]
     ^{:key (:id s)} [re-com-input s])])

(defonce root (delay (rdomc/create-root (js/document.getElementById "app"))))

(defn ^:export init! []
  (when settled?
    (settled/install!))
  (rdomc/render @root [page]))
