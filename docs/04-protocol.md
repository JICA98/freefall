# Protocol v1 (app ⇄ controller)

Transport: WebSocket, compact JSON, one message per frame. Every message has `v:1` and `type`. Timestamps are device `elapsedRealtimeNanos` (`_ns`) unless marked `_ms` (wall clock, epoch ms). Controller and executor are the same thing from the app's point of view.

## App → controller
```json
{"v":1,"type":"hello","device":"Pixel 8 / API 35","app":"0.1.0","w":1080,"h":2400,"token":"<from settings>"}
```
`hello` also carries `"instructions":"…"` when the user wrote custom instructions in Settings (at most 2,000 characters); the key is left out when there are none. It carries `"executor":true` when an on-device executor runs with this session (the setting allows one and its model is installed), so a planner knows that a `subgoal` has someone to go to; the key is left out otherwise.

**Full state**
```json
{"v":1,"type":"state","seq":42,"pkg":"com.android.settings","act":".Settings","ime":false,"rot":0,
 "stable":true,"loading":false,"n":28,"trunc":false,"t_event_ns":123,"t_ready_ns":456,
 "nodes":[
   {"id":"e1","r":"edit","t":"Search settings","rid":"search_action_bar","b":[42,95,958,140],"f":"ce"},
   {"id":"e7","r":"btn","t":"Display & touch","d":"","b":[0,610,1000,668],"f":"c"},
   {"id":"e9","r":"sw","t":"Dark theme","b":[820,700,960,740],"f":"ckK"}
 ]}
```
Omit empty fields (`d:""`, `rid:null`) to save tokens.

**Size (docs/09 §1).** A state is kept under about 900 tokens for the on-device model, counted as 4 characters of the compact JSON `{"pkg","n","trunc","nodes"}` per token. `t` and `d` hold at most 60 characters, and `d` is left out when it only repeats `t`. Nodes off the screen are not sent. When a screen is still too large, plain text far from anything that can be acted on goes first, then `t` and `d` are cut to 40 characters, and `trunc` is `true`.

**The keyboard.** Its keys are never sent. While it is open, `ime` is `true` and the state holds one node `{"id":"e52","r":"ime","t":"keyboard","b":[0,620,1000,960]}` over the area it covers, plus up to three words from its suggestion strip as ordinary nodes. The `ime` node is not a target (an action on it is answered `stale_id`); text is entered with `type`.

**Diff** (same screen, small change)
```json
{"v":1,"type":"diff","seq":43,"base":42,"stable":true,"loading":false,"t_event_ns":789,"t_ready_ns":901,
 "add":[{"id":"e31","r":"btn","t":"OK","b":[700,1500,900,1560],"f":"c"}],
 "chg":[{"id":"e9","f":"ck"}],
 "rm":["e12"]}
```
If the controller misses a `base`, it sends `get_state` and the app replies with a full `state`. While the app knows of changes it has not read yet (an accessibility event since its last state, a walk of the screen under way, an app window that has no content yet), that reply is its last state with `"stable":false`, and the state it is reading follows in full as soon as it is there. A controller that acts on stable states so never acts on a screen the app itself knows to be old (DEVIATIONS item 93).

**Action result** (one per action)
```json
{"v":1,"type":"action_result","aid":"a17","i":0,"ok":true,"err":null,
 "t_recv_ns":1000,"t_exec_start_ns":1010,"t_exec_end_ns":1030,"t_next_stable_ns":1210,"state_seq":44}
```
`err` values: `stale_id`, `not_found`, `not_actionable`, `paused`, `stopped`, `blocked:<reason>`, `cancelled_by_user`, `gesture_cancelled`, `timeout`, `bad_action`.

**`open_app` by name.** A value that is not a package name is taken as the app's name as the launcher shows it, in the phone's language (at most 80 characters). The app looks for a launcher entry with exactly that label, then for one that differs only in case. One match: it opens, after the safety gate has checked the package (denylist). No match, or more than one: `err` is `bad_action` and the result also carries `"candidates":[{"name":"Notes","pkg":"com.vendor.notes"},…]` (at most 8; for no match these are the apps whose name contains the value or is contained in it, possibly none). A part of a name never opens an app.

