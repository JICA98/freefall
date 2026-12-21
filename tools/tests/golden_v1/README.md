# Golden files of the executor's prompt format v1

See `docs/10-executor-prompt-v1.md`. Every case has three files:

- `<case>.in.json`: a ModelView dump, the v0 user turn `{"subgoal","goal","last","screen"}` that `tools/executor_v1/to_v1.py` reads.
- `<case>.user.txt`: the v1 user turn `to_v1.py` writes for it (no newline at the end).
- `<case>.ids.json`: which id of the dump became which id on the lines.

`system_v1.txt` is `SYSTEM_V1` of `to_v1.py`, and `example.prompt.txt` is the whole prompt for case 01.

`token_counts.tsv` holds every element line `to_v1.py` asked the model's tokenizer about while it wrote these files, as `<tokens><TAB><line>`; the count is of the line with its newline. The budget counts tokens (docs/12), and the tests that have no tokenizer count with this table. `tools/native_test.sh --model` checks it against llama.cpp.

The `.user.txt`, `.ids.json`, `system_v1.txt`, `example.prompt.txt` and `token_counts.tsv` files are written by `python tools/executor_v1/make_golden.py --tokenizer tokenizer.json` (the model's `tokenizer.json` from its Hugging Face repository; `pip install tokenizers`). Without `--tokenizer` the script reads the counts from the table, which is enough to check the files. Do not edit them by hand.

## Where the cases come from

- `01-docs10-example`: the example printed in docs/10. Its dump is reconstructed: the bounds are chosen so that the centres come out as printed. `tools/tests/test_golden_v1.py` checks the result against the text in docs/10.
- `02` to `25`: real screens. The accessibility trees are in `app/src/test/resources/dumps/`, taken with `dump_raw` on the Android 14 emulator of the CI `device` job (the label `device-test-dumps` makes the job print them); `PromptV1RealScreensTest` turns each into its dump with the app's own code and checks that it is the `.in.json` here. The subgoal, goal and `last` of these cases are made up for the test. None is from a phone, and none is large enough to reach the budget (the largest has 728 tokens of lines).
- `41` to `56`: constructed, to reach what those screens do not: escaping and the length limits, rounding at .5, windows, every step of the budget (`45` to `49`), the limit of 900 tokens exactly (`53`) and one token over (`54`), the order of elements, every kind of previous action, an empty screen, and labels in other scripts and emoji (`56`), where a character is far from a quarter of a token.
