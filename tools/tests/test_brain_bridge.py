"""Tests for tools/brain_bridge.py. Run: python -m unittest discover -s tools/tests -v

Three layers:
  - the translation itself (lines, element tables, actions, errors): plain functions;
  - a whole conversation between a simulated phone (fake_phone.py) and a stand-in brain,
    over real sockets, when the 'websockets' package is there;
  - the same against the real brain with its offline scripted model, when that brain is
    installed in the Python that runs the tests (brain/setup.sh, docs/13).
"""
import argparse
import asyncio
import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import brain_bridge as b  # noqa: E402
from fake_phone import FakePhone, node  # noqa: E402

try:
    import websockets  # noqa: F401
    HAVE_WS = True
except ImportError:
    HAVE_WS = False

try:
    import freefall  # noqa: F401  the brain (not this repository's app)
    HAVE_BRAIN = hasattr(freefall, "__file__") and os.path.exists(os.path.join(os.path.dirname(freefall.__file__), "server"))
except ImportError:
    HAVE_BRAIN = False
if os.environ.get("FF_NEED_BRAIN") and not (HAVE_WS and HAVE_BRAIN):
    # The CI job that installs the brain must not pass by skipping its tests.
    raise RuntimeError("FF_NEED_BRAIN is set, but the brain is not installed in this Python (brain/setup.sh)")


class ParseLineTest(unittest.TestCase):
    def test_lines_as_the_brain_writes_them(self):
        cases = [
            ('click 100 200', "click", {"x": 100, "y": 200, "button": "left", "count": 1}),
            ('click 100,200 right', "click", {"x": 100, "y": 200, "button": "right", "count": 1}),
            ('click 10 20 x2', "click", {"x": 10, "y": 20, "button": "left", "count": 2}),
            ('rightclick 10 20', "click", {"x": 10, "y": 20, "button": "right", "count": 1}),
            ('double 5 6', "double", {"x": 5, "y": 6}),
            ('drag 1 2 3 4', "drag", {"x1": 1, "y1": 2, "x2": 3, "y2": 4}),
            ('scroll 150 300 0 400', "scroll", {"x": 150, "y": 300, "dx": 0, "dy": 400}),
            ('scroll 150 300 0 -400', "scroll", {"x": 150, "y": 300, "dx": 0, "dy": -400}),
            ('type "wifi"', "type", {"text": "wifi"}),
            ("type 'it''s'", "type", {"text": "it''s"}),
            (r'type "a \"b\"\n"', "type", {"text": 'a "b"\n'}),
            (r'type "C:\\Temp"', "type", {"text": "C:\\Temp"}),
            ('write "x"', "type", {"text": "x"}),
            ('press return', "press", {"keys": ["return"]}),
            ('press cmd+shift+t', "press", {"keys": ["cmd", "shift", "t"]}),
            ('key Escape', "press", {"keys": ["escape"]}),
            ('wait 500', "wait", {"ms": 500}),
            ('sleep 20', "wait", {"ms": 20}),
            ('open "Settings"', "open", {"text": "Settings"}),
            ('open "https://example.com/a?b=1"', "open", {"text": "https://example.com/a?b=1"}),
            ('press #2', "el_press", {"n": 2}),
            ('click #14', "el_press", {"n": 14}),
            ('focus #3', "el_focus", {"n": 3}),
            ('type #1 "wifi"', "el_type", {"n": 1, "text": "wifi"}),
            ('move 3 4', "move", {"x": 3, "y": 4}),
            ('say "hello"', "say", {"text": "hello"}),
            ('done "all set"', "done", {"text": "all set"}),
        ]
        for line, verb, args in cases:
            with self.subTest(line=line):
                got = b.parse_line(line)
                self.assertEqual(verb, got.verb)
                self.assertEqual(args, got.args)
                self.assertEqual(line, got.raw)

    def test_what_is_not_a_command(self):
        for line in ("", "   ", "123", "click", "click a b", "scroll 1 2 3", "press"):
            with self.subTest(line=line), self.assertRaises(b.Unsupported):
                b.parse_line(line)

    def test_drawing_lines(self):
        cases = [
            ('box #3 "Tap here" @b1 keep color=red', {"shape": "box", "nums": [], "n": 3, "text": "Tap here", "id": "b1", "keep": True}),
            ("circle 10 20 30", {"shape": "circle", "nums": [10, 20, 30], "n": None, "text": None, "id": None, "keep": False}),
            ('arrow 1 2 3 4 "go" straight', {"shape": "arrow", "nums": [1, 2, 3, 4], "n": None, "text": "go", "id": None, "keep": False}),
            ('step 2 #4 "Then this"', {"shape": "step", "nums": [2], "n": 4, "text": "Then this", "id": None, "keep": False}),
            ("pen 10 10 5 5 5 -5 width=3", {"shape": "pen", "nums": [10, 10, 5, 5, 5, -5], "n": None, "text": None, "id": None, "keep": False}),
            ("erase @b1", {"shape": "erase", "nums": [], "n": None, "text": None, "id": "b1", "keep": False}),
            ('answer "## Hi\\n1. do"', {"shape": "answer", "nums": [], "n": None, "text": "## Hi\n1. do", "id": None, "keep": False}),
            ('point 5 6 "here"', {"shape": "point", "nums": [5, 6], "n": None, "text": "here", "id": None, "keep": False}),
            ("point #2", {"shape": "point", "nums": [], "n": 2, "text": None, "id": None, "keep": False}),
            ("ink circle 1 2 3", {"shape": "circle", "nums": [1, 2, 3], "n": None, "text": None, "id": None, "keep": False}),
        ]
        for line, args in cases:
            with self.subTest(line=line):
                got = b.parse_line(line)
                self.assertEqual("draw", got.verb)
                self.assertEqual(args, got.args)
        # The pointer lane's instruction is not a drawing; the brain keeps that line to itself.
        self.assertEqual("point", b.parse_line('point "Click the Apply button"').verb)

    def test_lines_only_the_brain_cares_about_still_parse(self):
        for line in ("hold shift", "release all", "inspect 1 2 30 40", "task add \"x\"", "copy 1 2 30 40"):
            with self.subTest(line=line):
                self.assertEqual(line.split()[0], b.parse_line(line).verb)


SETTINGS = [
    node("e11", "edit", "Search settings", [42, 95, 958, 140], "ce", rid="search_action_bar"),
    node("e12", "btn", "Network & internet", [0, 250, 1000, 310], "c", d="Mobile, Wi-Fi, hotspot"),
    node("e21", "sw", "Dark theme", [820, 420, 960, 460], "ckK"),
    node("e22", "chk", "Use location", [820, 470, 960, 510], "ck"),
    node("e30", "edit", "hunter2", [0, 500, 1000, 560], "cep"),
    node("e31", "ime", "keyboard", [0, 620, 1000, 960]),
    node("e40", "btn", "Reset", [0, 580, 1000, 610], "cx"),
    node("e41", "txt", "About", [0, 611, 1000, 619], d="About"),
    node("e42", "weird", "", [0, 0, 10, 10], d="Only a description"),
]


