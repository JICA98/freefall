#!/usr/bin/env python3
"""Writes the golden files of the executor's v1 prompt format (docs/10) with to_v1.py.

For every `<name>.in.json` in tools/tests/golden_v1 (a ModelView dump: the v0 user turn
`{"subgoal","goal","last","screen"}`) this writes, next to it:

  <name>.user.txt   the v1 user turn exactly as to_v1.py's convert() gives it (no newline at the end)
  <name>.ids.json   which v0 id became which v1 id, for the elements that were kept

and once:

  system_v1.txt     SYSTEM_V1 of to_v1.py
  example.prompt.txt  the whole prompt for the case 01-docs10-example
  token_counts.tsv  every element line to_v1.py asked the tokenizer about, with its number of
                    tokens (the line plus its newline): `<tokens><TAB><line>`, sorted by line

Nothing here decides anything about the format: all of it comes out of to_v1.py. The Kotlin
port (app/.../exec/PromptV1.kt) is tested against these files byte for byte, and
tools/tests/test_golden_v1.py checks that the files are what to_v1.py gives today.

The budget counts tokens, so to_v1.py needs a tokenizer. With `--tokenizer` the counts come
from the model's tokenizer.json (pip install tokenizers; the file is in the model's Hugging
Face repository) and token_counts.tsv is written from them. Without it the counts are read
from token_counts.tsv, which is enough to check the files but not to add a case or a line.
`tools/native_test.sh --model` checks that llama.cpp counts every line of that file the same.

usage: python tools/executor_v1/make_golden.py [--check] [--tokenizer tokenizer.json]
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import to_v1  # noqa: E402

GOLDEN = HERE.parent / "tests" / "golden_v1"
EXAMPLE = "01-docs10-example"
COUNTS = "token_counts.tsv"


def read_counts() -> dict[str, int]:
    """token_counts.tsv as line -> tokens. Only "\\n" ends a row: a line may hold U+2028 and the like."""
    path = GOLDEN / COUNTS
    table: dict[str, int] = {}
    if path.exists():
        for row in path.read_text(encoding="utf-8").split("\n"):
            if row:
                n, line = row.split("\t", 1)
                table[line] = int(n)
    return table


def prompt(user: str) -> str:
    """The chat template of docs/10 around a user turn."""
    return (
        "<|im_start|>system\n" + to_v1.SYSTEM_V1 + "<|im_end|>\n<|im_start|>user\n" + user
        + "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
    )


def outputs(count=None) -> dict[str, bytes]:
    """File name -> the bytes it must hold.

    count: text -> tokens, from the model's tokenizer; None reads the counts from token_counts.tsv.
    """
    table = read_counts() if count is None else {}
    asked: dict[str, int] = {}

    def counted(text: str) -> int:
        if not text.endswith("\n") or "\n" in text[:-1] or "\t" in text:
            raise ValueError(f"to_v1.py asked for the tokens of something that is not one element line: {text!r}")
        line = text[:-1]
        if count is not None:
            asked[line] = count(text)
        elif line in table:
            asked[line] = table[line]
        else:
            raise KeyError(f"no token count for the line {line!r}; run make_golden.py --tokenizer <tokenizer.json>")
        return asked[line]

    out: dict[str, bytes] = {"system_v1.txt": to_v1.SYSTEM_V1.encode("utf-8")}
    for src in sorted(GOLDEN.glob("*.in.json")):
        name = src.name[: -len(".in.json")]
        u = json.loads(src.read_text(encoding="utf-8"))
        # At run time there is no answer yet, so no element is protected from the budget.
        user, _answer, remap = to_v1.convert(u, {"a": []}, with_remap=True, count=counted)
        out[f"{name}.user.txt"] = user.encode("utf-8")
        out[f"{name}.ids.json"] = json.dumps(remap, separators=(",", ":")).encode("utf-8")
        if name == EXAMPLE:
            out["example.prompt.txt"] = prompt(user).encode("utf-8")
    out[COUNTS] = "".join(f"{n}\t{line}\n" for line, n in sorted(asked.items())).encode("utf-8")
    return out


def main() -> int:
    args = sys.argv[1:]
    check = "--check" in args
    count = to_v1.tokenizer_count(args[args.index("--tokenizer") + 1]) if "--tokenizer" in args else None
    bad = 0
    for name, data in outputs(count).items():
        path = GOLDEN / name
        if check:
            if not path.exists() or path.read_bytes() != data:
                print(f"differs from to_v1.py: {name}")
                bad += 1
        else:
            path.write_bytes(data)
    cases = len(list(GOLDEN.glob("*.in.json")))
    print(f"{cases} cases, {'checked' if check else 'written'}" + (f", {bad} differ" if bad else ""))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
