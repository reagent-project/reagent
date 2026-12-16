(ns reagenttest.bench.page
  "Benchmark page: npm run bench builds it (shadow-cljs :bench, advanced
  compilation) and serves it on http://127.0.0.1:8092.

  Runs the selected scenarios one after another, each with warmup rounds
  and then measured iterations, and shows median/min/mean and the relative
  margin of error (95%) per phase. A run can be saved as the baseline
  (localStorage) to compare a later build against it.

  The page UI is a separate React root, idle while a scenario runs."
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdomc]
            [reagenttest.bench.args :as args]
            [reagenttest.bench.as-element :as as-element]
            [reagenttest.bench.call-render :as call-render]
            [reagenttest.bench.diff :as diff]
            [reagenttest.bench.mount :as mount]))

(defn- gc-available? [] (exists? js/gc))

(defn- gc! []
  (when (gc-available?) (js/gc)))

(defn- stats [xs]
  (let [s (vec (sort xs))
        n (count s)
        mean (/ (reduce + s) n)
        variance (/ (reduce + (map #(let [d (- % mean)] (* d d)) s))
                    (max 1 (dec n)))]
    {:median (s (quot n 2))
     :min (first s)
     :mean mean
     ;; Relative margin of error, 95% (normal approximation)
     :rme (* 100 (/ (* 1.96 (/ (js/Math.sqrt variance) (js/Math.sqrt n)))
                    mean))}))

(defn- next-frame
  "Promise resolved after the browser has had a chance to render (lets the
  UI show progress between scenarios)."
  []
  (js/Promise. (fn [resolve]
                 (js/requestAnimationFrame #(js/setTimeout resolve 0)))))

(defn- repeat-p
  "Runs (f) n times sequentially, f returns a Promise. Resolves to a vector
  of the results."
  [n f]
  (letfn [(step [acc]
            (if (= n (count acc))
              acc
              (do (gc!)
                  (.then (f) #(step (conj acc %))))))]
    (.then (js/Promise.resolve nil) #(step []))))

(defn- measure
  "Resolves to {:name name, :phases {phase stats}}."
  [name warmup iterations f]
  (-> (repeat-p warmup f)
      (.then #(repeat-p iterations f))
      (.then (fn [runs]
               {:name name
                :phases (into (sorted-map)
                              (for [phase (keys (first runs))]
                                [phase (stats (map phase runs))]))}))))

;;; Scenarios

(def groups
  [[:table "Table mount/unmount (class + fn compiler)"]
   [:reactions "Reactions create/dispose (no React)"]
   [:reactions-update "Reactions with changing deps (no React)"]
   [:swap "swap! of a ratom alone (no React)"]
   [:args "Component argument count 1-8 (class + fn compiler)"]
   [:call-render "Render fn call: unrolled vs .apply (no React)"]
   [:as-element "as-element (class, fn, defc)"]
   [:diff "Dep diff: indexOf vs Sets (linear-diff-max)"]])

(def default-groups
  "Groups run by default. Leaves out the ones that only check one decision
  (the call-render argument cutoff) and take minutes."
  (disj (set (map first groups)) :args :call-render))

(defn- scenarios [{:keys [rows cols reactions deps elements components calls]} selected]
  (let [container (js/document.getElementById "bench-container")
        fn-compiler (r/create-compiler {:function-components true})
        table-name (str rows "x" cols)]
    (concat
     (when (selected :table)
       [{:name (str "table-class " table-name)
         :setup #(mount/init-data! rows cols)
         :f #(mount/table-once container nil rows cols)}
        {:name (str "table-fn " table-name)
         :setup #(mount/init-data! rows cols)
         :f #(mount/table-once container fn-compiler rows cols)}
        {:name (str "table-class " table-name " update")
         :setup #(mount/init-data! rows cols)
         :f #(mount/table-update-once container nil rows cols 4)}
        {:name (str "table-fn " table-name " update")
         :setup #(mount/init-data! rows cols)
         :f #(mount/table-update-once container fn-compiler rows cols 4)}])
     (when (selected :reactions)
       [{:name (str "reactions " reactions "x" deps)
         :f #(mount/reactions-once reactions deps)}])
     (when (selected :reactions-update)
       [{:name (str "reactions-update " reactions "x3, 3 change")
         :f #(mount/reactions-update-once reactions 3 3 4)}
        {:name (str "reactions-update " reactions "x10, 1 changes")
         :f #(mount/reactions-update-once reactions 10 1 4)}
        {:name (str "reactions-update " reactions "x10, reordered")
         :f #(mount/reactions-update-once reactions 10 :reorder 4)}
        ;; 300x300 is over linear-diff-max, so this one diffs with Sets.
        ;; About the same number of derefs per toggle as the x10 scenarios.
        (let [n (quot reactions 30)]
          {:name (str "reactions-update " n "x300, 1 changes")
           :f #(mount/reactions-update-once n 300 1 4)})
        {:name (str "reactions-update " reactions "x3 clean reactions")
         :f #(mount/reactions-mid-once reactions 3 4)}
        (let [n (quot reactions 4)]
          {:name (str "glitch diamond " n " rows")
           :f #(mount/glitch-diamond-once n 50 4)})])
     (when (selected :swap)
       [{:name "swap! 1M, no watches"
         :f #(mount/swap-once 1000000 0)}
        {:name "swap! 1M, 1 watch"
         :f #(mount/swap-once 1000000 1)}])
     (when (selected :args)
       (for [[compiler-name compiler] [["class" nil] ["fn" fn-compiler]]
             k args/arg-counts]
         {:name (str "args-" compiler-name " " components "x" k " args")
          :f #(args/args-once container compiler components k 10)}))
     (when (selected :call-render)
       (for [k call-render/arg-counts]
         {:name (str "call-render " k " args")
          :f #(call-render/call-render-once k calls)}))
     (when (selected :as-element)
       [{:name (str "as-element class " elements)
         :f #(as-element/class-once elements)}
        {:name (str "as-element fn " elements)
         :f #(as-element/functional-once elements)}
        {:name (str "as-element defc " elements)
         :f #(as-element/defc-once elements)}])
     (when (selected :diff)
       (for [[changing label] [[:one "1 changes"] [:all "all change"]]
             k [16 64 128 256 512]]
         {:name (str "diff " k " deps, " label)
          :f #(diff/diff-once k changing)})))))

(defn- run-scenarios
  "Runs scenarios one by one, calling (on-result result) after each one.
  Resolves to the vector of results."
  [opts selected on-result]
  (let [{:keys [warmup iterations]} opts]
    (reduce (fn [p {:keys [name setup f]}]
              (.then p (fn [acc]
                         (when setup (setup))
                         (-> (measure name warmup iterations f)
                             (.then (fn [res]
                                      (on-result res)
                                      (.then (next-frame) #(conj acc res))))))))
            (.then (next-frame) (constantly []))
            (scenarios opts selected))))

;;; State

(def default-opts
  {:rows 1000 :cols 10 :reactions 20000 :deps 3 :elements 100000 :components 10000 :calls 200000
   :warmup 5 :iterations 20})

(def baseline-key "reagent-bench-baseline")

(defn- load-baseline []
  (try (some-> (.getItem js/localStorage baseline-key)
               js/JSON.parse
               (js->clj :keywordize-keys true))
       (catch :default _ nil)))

(defonce state (r/atom {:opts default-opts
                        :selected default-groups
                        :running? false
                        :results []
                        :error nil
                        :baseline (load-baseline)}))

(defn- start! []
  (let [{:keys [opts selected]} @state]
    (swap! state assoc :running? true :results [] :error nil)
    (-> (run-scenarios opts selected
                       #(swap! state update :results conj %))
        (.catch (fn [e]
                  (js/console.error e)
                  (swap! state assoc :error (str e))))
        (.finally #(swap! state assoc :running? false)))))

(defn- save-baseline! []
  (let [b {:saved (.toISOString (js/Date.))
           :results (:results @state)}]
    (try (.setItem js/localStorage baseline-key (js/JSON.stringify (clj->js b)))
         (catch :default _))
    (swap! state assoc :baseline (js->clj (clj->js b) :keywordize-keys true))))

(defn- clear-baseline! []
  (try (.removeItem js/localStorage baseline-key)
       (catch :default _))
  (swap! state assoc :baseline nil))

(defn- copy-json! []
  (some-> js/navigator .-clipboard
          (.writeText (js/JSON.stringify (clj->js (:results @state)) nil 2))))

;;; UI

(defn- fmt [x] (.toFixed x 1))

(defn- number-input [k label]
  [:label label
   [:input {:type "number"
            :min 1
            :value (get-in @state [:opts k])
            :disabled (:running? @state)
            :on-change #(let [v (js/parseInt (.. % -target -value) 10)]
                          (when (pos? v)
                            (swap! state assoc-in [:opts k] v)))}]])

(defn- controls []
  (let [{:keys [running? selected results baseline]} @state]
    [:div.controls
     [:fieldset
      [:legend "Scenarios"]
      (for [[k label] groups]
        ^{:key k}
        [:label
         [:input {:type "checkbox"
                  :checked (contains? selected k)
                  :disabled running?
                  :on-change #(swap! state update :selected
                                     (if (.. % -target -checked) conj disj) k)}]
         label])]
     [:fieldset
      [:legend "Options"]
      [number-input :rows "Table rows"]
      [number-input :cols "Table cols"]
      [number-input :reactions "Reactions"]
      [number-input :deps "Deps per reaction"]
      [number-input :components "Argument count components"]
      [number-input :calls "Render fn calls"]
      [number-input :elements "as-element count"]
      [number-input :warmup "Warmup rounds"]
      [number-input :iterations "Iterations"]]
     [:div.buttons
      [:button {:on-click start! :disabled (or running? (empty? selected))}
       (if running? "Running…" "Run")]
      [:button {:on-click save-baseline! :disabled (or running? (empty? results))}
       "Save as baseline"]
      [:button {:on-click clear-baseline! :disabled (nil? baseline)}
       "Clear baseline"]
      [:button {:on-click copy-json! :disabled (empty? results)}
       "Copy JSON"]]
     [:p.note
      (if (gc-available?)
        "GC runs between iterations."
        "No GC between iterations: start Chrome with --js-flags=--expose-gc for steadier numbers.")
      " Close DevTools while measuring."]]))

(defn- diff-cell [median base]
  (if (nil? base)
    [:td]
    (let [d (* 100 (/ (- median base) base))]
      [:td {:class (cond (< d -3) "faster" (> d 3) "slower")}
       (fmt base) " (" (when (pos? d) "+") (.toFixed d 0) "%)"])))

(defn- results-table []
  (let [{:keys [results baseline running? error]} @state
        base (into {} (for [r (:results baseline)] [(:name r) (:phases r)]))]
    [:div
     (when error [:p.error error])
     (when (seq results)
       [:table.results
        [:thead
         [:tr
          [:th "Scenario"] [:th "Phase"] [:th "Median"] [:th "Min"]
          [:th "Mean"] [:th "± RME"]
          [:th (if baseline
                 (str "Baseline median (" (subs (:saved baseline) 0 16) ")")
                 "Baseline median")]]]
        [:tbody
         (for [{:keys [name phases]} results
               [phase {:keys [median min mean rme]}] phases]
           ^{:key (str name phase)}
           [:tr
            [:td name] [:td (cljs.core/name phase)]
            [:td.num (fmt median)] [:td.num (fmt min)] [:td.num (fmt mean)]
            [:td.num (fmt rme) "%"]
            [diff-cell median (get-in base [name phase :median])]])]])
     (when running?
       [:p.note "Running… the page doesn't respond while a scenario runs."])
     (when (seq results)
       [:p.note "Times in ms. Baseline difference is colored when over 3%; "
        "compare it against the ± RME of both runs."])]))

(defn- page []
  [:div
   [:h1 "Reagent benchmarks"]
   [controls]
   [results-table]])

(defonce ^:private ui-root
  (delay (rdomc/create-root (js/document.getElementById "ui"))))

(defn ^:export init! []
  (rdomc/render @ui-root [page]))

(defn ^:export run
  "For scripting from the console or Playwright: runs with the given options
  (JS object, missing keys use the defaults; groups: array of
  \"table\"/\"reactions\"/\"reactions-update\"/\"swap\"/\"args\"/\"call-render\"/\"as-element\"/\"diff\",
  default all but \"args\" and \"call-render\"),
  returns a Promise of the results as JS."
  [js-opts]
  (let [o (js->clj js-opts :keywordize-keys true)
        selected (if-some [g (:groups o)]
                   (set (map keyword g))
                   default-groups)]
    (.then (run-scenarios (merge default-opts (dissoc o :groups)) selected
                          (fn [_]))
           clj->js)))