class ElementTableTest(unittest.TestCase):
    def setUp(self):
        self.elements, self.ids, self.truncated = b.element_table(SETTINGS, 300, 600)

    def test_numbers_run_from_one_and_point_back_at_the_apps_ids(self):
        self.assertEqual(list(range(1, 8)), [e["n"] for e in self.elements])
        self.assertEqual({1: "e11", 2: "e12", 3: "e21", 4: "e22", 5: "e40", 6: "e41", 7: "e42"}, self.ids)
        self.assertFalse(self.truncated)

    def test_the_keyboard_and_password_fields_are_never_listed(self):
        text = json.dumps(self.elements)
        self.assertNotIn("keyboard", text)
        self.assertNotIn("hunter2", text)
        self.assertNotIn("e30", self.ids.values())
        self.assertNotIn("e31", self.ids.values())

    def test_bounds_go_from_the_grid_to_frame_pixels(self):
        search = self.elements[0]
        self.assertEqual((13, 57, 274, 27), (search["x"], search["y"], search["w"], search["h"]))
        row = self.elements[1]
        self.assertEqual((0, 150, 300, 36), (row["x"], row["y"], row["w"], row["h"]))

    def test_names_roles_values_and_disabled(self):
        search, row, dark, loc, reset, about, weird = self.elements
        self.assertEqual({"n": 1, "role": "AXTextField", "title": "Search settings", "id": "search_action_bar"},
                         {k: v for k, v in search.items() if k not in "xywh"})
        self.assertEqual("Mobile, Wi-Fi, hotspot", row["label"])
        self.assertEqual(("AXCheckBox", "on"), (dark["role"], dark["value"]))
        self.assertEqual(("AXCheckBox", "off"), (loc["role"], loc["value"]))
        self.assertIs(False, reset["enabled"])
        self.assertNotIn("enabled", row)
        self.assertNotIn("label", about)  # it only repeats the title
        self.assertEqual(("AXGroup", "Only a description"), (weird["role"], weird["label"]))
        self.assertNotIn("title", weird)

    def test_every_element_passes_the_brains_schema_shape(self):
        allowed = {"n", "role", "title", "label", "placeholder", "id", "value", "enabled", "help", "ancestor", "dialog", "layer", "x", "y", "w", "h"}
        for el in self.elements:
            self.assertLessEqual(set(el), allowed)
            for key in ("role", "x", "y", "w", "h"):
                self.assertIn(key, el)
            self.assertGreater(el["w"], 0)
            self.assertGreater(el["h"], 0)

    def test_a_long_screen_keeps_what_can_be_acted_on(self):
        nodes = [node(f"t{i}", "txt", f"line {i}", [0, i, 100, i + 1]) for i in range(200)]
        nodes += [node(f"b{i}", "btn", f"button {i}", [0, i, 100, i + 1], "c") for i in range(20)]
        elements, ids, truncated = b.element_table(nodes, 300, 600)
        self.assertTrue(truncated)
        self.assertEqual(b.MAX_ELEMENTS, len(elements))
        self.assertEqual(20, sum(1 for e in elements if e["role"] == "AXButton"))
        self.assertEqual(list(range(1, b.MAX_ELEMENTS + 1)), [e["n"] for e in elements])
        # The app's own order is kept: the text that fits comes first, as on the screen.
        self.assertEqual("t0", ids[1])

    def test_text_is_one_line_and_capped(self):
        elements, _, _ = b.element_table([node("e1", "txt", "a\n b\t" + "x" * 400, [0, 0, 10, 10])], 100, 100)
        self.assertEqual(b.MAX_TEXT, len(elements[0]["title"]))
        self.assertTrue(elements[0]["title"].startswith("a b x"))

    def test_nodes_without_a_box_are_left_out(self):
        elements, ids, _ = b.element_table([{"id": "e1", "r": "btn", "t": "x"}, node("e2", "btn", "y", [5, 5, 5, 9])], 100, 100)
        self.assertEqual(([], {}), (elements, ids))

    def test_focus(self):
        self.assertIsNone(b.focused(SETTINGS))
        nodes = [node("e1", "edit", "", [0, 0, 9, 9], "ceFp"), node("e2", "edit", "wifi", [0, 0, 9, 9], "ceF", rid="q")]
        self.assertEqual({"role": "AXTextField", "title": "wifi"}, b.focused(nodes))
        self.assertIsNone(b.focused(nodes[:1]))  # a focused password field is not named either


class ActionsTest(unittest.TestCase):
    W, H = 300, 600
    TABLES = {"t7": {1: "e11", 2: "e12"}}

    def acts(self, line, item=None, android=False):
        return b.actions_for(b.parse_line(line), item or {}, self.TABLES, self.W, self.H, android=android)

    def test_element_lines_use_the_table_the_brain_names(self):
        item = {"element": {"table": "t7", "n": 2}}
        self.assertEqual([{"tap": "e12"}], self.acts("press #2", item))
        self.assertEqual([{"tap": "e12"}], self.acts("focus #2", item))
        self.assertEqual([{"type": {"id": "e11", "text": "wifi", "submit": False}}],
                         self.acts('type #1 "wifi"', {"element": {"table": "t7", "n": 1}}))

    def test_a_table_that_is_gone_is_a_stale_target(self):
        for item in ({"element": {"table": "t1", "n": 2}}, {"element": {"table": "t7", "n": 9}}, {}):
            with self.subTest(item=item), self.assertRaises(b.Unsupported) as ctx:
                self.acts("press #2", item)
            self.assertEqual("stale_target", ctx.exception.code)

    def test_points_go_from_frame_pixels_to_the_grid(self):
        self.assertEqual([{"tap": {"x": 500, "y": 250}}], self.acts("click 150 150"))
        self.assertEqual([{"tap": {"x": 1000, "y": 1000}}], self.acts("click 300 600"))
        self.assertEqual([{"long_press": {"x": 500, "y": 250}}], self.acts("click 150 150 right"))
        self.assertEqual([{"tap": {"x": 500, "y": 250}}] * 2, self.acts("double 150 150"))
        self.assertEqual([{"tap": {"x": 500, "y": 250}}] * 3, self.acts("click 150 150 x3"))
        self.assertEqual([{"swipe": {"x1": 100, "y1": 100, "x2": 900, "y2": 500, "ms": b.DRAG_MS}}], self.acts("drag 30 60 270 300"))

    def test_typing(self):
        self.assertEqual([{"type": {"text": "hello", "submit": False}}], self.acts('type "hello"'))
        self.assertEqual([{"type": {"text": "hello", "submit": True}}], self.acts(r'type "hello\n"'))

    def test_keys_a_desktop_brain_may_press(self):
        self.assertEqual([{"key": "enter"}], self.acts("press return"))
        self.assertEqual([{"key": "back"}], self.acts("press escape"))
        for line in ("press cmd+t", "press home", "press tab", "press ctrl+c", "press back"):
            with self.subTest(line=line), self.assertRaises(b.Unsupported) as ctx:
                self.acts(line)
            self.assertEqual("bad_command", ctx.exception.code)

    def test_keys_a_brain_that_knows_android_may_press(self):
        for key in ("back", "home", "recents", "notifications", "quick_settings", "enter"):
            self.assertEqual([{"key": key}], self.acts(f"press {key}", android=True))
        with self.assertRaises(b.Unsupported):
            self.acts("press cmd+t", android=True)

    def test_open(self):
        self.assertEqual([{"open_app": "Settings"}], self.acts('open "Settings"'))
        self.assertEqual([{"open_url": "https://example.com/x"}], self.acts('open "https://example.com/x"'))
        with self.assertRaises(b.Unsupported):
            self.acts('open "mailto:a@example.com"')

    def test_lines_with_nothing_to_do_on_a_phone(self):
        for line in ("move 10 10", "wait 0", "scroll 10 10 0 0", "inspect 1 2 30 40", 'say "x"', 'done "x"'):
            with self.subTest(line=line):
                self.assertEqual([], self.acts(line))
        self.assertEqual([{"wait": {"ms": 500}}], self.acts("wait 500"))

    def test_lines_a_phone_cannot_do(self):
        for line in ("hold shift", "release all", "copy 1 2 30 40", "hold mouse left"):
            with self.subTest(line=line), self.assertRaises(b.Unsupported):
                self.acts(line)


