# Managing state: atoms, cursors, Reactions, and tracking

Although it is possible to update reagent components by remounting the entire component tree with `reagent.dom/render`, Reagent comes with a sophisticated state management library based on `reagent.core/atom`, which allows components to track application state and update only when needed. Reagent also provides cursors, which are like ratoms but can be constructed from portions of one or more other ratoms to limit or expand which ratoms a component watches. Finally, Reagent provides a set of tracking primitives called reactions and a set of utility functions to build more customized state management.

**TODO is this right?**

## Intro to atoms

Reagent provides an implementation of atom that you can create with `reagent/atom` and use just like a normal Clojure atom, which are often referred to as "ratoms" to distinguish from normal atoms. Reagent tracks any dereferences to ratoms made during a component's render function.

```clojure
(ns example
  (:require [reagent.core :as r]))

(def click-count (r/atom 0))

(defn counting-component []
  [:div
   "The atom " [:code "click-count"] " has value: "
   @click-count ". "
   [:input {:type "button" :value "Click me!"
            :on-click #(swap! click-count inc)}]])
```

### Mutating a ratom

You manipulate using the standard `reset!` and `swap!` functions.

```clojure
(reset! state-atom {:counter 0})
```

```clojure
(swap! state-atom assoc :counter 15)
```

### Dereferencing a ratom

You access the atom using `deref` or the shorthand `@`.

```clojure
(:counter (deref state-atom))
(:counter @state-atom)
```

### The effect of dereferencing a ratom

* A dereference to the ratom during its render function will cause that component to re-render whenever any part of that ratom is updated. (See the section below on cursors to get finer control over update behavior.)
* Dereferencing a ratom in a callback or event handler after the render function has run will not make the component react to any changes to the ratom (though of course any _changes_ to the ratom made in an event handler will make any watching components re-render).

### rswap!

`rswap!` works like standard `swap!` except that it

* always returns `nil`
* allows recursive applications of `rswap!` on the same atom

That makes `rswap!` especially suited for event handling.

Here’s an example that uses event handling with `rswap!`:

```clojure
(defn event-handler [state [event-name id value]]
  (case event-name
    :set-name   (assoc-in state [:people id :name] value)
    :add-person (let [new-key (->> state :people keys (apply max) inc)]
              (assoc-in state [:people new-key] {:name ""}))
    state))

(defn emit [e]
  ;; (js/console.log "Handling event" (str e))
  (r/rswap! app-state event-handler e))

(defn name-edit [id]
  (let [p @(r/track person id)]
    [:div
     [:input {:value     (:name p)
          :on-change #(emit [:set-name id (.. % -target -value)])}]]))

(defn edit-fields []
  (let [ids @(r/track person-keys)]
    [:div
     [name-list]
     (for [i ids]
       ^{:key i} [name-edit i])
     [:input {:type     'button
              :value    "Add person"
              :on-click #(emit [:add-person])}]]))
```

All events are passed through the emit function, consisting of a trivial application of `rswap!` and some optional logging. This is the only place where application state actually changes – the rest is pure functions.

The actual event handling is done in event-handler, which takes state and event as parameters, and returns a new state (events are represented by vectors here, with an event name in the first position).

All the UI components have to do is then just to return some markup, and set up routing of events through the emit function.

This architecture basically divides the application into two logical functions:

* The first takes state and an event as input, and returns the next state.

* The other takes state as input, and returns a UI definition.

This simple application could probably just as well use the common `swap!` instead of `rswap!`, but using `swap!` in React’s event handlers may trigger warnings due to unexpected return values, and may cause severe headaches if an event handler called by emit itself emits a new event (that would result in lost events, and much confusion).

For a more structured version of a similar approach, see the excellent re-frame framework.

**TODO: is this the right example for rswap? If this is just re-frame light, maybe this shouldn't be in here. It would be better to have a more concise example.**

## Cursors

