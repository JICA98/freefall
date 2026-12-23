"""Tests for tools/measure.py. Run: python -m unittest discover -s tools/tests -v

  - the task file itself, and the checks on real emulator screens (tools/tests/golden_v1);
  - the tasks' own adb commands against a pretend phone that keeps the settings they name;
  - whole measurements over real sockets: a simulated phone (fake_phone.py), a stand-in
    planner (the one of test_brain_bridge.py) and the real bridge, when 'websockets' is there.
"""
import argparse
import asyncio
import json
import os
import re
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import measure as m  # noqa: E402
from controller import Screen  # noqa: E402
from fake_phone import FakePhone  # noqa: E402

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


class PretendAdb:
    """Answers the `adb shell` commands of tools/measure_tasks.json from a small table of settings."""

    def __init__(self) -> None:
        self.night = "no"
        self.location = "true"
        self.settings = {
            ("global", "bluetooth_on"): "1", ("global", "zen_mode"): "0", ("global", "stay_on_while_plugged_in"): "0",
            ("system", "accelerometer_rotation"): "0", ("system", "screen_off_timeout"): "30000",
            ("system", "screen_brightness_mode"): "1", ("system", "sound_effects_enabled"): "1", ("system", "font_scale"): "1.0",
        }
        self.calls: list[str] = []
        self.deaf: set[str] = set()  # commands that are accepted and change nothing

    def snapshot(self) -> tuple:
        return self.night, self.location, tuple(sorted(self.settings.items()))

    def shell(self, command: str, timeout: float = 30) -> tuple[int, str]:
        self.calls.append(command)
        if command in self.deaf:
            return 0, ""
        w = command.split()
        if command == "echo ok":
            return 0, "ok"
        if w[:3] == ["cmd", "uimode", "night"]:
            if len(w) == 4:
                self.night = w[3]
            return 0, f"Night mode: {self.night}"
        if w[:2] == ["settings", "get"]:
            return 0, self.settings.get((w[2], w[3]), "null")
        if w[:2] == ["settings", "put"]:
            self.settings[(w[2], w[3])] = w[4]
            return 0, ""
        if w[:2] == ["svc", "bluetooth"]:
            self.settings[("global", "bluetooth_on")] = "1" if w[2] == "enable" else "0"
            return 0, ""
        if command == "cmd location is-location-enabled":
            return 0, self.location
        if w[:3] == ["cmd", "location", "set-location-enabled"]:
            self.location = w[3]
            return 0, ""
        if w[:3] == ["cmd", "notification", "set_dnd"]:
            self.settings[("global", "zen_mode")] = {"off": "0", "all": "0", "priority": "1", "on": "1", "none": "2", "alarms": "3"}[w[3]]
            return 0, ""
        if w[:2] == ["am", "force-stop"]:
            return 0, ""
        return 1, f"unknown command: {command}"


def golden(name: str) -> Screen:
    with open(os.path.join(HERE, "golden_v1", name + ".in.json"), encoding="utf-8") as f:
        s = json.load(f)["screen"]
    screen = Screen()
    screen.apply({"type": "state", "seq": 1, "pkg": s.get("pkg"), "nodes": s["nodes"]})
    return screen


