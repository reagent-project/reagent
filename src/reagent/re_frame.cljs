(ns reagent.re-frame
  "Experimental. Reverts controlled inputs whose :on-change rejects a change
  by keeping the state unchanged, in re-frame apps written for the revert
  Reagent 2.0.1 and before did (e.g. validation in a re-frame event handler, or
  re-com's :validation-regex).

  Call (install!) once at startup. Requiring this namespace does nothing by
  itself. Reagent doesn't depend on re-frame: the app provides it.

  See reagent.core/set-input-settled-fn! and \"Controlled inputs\" in the
  docs for what this changes, and for the updates it can't see (e.g. a
  debounced dispatch).

  re-frame has no public API for whether its event queue is idle, so this
  reads the internal state of re-frame's router. Tested with re-frame 1.4.7;
  another re-frame version may change it."
  (:require [re-frame.core :as rf]
            [re-frame.router :as router]
            [reagent.core :as r]
            [reagent.debug :refer-macros [warn]]
            [reagent.impl.input :as input]))

;; Reads re-frame's router state: the mutable fields of the EventQueue
;; deftype. re-frame has no public API for whether its queue is idle.

(defonce ^:private waiting #js [])

(defonce ^:private poll-timer nil)

(defonce ^:private callback-added? false)

(defn- router-readable?
  "re-frame's router has the fields queue-idle? reads (re-frame 1.4.7)."
  []
  (let [q router/event-queue]
    (and (keyword? (.-fsm-state q))
         (some? (.-queue q)))))

(defn- queue-idle?
  "No events queued or being processed."
  []
  (let [q router/event-queue]
    (and (keyword-identical? :idle (.-fsm-state q))
         (empty? (.-queue q)))))

(defn- run-waiting! []
  (let [fs (.splice waiting 0)]
    (dotimes [i (alength fs)]
      ((aget fs i)))))

(defn- on-event
  "Post-event callback, called after each processed event with the events
  still queued. With none left the run ends and the queue becomes idle
  (events dispatched by the handlers are in the queue)."
  [_event queue]
  (when (and (pos? (.-length waiting))
             (empty? queue))
    (run-waiting!)))

(defn- poll!
  "Fallback for runs that end without a post-event callback: when a handler
  throws, re-frame purges the queue and goes idle without calling them."
  []
  (set! poll-timer nil)
  (when (pos? (.-length waiting))
    (if (queue-idle?)
      (run-waiting!)
      (set! poll-timer (js/setTimeout poll! 50)))))

(defn settled
  "The function for reagent.core/set-input-settled-fn!: calls done once
  re-frame's event queue is idle, right away if it is now."
  [done]
  (if (queue-idle?)
    (done)
    (do (.push waiting done)
        (when (nil? poll-timer)
          (set! poll-timer (js/setTimeout poll! 50))))))

(defn install!
  "Experimental. Revert controlled inputs whose :on-change keeps the state
  unchanged, once re-frame's event queue and Reagent's render queue are
  idle. Installs settled with reagent.core/set-input-settled-fn! and a
  re-frame post-event callback. Global: affects every controlled input.

  The post-event callback ends a wait when the queue runs out of events.
  While inputs wait, the queue is also checked every 50 ms, for runs that
  end without post-event callbacks (an event handler that throws).

  Can be called again (e.g. on hot reload). If re-frame's router doesn't
  look like re-frame 1.4.7's, warns and installs nothing."
  []
  (if-not (router-readable?)
    (warn "reagent.re-frame/install!: can't read the state of re-frame's "
          "event queue (tested with re-frame 1.4.7). Rejected input changes "
          "won't be reverted.")
    (do (when-not callback-added?
          (rf/add-post-event-callback ::settled on-event)
          (set! callback-added? true))
        (when-not (identical? settled (input/get-settled-fn))
          (r/set-input-settled-fn! settled)))))

(defn uninstall!
  "Undo install!. Checks that are waiting for the event queue are abandoned:
  the inputs aren't reverted. Leaves a settled function installed since
  with reagent.core/set-input-settled-fn! in place."
  []
  (when (identical? settled (input/get-settled-fn))
    (r/set-input-settled-fn! nil))
  (when callback-added?
    (rf/remove-post-event-callback ::settled)
    (set! callback-added? false))
  (when (some? poll-timer)
    (js/clearTimeout poll-timer)
    (set! poll-timer nil))
  (.splice waiting 0))
