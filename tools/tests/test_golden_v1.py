"""The golden files of the executor's v1 prompt format are what to_v1.py gives (docs/10).

The Kotlin port is tested against the files (PromptV1GoldenTest); this test ties the files to
the reference converter, so the two together say: the app writes what to_v1.py writes.
"""
import json
import os
import re
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools" / "executor_v1"))
import make_golden  # noqa: E402
import to_v1  # noqa: E402

GOLDEN = ROOT / "tools" / "tests" / "golden_v1"


class GoldenV1(unittest.TestCase):
    def test_at_least_twenty_cases(self):
        self.assertGreaterEqual(len(list(GOLDEN.glob("*.in.json"))), 20)

    def test_files_are_what_to_v1_writes_today(self):
        want = make_golden.outputs()
        for name, data in want.items():
            path = GOLDEN / name
            self.assertTrue(path.exists(), f"{name} is missing; run tools/executor_v1/make_golden.py")
            self.assertEqual(path.read_bytes(), data, f"{name} differs from to_v1.py; run tools/executor_v1/make_golden.py")
        # And nothing is left over from a case that no longer exists.
        made = set(want) | {p.name for p in GOLDEN.glob("*.in.json")} | {"README.md"}
        self.assertEqual(sorted(p.name for p in GOLDEN.iterdir() if p.name not in made), [])

    def test_inputs_are_compact_model_view_dumps(self):
        for src in sorted(GOLDEN.glob("*.in.json")):
            text = src.read_text(encoding="utf-8")
            u = json.loads(text)
            self.assertEqual(list(u), ["subgoal", "goal", "last", "screen"], src.name)
            self.assertEqual(list(u["screen"]), ["pkg", "n", "trunc", "nodes"], src.name)
            self.assertEqual(u["screen"]["n"], len(u["screen"]["nodes"]), src.name)
            for n in u["screen"]["nodes"]:
                self.assertLessEqual(set(n), {"id", "r", "t", "d", "rid", "b", "f", "w"}, src.name)
            self.assertEqual(text, json.dumps(u, ensure_ascii=False, separators=(",", ":")), src.name)

    def test_the_example_of_docs_10_comes_out_as_printed_there(self):
        doc = (ROOT / "docs" / "10-executor-prompt-v1.md").read_text(encoding="utf-8")
        block = re.search(r"Example \(from the validation set\):\n```\n(.*?)\n```", doc, re.S)
        self.assertIsNotNone(block)
        self.assertEqual((GOLDEN / "01-docs10-example.user.txt").read_text(encoding="utf-8"), block.group(1))

    def test_the_system_text_of_docs_10_is_the_one_in_to_v1(self):
        doc = (ROOT / "docs" / "10-executor-prompt-v1.md").read_text(encoding="utf-8")
        block = re.search(r"SYSTEM_V1 is exactly this string \(JSON-escaped here\):\n```\n(.*?)\n```", doc, re.S)
        self.assertIsNotNone(block)
        self.assertEqual(json.loads(block.group(1)), to_v1.SYSTEM_V1)

    def test_the_lines_are_numbered_and_counted(self):
        for path in sorted(GOLDEN.glob("*.user.txt")):
            lines = path.read_text(encoding="utf-8").split("\n")
            head = json.loads(lines[0])
            self.assertEqual(head["n"], len(lines) - 1, path.name)
            self.assertEqual([x.split(" ")[0] for x in lines[1:]], [f"e{i}" for i in range(1, len(lines))], path.name)

    def test_the_token_table_is_one_row_a_line(self):
        table = make_golden.read_counts()
        self.assertGreater(len(table), 500)
        for line, n in table.items():
            self.assertRegex(line, r"^e\d+ \S+", line)
            self.assertNotIn("\t", line)
            self.assertGreater(n, 5, line)      # id, role, position and the newline alone are more than that
            self.assertLess(n, 200, line)
        # A screen that needs nothing cut asks about each of its lines once, as they are in the dump.
        user = (GOLDEN / "04-settings-home.user.txt").read_text(encoding="utf-8").split("\n")[1:]
        self.assertEqual(sum(table[x] for x in user), 216)

    def test_the_budget_cases_sit_where_they_should(self):
        """With the counts of the table: case 53 is exactly at the limit, case 54 one token over."""
        table = make_golden.read_counts()

        def given(case):
            u = json.loads((GOLDEN / f"{case}.in.json").read_text(encoding="utf-8"))
            return sum(table[to_v1.render(n)] for n in u["screen"]["nodes"])

        self.assertEqual(given("53-exactly-at-the-limit"), to_v1.MAX_TOKENS)
        self.assertEqual(given("54-one-over-the-limit"), to_v1.MAX_TOKENS + 1)
        for case in ("45-budget-drop-static", "46-budget-cut-text", "47-budget-drop-desc", "48-budget-drop-from-bottom",
                     "49-budget-nothing-interactive", "56-budget-other-scripts"):
            self.assertGreater(given(case), to_v1.MAX_TOKENS, case)
            self.assertTrue(json.loads((GOLDEN / f"{case}.user.txt").read_text(encoding="utf-8").split("\n")[0])["trunc"], case)

    @unittest.skipUnless(os.environ.get("FF_TOKENIZER"), "set FF_TOKENIZER to the model's tokenizer.json to count for real")
    def test_with_the_real_tokenizer(self):
        """The table is what the tokenizer says, and every user turn's lines fit the budget."""
        count = to_v1.tokenizer_count(os.environ["FF_TOKENIZER"])
        for line, n in make_golden.read_counts().items():
            self.assertEqual(count(line + "\n"), n, line)
        for path in sorted(GOLDEN.glob("*.user.txt")):
            lines = path.read_text(encoding="utf-8").split("\n")[1:]
            self.assertLessEqual(sum(count(x + "\n") for x in lines), to_v1.MAX_TOKENS, path.name)
            if lines:  # counting line by line is counting the lines together
                self.assertEqual(sum(count(x + "\n") for x in lines), count("".join(x + "\n" for x in lines)), path.name)


if __name__ == "__main__":
    unittest.main()