**Other app events**
```json
{"v":1,"type":"paused","by":"user","t_ns":0}
{"v":1,"type":"resumed","t_ns":0}
{"v":1,"type":"stopped","by":"user"}
{"v":1,"type":"confirm_needed","aid":"a18","i":0,"reason":"send","target":"e22","text":"Send"}
{"v":1,"type":"frame","req":"f3","jpeg_b64":"...","w":302,"h":672,"t_capture_ns":0}
{"v":1,"type":"bench","run":"r1","variant":"native","trial":5,"t_visible_ns":0,"t_event_ns":0,"t_ready_ns":0,"t_recv_ns":0,"t_exec_end_ns":0,"t_clicked_ns":0}
```

**From the command bar and the drawings** (docs/08)
```json
{"v":1,"type":"user_text","text":"put the legend on the right","t_ns":0}
{"v":1,"type":"user_voice","state":"start","t_ns":0}
{"v":1,"type":"draw_closed","did":"d1","by":"user"}
{"v":1,"type":"draw_gone","did":"d1","why":"target_removed"}
{"v":1,"type":"reset_memory"}
{"v":1,"type":"answer","qid":"q1","ok":true,"by":"user"}
```
- `user_text`: the user typed this into the bar and pressed send. It is sent whatever the agent is doing, and it does not stop a task. A request from the user also sets a paused or stopped agent running again, so `resumed` may come just before it.
- `user_voice`: the microphone button was switched on (`"start"`) or off (`"end"`). No audio is sent yet.
- `draw_closed`: the user removed a drawing with its X. `by` is always `"user"`.
- `draw_gone`: the app removed a drawing itself. `why` is `"target_removed"` (the element it was anchored to is no longer in a stable state) or `"expired"` (its `ms` ran out). A drawing removed with `clear` is not reported.
- `reset_memory`: the user pressed "Reset memory" in Settings.
- `answer`: the reply to the controller's `ask` (below). `ok` is `true` only when the user pressed Allow, and `by` is then `"user"`. Cancel is `false` by `"user"`; the time running out is `false` by `"timeout"`; `false` by `"busy"` means that the user could not answer: another question or the review sheet of an action was up, so nothing was shown, or the review sheet of an action took the question's place while it waited. The two sheets share one place on the screen, a review always wins it, and a tap on a sheet answers that sheet only (`SheetDesk`).

## Controller → app
**Act** (1–3 actions recommended, max 8)
```json
{"v":1,"type":"act","aid":"a17","seq":42,"actions":[{"tap":"e14"},{"type":{"id":"e3","text":"wifi","submit":true}},{"key":"back"}]}
```
`seq` = the state the controller decided on. The app runs the batch even if newer states exist, but ids must resolve in the latest or previous state.

Action forms (exactly one key per object):
| Action | Form |
|---|---|
| tap by id | `{"tap":"e14"}` |
| tap by point (0–1000) | `{"tap":{"x":500,"y":620}}` |
| long press | `{"long_press":"e14"}` or `{"long_press":{"x":..,"y":..}}` |
| type | `{"type":{"id":"e3","text":"hello","submit":false}}` (`id` optional = focused field) |
| scroll | `{"scroll":{"id":"e20","dir":"down"}}` (`id` optional) |
| swipe | `{"swipe":{"x1":500,"y1":800,"x2":500,"y2":200,"ms":250}}` |
| key | `{"key":"back"}` back, home, recents, notifications, quick_settings, enter |
| open app | `{"open_app":"com.android.settings"}` (package name) or `{"open_app":"Settings"}` (app name) |
| open url | `{"open_url":"https://example.com"}` |
| wait | `{"wait":{"ms":500}}` or `{"wait":{"until":"stable"}}` |
| done | `{"done":"Dark theme is off"}` (from the on-device executor the text is the subgoal, word for word: read it as "subgoal finished", not as a result, docs/11) |
| escalate | `{"escalate":"two matching Send buttons"}` |

