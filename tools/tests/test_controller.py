"""Tests for tools/controller.py. Run: python -m unittest discover -s tools/tests -v"""
import asyncio
import contextlib
import io
import json
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import controller as c  # noqa: E402

try:
    import websockets  # noqa: F401
    HAVE_WS = True
except ImportError:
    HAVE_WS = False


class ParseCommandTest(unittest.TestCase):
    def setUp(self):
        self.ids = c.Ids()

    def act(self, line, seq=None):
        msg = c.parse_command(line, self.ids, seq)
        self.assertEqual("act", msg["type"])
        self.assertEqual(1, msg["v"])
        return msg["actions"]

    def test_every_action_form(self):
        self.assertEqual([{"tap": "e14"}], self.act("tap e14"))
        self.assertEqual([{"tap": {"x": 500, "y": 620}}], self.act("tap 500 620"))
        self.assertEqual([{"long_press": "e14"}], self.act("long e14"))
        self.assertEqual([{"type": {"id": "e3", "text": "hello", "submit": False}}], self.act('type e3 "hello"'))
        self.assertEqual([{"type": {"id": "e3", "text": "wifi settings", "submit": True}}], self.act('type e3 "wifi settings" submit'))
        self.assertEqual([{"type": {"text": "hello", "submit": False}}], self.act('type "hello"'))
        self.assertEqual([{"type": {"text": "submit", "submit": False}}], self.act("type submit"))
        self.assertEqual([{"scroll": {"id": "e20", "dir": "down"}}], self.act("scroll e20 down"))
        self.assertEqual([{"scroll": {"dir": "up"}}], self.act("scroll up"))
        self.assertEqual([{"swipe": {"x1": 500, "y1": 800, "x2": 500, "y2": 200, "ms": 250}}], self.act("swipe 500 800 500 200"))
        self.assertEqual([{"key": "back"}], self.act("key back"))
        self.assertEqual([{"open_app": "com.android.settings"}], self.act("open com.android.settings"))
        self.assertEqual([{"open_app": "Gmail"}], self.act("open Gmail"))
        self.assertEqual([{"open_app": "Google Maps"}], self.act('open "Google Maps"'))
        self.assertEqual([{"open_app": "Google Maps"}], self.act("open Google Maps"))
        self.assertEqual([{"open_url": "https://example.com"}], self.act("url https://example.com"))
        self.assertEqual([{"wait": {"ms": 500}}], self.act("wait 500"))
        self.assertEqual([{"wait": {"until": "stable"}}], self.act("wait stable"))
        self.assertEqual([{"done": "Dark theme is off"}], self.act('done "Dark theme is off"'))
        self.assertEqual([{"escalate": "two Send buttons"}], self.act("escalate two Send buttons"))

    def test_batch_ids_and_seq(self):
        msg = c.parse_command("tap e14 ; key back ; wait stable", self.ids, 42)
        self.assertEqual("a1", msg["aid"])
        self.assertEqual(42, msg["seq"])
        self.assertEqual([{"tap": "e14"}, {"key": "back"}, {"wait": {"until": "stable"}}], msg["actions"])
        self.assertEqual("a2", c.parse_command("key home", self.ids)["aid"])
        self.assertNotIn("seq", c.parse_command("key home", self.ids))

    def test_other_messages(self):
        self.assertEqual({"v": 1, "type": "get_state"}, c.parse_command("state", self.ids))
        self.assertEqual({"v": 1, "type": "dump_raw"}, c.parse_command("dump", self.ids))
        self.assertEqual({"v": 1, "type": "get_frame", "req": "f1", "max_side": 672}, c.parse_command("frame", self.ids))
        self.assertEqual({"v": 1, "type": "highlight", "id": "e9", "ms": 800}, c.parse_command("highlight e9", self.ids))
        self.assertEqual({"v": 1, "type": "say", "text": "Turning off dark theme"}, c.parse_command('say "Turning off dark theme"', self.ids))
        self.assertEqual({"v": 1, "type": "confirm", "aid": "a18", "i": 0, "ok": True}, c.parse_command("confirm a18 0 yes", self.ids))
        self.assertEqual({"v": 1, "type": "confirm", "aid": "a18", "i": 0, "ok": False}, c.parse_command("confirm a18 0 no", self.ids))
        self.assertEqual({"v": 1, "type": "resume"}, c.parse_command("resume", self.ids))
        self.assertEqual({"v": 1, "type": "stop"}, c.parse_command("stop", self.ids))
        self.assertEqual(
            {"v": 1, "type": "bench_start", "variant": "native", "n": 30, "mode": "remote"},
            c.parse_command("bench", self.ids),
        )
        self.assertEqual({"v": 1, "type": "x"}, c.parse_command('raw {"v":1,"type":"x"}', self.ids))
        self.assertIsNone(c.parse_command("   ", self.ids))

    def test_ui_messages(self):
        p = lambda line: c.parse_command(line, self.ids)  # noqa: E731
        self.assertEqual({"v": 1, "type": "status", "text": "Step 2 of 4"}, p('status "Step 2 of 4"'))
        self.assertEqual({"v": 1, "type": "say", "text": "and then", "stream": True}, p('say "and then" stream'))
        self.assertEqual({"v": 1, "type": "say", "text": "stream"}, p("say stream"))
        self.assertEqual({"v": 1, "type": "notice", "text": "20% used", "ms": 5000}, p('notice "20% used" 5000'))
        self.assertEqual({"v": 1, "type": "notice", "text": "20% used"}, p('notice "20% used"'))
        self.assertEqual({"v": 1, "type": "ask", "qid": "q1", "text": "Send it?", "ms": 45000}, p('ask "Send it?" 45000'))
        self.assertEqual({"v": 1, "type": "ask", "qid": "q2", "text": "Go on?"}, p("ask Go on?"))
        self.assertEqual({"v": 1, "type": "clear"}, p("clear"))
        self.assertEqual({"v": 1, "type": "clear", "dids": ["d1", "d2"]}, p("clear d1 d2"))
        self.assertEqual(
            {"v": 1, "type": "draw", "items": [{"did": "d1", "kind": "circle", "target": "e9", "label": "Tap here"}]},
            p('draw circle e9 "Tap here"'),
        )
        self.assertEqual({"did": "d2", "kind": "pointer", "target": "e22"}, p("draw pointer e22")["items"][0])
        self.assertEqual({"did": "d3", "kind": "arrow", "from": {"x": 500, "y": 300}, "target": "e14"}, p("draw arrow 500 300 e14")["items"][0])
        self.assertEqual({"did": "d4", "kind": "arrow", "target": "e14"}, p("draw arrow e14")["items"][0])
        self.assertEqual({"did": "d5", "kind": "note", "at": {"x": 120, "y": 700}, "text": "Dark theme lives under Display"}, p('draw note 120 700 "Dark theme lives under Display"')["items"][0])
        self.assertEqual({"did": "d6", "kind": "note", "target": "e9", "text": "here"}, p("draw note e9 here")["items"][0])
        self.assertEqual(
            {"did": "d7", "kind": "path", "pts": [[100, 100], [140, 120], [180, 160]], "closed": True},
            p("draw path 100 100 140 120 180 160 closed")["items"][0],
        )
        for bad in ("draw", "draw star e1", "draw circle Display", "draw arrow 1 2", "draw note 1 2", "draw path 1 2", "draw path 1 2 3", "draw note 2000 1 x", "status", "notice"):
            with self.assertRaises(c.CommandError, msg=bad):
                p(bad)

    def test_demo_points_at_the_first_switch(self):
        screen = c.Screen()
        screen.apply({"type": "state", "seq": 1, "pkg": "com.x", "nodes": [
            {"id": "e1", "r": "edit", "t": "Search", "b": [0, 0, 10, 10], "f": "ce"},
            {"id": "e2", "r": "btn", "t": "Display", "b": [0, 20, 10, 30], "f": "c"},
            {"id": "e3", "r": "sw", "t": "Dark theme", "b": [0, 40, 10, 50], "f": "ck"},
        ]})
        self.assertEqual("e3", c.demo_target(screen)["id"])
        del screen.nodes["e3"]
        self.assertEqual("e2", c.demo_target(screen)["id"])  # no switch: the first thing to tap that is not a text field
        screen.nodes.clear()
        self.assertIsNone(c.demo_target(screen))

    def test_bad_lines(self):
        for line in ("fly e1", "tap", "tap 14", "tap 500 2000", "key power", "scroll sideways", "wait soon",
                     "url ftp://x", "swipe 1 2 3", "confirm a1 0 maybe", "raw [1]", 'type "unclosed', "highlight 9"):
            with self.assertRaises(c.CommandError, msg=line):
                c.parse_command(line, self.ids)


