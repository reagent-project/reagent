# Reaction design notes and findings

Started 2026-12-17. A working list for `src/reagent/ratom.cljs`: design decisions that aren't obvious from the code, and findings that aren't worth an issue but that we may run into later. Update or remove entries as they are fixed.

The rules for when a `run!` runs (synchronously, deferred, or in the fallback flush) are in the comment next to the counters at the top of `ratom.cljs`. They aren't repeated here.

## What we promise after an exception

Written 2026-12-17, after the #728 review turned up many findings about throwing reactions. A working position, not documented for users.

History: the docs and the CHANGELOG say nothing about what a reaction does after it throws. The tests do: `exception-recover` and `exception-recover-indirect` came with "Make sure reactions continue to run after throw" (9631021, April 2016), and e128117 added the caught-error mechanism. So the original intent was that a `run!` or reaction that throws runs again when its dependencies change, in the simple cases.

Error boundaries don't make this unnecessary. A remount gives each component a new reaction, so recovery of a component is mostly React's job. But the reactions that components share live outside the tree (re-frame subscriptions in their cache, tracks, `def`'d reactions), and the remounted tree derefs the same objects: one left dirty or stuck stays broken.

Three levels, and we commit to the first two:

1. **A throw doesn't damage bystanders.** Global state (the queue, the counters, the pending runs) stays consistent, and reactions that didn't throw still run. Bugs here are worth fixing: the damage reaches code that did nothing wrong and survives a remount. #731 and the rescheduling in `flush!` are of this kind.
2. **The reaction that threw runs again when what it derefed changes.** The 2016 promise. #728 extends it to what the failed run derefed before it threw.
3. **Exact behaviour around a throw**: how many times something runs, in what order, where the error comes out. Not promised. A finding of this kind goes to "Known gaps" below, not to an issue, unless it also breaks level 1 or 2.

Notes:

- The #568 fix reduces the need for level 2: a reaction throwing on inconsistent values was a consequence of the glitch, and with consistent values there are fewer transient throws to recover from.
- In the #728 review (2026-12-16/17), every regression found needed either a throw or a reaction cycle: the lost dependency, the Suspense disposal and the scheduling gap need a throw, the stack overflow needs two reactions that watch each other. None was on the path without exceptions and cycles, which is the path the random graph test checks. Only the Suspense one came from the recovery work (`okWatching`, disposing after a failed first run); the others came from the #568 mechanisms (`_refresh`, deferred runs).

## Decisions

### A first render that throws disposes only the reactions that threw (#728)

A `run!`'s first run that throws disposes every unwatched plain reaction it derefed: the `run!` watches nothing, so nothing else would dispose them. A component's first render (`run-in-reaction`) that throws disposes only the ones that threw themselves, and keeps the ones that succeeded.

- Why: a component that suspends also throws from its render, and React renders it again when the Promise resolves. If the render derefed a `r/track` that made the Promise, disposing the track's reaction removes it from the cache, the retry makes a new Promise, and the component suspends forever. Test: `first-render-that-suspends-keeps-derefed-track`.
- Cost: a reaction that succeeded inside a first render that then fails with a real error stays watching its atoms, as on master before #728.
- Why not tell a suspension from an error: React 18 code throws the Promise itself, but React 19's `use` throws an internal error object, and there is no public way to recognise it.
- Only a track that derefs a ratom is affected: `dispose-unwatched!` skips a reaction that watches nothing.
- Tests with React, in `testreagent.cljs`: `suspense-first-render-keeps-derefed-track` (a real Suspense boundary, a component that throws the Promise a track made) and `error-boundary-shared-reaction-recovers` (a shared reaction that throws under an error boundary, on an update and in a first render: the component outside the boundary keeps updating, a remount works once the atom is fixed, and nothing is left watching the atom). The first fails if a first render disposes everything, the second if it disposes nothing.
- Not tested: React 19's `use` (the tests throw the Promise, which React 18 and 19 both accept).

### A reaction being refreshed counts as current (#728)

`_refresh` skips a dependency that is running or is being refreshed itself (`refreshing?`). Two clean reactions that watch each other (a latent cycle left by an earlier run) would otherwise refresh each other until the stack overflows, as soon as one is derefed while any change propagates. Test: `latent-cycle-deref-during-unrelated-change`.

### `-deref` registers the deref before `_refresh` (#728)

`_refresh` can throw: it runs a deferred `run!` dependency, and a `run!`'s error is thrown, not kept. The derefer may catch that, so it has to be registered as a watcher first, or it never runs again when the dependency recovers. Because of this the `skip` check can't test that the derefer hasn't captured this reaction yet: it tests that the only entry is the last one. Test: `derefer-catching-error-from-refresh-keeps-dependency`.

### `flush!` asks for another frame when deferred runs are left (#728)

The frame scheduled when the first `run!` is deferred is the fallback for an exception that skips `run-deferred!`. That frame can fail before it gets to the deferred runs (a queued reaction's change runs a `run!` that throws), so `flush!` schedules again whenever it ends with `pending-runs` set. Test: `deferred-run-skipped-by-a-failing-flush-is-scheduled-again`.

## Known gaps, not fixed

### A `flush!` reached from a notification inside a run runs deferred `run!`s mid-run

Found reading the code in the #728 review (2026-12-16). Not reproduced with a test.

- What: a `run!` deferred because reaction y is running is supposed to wait until y is done. `flush!` checks this with `(zero? runs-in-progress)`, but `notify-changed!` sets `runs-in-progress` to 0 while it notifies (so a `swap!` in a `run!` body runs its `run!`s synchronously). A `flush!` called from inside such a notification sees 0 and runs the deferred `run!`s while y is still in the middle of its body.
- Trigger: y's body (after it derefed a reaction that deferred a `run!`) changes an atom, and a watch on that atom calls `r/flush` or `ratom/flush!`, or does a non-reactive deref, e.g. `swap!` of an `RCursor` (`_peek` binds `*ratom-context*` to nil, and that deref flushes).
- Effect: the deferred `run!` can see y's old value. This is what master did for every such `run!` (it ran nested), so it isn't a regression, only a hole in the new guarantee.
- Fix, if it turns up: keep the real number of running reactions apart from the value `notify-changed!` zeroes, and check that one in `flush!`. This adds work to every `swap!` of a watched ratom, which is where the #728 benchmark already showed a cost (`swap` group), so measure it.
- Existing test for the direct case (a `flush!` called from y's body): `deferred-runs-wait-for-the-running-reaction`.

### A `run!` that throws inside a notification skips the atom's later watchers

Decided in #736 (2026-12-17), not a finding to raise again.

A `run!` that runs synchronously inside a ratom's notification and throws ends `notify-w`'s loop, so the ratom's remaining watchers aren't notified of that change. They aren't left dirty, and the next change reaches them. Left as is: a fix would put error handling on the path of every `swap!` of a watched ratom. The test `throwing-auto-run-during-notification` shows it, and is there to check that later changes get through again.

By the contract above this is a level 1 gap that we accept for the cost of fixing it.

### A `do-before-flush` fn that throws leaves the queues unscheduled

Noticed 2026-12-17, from reading `batching.cljs`. Not reproduced.

`flush-queues` runs the before-flush fns outside the `try`, so one that throws skips `ratom-flush`, the renders and the after-render fns of that frame. `rea-enqueue` schedules only when `rea-queue` is nil, so the reactions already queued wait until something calls `flush!` (a non-reactive deref, `r/flush`, a render). Same on master.

## Tracked as issues

Same on master, found in the #728 review, each with a failing test in the issue:

- [#731](https://github.com/reagent-project/reagent/issues/731), fixed in #736 (2026-12-17): `flush!` dropped the rest of the queue when a `run!` threw in it. It now puts the rest back in the queue and rethrows, so they run in the next flush. The `notify-w` half was left on purpose, see "Known gaps".
- [#732](https://github.com/reagent-project/reagent/issues/732): a reaction misses a change to a ratom it derefed earlier in the same run. The obvious fix can loop for a reaction that changes its own dependency on every run.
