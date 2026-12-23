# 13. A planner for the phone: the brain bridge

The app has everything on the phone's side: the screen state, the actions, the safety gate, the
on-screen UI and the on-device executor. What it never had is a planner; `tools/controller.py` is a
console for a person. This document describes how a planner is attached without writing one.

## The brain

[walidboulanouar/freefall](https://github.com/walidboulanouar/freefall) is an open-source (MIT) voice
and screen agent for Mac, Windows and Linux that happens to share this project's name. Its server,
which it calls the **brain**, holds what is missing here: a planner model that writes one command per
line, a fast decision model for small questions, a safety gate, a task list, and adapters for any
model provider (hosted or on your own computer). Its clients are desktop programs. It has no Android
code and knows nothing of this app.

`brain/UPSTREAM` names the one commit of it that this repository is built and tested against.
`brain/setup.sh` fetches exactly that commit, applies the changes in `brain/patches/`, and installs
it into `brain/.venv`. Nothing of the brain is copied into this repository except those changes.

### What is changed in the brain

| Patch | What it does |
|---|---|
| `0001-android-platform` | A fourth platform, `android`. The planner's prompt is about a phone (taps, swipes, apps opened by name, no shortcuts, no pointer). `press` takes one phone key: back, home, recents, notifications, quick_settings or enter. `move`, `hold`, `release`, `copy`, every other key and every key combination are turned away **inside the brain** when the line is read, with what to write instead, so the model reads why and the task goes on. The brain's gate treats the navigation keys like Escape; Enter is still checked. "go back", "home", "recent apps" and "show notifications" need no model. Computers behave as before; the patch's own tests check both. |
| `0002-phone-steps` | A capability, `subgoals`, for a phone client that has a small model of its own. The planner may then write `do "short step"`, and that model makes the taps. The line exists only for such a client; it ends the planner's turn; the brain's gate checks it and always asks for a step whose words name a send, a delete, a payment or a sign-in; a step that was not finished goes back to the planner (`step_not_done`), twice in a row at most. See "Steps for the model on the phone". |

Each patch is a commit made in a checkout of the pinned commit (`git format-patch`), so it can be
offered to that project as it is. The brain's own test suite (5,256 tests at the pinned commit) was
run with the patches applied; see "Tests".

## The bridge

`tools/brain_bridge.py` sits between the two and translates:

```
phone app  ── docs/04 protocol ──  bridge  ── brain protocol v1 ──  brain  ── your model provider
            (the app dials in)             (loopback, same computer)
```

- The app dials the bridge exactly as it dials `controller.py`: enter `ws://<computer>:8766` under
  Developer → Controller URL, with the optional token.
- The bridge dials the brain at `ws://127.0.0.1:8765/v1/session`. The brain listens on its own
  computer only, so the bridge runs beside it.
- The bridge has no model, no key and no state of its own beyond the current screen.

### Run it

```bash
brain/setup.sh                                   # once, and after UPSTREAM or a patch changes
brain/.venv/bin/freefall serve --provider <vendor:model> --decider local
brain/.venv/bin/python tools/brain_bridge.py --token <the app's token>
```

Then allow screen capture on the phone (Developer → Screen capture) and type a request on the
command bar. `--text "…"` sends one request from the computer instead and exits when the brain has
finished it (exit code 0 for done, 1 for stopped). `--mode dry-run` lets the brain plan without
anything being done on the phone. `--log file.jsonl` records every message of both sides (frames as
their length only). `--platform macos` (or `windows`, `linux`) is for a brain without the patches:
it then plans as for a computer, and only Enter and Escape of its keys reach the phone.

The brain's README lists the provider strings and where it reads keys from (environment variables,
at call time). No key belongs in this repository or in the app. To try the chain without any model
or key, use the brain's scripted provider:

```bash
printf 'open "Settings"\n---\ndone "opened"\n' > /tmp/plan.txt
FREEFALL_FAKE_SCRIPT_FILE=/tmp/plan.txt brain/.venv/bin/freefall serve --provider fake:scripted --decider local
```

## What is translated

