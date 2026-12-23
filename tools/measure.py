#!/usr/bin/env python3
"""Runs a list of requests on the phone, each one three ways, and says how many were done.

docs/14-measuring.md has the whole of it. In short:

  brain/.venv/bin/freefall serve --provider <vendor:model> --decider local      (your planner, your key)
  brain/.venv/bin/python tools/measure.py --token <the app's token>

The app dials this script exactly as it dials tools/brain_bridge.py (ws://<computer>:8766 in the
app's developer settings). For every task in tools/measure_tasks.json and every way it

  1. puts the phone into the state before the task, with `adb shell`,
  2. makes sure the task is not done yet,
  3. sends the request through the bridge (the real one, in this process) and waits for the
     planner to end it,
  4. looks at the phone to see whether it was done: an `adb shell` command, or for a page the
     last screen the app reported.

The three ways are the bridge's `--steps`:

  off     the planner makes every tap itself
  model   the planner may hand small steps to the phone's model, which decides every one
  auto    the same, and the phone's own code carries out a step that names its thing

Results go to a folder (measure-out/<time>/): results.jsonl with one line per run, results.md
with the tables, and the bridge's log of every run. Nothing is sent anywhere else.

  python tools/measure.py --check-tasks          tries every task's commands on the phone, no planner
  python tools/measure.py --report <folder>      prints the tables of an earlier run again

It changes settings on the phone to set tasks up (dark theme, Bluetooth, location, auto-rotate,
screen timeout, adaptive brightness, Do Not Disturb, font size, touch sounds) and puts them back
as they were when it ends. Needs `adb` and the 'websockets' package.
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import statistics
import subprocess
import sys
import time
from typing import Any, Callable

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import brain_bridge as bridge  # noqa: E402
from controller import Screen  # noqa: E402

V = 1
WAYS = ("off", "model", "auto")
DEFAULT_TASKS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "measure_tasks.json")
TASK_SECONDS = 300.0

# Waits. Module values so that the tests need not wait as long as a phone does.
QUIET = 0.7  # the screen counts as settled when nothing new came for this long
AFTER_ACT = 1.2  # how long after an action's answer its screen may still be on the way
RESUME_WAIT = 2.5  # how long the app gets to answer `resume`
RESET_WAIT = 8.0  # how long a reset may take to show (Bluetooth takes a moment to switch)
CHECK_WAIT = 5.0  # how long the result of a task may take to show
POLL = 0.5
RECONNECT_WAIT = 90.0


class Stop(Exception):
    """The measurement cannot go on; the text says why."""


# --------------------------------------------------------------------------- the phone, by adb


class Adb:
    """`adb shell`, one command at a time."""

    def __init__(self, serial: str | None = None, exe: str = "adb") -> None:
        self.base = [exe] + (["-s", serial] if serial else [])

    def shell(self, command: str, timeout: float = 30) -> tuple[int, str]:
        try:
            p = subprocess.run(self.base + ["shell", command], capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired) as e:
            return 1, f"{type(e).__name__}: {e}"
        return p.returncode, (p.stdout + p.stderr).strip()


# --------------------------------------------------------------------------- tasks


def load_tasks(path: str) -> dict:
    """The task file, checked: a mistake in it should show before the first run, not in run 40."""
    with open(path, encoding="utf-8") as f:
        spec = json.load(f)
    tasks = spec.get("tasks")
    if not isinstance(tasks, list) or not tasks:
        raise Stop(f"{path} has no tasks")
    seen: set[str] = set()
    for t in tasks:
        tid = t.get("id")
        if not isinstance(tid, str) or not re.fullmatch(r"[a-z0-9][a-z0-9-]*", tid):
            raise Stop(f"{path}: a task's id has to be lower-case letters, digits and hyphens, not {tid!r}")
        if tid in seen:
            raise Stop(f"{path}: two tasks are called {tid}")
        seen.add(tid)
        if not isinstance(t.get("say"), str) or not t["say"].strip():
            raise Stop(f"{path}: task {tid} has no request (say)")
        check = t.get("check") or {}
        if "adb" in check:
            if not isinstance(check.get("want"), str):
                raise Stop(f"{path}: task {tid}: an adb check needs `want`, a pattern for the command's output")
            re.compile(check["want"])
        elif isinstance(check.get("screen"), dict) and check["screen"].get("all"):
            for rx in [check["screen"].get("pkg") or ""] + list(check["screen"]["all"]):
                re.compile(rx)
        else:
            raise Stop(f"{path}: task {tid} has no check (adb + want, or screen with all)")
        for key in ("reset", "solve"):
            if not all(isinstance(c, str) for c in t.get(key) or []):
                raise Stop(f"{path}: task {tid}: {key} is a list of adb shell commands")
    return spec


def adb_says(adb: Any, check: dict) -> bool | None:
    """Whether the phone is in the state the task asks for. None: the command gave no answer."""
    code, out = adb.shell(check["adb"])
    out = out.strip()
    if code != 0 or not out:
        return None
    return re.search(check["want"], out, re.I | re.M) is not None


def screen_says(screen: Screen, check: dict) -> bool:
    """Whether the screen the app reported last is the page the task asks for.

    Every pattern of `all` has to fit the beginning of some element's text or description, and
    the app in front has to fit `pkg`. This is a weaker check than a setting read with adb: it
    says that the screen looks like the page, by words that are on the page and not on the
    list that leads to it.
    """
    if check.get("pkg") and not re.search(check["pkg"], str(screen.meta.get("pkg") or ""), re.I):
        return False
    labels = [v for n in screen.nodes.values() for v in (n.get("t"), n.get("d")) if isinstance(v, str) and v]
    return all(any(re.search(rx, label, re.I) for label in labels) for rx in check["all"])


def save_settings(adb: Any, spec: dict) -> list[str]:
    """The commands that put back what the tasks change, read from the phone as it is now."""
    back: list[str] = []
    for item in spec.get("restore") or []:
        code, out = adb.shell(item["get"])
        m = re.search(item["match"], out.strip(), re.M) if code == 0 else None
        if m is None:
            if item.get("else"):
                back.append(item["else"])
            continue
        value = m.group(1)
        if "map" in item:
            if value in item["map"]:
                back.append(item["map"][value])
        elif "put" in item:
            back.append(item["put"].replace("{}", value))
    return back


def run_all(adb: Any, commands: list[str]) -> list[str]:
    """Runs the commands; returns what went wrong, one line per failed command."""
    wrong = []
    for command in commands:
        code, out = adb.shell(command)
        if code != 0:
            wrong.append(f"`{command}`: {out[:120] or 'failed'}")
    return wrong


def poll_adb(adb: Any, check: dict, want: bool, seconds: float) -> bool | None:
    deadline = time.monotonic() + seconds
    while True:
        got = adb_says(adb, check)
        if got is want or time.monotonic() >= deadline:
            return got
        time.sleep(POLL)


def check_tasks(adb: Any, spec: dict, out: Callable[[str], None] = print) -> int:
    """Tries every task's own commands on the phone, with no planner and no app.

    For a task that is checked with adb: reset, the check must say "not done"; the task's
    `solve` commands (the same change made by adb), the check must say "done". A task that
    fails here cannot be measured on this phone as it is written. Returns how many failed.
    """
    back = save_settings(adb, spec)
    ok = failed = skipped = 0
    try:
        for t in spec["tasks"]:
            check = t["check"]
            if "adb" not in check:
                out(f"  {t['id']:<18} checked from the screen the app reports: not tried here")
                skipped += 1
                continue
            wrong = run_all(adb, list(t.get("reset") or []))
            before = poll_adb(adb, check, False, RESET_WAIT)
            if wrong or before is not False:
                failed += 1
                out(f"  {t['id']:<18} FAILED: after the reset the check says {_word(before)}" + (f" ({'; '.join(wrong)})" if wrong else ""))
                continue
            if not t.get("solve"):
                out(f"  {t['id']:<18} reset and check work; it has no `solve`, so the other half was not tried")
                ok += 1
                continue
            wrong = run_all(adb, list(t["solve"]))
            after = poll_adb(adb, check, True, RESET_WAIT)
            if wrong or after is not True:
                failed += 1
                out(f"  {t['id']:<18} FAILED: after the change by adb the check says {_word(after)}" + (f" ({'; '.join(wrong)})" if wrong else ""))
            else:
                ok += 1
                out(f"  {t['id']:<18} ok")
    finally:
        wrong = run_all(adb, back)
        if wrong:
            out("  could not put back: " + "; ".join(wrong))
    out(f"{ok} task(s) ok, {failed} failed, {skipped} not tried (of {len(spec['tasks'])})")
    return failed


def _word(v: bool | None) -> str:
    return {True: "done", False: "not done", None: "nothing (the command gave no answer)"}[v]


# --------------------------------------------------------------------------- the app's connection


class Phone:
    """The app, connected: every message it sent, a copy of its screen, and what is sent to it."""

    def __init__(self, ws: Any, hello: dict) -> None:
        self.ws = ws
        self.hello = hello
        self.screen = Screen()
        self.msgs: list[tuple[float, dict]] = []
        self.pulse = asyncio.Event()
        self.proxy: AppProxy | None = None
        self.halted = ""  # "paused" or "stopped" after the app said so, "" when it runs
        self.closed = False
        self.aids = 0
        self.screen_at = 0.0
        self.acted_at = 0.0

    async def pump(self) -> None:
        try:
            async for raw in self.ws:
                try:
                    msg = json.loads(raw)
                except (json.JSONDecodeError, UnicodeDecodeError):
                    continue
                if not isinstance(msg, dict):
                    continue
                t = msg.get("type")
                if t in ("state", "diff"):
                    if not self.screen.apply(msg):
                        # This copy missed the screen the change builds on. (A run's bridge keeps a
                        # copy of its own and asks for itself; two answers do no harm.)
                        await self.send({"v": V, "type": "get_state"})
                    self.screen_at = time.monotonic()
                elif t in ("paused", "stopped"):
                    self.halted = str(t)
                elif t == "resumed":
                    self.halted = ""
                self.msgs.append((time.monotonic(), msg))
                self.pulse.set()
                if self.proxy is not None:
                    self.proxy.feed(raw if isinstance(raw, str) else raw.decode("utf-8", "replace"), msg)
        finally:
            self.closed = True
            if self.proxy is not None:
                self.proxy.end()
            self.pulse.set()

    async def send(self, msg: dict) -> bool:
        try:
            await self.ws.send(json.dumps(msg, separators=(",", ":"), ensure_ascii=False))
            return True
        except Exception:  # noqa: BLE001 - the socket is gone
            return False

    async def wait(self, pred: Callable[[dict], bool], since: int, timeout: float) -> dict | None:
        deadline = time.monotonic() + timeout
        i = since
        while True:
            while i < len(self.msgs):
                m = self.msgs[i][1]
                i += 1
                if pred(m):
                    return m
            left = deadline - time.monotonic()
            if left <= 0 or self.closed:
                return None
            self.pulse.clear()
            try:
                await asyncio.wait_for(self.pulse.wait(), min(left, 0.5))
            except asyncio.TimeoutError:
                pass

    async def act(self, *actions: dict, timeout: float = 15) -> bool:
        """One batch of actions of this script's own (the home key between runs)."""
        self.aids += 1
        aid = f"m{self.aids}"
        since = len(self.msgs)
        if not await self.send({"v": V, "type": "act", "aid": aid, "actions": list(actions)}):
            return False
        last = await self.wait(
            lambda m: m.get("type") == "action_result" and m.get("aid") == aid and (not m.get("ok") or m.get("i") == len(actions) - 1),
            since, timeout,
        )
        self.acted_at = time.monotonic()
        return bool(last and last.get("ok"))

    async def look(self, timeout: float = 4.0) -> None:
        """Asks for the whole screen once, so that what is checked is what the phone shows now."""
        since = len(self.msgs)
        if await self.send({"v": V, "type": "get_state"}):
            await self.wait(lambda m: m.get("type") == "state", since, timeout)

    async def settle(self, timeout: float = 6.0) -> None:
        """Waits until the screen is stable, nothing new came for QUIET, and the last action's screen is in."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and not self.closed:
            now = time.monotonic()
            fresh = self.screen_at >= self.acted_at or now - self.acted_at >= AFTER_ACT
            if self.screen.meta.get("stable") and now - self.screen_at >= QUIET and fresh:
                return
            await asyncio.sleep(min(0.1, QUIET))

    async def ensure_running(self, timeout: float = 20) -> bool:
        """Sends `resume` until the app says it runs. False when it stays paused or is stopped."""
        deadline = time.monotonic() + timeout
        while not self.closed:
            since = len(self.msgs)
            if not await self.send({"v": V, "type": "resume"}):
                return False
            m = await self.wait(lambda m: m.get("type") in ("resumed", "paused", "stopped"), since, RESUME_WAIT)
            if m is None:
                return self.halted == ""  # no word on it: go by what the app said last
            if m["type"] == "resumed":
                return True
            if m["type"] == "stopped" or time.monotonic() >= deadline:
                return False
            await asyncio.sleep(0.8)
        return False


class AppProxy:
    """What brain_bridge.serve_app gets in the place of the app's socket, for one run.

    The app stays connected to this script through all runs; every run gets a bridge of its
    own, which sees the app's hello first and then every message both ways, unchanged. On the
    way through, the messages that say how the run went are counted.
    """

    def __init__(self, phone: Phone) -> None:
        self.phone = phone
        self.inbox: asyncio.Queue = asyncio.Queue()
        # The token was checked when the app connected; the bridge of a run needs none.
        self.inbox.put_nowait(json.dumps({k: v for k, v in phone.hello.items() if k != "token"}))
        self.acts = 0  # actions the planner sent itself
        self.subgoals = 0  # steps it handed to the phone
        self.asks = 0  # questions it put to the user
        self.by_rule = 0  # decisions of the phone's own code
        self.by_model = 0  # decisions of the phone's model
        self.step_ends: list[str] = []
        self.touched = False  # the user touched the phone or pressed stop
        self.refused: list[dict] = []  # actions the phone did not carry out, with its reason
        self.said: list[str] = []
        phone.proxy = self

    def feed(self, raw: str, msg: dict) -> None:
        t = msg.get("type")
        if t == "exec_step":
            if msg.get("by") == "rule":
                self.by_rule += 1
            else:
                self.by_model += 1
        elif t == "exec_end":
            self.step_ends.append(str(msg.get("result")))
        elif t == "stopped" or (t == "paused" and msg.get("by") == "user"):
            self.touched = True
        elif t == "action_result" and msg.get("ok") is False and len(self.refused) < 10:
            entry = {"err": str(msg.get("err"))}
            if msg.get("candidates") is not None:
                entry["candidates"] = msg["candidates"]
            self.refused.append(entry)
        self.inbox.put_nowait(raw)

    def end(self) -> None:
        self.inbox.put_nowait(None)
        if self.phone.proxy is self:
            self.phone.proxy = None

    async def recv(self) -> str:
        item = await self.inbox.get()
        if item is None:
            raise ConnectionError("the app's connection ended")
        return item

    def __aiter__(self) -> "AppProxy":
        return self

    async def __anext__(self) -> str:
        item = await self.inbox.get()
        if item is None:
            raise StopAsyncIteration
        return item

    async def send(self, raw: str) -> None:
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError:
            msg = {}
        t = msg.get("type")
        if t == "act":
            self.acts += len(msg.get("actions") or [])
        elif t == "subgoal":
            self.subgoals += 1
        elif t == "ask":
            self.asks += 1
        elif t == "say":
            self.said.append(str(msg.get("text") or ""))
        await self.phone.ws.send(raw)

    async def close(self, *_a: Any) -> None:
        self.end()


class Station:
    """Where the app dials in. Holds the app that is connected now."""

    def __init__(self, token: str | None, out: Callable[[str], None]) -> None:
        self.token, self.out = token, out
        self.phone: Phone | None = None
        self.arrived = asyncio.Event()

    async def handler(self, ws: Any, _path: Any = None) -> None:
        try:
            hello = json.loads(await asyncio.wait_for(ws.recv(), 10))
        except Exception:  # noqa: BLE001 - nothing, or not JSON
            return
        if not isinstance(hello, dict) or hello.get("type") != "hello" or hello.get("v") != V:
            return
        if self.token and hello.get("token") != self.token:
            self.out("refused a connection: wrong token")
            return
        phone = Phone(ws, hello)
        self.phone = phone
        self.arrived.set()
        self.out(f"app connected: {hello.get('device')} {hello.get('w')}x{hello.get('h')}" + (", runs its own model" if hello.get("executor") is True else ", no on-device model"))
        await phone.pump()
        if self.phone is phone:
            self.arrived.clear()

    async def get(self, timeout: float) -> Phone:
        """The connected app; waits for it to dial in (again) when it is not there."""
        if self.phone is None or self.phone.closed:
            try:
                await asyncio.wait_for(self._fresh(), timeout)
            except asyncio.TimeoutError:
                raise Stop(f"the app did not connect within {timeout:.0f} s. Is ws://<this computer>:<port> set in its developer settings, and Freefall switched on?") from None
        assert self.phone is not None
        return self.phone

    async def _fresh(self) -> None:
        while self.phone is None or self.phone.closed:
            self.arrived.clear()
            await self.arrived.wait()


# --------------------------------------------------------------------------- one run


async def is_done(phone: Phone, adb: Any, task: dict, want: bool, seconds: float) -> bool | None:
    """Reads the task's check until it says [want] or the time is over; the last reading."""
    check = task["check"]
    deadline = time.monotonic() + seconds
    while True:
        if "adb" in check:
            got: bool | None = await asyncio.to_thread(adb_says, adb, check)
        else:
            got = screen_says(phone.screen, check["screen"])
        if got is want or time.monotonic() >= deadline:
            return got
        await asyncio.sleep(POLL)