This is also the **executor's output format** in later milestones, so keep the parser strict and fast. Write the grammar as a JSON Schema in `app/src/main/assets/action.schema.json`.

**Other controller messages**
```json
{"v":1,"type":"get_state"}
{"v":1,"type":"get_frame","req":"f3","max_side":672}
{"v":1,"type":"highlight","id":"e9","ms":800}
{"v":1,"type":"say","text":"Turning off dark theme"}
{"v":1,"type":"confirm","aid":"a18","i":0,"ok":true}
{"v":1,"type":"resume"}
{"v":1,"type":"stop"}
{"v":1,"type":"bench_start","variant":"native","n":30,"mode":"remote"}
```
**A question for the user** (docs/13)
```json
{"v":1,"type":"ask","qid":"q1","text":"Allow this? press enter (send)","ms":30000}
```
The planner wants a yes before it goes on. The app shows its sheet with the text (at most 200 characters), Allow and Cancel, and a countdown of `ms` (3,000 to 120,000, default 30,000), and answers with `answer` (above). One question at a time. A yes allows nothing in the app by itself: an action that follows is checked by the safety gate like any other, and may get its own review sheet. `stop` answers an open question no.

`say` is the agent's reply on the command bar. It stays until the next `say` or until the user sends something. With `"stream":true` the text is appended to the reply that is there; without it (or with `false`) it replaces the reply. At most 600 characters are kept.

**The command bar and the drawings** (docs/08)
```json
{"v":1,"type":"say","text":"Opening Display…","stream":false}
{"v":1,"type":"status","text":"Step 2 of 4 · Display settings"}
{"v":1,"type":"notice","text":"20% of this week's usage","ms":20000}
{"v":1,"type":"draw","items":[
  {"did":"d1","kind":"circle","target":"e9","label":"Tap here","ms":0},
  {"did":"d2","kind":"arrow","from":{"x":500,"y":300},"target":"e14"},
  {"did":"d3","kind":"note","at":{"x":120,"y":700},"text":"Dark theme lives under Display"},
  {"did":"d4","kind":"pointer","target":"e22"},
  {"did":"d5","kind":"path","pts":[[100,100],[140,120],[180,160]],"closed":false}
]}
{"v":1,"type":"clear","dids":["d1"]}
{"v":1,"type":"clear"}
```
- `status`: the current step in plain words, for the bar's one status line (at most 80 characters shown). An empty text takes it away. Without a `status` the bar says what the finger is doing, or shows the last line of the reply.
- `notice`: a short line on the bar that goes away after `ms` (1,000 to 60,000, default 20,000). It never stops or pauses anything.
- `draw`: 1 to 20 items. `did` is the controller's name for a drawing (1 to 32 letters, digits, `_`, `.` or `-`); sending a `did` again replaces that drawing. Coordinates are 0–1000.

| kind | takes | what it shows |
|---|---|---|
| `circle` | `target` or `at`, optional `label` | an outline a little larger than the element, with the label next to it |
| `arrow` | `target` or `at`, optional `from` | a curved arrow from `from` to the edge of the element; without `from` it comes in from the emptier side |
| `note` | `at` or `target`, `text` | a small card of at most three lines; anchored to an element it sits under it, or above it when there is no room |
| `pointer` | `target` or `at` | the finger dot with a pulsing ring |
| `path` | `pts` (2 to 200 points), optional `closed` | a freehand line |

  `target` is an element id of the screen that is up when `draw` arrives. The drawing follows that element from state to state; when a stable state no longer has it, or shows another package or activity (ids are per screen), the drawing fades and the app sends `draw_gone`. `ms` hides a drawing after that many milliseconds (0 or absent: it stays). Every drawing has an X at its upper-left corner (an arrow has it at its tail); a tap on it sends `draw_closed`. A message with an item the app cannot read is answered with one `error` and nothing of it is drawn.
- `clear`: removes the named drawings, or all of them without `dids`.