| Brain | | App | Note |
|---|---|---|---|
| `session.create` | ← | `hello` | screen size from `w`, `h`; `instructions` go on as `memory.set` |
| binary screen frame, `media.frame.meta` | ← | `get_frame` → `frame` | the brain does not plan without a picture |
| `ax.elements` | ← | `state`, `diff` | one table per frame, see below |
| `client.state` | ← | the focused node | so the brain's gate knows where Enter would go |
| `input.text.append` | ← | `user_text` | sent after a fresh frame |
| `computer.commands` | → | `act` | one line each, see below |
| `do "step"` in `computer.commands` | → | `subgoal`, then `exec_end` back | see "Steps for the model on the phone" |
| `computer.command.results` | ← | `action_result` | followed by a fresh frame, changed screen or not |
| `computer.input.nack` | ← | `paused` by the user, `stopped` | the user's touch stops the brain's plan too |
| `say` | → | `say` | |
| `computer.label.updated` | → | `status` | "Listening" and "Idle" clear the line: the phone has no open microphone |
| `error` | → | `notice` | |
| `confirm.request` | → | `ask` | the user answers on the phone, see "Two safety gates" |
| `confirm.reply` | ← | `answer` | yes only when the user pressed Allow |
| drawing lines | → | `draw`, `clear`, `say` | see "Drawings" |
| `draw.event` | ← | `draw_closed` | the user removed a drawing |

A frame and its table are sent when a screen has settled, before every request, and after every
command. The app sends the picture at `--frame-side` pixels on its longer side (672 by default).

### Elements

Every node of the state becomes one row of the brain's table: a number from 1 in the app's order,
a role, a name, and its box in the frame's pixels. The bridge remembers which id each number stands
for, per table, and an element line (`press #7`) is looked up in the table the brain names.

| App | Brain |
|---|---|
| `r`: btn, edit, sw, chk, tab, list, img, txt | role: AXButton, AXTextField, AXCheckBox, AXCheckBox, AXTab, AXScrollArea, AXImage, AXStaticText (the brain shows them to the model without "AX") |
| `t` | `title` |
| `d`, when it differs from `t` | `label` |
| `rid` | `id` |
| flag `k`, `K` | `value`: "on" or "off" |
| flag `x` | `enabled`: false |
| `b` on the 0–1000 grid | `x`, `y`, `w`, `h` in frame pixels |

Never listed: the keyboard's node (`r` = ime) and any node with the password flag `p`, with or
without text. The brain's protocol asks for the second. A table holds at most 150 rows; on a longer
screen everything that can be acted on stays and plain text is dropped first.

### Commands

| Brain's line | App's action |
|---|---|
| `press #N`, `click #N`, `focus #N` | `tap` on that node |
| `type #N "text"` | `type` with that node's id |
| `type "text"` | `type` into the focused field; a text that ends in a new line is sent with `submit` |
| `click X Y` | `tap` at the point, frame pixels scaled to the 0–1000 grid; `x2`, `x3` and `double` repeat it |
| `click X Y right` | `long_press` |
| `drag X1 Y1 X2 Y2` | `swipe` |
| `scroll X Y DX DY` | `swipe` the other way by the same distance, moved away from an edge when it starts too near one |
| `press return`, `press enter` | `key` enter |
| `press back`, `home`, `recents`, `notifications`, `quick_settings` | the same `key` (platform android) |
| `press escape` | `key` back |
| `open "Name"` | `open_app` by name |
| `open "https://…"` | `open_url` |
| `wait MS` | `wait` |
| `move`, `inspect`, `say`, `done`, `note`, `task` | nothing on the phone; answered as done |
| any other key, `hold`, `release`, `copy`, other links | refused as `bad_command` |

The app's refusals go back in the brain's words, so its planner can try another way where the
brain allows that: `stale_id` and `not_found` become `stale_target`, `not_actionable` becomes
`element_disabled`, an app name nobody has becomes `open_not_found`. A block by the phone's safety
gate, a pause and a stop end the brain's task.

### Drawings

The bridge tells the brain that this client draws, so its planner may mark up the screen, also in
its Guide mode ("show me how"). The brain has many shapes and options; the app has five kinds
(docs/04). What arrives:

| Brain's line | App's `draw` item |
|---|---|
| `box`, `highlight`, `ellipse`, `circle`, on `#N` or at a place, with a label | `circle` on that node or at the centre, with the label |
| `arrow X1 Y1 X2 Y2`, `arrow #N` | `arrow`; a label comes as a `note` beside it |
| `point X Y`, `point #N` | `pointer`; a label comes as a `note` |
| `step K …` | `note` "K. label" |
| `label`, `card`, `text` | `note` (120 characters) |
| `line`, `stroke`, `pen`, `marker` | `path` |
| `answer "…"` | `say`: the reply on the command bar (600 characters) |
| `erase @id`, `clear` | `clear` for that drawing, or for all |

`@id` names a drawing, as the app's `did` does. A drawing without `keep` gets `ms` 6000, the way
the brain's own clients let it fade. Colours, widths, speeds and icons are dropped. A drawing is
answered as shown, never as an action, and no new frame follows it.

## Steps for the model on the phone

With the on-device executor (docs/09) the planner does not have to write every tap. When the app's
`hello` says that an executor runs on the phone (`"executor":true`), the bridge tells the brain so
(capability `subgoals`), and the planner may write

```
do "Open Network & internet"
```

The bridge sends the step to the app as a `subgoal`, with the user's request as its `goal`. The
phone then acts on each settled screen, with no round trip to the planner, until the step is
`done` or given up on. A step that names its thing ("Open Network & internet", "Turn on Dark
theme", "Scroll down to About phone") is carried out by the app's own code, which finds the
element by its name and scrolls to it when it has to; the phone's model decides where that code
cannot tell (DEVIATIONS item 92). `--steps model` sends every step to the model instead, to
compare the two on the same tasks ([docs/14](14-measuring.md) does that for a list of them). The bridge waits for the app's `exec_end` (docs/04) and
answers the brain:

| How the step ended | What the brain gets |
|---|---|
| the phone's model said `done` | ok, and a fresh frame |
| it gave up (`escalate`): the named thing is not there, the model went in circles, backed out of the app or ran out of steps (DEVIATIONS item 93) | `step_not_done`, with its reason |
| the app's safety gate refused one of its taps | `step_not_done` |
| no answer in 120 s | the step is taken back (`subgoal_cancel`), `step_not_done` |
| the model on the phone is not there after all | `step_not_done` |
| the user touched the phone or pressed stop | the step is taken back and the brain's task stops, as for any line |

After `step_not_done` the planner is told that the step did not finish and may have tapped on the
way, and to make the taps itself from the new screenshot. A third unfinished step in a row stops
the task.

Who checks what: the brain's gate sees the step's words, and asks the user (on the phone) for one
that names a send, a delete, a payment or a sign-in. It cannot see the taps. Those are checked
where they happen: every action of the phone's model goes through the app's own gate like any
other action, and that gate asks the user where it has to. The planner's prompt also tells it to
make such taps itself.

`--steps off` keeps the planner on single taps even when the phone has a model.

## Two safety gates

The brain checks each line before it sends it. The app checks each action before it does it, and
can ask the user with its countdown sheet. Both stay on, and the phone's gate has the last word.
The bridge never answers the app's `confirm_needed`; only the user does, on the phone.

When the brain's gate wants a yes (`confirm.request`, for example before Enter in a field it knows
nothing about), the bridge puts it to the user with the app's `ask` (docs/04): the same sheet, with
"Allow this?" and the brain's summary of the line, Allow and Cancel, and the brain's countdown
(3 to 120 s). Only a press of Allow is a yes. Cancel, the time running out, another sheet being up,
an app from before `ask`, and a lost connection are all a no. A yes lets the brain send the line;
the app's own gate then still checks the action.

The two sheets share one place on the screen. When the app's own review sheet comes up while a
question of the brain is showing, the review takes its place and the question is answered no at
once; a tap on a sheet only ever answers the sheet it is on.

## What leaves the phone

With the bridge running, screenshots, the text of the elements on screen and your requests go from
the phone to the bridge, from there to the brain on the same computer, and from the brain to the
model provider you started it with. A model on your own computer keeps all of it there. The
connection from the phone to the bridge is a plain WebSocket on your network: set a token in the
app and pass the same one to the bridge.