def planner_lines(log_path: str) -> tuple[int, list[dict]]:
    """From the bridge's log of a run: how many lines the planner wrote, and its `do` steps with how each ended."""
    lines: dict[str, str] = {}
    steps: list[dict] = []
    try:
        with open(log_path, encoding="utf-8") as f:
            for raw in f:
                entry = json.loads(raw)
                m = entry.get("msg") or {}
                if entry.get("dir") == "from_brain" and m.get("type") == "computer.commands":
                    for item in (m.get("data") or {}).get("cmds") or []:
                        lines[str(item.get("cmd_id"))] = str(item.get("line"))
                elif entry.get("dir") == "to_brain" and m.get("type") == "computer.command.results":
                    for r in (m.get("data") or {}).get("results") or []:
                        line = lines.get(str(r.get("cmd_id")), "")
                        if line.startswith("do "):
                            steps.append({"line": line[:200], "ok": r.get("ok") is True, "error": str(r.get("error") or "")[:200]})
    except (OSError, json.JSONDecodeError):
        pass
    return len(lines), steps


def bridge_args(args: argparse.Namespace, way: str, text: str, log_path: str) -> argparse.Namespace:
    b = bridge.parser().parse_args([])
    b.token = None
    b.brain = args.brain
    b.steps = way
    b.step_seconds = args.step_seconds
    b.text = text
    b.log = log_path
    return b


