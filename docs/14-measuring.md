# 14. Measuring: the same requests, three ways

Issue 14 asks whether the phone's own model is worth training further for the steps a planner
hands it. That needs numbers from real requests with a real planner: how many get done, and how
long they take, when

| way | what happens |
|---|---|
| `off` | the planner makes every tap itself (the bridge's `--steps off`) |
| `model` | the planner may hand small steps to the phone's model, which decides every one (`--steps model`) |
| `auto` | the same, and the phone's own code carries out a step that names its thing (`--steps auto`, the default; DEVIATIONS item 92) |

`tools/measure.py` runs a list of requests each of these ways and reads the result **from the
phone**, not from what the planner says. `tools/measure_tasks.json` is the list: 20 requests.

Nothing in this repository has run it with a real planner or on a phone. The runs are yours: your
phone, your computer, your planner and its key.

## What you need

- The phone, with the build that has named steps (DEVIATIONS item 92), its on-device model
  installed, and Freefall switched on. Without the on-device model only `off` can be measured,
  and the tool says so.
- A computer with `adb` that reaches the phone (`adb devices`). USB is best: the tool keeps the
  screen on while the phone is plugged in.
- The brain of [docs/13](13-brain-bridge.md) (`brain/setup.sh`), started with the planner you
  want to measure. The brain's README lists the provider strings and where it reads keys from.
  No key belongs in this repository, in the app or on this tool's command line; the tool never
  sees one.

## Run it

```bash
brain/.venv/bin/python tools/measure.py --check-tasks        # 1. do the tasks' commands work on this phone?

brain/.venv/bin/freefall serve --provider <vendor:model> --decider local     # 2. your planner, in its own terminal
brain/.venv/bin/python tools/measure.py --token <the app's token>            # 3. the measurement
```

Then, on the phone: enter `ws://<computer>:8766` as the controller URL (the same address the
bridge uses; stop the bridge first, the two use the same port), and allow screen capture
(Developer → Screen capture). The tool waits for the app, runs, and prints two tables. Leave the
phone alone while it runs: a touch pauses the agent, and that run is then marked.

20 tasks × 3 ways is 60 requests. Useful options:

| option | what it does |
|---|---|
| `--only dark-on,page-display` | only these tasks |
| `--ways off,auto` | only these ways |
| `--repeat 3` | every task three times each way |
| `--task-seconds 300` | how long one run may take before it is ended as `timeout` |
| `--step-seconds 120` | how long the phone's model gets for one step (the bridge's option) |
| `--tasks my_tasks.json` | another task file |
| `--serial <id>` | which phone, when `adb devices` lists more than one |
| `--report measure-out/<time>` | print the tables of an earlier run again |

## What one run is

1. **The state before.** The task's `reset` commands run through `adb shell`, Settings is closed
   (`am force-stop`), and the home key is pressed through the app. Then the task's check is read:
   it has to say "not done". A task that is already done, or whose check gives no answer on this
   phone, is not run and is listed as such.
2. **The request** goes through the bridge, the real one, with `--text` and the way's `--steps`.
   The app stays connected to the tool through all runs; every run gets a bridge of its own, and
   the tool passes every message between the two unchanged.
