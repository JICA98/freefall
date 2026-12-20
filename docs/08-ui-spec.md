# 08 · Skydive-style UI for Freefall (agent brief, milestone M6a)

**Point your cloud agent at this file.** It covers only the user-facing UI. The harness (M1) stays as it is: the
same accessibility service, StateHub, ActionDispatcher, TouchArbiter, safety gate and protocol v1. This milestone
puts a product UI on top of it and adds a few protocol messages for drawing on the screen.

Written 2026-12-21 IST by LLM Fine-Tuner from OpenAI's public Skydive pages (launch post, Help Center article
20001745, learn.chatgpt.com/docs/features/skydive). Where a rule below copies Skydive it says **[Skydive]**; where it
is our Android adaptation it says **[Android]**.

---

## 0. What Skydive's UI actually is (public facts only)

| Skydive (Mac/Windows) | Source |
|---|---|
| One small floating bar, opened from anywhere with a shortcut. On Mac it opens at the **top centre** and can be dragged to either top corner; X minimises it. | Help Center |
| The bar has a **text field + microphone**. Voice and typing can be switched mid-session; mute by tapping the mic. While listening it shows a **waveform**. | Help, Learn |
| It starts acting **while you are still talking**, and you can type follow-ups while it works in other apps. | Launch post, Learn |
| It talks back with **on-screen text** (faster than voice), and the user can restyle that text ("make the background blue"). | Launch post |
| It draws **pointers, circles, notes and simple drawings** on top of any app. Each drawing has an **X in its upper-left corner** to remove it; the user can also say "clear it". | Launch post, Help |
| Two modes in one: **guide** ("where do I turn on dark mode?" → it points at the switch) and **do** ("turn it on for me" → it uses its own cursor). | Help |
| It has its **own visible cursor**, with a speed setting (Deliberate / Balanced / Fast) so you can follow along. | Launch post, Help |
| **You always win.** Moving the mouse or typing pauses it; it may take control back when you stop. **Stop** ends the task without closing Skydive; Esc twice within 1 s also stops. | Launch post, Help |
| Before sending a message or permanently deleting, it **asks for review and pauses a few seconds**. | Launch post |
| Settings: shortcut, custom instructions, action speed, model speed (Default / Fastest), "Keep focus in Skydive", reset memory. | Learn, Help |
| Usage notices appear briefly (10 %, 20 % …) and disappear after 20 s without stopping the task; at 50 % it pauses and asks. | Help |

The point of all of this: **the user watches it work and can steer at any moment.** Freefall's current UI is a debug
settings screen plus a text pill. That is the gap this milestone closes.

---

## 1. Scope

In scope:
1. Command bar (overlay) with text input, mic button and waveform states, streaming reply text, stop.
2. The agent's visible "finger": animated pointer, tap ripple, swipe trail, typing caret highlight.
3. Annotations: pointer, circle, arrow, note, freehand path, anchored to element ids, each closable.
4. Guide vs do: the controller decides; the UI must make both look right.
5. Take over / pause / resume / stop UX on top of the existing TouchArbiter.
6. Review-before-risky-action sheet (restyle the existing confirm sheet, same logic).
7. Entry points: Quick Settings tile, persistent notification, optional default-assistant hook (long-press power).
8. A user-facing Settings screen; move all current debug controls under **Developer**.
9. First-run onboarding for permissions.

Out of scope (later milestones): speech recognition itself (only the UI states, with a stub provider), the on-device
model (M5), cloud planner choice, usage billing. Do not touch the dispatcher, safety logic or StableIdGen.

Tech: Kotlin, Android 9+ (API 28) as today; target 36. Views or Compose are both fine, but overlay windows must stay
`TYPE_ACCESSIBILITY_OVERLAY` windows owned by the accessibility service (no `SYSTEM_ALERT_WINDOW` needed). Material 3
with dynamic colour on 12+. No new network dependencies.

---