Guide and do need no mode: a planner sends `draw` to show something and `act` to do it.

**The on-device executor** (docs/09 §3)

The executor is a second client of this protocol. It runs in a process of its own on the phone and connects to the app's local server; what it sends is an ordinary `act`. Five messages exist for it.

```json
{"v":1,"type":"subgoal","sg":"s3","subgoal":"Open Display settings","goal":"Turn on dark theme"}
```
Controller → app. Work for the on-device executor; the app passes it on as it is (`goal` defaults to `subgoal`). A new `subgoal` replaces the one in work. The executor then acts on each settled screen until it sends `done` or `escalate`, which the controller sees as an `action_result` like any other. When no executor runs on the phone the app answers with `error`. `stop` stops it like everything else; after a user touch it waits for `resumed`.

A subgoal that names its thing ("Open Display", "Turn on Dark theme", "Scroll down to About phone") is first carried out by the app's own code, without the model: it finds the element by its name, scrolls the list when the name is not on the screen, taps, and ends the subgoal with `done` or, when the name is nowhere, with `escalate` and the reason. The model takes over wherever that code cannot tell, and gets one turn when the name is not on the page, to go to the page it is on; the code looks again on each screen that is new to it (DEVIATIONS item 92). The optional `"mode":"model"` switches this off for one subgoal, so that every step is the model's; any other value, or none, is the default.

```json
{"v":1,"type":"exec_status","state":"ready","detail":"2 threads pinned to CPUs 5-6 (allowed 0-3,5-6; big cores 4-7), loaded in 2300 ms","model":"Final | 764 MB | 0.75 B parameters | context 2048"}
{"v":1,"type":"exec_step","sg":"s3","step":2,"seq":41,"aid":"x7","prompt_tokens":730,"cached_tokens":726,"generated_tokens":9,
 "prefill_ms":80.2,"generate_ms":412.0,"total_ms":655.1,"t_ready_ns":0,"t_decided_ns":0,"t_dispatch_ns":0,"ok":true,"by":"model","out":"{\"a\":[{\"tap\":\"e3\"}]}"}
```
Executor → app, and passed on to the controller. `exec_status.state` is `loading`, `ready` or `unavailable` (with the reason in `detail`). `exec_step` is one decision: `by` says whose, `"model"` or `"rule"` (the app's own code for a named subgoal, or one of the loop's own endings; the token counts and the model's times are 0 then). `total_ms` runs from the state being ready (`t_ready_ns`) to the dispatcher starting on the first action (`t_dispatch_ns`); `cached_tokens` is how much of the prompt came from the model's cache; `ok` is whether that first action was accepted; `out` is what the model wrote (its own ids, at most 200 characters), or what the app's code decided, written the same way. The values in the example are made up to show the format.

```json
{"v":1,"type":"exec_end","sg":"s3","result":"done","text":"Open Display settings","steps":3}
{"v":1,"type":"subgoal_cancel","sg":"s3"}
```
`exec_end`: executor → app, and passed on to the controller. The subgoal is over, and how. `result` is `done` or `escalate` (the model's own, with its text; a named subgoal's end by the app's code; and the loop's own endings, each with its reason as the text: after 12 decisions of the model, after the same answer three times on an unchanged screen, when the same answer comes again on a screen the subgoal was on before (going in circles), when the model pressed back or home and that left the app the subgoal began in, or because the model failed), `failed` (the app answered an action with `stopped`, `bad_action`, `cancelled_by_user` or `blocked:…`; that word is the `text`), `replaced` (a new `subgoal` came), `cancelled` (`subgoal_cancel`) or `stopped`. `steps` is how many decisions were made, the model's and the app's own together. A planner waits for this message instead of guessing from `exec_step`.

`subgoal_cancel`: controller → app. Takes the subgoal back: the executor drops it, cancels the model if it is thinking, and answers with `exec_end`, result `cancelled`. Without `sg`, or with an empty one, it takes back whichever is in work; with the `sg` of another subgoal it does nothing. An action that is already with the dispatcher still runs.
