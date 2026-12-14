(ns reagent.core
  (:require-macros [reagent.core])
  (:refer-clojure :exclude [partial atom flush])
  (:require [react :as react]
            [reagent.impl.template :as tmpl]
            [reagent.impl.component :as comp]
            [reagent.impl.util :as util]
            [reagent.impl.batching :as batch]
            [reagent.impl.input :as input]
            [reagent.impl.protocols :as p]
            [reagent.ratom :as ratom]
            [reagent.debug :as deb :refer-macros [assert-some assert-component
                                                  assert-js-object assert-new-state
                                                  assert-callable]]))

(def is-client util/is-client)

(defn create-element
  "Create a native React element, by calling React.createElement directly.

  That means the second argument must be a javascript object (or nil), and
  that any Reagent hiccup forms must be processed with as-element. For example
  like this:

  ```cljs
  (r/create-element \"div\" #js{:className \"foo\"}
    \"Hi \" (r/as-element [:strong \"world!\"])
  ```

  which is equivalent to

  ```cljs
  [:div.foo \"Hi\" [:strong \"world!\"]]
  ```"
  ([type]
   (create-element type nil))
  ([type props]
   (assert-js-object props)
   (react/createElement type props))
  ([type props child]
   (assert-js-object props)
   (react/createElement type props child))
  ([type props child & children]
   (assert-js-object props)
   (apply react/createElement type props child children)))

