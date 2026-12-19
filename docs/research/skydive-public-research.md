# OpenAI Skydive: public facts, baseline, and inferred architecture

Compiled 2026-12-19 IST from public OpenAI sources only. Nothing here comes from the ChatGPT app binary.
Labels: **[S]** = stated by OpenAI (source given). **[I]** = our inference or estimate, not confirmed.

## Sources read
| # | Source | URL |
|---|--------|-----|
| 1 | Launch post "Meet Skydive" (2026-12-14, Windows update 2026-12-18) | https://openai.com/index/meet-skydive/ |
| 2 | System card appendix, GPT-6.1 Terra, section 10 "Skydive" | https://deploymentsafety.openai.com/gpt-6-1-terra/skydive |
| 3 | Help Center "Using Skydive on Mac and Windows" | https://help.openai.com/articles/20001745 |
| 4 | ChatGPT Learn docs "Skydive" | https://learn.chatgpt.com/docs/features/skydive.md (also developers.openai.com/codex/features/skydive.md) |
| 5 | "Introducing GPT-6.1 Terra" (the model behind it) | https://openai.com/index/introducing-gpt-6-1-terra/ |
| 6 | "Previewing Ultrafast mode" (Cerebras, up to 750 output tok/s) | https://openai.com/index/previewing-ultrafast/ |
| 7 | API docs: Computer use, Fast mode, Ultrafast mode, Realtime | developers.openai.com/api/docs/guides/{tools-computer-use,fast-mode,ultrafast-mode,realtime} |
| 8 | ChatGPT Learn docs "Computer Use" (the older, slower feature) | https://learn.chatgpt.com/docs/computer-use (developers.openai.com/codex/computer-use.md) |
Not reachable: chatgpt.com/features/skydive (sign-in wall), the livestream (video, not transcribed), and the charts on the launch post (rendered by script, so no raw numbers).

## 1. Stated facts
**Product**
- [S1] You speak or type, and it clicks, types and navigates across desktop apps in real time. It can start acting on the first step while you are still talking.
- [S1,S4] It draws an overlay on the screen: text, pointers, circles, notes, simple drawings. It can teach ("circle where to click") or act.
- [S1,S3] The user always wins: moving the mouse or typing pauses it ("Skydive will always prioritize user inputs over agent inputs"). Stop button, Esc twice within 1 s, or the shortcut. It may take the pointer back when you stop moving.
- [S1] It asks for review and pauses a few seconds before risky actions, such as sending a message or permanently deleting files.
- [S3,S4] Settings: custom instructions, action/mouse speed (Deliberate / Balanced / Fast), model speed (Default / Fastest), "Keep focus in Skydive", reset Skydive's memory.
- [S3] On Mac it needs Screen Recording (to "see what's on your screen and find the controls in your apps") and Accessibility (to click and type). On Windows only screen recording is mentioned. It requires macOS 26+ or Windows 10 build 19041+.

**Model and speed**
- [S1,S2] It runs on GPT-6.1 Terra, OpenAI's fast, cheap model "built for computer use at scale" [S5]. API price $1 per 1M input tokens and $5 per 1M output tokens.
- [S1] The metric is response time: "how quickly the model can see new information and click based on what it sees." That is **17× faster** on Default and **26× faster** on Fastest, compared with the same model in the old ChatGPT computer use at the Fast tier.
- [S1] OSWorld 2.1: about **2 min per task, versus 11 min before** (more than 5× faster), with *similar accuracy*. The median human takes 1.6 h.
- [S1] It is limited by app and website speed. Slow pages and slow renders cap it, and some apps rate-limit input.

**How they built it (only what OpenAI says)**
- [S1] "We rebuilt every part of our computer use implementation from the ground up."
- [S1] "Optimized our inference stack to stream real-time audio and images to the model as fast as possible."
- [S1] "Rebuilt the software that connects the model to your computer with an emphasis on speed and real-time control."
- [S1] The old loop was: ask for a screenshot → send it → model acts → ask for a new screenshot. Skydive instead **sends a live video feed of the whole desktop, so the model sees the screen continuously, including while actions are running.**
- [S1] Voice goes **straight into the model as a stream of audio tokens** (no separate speech-to-text step).
- [S1] This "grants the model understanding of the passage of time."
- [S1] Screen video and audio are never stored. If a safety flag fires, OpenAI may keep a transcript, **a text summary of what was on screen**, and an action log.

