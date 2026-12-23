# Freefall

Freefall is an open "Skydive for Android": a phone agent where a big planner model decides *what* to do and a small fast executor does the taps. This repo holds **Milestone 1, the on-device harness app**: the body of the agent, with no model inside.

With no adb and no root the app can:

1. watch the screen through an AccessibilityService and build a compact, id-tagged **ScreenState** shortly after the UI settles;
2. execute **actions** by element id (or coordinates) sent by a controller;
3. **pause the moment you touch the screen** (the user always wins);
4. talk to a remote controller over **one WebSocket**, and optionally serve the same protocol on `ws://127.0.0.1:8765`;
5. run a built-in **latency benchmark** and export per-stage timings as CSV;
6. show what the agent does and take requests through a floating **command bar** (docs/08): a visible finger, drawings on the screen, a review sheet before risky actions, Stop from the bar, the notification and a Quick Settings tile.

The full design is in [`docs/`](docs/README.md). Where the code differs from the spec, and what has not been tested on a device, is in [`docs/DEVIATIONS.md`](docs/DEVIATIONS.md).

> **Status:** the app builds, its unit tests pass, and all on-device acceptance checks passed on an **Android 14 emulator in CI** (see [Results of the emulator run](#results-of-the-emulator-run-2026-12-20)). It has **not been run on a real phone yet**.

## Build

Needs JDK 17 or newer, the Android SDK (platform 35, build-tools 35), and for the on-device executor's native library the NDK 27.3.13750724 and CMake 3.22.1 (Gradle installs both when the SDK licences are accepted). llama.cpp is a git submodule:

```sh
git submodule update --init --depth 1     # third_party/llama.cpp, pinned to tag b13550
./gradlew assembleDebug testDebugUnitTest
# APK: app/build/outputs/apk/debug/app-debug.apk (arm64; add -Pff.abis=arm64-v8a,x86_64 for an emulator)
```

CI (`.github/workflows/android.yml`) runs the same build for both ABIs on every pull request, uploads the debug APK as the `freefall-debug-apk` artifact, runs the executor's native engine test (`tools/native_test.sh`), and tests `tools/controller.py`.

## Set up on a phone or emulator (Android 9+; the spec targets Android 14–16)

1. Install the debug APK and open **Freefall**. Four cards take you through the setup.
2. On the second card tap **Open accessibility settings** and turn on **Freefall agent**. Android shows its standard warning for accessibility services: this one can read the screen and act on it, which is its purpose. If the switch is greyed out (Android 13+ does that for an APK that did not come from a store), the card shows how to allow it once under App info.
3. The microphone and notification cards can be skipped. Voice input is not finished: the bar shows a listening state and records nothing.
4. The **command bar** appears at the top edge of the screen. You can add the **Freefall** tile to Quick Settings to open it from anywhere.
5. On your computer start the reference controller (below).
6. In the app open **Settings**, switch on **Show developer options**, open **Developer**, enter the controller URL, for example `ws://192.168.1.10:8765` (your computer's LAN address), an optional token, and tap **Save and connect**.

The app opens no other network connection. The URL and token are stored in the app's private storage and nowhere in this repo.

### The command bar

The bar floats over every app. Collapsed it is a small glass pill with Freefall's mark, one line of status and the stop button; a tap grows it into the panel, and you can drag it to another edge. While the agent works the mark's dot falls through its ring and a light runs around the pill. Screenshots of every state are in [`docs/ui/`](docs/ui/README.md).

| Bar | Meaning |
|---|---|
| Ready, or a status line while it works | The agent accepts actions. Expanded: a field to type a request, a mic button, the agent's reply, and a menu with Settings and Close Freefall. While it works a square **Stop** button shows. |
| Paused – you're in control | You touched the screen or pressed a key. Queued actions were dropped. **Resume** on the bar continues, and the controller may send `resume` two seconds after your last touch. |
| Stopped | You pressed Stop on the bar, on the notification or on the tile, or **pressed volume down twice within a second**. Only you can restart it: **Start** on the bar, a new request typed into it, or Start Freefall in the app. |

- **Typing into the bar does not pause the agent. Touching the app does**, also while the keyboard is up.
- The agent's actions are drawn: a dot moves to where it taps, with a ripple, a ring for a long press and a trail for a swipe. Settings → Action speed picks Fast (no animation), Balanced or Deliberate (the agent waits for the finger).
- A planner can draw on the screen (circle, arrow, note, pointer, freehand path) to show you something instead of doing it. Every drawing has an X.
- Before a risky tap a sheet asks, with a countdown: **Do it** or **Cancel**.
- While Freefall is open it keeps one notification with **Stop** and **Close**. Close Freefall takes the bar away and disconnects; the accessibility service stays on until you switch it off in system settings.

After you touch the phone the agent is paused until someone resumes it. So a session with the controller usually starts with `resume`.

Only a real touch on the screen or a hardware key pauses the agent. Pages that change by themselves (a live web page, a carousel) do not. The switch "Also treat clicks and scrolls that apps report as my activity" (on the Developer screen) is off by default; switched on, a click or scroll that an app reports while the agent is not acting pauses it too.

## On-device executor

The small model that picks each step can run on the phone (docs/09 §3): llama.cpp through JNI, in a process of its own, talking to the app over the same protocol as a controller. Settings → Executor chooses **On-device**, **Cloud** or **Auto** (on-device when the model is there).

It needs **the model**, which is not in this repository: `ff-exec-q35-08b-v5-Q8_0.gguf` (v5; 812 MB) from [`jica98/ff-exec-q35-08b-v5`](https://huggingface.co/jica98/ff-exec-q35-08b-v5) on Hugging Face. The third setup card downloads it (with progress, pause and resume, and a question before mobile data is used), and so does Settings → On-device model, where the address and the SHA-256 of that file are filled in. The file is only used when the hash matches. That screen can also import a file. With a debug build the quickest way is adb:

```sh
tools/fetch_executor_model.sh ff-exec-q35-08b-v5-Q8_0.gguf      # downloads and checks the SHA-256
adb push ff-exec-q35-08b-v5-Q8_0.gguf /data/local/tmp/
adb shell run-as dev.zenithblue.freefall mkdir -p files/models
adb shell run-as dev.zenithblue.freefall cp /data/local/tmp/ff-exec-q35-08b-v5-Q8_0.gguf files/models/
```

The prompt is format v1 of docs/10 (see [Executor prompt](#executor-prompt-format-v1)); its system text is in the code.

Then close and start Freefall once (or change the Executor setting) so it picks the file up. Home and Settings show the model's name and the last step's time. The timeline's `ready` line says how many threads the model has and on which cores: it gets one per big core that Android allows the executor's process, and that is checked again before every step. To give it work:

- with no controller connected, type a request into the bar: it becomes the goal and the subgoal;
- from a controller, `subgoal Open Display settings | Turn on dark theme` (subgoal, then the goal after `|`).

A controller's step that names its thing ("Open Display", "Turn on Dark theme", "Scroll down to About phone") is carried out without the model: the app finds the element by its name, scrolls the list when it is not on the screen, taps it and reports `done`, or reports that it is not there. The model decides where that cannot tell, and always for a request typed into the bar. `subgoal_model …` in `tools/controller.py`, or `--steps model` in the bridge, sends a step to the model only. A step that goes in circles, backs out of its app or takes more than 12 decisions is ended with the reason ([docs/DEVIATIONS.md](docs/DEVIATIONS.md), items 92 and 93).

Every step is a line in the timeline and a row in `logs/bench.csv` (Developer → Export logs): prompt tokens, tokens taken from the cache, prefill ms, generate ms and the total from "state ready" to "action dispatched". `python tools/exec_stats.py bench.csv` prints the median and p90 of those rows.

**Status:** the engine's logic (cache reuse, limits, cancel) is tested on a computer with a 1 MB stand-in model (`tools/native_test.sh`) and with the real model (`tools/native_test.sh --model`), where the example of docs/10 gets the answer docs/10 expects. The whole path ran with the real model on the CI emulator, last with v5 (run 51235887079: the executor's process loaded it, and for the subgoal "Open Network & internet" on the Settings home screen the model tapped that row, the page came up, and it ended with `done`; later steps reused the fixed part of the prompt and every step was logged). For a row below the fold of that screen v2 answered with a scroll; v5 answers `back`, which would leave Settings (DEVIATIONS item 91). Nothing has been measured on a phone by this code: the timing targets of docs/09 §5 are open. Details are in [docs/DEVIATIONS.md](docs/DEVIATIONS.md), "What ran on a device".

## Reference controller

Python 3.11+, one dependency:

```sh
python -m pip install websockets
python tools/controller.py serve --port 8765 [--token SECRET]
```

It waits for the app, prints every state and diff, and reads commands:

```
tap e14            tap 500 620          long e14
type e3 "hello"    type "wifi" submit   (no id = the focused field)
scroll down        scroll e20 up        swipe 500 800 500 200 250
key back           (back, home, recents, notifications, quick_settings, enter)
open com.android.settings               url https://example.com
open Gmail         (an app by the name on its launcher icon)
wait 500           wait stable          done "Dark theme is off"
tap e14 ; wait stable ; key back        (one batch, up to 8 actions)
state    show    frame    highlight e9
say "Turning off dark theme"            say " and more" stream   (append to the reply on the bar)
status "Step 2 of 4"                    notice "20% of this week's usage" 20000
draw circle e9 "Tap here"               draw pointer e22          draw arrow 500 300 e14
draw note 120 700 Dark theme is here    draw note e9 Under Display
draw path 100 100 140 120 180 160       clear d1 d2               clear   (every drawing)
demo     (the UI demo: status, a streamed reply, a circle on the first switch, a tap on it, a note, a notice)
dump     (debug builds: saves the raw accessibility tree behind the state to logs/)
subgoal Open Display settings | Turn on dark theme   (work for the on-device executor)
subgoal_model Open Display settings                  (the same, every step by the model)
confirm a18 0 yes    resume    stop    bench native 30
```

What you type into the bar on the phone arrives as `user_text` and is printed. `draw` names each drawing itself (`d1`, `d2`, …) and prints the name.

Other modes:

- `python tools/controller.py serve --demo` plays the demo once as soon as the app connects, so the whole UI can be seen without a planner. Open a screen with a switch first, for example Settings → Display. `task` and `connect` take `--demo` too.

- `python tools/controller.py bench --n 30` runs the remote benchmark (B3) and prints median and p90.
- `python tools/controller.py task --run dark-theme` is `serve` plus a log of every message with wall-clock time in `logs/dark-theme.jsonl`, for timing a real task against the 2026-12-19 baseline.
- `python tools/controller.py connect --url ws://127.0.0.1:8765` talks to the app's **local server** instead (switch it on in the app, then `adb forward tcp:8765 tcp:8765`). If a token is set in the app, pass `--token`.

Tests: `python -m unittest discover -s tools/tests -v`.

## A planner for the phone: the brain bridge

The app has no planner of its own. [`docs/13`](docs/13-brain-bridge.md) attaches one: the server of the open-source desktop agent [walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) (MIT), which that project calls its brain, with a planner model of your choice, a decision model and a safety gate. `tools/brain_bridge.py` translates between the app's protocol and the brain's.

```bash
brain/setup.sh                                   # fetches the commit named in brain/UPSTREAM into brain/.venv
brain/.venv/bin/freefall serve --provider <vendor:model> --decider local
brain/.venv/bin/python tools/brain_bridge.py --token <the app's token>
```

Enter `ws://<computer>:8766` as the controller URL in the app, allow screen capture, and type a request on the command bar. Screenshots and the text of the elements on screen then go to the model provider the brain was started with. What works, what does not fit yet and what is tested are in `docs/13`; no real model has planned for the phone in this repository's checks.

`tools/measure.py` runs 20 requests three ways (the planner alone, with steps for the phone's model, and with the phone's own code for named steps) and reads from the phone how many were done: [`docs/14`](docs/14-measuring.md). It is for your phone and your planner; nothing here has run it with either.

## Executor prompt (format v1)

The on-device executor model reads the screen as one JSON header line and one line per element ([`docs/10-executor-prompt-v1.md`](docs/10-executor-prompt-v1.md)). `exec/PromptV1.kt` writes that; it is a port of the reference converter `tools/executor_v1/to_v1.py`, and it has to give the same bytes, because the model was trained on what that file wrote.

```
{"subgoal":"Open the Wi-Fi result","goal":"Turn on Wi-Fi","last":[{"tap":"e1"}],"pkg":"com.android.settings.intelligence","n":12,"trunc":false}
e1 btn d="Navigate up" c @9,9
e4 edit "wifi" #search_src_text cleF @46,9
e6 btn "Wi-Fi; Network & internet > Internet" c @50,17
…
```

The lines may take 900 tokens of the model's own tokenizer ([`docs/12`](docs/12-prompt-rules-after-docs11.md)); a fuller screen loses elements nobody can act on first, then text length, then descriptions, then elements from the bottom. The ids on the lines are the model's own (`e1…eN` by position, after anything that did not fit was dropped). `ModelView` maps them back to the protocol's stable ids before an action is dispatched.

Golden tests: `tools/tests/golden_v1/` holds ModelView dumps (`.in.json`) and what `to_v1.py` writes for each (`.user.txt`, `.ids.json`).

- `python tools/executor_v1/make_golden.py` writes the outputs with `to_v1.py`; `--check` compares instead.
- `tools/tests/test_golden_v1.py` (part of the Python tests above) fails when a file is not what `to_v1.py` gives.
- `PromptV1GoldenTest` (JVM) fails when the Kotlin port gives different bytes for any case.
- `PromptV1RealScreensTest` (JVM) rebuilds the real cases from accessibility trees in `app/src/test/resources/dumps/` with the app's own code. `FF_WRITE_GOLDEN_INPUTS=1 ./gradlew testDebugUnitTest --tests '*PromptV1RealScreensTest'` writes their `.in.json` after a new tree was added.

Where the port follows `to_v1.py` against the wording of docs/10: [`docs/DEVIATIONS.md`](docs/DEVIATIONS.md), item 47.

## Benchmark

Open **Run benchmark** in the app. B1–B4 are the four runs of [`docs/05-benchmark.md`](docs/05-benchmark.md), 30 trials each:

| Button | Variant | Decider | Debounce |
|---|---|---|---|
| B1 | native button | in-app dummy executor | 100 ms |
| B2 | native button | in-app dummy executor | 30 ms |
| B3 | native button | `tools/controller.py bench` over the WebSocket | 100 ms |
| B4 | WebView (`react.html`) | in-app dummy executor | 100 ms |

Keep your hands off the screen during a run: a touch pauses the agent and the trial fails. Each trial appends one row to `logs/bench.csv`:

`run_id,variant,mode,trial,debounce_ms,t_visible,t_event,t_ready,t_recv,t_exec_end,t_clicked,ok`

The screen shows median and p90 of `event_lag`, `build`, `decide`, `act` and `total`, without the first (warm-up) trial and without failed trials. **Export CSV** shares the file.

The bench screen also has a **Send** button that does nothing but log. Tap it through the controller (`tap eN`) to see the safety confirm sheet.

## On-device test run

`tools/device_test.py` drives one emulator or phone through adb and the app's own protocol. It runs the "On device / emulator" checks of [`docs/06-acceptance-tests.md`](docs/06-acceptance-tests.md) and the four benchmark runs, and writes `summary.md`, `bench-summary.md`, `bench.csv`, the protocol log, the app's log lines and screenshots to a folder. It needs a **debug** build (it reads the app's storage with `run-as` and follows the timeline that debug builds mirror to logcat under the tag `Freefall`).

```bash
python -m pip install websockets
python tools/device_test.py --apk app/build/outputs/apk/debug/app-debug.apk --out device-test-out
```

It reports only what it saw: a check it could not carry out is "unverified", and the benchmark table holds only rows the app sent. Two things are done through adb because they need a person otherwise, and the summary says so: screen-capture consent (`appops set … PROJECT_MEDIA allow`), and, when the tap-through of the system settings does not complete, switching the accessibility service on.

In CI the same script runs on an Android 14 emulator in the `device` job of `.github/workflows/android.yml`. The job is off by default because it takes about 15 billed runner minutes with 30 trials. Put the label **`device-test`** on a pull request to run it (30 trials per benchmark run), or **`device-test-quick`** (5 trials), or **`device-test-ui`** (5 trials, and a tour of the UI in light and dark whose screenshots are printed into the job log); take the label off to keep later pushes cheap. Results are in the job summary and in the `device-test-results` artifact. A hosted CI machine with software graphics is much slower than a phone, so read its timings as an upper bound.

The docs/08 UI ran there with `device-test-ui` (run 50679975201, commit `deb71b4`, 2026-12-20, 11 minutes): every "must" check passed, the UI checks are listed in [`docs/DEVIATIONS.md`](docs/DEVIATIONS.md#what-ran-on-a-device-and-what-did-not), and the pictures in [`docs/ui/`](docs/ui/README.md) are from that run.

### Results of the emulator run (2026-12-20)

GitHub Actions run 50586983599 on commit `782ab84`: AOSP emulator image "Android SDK built for x86_64", Android 14 / API 34, 1080x2400, on a hosted 2-core Linux runner with software graphics, system animations off. All on-device checks of `docs/06` passed. Benchmark, 30 trials per run, first trial discarded, no failed trials, median / p90 in ms from the device's own clock:

| Run | Variant | Mode | Debounce | Trials used | event_lag | build | decide | act | **total** |
|---|---|---|---|---|---|---|---|---|---|
| B1 | native | local | 100 ms | 29 of 30 | 8 / 13 | 204 / 209 | 0 / 1 | 2 / 4 | **215 / 218** |
| B2 | native | local | 30 ms | 29 of 30 | 11 / 15 | 49 / 50 | 0 / 1 | 2 / 4 | **63 / 68** |
| B3 | native | remote | 100 ms | 29 of 30 | 11 / 15 | 201 / 210 | 2 / 2 | 2 / 3 | **214 / 218** |
| B4 | webview | local | 100 ms | 29 of 30 | 163 / 168 | 211 / 214 | 1 / 1 | 3 / 6 | **375 / 385** |

How to read it:

- This is an emulator on a small shared CI machine, not a phone. It shows that the pipeline works end to end and where the time goes. It does not show what a Galaxy will do.
- Against the targets of `docs/05`: local `total` median under 250 ms holds for B1 (215) and B2 (63). `build` under 150 ms holds for B2 (49) and not for B1 (204). `build` includes the debounce wait.
- B1's `build` is about two debounce periods. The likely cause, inferred from the timings and not traced event by event: Android sends a follow-up content event about 100 ms after the first one, it lands just as the 100 ms debounce is about to fire, and the wait starts over. At 30 ms the state is built before that event arrives.
- B3: the controller ran on the same machine and was reached through the emulator's host loopback, so its `decide` of 2 ms says nothing about a LAN.
- B4: `event_lag` of 163 ms is how long the WebView took to report the page's change to accessibility.
- The first state for Settings arrived 1.4 s after `open_app` on a cold start and 0.5 s on a warm start.

## Safety

- **Confirm:** a tap whose target, an ancestor, or a neighbour in the same row says send, pay, buy, purchase, order, checkout, delete, remove, uninstall, transfer, post, publish, share, call or subscribe (`res/raw/safety_rules.json`) shows a sheet with a 3 s countdown. You can allow or cancel; the controller can approve with `confirm`. With no approval the action is cancelled.
- **Block:** typing into a password field, and any action inside a package on your list of blocked apps (Settings).
- **Screen capture** happens only after you allow it for the session, and only when the controller sends `get_frame`.
- The **local server** is off by default and listens on 127.0.0.1 only. Set a token before you switch it on: without one, any app on the phone could connect to it.

## Code map

```
app/src/main/java/dev/zenithblue/freefall/
  a11y/     FreefallA11yService, NodeWalker, EventBuffer (debounce)
  state/    ScreenStateBuilder, StableIdGen, StateDiff, StateHub, LoadingHeuristics
  act/      ActionParser, ActionDispatcher, GestureHelper
  arbiter/  TouchArbiter, AgentState
  safety/   SafetyGateT1, ConfirmCoordinator
  net/      Protocol, ControllerClient, LocalServer, MiniWsServer, MessageRouter
  capture/  FrameCapture, ProjectionService
  overlay/  OverlayController (bar, touch watcher, review sheet, drawings), CommandBarView, OverlayView (finger and drawings),
            Drawings, FingerPlan, BarModel, Palette
  notify/   SessionNotification (Stop and Close)
  task/     TaskLog (the last tasks on Home)
  exec/     ModelView, PromptV1, ModelPrompt (the executor model's prompt, docs/10), ExecutorLoop (subgoal → steps),
            ExecutorService (the :executor process), ExecutorHost, LlamaEngine + LlamaNative (JNI), ModelStore, CpuInfo
  bench/    ReactBench, DummyExecutor, BenchStats, LatencyLog
  log/      Timeline
  ui/       HomeActivity, OnboardingActivity, SettingsActivity, DeveloperActivity, FreefallTileService, BenchActivity, Settings
app/src/main/cpp/                        ff_engine (llama.cpp wrapper with prefix reuse), its JNI face, CMakeLists
third_party/llama.cpp                    git submodule, tag b13550
app/src/main/assets/action.schema.json   JSON Schema of the action grammar
tools/controller.py                       reference controller
tools/executor_v1/                        to_v1.py (reference converter of the prompt format), make_golden.py
```

The state pipeline, the parser, the safety rules, the arbiter and the local WebSocket server are plain Kotlin without Android types, so they are covered by JVM unit tests in `app/src/test`.
