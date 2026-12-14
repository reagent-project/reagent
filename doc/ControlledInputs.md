# Controlled inputs

A controlled input is an `:input` or `:textarea` with `:value` and
`:on-change`. In `:on-change`, store the typed text in the state, with
`reset!`/`swap!` on a ratom or with re-frame `dispatch`:

```clojure
[:input {:value @state
         :on-change #(reset! state (.. % -target -value))}]
```

While the user types, the text in the input is what counts. Reagent writes
`:value` into the input only when the input renders a value that
`:on-change` didn't store, e.g. when the application clears the input.

Unlike React, Reagent doesn't put `:value` back when `:on-change` leaves the
state unchanged: the typed text stays in the input (Preact and Solid work the
same way). To reject a change or to show something other than what was
typed, say so in `:on-change`:

- [`r/reject-change!`](#rejecting-a-change) puts back the text the input had
  before the change.
- [`r/transform-change!`](#transforming-a-change) shows a transformed value
  instead, e.g. upper-cased.

## Upgrading from 2.0.1

Reagent 2.0.1 and before put the rendered `:value` back into the input a
moment after a change that `:on-change` didn't store. When the state was
updated later (e.g. re-frame `dispatch` with a busy event queue), that lost
keystrokes ([#676](https://github.com/reagent-project/reagent/issues/676)), so it
was removed. An input whose `:value` doesn't change after a change now keeps
the typed text, which the state doesn't have: **what the user sees is no
longer what your app stores or submits.**

Find the inputs that relied on the revert and pick a fix:

| Your input | Fix |
|---|---|
| Validates in `:on-change` and doesn't store a rejected value | Call `r/reject-change!` for the rejected value. |
| Validates in a re-frame event handler | Validate in `:on-change` and call `r/reject-change!` (example below), or call `reagent.re-frame/install!`. |
| re-com `input-text` with `:validation-regex`, or another library whose `:on-change` you can't change | Call `reagent.re-frame/install!` (or [another settled function](#existing-apps-reverting-rejected-changes)). |
| Truncates to a maximum length | Use the native `:max-length` attribute, or `r/transform-change!`. |
| Transforms the text (upper-cases, filters) and stores it synchronously | Nothing to do, unless the result can equal the current state (e.g. a dropped character): then `r/transform-change!`. |
| Transforms the text and stores it later (`dispatch`), or transforms in the event handler | Transform in `:on-change` with `r/transform-change!`, and store exactly that value. |
| Has an `:on-change` that does nothing, to make the input read-only | Use `:read-only`. |

Development builds [warn](#development-build-warning) about inputs that
still show text their `:value` doesn't have after they lose focus. Tests that
type a rejected value and check that it was reverted now see the typed text.

## Rejecting a change

To reject a change, call `r/reject-change!` with the event in `:on-change`.
It puts the text the input had before the change back into it:

```clojure
[:input {:value @state
         :on-change (fn [e]
                      (let [v (.. e -target -value)]
                        (if (re-matches #"\d*" v)
                          (reset! state v)
                          (r/reject-change! e))))}]
```

This also works when the state is updated later. With re-frame, validate in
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

If the validation needs data from the app state, get it in the component
with a subscription, so that `:on-change` can use it.

## Transforming a change

If `:on-change` changes the typed text (e.g. upper-cases or filters it) and
stores it synchronously, storing the transformed value is enough: Reagent
writes it when the input renders. Call `r/transform-change!` with the event
and the transformed value when:

- the state is updated later (e.g. re-frame `dispatch`). Otherwise the later
  render of the transformed value looks like a new value from the
  application, and writing it loses the keystrokes typed meanwhile.
- the transformed value equals the current state (e.g. a dropped character).
  Nothing is rendered then, and the typed text would stay.

`r/transform-change!` writes the value into the input during `:on-change`.
Store exactly that value:

```clojure
[:input {:value @(rf/subscribe [:code])
         :on-change (fn [e]
                      (let [v (str/upper-case (.. e -target -value))]
                        (r/transform-change! e v)
                        (rf/dispatch [:set-code v])))}]
```

Transform in `:on-change`, not in the re-frame event handler: Reagent only
knows about the values `:on-change` sees.

### IME composition

While an IME composes text (e.g. Chinese pinyin, where `ni hao` becomes
`你好`), `:on-change` sees the composition text. Changing it (e.g.
upper-casing the pinyin letters), with `r/transform-change!` or through the
state, breaks the composition. Store the text as typed while
`(.. e -nativeEvent -isComposing)` is true; the next change after the
composition transforms the whole text:

```clojure
:on-change (fn [e]
             (let [v (.. e -target -value)]
               (if (.. e -nativeEvent -isComposing)
                 (rf/dispatch [:set-code v])
                 (let [t (str/upper-case v)]
                   (r/transform-change! e t)
                   (rf/dispatch [:set-code t])))))
```

Setting the input's value yourself in `:on-change`
(`(set! (.. e -target -value) v)`) works like `r/transform-change!`. Don't
set a value from the last render (e.g. captured when the component
rendered), or from state that is updated later: if keystrokes were typed since,
it is older than the input, and writing it loses them.

### Cursor

When `:on-change` rejects or transforms a change, the cursor stays where the
key was typed: at the same distance from the end of the text. If a key
replaced a selected range and the change is rejected, the text comes back
but the selection doesn't: the cursor is put where the range ended. To put the
cursor somewhere else, e.g. at the end, do it after the event:

```clojure
(let [node (.-target e)
      v (str/upper-case (.-value node))]
  (r/transform-change! e v)
  (r/after-render #(.setSelectionRange node (count v) (count v))))
```

## Development-build warning

In development builds, Reagent logs a warning once per input if, a second
after the input loses focus, it still shows text that its `:value` doesn't
have:

```text
A controlled input (name) shows "1x2" but its :value is "12". ...
```

That usually means `:on-change` rejects or transforms a change by keeping
the state unchanged; see [Upgrading from 2.0.1](#upgrading-from-201). The
warning never changes the input. It can miss inputs: it only checks after the
input loses focus, and not if the input is unmounted first (e.g. a form that
is closed on submit). State that is updated more than a second after the
input loses focus, or text kept on purpose (e.g. `"1."` while the state
holds the number `1`), can trigger it too. To avoid that, keep the text as
typed in the state (e.g. `"1."`) and parse it where the number is used.

## Existing apps: reverting rejected changes

Code written for Reagent 2.0.1 or before may reject a change by keeping the
state unchanged, e.g. validation in a re-frame event handler, or re-com's
`input-text` with `:validation-regex`. To have Reagent revert such changes
again, install a *settled function* (experimental): a function that tells
Reagent when the app has applied all the state updates it has queued.
Reagent then puts the rendered `:value` back into an input that shows
something else, once those updates have been applied, instead of after a
fixed delay like 2.0.1. A lagging update isn't mistaken for a rejected
change. The rejected text is visible until then, usually for a frame.

With re-frame, call `reagent.re-frame/install!` once at startup. It reverts
once re-frame's event queue is idle (also after `dispatch-sync`). Reagent
doesn't depend on re-frame: require the namespace only in an app that has
re-frame. `reagent.re-frame` reads re-frame's internal router state (tested
with re-frame 1.4.7), and `reagent.re-frame/uninstall!` removes it.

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

Don't use that in an app that uses re-frame `dispatch` for any input: the
dispatch would look like a rejected change.

The settled function applies to every controlled input in the app:

- Works: state updated with `reset!`/`swap!` in `:on-change`, or with
  re-frame `dispatch` or `dispatch-sync`. With `dispatch`, rejecting or
  transforming in `:on-change` (with `r/reject-change!` or
  `r/transform-change!`) so that the value matches what the event handler
  stores works best.
- **Loses keystrokes:** an input whose value is stored later in a way the settled
  function can't see: a debounced dispatch, a `setTimeout`, an IO callback
  (e.g. the response to a request), or re-frame effects that do that
  (`:dispatch-later`, HTTP effects). The input is reverted before the update
  lands. This also happens in inputs that use `r/reject-change!` or
  `r/transform-change!`, and doesn't happen without a settled function.
- Reverted too: text kept on purpose (e.g. `"1."` while the state holds the
  number `1`), and keystrokes typed after a rejected one before the revert (the
  whole text `"1x2"` is rejected). IME composition text (e.g. Korean) that is
  rejected is reverted in the middle of the composition, as in 2.0.1.

## Known issues

- A new value from the application that equals a value typed earlier, while
  the state still lags behind, isn't written. For example, with re-frame
  and a busy event queue, the user types `x`, Backspace and `hi`, and
  presses Enter, whose event handler clears the text. When the queued events
  have run, the input renders the empty value, which Reagent takes for the
  state catching up with the empty text typed earlier. The input keeps
  showing `hi` while the state is empty. Reagent sees the same values as
  when the state really lags behind, so it can't tell. A
  [settled function](#existing-apps-reverting-rejected-changes) (e.g.
  `reagent.re-frame/install!`) fixes this: once the queue is idle, the input
  is cleared.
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

## How it works

Reagent renders asynchronously: the DOM is updated some time after the
event handler, not during it. Writing a value into an input moves the cursor
to the end, so a controlled input that React updates later would make the
cursor jump when typing in the middle, and could lose keystrokes typed before the
render.

So Reagent turns its controlled inputs into uncontrolled React inputs (React
doesn't write the value) and writes the value itself when the input renders
a new one, keeping the cursor at the same distance from the end
([source](https://github.com/reagent-project/reagent/blob/master/src/reagent/impl/input.cljs)).
It remembers the values `:on-change` has seen until the state catches up:
while the state lags behind the typed text (e.g. a busy re-frame event
queue), renders of those older values, also when something else re-renders
the input (e.g. its parent), aren't written. After the input loses focus and
renders again, Reagent forgets them: if a slow update lands after that, the
input can briefly show an older value before the following renders catch up.

## JS libraries

If a JS component (e.g. a text field from a component library) renders the
input element, Reagent only sees the component and the workaround isn't
applied. Such a controlled input behaves badly even when `:on-change` updates
a ratom synchronously: the cursor jumps to the end when typing in the middle,
fast typing loses keystrokes, and IME input (e.g. Korean or Chinese) doubles letters.
`r/reject-change!` and `r/transform-change!` don't work there either (they
only warn). The test page under [Trying it out](#trying-it-out) shows this,
next to the same component with Reagent's input passed to it.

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
