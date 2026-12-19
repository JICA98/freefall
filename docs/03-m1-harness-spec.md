# M1 harness app: detailed spec

App name **Freefall**, package `dev.zenithblue.freefall`.

## 1. Package layout
```
dev.zenithblue.freefall
├─ ui/        MainActivity (setup + status), BenchActivity (react test), settings
├─ a11y/      FreefallA11yService, NodeWalker, EventBuffer
├─ state/     ScreenStateBuilder, StableIdGen, StateDiff, LoadingHeuristics, models
├─ act/       ActionDispatcher, ActionParser, GestureHelper
├─ arbiter/   TouchArbiter, AgentState (RUNNING / PAUSED_BY_USER / STOPPED)
├─ safety/    SafetyGateT1 (rules), ConfirmSheet (overlay)
├─ net/       ControllerClient (WebSocket out), LocalServer (optional ws://127.0.0.1:8765), Protocol
├─ capture/   FrameCapture (MediaProjection, on demand only)
├─ overlay/   OverlayView (pointer dot, highlight box, status pill)
├─ bench/     ReactBench, DummyExecutor, LatencyLog (CSV)
└─ log/       Timeline (monotonic timestamps per step)
```

## 2. Accessibility service
- `accessibility_service_config.xml`:
  - event types: `typeWindowStateChanged|typeWindowContentChanged|typeViewScrolled|typeViewClicked|typeViewFocused|typeViewTextChanged|typeWindowsChanged`
  - flags: `flagReportViewIds|flagRetrieveInteractiveWindows|flagIncludeNotImportantViews|flagRequestFilterKeyEvents`. **Do not** request touch-exploration mode (it changes how the user's own touches work).
  - `canRetrieveWindowContent="true"`, `canPerformGestures="true"`, `notificationTimeout="0"`.
- On every event: record `t_event` (`SystemClock.elapsedRealtimeNanos()`) into `EventBuffer` and (re)arm a debounce timer.
- **Debounce**: build a state when there has been no relevant event for `debounceMs` (default **100 ms**, configurable 30–300) **or** `maxWaitMs` (default 400 ms) has passed since the first unbuilt event, whichever comes first. This bounds latency on screens that animate forever.
- Building runs on a dedicated single-thread dispatcher, never on the main thread.

## 3. ScreenState builder
Walk `getWindows()` (interactive windows; include IME and system dialogs; mark the focused one). Keep a node if **any** of: clickable, long-clickable, editable, checkable, scrollable, focusable with text, or non-empty text/contentDescription. Drop nodes that are not visible to the user or have zero area.

Per kept node emit (exact schema in `04-protocol.md`):
- `id`: stable id `e<N>` (§4).
- `r` role: one of `btn, txt, edit, chk, sw, img, list, tab, link, other` (from className + available actions).
- `t` text (trimmed, max 80 chars), `d` contentDescription (max 80), `rid` viewIdResourceName without the package prefix.
- `b` bounds as **normalized 0–1000 ints** `[x1,y1,x2,y2]` against the display size.
- `f` flags string: `c` clickable, `l` long-clickable, `e` editable, `k` checkable, `K` checked, `s` scrollable, `F` focused, `x` disabled, `p` password.
- `w` window index, only if more than one window.

Also per state: `pkg`, `act` (last WINDOW_STATE_CHANGED className), `ime` (keyboard visible), `rot`, `seq` (monotonic), `t_ready_ns`, `stable` (true if the debounce fired, false if maxWait forced it), `loading` (§5), `n` (node count), `trunc`.

**Size target**: Android Settings home ≤ 1.5 KB compact JSON. Cap at 120 nodes (prefer on-screen, interactive, larger area); set `trunc:true` when capped.

## 4. Stable ids
The same element must keep the same `eN` across rebuilds of the same screen, so the controller can act on an id it saw one or two states ago.
- Key = hash(pkg, activity, rid, className, first 40 chars of text-or-desc, sibling index among nodes with the same rid/class, coarse bounds bucket of 50/1000).
- Map key → `eN` with an LRU per (pkg, activity), size 500. New keys get the next N. Reset when the package changes.
- Keep a resolvable `eN → node` map for the **latest** and the **previous** state only. Resolving any other id → error `stale_id`.
- Unit tests: rebuilding the same hierarchy twice gives identical ids; inserting one element at the top leaves existing ids unchanged.

## 5. Diff and loading
- `StateDiff(prev, cur)` → `{add:[ids], rm:[ids], chg:[ids]}` (changed = text, flags or bounds differ). Send a **full** state when pkg/activity changed or the diff touches more than 50% of nodes; otherwise send a **diff** with the added and changed nodes.
- `loading` = true if any visible indeterminate ProgressBar, any node text matching `/loading|please wait/i`, or WebView content-changed events within the last 300 ms.

## 6. Actions (dispatcher)
Accepts the action list defined in `04-protocol.md`. A batch runs sequentially. For each action:
1. `SafetyGateT1.check(action, target)` → `ALLOW` | `CONFIRM(reason)` | `BLOCK(reason)`.
2. If `AgentState != RUNNING` → reject with `paused`.
3. Execute:
   - `tap{id}` → `performAction(ACTION_CLICK)`; if the node isn't clickable, climb to the nearest clickable ancestor (max 3 levels); otherwise a gesture tap at the node center.
   - `tap{x,y}` (0–1000) → `dispatchGesture`, single-point stroke, 50 ms.
   - `long_press{id|x,y}` → `ACTION_LONG_CLICK` or a 600 ms stroke.
   - `type{id?, text, submit?}` → `ACTION_SET_TEXT` on the target (or the focused editable); if `submit`, `ACTION_IME_ENTER` (API 30+).
   - `scroll{id?, dir}` → `ACTION_SCROLL_FORWARD/BACKWARD` or the directional scroll actions; fallback is a swipe on the node or the screen center.
   - `swipe{x1,y1,x2,y2,ms}` → gesture.
   - `key{back|home|recents|notifications|quick_settings}` → `performGlobalAction`; `key{enter}` → IME enter on the focused node.
   - `open_app{pkg}` → launch intent from PackageManager.
   - `open_url{url}` → ACTION_VIEW intent (http/https only).
   - `wait{ms}` (max 5000) or `wait{until:"stable"}` → wait for the next stable state.
   - `done{result}`, `escalate{reason}` → no device action; reported upstream only.
4. Record per-action timing: `t_recv`, `t_exec_start`, `t_exec_end`, and `t_next_stable` (first stable state after the action).
5. Reply with `action_result` (see protocol). Stop the batch at the first failure.

## 7. Touch arbiter (the user always wins)
- Track our own dispatched actions in a window `[t_exec_start, t_exec_end + 300 ms]`.
- Any `VIEW_CLICKED`, `VIEW_SCROLLED`, `VIEW_TEXT_CHANGED` or `WINDOW_STATE_CHANGED` event **outside** that window counts as user activity → `PAUSED_BY_USER`.
- Also try a 1×1 px `TYPE_ACCESSIBILITY_OVERLAY` window with `FLAG_WATCH_OUTSIDE_TOUCH` to get `ACTION_OUTSIDE` on every user touch. Verify on API 34+ and write the result in `docs/DEVIATIONS.md`. A full-screen interceptor overlay is **not allowed** (it would block the user).
- On pause: cancel the in-flight gesture, drop queued actions, send `{"type":"paused","by":"user"}`, show the status pill "Paused, tap to resume".
- Resume: a tap on the pill, or a controller `resume` message, accepted only after `resumeIdleMs` (default 2000) with no user activity.
- Emergency stop: volume-down pressed twice within 1 s (key event filtering) → `STOPPED`.

## 8. Safety gate T1 (rules only in M1)
- `CONFIRM` when the target node, its ancestors, or siblings in the same row contain (case-insensitive; keep the list in `res/raw/safety_rules.json`): send, pay, buy, purchase, order, place order, checkout, delete, remove, uninstall, transfer, post, publish, share, call, subscribe.
- `BLOCK` when the target editable is a password field, or the package is in a user-managed denylist (default empty, editable in the UI).
- `CONFIRM` shows a bottom overlay sheet with a **3 s countdown** and Cancel, and sends `confirm_needed` upstream. The controller may approve with `confirm{aid, ok}`. If neither the user nor the controller approves, the action is cancelled after the countdown. (Countdown finishing = proceed **only** if the controller already approved; otherwise cancel.)
- Log every decision.

## 9. Frame capture (on demand only)
MediaProjection with user consent once per session. Only when the controller sends `get_frame{max_side}` (default 672). Return JPEG q70 base64 with `t_capture_ns`. Never stream continuously in M1.

## 10. Networking
- **ControllerClient**: the app connects **out** to the `ws://` or `wss://` URL in settings and sends `hello{device, app_version, token}`. Auto-reconnect with backoff 0.5 → 8 s. It **pushes** `state`/`diff` as soon as they are built (no polling).
- **LocalServer** (toggle, default off): `ws://127.0.0.1:8765`, same protocol, for on-device executors later (M5) and for `adb forward` testing.
- Compact JSON, one message per WS frame, field `v:1`.

## 11. Overlay
`TYPE_ACCESSIBILITY_OVERLAY`, `FLAG_NOT_TOUCHABLE` everywhere except the status pill. Draws a pointer dot at the last action target for 400 ms, a highlight box on `highlight{id}`, and the status pill (Running / Paused / Stopped + last latency ms). It must never block user touches outside the pill.

## 12. Benchmark screen
See `05-benchmark.md`. `BenchActivity` has a **native** variant (a Button that appears after a random 2–5 s delay; primary metric) and a **WebView** variant loading `assets/react.html` (copy of `docs/bench/react.html`). It also has a fixed **"Send" test button** (does nothing but log) to exercise the safety confirm sheet.

## 13. Main UI
One screen: accessibility service status (button to open its settings), overlay status, controller URL + token, connection status, local server toggle, debounce slider, "Run benchmark", "Export logs" (CSV via share sheet), agent state, last 20 timeline entries.

## 14. Reference controller (`tools/controller.py`)
Python 3.11, only the `websockets` package.
- `serve --port 8765`: waits for the app, prints states/diffs, REPL to send actions (`tap e14`, `type e3 "hello"`, `key back`).
- `bench --n 30`: runs the remote-controller benchmark variant (see 05) and prints median/p90.
