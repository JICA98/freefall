# Agent brief: build M1 (harness app)

## Goal
An Android app (Kotlin) that, **with no adb and no root**, can:
1. watch the screen through an AccessibilityService and build a compact, id-tagged **ScreenState** within ~150 ms of the UI settling;
2. execute **Actions** by element id (or coordinates) from a local or remote controller;
3. pause instantly when the **user** touches the screen (user always wins);
4. talk to a remote controller over **one WebSocket** (and optionally expose the same API locally);
5. run a **built-in latency benchmark** and export per-stage timings as CSV.

M1 is the "body" of the agent. It has **no model inside**. A remote script (planner, or later the small executor) sends actions. A trivial rule-based in-app "dummy executor" is required only for the benchmark (see 05).

## Scope
In scope: the app, a tiny Python reference controller (`tools/controller.py`) to drive it over WebSocket, unit tests, a GitHub Actions workflow that builds the debug APK and runs unit tests, and a README with setup steps.
Out of scope: any LLM, model download/inference, voice, fine-tuning, Play Store release, iOS.

## Tech constraints
- Kotlin, Gradle (Kotlin DSL), minSdk 28, targetSdk/compileSdk 35 (or latest stable). Single module `app/` is fine; keep packages split as in 03.
- Dependencies: AndroidX, kotlinx-coroutines, kotlinx-serialization-json, OkHttp (WebSocket client) and/or Ktor server (CIO) for the local server. No proprietary SDKs, no analytics, no network calls except the configured controller URL.
- Everything must work on an **emulator (Android 14–16, Pixel image)** and a real phone.
- Package name: `dev.zenithblue.freefall` (change only if Jishnu says so).

## Rules for you
- Work on a branch, open **one PR** to `main` with a summary that lists what was verified and what was not. Do not push to `main` directly.
- Keep `docs/` intact; if a spec is wrong or impossible, change the code to the closest sane behavior and **write the deviation in `docs/DEVIATIONS.md`** with the reason.
- No secrets in the repo. Controller URL and token are entered in the app UI and stored in app-private storage.
- Do not invent benchmark numbers. If you cannot run an emulator in your environment, say so in the PR and leave measurement to Jishnu.
- Add tests for pure logic (ScreenState builder, diff, id stability, action parsing, safety rules) using Robolectric or plain JVM tests.

## Definition of done
All items in `06-acceptance-tests.md` marked "must" pass or are explicitly listed as unverified in the PR, CI is green, and the debug APK is attached as a CI artifact.