class TaskFileTest(unittest.TestCase):
    def setUp(self):
        self.spec = m.load_tasks(m.DEFAULT_TASKS)
        self.tasks = {t["id"]: t for t in self.spec["tasks"]}

    def test_there_are_twenty_tasks_and_each_can_be_checked(self):
        self.assertEqual(20, len(self.spec["tasks"]))
        by_adb = [t for t in self.spec["tasks"] if "adb" in t["check"]]
        self.assertEqual(16, len(by_adb))
        # A task checked with adb can be tried without a planner: it says how adb makes the same change.
        self.assertTrue(all(t.get("solve") and t.get("reset") for t in by_adb))
        self.assertEqual(4, sum(1 for t in self.spec["tasks"] if "screen" in t["check"]))

    def test_no_task_cuts_the_link_to_the_phone_or_leaves_something_behind(self):
        commands = list(self.spec["setup"]) + list(self.spec["before_each"])
        for item in self.spec["restore"]:
            commands += [item["get"], item.get("put", ""), item.get("else", "")] + list(item.get("map", {}).values())
        for t in self.spec["tasks"]:
            commands += list(t.get("reset") or []) + list(t.get("solve") or []) + [t["check"].get("adb", "")]
        for command in commands:
            self.assertIsNone(re.search(r"wifi|wi-fi|airplane|svc data|svc wifi|\bpm \b|\brm\b|\bcontent\b|reboot|\binput\b", command.lower()), command)
        # A request is one a person might say, and none asks for the connection to be cut.
        for t in self.spec["tasks"]:
            self.assertIsNone(re.search(r"wi-?fi|airplane|mobile data", t["say"].lower()), t["say"])

    @unittest.skipUnless(HAVE_BRAIN, "needs the brain of brain/setup.sh in this Python")
    def test_every_request_reaches_the_planner(self):
        # The brain answers some requests by itself, without its planner: "go back", and "open X"
        # with up to four words, which it takes for an app's name ("Open the display settings"
        # became open "display settings" and ended at once: seen on the emulator). A request
        # that is measured has to be one the planner gets.
        from freefall import instant  # noqa: PLC0415

        self.assertIsNotNone(instant.match("Open the display settings", platform="android"))
        for t in self.spec["tasks"]:
            self.assertIsNone(instant.match(t["say"], platform="android"), t["say"])

    def test_a_mistake_in_the_file_shows_before_the_first_run(self):
        for broken, word in (
            ({"tasks": []}, "no tasks"),
            ({"tasks": [{"id": "a", "say": "x", "check": {"adb": "true"}}]}, "want"),
            ({"tasks": [{"id": "a", "say": "x", "check": {}}]}, "no check"),
            ({"tasks": [{"id": "A b", "say": "x", "check": {"adb": "true", "want": "1"}}]}, "id"),
            ({"tasks": [{"id": "a", "say": "x", "check": {"adb": "t", "want": "1"}}, {"id": "a", "say": "y", "check": {"adb": "t", "want": "1"}}]}, "two tasks"),
        ):
            with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as f:
                json.dump(broken, f)
            with self.assertRaises(m.Stop) as raised:
                m.load_tasks(f.name)
            self.assertIn(word, str(raised.exception))
            os.unlink(f.name)

    def test_a_page_is_told_from_the_list_that_leads_to_it_on_real_screens(self):
        pages = {"page-display": "12-settings-display", "page-battery": "09-settings-battery", "page-sound": "11-settings-sound"}
        others = ["03-launcher", "04-settings-home", "05-settings-home-scrolled", "14-settings-system", "06-settings-network", "10-settings-storage"]
        for tid, name in pages.items():
            check = self.tasks[tid]["check"]["screen"]
            self.assertTrue(m.screen_says(golden(name), check), tid)
            for other in others + [n for n in pages.values() if n != name]:
                self.assertFalse(m.screen_says(golden(other), check), f"{tid} on {other}")
        about = self.tasks["page-about"]["check"]["screen"]
        for other in others + list(pages.values()):
            self.assertFalse(m.screen_says(golden(other), about), other)

    def test_a_page_of_another_app_is_not_the_page(self):
        screen = Screen()
        screen.apply({"type": "state", "seq": 1, "pkg": "com.example.notes", "nodes": [{"id": "e1", "r": "txt", "t": "Media volume", "b": [0, 0, 10, 10]}]})
        self.assertFalse(m.screen_says(screen, self.tasks["page-sound"]["check"]["screen"]))


class AdbTasksTest(unittest.TestCase):
    def setUp(self):
        self.spec = m.load_tasks(m.DEFAULT_TASKS)
        self.waits = (m.RESET_WAIT, m.POLL)
        m.RESET_WAIT, m.POLL = 0.05, 0.01

    def tearDown(self):
        m.RESET_WAIT, m.POLL = self.waits

    def test_every_task_resets_checks_and_solves_and_the_phone_is_put_back(self):
        adb = PretendAdb()
        before = adb.snapshot()
        said: list[str] = []
        self.assertEqual(0, m.check_tasks(adb, self.spec, said.append))
        self.assertEqual("16 task(s) ok, 0 failed, 4 not tried (of 20)", said[-1])
        self.assertEqual(before, adb.snapshot())

    def test_a_phone_that_ignores_a_command_fails_that_task_only(self):
        adb = PretendAdb()
        adb.deaf.add("svc bluetooth enable")
        said: list[str] = []
        # bluetooth-on cannot be solved, bluetooth-off cannot be reset.
        self.assertEqual(2, m.check_tasks(adb, self.spec, said.append))
        failed = [line.split()[0] for line in said if "FAILED" in line]
        self.assertEqual(["bluetooth-on", "bluetooth-off"], failed)

    def test_what_was_not_set_before_is_put_back_to_its_default(self):
        adb = PretendAdb()
        del adb.settings[("system", "font_scale")]  # never set: `settings get` says null
        back = m.save_settings(adb, self.spec)
        self.assertIn("settings put system font_scale 1.0", back)
        self.assertIn("cmd uimode night no", back)
        self.assertIn("svc bluetooth enable", back)
        self.assertIn("cmd notification set_dnd off", back)

    def test_a_check_that_gets_no_answer_is_not_a_no(self):
        adb = PretendAdb()
        self.assertIsNone(m.adb_says(adb, {"adb": "nonsense", "want": "x"}))
        self.assertIs(False, m.adb_says(adb, {"adb": "cmd uimode night", "want": "Night mode: yes"}))