async def run_one(phone: Phone, adb: Any, spec: dict, task: dict, way: str, args: argparse.Namespace, log_path: str) -> dict:
    """One task, one way: set up, ask, wait, check. Returns the row for results.jsonl."""
    row: dict[str, Any] = {
        "task": task["id"], "say": task["say"], "way": way, "checked_by": "adb" if "adb" in task["check"] else "screen",
        "ended": "not_run", "done": None, "seconds": None,
    }
    # 1. The state before the task.
    wrong = await asyncio.to_thread(run_all, adb, list(spec.get("before_each") or []) + list(task.get("reset") or []))
    if wrong:
        row["why"] = "a reset command failed: " + "; ".join(wrong)
        return row
    if not await phone.ensure_running():
        row["why"] = "the agent is paused or stopped on the phone (press Start on its bar, and leave the phone alone during a run)"
        return row
    await phone.act({"key": "home"})
    await phone.settle()
    await phone.look()
    before = await is_done(phone, adb, task, False, RESET_WAIT)
    if before is not False:
        row["why"] = "the task was already done after the reset" if before else "the check gave no answer on this phone"
        return row

    # 2. The request, through a bridge of its own.
    proxy = AppProxy(phone)
    said: list[str] = []
    started = time.monotonic()
    job = asyncio.create_task(bridge.serve_app(proxy, bridge_args(args, way, task["say"], log_path), out=said.append))
    try:
        ended = await asyncio.wait_for(job, args.task_seconds)
    except asyncio.TimeoutError:
        ended = "timeout"
    seconds = time.monotonic() - started
    proxy.end()
    if any(line.startswith("no brain at") for line in said):
        raise Stop(next(line for line in said if line.startswith("no brain at")))
    if any("can't see the screen" in line for line in proxy.said):
        raise Stop("the app sends no screenshots: allow screen capture in Freefall (Developer > Screen capture), then start again")
    if ended == "timeout":
        await phone.send({"v": V, "type": "subgoal_cancel"})
    if ended is None:
        ended = "disconnected" if phone.closed else "no_answer"

    # 3. What the phone says.
    if not phone.closed:
        await phone.settle()
        await phone.look()
    done = await is_done(phone, adb, task, True, CHECK_WAIT)
    lines, steps = planner_lines(log_path)
    row.update(
        ended=ended, done=done, seconds=round(seconds, 1), planner_lines=lines, planner_actions=proxy.acts,
        steps=proxy.subgoals, step_ends=proxy.step_ends, do=steps, by_code=proxy.by_rule, by_model=proxy.by_model,
        questions=proxy.asks, touched=proxy.touched, refused=proxy.refused,
    )
    return row


