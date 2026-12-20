# Deviations from the M1 spec

Where the code differs from `03-m1-harness-spec.md` / `04-protocol.md`, and why. Each one is the closest sane behaviour that could be found. Nothing here was checked on a device or an emulator: the build machine had no KVM, so see the "Not verified" list at the end.

## State and ids

1. **Stable-id key (03 §4).** The spec's key includes a coarse bounds bucket for every node. That contradicts the required test "inserting one element at the top leaves existing ids unchanged": an inserted row shifts every row below it, so every bucket, and with it every id, would change. It would also change ids on every scroll.
   Now: key = (node package if foreign, rid, className, first 40 chars of text-or-desc, occurrence index among nodes with the same rid/class/label). The 50/1000 bounds bucket is added **only for nodes that have neither a rid nor a label**, where position is all there is. The "sibling index among nodes with the same rid/class" is counted among nodes that also share the label, otherwise a row inserted on top would renumber all rows below it.
2. **Clickable rows are folded (03 §3).** The keep rule would emit a clickable row plus its title and summary as three nodes; Settings home would then be well over the 1.5 KB target. A clickable, long-clickable or checkable node with no text of its own takes the texts of its non-interactive descendants (joined with `; `, max 80 chars) and those text nodes are dropped. This matches the example in 04 (`e7` is a full-width `btn` with the row title). Guards: at most 4 texts, and the container must cover at most 35% of the screen, so a clickable page background does not swallow the page.
3. **Unlabeled switches and checkboxes borrow the row label**, as in the 04 example (`e9`, `sw`, "Dark theme").
4. **Password text is never sent.** A node with the `p` flag has no `t`.
5. **Windows (03 §3).** Included: application windows, the IME, and system windows that are focused, active or cover at least a quarter of the screen (dialogs, the open notification shade). Skipped: the status bar and navigation bar (small system windows whose clock and battery would cause a diff every minute) and the app's own overlay windows.
6. **`act` (03 §3).** "Last WINDOW_STATE_CHANGED className" would also pick up dialogs and popups and then never return to the activity when they close. Only classes that the package manager knows as activities are tracked, per package. If the package is not visible to the app, a name heuristic is used.
7. **Diff (03 §5).** A full `state` is also sent when rotation, IME visibility or `trunc` changes. A rebuild that changes nothing (same nodes, same `stable` and `loading`) is **not sent** and does not consume a `seq`. A `chg` entry carries only the fields that changed; a field that became empty is sent as `""`.
8. **`loading` (03 §5).** "WebView content-changed within 300 ms" is implemented as: a WebView is on screen and any WINDOW_CONTENT_CHANGED event arrived in the last 300 ms. Finding out for each event whether it came from inside a WebView would mean walking up the tree on the main thread at `notificationTimeout=0`.
9. **Size test.** `≤ 1.5 KB` is checked on a hand-built Settings-like fixture (search bar, list, ten two-line rows), not on a dump from a real device.

## Actions and safety

10. **`seq` on `act` (04).** When `seq` names the previous state, ids are looked up there first, then in the latest. Otherwise latest first, then previous.
11. **Waiting between actions (03 §6).** After a device action the dispatcher waits for the first stable state before the next action and before sending `action_result` (so the result carries `t_next_stable_ns`). If the action causes no accessibility event within 300 ms, it does not wait further and `t_next_stable_ns` is `null`. The wait gives up after 2 s.
12. **`wait{until:"stable"}`** returns at once when the screen is already stable and no event is pending; otherwise it waits up to 5 s, then `timeout`.
13. **`type` + `submit` on API 28–29** returns `not_actionable`: `ACTION_IME_ENTER` exists from API 30.
14. **Confirm gate scope (03 §8).** CONFIRM applies to `tap` and `long_press`, to `type` only with `submit:true`, and to `key enter`. Plain typing next to a Send button would otherwise ask for confirmation on every keystroke batch. Words match as whole words, so "Display" does not match "play" and "Recall" does not match "call". Coordinate taps are hit-tested against the latest state to find the target.
15. **Confirm outcomes.** User *Allow* → proceed at once. User *Cancel* → `cancelled_by_user`. Controller `ok:false` → `blocked:denied`. Controller `ok:true` → proceeds when the countdown ends (the user keeps the rest of the 3 s to cancel). No approval → `timeout`.
16. **Denylist.** In a denylisted package everything is blocked except `key back/home/recents/notifications/quick_settings`, `open_app` and `open_url`, so the agent can leave. `open_app` of a denylisted package is blocked.
17. **`open_url`** adds `CATEGORY_BROWSABLE`. Non-http(s) URLs are `bad_action` at parse time.
18. **`swipe.ms`** is optional (default 250). Batches over 8 actions are `bad_action`.

