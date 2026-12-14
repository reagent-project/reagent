# Controlled inputs

Reagent uses async rendering which causes problems with controlled inputs. If
the input element is created directly by Reagent (i.e. `[:input ...]` in hiccup), [a
workaround](https://github.com/reagent-project/reagent/blob/master/src/reagent/impl/input.cljs)
can be applied, but if the input is created by JS library (i.e. JSX `<input>`
or React `create-element`), Reagent doesn't see
the element so the workaround can't be applied.

Due to async rendering, the DOM update doesn't occur during the event handler,
but some time later. In certain cases, like when the cursor is not at the end
of the input, updating the DOM input value causes the cursor to move to the
end of the input. Without async rendering, browsers probably implement logic
to keep the cursor position if the value is updated during event handler.

Reagent workaround works by changing the React input element into
uncontrolled input (i.e. the DOM value is not updated by React). Instead
Reagent will update DOM itself if the Reagent input value property changes.
This enables Reagent to check the cursor position before updating the
value, and if needed, save and restore the cursor position
after updating the value.

## Async state updates

`:on-change` can update the state on a later tick, e.g. with re-frame
`dispatch`. While the state lags behind the typed text, Reagent doesn't write
the older values back to the input, also when something else re-renders the
input meanwhile (e.g. its parent). Reagent only writes the value to the input
when the input renders a new value that `:on-change` didn't report, e.g. when
the application clears the input. After the input loses focus (and the next
render), Reagent forgets the values `:on-change` reported, so a render of an
older value after that is written, and the following renders catch up.

## Rejecting a change

If `:on-change` keeps the state unchanged, the typed text stays in the input.
Reagent can't tell this apart from state that is updated later (e.g. a re-frame
event queue that is busy for longer than a frame), and writing the rendered
value back then would lose the keys typed meanwhile. To reject a change,
call `r/reject-change!` with the event in `:on-change`. It puts the value the
input had before the change back into the input:

```clojure
[:input {:value @state
         :on-change (fn [e]
                      (let [v (.. e -target -value)]
                        (if (re-matches #"\d*" v)
                          (reset! state v)
                          (r/reject-change! e))))}]
```

This works also when the state is updated later. With re-frame, validate in
`:on-change` (the event handler doesn't see the input) and only dispatch
accepted values:

```clojure
[:input {:value @(rf/subscribe [:digits])
         :on-change (fn [e]
                      (let [v (.. e -target -value)]
                        (if (re-matches #"\d*" v)
                          (rf/dispatch [:set-digits v])
                          (r/reject-change! e))))}]
```

`:on-change` can also write a value into the input itself, e.g. the last
accepted value. Don't write the value from the last render (e.g. a value
captured when the component rendered), or state that is updated later: with
keys typed since, it is older than the input, and writing it loses them.

## Transforming a change

If `:on-change` changes the typed text (e.g. upper-cases or filters it) and
updates the state synchronously, putting the transformed value into the state
is enough: Reagent writes it when the input renders. Call
`r/transform-change!` with the event and the transformed value when:

- the state is updated later (e.g. re-frame `dispatch`). Otherwise the later
  render of the transformed value looks like a new value from the application,
  and writing it loses the keys typed meanwhile.
- the transformed value equals the current state (e.g. a dropped character).
  Nothing is rendered then, and the typed text would stay.

`r/transform-change!` writes the value into the input during `:on-change`,
keeps the cursor at the same distance from the end of the text, and treats
later renders of it as the state catching up:

```clojure
[:input {:value @(rf/subscribe [:code])
         :on-change (fn [e]
                      (let [v (str/upper-case (.. e -target -value))]
                        (r/transform-change! e v)
                        (rf/dispatch [:set-code v])))}]
```

As with rejecting, transform in `:on-change`, not in the re-frame event
handler: Reagent only knows about values `:on-change` reported.

When `:on-change` rejects, transforms or writes a value, Reagent keeps the
cursor where the key was typed (its distance from the end of the text),
unless `:on-change` moves it somewhere other than the end of the text.
Reagent can't tell a cursor that `:on-change` put at the end apart from the
browser moving it there when the value is written. To put the cursor at the
end, move it after the event, e.g. with `r/after-render`.

## Development-build warning

In development builds, Reagent logs a warning once per input if, a second
after the input loses focus, it still shows text that its `:value` doesn't
have. That usually means `:on-change` rejects or transforms a change by
keeping the state unchanged. The warning never changes the input. State that
is updated very slowly, or a value kept on purpose (e.g. `"1."` while the
state holds the number `1`), can trigger it too.