(defn as-element
  "Turns a vector of Hiccup syntax into a React element. Returns form
  unchanged if it is not a vector."
  ([form] (p/as-element tmpl/*current-default-compiler* form))
  ([form compiler] (p/as-element compiler form)))

(defn adapt-react-class
  "Returns an adapter for a native React class, that may be used
  just like a Reagent component function or class in Hiccup forms."
  [c]
  (assert-some c "Component")
  (tmpl/adapt-react-class c))

(defn reactify-component
  "Returns an adapter for a Reagent component, that may be used from
  React, for example in JSX. A single argument, props, is passed to
  the component, converted to a map.

  With a compiler using `{:function-components true}` option, returns a
  React function component, so the Reagent component can use React hooks.
  Otherwise returns a class component.

  The result is a React component: to use it in Hiccup, use `:>` like with
  other React components, or use the original Reagent component directly."
  ([c] (reactify-component c tmpl/*current-default-compiler*))
  ([c compiler]
   (assert-some c "Component")
   (comp/reactify-component c compiler)))

(defn create-class
  "Creates JS class based on provided Clojure map, for example:

  ```cljs
  {;; Constructor
   :constructor (fn [this props])
   :get-initial-state (fn [this])
   ;; Static methods
   :get-derived-state-from-props (fn [props state] partial-state)
   :get-derived-state-from-error (fn [error] partial-state)
   ;; Methods
   :get-snapshot-before-update (fn [this old-argv new-argv] snapshot)
   :should-component-update (fn [this old-argv new-argv])
   :component-did-mount (fn [this])
   :component-did-update (fn [this old-argv old-state snapshot])
   :component-will-unmount (fn [this])
   :component-did-catch (fn [this error info])
   :reagent-render (fn [args....])
   ;; Or alternatively:
   :render (fn [this])
   ;; Deprecated methods:
   :UNSAFE_component-will-receive-props (fn [this new-argv])
   :UNSAFE_component-will-update (fn [this new-argv new-state])
   :UNSAFE_component-will-mount (fn [this])}
  ```

  Everything is optional, except either :reagent-render or :render.

  Map keys should use `React.Component` method names (https://reactjs.org/docs/react-component.html),
  and can be provided in kebab-case or camelCase.

  State can be initialized using constructor, which matches React.Component class,
  or using getInitialState which matches old React createClass function and is
  now implemented by Reagent for compatibility.

  State can usually be anything, e.g. Cljs object. But if using getDerivedState
  methods, the state has to be plain JS object as React implementation uses
  Object.assign to merge partial state into the current state.

  React built-in static methods or properties are automatically defined as statics."
  ([spec]
   (comp/create-class spec tmpl/*current-default-compiler*))
  ([spec compiler]
   (comp/create-class spec compiler)))

(defn current-component
  "Returns the current React component (a.k.a `this`) in a component
  function."
  []
  comp/*current-component*)

(defn state-atom
  "Returns an atom containing a components state."
  [this]
  (assert-component this)
  (comp/state-atom this))

(defn state
  "Returns the state of a component, as set with replace-state or set-state.
  Equivalent to `(deref (r/state-atom this))`"
  [this]
  (assert-component this)
  (deref (state-atom this)))

(defn replace-state
  "Set state of a component.
  Equivalent to `(reset! (state-atom this) new-state)`"
  [this new-state]
  (assert-component this)
  (assert-new-state new-state)
  (reset! (state-atom this) new-state))

(defn set-state
  "Merge component state with new-state.
  Equivalent to `(swap! (state-atom this) merge new-state)`"
  [this new-state]
  (assert-component this)
  (assert-new-state new-state)
  (swap! (state-atom this) merge new-state))

(defn force-update
  "Force a component to re-render immediately.

  If the second argument is true, child components will also be
  re-rendered, even if their arguments have not changed."
  [this]
  (ratom/flush!)
  (util/force-update this)
  (batch/flush-after-render))

(defn props
  "Returns the props passed to a component."
  [this]
  (assert-component this)
  (comp/get-props this))

(defn children
  "Returns the children passed to a component."
  [this]
  (assert-component this)
  (comp/get-children this))

(defn argv
  "Returns the entire Hiccup form passed to the component."
  [this]
  (assert-component this)
  (comp/get-argv this))

(defn class-names
  "Function which normalizes and combines class values to a string

  Reagent allows classes to be defined as:
  - Strings
  - Named objects (Symbols or Keywords)
  - Collections of previous types, including nested collections
  - nil values, which are ignored

  ```cljs
  (class-names :a [\"b\" nil [:c [:d]]])
  ;; => \"a b c d\"
  ```"
  ([])
  ([class] (util/class-names class))
  ([class1 class2] (util/class-names class1 class2))
  ([class1 class2 & others] (apply util/class-names class1 class2 others)))

(defn merge-props
  "Utility function that merges some maps, handling `:class` and `:style`.

  The :class value is always normalized (using `class-names`) even if no
  merging is done."
  ([] (util/merge-props))
  ([defaults] (util/merge-props defaults))
  ([defaults props] (util/merge-props defaults props))
  ([defaults props & others] (apply util/merge-props defaults props others)))

(defn flush
  "Render dirty components immediately.

  Note that this may not work in event handlers, since React.js does
  batching of updates there."
  []
  (batch/flush))

;; Ratom

(defn atom
  "Like clojure.core/atom, except that it keeps track of derefs.
  Reagent components that derefs one of these are automatically
  re-rendered."
  ([x] (ratom/atom x))
  ([x & rest] (apply ratom/atom x rest)))

(defn track
  "Takes a function and optional arguments, and returns a derefable
  containing the output of that function. If the function derefs
  Reagent atoms (or track, etc), the value will be updated whenever
  the atom changes.

  In other words, `@(track foo bar)` will produce the same result
  as `(foo bar)`, but foo will only be called again when the atoms it
  depends on changes, and will only trigger updates of components when
  its result changes.

  track is lazy, i.e the function is only evaluated on deref."
  [f & args]
  {:pre [(ifn? f)]}
  (ratom/make-track f args))

(defn track!
  "An eager version of track. The function passed is called
  immediately, and continues to be called when needed, until stopped
  with dispose!."
  [f & args]
  {:pre [(ifn? f)]}
  (ratom/make-track! f args))

(defn dispose!
  "Stop the result of track! from updating."
  [x]
  (ratom/dispose! x))

(defn wrap
  "Provide a combination of value and callback, that looks like an atom.

  The first argument can be any value, that will be returned when the
  result is deref'ed.

  The second argument should be a function, that is called with the
  optional extra arguments provided to wrap, and the new value of the
  resulting 'atom'.

  Use for example like this:

  ```cljs
  (wrap (:foo @state)
        swap! state assoc :foo)
  ```

  Probably useful only for passing to child components."
  [value reset-fn & args]
  (assert-callable reset-fn)
  (ratom/make-wrapper value reset-fn args))

;; RCursor

(defn cursor
  "Provide a cursor into a Reagent atom.

  Behaves like a Reagent atom but focuses updates and derefs to
  the specified path within the wrapped Reagent atom. e.g.,

  ```cljs
  (let [c (cursor ra [:nested :content])]
    ... @c ;; equivalent to (get-in @ra [:nested :content])
    ... (reset! c 42) ;; equivalent to (swap! ra assoc-in [:nested :content] 42)
    ... (swap! c inc) ;; equivalence to (swap! ra update-in [:nested :content] inc)
    )
  ```

  The first parameter can also be a function, that should look
  something like this:

  ```cljs
  (defn set-get
    ([k] (get-in @state k))
    ([k v] (swap! state assoc-in k v)))
  ```

  The function will be called with one argument – the path passed to
  cursor – when the cursor is deref'ed, and two arguments (path and
  new value) when the cursor is modified.

  Given that set-get function, (and that state is a Reagent atom, or
  another cursor) these cursors are equivalent:
  `(cursor state [:foo])` and `(cursor set-get [:foo])`.

  Note that a cursor is lazy: it doesn't watch the source atom by
  itself, so its value is only updated when the cursor is deref'ed or
  changed through the cursor (`reset!`/`swap!`). Watches added with
  `add-watch` on a cursor are therefore not called when the source atom
  is changed directly, unless the cursor is deref'ed in a reactive
  context (a component render, `track!`, `run!`, a reaction), in which
  case they are called when queued updates are processed (next
  animation frame, or `flush`). Intermediate values may be
  skipped. A cursor that watched its source eagerly would have to be
  disposed to avoid leaking.

  To react to changes of the source atom outside components, either
  `add-watch` the source atom and compare the value at the path, or use
  `(track! (fn [] (do-something @c)))` and `dispose!` it when done."
  ([src path]
   (ratom/cursor src path)))

;; Utilities

(defn rswap!
  "Swaps the value of a to be `(apply f current-value-of-atom args)`.

  rswap! works like swap!, except that recursive calls to rswap! on
  the same atom are allowed – and it always returns nil."
  [^IAtom a f & args]
  {:pre [(satisfies? IAtom a)
         (ifn? f)]}
  (if (.-rswapping a)
    (-> (or (.-rswapfs a)
            (set! (.-rswapfs a) #js []))
        (.push #(apply f % args)))
    (do (set! (.-rswapping a) true)
        (try (swap! a (fn [state]
                        (loop [s (apply f state args)]
                          (if-some [sf (some-> a .-rswapfs .shift)]
                            (recur (sf s))
                            s))))
             (finally
               (set! (.-rswapping a) false)))))
  nil)

(defn next-tick
  "Run f using requestAnimationFrame or equivalent.

  f will be called just before components are rendered."
  [f]
  (batch/do-before-flush f))

(defn after-render
  "Run f using requestAnimationFrame or equivalent.

  f will be called just after any queued renders in the next animation
  frame (and even if no renders actually occur)."
  [f]
  (batch/do-after-render f))

(defn reject-change!
  "Reject the change that the :on-change of a controlled input is handling:
  puts the value the input had before the change back into it, with the
  cursor where the change was made (at the same distance from the end of the
  text). A selected range that the change replaced isn't selected again. Call it from :on-change of an :input or
  :textarea with :value and :on-change, with the event:

  ```cljs
  [:input {:value @state
           :on-change (fn [e]
                        (let [v (.. e -target -value)]
                          (if (re-matches #\"\\d*\" v)
                            (reset! state v)
                            (r/reject-change! e))))}]
  ```

  Without it, a change that :on-change doesn't put into the state stays in
  the input (unless set-input-settled-fn! is used). The value before the
  change is also right when the state is updated later (e.g. re-frame
  dispatch) and lags behind the input.

  Outside such an :on-change it does nothing (and warns in development
  builds)."
  [e]
  (input/reject-change! e))

(defn transform-change!
  "Show v in a controlled input instead of the change that its :on-change is
  handling, e.g. the typed text upper-cased or filtered. Writes v into the
  input during :on-change, with the cursor at the same distance from the end
  of the text, and treats a later render of v as the state catching up. Call
  it from :on-change of an :input or :textarea with :value and :on-change,
  with the event, and put v into the state:

  ```cljs
  [:input {:value @(rf/subscribe [:code])
           :on-change (fn [e]
                        (let [v (str/upper-case (.. e -target -value))]
                          (r/transform-change! e v)
                          (rf/dispatch [:set-code v])))}]
  ```

  Needed when the state is updated later (e.g. re-frame dispatch): without
  it, the later render of the transformed value looks like a new value from
  the app and is written over keystrokes typed meanwhile. Also needed when the
  transformed value equals the current state (e.g. a dropped character), as
  nothing is rendered then. With synchronous state, a transform through the
  state alone works too.

  Don't change the text while an IME composes it
  ((.. e -nativeEvent -isComposing) is true): that breaks the composition.

  Outside such an :on-change it does nothing (and warns in development
  builds)."
  [e v]
  (input/transform-change! e v))

(defn set-input-settled-fn!
  "Experimental, may change.

  Opt in to reverting controlled inputs whose :on-change keeps the state
  unchanged (rejects the change without reject-change!), once the app's
  pending state updates have been applied. For apps and libraries written for the
  revert that Reagent 2.0.1 and before did (e.g. validation in a re-frame
  event handler).

  f is called as (f done) after a change, once Reagent has flushed its
  reactions and renders. f calls done (with no arguments) when the app has
  no state updates pending, right away if there are none. done is a
  callback, not a promise, so that Reagent can tell \"nothing pending now\"
  (done called before f returns) from \"pending, wait\". Only the first call
  of each done counts. f may be called several times for one change, and
  once for each input that changed. Then, if Reagent's
  queues are still empty, an input that shows something other than its
  rendered :value gets the rendered value written back. If done is called
  later, the check waits for Reagent's next flush and calls f again.

  Without re-frame or other async state, a function that calls done right
  away reverts once Reagent's own queues (reactions, renders) are empty:

  ```cljs
  (r/set-input-settled-fn! (fn [done] (done)))
  ```

  Use that only if every controlled input's state is updated synchronously
  in :on-change (reset!/swap! on ratoms or cursors). With re-frame, call
  reagent.re-frame/install! instead: with (fn [done] (done)), re-frame's
  dispatch looks like a rejected change, and inputs lose keystrokes like they did
  with Reagent 2.0.1 and before.

  Updates f doesn't know about (e.g. the input's value stored from a
  setTimeout, a debounced dispatch or an IO callback) are reverted too early,
  losing keystrokes. The check runs for every controlled input, so this also hits
  inputs that use reject-change! or transform-change!. Text kept on purpose
  (e.g. \"1.\" while the state holds the number 1) is reverted too.

  There is one f for the whole app: a new call replaces it, and checks
  waiting for the old f are abandoned. Without f (the default, or nil)
  changes are never reverted."
  [f]
  (input/set-settled-fn! f))

(defn partial
  "Works just like clojure.core/partial, but the result can be compared with ="
  [f & args]
  (util/make-partial-fn f args))

(defn create-compiler
  "Creates Compiler object with given `opts`,
  this can be passed to `render`, `as-element` and other functions to control
  how they turn the Reagent-style Hiccup into React components and elements."
  [opts]
  (tmpl/create-compiler opts))

(defn set-default-compiler!
  "Globally sets the Compiler object used by `render`, `as-element` and other
  calls by default, when no `compiler` parameter is provided.

  Use `nil` value to restore the original default compiler."
  [compiler]
  (tmpl/set-default-compiler! (if (nil? compiler)
                                tmpl/class-compiler
                                compiler)))

(defn render
  {:deprecated "0.10.0"
   :superseded-by "reagent.dom/render"}
  [& _]
  (throw (js/Error. "Reagent.core/render function was moved to reagent.dom namespace in Reagent v1.0.")))

(defn unsafe-html
  "Create a tagged value for use with :dangerouslySetInnerHTML. Reagent doesn't
  allow other values to be used with the property, to ensure data from external
  sources (using EDN or Transit) can't be used to accidentally create arbitrary
  HTML.

  See doc/Security.md"
  [s]
  (tmpl/UnsafeHTML. s))