## 2. Command bar [Skydive → Android]

- **Placement.** A rounded bar, max width 92 % of the screen (480 dp on tablets), at the **top centre below the status
  bar** [Skydive]. Drag to snap to top-left, top-centre, top-right or bottom (above the nav bar / IME) [Android]. Remember
  the position.
- **States** (one view, animated between them):
  1. *Collapsed* – a 48 dp capsule: logo, one line of status ("Ready", "Opening Settings…", "Paused – tap to resume"),
     and a stop square while running. This replaces today's pill.
  2. *Expanded* – text field, mic button, send button, stop button, and up to 4 lines of the latest reply. Tap the capsule
     to expand; swipe up or tap outside to collapse.
  3. *Listening* – mic button becomes a live **waveform** (amplitude from the mic stub); tapping it mutes [Skydive].
  4. *Working* – a thin progress shimmer along the bottom edge; the status line shows the current step in plain words,
     from `say` messages.
  5. *Paused by you* – amber outline, text "Paused – you're in control", buttons **Resume** and **Stop**.
- **Typing in an overlay.** An accessibility overlay is created with `FLAG_NOT_FOCUSABLE` so it never steals touches or
  the IME. When the user taps the text field, clear that flag on the bar window only (`updateViewLayout`), show the IME,
  and restore the flag on send / collapse / outside touch. The bar must sit above the IME when it is open. Typing in our
  own field must **not** count as user takeover (our window ids are already ignored, keep it that way).
- **Follow-ups while working** [Skydive]: sending text while RUNNING sends `{"type":"user_text","text":…}` (new, §6)
  without stopping the task.
- **Streaming reply.** `say` messages with `"stream":true` append; without it they replace. Show at most 4 lines, fade the
  old line. Long press the reply to copy. Users can restyle it via settings (text size, background opacity, accent
  colour) [Skydive "change the colour of the background or text"].
- **Never block the app below.** Only the bar's own rectangle takes touches. Everything else on the overlay is
  `FLAG_NOT_TOUCHABLE` except annotation close buttons (§4).

## 3. The agent's finger (visible actions)

Skydive shows its own cursor so you can follow it. On a phone there is no cursor, so draw one:

- A 28 dp translucent dot with a white ring (keep today's colours) that **moves** from its last position to the target
  before every `tap` / `long_press` / `type`. Move duration from *Action speed*: Fast 0 ms (jump), Balanced 120 ms,
  Deliberate 350 ms. The dispatcher must wait for the animation only in Deliberate; in Fast and Balanced the action is
  dispatched at once and the animation just plays (never add latency by default).
- **Tap**: ripple from the dot, 250 ms. **Long press**: ring fills over the press time. **Swipe / scroll**: a fading trail
  along the path. **Type**: outline the target field and show a small "typing…" chip; do not echo password text.
  **Key back/home**: small chevron/home glyph near the nav bar. **open_app**: app icon + name chip under the bar.
- When idle for 2 s the dot fades out. When the user takes over it turns grey and stays where it was.
- Hide the finger and all drawings for one frame during `get_frame` captures (MediaProjection would see them) and
  never let them change the accessibility tree.

## 4. Annotations: guide mode [Skydive]

Add one controller → app message family. Anchoring by element id is what makes this better than pixels: when the user
scrolls, the drawing follows the element.

```json
{"v":1,"type":"draw","items":[
  {"did":"d1","kind":"circle","target":"e9","label":"Tap here","ms":0},
  {"did":"d2","kind":"arrow","from":{"x":500,"y":300},"target":"e14"},
  {"did":"d3","kind":"note","at":{"x":120,"y":700},"text":"Dark theme lives under Display"},
  {"did":"d4","kind":"pointer","target":"e22"},
  {"did":"d5","kind":"path","pts":[[100,100],[140,120],[180,160]],"closed":false}
]}
{"v":1,"type":"clear","dids":["d1"]}      // or {"type":"clear"} for all
```

- Coordinates are 0–1000 like the rest of the protocol. `target` resolves through the latest state; on each `diff` that
  moves the element, move the drawing; if the element is removed, fade the drawing out and send
  `{"type":"draw_gone","did":"d1","why":"target_removed"}`.
- `ms` = auto-hide time; 0 = stays until cleared.
- Each drawing gets a 24 dp **X button at its upper-left** [Skydive]. That button is the only touchable part; tapping it
  sends `{"type":"draw_closed","did":"d1","by":"user"}` and does not count as takeover.
- Style: circle = 3 dp accent stroke with a soft glow, drawn slightly larger than the element bounds; arrow = curved,
  rounded head; note = small card with max 3 lines; pointer = the finger dot with a pulsing ring. Respect dark/light.
- Guide vs do needs no mode switch in the app: the planner sends `draw` for "show me", `act` for "do it". The app just
  renders both well.

## 5. Take over, pause, resume, stop

The logic exists (TouchArbiter, DEVIATIONS 19–24). Make it visible and quick:

- **Any touch on the app below = pause** (already). The bar animates to *Paused by you* within one frame.
- **Resume**: tap Resume; or, when *Auto-resume* is on in settings, resume after `resumeIdleMs` of no touches with a
  3-2-1 ring on the bar that the user can cancel by touching [Skydive "may take control back when you stop"]. Off by
  default.
- **Stop** (ends the task, keeps the session) [Skydive]: the stop square on the bar; the **Stop** action on the persistent
  notification; the Quick Settings tile. There is no Esc on a phone; do **not** swallow volume keys (DEVIATIONS 24).
- **Close Freefall** (ends the session): long-press the capsule → "Close", or the notification's Close action.
- After Stop, keep the last reply and drawings until the user collapses or sends something new.

## 6. Review before risky actions [Skydive]

Reuse ConfirmCoordinator and SafetyGateT1 unchanged. Only the UI changes:
- A bottom sheet (above the IME) with: what will happen in one line ("Send message to Natalie in Gmail"), the target
  element outlined on screen, a **3 s countdown ring**, buttons **Do it** and **Cancel**. The countdown pauses while the
  user's finger is on the sheet.
- Haptic tick at start, and at 1 s left.

New messages needed for the bar (keep v1, add types; unknown types are already ignored):
```json
// app → controller
{"v":1,"type":"user_text","text":"put the legend on the right","t_ns":0}
{"v":1,"type":"user_voice","state":"start|end","t_ns":0}        // audio itself comes later (M6b)
{"v":1,"type":"draw_closed","did":"d1","by":"user"}
{"v":1,"type":"draw_gone","did":"d1","why":"target_removed"}
// controller → app
{"v":1,"type":"say","text":"Opening Display…","stream":false}
{"v":1,"type":"status","text":"Step 2 of 4 · Display settings"}
{"v":1,"type":"draw",...}  {"v":1,"type":"clear",...}
{"v":1,"type":"notice","text":"20% of this week's usage","ms":20000}
```
Update `docs/04-protocol.md` and `app/src/main/assets/action.schema.json` accordingly; actions themselves do not change.

## 7. Entry points [Android]

- **Quick Settings tile** "Freefall": tap = open/expand the bar; long-press = settings.
- **Persistent notification** while the session is open: status text, **Stop**, **Close**.
- **Optional default assistant**: a `VoiceInteractionService` stub so the user can pick Freefall in *Settings → Apps →
  Default apps → Digital assistant*; long-press power/home then opens the bar in Listening state. This is Android's
  equivalent of Skydive's global shortcut. Behind a setting; the app must work without it.
- Opening from the launcher icon shows the settings/home screen with a big **Start Freefall** button.

## 8. Screens inside the app

1. **Onboarding** (first run, 4 cards max): what Freefall does → turn on the accessibility service (deep link; on
   Android 13+ explain *Allow restricted settings* for sideloaded APKs with a short animation) → microphone (optional,
   skippable) → notifications → done. Each card shows whether it is granted and re-checks on resume.
2. **Home**: Start / Stop, connection status (controller / on-device executor), last 5 tasks with duration and step count.
3. **Settings** [Skydive set, Android adapted]:
   - Custom instructions (multi-line text, sent in `hello`).
   - Action speed: Deliberate / Balanced / Fast (default Balanced).
   - Executor: On-device / Cloud / Auto (placeholder for M5; shows model name and ms/step when known).
   - Reply style: text size, background opacity, accent colour.
   - Auto-resume after I stop touching (off).
   - Keep the bar expanded while working (Automatic / Always / Never) [Skydive "Keep focus"].
   - Reset memory (sends `{"type":"reset_memory"}`).
   - Blocked apps (today's denylist editor, restyled).
4. **Developer** (everything that is on today's main screen): controller URL/token, local server, event-pause switch,
   debounce, capture permission, benchmark, export logs, timeline. Hidden behind a toggle in Settings.

## 9. Look and motion

- Material 3, dynamic colour; bar background = surface container at 92 % opacity with a 24 dp corner radius and a soft
  shadow; on 12+ use `setBackgroundBlurRadius` on the bar window when available, fall back to opacity.
- All motion 150–250 ms with standard easing; no animation on Fast action speed except the ripple.
- Respect *Remove animations* (`Settings.Global.ANIMATOR_DURATION_SCALE == 0`): no movement, just show/hide.
- Text contrast ≥ 4.5:1 over any app; drawings get a 1 dp dark outline so they are visible on white and black screens.
- TalkBack: the bar is reachable and labelled, but our overlay content must stay out of the tree Freefall sends to the
  model (it already filters our window ids; add a test).

## 10. Performance budget (do not regress M1)

- Overlay work happens on the main thread only for view updates; drawing is one custom view, invalidated only for the
  changed rect. 60 fps on the X2 Pro (Snapdragon 855) while the finger animates.
- Zero added latency on Fast/Balanced: dispatcher timing in `bench.csv` must stay within 5 ms of the M1 numbers for
  B1–B4.
- Our overlay must not produce accessibility events that reach StateHub or the TouchArbiter.

## 11. Acceptance checklist

Must:
- [ ] Bar opens from the QS tile within 300 ms, types a request, shows the IME, and the app below still gets touches
      outside the bar.
- [ ] Typing in the bar never pauses the agent; touching the app below always pauses it within 1 frame (visible).
- [ ] Finger animation shows for tap, long press, swipe, scroll, type, back/home on Balanced; Fast adds 0 ms to the
      dispatcher timings in `bench.csv`.
- [ ] `draw` with circle/arrow/note/pointer/path renders, follows its target on scroll, fades with `draw_gone` when the
      target disappears, and the X closes it with `draw_closed`.
- [ ] Confirm sheet: countdown, Do it, Cancel, haptics; same results as M1 (`cancelled_by_user`, `blocked:denied`, …).
- [ ] Stop from bar, notification and tile all give `stopped`; session stays open.
- [ ] Onboarding gets a fresh install to a working state on Android 16 (X2 Pro custom ROM) and Android 14 emulator,
      including the restricted-settings step for a sideloaded APK.
- [ ] Debug controls moved to Developer; nothing removed.
- [ ] Screenshots of every state in `docs/ui/` (light + dark).

Should:
- [ ] Default-assistant hook (long-press power opens Listening).
- [ ] Auto-resume with the 3-2-1 ring.
- [ ] Bar blur on Android 12+.

## 12. How to test without a planner

Extend `tools/controller.py` with a `--demo` script that sends, in order: `status`, `say` (streamed), a `draw` circle on
the first switch it finds, waits 3 s, `clear`, then an `act` that taps it, then a `draw` note, then `notice`. Record a
screen video of it on the phone (`adb shell screenrecord`) and attach it to the PR.