**Safety stack [S2 §10.4]**
- [S2] They built a two-step system that monitors responses and computer actions in real time, running **synchronously** so it can block before an action happens.
- [S2] Tier 1: new **"probes"**, made to run faster and more efficiently, for bio, cyber, misalignment and auto-review.
- [S2] Tier 2: flagged items escalate to a new low-latency reasoning monitor, which replaced the old reasoning-model step.
- [S2] Tier 1 recall on Skydive data: bio 90.3%, cyber 90.2%, misalignment 82.1%, auto-review 95.2%. Tier 2 recall: 95.3%, 90.3%, 99.6% and 98.8%.
- [S2] Evals ran on a "Skydive harness", with the model using a graphical terminal for coding tasks and Chromium for everything else.

**Cost and usage [S1,S3]**
- [S3] Default costs 50 credits/min (charged per second); Fastest costs about 10× that (2,500 vs 250 credits for 5 min).
- [S1] Weekly hours if the whole allowance goes to Skydive: Pro 100 = 5 h, Pro 200 = 10 h, Pro 500 Default = 25 h, Pro 500 Fastest = 2.7 h.
- [S3] Listening counts as usage even when silent, which means the session stays open and consumes input all the time.

**Related public context**
- [S6,S7] Ultrafast tier: Cerebras hardware, up to 750 output tok/s, 14× faster than Standard. OpenAI "strongly recommends WebSockets" with `previous_response_id` for agents making many quick tool calls.
- [S7] The public computer-use API already supports **batched actions**: one `computer_call` carries an ordered `actions` array. The guidance is to "check the screen after a short group of actions." Screenshots are sent with `detail: "original"`.
- [S8] The old Computer Use asks for approval per app. On Windows it runs in the foreground; on Mac it can run in the background.

## 2. Baseline numbers to measure against
These numbers come straight from section 1; every number we later report must be measured the same way.

| Metric | Old computer use | Skydive Default | Skydive Fastest | Source |
|---|---|---|---|---|
| Response time (new screen info → click) | 1× (baseline) | 17× faster | 26× faster | S1 |
| OSWorld 2.1 task time | ~11 min | ~2 min | n/a | S1 |
| OSWorld 2.1 accuracy | X | ≈ X ("similar") | n/a | S1 |
| Usage cost per minute | n/a | 50 credits | ~500 credits | S3 |

OpenAI does not publish absolute response times in seconds. **[I] Our estimate:**
- Old screenshot loop: about **8–15 s** per step. That covers capture + upload + image prefill + reasoning tokens + HTTP tool round trip + action + wait for the screen to settle.
- 17× faster would put Skydive at roughly **0.5–0.9 s** from "screen changes" to "click lands".
- 26× faster would put Fastest at roughly **0.3–0.6 s**.
- We will replace these guesses with our own measurements. See section 5.

## 3. Inferred architecture: how they likely got 17×
Each row is a latency source in the old loop and the likely fix. Only the "stated" parts are confirmed.

| Old-loop cost | Likely Skydive fix | Evidence |
|---|---|---|
| New request per step: connect, auth, re-send history | **One persistent streaming session** (WebSocket/WebRTC, Realtime-style) open for the whole task. Billing per second and charging for silence both fit an always-on session. | [S1 streaming, S3 billing; I] |
| Full screenshot uploaded and prefilled from scratch each step | **Continuous frame stream appended to a warm KV cache.** Frames are prefilled while the model waits, so at decision time only the newest frame or delta is new. Probably low fps, sent on change, with downscaled or delta-coded frames. | [S1 "live video feed", I for the mechanism] |
| Screenshot taken only after the action finished | Model **watches while acting** and can correct mid-action. Timestamps on frames give it a "sense of time" (how long a spinner has run, whether a page finished loading). | [S1] |
| Long reasoning before every click | **Low or no reasoning on reactive steps**: a fast model (Terra) trained to emit actions directly, with deeper thinking only when stuck. | [S5 Terra tuned for computer use; I] |
| One action per round trip | **Streamed actions**: action tokens run the moment they are generated, several per turn (the API already supports batched `actions`). | [S7; I that Skydive streams them] |
| Waiting for the user to finish talking | **Full-duplex audio tokens.** It acts on partial intent and can be interrupted ("start working before you finish"). | [S1] |
| Speech-to-text → LLM → text-to-speech chain | Audio goes straight into the model as tokens. | [S1] |
| Slow scripted mouse moves | Rebuilt native input layer (CGEvent on Mac, SendInput on Windows) with adjustable mouse speed; "Fast" is near-instant. | [S1,S3; I for the APIs] |
| Slow serial safety check (old reasoning-model monitor) | **Two-tier safety.** Tier 1 uses cheap probes on every response and action. "Probes" usually means small classifiers on the model's internal activations, so this check is nearly free. Only flagged items go to the tier-2 low-latency monitor. Risky actions get a deliberate few-second pause. | [S2; I for the activation-probe reading] |
| Generic GPU serving | Inference stack tuned for real-time streaming. **Fastest** probably runs on Ultrafast-class hardware (Cerebras): about 10× the credits for about 1.5× more speed. | [S1,S6; I] |
| Repeated context rebuilding | Session state carries over ("reset Skydive's memory"). The text screen-summary they keep on a safety flag suggests the model or a side process keeps a running text summary of the screen. | [S3,S4,S1; I] |