class DrawingTest(unittest.TestCase):
    W, H = 300, 600
    TABLES = {"t7": {1: "e11", 2: "e12"}}

    def draw(self, line, item=None):
        return b.drawing_for(b.parse_line(line), item or {}, self.TABLES, self.W, self.H, "b9")

    def test_outlines_become_the_apps_circle(self):
        on = {"element": {"table": "t7", "n": 2}}
        self.assertEqual(("draw", [{"did": "b9", "kind": "circle", "target": "e12", "label": "Tap here", "ms": b.FADE_MS}]),
                         self.draw('box #2 "Tap here"', on))
        self.assertEqual(("draw", [{"did": "mine", "kind": "circle", "target": "e12"}]), self.draw("ellipse #2 @mine keep", on))
        self.assertEqual(("draw", [{"did": "b9", "kind": "circle", "at": {"x": 500, "y": 250}, "ms": b.FADE_MS}]), self.draw("circle 150 150 20"))
        self.assertEqual(("draw", [{"did": "b9", "kind": "circle", "at": {"x": 500, "y": 250}, "ms": b.FADE_MS}]), self.draw("highlight 120 120 60 60"))

    def test_arrows_points_and_steps(self):
        on = {"element": {"table": "t7", "n": 1}}
        kind, items = self.draw('arrow 30 60 150 300 "here"')
        self.assertEqual("draw", kind)
        self.assertEqual({"did": "b9", "kind": "arrow", "from": {"x": 100, "y": 100}, "at": {"x": 500, "y": 500}, "ms": b.FADE_MS}, items[0])
        self.assertEqual({"did": "b9.t", "kind": "note", "at": {"x": 500, "y": 500}, "text": "here", "ms": b.FADE_MS}, items[1])
        self.assertEqual(("draw", [{"did": "b9", "kind": "arrow", "target": "e11", "ms": b.FADE_MS}]), self.draw("arrow #1", on))
        self.assertEqual(("draw", [{"did": "b9", "kind": "pointer", "target": "e11", "ms": b.FADE_MS}]), self.draw("point #1", on))
        _, items = self.draw('point 150 300 "Tap"')
        self.assertEqual(["pointer", "note"], [i["kind"] for i in items])
        self.assertEqual(("draw", [{"did": "b9", "kind": "note", "target": "e11", "text": "2. Then this", "ms": b.FADE_MS}]),
                         self.draw('step 2 #1 "Then this"', on))
        self.assertEqual(("draw", [{"did": "b9", "kind": "note", "at": {"x": 500, "y": 500}, "text": "3", "ms": b.FADE_MS}]), self.draw("step 3 150 300"))

    def test_texts_become_notes_and_the_answer_goes_to_the_bar(self):
        self.assertEqual(("draw", [{"did": "b9", "kind": "note", "at": {"x": 500, "y": 500}, "text": "Dark theme is here", "ms": b.FADE_MS}]),
                         self.draw('label 150 300 "Dark  theme\\nis here"'))
        _, items = self.draw('card 150 300 "' + "x" * 500 + '"')
        self.assertEqual(b.NOTE_CHARS, len(items[0]["text"]))
        self.assertEqual(("say", "Open Settings, then Display."), self.draw('answer "Open Settings, then Display."'))
        self.assertEqual(("none", None), self.draw('answer ""'))

    def test_strokes_become_paths(self):
        self.assertEqual(("draw", [{"did": "b9", "kind": "path", "pts": [[100, 100], [500, 500]], "ms": b.FADE_MS}]), self.draw("line 30 60 150 300"))
        _, items = self.draw("pen 30 60 30 0 0 60")
        self.assertEqual([[100, 100], [200, 100], [200, 200]], items[0]["pts"])
        _, items = self.draw("stroke 0 0 150 300 300 600")
        self.assertEqual([[0, 0], [500, 500], [1000, 1000]], items[0]["pts"])

    def test_erasing(self):
        self.assertEqual(("clear", None), self.draw("clear"))
        self.assertEqual(("clear", ["b1"]), self.draw("erase @b1"))
        self.assertEqual(("none", None), self.draw("erase 1 2 30 40"))

    def test_what_cannot_be_drawn(self):
        with self.assertRaises(b.Unsupported) as ctx:
            self.draw('box #2 "x"', {"element": {"table": "t1", "n": 2}})
        self.assertEqual("stale_target", ctx.exception.code)
        for line in ("box 1 2", "label 5 6", "step", "line 1 2"):
            with self.subTest(line=line), self.assertRaises(b.Unsupported):
                self.draw(line)

    def test_every_item_is_one_the_app_accepts(self):
        kinds = {"circle", "arrow", "note", "pointer", "path"}
        on = {"element": {"table": "t7", "n": 2}}
        for line in ('box #2 "a"', "circle 1 2 3", 'arrow 1 2 3 4 "x"', "point 1 2", 'step 1 #2 "x"', 'label 1 2 "x"', "pen 1 2 3 4"):
            _, items = self.draw(line, on)
            for it in items:
                self.assertIn(it["kind"], kinds)
                self.assertRegex(it["did"], r"^[A-Za-z0-9_.\-]{1,32}$")
                if it["kind"] == "note":
                    self.assertTrue(it["text"].strip())
                if it["kind"] != "path":
                    self.assertTrue("target" in it or "at" in it)


class ScrollTest(unittest.TestCase):
    def swipe(self, *a):
        return b.scroll_swipe(*a, 300, 600)["swipe"]

    def test_scrolling_down_moves_the_finger_up(self):
        s = self.swipe(150, 300, 0, 120)
        self.assertEqual((500, 500), (s["x1"], s["y1"]))
        self.assertEqual((500, 300), (s["x2"], s["y2"]))
        up = self.swipe(150, 300, 0, -120)
        self.assertEqual(700, up["y2"])

    def test_sideways(self):
        s = self.swipe(150, 300, 60, 0)
        self.assertEqual((500, 300), (s["x1"], s["x2"]))
        self.assertEqual(s["y1"], s["y2"])

    def test_the_distance_is_kept_near_an_edge(self):
        s = self.swipe(150, 12, 0, 240)  # starts at the top, has to travel 400 up
        self.assertEqual(400, s["y1"] - s["y2"])
        self.assertGreaterEqual(s["y2"], 0)
        s = self.swipe(150, 590, 0, -240)
        self.assertEqual(400, s["y2"] - s["y1"])
        self.assertLessEqual(s["y2"], 1000)

    def test_a_scroll_longer_than_the_screen_is_one_full_swipe(self):
        s = self.swipe(150, 300, 0, 5000)
        for k in ("x1", "y1", "x2", "y2"):
            self.assertTrue(0 <= s[k] <= 1000, s)
        self.assertEqual(880, s["y1"] - s["y2"])