class SummaryTest(unittest.TestCase):
    ROWS = [
        {"task": "a", "say": "Do a", "way": "off", "checked_by": "adb", "ended": "done", "done": True, "seconds": 40.0, "planner_actions": 5, "steps": 0, "by_code": 0, "by_model": 0, "questions": 0, "touched": False},
        {"task": "a", "say": "Do a", "way": "auto", "checked_by": "adb", "ended": "done", "done": True, "seconds": 20.0, "planner_actions": 1, "steps": 1, "by_code": 3, "by_model": 0, "questions": 0, "touched": False},
        {"task": "b", "say": "Do b", "way": "off", "checked_by": "screen", "ended": "stopped", "done": False, "seconds": 90.0, "planner_actions": 9, "steps": 0, "by_code": 0, "by_model": 0, "questions": 1, "touched": False},
        {"task": "b", "say": "Do b", "way": "auto", "checked_by": "screen", "ended": "done", "done": False, "seconds": 30.0, "planner_actions": 1, "steps": 1, "by_code": 1, "by_model": 2, "questions": 0, "touched": True},
        {"task": "c", "say": "Do c", "way": "off", "checked_by": "adb", "ended": "not_run", "done": None, "seconds": None, "why": "the check gave no answer on this phone"},
    ]

    def test_the_phone_decides_what_counts_as_done_not_the_planner(self):
        text = m.summary(self.ROWS)
        self.assertIn("| off | 2 | 1 | 1 | 40 | 14 | 0 | 0 | 0 |", text)
        # auto: the planner said done twice, the phone once.
        self.assertIn("| auto | 2 | 1 | 2 | 20 | 2 | 2 | 4 | 2 |", text)
        self.assertIn("| a | Do a | adb | done 40 s | done 20 s |", text)
        self.assertIn("| b | Do b | screen | NOT done 90 s, planner: stopped | NOT done 30 s |", text)
        self.assertIn("- c (off): the check gave no answer on this phone", text)
        self.assertIn("- b (off): the planner asked 1 question(s)", text)
        self.assertIn("- b (auto): the phone was touched or stopped during the run", text)

    def test_the_tables_can_be_printed_again_from_the_saved_rows(self):
        with tempfile.TemporaryDirectory() as folder:
            with open(os.path.join(folder, "results.jsonl"), "w", encoding="utf-8") as f:
                for row in self.ROWS:
                    f.write(json.dumps(row) + "\n")
            self.assertEqual(m.summary(self.ROWS), m.summary(m.read_rows(folder)))


class AnsweringPhone(FakePhone):
    """The simulated phone, which also answers `resume` as the app does."""

    async def on_message(self, msg: dict) -> None:
        if msg.get("type") == "resume":
            await self.send({"v": 1, "type": "resumed", "t_ns": 0})
        else:
            await super().on_message(msg)


NETWORK = {"id": "net", "say": "show me the network settings", "reset": ["settings put system x 1"],
           "check": {"screen": {"pkg": "settings", "all": ["^airplane mode"]}}}
STEP = "Open Network & internet"


