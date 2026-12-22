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
`brain/setup.sh` fetches exactly that commit, applies the changes in `brain/patches/` (none yet), and
installs it into `brain/.venv`. Nothing of the brain is copied into this repository.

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
their length only).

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
| `computer.command.results` | ← | `action_result` | followed by a fresh frame, changed screen or not |
| `computer.input.nack` | ← | `paused` by the user, `stopped` | the user's touch stops the brain's plan too |
| `say` | → | `say` | |
| `computer.label.updated` | → | `status` | "Listening" and "Idle" clear the line: the phone has no open microphone |
| `error` | → | `notice` | |
| `confirm.request` | → | `notice`, and the answer is no | the brain's own rule for a client that cannot ask |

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

## Two safety gates

The brain checks each line before it sends it. The app checks each action before it does it, and
can ask the user with its countdown sheet. Both stay on, and the phone's gate has the last word.
The bridge never answers the app's `confirm_needed`; only the user does, on the phone.

## What leaves the phone

With the bridge running, screenshots, the text of the elements on screen and your requests go from
the phone to the bridge, from there to the brain on the same computer, and from the brain to the
model provider you started it with. A model on your own computer keeps all of it there. The
connection from the phone to the bridge is a plain WebSocket on your network: set a token in the
app and pass the same one to the bridge.

## What does not fit yet

1. **The brain thinks it is planning for a desktop.** It knows macOS, Windows and Linux. The bridge
   names one of them (`--platform`, macOS by default, because only that prompt tells the model about
   `open "Name"`), and the prompt then talks about keyboard shortcuts and the mouse. A real model
   will write lines a phone cannot do, and each of those ends its task.
2. **One name for the whole phone.** The brain takes element tables only from a client bound to one
   app. The bridge binds its session to the name "Phone" (`--target`) and sends the elements of
   whatever is in front.
3. **A screenshot on every turn.** The app's design sends text states; the brain wants a picture
   too. That costs time and image tokens on each turn.
4. **The brain's confirm requests are answered no.** The app has no message for a question from
   the planner.
5. **The on-device executor is not used.** The brain's planner writes every single action.
6. **No voice.** The brain takes audio; the app's microphone button sends none yet.

## Tests

`tools/tests/test_brain_bridge.py`, three layers:

- the translation as plain functions (lines, tables, actions, errors);
- whole conversations between a simulated phone (`tools/tests/fake_phone.py`) and a stand-in brain,
  over real sockets;
- the same against the brain itself with its scripted offline model, when the tests run in
  `brain/.venv`: an app is opened, an element pressed, text typed, a point tapped, a list scrolled,
  and the task finished. The CI job `brain` runs these on every pull request.

Not tested: any real model as the planner (no key is used anywhere in this repository's checks),
and the phone.
