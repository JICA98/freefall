# Android Skydive: architecture v2 (rebuilt around the Skydive research)

2026-12-20 IST. Replaces the loop design in PLAN.md. Basis: SKYDIVE_RESEARCH.md (what OpenAI did) + bench/BASELINE_2026-12-19.md (what we measured).
Target: **response time (screen change → tap) under 600 ms** on the reactive path, ≥10× faster than the big-model loop (measured 3.5–8 s/action), with task success at least equal to the big model alone.

## 1. Core idea
Skydive's speedups map to Android as follows:

| Skydive speedup | Our version |
|---|---|
| Live feed, no request/response screenshot loop | **Event-driven perception on the device.** AccessibilityService events plus MediaProjection frames, sent only on change, timestamped |
| Warm, always-open session | **Resident executor** with KV-cache reuse, plus **one WebSocket** to the planner |
| Fast model emits actions directly, little reasoning | **Small fine-tuned executor (0.8–2B)** emits actions with no chain of thought; the big model is outside the reactive loop |
| Streamed, batched actions | **Action streaming.** Each action runs as soon as its JSON closes; up to 3 actions per call |
| Cheap safety probe on every action, slow monitor only when flagged | **Tier-1 on-device rule + classifier gate**, tier-2 planner/user confirm |
| User always wins | **Touch arbiter**: a user touch pauses the agent instantly |

## 2. Components
```
┌──────────────────────── PHONE (Android app "Freefall") ────────────────────────┐
│ Perception                     Control                 UX                      │
│  A11yService events ──┐         ActionDispatcher ◄──┐   Overlay (pointer,     │
│  MediaProjection  ────┼─► ScreenState ──► Executor ─┤    circles, status)      │
│  (frames on change)   │    (tree diff,   (small VLM)│   Voice in (ASR stream)  │
│  window/IME/focus  ───┘     ids e1..,     ▲         │   Confirm sheet          │
│                             summary)      │ subgoal │                          │
│  TouchArbiter (user wins) ─pause/resume──►│         ▼                          │
│  SafetyGate T1 (rules + tiny classifier on every proposed action)              │
└──────────────┬──────────────────────────────────▲──────────────────────────────┘
               │ WebSocket: events, text summaries, │ subgoals, approvals,
               │ escalations, screenshot on request  │ replies to the user
┌──────────────▼──────────────────────────────────┴──────────────────────────────┐
│ PLANNER (big LLM, cloud/API, or Rakazo bot): plan → subgoals → verify → talk   │
│ SafetyGate T2: risky-action review; asks the user when needed                  │
└────────────────────────────────────────────────────────────────────────────────┘
```

### 2.1 Perception (device side, no adb)
- **AccessibilityService** with `flagReportViewIds | flagRetrieveInteractiveWindows`. Listens for `WINDOW_STATE_CHANGED`, `WINDOW_CONTENT_CHANGED` and `VIEW_SCROLLED`.
- **ScreenState builder**, debounced 80–150 ms after the last event:
  - compact tree: only interactive and text nodes, each with a stable id `e1..eN` (hash of resource_id + text + path), plus role, text, desc, state (checked/enabled/focused) and normalized bounds 0–1000. This replaces the 6 KB JSON from the baseline with roughly 0.6–1.5 KB of tokens;
  - **diff** against the previous state (added/removed/changed ids), which is what makes it "live";
  - `stable` flag (no events for N ms) and `loading` heuristics (progress bars, spinners) give the model a sense of time, as Skydive's timestamps do.
- **MediaProjection** frame only when the tree is weak: WebView/canvas/game surfaces, image-only buttons, or fewer than k labeled nodes. Downscaled to 448–672 px on the long side, and sent to the executor only if it is a VLM.

### 2.2 Executor (small model, the fast path)
- Input: `subgoal` + `ScreenState` (tree, plus an optional frame) + the last 3 actions and their results.
- Output: **1–3 actions as JSON, no reasoning text** (reasoning tokens are the main latency cost). Example:
  `{"a":[{"tap":"e14"},{"type":"wifi"},{"key":"enter"}],"done":false}`
- Action space: `tap(id|x,y)`, `long_press`, `type(text)`, `key(back|home|enter|recents)`, `scroll(id,dir)`, `swipe`, `open_app(pkg)`, `open_url`, `wait(ms)`, `done(result)`, `escalate(reason)`.
- **Escalate** when unsure, so the small model never guesses on hard steps. This is the main accuracy safeguard.
- Runtime, in two modes (choose after measuring):
  - **On-device**: LiteRT-LM or llama.cpp/MLC, int8/int4, text-only tree mode. The fastest path, with no network.
  - **Edge GPU**: same model served with vLLM (prefix caching) on a LAN or cloud GPU, reached over the same WebSocket. Used for VLM mode and for older phones.
