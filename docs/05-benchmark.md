# Latency benchmark (built into the app)

This measures the same thing OpenAI's "17× faster" refers to: **time from new information appearing on screen to the click landing**. All timestamps use `SystemClock.elapsedRealtimeNanos()` on the device, so no clock sync is needed.

## Trial (native variant, primary)
1. `BenchActivity` shows "Waiting…". After a random delay of 2–5 s it makes a Button `TARGET` visible and records `t_visible`.
2. The accessibility service gets the event → `t_event`.
3. The ScreenState builder finishes → `t_ready`.
4. The decider gets the state and sends `tap{id}`:
   - **local mode**: `DummyExecutor` inside the app (finds the node with text `TARGET`, no model) → `t_recv` is when it receives the state.
   - **remote mode**: the state goes over the WebSocket to `tools/controller.py bench`, which replies `tap` as fast as it can → `t_recv` = the act message received on the device.
5. Dispatcher performs the click → `t_exec_end`.
6. The Button's `onClick` records `t_clicked`.

Per trial log one CSV row:
`run_id,variant,mode,trial,debounce_ms,t_visible,t_event,t_ready,t_recv,t_exec_end,t_clicked,ok`
Derived (printed in the UI and the PR): `event_lag = t_event − t_visible`, `build = t_ready − t_event`, `decide = t_recv − t_ready`, `act = t_clicked − t_recv`, **`total = t_clicked − t_visible`**.

## Runs required
| Run | Variant | Mode | Trials | Debounce |
|---|---|---|---|---|
| B1 | native | local | 30 | 100 ms |
| B2 | native | local | 30 | 30 ms |
| B3 | native | remote (controller on LAN) | 30 | 100 ms |
| B4 | webview (`react.html`) | local | 30 | 100 ms |

Report median and p90 of each derived column. Discard the first trial (warm-up) and say so.

## Expectations (targets, not results)
- local `total` median **< 250 ms**, of which `build` < 150 ms.
- remote on LAN adds < 60 ms over local.
If you cannot run a device or emulator, leave these unmeasured; never fill in numbers.

## Task timing (secondary, manual)
`tools/controller.py` gets a `task` mode that logs every message with timestamps to `logs/<run>.jsonl`, so a human or planner can drive a real task (e.g. "turn Dark theme off") and we can compare against the 2026-12-19 baseline of **3.5–8 s per action** (see `research/baseline-2026-12-19.md`).