STATE = {
    "v": 1, "type": "state", "seq": 42, "pkg": "com.android.settings", "act": ".Settings", "ime": False,
    "rot": 0, "stable": True, "loading": False, "n": 3, "trunc": False, "t_event_ns": 1, "t_ready_ns": 2,
    "nodes": [
        {"id": "e1", "r": "edit", "t": "Search settings", "rid": "search_action_bar", "b": [42, 95, 958, 140], "f": "ce"},
        {"id": "e7", "r": "btn", "t": "Display & touch", "b": [0, 610, 1000, 668], "f": "c"},
        {"id": "e9", "r": "sw", "t": "Dark theme", "b": [820, 700, 960, 740], "f": "ckK"},
    ],
}

class ExecutorCommandsTest(unittest.TestCase):
    def test_subgoal_for_the_on_device_executor(self):
        ids = c.Ids()
        self.assertEqual(
            c.parse_command("subgoal Open Display settings | Turn on dark theme", ids),
            {"v": 1, "type": "subgoal", "sg": "s1", "subgoal": "Open Display settings", "goal": "Turn on dark theme"},
        )
        self.assertEqual(
            c.parse_command("subgoal Open Display", ids),
            {"v": 1, "type": "subgoal", "sg": "s2", "subgoal": "Open Display", "goal": "Open Display"},
        )
        with self.assertRaises(c.CommandError):
            c.parse_command("subgoal", ids)
        with self.assertRaises(c.CommandError):
            c.parse_command("subgoal | only a goal", ids)

    def test_executor_messages_are_described(self):
        screen = c.Screen()
        step = {"type": "exec_step", "sg": "s1", "step": 2, "prompt_tokens": 730, "cached_tokens": 726, "prefill_ms": 80.2,
                "generate_ms": 412.0, "total_ms": 655.1, "ok": True, "out": '{"a":[{"tap":"e3"}]}'}
        text = c.describe(step, screen)
        for part in ("step 2 of s1", "730 prompt tokens", "726 cached", "prefill 80.2 ms", "total 655.1 ms", '{"a":[{"tap":"e3"}]}'):
            self.assertIn(part, text)
        self.assertIn("refused", c.describe({**step, "ok": False}, screen))
        self.assertIn("ready", c.describe({"type": "exec_status", "state": "ready", "detail": "4 threads", "model": "m"}, screen))
        end = c.describe({"type": "exec_end", "sg": "s1", "result": "escalate", "text": "no such switch", "steps": 3}, screen)
        self.assertEqual("executor ended s1 after 3 step(s), escalate: no such switch", end)

    def test_a_subgoal_for_the_model_only(self):
        ids = c.Ids()
        self.assertEqual(
            {"v": 1, "type": "subgoal", "sg": "s1", "subgoal": "Open Display", "goal": "Dark theme", "mode": "model"},
            c.parse_command("subgoal_model Open Display | Dark theme", ids),
        )
        with self.assertRaises(c.CommandError):
            c.parse_command("subgoal_model", ids)

    def test_a_subgoal_can_be_taken_back(self):
        ids = c.Ids()
        self.assertEqual({"v": 1, "type": "subgoal_cancel", "sg": "s3"}, c.parse_command("subgoal_cancel s3", ids))
        self.assertEqual({"v": 1, "type": "subgoal_cancel", "sg": ""}, c.parse_command("subgoal_cancel", ids))
        with self.assertRaises(c.CommandError):
            c.parse_command("subgoal_cancel s3 s4", ids)