@unittest.skipUnless(HAVE_WS, "needs the websockets package")
class MeasurementTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        from test_brain_bridge import StandInBrain  # noqa: PLC0415

        self.StandInBrain = StandInBrain
        self.kept = (m.QUIET, m.AFTER_ACT, m.RESUME_WAIT, m.RESET_WAIT, m.CHECK_WAIT, m.POLL)
        m.QUIET, m.AFTER_ACT, m.RESUME_WAIT, m.RESET_WAIT, m.CHECK_WAIT, m.POLL = 0.03, 0.05, 0.5, 0.2, 0.3, 0.02
        self.folder = tempfile.TemporaryDirectory()
        self.servers, self.jobs, self.said = [], [], []

    async def asyncTearDown(self):
        m.QUIET, m.AFTER_ACT, m.RESUME_WAIT, m.RESET_WAIT, m.CHECK_WAIT, m.POLL = self.kept
        for job in self.jobs:
            job.cancel()
        for server in self.servers:
            server.close()
        self.folder.cleanup()

    async def run_it(self, brain, phone, tasks, adb=None, **over):
        """A stand-in planner, tools/measure.py and a phone, all on this computer. Returns the rows."""
        brain_server = await websockets.serve(brain.handler, "127.0.0.1", 0)
        self.servers.append(brain_server)
        tasks_path = os.path.join(self.folder.name, "tasks.json")
        with open(tasks_path, "w", encoding="utf-8") as f:
            json.dump({"before_each": ["am force-stop com.android.settings"], "restore": [], "tasks": tasks}, f)
        out = os.path.join(self.folder.name, "out")
        args = m.parser().parse_args([
            "--host", "127.0.0.1", "--port", "0", "--tasks", tasks_path, "--out", out, "--connect-seconds", "10",
            "--brain", f"ws://127.0.0.1:{brain_server.sockets[0].getsockname()[1]}/v1/session",
        ])
        for k, v in over.items():
            setattr(args, k, v)
        self.adb = adb or PretendAdb()
        ready = asyncio.get_running_loop().create_future()
        job = asyncio.create_task(m.measure(args, self.adb, self.said.append, ready))
        self.jobs.append(job)
        port = await asyncio.wait_for(ready, 5)
        self.jobs.append(asyncio.create_task(phone.run(f"ws://127.0.0.1:{port}")))
        code = await asyncio.wait_for(job, 60)
        self.assertEqual(0, code)
        self.out = out
        return m.read_rows(out)

    async def test_one_task_is_run_three_ways_and_the_phone_is_asked_each_time(self):
        brain = self.StandInBrain(['open "Settings"', f'do "{STEP}"'])
        phone = AnsweringPhone()
        phone.executor = {STEP: [{"tap": "e12"}]}
        rows = await self.run_it(brain, phone, [NETWORK])
        self.assertEqual(["off", "model", "auto"], [r["way"] for r in rows])
        off, model, auto = rows
        # off: the planner is not offered steps, so its `do` line is turned away and the page never comes up.
        self.assertEqual(("stopped", False, 0), (off["ended"], off["done"], off["steps"]))
        self.assertEqual([{"line": f'do "{STEP}"', "ok": False, "error": "bad_command: this phone has no model for steps"}], off["do"])
        for row in (model, auto):
            self.assertEqual(("done", True, 1, ["done"]), (row["ended"], row["done"], row["steps"], row["step_ends"]))
            self.assertEqual([{"line": f'do "{STEP}"', "ok": True, "error": ""}], row["do"])
            self.assertEqual(2, row["planner_lines"])
            self.assertEqual(1, row["planner_actions"])  # open_app
            self.assertGreater(row["seconds"], 0)
        # model: the bridge tells the phone that every step is the model's; auto leaves it to the phone.
        modes = [s.get("mode") for s in phone.subgoals]
        self.assertEqual(["model", None], modes)
        # Every run began from the home screen with Settings closed and the task's reset.
        self.assertEqual(3, self.adb.calls.count("am force-stop com.android.settings") - 1)  # once more at the end
        self.assertEqual(3, self.adb.calls.count("settings put system x 1"))
        self.assertEqual(3, sum(1 for a in phone.acts if a == {"key": "home"}) - 1)
        # The results are on disk: rows, tables, and the bridge's log of each run.
        self.assertEqual(sorted(["net-off-1.jsonl", "net-model-1.jsonl", "net-auto-1.jsonl"]), sorted(os.listdir(os.path.join(self.out, "logs"))))
        with open(os.path.join(self.out, "results.md"), encoding="utf-8") as f:
            table = f.read()
        self.assertIn("| net | show me the network settings | screen | NOT done", table)
        self.assertIn("| auto | 1 | 1 | 1 |", table)

    async def test_the_page_is_judged_from_a_fresh_look_at_the_screen(self):
        # A phone whose changes do not build on what this script has: its copy of the screen is
        # then old. The check must not be made on that copy.
        class Skipping(AnsweringPhone):
            async def send(self, msg):
                if msg.get("type") == "state" and not self.asked_for_it:
                    msg = {"v": 1, "type": "diff", "seq": msg["seq"], "base": msg["seq"] - 7, "stable": True, "loading": False, "add": [], "rm": [], "chg": []}
                self.asked_for_it = False
                await super().send(msg)

            async def on_message(self, msg):
                self.asked_for_it = msg.get("type") == "get_state"
                await super().on_message(msg)

        brain = self.StandInBrain(['open "Settings"', "press #2"])
        phone = Skipping()
        phone.asked_for_it = True
        rows = await self.run_it(brain, phone, [NETWORK], ways="off")
        self.assertEqual(("done", True), (rows[0]["ended"], rows[0]["done"]))

    async def test_what_the_phone_refused_is_kept_with_the_run(self):
        brain = self.StandInBrain(['open "Nothing"'])
        phone = AnsweringPhone()
        rows = await self.run_it(brain, phone, [NETWORK], ways="off")
        self.assertEqual(("stopped", False, [{"err": "bad_action"}]), (rows[0]["ended"], rows[0]["done"], rows[0]["refused"]))

    async def test_a_phone_without_its_own_model_is_measured_one_way(self):
        brain = self.StandInBrain(['open "Settings"', "press #2"])
        phone = AnsweringPhone()  # executor None: its hello has no `executor`
        rows = await self.run_it(brain, phone, [NETWORK])
        self.assertEqual(["off"], [r["way"] for r in rows])
        self.assertEqual(("done", True), (rows[0]["ended"], rows[0]["done"]))
        self.assertTrue(any("only the way `off`" in line for line in self.said))

    async def test_a_task_that_is_done_before_it_starts_is_not_run(self):
        already = {"id": "home", "say": "go home", "check": {"screen": {"pkg": "launcher", "all": ["^settings$"]}}}
        brain = self.StandInBrain(["press home"])
        phone = AnsweringPhone()
        rows = await self.run_it(brain, phone, [already], ways="off")
        self.assertEqual(("not_run", "the task was already done after the reset"), (rows[0]["ended"], rows[0]["why"]))
        self.assertEqual([], brain.of("input.text.append"))

    async def test_a_run_that_takes_too_long_is_ended_and_the_step_taken_back(self):
        brain = self.StandInBrain([f'do "{STEP}"'])
        phone = AnsweringPhone()
        phone.executor = {STEP: "hang"}
        rows = await self.run_it(brain, phone, [NETWORK], ways="auto", task_seconds=1.0)
        self.assertEqual(("timeout", False), (rows[0]["ended"], rows[0]["done"]))
        self.assertIn("", phone.cancelled)  # subgoal_cancel without a name: whichever step is in work

    async def test_ways_take_turns_at_going_first(self):
        brain = self.StandInBrain(['open "Settings"', f'do "{STEP}"'])
        phone = AnsweringPhone()
        phone.executor = {STEP: [{"tap": "e12"}]}
        second = dict(NETWORK, id="net2")
        rows = await self.run_it(brain, phone, [NETWORK, second])
        self.assertEqual([("net", "off"), ("net", "model"), ("net", "auto"), ("net2", "model"), ("net2", "auto"), ("net2", "off")],
                         [(r["task"], r["way"]) for r in rows])

    async def test_a_planner_that_is_not_running_stops_the_measurement_with_the_reason(self):
        phone = AnsweringPhone()
        tasks_path = os.path.join(self.folder.name, "tasks.json")
        with open(tasks_path, "w", encoding="utf-8") as f:
            json.dump({"tasks": [NETWORK]}, f)
        args = m.parser().parse_args(["--host", "127.0.0.1", "--port", "0", "--tasks", tasks_path, "--out", os.path.join(self.folder.name, "o"),
                                      "--brain", "ws://127.0.0.1:9/v1/session", "--ways", "off"])
        ready = asyncio.get_running_loop().create_future()
        job = asyncio.create_task(m.measure(args, PretendAdb(), self.said.append, ready))
        self.jobs.append(job)
        self.jobs.append(asyncio.create_task(phone.run(f"ws://127.0.0.1:{await asyncio.wait_for(ready, 5)}")))
        with self.assertRaises(m.Stop) as raised:
            await asyncio.wait_for(job, 30)
        self.assertIn("no brain at", str(raised.exception))


