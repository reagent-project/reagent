# React Features

Most React features should be usable from Reagent, even if Reagent doesn't
provide functions to use them directly.

## [Fragments](https://reactjs.org/docs/fragments.html)

JSX:
```js
function example() {
  return (
    <React.Fragment>
      <ChildA />
      <ChildB />
      <ChildC />
    </React.Fragment>
  );
}
```

Reagent:
```cljs
(defn example []
  [:<>
   [child-a]
   [child-b]
   [child-c]])
```

Reagent syntax follows [React Fragment short syntax](https://reactjs.org/docs/fragments.html#short-syntax).

## [Context](https://reactjs.org/docs/context.html)

```cljs
(defonce my-context (react/createContext "default"))

(def Provider (.-Provider my-context))
(def Consumer (.-Consumer my-context))

(rdom/render
  [:> Provider {:value "bar"}
   [:> Consumer {}
    (fn [v]
      (r/as-element [:div "Context: " v]))]]
  container)
```

[Context example project](../examples/react-context/src/example/core.cljs)
better explains how
`:>` or `adapt-react-class` convert the properties to JS objects,
and shows how to use Cljs values with context.

Ratoms dereferenced inside the `Consumer` child function are not tracked: React
calls the function outside the reactive context of the component that created
it, so it doesn't re-render when they change. Deref them in the component's
render function, render a Reagent component from the function (e.g.
`(r/as-element [my-component v])`), or use the `useContext` hook below. See
[Derefs in render props](ManagingState.md#derefs-in-render-props-functions-react-calls-later).

Alternatively you can use the [static contextType property](https://reactjs.org/docs/context.html#classcontexttype)

```cljs
(defonce my-context (react/createContext "default"))

(def Provider (.-Provider my-context))

(defn show-context []
  (r/create-class
   {:context-type my-context
    :reagent-render (fn []
                      [:p (.-context (reagent.core/current-component))])}))

;; Alternatively with metadata on a form-1 component:
;;
;; (def show-context
;;   ^{:context-type my-context}
;;   (fn []
;;     [:p (.-context (reagent.core/current-component))]))

(rdom/render
  [:> Provider {:value "bar"}
   [show-context]]
  container)
```

Context value can also be retrieved using `useContext` hook:

```cljs
(defn show-context []
  (let [v (react/useContext my-context)]
    [:p v]))

(rdom/render
  [:> Provider {:value "bar"}
   [:f> show-context]]
  container)
```

Tests contain example of using old React lifecycle Context API (`context-wrapper` function):
[tests](https://github.com/reagent-project/reagent/blob/master/test/reagenttest/testreagent.cljs#L1159-L1168)

## [Error boundaries](https://reactjs.org/docs/error-boundaries.html)

[Relevant method docs](https://reactjs.org/docs/react-component.html#static-getderivedstatefromerror)

You can use `getDerivedStateFromError` (since React 16.6.0 and Reagent 0.9) (and `ComponentDidCatch`) lifecycle method with `create-class`:

FIXME: React 18 Concurrent Mode / React 19: It looks like component-did-catch
only works if get-derived-state-from-error modifies component React state?

```cljs
(defn error-boundary [comp]
  (let [error (r/atom nil)]
    (r/create-class
      {:component-did-catch (fn [this e info])
       :get-derived-state-from-error (fn [e]
                                            (reset! error e)
                                            #js {})
       :reagent-render (fn [comp]
                          (if @error
                            [:div
                             "Something went wrong."
                             [:button {:on-click #(reset! error nil)} "Try again"]]
                            comp))})))
```

Alternatively, one could use React state instead of RAtom to keep track of error state, which
can be more obvious with the new `getDerivedStateFromError` method:

```cljs
(defn error-boundary [comp]
  (r/create-class
    {:constructor (fn [this props]
                    (set! (.-state this) #js {:error nil}))
     :component-did-catch (fn [this e info])
     :get-derived-state-from-error (fn [error] #js {:error error})
     :render (fn [this]
               (r/as-element
                 (if-let [error (.. this -state -error)]
                   [:div
                    "Something went wrong."
                    [:button {:on-click #(.setState this #js {:error nil})} "Try again"]]
                   comp)))}))
```

As per React docs, `getDerivedStateFromError` is what should update the state
after error, it can be also used to update RAtom as in Reagent the Ratom is available
in function closure even for static methods. `ComponentDidCatch` can be used
for side-effects, like logging the error.

## [Function components](https://reactjs.org/docs/components-and-props.html#function-and-class-components)

JavaScript functions are valid React components, but Reagent implementation
by default turns the ClojureScript functions referred in Hiccup-vectors to
Class components.

However, some React features, like Hooks, only work with Functional components.
There are several ways to use functions as components with Reagent:

Calling `r/create-element` directly with a ClojureScript function doesn't
wrap the component in any Reagent wrappers, and will create functional components.
In this case you need to use `r/as-element` inside the function to convert
Hiccup-style markup to elements, or just return React Elements yourself.
You also can't use Ratoms here, as Ratom implementation requires that the component
is wrapped by Reagent.

`:r>` shortcut can be used to create components similar to `r/create-element`, and the children Hiccup forms
are converted to React element automatically.

Using `adapt-react-class` or `:>` is also calls `create-element`, but that
also does automatic conversion of ClojureScript parameters to JS objects,
which isn't usually desired if the component is ClojureScript function.

New way is to configure Reagent Hiccup-compiler to create functional components:
[Read Compiler documentation](./ReagentCompiler.md)

`:f>` shortcut can be used to create function components from Reagent components (functions),
where both RAtoms and Hooks work.

## [Hooks](https://reactjs.org/docs/hooks-intro.html)

```cljs
;; This is used with :f> so both Hooks and RAtoms work here
(defn example []
  (let [[count set-count] (react/useState 0)]
    [:div
     [:p "You clicked " count " times"]
     [:button
      {:on-click #(set-count inc)}
      "Click"]])))

(defn root []
  [:div
   [:f> example]])
```

### Pre 1.0 workaround

NOTE: This section still refers to workaround using Hooks inside
class components, read the previous section to create functional components.

Hooks can't be used inside class components, and Reagent implementation creates
a class component from every function (i.e. Reagent component).

However, you can use React components using Hooks inside Reagent, or use
[hx](https://github.com/Lokeh/hx) components inside Reagent. Also, it is
possible to create React components from Reagent quite easily, because React
function component is just a function that happens to return React elements,
and `r/as-element` does just that:

```cljs
;; This is React function component. Can't use Ratoms here!
(defn example []
  (let [[count set-count] (react/useState 0)]
    (r/as-element
      [:div
       [:p "You clicked " count " times"]
       [:button
        {:on-click #(set-count inc)}
        "Click"]])))

;; Reagent component
(defn reagent-component []
  [:div
   ;; Note :> to use a function as React component
   [:> example]])
```

If you need to pass RAtom state into these components, dereference them in
the Reagent components and pass the value (and if needed, function to update them)
as properties into the React function component.

## [Portals](https://reactjs.org/docs/portals.html)

```cljs
(defn reagent-component []
  (let [el (.. js/document (getElementById "portal-el"))]
    (react-dom/createPortal (r/as-element [:div "foo"]) el)))
```

## [Server-Side Rendering (SSR)](https://react.dev/reference/react-dom/server)

See [Server Side Rendering](./ServerSideRendering.md)

```cljs
(reagent.dom.server/render-to-string
   (reagent.core/as-element [main-component]))
```

## [Hydrate](https://reactjs.org/docs/react-dom.html#hydrate)

```cljs
(react-dom/hydrate (r/as-element [main-component]) container)
```

## Component classes

For interop with React libraries, you might need to pass Component classes to other components as parameter. If you have a Reagent component (a function) you can use `r/reactify-component` which creates a Class from the function. With a [function components compiler](./ReagentCompiler.md) (`{:function-components true}`), it creates a React function component instead, so the Reagent component can also use React hooks.

If the parent Component awaits classes with some custom methods or properties, you need to be careful and probably should use `r/create-class`. In this case you don't want to use `r/reactify-component` with a function (even if the function returns a class) because `r/reactify-component` wraps the function in another Component class, and parent Component doesn't see the correct class.

```cljs
;; Correct way
(def editor
  (r/create-class
    {:get-input-node (fn [this] ...)
     :reagent-render (fn [] [:input ...])})))

[:> SomeComponent
 {:editor-component editor}]

;; Often incorrect way
(defn editor [parameter]
  (r/create-class
    {:get-input-node (fn [this] ...)
     :reagent-render (fn [] [:input ...])})))

[:> SomeComponent
 {:editor-component (r/reactify-component editor)}]
```

In the latter case, `:editor-component` is a Reagent wrapper class component, which doesn't have the `getInputNode` method and is rendered using the Component created by `create-class` and which has the method.


If you need to add static methods or properties, you need to modify `create-class` return value yourself. The function handles the built-in static-methods (`:childContextTypes :contextTypes :contextType :getDerivedStateFromProps :getDerivedStateFromError`), but not others.

```cljs
(let [klass (r/create-class ...)]
  (set! (.-static-property klass) "foobar")
  (set! (.-static-method klass) (fn [param] ...))
  klass)
```

## [Suspense](https://react.dev/reference/react/Suspense)

`React.Suspense` itself should work the same as in React itself. Just use
`r/as-element` to provide the fallback element. This will be enough when
you just need to provide fallbacks for some components from JS libs
which use suspending.

In React 19, a component suspends with `React.use`: it takes a Promise, and
returns its value once it has resolved. Until then, React shows the nearest
Suspense fallback, and if the Promise is rejected, the nearest error
boundary. `React.use` can only be called in function components, e.g.
components defined with `r/defc`.

The Promise must stay the same between renders: a new Promise created during
render would suspend again on every render. One way is to keep it in a ratom,
and replace it when other data should be shown:

```cljs
(defn fetch-user [id]
  (-> (js/fetch (str "/api/users/" id))
      (.then (fn [res] (.json res)))))

(defonce user (r/atom (fetch-user 1))) ; Promise for the shown user

(defn show-user! [id]
  (reset! user (fetch-user id)))

(r/defc user-view []
  (let [data (react/use (hooks/use-deferred-value @user))]
    [:p (.-name data)]))

(defn user-page []
  [:<>
   [:button {:on-click #(show-user! 2)} "Next user"]
   [:> react/Suspense {:fallback (r/as-element [:p "Loading..."])}
    [user-view]]])
```

The component always uses the newest Promise, so a response to an earlier
request arriving late is ignored. To create the Promise automatically when
other ratoms change, see [`track!`](ManagingState.md#the-track-function-1) and
[Asynchronous data](ManagingState.md#asynchronous-data). Ratom changes aren't React transitions,
so without `hooks/use-deferred-value` (`reagent.hooks`, React
`useDeferredValue`) a new Promise would suspend the component
again and replace the shown user with the fallback. With it, React keeps
showing the previous user until the new one has loaded.

In React 18 there is no `React.use`, and a component suspends by throwing a
Promise (not recommended by React docs). It needs to throw the same Promise
object while loading is in progress. When the Promise resolves, the
component is re-rendered automatically:

```cljs
(def data #js {:current nil})

(def slow-data-request (js/Promise. (fn [resolve _reject]
                                      (js/setTimeout (fn []
                                                       (set! (.-current data) "ready!")
                                                       (resolve))
                                                     2000))))

(defn slow-component []
  (when (nil? (.-current data))
    (throw slow-data-request))
  [:div (.-current data)])

(defn simple-component []
  [:div
   [:> react/Suspense
    {:fallback (r/as-element [:div "loading"])}
    [slow-component]]])
```

## [DangerouslySetInnerHTML](https://react.dev/reference/react-dom/components/common#dangerously-setting-the-inner-html)

Use `reagent.core/unsafe-html` to wrap the values.

```clj
[:div {:dangerouslySetInnerHTML (r/unsafe-html "<img .../>")}]
```

See [Security](./Security.md)

## [StrictMode](https://react.dev/reference/react/StrictMode)

(React 18/19 Concurrent Mode, i.e. createRoot)

React StrictMode should help with finding bugs in your React components. With
Reagent this unfortunately might not be helpful.

> Your components will re-render an extra time to find bugs caused by impure rendering.
> [Fixing bugs found by double rendering in development ](https://react.dev/reference/react/StrictMode#fixing-bugs-found-by-double-rendering-in-development)

[React v18, New Strict Mode Behaviors](https://react.dev/blog/2022/03/29/react-v18#new-strict-mode-behaviors)

In Reagent, triggering a side-effects from render functions has been somewhat
common use, though it is not recommended in React. The Reagent demo site timer-component
for example uses `js/setTimeout` directly in the render function to trigger
`seconds-elapsed` update every second. This is a side-effect and using `StrictMode`
causes the `js/setTimeout` to be called twice, making the timer run double speed.

If you want to follow React best-practices you can enable StrictMode in your
application but you then need to be careful to see you trigger such
side-effects using `useEffect` hook or similar methods.

## [Activity](https://react.dev/reference/react/Activity)

(React 19.2+)

`<Activity mode="hidden">` hides its children but keeps their state, and
shows them again with `mode="visible"`:

```cljs
(defn tabs []
  (let [tab (r/atom :a)]
    (fn []
      [:div
       [:button {:on-click #(reset! tab :a)} "A"]
       [:button {:on-click #(reset! tab :b)} "B"]
       [:> react/Activity {:mode (if (= :a @tab) "visible" "hidden")}
        [tab-a]]
       [:> react/Activity {:mode (if (= :b @tab) "visible" "hidden")}
        [tab-b]]])))
```

React runs the effect cleanups of hidden components, as if they were
unmounted, and runs the effects again when they are shown. Reagent
components follow the same pattern:

- A hidden component doesn't watch ratoms, so ratom changes don't re-render
  it. When it is shown again, it re-renders with the current ratom values.
- Component state is kept: form-2 setup and `r/create-class`
  `:get-initial-state` don't run again, so ratoms created there (and
  `r/state`, `useState`) keep their values.
- `with-let` values are not kept. `finally` runs when hidden, and the
  bindings are evaluated again when shown, so a ratom created in the bindings
  starts again from its initial value. If the component re-renders while
  hidden (e.g. its parameters change), each render evaluates the bindings and
  runs `finally` right away, like a render outside a reactive context.

  This is intended: the bindings and `finally` are one lifetime, like the
  setup and cleanup of a React effect. Reagent can't know if a hidden
  component will ever be shown again, so the cleanup has to run when it is
  hidden, and then the values it cleaned up can't be used again. This also
  applies to a `with-let` without `finally`: reactions in the bindings (e.g.
  `reaction`, `track` or a re-frame subscription) are disposed when nothing
  watches them, which runs their `:on-dispose` cleanup.
- `:component-will-unmount` runs when hidden and `:component-did-mount` when
  shown again, like React class components.

For local state that should survive hiding, create the ratom in a form-2
component instead of `with-let`:

```cljs
;; open? keeps its value when the Activity is hidden and shown again.
(defn panel []
  (let [open? (r/atom false)]
    (fn []
      [:div
       [:button {:on-click #(swap! open? not)} "Toggle"]
       (when @open? [:p "Details"])])))

;; open? is back to false after the Activity is hidden and shown again.
(defn panel-with-let []
  (r/with-let [open? (r/atom false)]
    [:div
     [:button {:on-click #(swap! open? not)} "Toggle"]
     (when @open? [:p "Details"])]))
```

In Reagent 2.0.1 and older, components stopped updating from ratom changes
after their `Activity` was hidden and shown again.
