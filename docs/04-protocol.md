# Protocol v1 (app ⇄ controller)

Transport: WebSocket, compact JSON, one message per frame. Every message has `v:1` and `type`. Timestamps are device `elapsedRealtimeNanos` (`_ns`) unless marked `_ms` (wall clock, epoch ms). Controller and executor are the same thing from the app's point of view.

## App → controller
```json
{"v":1,"type":"hello","device":"Pixel 8 / API 35","app":"0.1.0","w":1080,"h":2400,"token":"<from settings>"}
```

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
If the controller misses a `base`, it sends `get_state` and the app replies with a full `state`.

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
| done | `{"done":"Dark theme is off"}` |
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
`say` shows text in the status pill for 3 s (voice output comes later).
