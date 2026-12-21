#!/usr/bin/env python3
"""Writes the golden files of the executor's v1 prompt format (docs/10) with to_v1.py.

For every `<name>.in.json` in tools/tests/golden_v1 (a ModelView dump: the v0 user turn
`{"subgoal","goal","last","screen"}`) this writes, next to it:

  <name>.user.txt   the v1 user turn exactly as to_v1.py's convert() gives it (no newline at the end)
  <name>.ids.json   which v0 id became which v1 id, for the elements that were kept

and once:

  system_v1.txt     SYSTEM_V1 of to_v1.py
  example.prompt.txt  the whole prompt for the case 01-docs10-example

Nothing here decides anything about the format: all of it comes out of to_v1.py. The Kotlin
port (app/.../exec/PromptV1.kt) is tested against these files byte for byte, and
tools/tests/test_golden_v1.py checks that the files are what to_v1.py gives today.

usage: python tools/executor_v1/make_golden.py [--check]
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


def prompt(user: str) -> str:
    """The chat template of docs/10 around a user turn."""
    return (
        "<|im_start|>system\n" + to_v1.SYSTEM_V1 + "<|im_end|>\n<|im_start|>user\n" + user
        + "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
    )


def outputs() -> dict[str, bytes]:
    """File name -> the bytes it must hold."""
    out: dict[str, bytes] = {"system_v1.txt": to_v1.SYSTEM_V1.encode("utf-8")}
    for src in sorted(GOLDEN.glob("*.in.json")):
        name = src.name[: -len(".in.json")]
        u = json.loads(src.read_text(encoding="utf-8"))
        # At run time there is no answer yet, so no element is protected from the budget.
        user, _answer, remap = to_v1.convert(u, {"a": []}, with_remap=True)
        out[f"{name}.user.txt"] = user.encode("utf-8")
        out[f"{name}.ids.json"] = json.dumps(remap, separators=(",", ":")).encode("utf-8")
        if name == EXAMPLE:
            out["example.prompt.txt"] = prompt(user).encode("utf-8")
    return out


def main() -> int:
    check = "--check" in sys.argv[1:]
    bad = 0
    for name, data in outputs().items():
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