class ScreenTest(unittest.TestCase):
    def test_state_then_diff(self):
        s = c.Screen()
        self.assertTrue(s.apply(STATE))
        self.assertEqual("e7", s.find_text("Display & touch"))
        diff = {
            "v": 1, "type": "diff", "seq": 43, "base": 42, "stable": True, "loading": False,
            "add": [{"id": "e31", "r": "btn", "t": "OK", "b": [700, 1500, 900, 1560], "f": "c"}],
            "chg": [{"id": "e9", "f": "ck"}, {"id": "e1", "t": ""}],
            "rm": ["e7"],
        }
        self.assertTrue(s.apply(diff))
        self.assertEqual(43, s.seq)
        self.assertEqual({"e1", "e9", "e31"}, set(s.nodes))
        self.assertEqual("ck", s.nodes["e9"]["f"])
        self.assertEqual("Dark theme", s.nodes["e9"]["t"])  # untouched fields stay
        self.assertNotIn("t", s.nodes["e1"])  # "" means the field was cleared
        self.assertIsNone(s.find_text("Display & touch"))
        self.assertIn("e31", s.render())

    def test_diff_with_wrong_base_is_refused(self):
        s = c.Screen()
        self.assertFalse(s.apply({"v": 1, "type": "diff", "seq": 5, "base": 4}))
        s.apply(STATE)
        self.assertFalse(s.apply({"v": 1, "type": "diff", "seq": 50, "base": 49}))
        self.assertEqual(42, s.seq)

    def test_describe(self):
        s = c.Screen()
        s.apply(STATE)
        self.assertIn("com.android.settings.Settings", c.describe(STATE, s))
        r = {"v": 1, "type": "action_result", "aid": "a17", "i": 0, "ok": True, "err": None,
             "t_recv_ns": 1_000_000, "t_exec_start_ns": 1_100_000, "t_exec_end_ns": 4_000_000,
             "t_next_stable_ns": 204_000_000, "state_seq": 44}
        self.assertEqual("result a17[0] ok in 3.0 ms, settled +200 ms", c.describe(r, s))
        r2 = dict(r, ok=False, err="stale_id", t_next_stable_ns=None)
        self.assertIn("stale_id", c.describe(r2, s))
        self.assertIn("no_consent", c.describe({"v": 1, "type": "frame", "req": "f1", "err": "no_consent"}, s))