class ResultTest(unittest.TestCase):
    def test_the_apps_errors_in_the_brains_words(self):
        tap = {"tap": "e1"}
        self.assertEqual("stale_target", b.brain_error({"err": "stale_id"}, tap))
        self.assertEqual("stale_target", b.brain_error({"err": "not_found"}, tap))
        self.assertEqual("element_disabled", b.brain_error({"err": "not_actionable"}, tap))
        self.assertEqual("open_not_found", b.brain_error({"err": "bad_action"}, {"open_app": "Nope"}))
        self.assertEqual("bad_action", b.brain_error({"err": "bad_action"}, tap))
        self.assertIn("safety gate (send)", b.brain_error({"err": "blocked:send"}, tap))
        self.assertTrue(b.brain_error({"err": "paused"}, tap).startswith("stopped"))
        self.assertEqual("failed", b.brain_error({}, tap))

    def test_observed_uses_the_brains_own_words(self):
        ways = {"ax-press", "ax-focus", "ax-insert", "ax-value", "ax-confirm", "pid-events", "hid-events", "dry-run", "noop", "overlay"}
        for action in (None, {"tap": "e1"}, {"tap": {"x": 1, "y": 2}}, {"type": {"text": "x"}}, {"open_app": "A"}, {"open_url": "https://a"}, {"key": "back"}):
            self.assertIn(b.observed(action)["via"], ways)
        self.assertEqual("app", b.observed({"open_app": "A"})["open"])
        self.assertEqual("url", b.observed({"open_url": "https://a"})["open"])

    def test_a_step_line(self):
        self.assertEqual(("do", {"text": "Open Wi-Fi settings"}), (b.parse_line('do "Open Wi-Fi settings"').verb, b.parse_line('do "Open Wi-Fi settings"').args))
        self.assertEqual({"text": "Open the Display page"}, b.parse_line("do: 'Open  the\tDisplay page'").args)
        self.assertEqual(b.MAX_STEP_TEXT, len(b.parse_line('do "' + "x" * 900 + '"').args["text"]))
        with self.assertRaises(b.Unsupported):
            b.parse_line('do ""')

    def test_how_a_step_ended_in_the_brains_words(self):
        self.assertIsNone(b.step_error({"type": "exec_end", "result": "done", "text": "Open Display"}))
        self.assertEqual("step_not_done: no such switch on this screen", b.step_error({"result": "escalate", "text": "no such switch\non this   screen"}))
        self.assertEqual("step_not_done: the phone's model gave up", b.step_error({"result": "escalate", "text": ""}))
        self.assertEqual("step_not_done: it took too long", b.step_error({"result": "timeout"}))
        self.assertEqual("step_not_done: no model runs on the phone now", b.step_error({"result": "none"}))
        self.assertEqual("step_not_done: another step replaced it", b.step_error({"result": "replaced"}))
        self.assertEqual("step_not_done: the phone's safety gate refused a tap (send)", b.step_error({"result": "failed", "text": "blocked:send"}))
        self.assertEqual("step_not_done: the app refused an action (bad_action)", b.step_error({"result": "failed", "text": "bad_action"}))
        # The user stopping it is a stop, as for any other line: the planner does not go on.
        for end in ({"result": "stopped"}, {"result": "failed", "text": "stopped"}, {"result": "failed", "text": "paused"}, {"result": "failed", "text": "cancelled_by_user"}):
            self.assertTrue(b.step_error(end).startswith("stopped: "), end)
        # What the phone's model wrote is cut short and kept on one line.
        long = b.step_error({"result": "escalate", "text": "a\u0007b " * 100})
        self.assertLessEqual(len(long), len("step_not_done: ") + 120)
        self.assertTrue(long.isprintable())

    def test_frame_size(self):
        self.assertEqual((302, 672), b.frame_size(1080, 2400, 672))
        self.assertEqual((672, 302), b.frame_size(2400, 1080, 672))


# --------------------------------------------------------------------------- whole conversations


def bridge_args(**over):
    args = b.parser().parse_args([])
    args.host, args.port = "127.0.0.1", 0
    for k, v in over.items():
        setattr(args, k, v)
    return args


class StandInBrain:
    """Speaks the brain's side of its protocol v1, as far as the bridge uses it.

    `script` is what the planner "writes" after a request: command lines, or callables that
    get this object and send something else. An element line names the newest table.
    """

    def __init__(self, script=()):
        self.script = list(script)
        self.events: list[dict] = []
        self.frames: list[tuple[int, float, int, int]] = []  # kind, ts, seq, bytes
        self.results: list[dict] = []
        self.ws = None
        self.done = asyncio.Event()
        self.cmd = 0
        self._result = None

    def of(self, type_):
        return [e["data"] for e in self.events if e["type"] == type_]

    async def emit(self, type_, **data):
        await self.ws.send(json.dumps({"type": type_, "id": "x", "session": "s1", "ts": 0.0, "data": data}))

    async def handler(self, ws, _path=None):
        self.ws = ws
        async for raw in ws:
            if isinstance(raw, bytes):
                kind, ts, seq = b.MEDIA_HEADER.unpack_from(raw)
                self.frames.append((kind, ts, seq, len(raw) - b.MEDIA_HEADER.size))
                continue
            event = json.loads(raw)
            self.events.append(event)
            t, d = event["type"], event["data"]
            if t == "session.create":
                await self.emit("session.created", session="s1", brain="stand-in", provider="fake:scripted", decider="local")
            elif t == "input.text.append":
                asyncio.create_task(self.plan(d["text"]))
            elif t == "computer.command.results":
                self.results.extend(d["results"])
                if self._result and not self._result.done():
                    self._result.set_result(d["results"][0])

    async def command(self, line, **more):
        self.cmd += 1
        item = {"cmd_id": f"c_{self.cmd:012d}", "line": line, "seq": 1, "frame_seq": 1, "mode": "background", **more}
        tables = self.of("ax.elements")
        if "#" in line and "element" not in item and tables:
            item["element"] = {"table": tables[-1]["table"], "n": int(line.split("#")[1].split()[0])}
        self._result = asyncio.get_running_loop().create_future()
        await self.emit("computer.commands", cmds=[item])
        return await asyncio.wait_for(self._result, 10)

    async def plan(self, text):
        await self.emit("task.updated", task_id=1, state="active", title=text, notes=[], origin="user")
        await self.emit("computer.label.updated", label="Thinking")
        state = "done"
        for step in self.script:
            if callable(step):
                await step(self)
                continue
            result = await self.command(step)
            if not result["ok"]:
                state = "stopped"
                if not getattr(self, "keep_going", False):
                    break
            await asyncio.sleep(0.15)  # the next "turn": the bridge sends its fresh frame meanwhile
        await self.emit("computer.label.updated", label="Listening")
        await self.emit("task.updated", task_id=1, state=state, title=text, notes=[], origin="user")
        self.done.set()


