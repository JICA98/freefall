# 09 · Harness fixes + on-device executor (agent brief, milestone M5)

**Point your cloud agent at this file together with `08-ui-spec.md`.** This one is the non-UI coding work that the
first real-phone test (2026-12-21 IST, realme X2 Pro, Android 16 / API 36, Snapdragon 855, 8 GB) showed is needed.
The model side (training, quantization, eval) stays with LLM Fine-Tuner; this brief is only the app.

## What the phone test found

Setup: the M1 harness on the phone, a test controller, and the fine-tuned executor `ff-exec-q35-08b-v0`
(Qwen3.5-0.8B, full fine-tune) running **on the phone** with llama.cpp b13550 (CPU, 4 threads). 31 real steps across
Settings, Play Store, Calculator, Clock, Photos.

| Finding | Evidence | Fix owner |
|---|---|---|
| Keyboard keys flood the screen state | With the IME open, Settings search had 81–91 nodes (`q`, `1`, `w`, `2`, …), 3,750–4,300 prompt tokens, **32–41 s** prefill. The model also tapped keyboard keys instead of the page twice. | **app** (§1) |
| Prompt size is the latency | Phone prefill ≈ 200 tok/s at 256 tokens, 169 tok/s at 1,280 (Q4_0) and the same for Q8_0. 400–950 tokens → 2.3–5 s; 1.4–2.3k → 11–20 s. Generation is only 0.3–0.9 s. | app (§1, §2) + model |
| Prefix cache works | Same screen twice: 726 of 730 tokens reused, prefill **80 ms**. | app (§3) |
| Q4_0 hurts accuracy, Q8_0 does not cost speed | 5 of 7 Q4_0 mistakes were right with Q8_0 on the same prompts (Calculator 7/+/= by id, typing into the focused field). Same prefill speed. | use **Q8_0** |
| Event-pause fires on live pages | Chrome with a live page paused the agent 3.4 s after opening, then every action failed with `paused`. Test ran with "Treat … screen changes as my activity" **off**. | **app** (§4) |
| GPU / NPU on SD855 | The `android-arm64-snapdragon` llama.cpp build fails to link on Adreno 640 (`clCreateBufferWithProperties`, OpenCL 3.0); Hexagon HTP needs v73+. CPU only on this phone. | note |
| Harness itself is fast | `open_app`, taps and the state pipeline worked first time on the real phone; walk+build 20–130 ms. | — |

## 1. Shrink the screen state (biggest win)

In `ScreenStateBuilder` / `NodeWalker`:
1. **IME window:** do not emit its keys. Emit at most one node `{"id":…, "r":"ime", "t":"keyboard"}` (or nothing; `ime:true`
   is already in the state). Keep only the IME's suggestion strip if it has ≤ 3 visible suggestions.
2. **Token budget:** target p50 ≤ 500 and hard cap 900 tokens (≈ 4 chars/token for this JSON). When over: drop
   non-interactive `txt` nodes farthest from interactive ones first, then truncate `t` to 40 chars, then `d`.
   Set `trunc:true` when anything was dropped.
3. Truncate `t` at 60 chars by default (today 80–120). Drop `d` when it repeats `t`.
4. Drop zero-size and off-screen nodes, and duplicate container nodes with identical bounds to a child.
5. Add a unit test with a real dump from the test (Settings search with keyboard open) asserting the size budget.

## 2. Model input format (must match training exactly)

The executor was trained on this exact prompt (Qwen chat template, thinking disabled). Build it in the app:

```
<|im_start|>system
{SYSTEM}<|im_end|>
<|im_start|>user
{"subgoal":"…","goal":"…","last":[…previous actions…],"screen":{"pkg":"…","n":N,"trunc":false,"nodes":[…]}}<|im_end|>
<|im_start|>assistant
<think>

</think>

```
- `SYSTEM` is the string in `shared/llm-finetune/android-skydive/executor/convert_androidcontrol.py` (LLM Fine-Tuner
  will copy it into `app/src/main/assets/executor_system.txt` on request).
- Compact JSON (`separators=(",",":")`), UTF-8, no spaces.
- **Ids are renumbered for the model:** sort nodes by top then left of `b`, give them `e1…eN` in that order, send that to
  the model, and map the model's ids back to the stable ids before dispatch. The stable ids stay the protocol ids.
- Node keys allowed: `id r t d rid b f w` only.
- Output: `{"a":[actions]}`, greedy decoding (temperature 0), `max_tokens` 48, stop at `<|im_end|>`. Parse with the
  existing strict `ActionParser`; on a parse error send `escalate`.

## 3. On-device executor (M5)

- Embed **llama.cpp** (tag b13550 or newer; supports `Qwen3_5ForCausalLM`) through JNI as a separate `:executor`
  process or a bound service, talking to the harness through the existing LocalServer protocol (roadmap constraint).
- Model: `ff-exec-08b-q8_0.gguf` (812 MB). Load once with mmap, keep warm while the session is open; unload on Close.
  First load ≈ 2–3 s.
- Threads = number of big cores (4 on SD855); pin to them if possible.
- **KV prefix reuse:** keep one llama context per session and reuse the common prefix (system + goal + last). Order the
  user JSON so the stable part comes first (already the case). Measured: a repeated screen costs 80 ms instead of 4 s.
- Settings → Executor: On-device / Cloud / Auto (UI in 08). Show model name and last ms/step.
- Log per step: prompt tokens, cached tokens, prefill ms, generate ms, total, into the existing timeline and `bench.csv`.
- Ship the model outside the APK: download on first use from a URL set in Developer settings, check SHA-256, store in
  app-private files. For testing, allow `adb push` to `/data/local/tmp/` and import.

## 4. Event-pause false positives

Live pages (Chrome, Play Store carousels) change by themselves. Change the default:
- Only **real touches** (watcher) and hardware keys pause the agent by default.
- Accessibility events count as the user only when they are `TYPE_VIEW_CLICKED`, `TYPE_VIEW_LONG_CLICKED` or
  `TYPE_VIEW_SCROLLED` **with no own action in flight**, and never `WINDOW_CONTENT_CHANGED`.
- Keep the old behaviour behind the existing switch, default off. Update DEVIATIONS 19/20.

## 5. Acceptance

- [ ] Settings search with the keyboard open produces ≤ 900 tokens; Play Store home ≤ 900; Settings home ≤ 500.
- [ ] On the X2 Pro, on-device executor: median total step time (state ready → action dispatched) reported in
      `bench.csv` for 20 steps of the test script LLM Fine-Tuner provides. Target: ≤ 3 s median, ≤ 6 s p90.
- [ ] Chrome with a live page does not pause the agent; a real touch still does within one frame.
- [ ] Renumbering round-trip unit test (model id ↔ stable id).
- [ ] No regression in B1–B4.
