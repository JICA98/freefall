# 12 · Prompt rules after docs/11: the emoji cut and the token budget

**For the training port.** Two rules of the screen-to-prompt path changed in answer to docs/11, notes 1 and 2.
Everything else of docs/10 is as it was: the line format, `SYSTEM_V1`, the chat template, the order of the
budget's steps. The reference implementation in this repository is `tools/executor_v1/to_v1.py` (rule 2) and
`app/.../state/Texts.kt` (rule 1); the golden files in `tools/tests/golden_v1/` are written with them.

## 1. A cut never leaves half an emoji

The screen state cuts texts by UTF-16 units in three places. A character outside the basic plane (an emoji,
for example) takes two units, and a cut between the two left a lone high surrogate, which reached the model as `?`.

The rule, `Texts.cut(s, max)`:

1. If `s` has at most `max` UTF-16 units, it is returned as it is.
2. Otherwise the first `max` units are kept. **If the last kept unit is a high surrogate (U+D800 to U+DBFF), it is
   dropped too**, so `max - 1` units are kept.
3. Nothing else: `cut` does not trim.

Where it is used, and what each place does after it (unchanged):

| Place | `max` | Afterwards |
|---|---|---|
| `ScreenStateBuilder.clean` (a node's `t` or `d`) | 60 | nothing: a cut text is not trimmed |
| `ScreenStateBuilder.joinLabels` (labels joined with `; `) | 60 | `trimEnd()` |
| `StateBudget.fit`, steps 2 and 3 (`t`, then `d`, when a screen is over the state's cap) | 40 | `trimEnd()` |

In Python, on a `str`:

```python
def cut(s, max_units):
    b = s.encode('utf-16-le')
    if len(b) <= 2 * max_units: return s
    end = max_units
    if 0xD800 <= int.from_bytes(b[2 * end - 2:2 * end], 'little') <= 0xDBFF: end -= 1
    return b[:2 * end].decode('utf-16-le')
```

Examples (😀 is U+1F600, two units):

| `s` | `max` | result |
|---|---|---|
| `"a"*59 + "😀 and more"` | 60 | `"a"*59` (59 units) |
| `"a"*58 + "😀 and more"` | 60 | `"a"*58 + "😀"` (60 units) |
| `"ab😀cd"` | 3 | `"ab"` |
| `"ab 😀cd"` | 4 | `"ab "` (the space stays; `joinLabels` and `StateBudget` then trim it, `clean` does not) |
| `"😀"*10` | 5 | `"😀😀"` |

The cuts of the prompt lines themselves (text 60 or 40, `d` 40, resource id 24) count code points, as
`to_v1.py` always did, and cannot split a pair. They are unchanged.

## 2. The budget counts tokens

Before: the element lines could take 3,200 characters, on the assumption of about 4 characters a token.
Measured with the model's tokenizer on the 24 real screens of the golden files, the lines come to 2.0 to 2.8
characters a token, because the fixed part of a line is short and expensive: every digit is a token of its
own, so `e31 key "q" c @5,72` is 19 characters and 13 tokens plus the newline.

Now:

- **`MAX_TOKENS = 900`** for the element lines. `MAX_CHARS` is gone.
- **The size of a screen** is the sum, over its elements, of `count(line + "\n")`: each line is counted alone,
  with its newline. (For this tokenizer the sum equals the count of the joined lines; the rule is the sum.)
- **`count(text)`** is the number of tokens the model's tokenizer gives for the text with nothing added at the
  ends, and with the chat template's markers inside a text counted as the single tokens they are:
  `tokenizer.encode(text, add_special_tokens=False)` with Hugging Face `tokenizers`,
  `llama_tokenize(vocab, text, …, add_special=false, parse_special=true)` in the app.
- **Lines are weighed as before**: with the ids the screen came with (before the lines are renumbered
  `e1…eN`), text at 60 in step 1 and at 40 afterwards.
- **The steps are the ones of `to_v1.py`, unchanged.** While the size is over the limit:
  1. drop elements that cannot be acted on, farthest from any that can be first, until it fits or none is left;
  2. from here on texts are cut to 40 (also when step 1 was enough);
  3. if it still does not fit with texts at 40, leave out every `d=`;
  4. if it still does not fit, drop elements from the bottom of the list until it does.
  `trunc` is true when any of this happened, or when the state was already cut.
- **The header line is not counted**, as before.
- **The state's own cap (`StateBudget`, docs/09 §1) is unchanged**: 900 "tokens" at 4 characters of the state's
  JSON each. It runs first, in the app's main process, which has no tokenizer, and it also feeds the controller.
  So the model's lines pass two caps: the state's, in characters, and this one, in real tokens.

In `to_v1.py`: `convert(u, ans, count=count)` with `count = tokenizer_count("tokenizer.json")`.

### What it does to prompts

- A screen under 900 tokens of lines is untouched. All 24 real screens in the golden files are (the largest,
  Quick Settings, has 36 elements and 728 tokens).
- A screen between 900 tokens and 3,200 characters used to pass whole and is now cut. That is the change the
  training data has to follow.

### Tests

- `tools/tests/golden_v1/token_counts.tsv` holds every line `to_v1.py` asked the tokenizer about while writing
  the golden files, as `<tokens><TAB><line>` (1,198 rows). The unit tests have no tokenizer and count with it.
- `PromptV1GoldenTest`: the app's prompt is `to_v1.py`'s, byte for byte, on all 41 cases, and the app asks about
  exactly the lines of the table.
- `tools/native_test.sh --model`: the app's tokenizer (llama.cpp, with the model file) gives the table's count
  for every row. Run on 2026-12-21: 1,198 of 1,198.
- `FF_TOKENIZER=tokenizer.json python -m unittest tools.tests.test_golden_v1`: the table is what the Hugging
  Face tokenizer says, and every golden user turn's lines are at most 900 tokens.
- Cases about the budget: `45` (step 1 is enough), `46` (texts to 40 is enough), `47` (`d=` has to go),
  `48` (elements go from the bottom), `49` (nothing can be acted on), `53` (exactly 900: untouched),
  `54` (901: the last element goes), `56` (Hindi, Japanese, Chinese, Arabic, Tamil and emoji labels).
  To add a case: put its `.in.json` there and run
  `python tools/executor_v1/make_golden.py --tokenizer tokenizer.json`.

### If the app cannot count

Without a loaded model the engine has no tokenizer. `LlamaEngine.tokens` then answers with the text's number
of UTF-8 bytes, which is never less than its tokens, so the budget stays on the safe side. This does not
happen on the normal path: the prompt is only built once the model is loaded.