3. **The end** is the planner's (`done` or `stopped`), or the tool's after `--task-seconds`
   (`timeout`; a step that is still with the phone's model is taken back).
4. **The result** is the task's check, read again, for up to five seconds.

The ways take turns at going first, task by task, so none always meets the fresher phone.

## The tasks

Sixteen change a setting and are checked by reading that setting with `adb shell`: dark theme on
and off, Bluetooth on and off, location off and on, auto-rotate on and off, screen timeout to 5
and to 10 minutes, adaptive brightness off and on, Do Not Disturb on and off, bigger text, touch
sounds off. Four open a page of Settings (display, battery, sound, about phone) and are checked
from the last screen the app reported: the app in front is Settings, and an element begins with
words that are on that page and not on the list that leads to it. That is a weaker check, and the
tables say which check a task has.

The requests are worded so that the planner gets them. The brain answers some requests by
itself, without asking its planner: "go back", and "open" followed by up to four words, which it
takes for an app's name. "Open the display settings" became `open "display settings"`, no app has
that name, and the task ended within a second (seen on the emulator, with any planner it would be
the same). So the page tasks say "Show me the display settings" and the like, and a test asks the
brain's own code that none of the 20 is taken that way. Keep it in mind for tasks of your own.

Left out on purpose: anything that cuts the connection to the computer (Wi-Fi, airplane mode,
mobile data), anything that leaves something behind that adb cannot take away again (an alarm, a
contact, a message), and anything that cannot be set while the phone charges (battery saver).

The words of the page checks come from the emulator's Settings (AOSP, Android 14) and from what
other makers commonly call the same rows. On another maker's Settings a page check can miss; the
tables then show "NOT done" for a page that did come up. The bridge's log of that run
(`logs/<task>-<way>-<n>.jsonl`) has the last screen: add its words to the task's `all`.

### A task of your own

```json
{"id": "dark-on", "say": "Turn on dark theme",
 "reset": ["cmd uimode night no"],
 "check": {"adb": "cmd uimode night", "want": "Night mode: yes"},
 "solve": ["cmd uimode night yes"]}
```

- `say`: the request, as a person would say it.
- `reset`: `adb shell` commands that put the phone into the state before the task.
- `check`: either `adb` (a command) with `want` (a pattern its output has to contain when the
  task is done), or `screen` with `pkg` (a pattern for the app in front) and `all` (patterns, each
  of which has to fit the beginning of some element's text or description; case is ignored).
- `solve`: how adb makes the same change. Only `--check-tasks` uses it, to try the check.

The file's `setup` runs once at the start, `before_each` before every run, and `restore` says how
each setting the tasks touch is read at the start and put back at the end.

## What it changes on the phone

The settings named above, back and forth, through `adb shell`, and "stay awake while plugged in"
for the length of the measurement. All of them are read before the first run and put back as they
were after the last, also when the tool is stopped with Ctrl-C. If it is killed, or the cable is
pulled, they stay as the last task left them.

## What you get

A folder, `measure-out/<time>/`, and nothing leaves the computer except what the brain sends to
its model provider (docs/13, "What leaves the phone"):

- `results.jsonl`: one line per run. `ended` (the planner's `done` or `stopped`, or `timeout`),
  `done` (what the phone said: true, false, or null when the check gave no answer), `seconds`
  (from the request to the end, the planner's thinking time included), `planner_lines` and
  `planner_actions` (what the planner wrote and did itself), `steps` (handed to the phone) with
  `step_ends`, `do` (each step's own words and how the bridge answered the planner), `by_code` and
  `by_model` (who made the phone's decisions), `questions` (the planner asked the user something;
  nobody answers during a measurement, so it is a no), `touched` (someone touched the phone),
  `refused` (actions the phone did not carry out, with its reason).
- `results.md`: the two tables. By way: runs, done on the phone, said done by the planner, the
  median seconds of the runs that were done, and who did the work. By task: one cell per way.
- `logs/`: the bridge's own log of every run, every message of both sides (screenshots as their
  length only).

`do` is the list issue 14 asks for under "record the steps a real planner writes": the wording a
planner really uses, with whether the phone finished it. Steps whose words `auto` could not read
show up there with `by_model` above zero.

## How to read it

- **`off` against `auto`** says whether handing steps to the phone is worth it at all with this
  planner: done-count and seconds.
- **`model` against `auto`** says what the phone's code adds over its model on the steps this
  planner writes.
- **`by_model` under `auto`** is what is left for the model, and so for v6: the steps in `do`
  that the code handed on, and how they ended.
- A way that the planner calls done more often than the phone does is a planner that believes
  the phone too easily; the bridge's logs show where.

Twenty tasks, once each, is a small sample: a difference of one or two tasks between ways is not
a finding. `--repeat 3` gives sixty runs per way.

## Tests

`tools/tests/test_measure.py`:

- the task file (20 tasks, each with a check; none cuts the link or leaves something behind; in
  `brain/.venv`, none is answered by the brain without its planner);
- the page checks on real emulator screens (`tools/tests/golden_v1`): each page is told from the
  Settings list, from the other pages and from the launcher;
- the tasks' own commands against a pretend phone that keeps the settings they name: reset,
  check, solve, and everything put back;
- whole measurements over real sockets with the simulated phone and a stand-in planner: three
  ways, the phone asked each time, the files written, a phone without a model measured one way, a
  task that is already done not run, a run that takes too long ended, the ways taking turns, a
  planner that is not running;
- one measurement with the brain itself and its scripted offline model (in `brain/.venv`, the CI
  job `brain`): the planner says "done" all three ways, the phone agrees for two.

On an emulator, `tools/device_test.py` has two checks (the CI job `device`, with a label):
`measure-tasks` runs `--check-tasks` on that Android, and `measure` runs one task the three ways
with the scripted planner. In run 51290165991 all 16 adb tasks worked on Android 14, and the
one task ended as the planner's script makes it end: said done by the planner all three ways,
done on the phone only with `auto`. The details are in DEVIATIONS, "What ran on a device".
