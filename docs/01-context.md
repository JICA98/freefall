# Context (short)

**OpenAI Skydive** (launched 2026-12-14 for Mac, 2026-12-18 for Windows) controls the desktop by voice or text and reacts **17× faster** (26× on "Fastest") than ChatGPT's older computer use; OSWorld 2.1 tasks take ~2 min instead of ~11. Public sources say it works by a **live video feed** of the screen instead of screenshot request/response, **streamed audio tokens**, a rebuilt fast action layer, a two-tier **real-time safety check**, and **user input always wins**. Full notes: `research/skydive-public-research.md`.

**Our baseline** (2026-12-19, Android emulator, big model driving through a remote tool connector, accessibility tree only): **3.5–8 s per action**; empty model turn ≈2 s; tree read turn 8.2 s; remote screenshot failed. The tree was enough for every target. Details: `research/baseline-2026-12-19.md`.

**Conclusion that drives the design:** move perception and action **onto the phone**, make it **event-driven**, keep the **big model off the fast path**, and use a **small executor** that outputs element-id actions with no reasoning text. M1 builds the on-phone part so we can measure real latency.
