# Freefall: docs for the build agent

Freefall is an open "Skydive for Android": a phone agent where a **big planner LLM** decides *what* to do and a **small fast executor model** does *the taps*, reacting to screen changes in under 600 ms.

This repo currently holds **only docs**. You (the cloud coding agent) are asked to build **Milestone 1 (M1): the on-device harness app**, following these docs. No ML model work is in scope for M1.

## Read in this order
| File | What it is |
|---|---|
| `00-agent-brief.md` | **Start here.** Your task, scope, rules, definition of done |
| `01-context.md` | Why: what OpenAI Skydive is and what we measured (short) |
| `02-architecture.md` | Full target architecture v2 (all milestones) |
| `03-m1-harness-spec.md` | Detailed spec of the M1 app: modules, classes, behavior |
| `04-protocol.md` | ScreenState, Action and WebSocket message schemas (exact JSON) |
| `05-benchmark.md` | Latency benchmark the app must run and log |
| `06-acceptance-tests.md` | Checks that decide if M1 is done |
| `07-roadmap.md` | M2–M6, for context only; do not build them |
| `bench/react.html` | Reaction test page to bundle in the APK |
| `research/` | Source notes: public Skydive research, our 2026-12-19 baseline |

Owner: Jishnu Raj (GitHub JICA98). Planning docs written by the LLM Fine-Tuner bot, 2026-12-20 IST.