Any component that dereferences a state atom will update whenever any part of it is updated. If you are storing all state in a single atom (not uncommon), it will cause every component to update whenever the state is updated. Performance-wise, this may be acceptable, depending on how many elements you have and how often your state updates, because React itself will not manipulate the DOM unless the components actually change.

Reagent provides cursors, which behave like atoms but operate like pointers into a larger atom (or into multiple parts of multiple atoms).

Cursors are created with `reagent/cursor`, which takes a ratom and a keypath (like `get-in`):

```clojure
;; First create a ratom
(def state (reagent/atom {:foo {:bar "BAR"}
                          :baz "BAZ"
                          :quux "QUUX"}))
;; Now create a cursor
(def bar-cursor (reagent/cursor state [:foo :bar]))

(defn quux-component []
  (js/console.log "quux-component is rendering")
  [:div (:quux @state)])

(defn bar-component []
  (js/console.log "bar-component is rendering")
  [:div @bar-cursor])

(defn mount-root []
  (rdom/render [:div [quux-component] [bar-component]]
    (.getElementById js/document "app"))
  (js/setTimeout (fn [] (swap! state assoc :baz "NEW BAZ")) 1000)
  (js/setTimeout (fn [] (swap! state assoc-in [:foo :bar] "NEW BAR")) 2000))


;; Console output:
;; quux-component is rendering
;; bar-component is rendering
;; After 1 second:
;; quux-component is rendering
;; After 2 seconds:
;; quux-component is rendering
;; bar-component is rendering
```

Both `bar-component` and `quux-component` update whenever their respective cursors/atoms update, but because `bar-component`'s cursor is limited only to the relevant portion of the app-state, it only re-renders when `[:foo :bar]` updates, whereas `quux-component` updates each time `app-state` changes, even though `:quux` never changes.

### Cursors are lazy: `add-watch` on a cursor

A cursor doesn't watch its source atom by itself. Its value is only updated when the cursor is dereferenced, or when it is changed through the cursor (`reset!`/`swap!` on the cursor). This is by design: a cursor that eagerly watched its source atom would keep that watch forever, so every cursor would need to be explicitly destroyed after use to avoid a memory leak. Lazy cursors also perform better.

Inside components this is not noticeable, because the component dereferences the cursor when rendering. But it matters for watches added with `add-watch`:

```clojure
(def state (r/atom {:a 1 :b 1}))
(def a-cursor (r/cursor state [:a]))

(add-watch a-cursor :log (fn [_ _ old new] (js/console.log "a:" old "->" new)))

(swap! state assoc :a 2)
;; Nothing is logged: nothing has dereferenced the cursor.

@a-cursor
;; Logs "a: nil -> 2". The watch is called when the cursor is dereferenced,
;; with the previous value the cursor had seen (here nil, as it had never been read).

(swap! state assoc :a 3)
(swap! state assoc :a 4)
@a-cursor
;; Logs "a: 2 -> 4". The intermediate value 3 was never seen.

(reset! a-cursor 5)
;; Logs "a: 4 -> 5". Changes made through the cursor notify the watches immediately.
```

If the cursor is dereferenced in a reactive context (a component render, `r/track!`, `run!` or a reaction), it does follow its source atom, and watches on the cursor are called for changes to the source atom when Reagent processes queued updates (on the next animation frame, or on `r/flush`). Several changes before that are seen as one. Once nothing reactive dereferences the cursor anymore, it is lazy again.

If you need to react to changes of the source atom outside a component, use one of these instead of `add-watch` on a cursor:

```clojure
;; 1. Watch the source atom and compare the value at the path.
;;    Synchronous, sees every change. Remove the watch when done.
(add-watch state :a-changed
           (fn [_ _ old new]
             (let [old-a (get-in old [:a])
                   new-a (get-in new [:a])]
               (when-not (identical? old-a new-a)
                 (js/console.log "a:" old-a "->" new-a)))))

(remove-watch state :a-changed)

;; 2. Use track! with a function that dereferences the cursor.
;;    Runs now, and again when the cursor value changes (batched, like
;;    component updates). Dispose it when done.
(def a-logger (r/track! (fn [] (js/console.log "a is" @a-cursor))))

(r/dispose! a-logger)
```