@unittest.skipUnless(HAVE_WS and HAVE_BRAIN, "needs the brain of brain/setup.sh in this Python")
class RealBrainMeasurementTest(MeasurementTest):
    """The same, with the brain itself as the planner and its scripted offline model: no key, no network."""

    async def asyncSetUp(self):
        await super().asyncSetUp()
        self.proc = None

    async def asyncTearDown(self):
        await super().asyncTearDown()
        if self.proc:
            self.proc.terminate()
            self.proc.wait(10)

    async def brain(self, script: str) -> str:
        import socket  # noqa: PLC0415
        import subprocess  # noqa: PLC0415

        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        path = os.path.join(self.folder.name, "script.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(script)
        env = {k: v for k, v in os.environ.items() if not k.endswith("_API_KEY")}  # nothing here may reach a hosted model
        env.update(HOME=self.folder.name, FREEFALL_FAKE_SCRIPT_FILE=path)
        self.proc = subprocess.Popen(
            [sys.executable, "-m", "freefall", "serve", "--provider", "fake:scripted", "--decider", "local", "--port", str(port)],
            env=env, cwd=self.folder.name, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        for _ in range(300):
            try:
                _, writer = await asyncio.open_connection("127.0.0.1", port)
                writer.close()
                return f"ws://127.0.0.1:{port}/v1/session"
            except OSError:
                await asyncio.sleep(0.1)
        self.fail("the brain did not start")

    async def run_it(self, brain, phone, tasks, adb=None, **over):  # brain: the session address here
        tasks_path = os.path.join(self.folder.name, "tasks.json")
        with open(tasks_path, "w", encoding="utf-8") as f:
            json.dump({"tasks": tasks}, f)
        self.out = os.path.join(self.folder.name, "out")
        args = m.parser().parse_args(["--host", "127.0.0.1", "--port", "0", "--tasks", tasks_path, "--out", self.out, "--brain", brain])
        for k, v in over.items():
            setattr(args, k, v)
        ready = asyncio.get_running_loop().create_future()
        job = asyncio.create_task(m.measure(args, adb or PretendAdb(), self.said.append, ready))
        self.jobs.append(job)
        self.jobs.append(asyncio.create_task(phone.run(f"ws://127.0.0.1:{await asyncio.wait_for(ready, 5)}")))
        self.assertEqual(0, await asyncio.wait_for(job, 120))
        return m.read_rows(self.out)

    async def test_one_task_is_run_three_ways_and_the_phone_is_asked_each_time(self):
        url = await self.brain(f'open "Settings"\n---\ndo "{STEP}"\n---\ndone "The network settings are open"\n')
        phone = AnsweringPhone()
        phone.executor = {STEP: [{"tap": "e12"}]}
        rows = await self.run_it(url, phone, [NETWORK])
        off, model, auto = rows
        self.assertEqual(["off", "model", "auto"], [r["way"] for r in rows])
        # Without steps the brain is not offered `do`: it takes the line for talk and then says it is done.
        # The planner's word is "done" all three times; the phone agrees twice.
        self.assertEqual(["done", "done", "done"], [r["ended"] for r in rows])
        self.assertEqual([False, True, True], [r["done"] for r in rows])
        self.assertEqual([0, 1, 1], [r["steps"] for r in rows])
        with open(os.path.join(self.out, "results.md"), encoding="utf-8") as f:
            table = f.read()
        self.assertIn("| off | 1 | 0 | 1 |", table)
        self.assertIn("| auto | 1 | 1 | 1 |", table)

    # The other cases are about this script, not about the planner: once, above, is enough.
    test_a_phone_without_its_own_model_is_measured_one_way = None
    test_what_the_phone_refused_is_kept_with_the_run = None
    test_the_page_is_judged_from_a_fresh_look_at_the_screen = None
    test_a_task_that_is_done_before_it_starts_is_not_run = None
    test_a_run_that_takes_too_long_is_ended_and_the_step_taken_back = None
    test_ways_take_turns_at_going_first = None
    test_a_planner_that_is_not_running_stops_the_measurement_with_the_reason = None


if __name__ == "__main__":
    unittest.main()