## What does not fit yet

1. **One name for the whole phone.** The brain takes element tables only from a client bound to one
   app. The bridge binds its session to the name "Phone" (`--target`) and sends the elements of
   whatever is in front. Nothing in the brain had to change for that.
2. **A screenshot on every turn.** The app's design sends text states; the brain wants a picture
   too. That costs time and image tokens on each turn.
3. **When to hand over a step is the planner's guess.** The prompt tells it what the phone's
   model is good for (a named thing on this screen or one screen away), from how that model was
   trained (docs/11). Whether a real planner follows that well, and how often the small model
   finishes what it is given, is not known: both have only met scripted stand-ins of each other.
4. **No voice.** The brain takes audio; the app's microphone button sends none yet.
5. **A double tap is two taps** sent one after the other; the app has no action that guarantees
   their timing.
6. **How well a real model does with the Android prompt is not known.** The prompt was written
   from the brain's own prompts for computers and has only been read by the scripted model.

## Tests

`tools/tests/test_brain_bridge.py`, three layers:

- the translation as plain functions (lines, tables, actions, errors);
- whole conversations between a simulated phone (`tools/tests/fake_phone.py`) and a stand-in brain,
  over real sockets;
- the same against the brain itself (with the patches) and its scripted offline model, when the
  tests run in `brain/.venv`: an app is opened, an element pressed, text typed, a point tapped, a
  list scrolled, the phone's keys pressed, desktop lines turned away by the brain without ending
  the task, "go back" done without a model, the brain's question answered yes and no on the phone,
  a drawing shown, a step handed to the phone's model (finished, given up on and then done by
  the planner, not offered to a phone without a model, asked about when it names a send), and the
  task finished. The CI job `brain` runs these on every pull request.

The brain's own tests, with the patches applied, in a checkout of the pinned commit on Linux:
`tests/test_android_platform.py` (new, 48 tests) and `tests/test_phone_steps.py` (new, 26 tests)
pass, and the whole suite gives the same result as before the patches, 2 failures that come from
the machine it ran on (it ran as root, and through a proxy) and are there without the patches too. Its Rust protocol crates build and pass with the
new platform. Its Swift app was not built (no Mac here); the patch does not touch it.

On an emulator, `tools/device_test.py` (the CI job `device`, which runs with the label
`device-test` or `device-test-quick`) has three checks for this page:

- `ask`: the question sheet comes up for `ask`; no answer and Cancel are a no, a tap on Allow is a
  yes.
- `sheets`: a question is showing, an action then needs the app's own review, and Allow is
  pressed on the review sheet. The question has to be answered no before that press, and the
  action has to go through.
- `bridge`: the patched brain, with its scripted offline model, plans one request, and the real
  bridge carries it out through the app: Settings is opened by name, one step goes to the
  on-device executor with the model of docs/11 (`do "Open Network & internet"`), the home key is
  pressed, and the task ends. The app stays connected to the test script, which passes every
  message between the app and the bridge unchanged; the app dialling the bridge's address itself
  is the one part this does not exercise. What passes the check is the path. Whether the small
  model finished its step is written into the report and is not what passes it.

`ask` and `bridge` passed in GitHub Actions run 51075802179 on commit `5585ac6` (2026-12-22, Android 14 emulator,
x86_64, with the label `device-test-quick`), together with the 28 older checks. In the `bridge`
check the brain sent `open "Settings"`, `do "Open Network & internet"`, `press home` and
`done "finished"`; the on-device model made two decisions for its step (a tap on the row, then
`done`), the Network & internet page came up, and the launcher was in front at the end. That is one
request with a scripted planner on an emulator: it shows that the path works, not how good either
model is, and an emulator's timings are not a phone's.

`sheets` came later, with the fix it checks, and passed in run 51107122544 on commit `31c7439`
(same day, same emulator image) together with the other 30: with a question's sheet up, a tap on
"Send" raised the review sheet, the question was answered no ("busy") before Allow was pressed,
and the Allow let the tap through.

Not tested: any real model as the planner (no key is used anywhere in this repository's checks),
and a real phone.