## Touch arbiter

19. **Own-action window (03 §7).** The spec hides events for `[t_exec_start, t_exec_end + 300 ms]`. A tap that opens a new screen, or `open_app`, produces WINDOW_STATE_CHANGED later than that, so the agent would pause itself after most actions. Now there are two masks:
    - **touches** (the 1×1 watcher): while one of our own gestures or accessibility clicks is in flight, plus 300 ms. Accessibility clicks need the mask too: for `ACTION_CLICK` and `ACTION_LONG_CLICK` the system itself sends `ACTION_OUTSIDE` to every window above the target that watches outside touches (so that popups close), and the watcher is such a window. Without the mask every tap of the agent paused it (found on the API 34 emulator run).
    - **accessibility events** (they only matter when the switch of item 20 is on, see item 48): from the start of a device action until 3 s after it ends. An earlier version stopped 300 ms after the screen settled (at least 1 s); on the emulator a screen opened by a tap reported itself 1.0 s after the tap and search results scrolled 1.5 s after `type`, and the agent took both for the user. Real touches are not behind this mask: the watcher reports them at once.
    `wait`, `done` and `escalate` set no mask.
20. **Event-based pause is off by default** (changed by 09 §4; 03 §7 had it on). Only real touches, seen by the 1×1 watcher, and hardware keys pause the agent. The switch in the app, now labelled "Also treat clicks and scrolls that apps report as my activity", brings back a narrower form of the old rule: see item 48.
21. **Touches on the app's own pill and confirm sheet** are not user activity. They reach the watcher as ACTION_OUTSIDE like any other touch, so a touch is judged 40 ms after it arrives, once the pill or sheet had the chance to claim it.
22. **Events from the app's own overlay windows** (pill text, confirm countdown, sheet buttons) are ignored by window id: they are neither a screen change nor the user. States of the app's own screens are still sent like any other screen, but they are not written to the timeline, because the main screen shows the timeline and would otherwise change itself forever.
23. **Resume.** A tap on the pill resumes at once (it is the user). A controller `resume` is refused within `resumeIdleMs` of the last user activity; the app answers a refused `resume` by sending `paused` again (or `stopped`). From STOPPED only the user can restart: the pill opens the app, which has a "Set to Running" button. `stop` from the controller is reported as `{"type":"stopped","by":"controller"}`.
24. **Hardware keys** other than the volume keys count as user activity (02 §2.4: "any user touch or key"). Volume keys are never swallowed.
25. **In-flight gestures** cannot be cancelled through the accessibility API. A real touch cancels an injected gesture at the system level; on a controller `stop` or the volume-key stop, a swipe in flight (max 5 s) runs to its end and everything after it is dropped.
26. **`bench_start` from the controller does not undo a user pause.** If the agent is not RUNNING the run does not start and the bench screen says why.

## Networking and capture