@unittest.skipUnless(HAVE_WS, "needs the websockets package")
class ConversationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.said: list[str] = []
        self.servers = []

    async def asyncTearDown(self):
        for task in getattr(self, "jobs", []):
            task.cancel()
        for server in self.servers:
            server.close()

    async def start(self, brain, phone, text=None, **over):
        """A stand-in brain, the bridge and a phone, all on this computer."""
        brain_server = await websockets.serve(brain.handler, "127.0.0.1", 0)
        self.servers.append(brain_server)
        args = bridge_args(brain=f"ws://127.0.0.1:{brain_server.sockets[0].getsockname()[1]}/v1/session", text=text, **over)
        self.ended = asyncio.get_running_loop().create_future()

        async def app_handler(ws, _path=None):
            ended = await b.serve_app(ws, args, out=self.said.append)
            if not self.ended.done():
                self.ended.set_result(ended)

        bridge_server = await websockets.serve(app_handler, "127.0.0.1", 0)
        self.servers.append(bridge_server)
        url = f"ws://127.0.0.1:{bridge_server.sockets[0].getsockname()[1]}"
        self.jobs = [asyncio.create_task(phone.run(url))]

    async def until(self, what, timeout=10):
        for _ in range(int(timeout / 0.02)):
            if what():
                return
            await asyncio.sleep(0.02)
        self.fail("timed out; the bridge said: " + " | ".join(self.said[-8:]))

    async def test_a_request_is_planned_by_the_brain_and_done_on_the_phone(self):
        brain = StandInBrain(['open "Settings"', "press #2"])
        phone = FakePhone(instructions="I like dark mode")
        await self.start(brain, phone, text="open the network settings")
        self.assertEqual("done", await asyncio.wait_for(self.ended, 15))
        self.assertEqual([{"open_app": "Settings"}, {"tap": "e12"}], phone.acts)
        self.assertEqual("network", phone.screen)
        self.assertEqual([True, True], [r["ok"] for r in brain.results])
        self.assertEqual("app", brain.results[0]["observed"]["open"])

        create = brain.of("session.create")[0]
        self.assertEqual(("background", "android", "Phone"), (create["mode"], create["platform"], create["target_app"]))
        self.assertEqual(1080, create["displays"][0]["width_pt"])
        self.assertEqual(["ax.elements", "draw"], create["capabilities"])
        self.assertEqual([{"text": "I like dark mode"}], brain.of("memory.set"))
        self.assertEqual([{"text": "open the network settings"}], brain.of("input.text.append"))

    async def test_every_table_belongs_to_a_frame_that_went_first(self):
        brain = StandInBrain(['open "Settings"', "press #2"])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        order = [e["type"] for e in brain.events]
        self.assertLess(order.index("ax.elements"), order.index("input.text.append"))  # the brain sees the screen first
        seqs = [f[2] for f in brain.frames]
        self.assertEqual(sorted(set(seqs)), seqs)  # frame numbers only go up
        self.assertTrue(all(kind == b.SCREEN_FRAME and size > 100 for kind, _, _, size in brain.frames))
        metas, tables = brain.of("media.frame.meta"), brain.of("ax.elements")
        self.assertEqual(seqs, [m["seq"] for m in metas])
        self.assertEqual(seqs, [t["frame_seq"] for t in tables])
        for meta, table in zip(metas, tables):
            self.assertEqual([meta["width"], meta["height"]], table["frame"])
            self.assertEqual((302, 672), (meta["width"], meta["height"]))
            self.assertLessEqual(meta["captured"], 60)
        # A frame after each command, so the brain sees what it did.
        self.assertGreaterEqual(len(seqs), 3)
        # The settings screen: no keyboard, no password field, in any table.
        text = json.dumps(tables)
        self.assertIn("Network & internet", text)
        self.assertNotIn("keyboard", text)
        self.assertEqual(5, max(len(t["elements"]) for t in tables))
        self.assertTrue(all(s["frontmost_app"] == "Phone" for s in brain.of("client.state")))

    async def test_what_the_brain_says_shows_on_the_phone(self):
        async def talk(brain):
            await brain.emit("say", text="Opening Settings")
            await brain.emit("error", code="provider", message="The model did not answer")

        brain = StandInBrain([talk, 'open "Settings"'])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        await self.until(lambda: any(m["type"] == "status" and m["text"] == "" for m in phone.shown))
        kinds = [(m["type"], m.get("text")) for m in phone.shown]
        self.assertIn(("say", "Opening Settings"), kinds)
        self.assertIn(("status", "Thinking"), kinds)
        self.assertIn(("notice", "The model did not answer"), kinds)
        self.assertNotIn(("status", "Listening"), kinds)

    async def test_a_request_typed_on_the_phone(self):
        brain = StandInBrain(['open "Settings"'])
        phone = FakePhone()
        await self.start(brain, phone)
        await self.until(lambda: brain.of("ax.elements"))
        await phone.user_text("  open settings ")
        await asyncio.wait_for(brain.done.wait(), 10)
        self.assertEqual([{"text": "open settings"}], brain.of("input.text.append"))
        self.assertEqual("settings", phone.screen)

    async def test_a_line_for_a_table_that_is_gone(self):
        async def late(brain):
            result = await brain.command("press #2", element={"table": "t999", "n": 2})
            self.assertEqual((False, "stale_target"), (result["ok"], result["error"]))

        brain = StandInBrain([late])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([], phone.acts)

    async def test_the_apps_refusals_reach_the_planner(self):
        async def steps(brain):
            await brain.command('open "Settings"')
            await asyncio.sleep(0.2)
            disabled = await brain.command("press #5")  # Reset, which is disabled
            self.assertEqual("element_disabled", disabled["error"])
            missing = await brain.command('open "No such app"')
            self.assertEqual("open_not_found", missing["error"])
            key = await brain.command("press cmd+t")
            self.assertTrue(key["error"].startswith("bad_command: a phone has no key cmd+t"))
            back = await brain.command("press back")
            self.assertTrue(back["ok"])
            hold = await brain.command("hold shift")
            self.assertTrue(hold["error"].startswith("bad_command"))

        brain = StandInBrain([steps])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([{"open_app": "Settings"}, {"tap": "e40"}, {"open_app": "No such app"}, {"key": "back"}], phone.acts)

    async def test_a_desktop_brain_may_not_press_a_phones_home(self):
        async def steps(brain):
            home = await brain.command("press home")  # on a computer: the key that goes to the start of a line
            self.assertTrue(home["error"].startswith("bad_command"))
            esc = await brain.command("press escape")
            self.assertTrue(esc["ok"])

        brain = StandInBrain([steps])
        phone = FakePhone()
        await self.start(brain, phone, text="go", platform="macos")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([{"key": "back"}], phone.acts)
        self.assertEqual("macos", brain.of("session.create")[0]["platform"])

    async def test_a_touch_by_the_user_stops_the_brains_plan(self):
        brain = StandInBrain(["click 100 100"])
        phone = FakePhone()
        phone.hold_results = True
        await self.start(brain, phone, text="go")
        await self.until(lambda: phone.acts)
        await phone.touch()
        await self.until(lambda: brain.of("computer.input.nack"))
        nack = brain.of("computer.input.nack")[0]
        self.assertEqual(("user-input", ["c_000000000001"], []), (nack["scope"], nack["cmd_ids"], nack["released"]))

    async def confirm(self, answers, countdown_s=60):
        """One confirm request of the brain; returns the phone and the brain after it was answered."""
        async def ask(brain):
            await brain.emit("confirm.request", confirm_id="q1", cmd_id=None, summary="press return\n(send)", countdown_s=countdown_s)
            for _ in range(500):
                if brain.of("confirm.reply"):
                    break
                await asyncio.sleep(0.02)

        brain = StandInBrain([ask])
        phone = FakePhone()
        phone.answers = answers
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 20)
        return phone, brain

    async def test_a_confirm_request_is_put_to_the_user_and_allow_is_a_yes(self):
        phone, brain = await self.confirm(True)
        self.assertEqual([{"confirm_id": "q1", "approved": True}], brain.of("confirm.reply"))
        self.assertEqual(1, len(phone.asked))
        ask = phone.asked[0]
        self.assertEqual(("q1", "Allow this? press return (send)", 60000), (ask["qid"], ask["text"], ask["ms"]))
        self.assertEqual([], phone.acts)  # a yes to the question does nothing by itself

    async def test_cancel_is_a_no(self):
        _, brain = await self.confirm(False)
        self.assertEqual([{"confirm_id": "q1", "approved": False}], brain.of("confirm.reply"))

    async def test_no_answer_in_time_is_a_no(self):
        phone, brain = await self.confirm(None, countdown_s=1)
        self.assertEqual([{"confirm_id": "q1", "approved": False}], brain.of("confirm.reply"))
        self.assertEqual(3000, phone.asked[0]["ms"])  # the app's shortest question

    async def test_an_app_that_cannot_ask_means_no(self):
        _, brain = await self.confirm("old")
        self.assertEqual([{"confirm_id": "q1", "approved": False}], brain.of("confirm.reply"))

    async def test_drawings_are_shown_and_never_act(self):
        async def steps(brain):
            await brain.command('open "Settings"')
            await asyncio.sleep(0.2)
            frames = len(brain.frames)
            box = await brain.command('box #2 "Tap here" @hint keep')
            self.assertEqual((True, {"via": "overlay"}), (box["ok"], box["observed"]))
            answer = await brain.command('answer "It is under Network."')
            self.assertTrue(answer["ok"])
            erase = await brain.command("erase @hint")
            self.assertTrue(erase["ok"])
            clear = await brain.command("clear")
            self.assertTrue(clear["ok"])
            stale = await brain.command('box #2 "x"', element={"table": "t999", "n": 2})
            self.assertEqual("stale_target", stale["error"])
            await asyncio.sleep(0.2)
            self.assertEqual(frames, len(brain.frames))  # a drawing changes nothing the brain must look at

        brain = StandInBrain([steps])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([{"open_app": "Settings"}], phone.acts)
        shown = [m for m in phone.shown if m["type"] in ("draw", "clear", "say")]
        self.assertEqual({"v": 1, "type": "draw", "items": [{"did": "hint", "kind": "circle", "target": "e12", "label": "Tap here"}]}, shown[0])
        self.assertEqual(("say", "It is under Network."), (shown[1]["type"], shown[1]["text"]))
        self.assertEqual({"v": 1, "type": "clear", "dids": ["hint"]}, shown[2])
        self.assertEqual({"v": 1, "type": "clear"}, shown[3])

    async def test_a_drawing_the_user_closes_is_told_to_the_brain(self):
        brain = StandInBrain([])
        phone = FakePhone()
        await self.start(brain, phone)
        await self.until(lambda: brain.of("ax.elements"))
        await phone.send({"v": 1, "type": "draw_closed", "did": "hint", "by": "user"})
        await self.until(lambda: brain.of("draw.event"))
        self.assertEqual([{"kind": "dismissed", "ids": ["hint"], "by": "user"}], brain.of("draw.event"))

    # ---- steps for the model on the phone (docs/13, phase 3)

    STEP = "Open Network & internet"

    async def test_a_step_goes_to_the_phones_model_and_the_brain_sees_the_screen_after_it(self):
        brain = StandInBrain(['open "Settings"', f'do "{self.STEP}"'])
        phone = FakePhone()
        phone.executor = {self.STEP: [{"tap": "e12"}]}
        await self.start(brain, phone, text="show me the network settings")
        self.assertEqual("done", await asyncio.wait_for(self.ended, 15))
        self.assertEqual(["ax.elements", "draw", "subgoals"], brain.of("session.create")[0]["capabilities"])
        self.assertEqual([{"v": 1, "type": "subgoal", "sg": "g1", "subgoal": self.STEP, "goal": "show me the network settings"}], phone.subgoals)
        self.assertEqual([True, True], [r["ok"] for r in brain.results])
        self.assertEqual("network", phone.screen)
        self.assertEqual([], phone.cancelled)
        self.assertIn("Airplane mode", json.dumps(brain.of("ax.elements")[-1]))  # a frame after the step
        # No frame went out while the phone's model was at work: every table has its frame.
        self.assertEqual([m["seq"] for m in brain.of("media.frame.meta")], [t["frame_seq"] for t in brain.of("ax.elements")])

    async def test_a_phone_without_its_own_model_is_not_offered_steps(self):
        brain = StandInBrain([f'do "{self.STEP}"'])
        phone = FakePhone()
        await self.start(brain, phone, text="go")
        self.assertEqual("stopped", await asyncio.wait_for(self.ended, 15))
        self.assertEqual(["ax.elements", "draw"], brain.of("session.create")[0]["capabilities"])
        # A brain that sends the line all the same gets a refusal; the phone hears nothing of it.
        self.assertEqual("bad_command: this phone has no model for steps", brain.results[0]["error"])
        self.assertEqual([], phone.subgoals)

    async def test_steps_can_be_sent_to_the_model_only(self):
        # --steps model: for comparing the phone's model with the app's own handling of named steps.
        brain = StandInBrain(['open "Settings"', f'do "{self.STEP}"'])
        phone = FakePhone()
        phone.executor = {self.STEP: [{"tap": "e12"}]}
        await self.start(brain, phone, text="show me the network settings", steps="model")
        self.assertEqual("done", await asyncio.wait_for(self.ended, 15))
        self.assertEqual([{"v": 1, "type": "subgoal", "sg": "g1", "subgoal": self.STEP, "goal": "show me the network settings", "mode": "model"}], phone.subgoals)

    async def test_steps_can_be_switched_off(self):
        brain = StandInBrain(['open "Settings"'])
        phone = FakePhone()
        phone.executor = {}
        await self.start(brain, phone, text="go", steps="off")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual(["ax.elements", "draw"], brain.of("session.create")[0]["capabilities"])

    async def test_a_step_the_phones_model_gives_up_on_goes_back_to_the_planner(self):
        brain = StandInBrain(['open "Settings"', 'do "Open Hotspot"'])
        phone = FakePhone()
        phone.executor = {"Open Hotspot": "escalate: nothing here is called Hotspot"}
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual("step_not_done: nothing here is called Hotspot", brain.results[1]["error"])
        self.assertEqual("settings", phone.screen)
        self.assertEqual([], phone.cancelled)  # it ended by itself
        self.assertGreater(len(brain.of("media.frame.meta")), 2)  # and the planner gets the screen as it is now

    async def test_a_step_that_takes_too_long_is_taken_back(self):
        brain = StandInBrain(['do "Find the thing"'])
        phone = FakePhone()
        phone.executor = {"Find the thing": "hang"}
        old, b.STEP_SECONDS = b.STEP_SECONDS, 0.3
        try:
            await self.start(brain, phone, text="go")
            await asyncio.wait_for(self.ended, 15)
        finally:
            b.STEP_SECONDS = old
        self.assertEqual("step_not_done: it took too long", brain.results[0]["error"])
        self.assertEqual(["g1"], phone.cancelled)

    async def test_a_phone_whose_model_did_not_load_says_so_once(self):
        brain = StandInBrain(['do "Open Display"', 'do "Open Display"'])
        brain.keep_going = True
        phone = FakePhone()
        phone.executor = {"Open Display": "unavailable"}
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual(["step_not_done: no model runs on the phone now"] * 2, [r["error"] for r in brain.results])
        self.assertEqual(1, len(phone.subgoals))  # the second step was not even sent

    async def test_an_executor_that_went_away_after_hello(self):
        async def gone(_brain):
            phone.executor = None

        brain = StandInBrain([gone, 'do "Open Display"'])
        phone = FakePhone()
        phone.executor = {}
        await self.start(brain, phone, text="go")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual("step_not_done: no model runs on the phone now", brain.results[0]["error"])

    async def test_a_touch_by_the_user_ends_the_step_and_takes_it_back(self):
        brain = StandInBrain(['do "Find the thing"'])
        phone = FakePhone()
        phone.executor = {"Find the thing": "hang"}
        await self.start(brain, phone, text="go")
        await self.until(lambda: phone.subgoals)
        await phone.touch()
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual("stopped: the user touched the phone", brain.results[0]["error"])
        self.assertEqual(["g1"], phone.cancelled)
        nack = brain.of("computer.input.nack")[0]
        self.assertEqual(("user-input", ["c_000000000001"]), (nack["scope"], nack["cmd_ids"]))

    async def test_dry_run_hands_no_step_over(self):
        brain = StandInBrain([f'do "{self.STEP}"'])
        phone = FakePhone()
        phone.executor = {self.STEP: [{"tap": "e12"}]}

        async def dry(brain_, line=f'do "{self.STEP}"'):
            await brain_.command(line, mode="dry-run")

        brain.script = [dry]
        await self.start(brain, phone, text="go", mode="dry-run")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([True], [r["ok"] for r in brain.results])
        self.assertEqual(([], []), (phone.subgoals, phone.acts))

    async def test_dry_run_plans_and_does_nothing(self):
        async def planned(brain):
            result = await brain.command("click 10 10", mode="dry-run")
            self.assertEqual((True, {"via": "noop"}), (result["ok"], result["observed"]))

        brain = StandInBrain([planned])
        phone = FakePhone()
        await self.start(brain, phone, text="go", mode="dry-run")
        await asyncio.wait_for(self.ended, 15)
        self.assertEqual([], phone.acts)
        self.assertEqual("dry-run", brain.of("session.create")[0]["mode"])

    async def test_without_screen_capture_the_request_is_not_sent(self):
        brain = StandInBrain(['open "Settings"'])
        phone = FakePhone(capture=False)
        await self.start(brain, phone, text="go")
        self.assertEqual("stopped", await asyncio.wait_for(self.ended, 15))
        self.assertEqual([], brain.of("input.text.append"))
        self.assertEqual([], brain.frames)
        self.assertTrue(any(m["type"] == "say" and "screen capture" in m["text"] for m in phone.shown))

    async def test_a_wrong_token_is_refused(self):
        brain = StandInBrain()
        phone = FakePhone(token="wrong")
        await self.start(brain, phone, token="right")
        self.assertIsNone(await asyncio.wait_for(self.ended, 15))
        self.assertEqual([], brain.events)
        self.assertIn("refused a connection: wrong token", self.said)

    async def test_no_brain_is_said_on_the_phone(self):
        phone = FakePhone()
        args = bridge_args(brain="ws://127.0.0.1:9/v1/session")
        ended = asyncio.get_running_loop().create_future()

        async def app_handler(ws, _path=None):
            ended.set_result(await b.serve_app(ws, args, out=self.said.append))

        server = await websockets.serve(app_handler, "127.0.0.1", 0)
        self.servers.append(server)
        self.jobs = [asyncio.create_task(phone.run(f"ws://127.0.0.1:{server.sockets[0].getsockname()[1]}"))]
        self.assertIsNone(await asyncio.wait_for(ended, 15))
        await self.until(lambda: phone.shown)
        self.assertEqual("notice", phone.shown[0]["type"])