- Speed tricks: fixed system prompt + subgoal → **KV prefix cache** (only ScreenState tokens are new each step); **constrained JSON decoding** (grammar), so there are no malformed actions and minimal tokens; ids instead of coordinates (≈3 output tokens per tap).

### 2.3 Planner (big LLM, the smart path)
- Gets the user request (text or voice transcript) and **text screen summaries** from the device (not screenshots). It can ask for one frame.
- Emits subgoals one or two at a time, about 5–20 s apart. It is never inside a single tap.
- Verifies subgoal outcomes from the summaries, replans, handles `escalate`, and talks to the user.
- **Starts the first subgoal before the user finishes speaking** (streaming ASR partials), as Skydive acts on partial intent.
- Model-agnostic: any API model, or Rakazo itself as the planner (a Rakazo bot drives the phone through an MCP server exposed by the app).

### 2.4 Control and safety
- **ActionDispatcher**: `AccessibilityNodeInfo.performAction(ACTION_CLICK/SET_TEXT/SCROLL_*)` by node id, falling back to `dispatchGesture` at coordinates. Waits for the next `stable` ScreenState instead of a fixed sleep.
- **TouchArbiter**: any user touch or key → pause immediately, with an overlay "Paused, tap to resume". Resume after idle or a voice command.
- **SafetyGate T1** (on device, under 5 ms): rules on the target node text and package for send/pay/buy/delete/uninstall/share/post/call/OTP fields, plus a tiny text classifier later. Flagged actions → T2.
- **SafetyGate T2**: planner check, then a user confirm sheet with a 3 s countdown for irreversible actions, as Skydive pauses before send or delete.
- Banking, password and OTP screens: the agent hands control back to the user.

## 3. Latency budget (target, reactive step)
| Stage | Old loop (measured) | Target |
|---|---|---|
| Screen state capture | 1–6 s (adb dump over network) | 80–150 ms debounce, on device |
| Transport | per-call HTTP | 0 (on-device) or under 30 ms (WebSocket LAN) |
| Model | ≈2 s overhead + reasoning | prefill ~1 K tokens with cache + ~10 output tokens: **150–400 ms** (measure) |
| Act | separate tool call | under 20 ms (performAction) |
| **Total** | **3.5–8 s** | **≈ 300–600 ms** |

## 4. Fine-tuning plan (the executor)
- **Base candidates**: GUI-Owl-1.5-2B, MAI-UI-2B, LFM3-VL-2B, Holo-3.1-0.8B. Plus a **text-only tree track** (e.g. Qwen3.5-0.8B/2B instruct). Tree mode may beat VLMs on speed with equal accuracy on native apps.
- **Data**:
  1. AndroidControl, AMEX, GUIOdyssey, AITZ, converted to our tree + id action format;
  2. **teacher traces**: the planner (big model) runs subgoals on the emulator in our exact format, and only verified successes are kept;
  3. **escalation examples** (ambiguous screens → `escalate`).
- **Training on A100**:
  1. SFT with LoRA r=64, actions only, no CoT;
  2. GRPO with a reward = correct element / action type + valid JSON + brevity, and a penalty for wrong confident taps versus escalating.
- **Eval**: AndroidControl step accuracy; the AndroidWorld success rate (planner+executor vs planner alone); escalation precision; on-device ms/step.

## 5. Build order (each step has a measurable exit)
1. **M1: Harness app** (Kotlin): A11yService + ScreenState + Dispatcher + TouchArbiter + WebSocket. Exit: on-device log of t(event)→t(state ready)→t(action done) for react.html.
2. **M2: Planner-only baseline** through the harness. Exit: AndroidWorld subset (20 tasks) success and s/step. This is our real "old loop" number.
3. **M3: Executor zero-shot** (best base model, no fine-tune) on the edge GPU. Exit: ms/step and the same 20 tasks.
4. **M4: Teacher traces + SFT + GRPO** on the A100. Exit: beats M3 on AndroidControl and the 20 tasks.
5. **M5: On-device int4/int8** export. Exit: ms/step on Jishnu's phone, plus battery per minute.
6. **M6: Voice + overlay + safety UX**, then OSS release (Mika fork or a standalone app).

## 6. Blockers found in initial tests
- The AVD connector screenshot failed and stalled ~15 min. All capture must be on the device (M1).
- `open_url` rejects data: URLs. Bundle react.html in the harness APK.
- No adb or KVM on this box (the emulator lives on the emuus host). Builds need the Android SDK here (installable without root) or an existing build host.
- No GPU for the executor yet (MX150 2 GB; the Colab A100 is stopped).
