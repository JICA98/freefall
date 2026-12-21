#!/usr/bin/env python3
"""Median and p90 of the on-device executor's steps in a bench.csv (docs/09 §5).

  python tools/exec_stats.py bench.csv [--skip-first]

bench.csv comes from the app: Developer > Export logs, or
  adb exec-out run-as dev.zenithblue.freefall cat files/logs/bench.csv > bench.csv

It reads the rows the executor wrote (run_id "exec:<subgoal>") and prints, for every step
whose action was accepted: prompt tokens, the share that came from the cache, prefill,
generate and total time ("state ready" to "action dispatched"). It prints only what the
file holds. docs/09 §5 asks for 20 steps with a median total of at most 3 s and a p90 of at
most 6 s on the test phone.
"""
from __future__ import annotations

import argparse
import csv
import math
import sys

TARGET_MEDIAN_MS = 3000.0
TARGET_P90_MS = 6000.0
WANTED_STEPS = 20


def percentile(values: list[float], q: float) -> float:
    """Nearest-rank percentile; q in 0..100."""
    ordered = sorted(values)
    rank = max(1, math.ceil(q / 100.0 * len(ordered)))
    return ordered[rank - 1]


def read_steps(path: str) -> list[dict]:
    """The executor's rows of a bench.csv, in file order, numbers parsed."""
    steps: list[dict] = []
    with open(path, newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if not (row.get("run_id") or "").startswith("exec:"):
                continue
            try:
                steps.append({
                    "sg": row["run_id"][5:],
                    "step": int(row["trial"]),
                    "ok": row.get("ok") == "1",
                    "prompt_tokens": int(row["prompt_tokens"]),
                    "cached_tokens": int(row["cached_tokens"]),
                    "prefill_ms": float(row["prefill_ms"]),
                    "generate_ms": float(row["generate_ms"]),
                    "total_ms": float(row["total_ms"]),
                })
            except (KeyError, TypeError, ValueError):
                continue   # a row from another version of the file
    return steps


def summary(steps: list[dict], skip_first: bool = False) -> str:
    used = [s for s in steps if s["ok"]]
    if skip_first:
        # The first step of each subgoal has nothing in the cache yet.
        used = [s for s in used if s["step"] != 1]
    if not used:
        return "No accepted executor steps in this file" + (" (after leaving out each subgoal's first step)." if skip_first else ".")
    lines = [f"{len(used)} accepted step(s) of {len(steps)} executor row(s)" + (", each subgoal's first step left out" if skip_first else "")]
    lines.append(f"{'':16}{'median':>10}{'p90':>10}")
    for key, unit in (("prompt_tokens", ""), ("cached_tokens", ""), ("prefill_ms", " ms"), ("generate_ms", " ms"), ("total_ms", " ms")):
        vals = [float(s[key]) for s in used]
        lines.append(f"{key:16}{percentile(vals, 50):>10.1f}{percentile(vals, 90):>10.1f}{unit}")
    total = [s["total_ms"] for s in used]
    med, p90 = percentile(total, 50), percentile(total, 90)
    lines.append(
        f"docs/09 §5 target (median <= {TARGET_MEDIAN_MS:.0f} ms, p90 <= {TARGET_P90_MS:.0f} ms): "
        + ("met" if med <= TARGET_MEDIAN_MS and p90 <= TARGET_P90_MS else "NOT met")
        + (f"; it asks for {WANTED_STEPS} steps and this file has {len(used)}" if len(used) < WANTED_STEPS else "")
    )
    return "\n".join(lines)


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("csv", help="bench.csv exported from the app")
    p.add_argument("--skip-first", action="store_true", help="leave out the first step of every subgoal (cold cache)")
    args = p.parse_args()
    try:
        steps = read_steps(args.csv)
    except OSError as e:
        print(f"cannot read {args.csv}: {e}", file=sys.stderr)
        return 2
    print(summary(steps, args.skip_first))
    return 0


if __name__ == "__main__":
    sys.exit(main())