27. **LocalServer (03 §10)** is a small hand-written RFC 6455 server (`net/MiniWsServer.kt`, JDK sockets only, text frames) instead of Ktor CIO. It could be tested on the JVM against a real WebSocket client, and it saves a large dependency. It binds to 127.0.0.1 only, refuses requests that carry an `Origin` header (web pages), and, when a token is set in the app, requires it as `?token=` or `Authorization: Bearer`. Without a token any app on the phone could drive it, which is why it is off by default.
28. **`hello`** is also sent to local clients. A new connection gets a full `state` right after it.
29. **Unknown or malformed messages** are answered with `{"v":1,"type":"error","reason":"..."}` (not in 04). An `act` whose actions do not parse gets one `action_result` with `i:0` and `err:"bad_action"`; none of its actions run.
30. **`frame` errors (04).** When there is no MediaProjection consent or no frame arrives: `{"v":1,"type":"frame","req":"f3","err":"no_consent"|"capture_failed"}`.
31. **Frame capture (03 §9).** Android 14+ allows one virtual display per consent, so the display is created once per session at up to 1344 px on the long side and has **no surface between requests** (nothing is rendered or streamed). A request attaches a reader, takes one frame, scales it to `max_side`, detaches. It needs a foreground service of type `mediaProjection` and the matching permissions.
32. **Cleartext.** `usesCleartextTraffic="true"`, because `ws://` to a controller on the LAN is a supported setup. Use `wss://` anywhere else.
33. **`bench` message** carries an extra `"ok"` field.

## Benchmark

