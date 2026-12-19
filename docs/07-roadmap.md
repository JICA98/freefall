# Roadmap (context only, not part of M1)

| Milestone | What | Exit measurement |
|---|---|---|
| **M1** | On-device harness app (this repo, now) | On-device react benchmark B1–B4 |
| M2 | Planner-only baseline: a big LLM drives the phone through M1's WebSocket | 20 AndroidWorld tasks: success rate and seconds per action (the real "old loop" number) |
| M3 | Small executor zero-shot (GUI-Owl-1.5-2B / MAI-UI-2B / LFM3-VL-2B / Holo-3.1-0.8B, plus a text-only tree model) served with vLLM prefix caching on a GPU; planner sends subgoals, executor sends `act` | ms per step and the same 20 tasks |
| M4 | Fine-tune the executor on an A100: teacher traces in our exact protocol + AndroidControl/AMEX/GUIOdyssey/AITZ; SFT (LoRA, actions only, no CoT) then GRPO | Beats M3 on AndroidControl and the 20 tasks |
| M5 | On-device executor (int4/int8, LiteRT-LM or llama.cpp) talking to M1's LocalServer | ms per step and battery per minute on Jishnu's phone |
| M6 | Voice (streaming ASR, act before the user finishes), overlay guidance, tier-2 safety via planner, open-source release | End-to-end demo + AndroidWorld score |

Design constraints to keep in mind while building M1, so later milestones fit:
- The action JSON is the executor's output format; keep it short (ids, not coordinates).
- ScreenState must stay small (token cost = latency).
- The LocalServer must accept an on-device executor process without code changes to the dispatcher.