@unittest.skipUnless(HAVE_WS and HAVE_BRAIN, "needs the brain installed in this Python (brain/setup.sh)")
class RealBrainTest(unittest.IsolatedAsyncioTestCase):
    """The bridge against the brain itself, with its scripted offline model: no key, no network."""

    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.said: list[str] = []
        self.proc = None
        self.servers = []
        self.jobs = []

    async def asyncTearDown(self):
        for job in self.jobs:
            job.cancel()
        for server in self.servers:
            server.close()
        if self.proc:
            self.proc.terminate()
            self.proc.wait(10)
        self.tmp.cleanup()

    async def brain(self, script: str) -> str:
        """Starts `freefall serve` on a free port with `script` as the planner's replies."""
        import socket

        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        path = os.path.join(self.tmp.name, "script.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(script)
        env = dict(os.environ, HOME=self.tmp.name, FREEFALL_FAKE_SCRIPT_FILE=path)
        for key in list(env):
            if key.endswith("_API_KEY"):
                env.pop(key)  # nothing here may reach a hosted model
        self.proc = subprocess.Popen(
            [sys.executable, "-m", "freefall", "serve", "--provider", "fake:scripted", "--decider", "local", "--port", str(port)],
            env=env, cwd=self.tmp.name, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        for _ in range(200):
            try:
                _, writer = await asyncio.open_connection("127.0.0.1", port)
                writer.close()
                break
            except OSError:
                await asyncio.sleep(0.1)
        else:
            self.fail("the brain did not start: " + (self.proc.stdout.read() if self.proc.poll() is not None else "still starting"))
        return f"ws://127.0.0.1:{port}/v1/session"

    async def ask(self, brain_url, phone, text, **over):
        args = bridge_args(brain=brain_url, text=text, log=os.path.join(self.tmp.name, "bridge.jsonl"), **over)
        ended = asyncio.get_running_loop().create_future()

        async def app_handler(ws, _path=None):
            result = await b.serve_app(ws, args, out=self.said.append)
            if not ended.done():
                ended.set_result(result)

        server = await websockets.serve(app_handler, "127.0.0.1", 0)
        self.servers.append(server)
        self.jobs.append(asyncio.create_task(phone.run(f"ws://127.0.0.1:{server.sockets[0].getsockname()[1]}")))
        try:
            return await asyncio.wait_for(ended, 60)
        except asyncio.TimeoutError:
            self.fail("no end in 60 s; the bridge said: " + " | ".join(self.said[-10:]))

    def log(self):
        with open(os.path.join(self.tmp.name, "bridge.jsonl"), encoding="utf-8") as f:
            return [json.loads(line) for line in f]

    async def test_open_an_app_press_an_element_and_finish(self):
        url = await self.brain('open "Settings"\n---\npress #2\n---\ndone "The network settings are open"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "show me the network settings please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}, {"tap": "e12"}], phone.acts)
        self.assertEqual("network", phone.screen)
        from_brain = [m["msg"]["type"] for m in self.log() if m["dir"] == "from_brain"]
        self.assertNotIn("error", from_brain)
        self.assertIn("session.created", from_brain)

    async def test_type_into_a_field_and_go_back(self):
        url = await self.brain('open "Settings"\n---\ntype #1 "wifi"\npress escape\n---\ndone "typed"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "search the settings for wifi please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}, {"type": {"id": "e11", "text": "wifi", "submit": False}}, {"key": "back"}], phone.acts)
        self.assertEqual("wifi", phone.search)
        self.assertEqual("home", phone.screen)

    async def test_points_and_scrolling(self):
        url = await self.brain('click 151 336\nscroll 151 336 0 200\n---\ndone "ok"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "tap the middle then scroll down please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual({"tap": {"x": 500, "y": 500}}, phone.acts[0])
        swipe = phone.acts[1]["swipe"]
        self.assertEqual(298, swipe["y1"] - swipe["y2"])  # 200 of 672 pixels on the 0-1000 grid

    async def test_the_phones_own_keys(self):
        url = await self.brain('open "Settings"\n---\npress back\npress home\n---\ndone "ok"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "open the settings and then leave them again please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}, {"key": "back"}, {"key": "home"}], phone.acts)

    async def test_a_desktop_line_is_refused_by_the_brain_and_the_task_goes_on(self):
        # The brain itself turns these away (brain/patches/0001) and tells its model why;
        # nothing reaches the phone, and the next turn still runs.
        url = await self.brain('press cmd+t\nmove 10 10\nhold shift\n---\nopen "Settings"\n---\ndone "ok"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "open a new tab and then the settings please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}], phone.acts)
        self.assertFalse(any("bad_command" in line for line in self.said), self.said)

    async def test_going_back_is_instant(self):
        url = await self.brain('done "the script was not needed"\n')
        phone = FakePhone()
        phone.stack = ["home", "settings", "network"]
        ended = await self.ask(url, phone, "go back")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"key": "back"}], phone.acts)
        self.assertEqual("settings", phone.screen)

    async def test_the_brains_question_is_answered_on_the_phone(self):
        # Enter with nothing known to be focused: the brain's gate asks first.
        url = await self.brain('press enter\n---\ndone "ok"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "submit what is in the field please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual(1, len(phone.asked))
        self.assertIn("press enter", phone.asked[0]["text"])
        self.assertEqual([{"key": "enter"}], phone.acts)

    async def test_a_no_on_the_phone_stops_that_line(self):
        url = await self.brain('press enter\n---\ndone "ok"\n')
        phone = FakePhone()
        phone.answers = False
        ended = await self.ask(url, phone, "submit what is in the field please")
        self.assertEqual("stopped", ended, self.said)
        self.assertEqual(1, len(phone.asked))
        self.assertEqual([], phone.acts)

    async def test_the_brain_draws_on_the_phone(self):
        url = await self.brain('open "Settings"\n---\nbox #2 "Tap here"\n---\ndone "shown"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "show me where the network settings are please")
        self.assertEqual("done", ended, self.said)
        draws = [m for m in phone.shown if m["type"] == "draw"]
        self.assertEqual(1, len(draws), phone.shown)
        item = draws[0]["items"][0]
        self.assertEqual(("circle", "e12", "Tap here"), (item["kind"], item["target"], item["label"]))
        self.assertEqual([{"open_app": "Settings"}], phone.acts)

    # ---- steps for the model on the phone (brain/patches/0002)

    async def test_the_planner_hands_a_step_to_the_phones_model(self):
        # A do line ends the turn: the `press back` after it never runs.
        url = await self.brain('open "Settings"\n---\ndo "Open Network & internet"\npress back\n---\ndone "The network settings are open"\n')
        phone = FakePhone()
        phone.executor = {"Open Network & internet": [{"tap": "e12"}]}
        ended = await self.ask(url, phone, "show me the network settings please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}, {"tap": "e12"}], phone.acts)
        self.assertEqual("network", phone.screen)
        self.assertEqual(("Open Network & internet", "show me the network settings please"), (phone.subgoals[0]["subgoal"], phone.subgoals[0]["goal"]))
        create = next(m["msg"]["data"] for m in self.log() if m["dir"] == "to_brain" and m["msg"]["type"] == "session.create")
        self.assertIn("subgoals", create["capabilities"])

    async def test_a_step_the_phone_does_not_finish_is_done_by_the_planner(self):
        url = await self.brain('open "Settings"\n---\ndo "Open Hotspot"\n---\npress #2\n---\ndone "opened by hand"\n')
        phone = FakePhone()
        phone.executor = {}
        ended = await self.ask(url, phone, "show me the hotspot settings please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}, {"tap": "e12"}], phone.acts)
        self.assertEqual(1, len(phone.subgoals))
        self.assertTrue(any("step_not_done" in line for line in self.said), self.said)

    async def test_without_a_model_on_the_phone_do_is_no_command(self):
        url = await self.brain('do "Open Network & internet"\n---\nopen "Settings"\n---\ndone "ok"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "show me the network settings please")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}], phone.acts)
        self.assertEqual([], phone.subgoals)

    async def test_a_step_that_names_a_send_is_asked_about_first(self):
        url = await self.brain('do "Tap Send"\n---\ndone "ok"\n')
        phone = FakePhone()
        phone.executor = {"Tap Send": [{"tap": "e3"}]}
        phone.answers = False
        ended = await self.ask(url, phone, "finish the message for me please")
        self.assertEqual("stopped", ended, self.said)
        self.assertEqual(1, len(phone.asked))
        self.assertIn("Tap Send", phone.asked[0]["text"])
        self.assertEqual(([], []), (phone.subgoals, phone.acts))

    async def test_an_instant_command_needs_no_model(self):
        url = await self.brain('done "the script was not needed"\n')
        phone = FakePhone()
        ended = await self.ask(url, phone, "open Settings")
        self.assertEqual("done", ended, self.said)
        self.assertEqual([{"open_app": "Settings"}], phone.acts)


if __name__ == "__main__":
    unittest.main()
