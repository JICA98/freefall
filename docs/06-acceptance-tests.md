# M1 acceptance tests

Mark each as **pass / fail / unverified** in the PR description. "Must" items block merge.

## Build and CI
- [ ] (must) `./gradlew assembleDebug testDebugUnitTest` passes in GitHub Actions; the debug APK is uploaded as an artifact.
- [ ] (must) No network calls except to the configured controller URL (grep / review).
- [ ] (must) No secrets in the repo.

## Unit tests (JVM / Robolectric)
- [ ] (must) Stable ids: same hierarchy built twice gives identical ids; inserting a node at the top leaves existing ids unchanged.
- [ ] (must) Diff: add / remove / change detected; >50% change triggers a full state.
- [ ] (must) ActionParser: every form in `04-protocol.md` parses; unknown or multi-key objects → `bad_action`.
- [ ] (must) SafetyGateT1: "Send", "Pay now", "Delete" → CONFIRM; password field → BLOCK; "Display" → ALLOW.
- [ ] (should) Serialized Settings-like fixture ≤ 1.5 KB.

## On device / emulator (Android 14–16)
- [ ] (must) Enable service from the app; overlay pill shows "Running".
- [ ] (must) Controller REPL connected: open Settings → app pushes a `state` within ~1 s without being asked; `tap` on "Display" (by id) opens it; ids for unchanged rows stay the same after `key back`.
- [ ] (must) `type` into Settings search with `submit:true` shows results.
- [ ] (must) User touch while a `wait{ms:3000}` batch runs → `paused` sent, remaining actions dropped, pill shows Paused; `resume` refused within 2 s of the touch, accepted after.
- [ ] (must) Volume-down twice → `stopped`.
- [ ] (must) Tap on a button labelled "Send" (bench screen has one for this) → confirm sheet with countdown; cancel works; controller `confirm ok` proceeds.
- [ ] (must) Benchmark B1 runs 30 trials and exports CSV.
- [ ] (should) B2–B4 run and export CSV.
- [ ] (should) `get_frame` returns a JPEG after MediaProjection consent.
- [ ] (should) Works with a WebView page (Chrome or the bench WebView): nodes from web content appear in the state.

## Reporting
Paste the median/p90 table from `05-benchmark.md` into the PR if you ran it, plus the device/emulator model and API level. Otherwise write "not measured: no device available".
