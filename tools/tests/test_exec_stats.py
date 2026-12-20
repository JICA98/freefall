import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import exec_stats  # noqa: E402

HEADER = ("run_id,variant,mode,trial,debounce_ms,t_visible,t_event,t_ready,t_recv,t_exec_end,t_clicked,ok,"
          "prompt_tokens,cached_tokens,generated_tokens,prefill_ms,generate_ms,total_ms")


def write(rows: list[str]) -> str:
    f = tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False, encoding="utf-8")
    f.write(HEADER + "\n" + "\n".join(rows) + "\n")
    f.close()
    return f.name


class ExecStatsTest(unittest.TestCase):
    def test_reads_only_the_executor_rows(self):
        path = write([
            "r1,native,local,1,100,1,2,3,4,5,6,1,,,,,,",
            "exec:s1,executor,ondevice,1,,,,10,20,30,,1,700,0,9,4000.5,400.0,4500.0",
            "exec:s1,executor,ondevice,2,,,,10,20,30,,1,720,690,8,150.0,380.0,600.0",
            "exec:s2,executor,ondevice,1,,,,10,20,30,,0,710,0,9,4100.0,410.0,4600.0",
        ])
        try:
            steps = exec_stats.read_steps(path)
        finally:
            os.unlink(path)
        self.assertEqual([(s["sg"], s["step"], s["ok"]) for s in steps], [("s1", 1, True), ("s1", 2, True), ("s2", 1, False)])
        self.assertEqual(steps[1]["cached_tokens"], 690)
        self.assertEqual(steps[0]["total_ms"], 4500.0)

    def test_summary_uses_accepted_steps_and_says_when_there_are_too_few(self):
        steps = [
            {"sg": "s1", "step": 1, "ok": True, "prompt_tokens": 700, "cached_tokens": 0, "prefill_ms": 4000.0, "generate_ms": 400.0, "total_ms": 4500.0},
            {"sg": "s1", "step": 2, "ok": True, "prompt_tokens": 720, "cached_tokens": 690, "prefill_ms": 150.0, "generate_ms": 380.0, "total_ms": 600.0},
            {"sg": "s1", "step": 3, "ok": False, "prompt_tokens": 720, "cached_tokens": 690, "prefill_ms": 150.0, "generate_ms": 380.0, "total_ms": 9000.0},
        ]
        text = exec_stats.summary(steps)
        self.assertIn("2 accepted step(s) of 3", text)
        self.assertIn("asks for 20 steps and this file has 2", text)
        self.assertIn("met", text)
        skipped = exec_stats.summary(steps, skip_first=True)
        self.assertIn("1 accepted step(s)", skipped)

    def test_target_not_met_and_empty_file(self):
        slow = [{"sg": "s", "step": i, "ok": True, "prompt_tokens": 900, "cached_tokens": 0, "prefill_ms": 5000.0, "generate_ms": 500.0, "total_ms": 7000.0} for i in range(1, 22)]
        self.assertIn("NOT met", exec_stats.summary(slow))
        self.assertNotIn("asks for 20 steps", exec_stats.summary(slow))
        self.assertIn("No accepted executor steps", exec_stats.summary([]))

    def test_percentile_is_nearest_rank(self):
        self.assertEqual(exec_stats.percentile([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 90), 9)
        self.assertEqual(exec_stats.percentile([5], 50), 5)


if __name__ == "__main__":
    unittest.main()