### More general cursors

The cursor mechanism is more general than described above. You can pass a function that performs arbitrary transformations on one or more atoms.
**TODO (DO WE NEED TO EXPLAIN THIS?)**

Reagent also provides the `reagent/wrap` mechanism, which also derives a new atom but provides more general functionality. Where a cursor will always update the atom from which it was derived, `reagent/wrap` takes an atom and a callback that will be called whenever the derived atom is updated. Replacing `(r/cursor n [:first-name])` with `(r/wrap first-name swap! n assoc :first-name)]` gives essentially the same results.
**TODO (WHAT UTILITY DOES THIS HAVE?)**

## Reactions

Reactions are like cursors called with a function.

When reactions produce a new result (as determined by `=`), they cause other dependent reactions and components to update.

The function `make-reaction`, and its macro `reaction` are used to create a `Reaction`, which is a type that belongs to a number of protocols such as `IWatchable`, `IAtom`, `IReactiveAtom`, `IDeref`, `IReset`, `ISwap`, `IRunnable`, etc. which make it atom-like: ie it can be watched, derefed, reset, swapped on, and additionally, tracks its derefs, behave reactively, and so on.

Reactions are what give `r/atom`, `r/cursor`, and `r/wrap` their power.

`make-reaction` takes one argument, `f`, and an optional options map. The options map specifies what happens to `f`:

* `auto-run` (boolean) specifies whether `f` runs on change
* `on-set` runs when the reaction is `reset!`, before its watchers are notified
* `on-dispose` runs when the reaction is disposed (see below)
* `derefed` **TODO unclear**

Reactions are very useful when

* You need a way in which a component only updates based on part of the ratom state. (reagent/cursor can also be used for this scenario)
* When you want to combine two `ratoms` and produce a result
* You want the component to use some transformed value of `ratom`

Here's an example:
```clojure
 (def app-state (reagent/atom {:state-var-1 {:var-a 2
                                             :var-b 3}
                               :state-var-2 {:var-a 7
                                             :var-b 9}}))

 (def app-var2a-reaction (reagent.ratom/make-reaction
                          #(get-in @app-state [:state-var-2 :var-a])))


 (defn component-using-make-reaction []
   [:div
    [:div "component-using-make-reaction"]
    [:div "state-var-2 - var-a : " @app-var2a-reaction]])

```

The below example uses `reagent.ratom/reaction` macro, which provides syntactic sugar compared to 
using plain `make-reaction`:

```clojure
(let [username (reagent/atom "")
      password (reagent/atom "")
      fields-populated? (reagent.ratom/reaction (every? not-empty [@username @password]))]
 [:div "Is username and password populated ?" @fields-populated?])
```
Reactions are executed asynchronously, so be sure to call `flush` if you depend on reaction side effects.

### Disposing reactions

A reaction stays up to date while components or other reactions deref it
(or `add-watch` watches it). When the last of them goes away, the reaction is
disposed: it stops watching the atoms it derefs, drops its value and calls
`on-dispose`. `r/dispose!` does the same explicitly, e.g. to
stop a `run!` or `track!`.

A disposed reaction is like a new one, not dead:

* A deref outside a component or reaction (e.g. in an event handler) runs
  its function on every deref, without caching.
* A deref inside a component or reaction starts it again, so a component
  can stop derefing a reaction and deref it again later. `on-dispose` runs
  again when it is disposed the next time, so it should work when called
  more than once.
* A disposed `run!` or `track!` doesn't start running again by itself.

Disposing a reaction that components or reactions still deref leaves them
without updates until something derefs it again. Let the reaction be
disposed when they stop derefing it instead.

## The track function