34. **WebView variant.** `assets/react.html` is a byte-for-byte copy of `docs/bench/react.html`. `t_visible` and `t_clicked` come from a hook injected after page load (a MutationObserver on the button's style, and a click listener) that calls a JavaScript bridge; the timestamps are taken on the native side.
35. **Runs** are started from the bench screen (B1–B4 buttons) or by `bench_start`. A trial that does not complete within 8 s of TARGET showing is written with `ok=0`. Statistics leave out failed trials and the first trial.

37. **`bench_start` takes an optional `"debounce_ms"`** (30–300, not in 04), so a controller can start B1 (100 ms) and B2 (30 ms) without touching the phone. Without it the app's own setting is used, as before. `tools/controller.py bench --debounce 30` sends it. A `bench_start` that is refused because the agent is not RUNNING is answered with `{"type":"error","reason":"bench_start refused: agent is paused"}`.

40. **`open_app` also takes an app name** (asked for in review of the pull request, because the executor model writes `{"open_app":"Gmail"}`). `docs/04-protocol.md` and `action.schema.json` were changed for this, the only edit to an existing spec file. A value that is not a package name is looked up among the launcher entries: exact label first, then without regard to case; never a partial match. No match or several: `bad_action`, with a `candidates` list on the `action_result` (not in the original 04). The denylist is checked on the package the name was looked up to. Labels are in the phone's language, so a name only works in the language the phone is set to. A value that looks like a package name but is not installed is also tried as a name (an app can be called "Booking.com") before `not_found`.

## Smaller screen state, model format, pause rule (docs/09 §1, §2, §4)

41. **Tokens are estimated, not counted (09 §1.2).** The app has no tokenizer until the on-device executor exists, so the budget uses the brief's own rule of thumb: characters of the screen object as the model gets it (`{"pkg","n","trunc","nodes"}`, compact JSON) divided by 4, rounded up. The cap is 900 such tokens (3,600 characters). The real token count of a screen can differ, mostly for text that is not English. `tools/controller.py` shows the same estimate next to every state (`~312 tok`).
42. **What is dropped when a screen is over the cap (09 §1.2).** In the brief's order: plain `txt` nodes, the ones farthest from any node that can be acted on first; then every `t` is cut to 40 characters; then every `d`. The brief stops there, and a screen of 120 buttons would still be over. To make the cap a hard one the app goes on: `d` is dropped where the node has a `t`; then the other nodes that cannot be acted on (images, the keyboard node); then the smallest nodes that can be acted on. `trunc` is `true` whenever one of these steps ran.
43. **`trunc` is not set for what 09 §1 removes as noise:** keyboard keys, nodes off the screen, duplicate containers and a `d` that repeats `t`. Nothing a model could act on is lost by those, and `trunc:true` on every screen with a keyboard would stop meaning anything.
44. **The keyboard (09 §1.1).** A window of type input method contributes one node, `{"id":…,"r":"ime","t":"keyboard","b":[…]}`, and none of its keys. `ime` is a new value of `r` (added to docs/04). Its box is the area the keys take, not the keyboard window (which is often as large as the screen). It has no flags, and an action on its id is answered `stale_id`: text goes in with `type`. The suggestion strip is kept when it shows one to three words. A suggestion is a node with a text of 2 to 30 characters inside a view whose resource id contains `suggest`, `candidate` or `prediction`; when the keyboard names nothing like that, the top 15 % of the key area counts as the strip if every node with text in it is such a word. Keys in the strip (voice input) have a description and no text, and a notice the keyboard shows there is a sentence, so neither is kept; the emulator run showed both. This is written from how the AOSP keyboard reports itself and from the usual layout of Gboard; only the AOSP keyboard ran (item 50).
45. **Text length (09 §1.3).** `t` and `d` are cut at 60 characters (03 §3 said 80). The brief names `t` only; `d` follows it. The safety gate still reads 80 characters of a label, as before, so a risky word between character 61 and 80 is still caught. With the token cap, the old cap of 120 nodes is rarely the one that bites: a screen holds roughly 40 to 100 nodes before it reaches 900 tokens.
46. **Duplicate containers (09 §1.4)** are nodes with no text and no description whose box is exactly the box of a node inside them, and that offer no action the inner node lacks (click, long click, scroll, check, edit). A clickable frame around a clickable button of the same size goes; a long-clickable frame around a button that is only clickable stays.
47. **Model format (09 §2).** `exec/ModelView.kt` and `exec/ModelPrompt.kt` build the prompt and translate ids both ways; nothing calls them yet, because the executor itself is 09 §3. Open points:
    - The `SYSTEM` text is not in this repository (the brief says it is copied in "on request"), so the prompt builder takes it as an argument. The executor will read `assets/executor_system.txt` once that file exists.
    - The brief does not say what an entry of `"last"` looks like. The builder takes a list of action objects and writes them as they are; `ModelView.toModelIds` turns an action on stable ids into the model's ids for the current screen when a caller wants that. Which of the two the model was trained on has to come from the training script.
    - Two nodes with the same top and left keep the order they have in the state.
    - The answer may be followed by `<|im_end|>` and anything after it, and may be preceded by an echoed empty think block; both are cut off before parsing. Everything else that is not exactly `{"a":[…]}` in the strict action grammar, or that names an id the screen does not have, becomes one `escalate` whose text starts with `model output:`.
48. **The pause rule (09 §4), and what it does not explain.** The brief's two sentences can be read as "clicks, long clicks and scrolls outside own actions still pause by default" or as "no accessibility event pauses by default". The second is what is built, because carousels report scrolls by themselves and the section is about exactly those: with the switch off (the default) no accessibility event pauses the agent. With the switch on, a click, long click or scroll that arrives outside the agent's own actions pauses it; window changes, content changes and text changes never do, whatever the switch says.
    One thing does not fit: the brief says the phone test ran with the switch **off**, and in the M1 build that already ignored every accessibility event. So the pause 3.4 s after Chrome opened was not an accessibility event; it can only have come from the touch watcher or a hardware key. The app's timeline (main screen, and logcat tag `Freefall` in debug builds) names the cause of every pause as `paused by user (touch)`, `(key)` or `(event …)`. That line from the phone is what would settle it. Nothing here could reproduce it (item 50).
49. **`dump_raw`** (debug builds only, not in the spec): the controller sends `{"v":1,"type":"dump_raw"}` and the app answers `{"v":1,"type":"raw","seq":…,"dump":{…}}` with the accessibility tree behind its latest state, before any filtering, without password text. It exists so that a screen seen on a device can become a unit test (09 §1.5). `tools/controller.py` has the command `dump`, which saves the answer under `logs/`. Release builds answer with an `error`.
50. **What 09 §5 asks for, and what was checked where.** See "What ran on a device" below. In short: the unit test with a real dump uses a dump from the CI emulator (Android 14, AOSP keyboard), not from the realme X2 Pro with Gboard, because no dump from the phone is in the repository and the phone cannot be reached from where this was built. To replace it: connect `tools/controller.py`, open Settings search with the keyboard up, type `dump`, and put the saved file in `app/src/test/resources/dumps/`.

## Testing aids (debug builds only)

38. **Timeline in logcat.** Debug builds mirror every timeline entry to logcat under the tag `Freefall`, plus the status pill's text with its position and the position of the confirm sheet's two buttons. The pill and the sheet are hidden from the accessibility tree on purpose, so this is how `tools/device_test.py` can see and press them. Release builds log nothing. The "paused by user" timeline entry now names the cause (`touch`, `key`, or the accessibility event kind).
39. **`tools/device_test.py` and the `device` CI job** are not in the spec. The job runs the on-device checks of 06 and the runs of 05 on an Android 14 emulator when a pull request carries the label `device-test` (or `device-test-quick`), using the third-party action `reactivecircus/android-emulator-runner`.

## UI

36. Plain platform views (no Compose, no Material library) to keep the dependency list to AndroidX core, coroutines, kotlinx-serialization-json and OkHttp. JSON is built and parsed with the kotlinx-serialization-json element API, so the serialization compiler plugin is not needed.

## What ran on a device, and what did not

**Ran on an emulator** (GitHub Actions run 50586983599, commit `782ab84`, 2026-12-20): the AOSP image "Android SDK built for x86_64", Android 14 / API 34, 1080x2400, on a hosted 2-core Linux runner with software graphics and system animations off, driven by `tools/device_test.py`. Every item under "On device / emulator" in `06-acceptance-tests.md` passed there, and B1–B4 ran 30 trials each. The numbers are in the README and in the pull request.

- **The 1×1 `FLAG_WATCH_OUTSIDE_TOUCH` accessibility overlay on API 34** (03 §7 asks for the result here): **it works.** A touch injected with `adb shell input tap` on the home screen paused the agent, and the app's log named the watcher as the cause (not an accessibility event). It also receives `ACTION_OUTSIDE` for the agent's own accessibility clicks, which is why those are masked (item 19).
- Background activity starts from the service (`open_app`, `bench_start`), MediaProjection capture on API 34, and WebView nodes in the state (the bench WebView) all worked there.

**Done through adb in that run, because it needs a person otherwise:**

- Screen-capture consent was pre-approved with `appops set … PROJECT_MEDIA allow`. The app's own button then got a yes without the system dialog, so the dialog itself was not exercised.
- The volume-down presses were written to the emulator's keyboard input device as root. Keys injected with `adb shell input keyevent` never reach accessibility key filtering, so they cannot test this.
- The "user touch" and the press on the sheet's Cancel button were `adb shell input tap`.

**Checks added for docs/09 §1 and §4** (GitHub Actions run 50671442082, commit `c963a70`, 2026-12-20, same emulator, 5 benchmark trials). All M1 checks passed again, and:

- Settings home: 11 nodes, 263 estimated tokens (limit 500).
- Settings search with the keyboard open, after typing "wifi": 14 nodes, 359 estimated tokens (limit 900), one `ime` node, none of the 33 keys. Two nodes of the keyboard's strip were still in that state (its voice key and a notice); the rule of item 44 was tightened after this run and the unit test on the dump from this run now finds the `ime` node only.
- A page that changes by itself (a counter every 250 ms and a box that scrolls itself, served by the test script and opened with `open_url` in the image's WebView browser, `org.chromium.webview_shell`): 43 state updates in 12 s, the agent stayed Running. A touch injected with `adb shell input tap` on that page then paused it, cause `touch`; `paused` reached the controller 56 ms after the adb command was started.
- Not checked: Play Store home (the image has no Play Store), Chrome itself, and the 09 §5 item "within one frame": the watcher still judges a touch 40 ms after it arrives (item 21), which is two to three frames at 60 Hz.

**Still not verified:**

- Any real phone, and any Samsung device (One UI). Android 15 and 16 (the spec targets 14–16; only 14 ran).
- Latency on a phone, and remote mode over a LAN: in the run the controller was on the same machine as the emulator.
- `open_url`, `swipe`, `long_press`, `highlight`, `say` and the local server on a device (unit tested or reviewed only).
- Chrome as the WebView page (the bench WebView was used).
- Whether a full-screen non-touchable accessibility overlay marks touches as obscured for apps on API 28–30 (it is exempt as a trusted overlay from API 31).
- The task-timing comparison with the 2026-12-19 baseline (docs/05, "secondary, manual").