## Existing apps: reverting rejected changes

Apps and libraries written for Reagent 2.0.1 or before may reject a change
by keeping the state unchanged, e.g. validation in a re-frame event handler, or
re-com's `input-text` with `:validation-regex`. To have Reagent revert such
changes again, install a settled function (experimental). Reagent then puts
the rendered value back into the input once all pending state updates have
landed, instead of after a fixed delay, so a lagging update isn't mistaken
for a rejected change. The rejected text is visible until then, usually a
frame.

With re-frame, call `reagent.re-frame/install!` once at startup. It reverts
once re-frame's event queue is idle. Reagent doesn't depend on re-frame:
require the namespace only in an app that has re-frame.

```clojure
(ns app.main
  (:require [reagent.re-frame]))

(defn init []
  (reagent.re-frame/install!)
  ...)
```

Without re-frame, if every controlled input's state is updated synchronously
in `:on-change` (`reset!` or `swap!` on a ratom or cursor):

```clojure
(r/set-input-settled-fn! (fn [done] (done)))
```

Don't use that in a re-frame app: a `dispatch` would look like a rejected
change.

The settled function applies to every controlled input in the app. Updating
the state with `reset!`/`swap!` or with re-frame `dispatch` works. With
`dispatch`, rejecting or transforming the value in `:on-change` (with
`r/reject-change!` or `r/transform-change!`) so that it matches the value the
event handler stores works best. Don't store an input's value from a
`setTimeout` or an IO callback (e.g. the response to a request), or from
re-frame effects that do that (`:dispatch-later`, HTTP effects): the settled
function can't see such pending updates, so the input is reverted before the
update lands and keys are lost, also in inputs that use `r/reject-change!` or
`r/transform-change!`.

## Known issues

- If `:on-change` transforms the value (e.g. upper-cases it) and updates the
  state asynchronously without `r/transform-change!`, fast typing can lose
  keys: Reagent can't tell the transformed value apart from a new value set by
  the application. Call `r/transform-change!`, see
  [Transforming a change](#transforming-a-change).
- If `:on-change` rejects a change by keeping the state unchanged, the typed
  text stays in the input, but not in the state. Call `r/reject-change!`, see
  [Rejecting a change](#rejecting-a-change).
- If `:on-change` transforms the typed text back to the current state (e.g.
  drops a typed `0`), nothing is rendered and the typed text stays, as with a
  rejected change. Call `r/transform-change!`.
- `email` and `number` inputs don't have the Selection API, so Reagent can't
  restore the cursor when it writes a different value to them. If
  `:on-change` changes the typed value of such an input, the cursor moves to
  the end. Typing with the value stored as-is works.

## Trying it out

The Reagent repository has a test page with a controlled input for each of
these cases, with notes on what to try and which known issues to expect
([source](https://github.com/reagent-project/reagent/blob/master/test/reagenttest/e2e/inputs.cljs)).
The same page is used by browser tests that type into it with real keyboard
and IME input
([e2e/inputs.spec.js](https://github.com/reagent-project/reagent/blob/master/e2e/inputs.spec.js)).
To open it, in a checkout of the repository (needs Node and Java):

```bash
npm ci
npm run e2e:page
```

Then open http://127.0.0.1:8091.

## JS libraries

If a JS component (e.g. a text field from a component library) renders the
input element, Reagent only sees the component and the workaround isn't
applied. Such a controlled input behaves badly even when `:on-change` updates
a ratom synchronously: the cursor jumps to the end when typing in the middle,
fast typing loses keys, and IME input (e.g. Korean or Chinese) doubles letters.
The test page under [Trying it out](#trying-it-out) shows this, next to the
same component with Reagent's input passed to it.

For JS libraries, usually the best solution is if the library provides an option to
use custom component to create the input element, which enables
Reagent to create the input element:

- [Material UI](./examples/material-ui.md)
- [Smooth UI](./examples/smooth-ui.md)

## React-native

ReactNative has its own `TextInput` component. Similar workaround can't be (at least easily) implemented in ReactNative, as the component doesn't provide similar API as DOM Inputs to control the selection. Currently best option is to use uncontrolled inputs (`default-value` and `on-change`). If you also need to update the input value from your code, you could change to Input component React key to force recreation of the component:

```clj
[:> TextInput
 {:key @k
  :default-value @v
  :on-change ...}]
  
 (reset! v "foo")
 (swap! k inc)
;; When key changes, old component is unmounted and new one created, and the new component will use the new default-value
```

(Similar workaround can be also used with DOM inputs)