def bench_row(trial, total_ms, ok=True):
    v = trial * 10_000_000_000
    ms = 1_000_000
    return {"v": 1, "type": "bench", "run": "r1", "variant": "native", "trial": trial, "t_visible_ns": v,
            "t_event_ns": v + 10 * ms, "t_ready_ns": v + 120 * ms, "t_recv_ns": v + 150 * ms,
            "t_exec_end_ns": v + total_ms * ms - ms, "t_clicked_ns": v + total_ms * ms, "ok": ok}


class BenchMathsTest(unittest.TestCase):
    def test_screen_tokens_counts_the_screen_as_the_model_gets_it(self):
        state = {
            "v": 1, "type": "state", "seq": 9, "pkg": "com.x", "act": ".Main", "ime": True, "trunc": False,
            "nodes": [{"id": "e1", "r": "btn", "t": "Größe", "b": [0, 0, 1000, 50], "f": "c"}],
        }
        screen = '{"pkg":"com.x","n":1,"trunc":false,"nodes":[{"id":"e1","r":"btn","t":"Größe","b":[0,0,1000,50],"f":"c"}]}'
        self.assertEqual(-(-len(screen) // 4), c.screen_tokens(state))
        self.assertEqual(-(-len('{"pkg":"","n":0,"trunc":false,"nodes":[]}') // 4), c.screen_tokens({}))

    def test_percentile(self):
        self.assertAlmostEqual(3.0, c.percentile([1, 2, 3, 4, 5], 50))
        self.assertAlmostEqual(4.6, c.percentile([1, 2, 3, 4, 5], 90))
        self.assertAlmostEqual(7.0, c.percentile([7], 90))

    def test_table_drops_warmup_and_failures(self):
        rows = [bench_row(1, 900), bench_row(2, 200), bench_row(3, 210), bench_row(4, 5000, ok=False), bench_row(5, 220)]
        table = c.bench_table(rows)
        self.assertIn("trials used: 3 of 5", table)
        total = [line for line in table.splitlines() if line.startswith("total")][0].split()
        self.assertEqual(["total", "210.0", "218.0"], total)
        decide = [line for line in table.splitlines() if line.startswith("decide")][0].split()
        self.assertEqual("30.0", decide[1])
        self.assertEqual("no trials", c.bench_table([]))


@unittest.skipUnless(HAVE_WS, "the websockets package is not installed")
class EndToEndTest(unittest.IsolatedAsyncioTestCase):
    """Runs the real server against a scripted stand-in for the app."""

    async def fake_app(self, port, n, token="t0k"):
        import websockets
        taps = []
        async with websockets.connect(f"ws://127.0.0.1:{port}") as ws:
            await ws.send(json.dumps({"v": 1, "type": "hello", "device": "Fake / API 35", "app": "0.1.0", "w": 1080, "h": 2400, "token": token}))
            start = json.loads(await ws.recv())
            self.assertEqual("bench_start", start["type"])
            self.assertEqual("remote", start["mode"])
            self.assertEqual(30, start["debounce_ms"])
            seq = 1
            await ws.send(json.dumps(dict(STATE, seq=seq)))
            for trial in range(1, n + 1):
                seq += 1
                await ws.send(json.dumps({"v": 1, "type": "diff", "seq": seq, "base": seq - 1, "stable": True, "loading": False,
                                          "add": [{"id": "e50", "r": "btn", "t": "TARGET", "b": [300, 300, 700, 400], "f": "c"}]}))
                act = json.loads(await asyncio.wait_for(ws.recv(), 5))
                self.assertEqual("act", act["type"])
                self.assertEqual(seq, act["seq"])
                taps.append(act["actions"])
                await ws.send(json.dumps({"v": 1, "type": "action_result", "aid": act["aid"], "i": 0, "ok": True, "err": None,
                                          "t_recv_ns": 1, "t_exec_start_ns": 2, "t_exec_end_ns": 3, "t_next_stable_ns": None, "state_seq": seq}))
                seq += 1
                await ws.send(json.dumps({"v": 1, "type": "diff", "seq": seq, "base": seq - 1, "stable": True, "loading": False, "rm": ["e50"]}))
                await ws.send(json.dumps(bench_row(trial, 200 + trial)))
            with contextlib.suppress(Exception):
                await asyncio.wait_for(ws.wait_closed(), 5)
        return taps

    async def test_remote_benchmark_round_trip(self):
        import socket
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        args = c.argparse.Namespace(mode="bench", host="127.0.0.1", port=port, token="t0k", quiet=True, n=4, variant="native", debounce=30)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            server = asyncio.create_task(c.run_server(args))
            await asyncio.sleep(0.3)
            taps = await self.fake_app(port, 4)
            await asyncio.wait_for(server, 10)
        self.assertEqual([[{"tap": "e50"}]] * 4, taps)
        text = out.getvalue()
        self.assertIn("hello from Fake / API 35", text)
        self.assertIn("trials used: 3 of 4", text)
        self.assertIn("total", text)

    async def test_demo_sends_the_script_of_the_ui_spec_in_order(self):
        sent: list[dict] = []

        class FakeLink:
            def __init__(self) -> None:
                self.screen = c.Screen()
                self.ids = c.Ids()
                self.results: dict[str, dict] = {}

            async def send(self, msg: dict) -> None:
                sent.append(msg)
                if msg.get("type") == "act":  # the app answers at once
                    self.results[msg["aid"]] = {"type": "action_result", "aid": msg["aid"], "i": 0, "ok": True}

        link = FakeLink()
        link.screen.apply({"type": "state", "seq": 5, "pkg": "com.android.settings", "nodes": [
            {"id": "e9", "r": "sw", "t": "Dark theme", "b": [820, 700, 960, 740], "f": "ckK"},
        ]})
        said: list[str] = []
        self.assertTrue(await c.run_demo(link, say=said.append, pause=0.01))
        kinds = [m["type"] + (":" + m["items"][0]["kind"] if m["type"] == "draw" else "") for m in sent]
        # status, a streamed say, a circle, (wait), clear, an act that taps it, a note, a notice
        order = ["status", "say", "draw:circle", "clear", "act", "draw:note", "notice"]
        positions = [kinds.index(k) for k in order]
        self.assertEqual(sorted(positions), positions, kinds)
        says = [m for m in sent if m["type"] == "say"]
        self.assertFalse(says[0].get("stream"))
        self.assertTrue(all(m.get("stream") for m in says[1:4]))
        circle = next(m for m in sent if m["type"] == "draw")["items"][0]
        self.assertEqual("e9", circle["target"])
        self.assertEqual([circle["did"]], next(m for m in sent if m["type"] == "clear")["dids"])
        act = next(m for m in sent if m["type"] == "act")
        self.assertEqual([{"tap": "e9"}], act["actions"])
        self.assertEqual(5, act["seq"])
        self.assertEqual(20000, sent[-1]["ms"])
        self.assertIn("demo: finished", said)

        # A screen with nothing to tap: the demo says so and stops.
        sent.clear()
        empty = FakeLink()
        empty.screen.apply({"type": "state", "seq": 1, "pkg": "x", "nodes": []})
        self.assertFalse(await c.run_demo(empty, say=said.append, pause=0.01))
        self.assertNotIn("draw", [m["type"] for m in sent])

    async def test_wrong_token_is_refused(self):
        import socket
        import websockets
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        args = c.argparse.Namespace(mode="bench", host="127.0.0.1", port=port, token="right", quiet=True, n=1, variant="native")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            server = asyncio.create_task(c.run_server(args))
            await asyncio.sleep(0.3)
            async with websockets.connect(f"ws://127.0.0.1:{port}") as ws:
                await ws.send(json.dumps({"v": 1, "type": "hello", "device": "x", "app": "0", "w": 1, "h": 1, "token": "wrong"}))
                with self.assertRaises(websockets.ConnectionClosed):
                    await asyncio.wait_for(ws.recv(), 5)
            server.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await server
        self.assertIn("wrong token", out.getvalue())


if __name__ == "__main__":
    unittest.main()
