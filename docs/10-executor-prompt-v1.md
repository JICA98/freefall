# 10 · Executor prompt format v1 (supersedes 09 §2)

**For the cloud agent.** The executor was retrained on a shorter screen format. Model `jica98/ff-exec-q35-08b-v1`
(Q8_0 GGUF: `gguf/ff-exec-q35-08b-v1-Q8_0.gguf`, 811,841,152 bytes,
sha256 `5b8c47342d1335be4f553dc52c069a797374a135cdd2993e6f1d3dcec4780cdf`) only understands **this** format. The v0 JSON
screen format from 09 §2 is retired. The reference implementation is `tools/executor_v1/to_v1.py` (Python, in this repo). Any byte that
differs from it moves the model off what it was trained on, so port it exactly and test against the golden files.

> **Update, docs/11:** the app now loads **v2** of the model, `jica98/ff-exec-q35-08b-v2`
> (`ff-exec-q35-08b-v2-Q8_0.gguf` at the repository's root, 811,841,152 bytes,
> sha256 `6722a5398d2107e5b24cf4061613fd1ffd52dc306047a978248a3361a26d9cb6`). The prompt format below is unchanged.
>
> **Update, 2026-12-23:** the app now loads **v5**, `jica98/ff-exec-q35-08b-v5`
> (`ff-exec-q35-08b-v5-Q8_0.gguf` at the repository's root, 811,841,152 bytes,
> sha256 `3bab52f65256cc21fae2dc1bd4dcb5cd3becef310bb0d6a46c68b40b66d3c16e`). No document came with v5; why the
> prompt format is taken to be unchanged, and where v5 answers differently from v2, is in DEVIATIONS item 91.
>
> **Update, docs/12:** the budget below is no longer 3,200 characters. The element lines may take **900 tokens** of the
> model's tokenizer, and a cut of a text never leaves half an emoji. The steps of the budget are the same.

## Prompt
```
<|im_start|>system\n{SYSTEM_V1}<|im_end|>\n<|im_start|>user\n{USER}<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n
```
SYSTEM_V1 is exactly this string (JSON-escaped here):
```
"You are Freefall's executor. Given a subgoal and the current Android screen, one element per line: id role \"text\" d=\"desc\" #resource-id flags @x,y (centre, % of screen); flags: c=clickable l=long e=editable k=checkable K=checked s=scrollable F=focused x=disabled p=password. Reply with ONLY compact JSON {\"a\":[actions]}. Actions: {\"tap\":\"eN\"} {\"tap\":{\"x\":..,\"y\":..}} {\"long_press\":\"eN\"} {\"type\":{\"id\":\"eN\",\"text\":\"..\"}} {\"scroll\":{\"dir\":\"up|down|left|right\"}} {\"key\":\"back|home|enter\"} {\"open_app\":\"App Name\"} {\"wait\":{\"until\":\"stable\"}} {\"done\":\"..\"} {\"escalate\":\"..\"}"
```

## USER = one header line + one line per element
Header: compact JSON (no spaces), keys in this order: `subgoal`, `goal`, `last`, `pkg`, `n`, `trunc`.
`last` = previous actions of this task as the model wrote them. `n` = number of element lines. `trunc` = true if any
element was dropped or shortened.

Element line, fields separated by one space, optional fields left out:
1. `eK`: id, **renumbered e1..eN by box top, then box left, after the budget step has dropped elements** (ties keep
   their original order; stable ids stay the protocol ids; map the model's ids back before dispatch).
2. role: `btn txt img edit list chk sw tab other …` (same role set as 09).
3. `"text"`: JSON-escaped string, first 60 chars.
4. `d="desc"`: JSON-escaped, first 40 chars; **left out when equal to the text**.
5. `#resource-id`: the part after `:id/`, first 24 chars.
6. flags: a string from `c l e k K s F x p` (same as 09), left out if empty.
7. `@x,y`: box centre in percent of the screen width/height: with the 0–1000 bounds from 09, `x = round((l+r)/20)`,
   `y = round((t+b)/20)`. **Rounding is half-to-even** (Python `round`; in Kotlin use `Math.rint`, not `Math.round`).
8. `w=K`: window index, **only when it is not the screen's main window** (main = the window most elements belong to).

Example (from the validation set):
```
{"subgoal":"Open the HelloTalk app","goal":"Open the HelloTalk app and start the food & drinks vocabulary in learning statistics ","last":[],"pkg":"com.memrise.android.memrisecompanion","n":9,"trunc":false}
e1 btn c @7,9
e2 other s @50,31
e3 img #retryButton c @50,31
e4 txt "hallo" @50,47
e5 btn c @91,53
e6 txt "ENGLISH (US)" @50,61
e7 txt "hi" @50,64
e8 btn "I already know this" c @50,71
e9 btn "Continue" c @50,92
```
Expected output for this step: `{"a":[{"open_app":"HelloTalk"}]}`

## Budget (element lines ≤ 3,200 chars, about 900 tokens)
Do these steps in order, stopping as soon as the element lines fit. Set `trunc:true` if any step was needed.
1. Drop elements with no `c`, `l`, `e` or `s` flag, starting with the ones farthest (Manhattan distance between
   centres) from any interactive element.
2. Cut text to 40 chars.
3. Leave out `d=`.
4. Last resort: drop elements from the bottom of the list.

Keyboard keys are never included, as in PR #3.

## Output
The output is unchanged: `{"a":[actions]}`, greedy, max 48 tokens, stop at `<|im_end|>`.

## Tests
`tools/tests/golden_v1/`: generate 20 cases with `to_v1.py` from real `ModelView` dumps and assert byte equality in a
unit test. LLM Fine-Tuner can produce the golden files from dumps you commit.