# --------------------------------------------------------------------------- the tables


def _cell(row: dict | None) -> str:
    if row is None:
        return ""
    if row["ended"] == "not_run":
        return "not run"
    mark = {True: "done", False: "NOT done", None: "?"}[row.get("done")]
    extra = "" if row["ended"] == "done" else f", planner: {row['ended']}"
    return f"{mark} {row['seconds']:.0f} s{extra}"


def summary(rows: list[dict]) -> str:
    """The tables, as Markdown: one line per way, then one line per task."""
    ways = [w for w in WAYS if any(r["way"] == w for r in rows)]
    out = ["## By way", "",
           "| way | runs | done on the phone | planner said done | median seconds of the done ones | planner's own actions | steps handed over | decisions by the phone's code | by its model |",
           "|---|---|---|---|---|---|---|---|---|"]
    for w in ways:
        ran = [r for r in rows if r["way"] == w and r["ended"] != "not_run"]
        good = [r for r in ran if r.get("done") is True]
        median = f"{statistics.median(r['seconds'] for r in good):.0f}" if good else ""
        out.append(
            f"| {w} | {len(ran)} | {len(good)} | {sum(1 for r in ran if r['ended'] == 'done')} | {median} | "
            f"{sum(r.get('planner_actions') or 0 for r in ran)} | {sum(r.get('steps') or 0 for r in ran)} | "
            f"{sum(r.get('by_code') or 0 for r in ran)} | {sum(r.get('by_model') or 0 for r in ran)} |"
        )
    out += ["", "## By task", "", "| task | request | checked by | " + " | ".join(ways) + " |", "|---|---|---|" + "---|" * len(ways)]
    order: list[str] = []
    for r in rows:
        if r["task"] not in order:
            order.append(r["task"])
    for tid in order:
        mine = [r for r in rows if r["task"] == tid]
        cells = []
        for w in ways:
            runs = [r for r in mine if r["way"] == w]
            cells.append("; ".join(_cell(r) for r in runs))
        out.append(f"| {tid} | {mine[0]['say']} | {mine[0]['checked_by']} | " + " | ".join(cells) + " |")
    skipped = [r for r in rows if r["ended"] == "not_run"]
    if skipped:
        out += ["", "## Not run", ""] + [f"- {r['task']} ({r['way']}): {r.get('why', '')}" for r in skipped]
    odd = [r for r in rows if r.get("touched") or r.get("questions")]
    if odd:
        out += ["", "## Runs to read with care", ""]
        for r in odd:
            what = []
            if r.get("touched"):
                what.append("the phone was touched or stopped during the run")
            if r.get("questions"):
                what.append(f"the planner asked {r['questions']} question(s), which nobody answers in a measurement")
            out.append(f"- {r['task']} ({r['way']}): " + "; ".join(what))
    out += ["",
            "\"Done on the phone\" is what the phone said after the run, not what the planner said. A task checked by `screen` is "
            "judged from the last screen the app reported, which is a weaker check than a setting read with adb. Seconds run from "
            "the request to the planner's end and include the planner's own thinking time."]
    return "\n".join(out) + "\n"