**Why OSWorld only gained 5×, not 17×:** whole tasks are capped by how fast the apps respond (loads, renders) and by the occasional harder step that needs real thinking. Only the reaction loop got 17× faster [S1 "Limitations" + I].

```
 user voice/text ─┐            ┌──────────── cloud ───────────────┐
                  ▼            │  persistent realtime session      │
 ┌─ desktop app ─────────┐     │  ┌────────────────────────────┐  │
 │ capture: screen frames├────►│  │ GPT-6.1 Terra (multimodal, │  │
 │   (on change, ts'd)   │     │  │ audio+frame tokens, warm   │  │
 │ mic → audio stream    ├────►│  │ KV cache, low reasoning)   │  │
 │                       │     │  └──────────┬─────────────────┘  │
 │ executor: mouse/keys  │◄────┤   streamed actions + overlay     │
 │ overlay renderer      │◄────┤   tier-1 probes ─flag─► tier-2   │
 │ user-input arbiter    │     │   monitor ─► block / pause       │
 │ (user always wins)    │     └──────────────────────────────────┘
 └───────────────────────┘
```

## 4. What this means for Android Skydive (our design)
We can't run a frontier multimodal model with a live video stream on a phone. So we split the "fast reactive loop" from the "smart loop":

| Skydive idea | Android equivalent we can build |
|---|---|
| Live video feed | MediaProjection screen capture plus accessibility tree events (`TYPE_WINDOW_CONTENT_CHANGED`). Send a frame or tree diff **only on change**, with timestamps. |
| Fast model reacting in under 1 s | **Small executor (0.8–2B, fine-tuned)**, on-device int8 or on a LAN/cloud GPU. It handles the reactive steps: locate, tap, type, scroll, wait. Big model is not in this loop. |
| Big model reasoning | **Primary agent (big LLM, cloud)** plans subgoals, checks progress, handles hard or ambiguous steps and talks to the user. It gets text screen summaries, and a screenshot only when needed. |
| Persistent session / warm cache | Keep the executor process resident with a reused KV prefix (system prompt + subgoal), and send only new screen tokens. Keep a WebSocket to the primary. |
| Streamed batched actions | Executor emits 1–3 actions per call, executed as each one parses. Prefer element-id taps (accessibility node) over pixel taps. |
| User always wins | AccessibilityService detects user touches → pause agent, resume after idle. |
| Overlay | `TYPE_ACCESSIBILITY_OVERLAY` window for pointers, circles and status text. |
| Two-tier safety | Tier 1: rule list plus a tiny classifier on each proposed action (send, pay, delete, share, install). Tier 2: primary agent confirms, then a few-second pause with cancel. |
| Voice, full duplex | Phase 2: streaming ASR (or a realtime voice model) feeding the primary. Start the first subgoal before the user finishes. |

## 5. How we will measure (so our numbers compare to theirs)
1. **Response time.** Script a screen change (a button appears after a random delay) and log t0 = frame or tree change to t1 = tap dispatched. Report the median and p90 for: (a) big model screenshot loop, our "old loop" baseline; (b) our primary + executor design. Our "speedup" = (a)/(b), using the same metric as OpenAI.
2. **Task time and success.** AndroidWorld (116 tasks, emulator), plus 20 of Jishnu's own phone tasks. Report minutes per task and success rate for (a) and (b).
3. **Executor quality.** AndroidControl step accuracy (high and low level), and the parse rate of action outputs.
4. **On-device cost.** Executor ms per step, peak RAM, battery per minute on Jishnu's phone.