`reagent.core/track` takes a function, and optional arguments for that function, and gives a derefable (i.e "atom-like") value, containing whatever is returned by that function. If the tracked function depends on a Reagent atom, it is called again whenever that atom changes – just like a Reagent component function. If the value returned by `track` is used in a component, the component is re-rendered when the value returned by the function changes.

In other words, `@(r/track foo x)` gives the same result as `(foo x)` – but in the first case, foo is only called again when the atom(s) it depends on changes.

Here's an example:

```clojure
(ns example.core
  (:require [reagent.core :as r]))
(defonce app-state (r/atom {:people
                              {1 {:name "John Smith"}
                               2 {:name "Maggie Johnson"}}}))

(defn people []
  (:people @app-state))

(defn person-keys []
  (-> @(r/track people)
      keys
      sort))

(defn person [id]
  (-> @(r/track people)
      (get id)))

(defn name-comp [id]
  (let [p @(r/track person id)]
    [:li
     (:name p)]))

(defn name-list []
  (let [ids @(r/track person-keys)]
    [:ul
     (for [i ids]
       ^{:key i} [name-comp i])]))
```

Here, the name-list component will only be re-rendered if the keys of the :people map changes. Every name-comp only renders again when needed, etc.

Use of track can improve performance in three ways:

1. It can be used as a cache for an expensive function, that is automatically updated if that function depends on Reagent atoms (or other tracks, cursors, etc).
2. It can also be used to limit the number of times a component is re-rendered. The user of track is only updated when the function’s result changes. In other words, you can use track as a kind of generalized, read-only cursor.
3. Every use of track with the same arguments will only result in one execution of the function. E.g the two uses of `@(r/track people)` in the example above will only result in one call to the people function (both initially, and when the state atom changes).

_Note:_ Compared to reactions, `reagent.ratom/reaction` and `track` are similar. The main differences are that track uses named functions and variables, rather than depending on closures, and that you don’t have to manage their creation manually (since tracks are automatically cached and reused).