def read_rows(folder: str) -> list[dict]:
    with open(os.path.join(folder, "results.jsonl"), encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


# --------------------------------------------------------------------------- main


def pick_tasks(spec: dict, only: str | None) -> list[dict]:
    if not only:
        return list(spec["tasks"])
    wanted = [x.strip() for x in only.split(",") if x.strip()]
    by_id = {t["id"]: t for t in spec["tasks"]}
    missing = [x for x in wanted if x not in by_id]
    if missing:
        raise Stop("no such task: " + ", ".join(missing))
    return [by_id[x] for x in wanted]


async def measure(args: argparse.Namespace, adb: Any, out: Callable[[str], None] = print, ready: asyncio.Future | None = None) -> int:
    """Waits for the app, runs every task every way, writes the results. Returns the exit code."""
    ws = bridge._websockets()
    spec = load_tasks(args.tasks)
    tasks = pick_tasks(spec, args.only)
    ways = [w.strip() for w in args.ways.split(",") if w.strip()]
    if not ways or any(w not in WAYS for w in ways):
        raise Stop("--ways takes off, model and auto, with commas between them")
    os.makedirs(os.path.join(args.out, "logs"), exist_ok=True)
    results_path = os.path.join(args.out, "results.jsonl")
    station = Station(args.token, out)
    rows: list[dict] = []
    back: list[str] = []
    async with ws.serve(station.handler, args.host, args.port, max_size=None) as server:
        port = server.sockets[0].getsockname()[1]
        if ready is not None and not ready.done():
            ready.set_result(port)
        out(f"waiting for the app on ws://{args.host}:{port} (set this URL in the app); planner at {args.brain}")
        phone = await station.get(args.connect_seconds)
        if phone.hello.get("executor") is not True and any(w != "off" for w in ways):
            out("this phone runs no on-device model (its hello has no `executor`), so the planner cannot hand it steps: only the way `off` is measured")
            ways = ["off"]
        back = await asyncio.to_thread(save_settings, adb, spec)
        try:
            wrong = await asyncio.to_thread(run_all, adb, list(spec.get("setup") or []))
            if wrong:
                out("setup: " + "; ".join(wrong))
            total = len(tasks) * len(ways) * args.repeat
            n = 0
            for rep in range(args.repeat):
                for i, task in enumerate(tasks):
                    # Each way goes first equally often, so that none always meets the fresher phone.
                    for way in ways[i % len(ways):] + ways[:i % len(ways)]:
                        n += 1
                        phone = await station.get(RECONNECT_WAIT)
                        log_path = os.path.join(args.out, "logs", f"{task['id']}-{way}-{rep + 1}.jsonl")
                        try:
                            row = await run_one(phone, adb, spec, task, way, args, log_path)
                        except Stop:
                            if rows:
                                write_summary(args.out, rows, out)  # what there is so far
                            raise
                        row["rep"] = rep + 1
                        rows.append(row)
                        with open(results_path, "a", encoding="utf-8") as f:
                            f.write(json.dumps(row, ensure_ascii=False) + "\n")
                        if row["ended"] == "not_run":
                            out(f"[{n:>3}/{total}] {task['id']:<18} {way:<5} not run: {row.get('why')}")
                        else:
                            out(f"[{n:>3}/{total}] {task['id']:<18} {way:<5} {_cell(row)}  "
                                f"(planner: {row['planner_lines']} line(s), {row['steps']} step(s) handed over; phone: {row['by_code']} by code, {row['by_model']} by model)")
        finally:
            wrong = await asyncio.to_thread(run_all, adb, back + list(spec.get("before_each") or []))
            if wrong:
                out("could not put back: " + "; ".join(wrong))
            if station.phone is not None and not station.phone.closed:
                await station.phone.act({"key": "home"}, timeout=5)
    write_summary(args.out, rows, out)
    return 0


def write_summary(folder: str, rows: list[dict], out: Callable[[str], None]) -> None:
    text = summary(rows)
    with open(os.path.join(folder, "results.md"), "w", encoding="utf-8") as f:
        f.write(text)
    out("")
    out(text)
    out(f"results: {folder}")


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Measures requests on the phone three ways (docs/14-measuring.md)")
    p.add_argument("--host", default="0.0.0.0", help="where the app can reach this computer (default: every interface)")
    p.add_argument("--port", type=int, default=bridge.DEFAULT_PORT)
    p.add_argument("--token", help="refuse an app whose hello carries another token")
    p.add_argument("--brain", default=bridge.DEFAULT_BRAIN, help=f"the planner's session address (default {bridge.DEFAULT_BRAIN})")
    p.add_argument("--tasks", default=DEFAULT_TASKS, help="the task file (default: tools/measure_tasks.json)")
    p.add_argument("--only", help="only these tasks, by id, with commas between them")
    p.add_argument("--ways", default=",".join(WAYS), help="which of off, model and auto to run (default: all three)")
    p.add_argument("--repeat", type=int, default=1, help="how often every task is run each way (default 1)")
    p.add_argument("--task-seconds", type=float, default=TASK_SECONDS, help=f"how long one run may take (default {TASK_SECONDS:.0f})")
    p.add_argument("--step-seconds", type=float, default=bridge.STEP_SECONDS, help="how long the phone's model gets for one step (the bridge's --step-seconds)")
    p.add_argument("--connect-seconds", type=float, default=600, help="how long to wait for the app to dial in at the start")
    p.add_argument("--out", help="the folder for the results (default: measure-out/<time>)")
    p.add_argument("--serial", help="the phone's adb serial, when more than one device is attached")
    p.add_argument("--adb", default="adb", help="the adb program")
    p.add_argument("--check-tasks", action="store_true", help="try every task's commands on the phone with adb; no planner, no app")
    p.add_argument("--report", metavar="FOLDER", help="print the tables of an earlier run again")
    return p


def main(argv: list[str] | None = None) -> None:
    args = parser().parse_args(argv)
    try:
        if args.report:
            print(summary(read_rows(args.report)))
            return
        adb = Adb(args.serial, args.adb)
        code, out = adb.shell("echo ok")
        if code != 0 or "ok" not in out:
            raise Stop(f"adb reaches no phone ({out[:160] or 'no answer'}). Attach it, allow USB debugging, or name it with --serial")
        if args.check_tasks:
            sys.exit(1 if check_tasks(adb, load_tasks(args.tasks)) else 0)
        if not args.out:
            args.out = os.path.join("measure-out", time.strftime("%Y%m%d-%H%M%S"))
        sys.exit(asyncio.run(measure(args, adb)))
    except Stop as e:
        sys.exit(f"measure: {e}")
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
