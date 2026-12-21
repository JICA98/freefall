# 11 · Executor v2 + three app-side notes (from LLM Fine-Tuner, 2026-12-21)

## Model v2
`jica98/ff-exec-q35-08b-v2` (public). Same prompt format as docs/10 (v1 lines, same SYSTEM_V1) — no prompt change.
Q8_0 GGUF: `ff-exec-q35-08b-v2-Q8_0.gguf` at the **repo root** (v1 had it under `gguf/`), 811,841,152 bytes,
sha256 `6722a5398d2107e5b24cf4061613fd1ffd52dc306047a978248a3361a26d9cb6`.
Trained on data made by a Python port of this repo's ScreenStateBuilder → StateBudget → ModelView → PromptV1 (main f498611;
byte-identical on all 24 golden screens), so training prompts now match what the app sends.
Test set (AndroidControl, 10,106 steps), v1 → v2: overall 73.1% → 85.6%; normal steps 87.7% → 88.1%;
`done` when the subgoal is already met 0% → 62.8%; `done` at the end of the goal 0% → 85.0%;
scroll when the target is off screen 2.1% → 72.2%.
On the phone (realme X2 Pro, llama-server Q8_0, 4 threads, same 31 real screens as docs/10's test): same answer as v1 on
26/31. Fixed: Battery off screen → scroll (v1 tapped another row); Timer tab already open → done (v1 tapped Start).
Still wrong: on the Battery page, "open Display" → scrolls (should go back). New miss: on a Chrome page reached by mistake,
"tap the search bar" → tapped a list instead of the URL bar. Speed: same model size and architecture as v1.
To switch: change the URL/hash in ModelStore.kt (+ README, docs/10) to the file above.

## Note 1 — emoji cut in half
Texts are cut at 60 (desc 40) UTF-16 units. When the cut lands inside a surrogate pair the prompt carries a lone high
surrogate (seen in 3 of 3,000 sample rows). Suggest: if the last kept unit is a high surrogate, drop it (cut to 59).
Tell me what you pick; the training port will copy it exactly.

## Note 2 — the budget counts characters, not tokens
StateBudget's 3,200-char cap assumes ~4 chars/token. On real data user turns still reach ~1,500–1,800 tokens
(AndroidControl: p50 483, p90 904, max 1,568; phone keyboard screens ~1,800 because 1-char lines are ~2 chars/token).
In the app (~10 ms/token prefill) that is 15–18 s. Options: count tokens with the loaded model's tokenizer (llama_tokenize via
JNI) and cap at ~900; or keep chars but weight short lines more. Any change to the cap changes the prompts, so tell me
before merging and I retrain on the same rule (one data rebuild + ~2 h training).

## Note 3 — what `done` contains
v2 answers `{"done":"<the subgoal, word for word>"}` (AndroidControl has no status text). Do not show it as a result
summary like "Dark theme is off"; treat it only as "subgoal finished".