_Note:_ The first argument to track should be a named function, i.e not an anonymous one. Also, beware of lazy data sequences: don’t use deref (i.e ”@”) with the for macro, unless wrapped in doall (just like in Reagent components, see [Derefs inside lazy sequences](#derefs-inside-lazy-sequences)).

### The track! function

`track!` works just like track, except that the function passed is invoked immediately, and continues to be invoked whenever any atoms used within it changes.

For example, given this function:

```clojure
(defn log-app-state []
  (prn @app-state))
```

you could use `(defonce logger (r/track! log-app-state))` to monitor changes to app-state. `log-app-state` would continue to run until you stop it, using `(r/dispose! logger)`.

### Watching a tracked value

The value returned by `track` can't be watched with `add-watch`: it is only a description of the function call, and its value is computed and kept up to date only while something reactive dereferences it. To watch a tracked value outside components, use `track!`. It returns a reaction that can be watched:

```clojure
(defn total [] (reduce + (vals @app-state)))

(defonce total-watcher (r/track! total))

(add-watch total-watcher :log
           (fn [_ _ old new] (js/console.log "total:" old "->" new)))

;; Components can still use the same value:
(defn total-view []
  [:div "Total: " @(r/track total)])

;; When done:
(r/dispose! total-watcher)
```

`track!` and `@(r/track total)` in components share the same cached computation, so `total` runs only once per change. Watches are called when Reagent processes queued updates (on the next animation frame, or on `r/flush`), so several changes before that are seen as one.

## Asynchronous data

Reactions and tracks compute their value synchronously, from the atoms they
dereference, when they run. There is no way for a reaction to provide its
value later, e.g. when a `fetch` resolves. Instead, start the asynchronous
work somewhere else, and store the result in an atom that reactions and
components read. Keep the loading and error states in the same atom, so the
UI can show them.

### re-frame

For application state, [re-frame](https://day8.github.io/re-frame/) is the
usual answer: an event handler (`reg-event-fx`) starts the request with an
effect, e.g. `:http-xhrio` from
[re-frame-http-fx](https://github.com/day8/re-frame-http-fx), and the success
and failure events store the result, or the error, in `app-db`. Components
read it through subscriptions. Route changes can dispatch the event that
loads the data for the new route.

### With plain Reagent atoms

Without re-frame, `track!` can start the request whenever its inputs change:

```clojure
(defonce user-id (r/atom 1))
(defonce user (r/atom {:status :loading}))

(defn load-user! [id]
  (swap! user assoc :status :loading)
  (-> (js/fetch (str "/api/users/" id))
      (.then #(.json %))
      (.then (fn [data]
               ;; Ignore the response if user-id changed while loading
               (when (= id @user-id)
                 (reset! user {:status :ok :value data}))))
      (.catch (fn [e]
                (when (= id @user-id)
                  (reset! user {:status :error :error e}))))))

;; Calls load-user! now, and again whenever user-id changes,
;; until stopped with (r/dispose! user-loader).
(defonce user-loader (r/track! #(load-user! @user-id)))

(defn user-view []
  (let [{:keys [status value error]} @user]
    (case status
      :loading [:p "Loading..."]
      :error [:p "Failed: " (str error)]
      :ok [:p (.-name value)])))
```

Only the dereferences that happen while the `track!` function runs are
recorded: `@user-id` in `load-user!` before the request starts makes the
loader depend on `user-id`, while the `@user-id` in the callbacks runs later
and only reads the current value. That check drops responses that arrive
after `user-id` has already changed. To also cancel the earlier request, pass
an `AbortController` signal to `fetch`.

Use `track!`, which runs eagerly, rather than starting the request in a
`reaction` or `track`: those are lazy, and dereferencing one outside a
component or another reaction can run the function, and start the request,
again.

### In components

For data that belongs to a single component, use React: an effect hook
(`useEffect`) in a [function component](ReactFeatures.md#function-components)
that starts the request and stores the result in a local ratom or state hook,
or, in React 19, `React.use` with [Suspense](ReactFeatures.md#suspense).

## Caveats of reactive derefs

Components, reactions and tracks find their dependencies by recording which
ratoms (and cursors, reactions, tracks) are dereferenced while their function
runs. Only derefs that actually happen during that run are recorded, which has
some consequences.

### Derefs inside lazy sequences

In development builds, this warning means a deref happened while Reagent was
turning a lazy sequence into React elements:

```
Warning: Reactive deref not supported in lazy seq, it should be wrapped in doall
```

```clojure
(def items (r/atom ["a" "b"]))
(def selected (r/atom 0))

(defn item-list []
  [:ul
   (for [[i item] (map-indexed vector @items)]
     ^{:key i}
     [:li {:class (when (= i @selected) "selected")} item])])
```

`for` and `map` return lazy sequences. The body doesn't run when `item-list`
runs, but later, whenever something first walks the sequence. That is not
necessarily inside the component's reactive context. (A sequence passed to a
child component is realized in the child's render, for example.) Reagent can't
reliably attribute these derefs to the right component, so it doesn't support
them:

- In development builds, the derefs inside the sequence are **not** registered
  as dependencies, and the warning is printed. Above, `item-list` re-renders
  when `items` changes (deref outside the `for`), but not when `selected`
  changes.
- Production builds skip the check, so whether the deref is tracked depends on
  where the sequence happens to be realized. Don't rely on it.

Fix it by making sure the derefs run during the render function:

```clojure
;; 1. Deref outside the lazy sequence (usually the clearest, and the deref
;;    only runs once instead of once per item)
(defn item-list []
  (let [sel @selected]
    [:ul
     (for [[i item] (map-indexed vector @items)]
       ^{:key i}
       [:li {:class (when (= i sel) "selected")} item])]))

;; 2. Realize the sequence immediately with doall
(defn item-list []
  [:ul
   (doall
     (for [[i item] (map-indexed vector @items)]
       ^{:key i}
       [:li {:class (when (= i @selected) "selected")} item]))])

;; 3. Build the elements eagerly, e.g. with into
(defn item-list []
  (into [:ul]
        (map-indexed (fn [i item]
                       [:li {:class (when (= i @selected) "selected")} item]))
        @items))
```

Note that a vector of elements (e.g. the result of `mapv`) can't be used as a
child directly, because Reagent would read it as a Hiccup form. Use `into` to
add the elements to the parent, as above.

The same applies to the functions given to `track` and `reaction`.

### Derefs in render props (functions React calls later)

Some React components take a function that they call to render part of their
content, a "render prop". The child function of a Context `Consumer` is a
common example:

```clojure
(def state (r/atom "initial"))

;; Doesn't update when state changes
(defn show-state []
  [:> Consumer {}
   (fn [v]
     (r/as-element [:div v " " @state]))])
```

React calls the function later, while rendering `Consumer`, after the
`show-state` render function has already returned. The deref isn't inside any
component's reactive context, so it isn't recorded: neither `show-state` nor
the `div` re-renders when `state` changes. This applies to any function given
to a React component that it calls to render something, whatever the prop is
called (`:children`, `:render`, `:renderItem`...).

Fix it by making sure the deref runs in some Reagent component's render
function:

```clojure
;; 1. Deref in the render function, before the render prop is created
(defn show-state []
  (let [s @state]
    [:> Consumer {}
     (fn [v]
       (r/as-element [:div v " " s]))]))

;; 2. Render a Reagent component from the render prop, and deref there.
;;    The component has its own reactive context, and only it re-renders
;;    when state changes.
(defn state-view [v]
  [:div v " " @state])

(defn show-state []
  [:> Consumer {}
   (fn [v]
     (r/as-element [state-view v]))])
```

For Context specifically, the `useContext` hook avoids the render prop
altogether (see [Context](ReactFeatures.md#context)):

```clojure
(defn show-state []
  (let [v (react/useContext my-context)]
    [:div v " " @state]))

;; Use with [:f> show-state], or with the function components compiler
```

### Conditional derefs in reactions

A reaction (or track) only depends on what it dereferenced the last time it
ran. A ratom or reaction that is dereferenced only in some branch becomes a
dependency the first time that branch runs. Because of how Reagent orders
updates, a reaction that started depending on another reaction this way can
run *before* that reaction has been updated, and see its previous value. The
reaction then runs again with the up-to-date value, so the final value is
correct, but the intermediate run sees an inconsistent state ("glitch").

Example, from [issue #568](https://github.com/reagent-project/reagent/issues/568):

```clojure
(def x (r/atom 0))
(def a (r/reaction (+ @x 10)))
(def b (r/reaction (- @a 10)))   ;; always equal to @x

(def z (r/reaction
         (let [x @x]
           (if (> x 0)
             (let [b @b]
               ;; x and b should always be equal here, but they aren't
               (+ x b))
             x))))

(defn app []
  [:span @z])
```

Calling `(swap! x inc)` repeatedly, with `app` mounted, the `(> x 0)`
branch sees these `[x b]` pairs:

```
[1 1] [2 1] [2 2] [3 2] [3 3] ...
```

After the first change, every change runs `z` twice: first with the old value
of `b`, then with the new one. The final value of `z` (and so what `app`
renders) is correct, but the intermediate run is a problem if the reaction has
side effects, or throws when given inconsistent values.

Component render functions are not affected in the same way: re-renders are
batched and run after the queued reactions have run, so a render function sees
the settled values.

The workaround is to deref the value unconditionally, outside the condition:

```clojure
(def z (r/reaction
         (let [x @x
               b @b]
           (if (> x 0)
             (+ x b)
             x))))
```

Now `b` is a dependency from the first run, and `z` sees `[1 1] [2 2] [3 3] ...`.
The trade-off is an extra dependency: `z` is also re-run when `b` changes while
the condition is false and `b` isn't needed. Usually that is cheap, but keep it
in mind if the reaction is expensive or `b` changes often.
