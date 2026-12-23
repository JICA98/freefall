#!/usr/bin/env python3
"""On-device acceptance run for the Freefall harness app (docs/06, "On device / emulator").

Drives one emulator or phone through adb and through the app's own WebSocket protocol,
runs the checks of docs/06-acceptance-tests.md and the benchmark runs B1-B4 of
docs/05-benchmark.md, and writes what it saw to an output folder:

  summary.md            pass / fail / unverified for every check, with what was observed
  bench-summary.md      median and p90 per benchmark run (only numbers the device reported)
  bench.csv             logs/bench.csv pulled from the app
  controller.jsonl      every protocol message, both directions
  freefall-logcat.txt   the app's own log lines (debug builds mirror the timeline to logcat)
  *.png, frame.jpg      screenshots after each check, and the frame from get_frame

Needs Python 3.11+, the `websockets` package, adb on the PATH and a DEBUG build of the app
(it reads the app's storage with run-as and follows its logcat lines).

  python tools/device_test.py --apk app/build/outputs/apk/debug/app-debug.apk --out device-test-out

On an emulator the app reaches this script at ws://10.0.2.2:<port>; on a phone the script sets
up `adb reverse` and uses ws://127.0.0.1:<port>.

The script never makes up a result: a check it could not carry out is "unverified", and the
benchmark tables hold only rows the app sent.
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import gzip
import http.server
import json
import os
import re
import secrets
import subprocess
import sys
import threading
import time
import traceback
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Awaitable, Callable

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import controller as c  # noqa: E402  (tools/controller.py: Link, Screen, bench maths)

PKG = "dev.zenithblue.freefall"
SERVICE = f"{PKG}/{PKG}.a11y.FreefallA11yService"
SETTINGS_PKG = "com.android.settings"
TILE = "dev.zenithblue.freefall/dev.zenithblue.freefall.ui.FreefallTileService"
RECEIVER = "dev.zenithblue.freefall/dev.zenithblue.freefall.notify.SessionNotification\\$Receiver"
# Where the screenshots for docs/ui go; set in main_async.
SHOT_DIR: Path | None = None
V = c.V

PASS, FAIL, UNVERIFIED = "pass", "fail", "unverified"


def log(text: str) -> None:
    print(text, flush=True)


# --------------------------------------------------------------------------- adb


class Adb:
    """Thin wrapper around the adb command. Never raises: returns (exit code, output)."""

    def __init__(self, serial: str | None) -> None:
        self.base = ["adb"] + (["-s", serial] if serial else [])

    def run(self, *args: str, timeout: float = 60, data: bytes | None = None) -> tuple[int, str]:
        code, out = self.run_bytes(*args, timeout=timeout, data=data)
        return code, out.decode("utf-8", errors="replace")

    def run_bytes(self, *args: str, timeout: float = 60, data: bytes | None = None) -> tuple[int, bytes]:
        try:
            p = subprocess.run(self.base + list(args), capture_output=True, timeout=timeout, input=data)
            return p.returncode, p.stdout + p.stderr
        except subprocess.TimeoutExpired:
            return 124, b"adb timed out"
        except OSError as e:
            return 127, str(e).encode()

    def shell(self, command: str, timeout: float = 60) -> tuple[int, str]:
        return self.run("shell", command, timeout=timeout)

    async def ashell(self, command: str, timeout: float = 60) -> tuple[int, str]:
        return await asyncio.to_thread(self.shell, command, timeout)

    def prop(self, name: str) -> str:
        return self.shell(f"getprop {name}")[1].strip()

    def screenshot(self, path: Path) -> bool:
        code, png = self.run_bytes("exec-out", "screencap", "-p", timeout=30)
        if code != 0 or not png.startswith(b"\x89PNG"):
            return False
        path.write_bytes(png)
        return True


class Logcat:
    """Follows the app's own log lines (tag Freefall) in a background thread."""

    def __init__(self, adb: Adb) -> None:
        self.adb = adb
        self.lines: list[str] = []
        self.proc: subprocess.Popen | None = None

    def start(self) -> None:
        self.adb.run("logcat", "-c")
        self.proc = subprocess.Popen(
            self.adb.base + ["logcat", "-v", "epoch", "-s", "Freefall:I"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        )
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self) -> None:
        assert self.proc and self.proc.stdout
        for raw in self.proc.stdout:
            self.lines.append(raw.decode("utf-8", errors="replace").rstrip("\n"))

    def mark(self) -> int:
        return len(self.lines)

    def find(self, pattern: str, since: int = 0) -> re.Match | None:
        rx = re.compile(pattern)
        for line in self.lines[since:]:
            m = rx.search(line)
            if m:
                return m
        return None

    def find_last(self, pattern: str, since: int = 0) -> re.Match | None:
        rx = re.compile(pattern)
        for line in reversed(self.lines[since:]):
            m = rx.search(line)
            if m:
                return m
        return None

    async def wait(self, pattern: str, since: int, timeout: float) -> re.Match | None:
        deadline = time.monotonic() + timeout
        while True:
            m = self.find(pattern, since)
            if m or time.monotonic() >= deadline:
                return m
            await asyncio.sleep(0.05)

    def stop(self) -> None:
        if self.proc:
            self.proc.terminate()


# --------------------------------------------------------------------------- controller side


class Hub:
    """The controller end of the app's WebSocket: keeps every message and the screen copy."""

    def __init__(self, token: str, log_path: str) -> None:
        self.token = token
        self.log_path = log_path
        self.link: c.Link | None = None
        self.hello: dict | None = None
        self.msgs: list[tuple[float, dict]] = []
        self.pulse = asyncio.Event()
        self.ids = c.Ids()
        self.connections = 0
        self.get_state_sent = 0
        # When the last action that can change the screen was answered (see settle).
        self.acted_at = 0.0
        self.on_state: Callable[[], Awaitable[None]] | None = None
        # When set, every message of the app is also handed to this, as it came (check_bridge).
        self.tap: Callable[[str], Awaitable[None]] | None = None

    # -- connection

    async def handler(self, ws: Any, _path: Any = None) -> None:
        link = c.Link(ws, self.log_path)
        try:
            hello = await c._expect_hello(link, self.token)
            if hello is None:
                await ws.close(1008, "hello expected")
                return
            self.link = link
            self.hello = hello
            self.connections += 1
            self._record(hello)
            async for raw in ws:
                if self.tap is not None:
                    try:
                        await self.tap(raw)
                    except Exception:  # noqa: BLE001 - the listener went away; the run goes on
                        self.tap = None
                msg = link.receive(raw)
                if msg is None:
                    continue
                if msg.get("type") in ("state", "diff"):
                    if not link.screen.apply(msg):
                        self.get_state_sent += 1
                        await link.send({"v": V, "type": "get_state"})
                        continue
                    self._record(msg)
                    if self.on_state is not None:
                        await self.on_state()
                else:
                    self._record(msg)
        except Exception as e:  # noqa: BLE001 - a dropped socket must not end the run
            log(f"  (connection ended: {type(e).__name__})")
        finally:
            if self.link is link:
                self.link = None
            link.close()

    def _record(self, msg: dict) -> None:
        self.msgs.append((time.monotonic(), msg))
        self.pulse.set()

    async def wait_connected(self, timeout: float) -> bool:
        deadline = time.monotonic() + timeout
        while self.link is None and time.monotonic() < deadline:
            await asyncio.sleep(0.1)
        return self.link is not None

    # -- messages

    def mark(self) -> int:
        return len(self.msgs)

    async def send(self, msg: dict) -> bool:
        if not await self.wait_connected(20):
            return False
        try:
            await self.link.send(msg)  # type: ignore[union-attr]
            return True
        except Exception:  # noqa: BLE001
            return False

    async def tick(self, timeout: float) -> None:
        """Waits for the next message, or for [timeout] seconds."""
        self.pulse.clear()
        try:
            await asyncio.wait_for(self.pulse.wait(), max(timeout, 0.01))
        except asyncio.TimeoutError:
            pass

    async def wait(self, pred: Callable[[dict], bool], since: int, timeout: float) -> dict | None:
        found = await self.wait_timed(pred, since, timeout)
        return found[1] if found else None

    async def wait_timed(self, pred: Callable[[dict], bool], since: int, timeout: float) -> tuple[float, dict] | None:
        deadline = time.monotonic() + timeout
        i = since
        while True:
            while i < len(self.msgs):
                t, m = self.msgs[i]
                i += 1
                if pred(m):
                    return t, m
            left = deadline - time.monotonic()
            if left <= 0:
                return None
            await self.tick(left)

    # -- screen

    @property
    def screen(self) -> c.Screen:
        return self.link.screen if self.link else c.Screen()

    def nodes(self) -> list[dict]:
        return list(self.screen.nodes.values())

    def pkg(self) -> str:
        return self.screen.meta.get("pkg") or ""

    def find(self, pred: Callable[[dict], bool]) -> dict | None:
        for n in self.nodes():
            if pred(n):
                return n
        return None

    async def wait_screen(self, pred: Callable[["Hub"], bool], timeout: float) -> bool:
        deadline = time.monotonic() + timeout
        while True:
            if pred(self):
                return True
            left = deadline - time.monotonic()
            if left <= 0:
                return False
            await self.tick(min(left, 0.5))

    # How long after an action's answer its screen may still be on the way.
    AFTER_ACT_S = 1.2

    async def settle(self, quiet: float = 0.7, timeout: float = 6.0) -> None:
        """Waits until the screen copy is stable and nothing new arrived for [quiet] seconds.

        An action is answered before the screen it leads to is reported (a scroll answers in a
        few ms, its state follows several hundred ms later). So after an action this also waits
        for a state newer than the answer, or for AFTER_ACT_S when none comes.
        """
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            now = time.monotonic()
            last = max((t for t, m in self.msgs if m.get("type") in ("state", "diff")), default=0.0)
            fresh = last >= self.acted_at or now - self.acted_at >= self.AFTER_ACT_S
            if self.screen.meta.get("stable") and now - last >= quiet and fresh:
                return
            await asyncio.sleep(0.1)

    # -- actions

    async def act_once(self, actions: list[dict], timeout: float) -> list[dict]:
        aid = self.ids.aid()
        since = self.mark()
        msg: dict = {"v": V, "type": "act", "aid": aid, "actions": actions}
        if self.screen.seq is not None:
            msg["seq"] = self.screen.seq
        if not await self.send(msg):
            return []
        results: list[dict] = []
        deadline = time.monotonic() + timeout
        i = since
        while time.monotonic() < deadline:
            while i < len(self.msgs):
                m = self.msgs[i][1]
                i += 1
                if m.get("type") == "action_result" and m.get("aid") == aid:
                    results.append(m)
                    if not m.get("ok") or m.get("i") == len(actions) - 1:
                        if any("wait" not in a for a in actions):
                            self.acted_at = self.msgs[i - 1][0]
                        return results
            await self.tick(deadline - time.monotonic())
        return results

    async def act(self, *actions: dict, timeout: float = 15, retry_paused: bool = True) -> list[dict]:
        """Sends one batch and returns its results. A batch refused because a stray event
        paused the agent is sent once more after a resume."""
        results = await self.act_once(list(actions), timeout)
        if retry_paused and results and results[-1].get("err") == "paused":
            if await self.ensure_running():
                results = await self.act_once(list(actions), timeout)
        return results

    @staticmethod
    def ok(results: list[dict], count: int = 1) -> bool:
        return len(results) == count and all(r.get("ok") for r in results)

    @staticmethod
    def err(results: list[dict]) -> str:
        if not results:
            return "no answer"
        return str(results[-1].get("err") or "ok")

    async def ensure_running(self, timeout: float = 14) -> bool:
        """Sends `resume` until the app says it runs. False when it is stopped or never resumes."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            since = self.mark()
            if not await self.send({"v": V, "type": "resume"}):
                return False
            m = await self.wait(lambda m: m.get("type") in ("resumed", "paused", "stopped"), since, 3)
            if m and m["type"] == "resumed":
                return True
            if m and m["type"] == "stopped":
                return False
            await asyncio.sleep(0.8)
        return False


def label(n: dict) -> str:
    return n.get("t") or n.get("d") or ""


def text_is(text: str) -> Callable[[dict], bool]:
    """Matches a node's text without regard to case: a Button with textAllCaps reports capitals."""
    return lambda n: (n.get("t") or "").lower() == text.lower()


def text_starts(prefix: str) -> Callable[[dict], bool]:
    return lambda n: (n.get("t") or "").lower().startswith(prefix.lower())


# --------------------------------------------------------------------------- the run


class Check:
    def __init__(self, key: str, title: str, must: bool) -> None:
        self.key = key
        self.title = title
        self.must = must
        self.status = UNVERIFIED
        self.detail = "not run"


class Run:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.out = Path(args.out)
        self.adb = Adb(args.serial)
        self.logcat = Logcat(self.adb)
        self.hub: Hub = None  # type: ignore[assignment]
        self.checks: list[Check] = []
        self.w = 1080
        self.h = 2400
        self.device = "unknown device"
        self.is_emulator = False
        self.enabled_how = ""
        self.bench_rows: dict[str, list[dict]] = {}
        self.bench_notes: dict[str, str] = {}
        self.shots = 0
        self.script_errors = 0

    # -- helpers

    def px(self, node: dict) -> tuple[int, int]:
        """Centre of a node in pixels (the protocol's bounds are 0..1000)."""
        b = node["b"]
        return int((b[0] + b[2]) / 2 * self.w / 1000), int((b[1] + b[3]) / 2 * self.h / 1000)

    async def shot(self, name: str) -> None:
        self.shots += 1
        path = self.out / f"{self.shots:02d}-{name}.png"
        await asyncio.to_thread(self.adb.screenshot, path)

    def dump_screen(self, why: str) -> None:
        """Prints the controller's copy of the screen, to explain a check that did not find something."""
        lines = self.hub.screen.render().splitlines()
        log(f"  screen ({why}):")
        for line in lines[:70]:
            log("    " + line)

    async def find_scrolling(self, pred: Callable[[dict], bool], direction: str = "down", scrolls: int = 5, what: str = "") -> dict | None:
        hub = self.hub
        for attempt in range(scrolls + 1):
            node = hub.find(pred)
            if node is not None:
                return node
            if attempt == scrolls:
                break
            results = await hub.act({"scroll": {"dir": direction}})
            if not Hub.ok(results):
                log(f"  scroll {direction} answered {Hub.err(results)}")
                break
            await hub.settle()
        node = hub.find(pred)
        if node is None:
            self.dump_screen(f"{what or 'target'} not found")
        return node

    def where(self) -> str:
        m = self.hub.screen.meta
        return f"{m.get('pkg') or '?'}{m.get('act') or ''} n={len(self.hub.nodes())}"

    async def open_app(self, pkg: str, timeout: float = 8) -> bool:
        hub = self.hub
        since = hub.mark()
        results = await hub.act({"open_app": pkg})
        if not Hub.ok(results):
            log(f"  open_app {pkg} answered {Hub.err(results)}")
            return False
        # When the app was in front already, wait for what the launch changed, if anything.
        await hub.wait(lambda m: m.get("type") in ("state", "diff"), since, 2.5)
        await hub.wait_screen(lambda h: h.pkg() == pkg, timeout)
        await hub.settle(quiet=1.0)
        log(f"  open_app {pkg}: now at {self.where()}")
        return hub.pkg() == pkg

    def at(self) -> str:
        """Which of the app's own screens is in front: onboarding, home, settings, developer, bench or other."""
        hub = self.hub
        if hub.pkg() != PKG:
            return "other"
        if hub.find(text_starts("B1 ")) is not None:
            return "bench"
        if hub.find(text_starts("Step ")) is not None:
            return "onboarding"
        if hub.find(text_is("Save and connect")) is not None or hub.find(text_is("Run benchmark")) is not None:
            return "developer"
        if hub.find(text_is("Connections")) is not None:
            return "home"
        if hub.find(text_is("Action speed")) is not None or hub.find(text_is("Custom instructions")) is not None:
            return "settings"
        return "app"

    async def step(self, action: dict) -> None:
        since = self.hub.mark()
        await self.hub.act(action)
        await self.hub.wait(lambda m: m.get("type") in ("state", "diff"), since, 2.5)
        await self.hub.settle(quiet=0.8)

    async def goto_home(self) -> bool:
        """The app's home screen in front, finishing the first-run cards on the way if they are up."""
        hub = self.hub
        if not await self.open_app(PKG):
            return False
        for _ in range(10):
            where = self.at()
            if where == "home":
                return True
            if where == "onboarding":
                button = None
                for label in ("Done", "Next", "Skip", "Skip for now", "Get started"):
                    button = hub.find(text_is(label))
                    if button is not None:
                        break
                await self.step({"tap": button["id"]} if button else {"key": "back"})
            else:
                await self.step({"key": "back"})
                if hub.pkg() != PKG and not await self.open_app(PKG):
                    return False
            log(f"  now at {self.at()} ({self.where()})")
        return self.at() == "home"

    async def goto_main(self) -> bool:
        """The Developer screen in front: it holds everything the M1 main screen had."""
        hub = self.hub
        if not await self.open_app(PKG):
            return False
        for _ in range(8):
            where = self.at()
            if where == "developer":
                return True
            if where == "home":
                button = hub.find(text_is("Developer"))
                if button is None:
                    log("  the home screen has no Developer button")
                    return False
                await self.step({"tap": button["id"]})
            elif not await self.goto_home():
                return False
            log(f"  now at {self.at()} ({self.where()})")
        return self.at() == "developer"

    async def goto_bench(self) -> bool:
        hub = self.hub
        if not await self.open_app(PKG):
            return False
        if hub.find(text_starts("B1 ")) is not None:
            return True
        if not await self.goto_main():
            return False
        button = await self.find_scrolling(text_is("Run benchmark"), what="Run benchmark")
        if button is None:
            return False
        results = await hub.act({"tap": button["id"]})
        if not Hub.ok(results):
            log(f"  tap on Run benchmark answered {Hub.err(results)}")
            return False
        await hub.wait_screen(lambda h: h.find(text_starts("B1 ")) is not None, 6)
        await hub.settle()
        return hub.find(text_starts("B1 ")) is not None

    # -- checks plumbing

    def add(self, key: str, title: str, must: bool) -> Check:
        check = Check(key, title, must)
        self.checks.append(check)
        return check

    async def group(self, name: str, checks: list[Check], fn: Callable[[], Awaitable[None]], timeout: float) -> None:
        """Runs one group of checks. A crash or a timeout of the script leaves the checks it
        had not decided yet as "unverified", never as passed."""
        log(f"\n== {name}")
        try:
            await asyncio.wait_for(fn(), timeout)
        except asyncio.TimeoutError:
            for ch in checks:
                if ch.detail == "not run":
                    ch.status, ch.detail = FAIL, f"no result within {timeout:.0f} s"
        except Exception as e:  # noqa: BLE001
            self.script_errors += 1
            traceback.print_exc()
            for ch in checks:
                if ch.detail == "not run":
                    ch.status, ch.detail = UNVERIFIED, f"the test script failed here ({type(e).__name__}: {e})"
        for ch in checks:
            if ch.detail == "not run":
                ch.detail = "an earlier step of this group did not work"
            log(f"[{ch.status.upper()}] {ch.title}: {ch.detail}")
        await self.shot(name.replace(" ", "-").lower())


def decide(check: Check, ok: bool, detail: str) -> bool:
    check.status = PASS if ok else FAIL
    check.detail = detail
    return ok


# --------------------------------------------------------------------------- setup


def ui_dump(adb: Adb) -> ET.Element | None:
    """The screen as uiautomator sees it. ONLY used before the accessibility service is on:
    uiautomator suspends every running accessibility service while it works."""
    for _ in range(3):
        code, _ = adb.shell("uiautomator dump /sdcard/ff-ui.xml", timeout=30)
        if code == 0:
            code, xml = adb.run("exec-out", "cat", "/sdcard/ff-ui.xml", timeout=20)
            if code == 0 and "<hierarchy" in xml:
                try:
                    return ET.fromstring(xml[xml.index("<?xml"):] if "<?xml" in xml else xml)
                except ET.ParseError:
                    pass
        time.sleep(1)
    return None


def ui_tap(adb: Adb, pred: Callable[[ET.Element], bool], what: str) -> bool:
    root = ui_dump(adb)
    if root is None:
        log(f"  could not read the screen to find {what}")
        return False
    for node in root.iter("node"):
        if pred(node):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if not m:
                continue
            x1, y1, x2, y2 = map(int, m.groups())
            adb.shell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
            log(f"  tapped {what}")
            return True
    texts = [n.get("text", "") for n in root.iter("node") if n.get("text")]
    log(f"  did not find {what} on the screen; texts there: {texts[:25]}")
    return False


def service_enabled(adb: Adb) -> bool:
    return SERVICE in adb.shell("settings get secure enabled_accessibility_services")[1]


def set_service(adb: Adb, on: bool) -> None:
    """Adds or removes our service in the system setting, leaving other services alone."""
    current = adb.shell("settings get secure enabled_accessibility_services")[1].strip()
    items = [s for s in current.split(":") if s and s != "null" and s != SERVICE]
    if on:
        items.append(SERVICE)
    value = ":".join(items)
    if value:
        adb.shell(f"settings put secure enabled_accessibility_services {value}")
    else:
        adb.shell("settings delete secure enabled_accessibility_services")
    if on:
        adb.shell("settings put secure accessibility_enabled 1")


ONBOARDING: dict[str, Any] = {"seen": False, "restricted_help": False, "texts": []}
# What Freefall does, the accessibility service, the on-device model, the microphone, notifications.
ONBOARDING_CARDS = 5


def enable_from_app(adb: Adb) -> bool:
    """Turns the service on the way a new user does: the app's first-run cards, the system
    settings, Allow. Notes in ONBOARDING what the cards showed."""
    # Started the way a launcher does it, so that a later open_app brings this same task back.
    adb.shell(f"am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {PKG}/.ui.HomeActivity")
    time.sleep(3)
    root = ui_dump(adb)
    texts = [n.get("text", "") for n in root.iter("node")] if root is not None else []
    ONBOARDING["seen"] = any(t.startswith("Step 1 of ") for t in texts)
    ONBOARDING["texts"] = [t for t in texts if t][:12]
    if ONBOARDING["seen"]:
        adb.screenshot(SHOT_DIR / "onboarding-1.png") if SHOT_DIR else None
        if not ui_tap(adb, lambda n: n.get("text", "").lower() == "get started", "'Get started' on the first card"):
            return False
        time.sleep(2)
        root = ui_dump(adb)
        texts = [n.get("text", "") for n in root.iter("node")] if root is not None else []
        ONBOARDING["restricted_help"] = any("greyed out" in t for t in texts)
        adb.screenshot(SHOT_DIR / "onboarding-2.png") if SHOT_DIR else None
    elif not ui_tap(adb, lambda n: n.get("text", "").lower() == "developer", "the 'Developer' button on the home screen"):
        return False
    else:
        time.sleep(2)
    if not ui_tap(adb, lambda n: n.get("text", "").lower() == "open accessibility settings", "the app's 'Open accessibility settings' button"):
        return False
    time.sleep(3)
    if not ui_tap(adb, lambda n: n.get("text", "").lower() == "freefall agent", "'Freefall agent' in the accessibility settings"):
        return False
    time.sleep(2.5)
    if not ui_tap(adb, lambda n: n.get("text", "").lower().startswith("use freefall agent") or n.get("class", "").endswith("Switch"), "the 'Use Freefall agent' switch"):
        return False
    time.sleep(2.5)
    if service_enabled(adb):
        return True
    if not ui_tap(adb, lambda n: n.get("text", "").lower() == "allow" and n.get("clickable") == "true", "'Allow' in the system dialog"):
        return False
    time.sleep(2)
    return service_enabled(adb)


async def setup(run: Run, port: int, token: str) -> None:
    adb = run.adb
    args = run.args
    code, out = adb.run("wait-for-device", timeout=90)
    if code != 0:
        raise RuntimeError(f"no device: {out.strip()}")
    serial = adb.run("get-serialno")[1].strip()
    run.is_emulator = serial.startswith("emulator-") or adb.prop("ro.kernel.qemu") == "1" or adb.prop("ro.boot.qemu") == "1"
    model = adb.prop("ro.product.model")
    sdk = adb.prop("ro.build.version.sdk")
    release = adb.prop("ro.build.version.release")
    abi = adb.prop("ro.product.cpu.abi")
    m = re.search(r"(\d+)x(\d+)", adb.shell("wm size")[1])
    if m:
        run.w, run.h = int(m.group(1)), int(m.group(2))
    kind = "emulator" if run.is_emulator else "phone"
    run.device = f"{model} ({kind}), Android {release} / API {sdk}, {abi}, {run.w}x{run.h}"
    log(f"device: {run.device}")

    adb.shell("svc power stayon true")
    # An emulator has a hardware keyboard and hides the on-screen one; the size checks need it.
    adb.shell("settings put secure show_ime_with_hard_keyboard 1")
    adb.shell("input keyevent KEYCODE_WAKEUP")
    adb.shell("wm dismiss-keyguard")

    if args.apk:
        code, out = adb.run("install", "-r", "-g", args.apk, timeout=180)
        log(f"install: {out.strip().splitlines()[-1] if out.strip() else code}")
        if code != 0:
            raise RuntimeError("the APK did not install")
    if PKG not in adb.shell(f"pm list packages {PKG}")[1]:
        raise RuntimeError("the app is not installed (pass --apk)")

    # A clean start: our service off, the app's data cleared, then the controller URL written
    # into the app's own settings file (what "Save and connect" does).
    set_service(adb, False)
    adb.shell(f"am force-stop {PKG}")
    adb.shell(f"pm clear {PKG}")
    adb.shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    if run.is_emulator and not args.reverse:
        url = f"ws://10.0.2.2:{port}"
    else:
        adb.run("reverse", f"tcp:{port}", f"tcp:{port}")
        url = f"ws://127.0.0.1:{port}"
    prefs = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
        f'    <string name="controller_url">{url}</string>\n'
        f'    <string name="token">{token}</string>\n'
        # The Developer screen holds the M1 controls the checks use. Onboarding is left undone:
        # the run goes through its cards like a new user.
        '    <boolean name="developer" value="true" />\n'
        "</map>\n"
    )
    code, out = adb.run(
        "shell", "run-as", PKG, "sh", "-c", "'mkdir -p shared_prefs && cat > shared_prefs/freefall.xml'",
        data=prefs.encode(),
    )
    if code != 0 or "freefall.xml" not in adb.shell(f"run-as {PKG} ls shared_prefs")[1]:
        raise RuntimeError(f"could not write the app's settings with run-as (a debug build is needed): {out.strip()}")
    log(f"controller URL set in the app: {url}")
    run.logcat.start()


# --------------------------------------------------------------------------- checks


async def check_service(run: Run, ch: Check, by_hand: Check) -> None:
    adb, hub = run.adb, run.hub
    how = "by tapping through the app's button and the system accessibility settings"
    ok = False
    if run.args.no_ui_enable:
        by_hand.detail = "not tried (--no-ui-enable)"
    else:
        ok = await asyncio.to_thread(enable_from_app, adb)
        by_hand.status = PASS if ok else UNVERIFIED
        by_hand.detail = (
            "the script tapped “Open accessibility settings” in the app, “Freefall agent”, the switch and Allow, "
            "and the system then listed the service as enabled" if ok
            else "the script's tap-through did not complete on this system image, so the service was switched on with adb instead"
        )
    if not ok:
        how = "with an adb settings command"
        await asyncio.to_thread(set_service, adb, True)
    run.enabled_how = how
    if not await hub.wait_connected(30):
        decide(ch, False, f"service enabled {how}, but the app never connected to the controller")
        return
    pill = await run.logcat.wait(r"pill: Running", 0, 8)
    windows = adb.shell("dumpsys window windows")[1]
    has_window = "Freefall bar" in windows
    hello = hub.hello or {}
    await run.shot("pill-running")
    decide(
        ch, pill is not None and has_window,
        f"service enabled {how}; hello from “{hello.get('device')}”; the bar's window is "
        f"{'present' if has_window else 'MISSING'} and "
        f"{'reported itself as Running' if pill else 'did not report itself in the log'}",
    )


async def check_settings(run: Run, pushed: Check, tapped: Check, ids: Check) -> None:
    hub = run.hub
    # Settings may still show the accessibility page from switching the service on.
    await run.adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await asyncio.sleep(1.5)
    if not await hub.ensure_running():
        decide(pushed, False, "the agent could not be set to Running")
        return
    times: list[float] = []
    asked_before = hub.get_state_sent
    for attempt in ("cold", "warm"):
        await hub.act({"key": "home"})
        await hub.settle()
        await hub.ensure_running()
        since = hub.mark()
        t0 = time.monotonic()
        results = await hub.act({"open_app": SETTINGS_PKG}, retry_paused=False)
        if not Hub.ok(results):
            decide(pushed, False, f"open_app {SETTINGS_PKG} answered {Hub.err(results)}")
            return
        hit = await hub.wait_timed(lambda m: m.get("type") == "state" and m.get("pkg") == SETTINGS_PKG, since, 8)
        if hit is None:
            decide(pushed, False, "no state for the Settings app arrived within 8 s of open_app")
            return
        times.append(hit[0] - t0)
        log(f"  {attempt} start: Settings state after {times[-1] * 1000:.0f} ms, n={hit[1].get('n')}")
        await hub.settle()
    asked = hub.get_state_sent - asked_before
    best = min(times)
    decide(
        pushed, best <= 1.5 and asked == 0,
        f"a full state for Settings arrived {times[0] * 1000:.0f} ms (cold start) and {times[1] * 1000:.0f} ms "
        f"(warm start) after open_app, {'without' if asked == 0 else 'WITH'} a get_state",
    )

    display = await run.find_scrolling(text_starts("Display"), what="Display row")
    if display is None:
        decide(tapped, False, "no row starting with “Display” in the Settings state, even after scrolling")
        return
    before = {label(n): n["id"] for n in hub.nodes() if label(n)}
    results = await hub.act({"tap": display["id"]})
    opened = Hub.ok(results) and await hub.wait_screen(
        lambda h: h.find(lambda n: any(w in label(n) for w in ("Brightness", "Dark theme", "Screen timeout"))) is not None, 6,
    )
    await hub.settle()
    await run.shot("display-opened")
    if not decide(
        tapped, opened,
        f"tap {display['id']} (“{label(display)[:30]}”) answered {Hub.err(results)}; Display screen "
        f"{'opened' if opened else 'did NOT open'} ({len(hub.nodes())} nodes)",
    ):
        return
    back = await hub.act({"key": "back"})
    await hub.wait_screen(lambda h: h.find(text_starts("Display")) is not None, 6)
    await hub.settle()
    after = {label(n): n["id"] for n in hub.nodes() if label(n)}
    common = [k for k in before if k in after]
    same = [k for k in common if before[k] == after[k]]
    decide(
        ids, Hub.ok(back) and len(common) >= 4 and len(same) == len(common),
        f"after key back, {len(same)} of {len(common)} rows that are on both screens kept their id"
        + ("" if len(same) == len(common) else "; changed: " + ", ".join(f"{k[:20]} {before[k]}→{after[k]}" for k in common if before[k] != after[k])[:200]),
    )


async def check_type(run: Run, ch: Check) -> None:
    hub = run.hub
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(ch, False, "could not open Settings")
        return

    def is_search(n: dict) -> bool:
        return "search" in (n.get("rid") or "").lower() or label(n).lower().startswith("search")

    bar = await run.find_scrolling(is_search, direction="up", scrolls=4, what="search bar")
    if bar is None:
        ch.status, ch.detail = UNVERIFIED, "this Settings app shows no search bar in its state"
        return
    results = await hub.act({"tap": bar["id"]})
    # The search screen is a separate app that starts cold here; a hosted emulator can take a while.
    has_field = await hub.wait_screen(lambda h: h.find(lambda n: "e" in n.get("f", "")) is not None, 25)
    await hub.settle()
    if not Hub.ok(results) or not has_field:
        seen = [f"{n.get('r')}:{label(n)[:20]}:{n.get('f', '')}" for n in hub.nodes()][:12]
        await run.shot("search-no-field")
        decide(ch, False, f"tap on the search bar answered {Hub.err(results)}; no text field appeared in 25 s (screen: {run.where()}; nodes: {seen})")
        return
    field = hub.find(lambda n: "e" in n.get("f", ""))
    results = await hub.act({"type": {"id": field["id"], "text": "battery", "submit": True}})  # type: ignore[index]
    found = await hub.wait_screen(
        lambda h: len([n for n in h.nodes() if "attery" in label(n) and "e" not in n.get("f", "")]) >= 1, 8,
    )
    await hub.settle()
    hits = [label(n) for n in hub.nodes() if "attery" in label(n) and "e" not in n.get("f", "")]
    await run.shot("search-results")
    decide(
        ch, Hub.ok(results) and found,
        f"type with submit answered {Hub.err(results)}; {len(hits)} result row(s) mention the typed word"
        + (f", e.g. “{hits[0][:40]}”" if hits else ""),
    )
    await hub.act({"key": "back"})
    await hub.act({"key": "home"})
    await hub.settle()


# --------------------------------------------------------------------------- the bar (docs/08)


def parse_pill(line: str) -> dict:
    """A `pill:` log line of a debug build -> {"words": [...], "boxes": {name: (l,t,r,b)}}.
    The line reads: pill: Running expanded typing shield [panel] capsule [..] stop [..] field [..] …"""
    head, _, _ = line.partition("[")
    words = head.split("pill:", 1)[1].split() if "pill:" in head else []
    boxes: dict[str, tuple[int, int, int, int]] = {}
    first = re.search(r"pill:[^\[]*\[(\d+),(\d+),(\d+),(\d+)\]", line)
    if first:
        boxes["panel"] = tuple(int(g) for g in first.groups())  # type: ignore[assignment]
    for name, a, b, c2, d in re.findall(r" (\w+) \[(\d+),(\d+),(\d+),(\d+)\]", line):
        boxes[name] = (int(a), int(b), int(c2), int(d))
    return {"words": words, "boxes": boxes, "line": line}


def last_pill(run: Run, since: int = 0) -> dict | None:
    m = run.logcat.find_last(r"pill: .*", since)
    return parse_pill(m.group(0)) if m else None


async def wait_pill(run: Run, want: Callable[[dict], bool], since: int, timeout: float) -> dict | None:
    """Waits for the bar to report a layout that [want] accepts."""
    deadline = time.monotonic() + timeout
    while True:
        p = last_pill(run, since)
        if p is not None and want(p):
            return p
        if time.monotonic() >= deadline:
            return None
        await asyncio.sleep(0.1)


async def tap_box(run: Run, box: tuple[int, int, int, int]) -> None:
    await run.adb.ashell(f"input tap {(box[0] + box[2]) // 2} {(box[1] + box[3]) // 2}")


async def bar(run: Run, expanded: bool | None = None) -> dict | None:
    """The bar's current layout, after expanding or collapsing it when asked to."""
    p = last_pill(run)
    if p is None:
        return None
    if expanded is not None and ("expanded" in p["words"]) != expanded and "capsule" in p["boxes"]:
        lm = run.logcat.mark()
        c2 = p["boxes"]["capsule"]
        # The left end of the capsule: its right end holds the stop square.
        await run.adb.ashell(f"input tap {c2[0] + (c2[2] - c2[0]) // 4} {(c2[1] + c2[3]) // 2}")
        p = await wait_pill(run, lambda q: ("expanded" in q["words"]) == expanded, lm, 4) or last_pill(run)
        await asyncio.sleep(0.3)
    return p


async def quiet_resume(run: Run) -> bool:
    """After a touch of the script's own: wait out the two quiet seconds, then run again."""
    await asyncio.sleep(2.2)
    return await run.hub.ensure_running()


async def check_onboarding(run: Run, ch: Check) -> None:
    """docs/08 §11: the first-run cards bring a fresh install to a working state."""
    hub = run.hub
    if run.args.no_ui_enable or not ONBOARDING["seen"]:
        ch.status, ch.detail = UNVERIFIED, (
            "the first-run cards were not used to switch the service on in this run"
            + (f" (the app showed: {ONBOARDING['texts'][:6]})" if ONBOARDING["texts"] else "")
        )
        await run.goto_home()
        return
    await hub.ensure_running()
    if not await run.open_app(PKG):
        decide(ch, False, "could not bring the app back after switching the service on")
        return
    seen: list[str] = []
    granted = ""
    for _ in range(8):
        if run.at() != "onboarding":
            break
        step = hub.find(text_starts("Step "))
        seen.append(label(step) if step else "?")
        if hub.find(lambda n: "The service is on" in label(n)) is not None:
            granted = "the accessibility card showed the service as on"
        await run.shot(f"onboarding-{label(step)[5:6] if step else 'x'}")
        if SHOT_DIR:
            await asyncio.to_thread(run.adb.screenshot, SHOT_DIR / f"onboarding-{label(step)[5:6] if step else 'x'}.png")
        button = None
        for name in ("Done", "Next", "Skip", "Skip for now"):
            button = hub.find(text_is(name))
            if button is not None:
                break
        if button is None:
            break
        await run.step({"tap": button["id"]})
    await hub.settle()
    # Between the last card and the home screen the system reports an empty screen for a moment
    # (seen stable, with no nodes, on a slow CI emulator), so wait for the home screen itself.
    home = await hub.wait_screen(lambda _: run.at() == "home", 6)
    opened = await wait_pill(run, lambda p: "Running" in p["words"] and "expanded" in p["words"], 0, 4)
    works = Hub.ok(await hub.act({"wait": {"ms": 10}}, retry_paused=False, timeout=5))
    decide(
        ch, home and works and bool(granted) and opened is not None,
        f"a fresh install opened on the first-run cards; card 2 {'showed' if ONBOARDING['restricted_help'] else 'did NOT show'} "
        f"the help for the greyed-out switch (restricted settings); after the service was switched on from there, {granted or 'the card did NOT show it as on'}; "
        f"cards seen after that: {seen}; Done led to {'the home screen' if home else run.at()}, the bar "
        f"{'opened' if opened else 'did NOT open'} and an action {'ran' if works else 'did NOT run'}",
    )


async def check_developer(run: Run, ch: Check) -> None:
    """docs/08 §11: every control of the M1 main screen is on the Developer screen."""
    hub = run.hub
    await hub.ensure_running()
    if not await run.goto_main():
        decide(ch, False, f"could not reach the Developer screen (at {run.at()})")
        return
    wanted = [
        "Open accessibility settings", "Save and connect", "Local server on 127.0.0.1:8765",
        "Also treat clicks and scrolls that apps report as my activity", "Debounce", "Save denylist",
        "Allow screen capture for this session", "Set to Running", "Stop agent", "Run benchmark", "Export logs",
        "Last 20 timeline entries",
    ]
    found: set[str] = set()
    for _ in range(6):
        for n in hub.nodes():
            for w2 in wanted:
                if label(n).lower().startswith(w2.lower()[:50]):
                    found.add(w2)
        if len(found) == len(wanted):
            break
        await run.step({"scroll": {"dir": "down"}})
    for _ in range(4):
        await run.step({"scroll": {"dir": "up"}})
    missing = [w2 for w2 in wanted if w2 not in found]
    decide(ch, not missing, f"{len(found)} of {len(wanted)} controls of the M1 main screen are on the Developer screen" + (f"; missing: {missing}" if missing else ""))


async def check_bar(run: Run, tile: Check, typing: Check, below: Check, hidden: Check) -> None:
    """docs/08 §11: the tile opens the bar fast; typing in the bar never pauses the agent;
    a touch on the app below always does, and the app still gets it."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(tile, False, "could not open Settings to have an app under the bar")
        return
    if await bar(run, expanded=False) is None:
        decide(tile, False, "the bar never reported its layout in the log")
        return

    # -- the Quick Settings tile
    code, out = await adb.ashell(f"cmd statusbar add-tile {TILE}")
    await asyncio.sleep(1.0)
    lm = logcat.mark()
    code, out = await adb.ashell(f"cmd statusbar click-tile {TILE}")
    hit = await logcat.wait(r"bar: expanded (-?\d+) ms after the tile", lm, 6)
    await run.shot("bar-expanded")
    if hit is None:
        tile.status, tile.detail = UNVERIFIED, f"`cmd statusbar click-tile` did not reach the tile on this device ({out.strip()[:80] or 'no output'})"
        await bar(run, expanded=True)
    else:
        ms = int(hit.group(1))
        decide(tile, ms <= 300, f"a click on the Quick Settings tile (sent with `cmd statusbar click-tile`) expanded the bar {ms} ms after the tile got it (limit 300)")

    # -- nothing of ours is in the state the model gets
    await hub.send({"v": V, "type": "say", "text": "zebra-quartz reply on the bar"})
    await hub.send({"v": V, "type": "draw", "items": [{"did": "hid", "kind": "note", "at": {"x": 60, "y": 820}, "text": "zebra-quartz note"}]})
    await asyncio.sleep(1.0)
    state = await fresh_state(hub)
    labels = " | ".join(label(n) for n in (state or {}).get("nodes", []))
    leaked = [w2 for w2 in ("zebra-quartz", "Ask Freefall", "Ready") if w2 in labels]
    decide(
        hidden, state is not None and not leaked and state.get("pkg") == SETTINGS_PKG,
        f"with the bar expanded, a reply on it and a note drawn, the state for {(state or {}).get('pkg')} has "
        f"{len((state or {}).get('nodes', []))} nodes and " + ("none of Freefall's own words" if not leaked else f"LEAKS {leaked}"),
    )
    await hub.send({"v": V, "type": "clear"})

    # -- typing in the bar
    p = await wait_pill(run, lambda q: "expanded" in q["words"] and "field" in q["boxes"], 0, 5)
    if p is None:
        decide(typing, False, "the expanded bar did not report a text field")
        return
    await hub.ensure_running()
    lm = logcat.mark()
    since = hub.mark()
    await tap_box(run, p["boxes"]["field"])
    shield = await wait_pill(run, lambda q: "shield" in q["words"], lm, 8)
    if shield is None:
        now = last_pill(run, lm)
        # What the system says about the keyboard, so that a failure here can be told apart
        # from an emulator without an on-screen keyboard.
        ime = adb.shell("dumpsys input_method", timeout=30)[1]
        facts = [ln.strip()[:90] for ln in ime.splitlines() if any(k in ln for k in ("mInputShown", "mCurFocusedWindow=", "mServedView=", "mImeWindowVis"))][:5]
        focus = [ln.strip()[:110] for ln in adb.shell("dumpsys window windows", timeout=30)[1].splitlines() if "mCurrentFocus" in ln or "imeInputTarget" in ln or "imeLayeringTarget" in ln][:3]
        if SHOT_DIR:
            await asyncio.to_thread(adb.screenshot, SHOT_DIR / "debug-bar-typing.png")
        typing.status, typing.detail = UNVERIFIED, (
            "after a tap on the bar's field the bar did not report the keyboard "
            f"(bar: {' '.join(now['words']) if now else 'no report'}; system: {facts}; {focus})"
        )
        await bar(run, expanded=False)
        return
    await adb.ashell("input text 'dark%stheme'")
    await asyncio.sleep(0.8)
    await run.shot("bar-typing")
    if SHOT_DIR:
        await asyncio.to_thread(adb.screenshot, SHOT_DIR / "bar-typing.png")
    # A touch on the keyboard is the user typing to us, not taking over.
    panel = shield["boxes"]["panel"]
    await adb.ashell(f"input tap {run.w // 2} {int(run.h * 0.86)}")
    await asyncio.sleep(1.0)
    paused_typing = [m for _, m in hub.msgs[since:] if m.get("type") == "paused"]
    shield = last_pill(run, lm) or shield
    if "send" in shield["boxes"]:
        await tap_box(run, shield["boxes"]["send"])
    sent = await hub.wait(lambda m: m.get("type") == "user_text", since, 5)
    await asyncio.sleep(0.5)
    paused_typing = [m for _, m in hub.msgs[since:] if m.get("type") == "paused"]
    decide(
        typing, sent is not None and str(sent.get("text", "")).startswith("dark theme") and not paused_typing,
        "a tap on the bar's field brought up the keyboard for it; text typed there and a touch on the keyboard "
        + ("did not pause the agent" if not paused_typing else f"PAUSED the agent ({len(paused_typing)} time(s))")
        + "; Send gave "
        + (f"`user_text` “{sent.get('text')}”" if sent else "NO `user_text`"),
    )

    # -- touching the app below, while typing
    await hub.ensure_running()
    p = await wait_pill(run, lambda q: "expanded" in q["words"] and "field" in q["boxes"] and "typing" not in q["words"], lm, 4)
    if p is None:
        decide(below, False, "the bar did not leave typing after Send")
        return
    lm2 = logcat.mark()
    await tap_box(run, p["boxes"]["field"])
    shield = await wait_pill(run, lambda q: "shield" in q["words"], lm2, 8)
    def a_row() -> dict | None:
        """A row of the Settings list that lies clear of the bar and of the keyboard."""
        return hub.find(lambda n: "c" in n.get("f", "") and "e" not in n.get("f", "") and n["b"][1] > 300 and n["b"][3] < 560 and bool(label(n)))

    def activity() -> str:
        return str(hub.screen.meta.get("act") or "")

    row = a_row()
    typed_pause = None
    opened = False
    if shield is not None and row is not None:
        since = hub.mark()
        t0 = time.monotonic()
        before = activity()
        x, y = run.px(row)
        await adb.ashell(f"input tap {x} {y}")
        typed_pause = await hub.wait_timed(lambda m: m.get("type") == "paused", since, 4)
        left = await wait_pill(run, lambda q: "typing" not in q["words"], lm2, 4)
        # The tap is handed on to the app once the bar's window is small again: the row opens its page.
        opened = await hub.wait_screen(lambda h2: str(h2.screen.meta.get("act") or "") != before, 6)
        detail_typing = (
            f"while typing, a touch on “{label(row)[:20]}” under the bar "
            + (f"paused the agent {(typed_pause[0] - t0) * 1000:.0f} ms after the adb command started" if typed_pause else "did NOT pause the agent")
            + (", the bar left typing" if left else ", the bar did NOT leave typing")
            + (f", and the app got the tap (the row opened {activity().rsplit('.', 1)[-1]})" if opened else ", and the app did not react to that tap")
        )
    else:
        detail_typing = "the keyboard did not come up a second time, so the touch while typing was not tried"
    await quiet_resume(run)
    await hub.act({"key": "back"}) if opened else None
    await hub.settle()

    # -- touching the app below, bar expanded but not typing
    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    await run.open_app(SETTINGS_PKG)
    await bar(run, expanded=True)
    await hub.ensure_running()
    await hub.settle()
    row = a_row()
    if row is None:
        run.dump_screen("no row under the bar")
        decide(below, False, detail_typing + "; no row to touch for the second part")
        return
    since = hub.mark()
    before = activity()
    x, y = run.px(row)
    await adb.ashell(f"input tap {x} {y}")
    paused = await hub.wait(lambda m: m.get("type") == "paused", since, 4)
    reacted = await hub.wait_screen(lambda h2: str(h2.screen.meta.get("act") or "") != before, 6)
    await run.shot("bar-paused")
    decide(
        below, paused is not None and reacted and (typed_pause is not None or shield is None),
        detail_typing + "; with the bar open and not typing, a touch on a row under it "
        + ("paused the agent" if paused else "did NOT pause the agent") + " and the app "
        + ("opened that row" if reacted else "did NOT react"),
    )
    await quiet_resume(run)
    await hub.act({"key": "back"})
    await bar(run, expanded=False)
    await hub.act({"key": "home"})
    await hub.settle()


def bar_window(adb: Adb) -> tuple[int, int, int, int] | None:
    """The frame of the bar's own window, as the window manager reports it, or None when
    `dumpsys window` does not show it in a form this script knows."""
    code, out = adb.shell("dumpsys window windows")
    at = out.find("Freefall bar")
    if code != 0 or at < 0:
        return None
    block = out[at:at + 6000]
    nxt = block.find("\n  Window #", 20)
    if nxt > 0:
        block = block[:nxt]
    m = re.search(r"(?<![a-zA-Z])(?:mFrame|frame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", block)
    return tuple(int(g) for g in m.groups()) if m else None  # type: ignore[return-value]


async def check_pill(run: Run, ch: Check) -> None:
    """docs/DEVIATIONS 88 and 89: collapsed, the bar is a pill that is narrower than the
    panel; with animations on it grows and shrinks as a movement; its window is no larger than
    the pill and its margin, so a touch beside the pill, where the wide bar used to be, is a
    touch on the app."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(ch, False, "could not open Settings to have an app under the bar")
        return
    await hub.send({"v": V, "type": "status", "text": ""})
    scale = adb.shell("settings get global animator_duration_scale")[1].strip() or "1"
    await adb.ashell("settings put global animator_duration_scale 1")
    await asyncio.sleep(1.0)
    try:
        small = await bar(run, expanded=False)
        lm = logcat.mark()
        big = await bar(run, expanded=True)
        grew = await logcat.wait(r"bar: moving \[", lm, 3)
        lm = logcat.mark()
        small = await bar(run, expanded=False)
        shrank = await logcat.wait(r"bar: moving \[", lm, 3)
        await asyncio.sleep(0.6)
        small = last_pill(run) or small
        if small is None or big is None or "panel" not in small["boxes"] or "panel" not in big["boxes"]:
            decide(ch, False, "the bar never reported its layout in the log")
            return
        pill, panel = small["boxes"]["panel"], big["boxes"]["panel"]
        # The pill is as wide as its words: longer words widen it, and it comes back.
        def wide(q: dict) -> int:
            b = q["boxes"].get("panel")
            return b[2] - b[0] if b else 0

        w0 = pill[2] - pill[0]
        lm = logcat.mark()
        await hub.send({"v": V, "type": "status", "text": "Looking for the display settings now"})
        wider = await wait_pill(run, lambda q: wide(q) >= w0 + 40, lm, 4)
        lm = logcat.mark()
        await hub.send({"v": V, "type": "status", "text": ""})
        back = await wait_pill(run, lambda q: 0 < wide(q) <= w0 + 4, lm, 4)
        await asyncio.sleep(0.4)
        pill = (last_pill(run) or small)["boxes"].get("panel", pill)
        frame = await asyncio.to_thread(bar_window, adb)
        # Beside the pill, at its height, inside what the panel covers when it is open.
        x, y = (panel[0] + pill[0]) // 2, (pill[1] + pill[3]) // 2
        room = pill[0] - panel[0]
        outside = frame is not None and not (frame[0] <= x < frame[2] and frame[1] <= y < frame[3])
        snug = frame is not None and frame[0] <= pill[0] and frame[2] >= pill[2] and (frame[2] - frame[0]) - (pill[2] - pill[0]) <= 0.12 * run.w
        await hub.ensure_running()
        since = hub.mark()
        await adb.ashell(f"input tap {x} {y}")
        paused = await hub.wait(lambda m: m.get("type") == "paused", since, 4)
    finally:
        await adb.ashell(f"settings put global animator_duration_scale {scale}")
        await asyncio.sleep(0.5)
    ok = (pill[2] - pill[0]) < 0.75 * (panel[2] - panel[0]) and room > 20 and grew is not None and shrank is not None and paused is not None
    ok = ok and wider is not None and back is not None
    if frame is not None:
        ok = ok and outside and snug
    decide(
        ch, ok,
        f"collapsed the bar is {pill[2] - pill[0]} px wide, expanded {panel[2] - panel[0]} px; with animations on it "
        f"{'moved' if grew else 'did NOT move'} to the panel and {'moved' if shrank else 'did NOT move'} back; a longer status "
        f"{'widened the pill to ' + str(wide(wider)) + ' px' if wider else 'did NOT widen the pill'} and without it the pill "
        f"{'was ' + str(wide(back)) + ' px again' if back else 'did NOT come back to its width'}; "
        + (f"the window manager has the collapsed bar's window at {list(frame)}, which {'holds the pill and little more' if snug else 'does NOT fit the pill'}; "
           f"a point {room // 2} px beside the pill is {'outside' if outside else 'INSIDE'} that window" if frame is not None
           else "the window manager's report did not show the bar's window, so its size was not read")
        + f"; a tap there {'was taken as a touch on the app (the agent paused)' if paused else 'did NOT pause the agent'}",
    )
    await quiet_resume(run)
    await hub.act({"key": "home"})
    await hub.settle()


async def check_finger(run: Run, ch: Check) -> None:
    """docs/08 §11: the finger shows for tap, long press, swipe, scroll, type, back and home."""
    hub, logcat = run.hub, run.logcat
    await run.adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    lm = logcat.mark()
    done: dict[str, str] = {}

    async def do(name: str, action: dict, shot: bool = False) -> None:
        await hub.ensure_running()
        results = await hub.act(action)
        done[name] = Hub.err(results)
        await hub.settle()

    await do("open_app", {"open_app": SETTINGS_PKG}, shot=True)
    # open_app answers before the app is up, and the launcher has a search bar of its own:
    # wait for Settings itself before looking for one.
    await hub.wait_screen(lambda h2: h2.pkg() == SETTINGS_PKG and len(h2.nodes()) > 0, 10)
    await hub.settle()

    def is_search(n: dict) -> bool:
        return "search" in (n.get("rid") or "").lower() or label(n).lower().startswith("search")

    # Typing first: a freshly started Settings shows its search bar.
    typing = "Settings did not come up"
    search = await run.find_scrolling(is_search, direction="up", scrolls=2, what="search bar") if hub.pkg() == SETTINGS_PKG else None
    if search is not None:
        tapped = await hub.act({"tap": search["id"]})
        await hub.wait_screen(lambda h2: h2.find(lambda n: "e" in n.get("f", "")) is not None, 25)
        await hub.settle()
        field = hub.find(lambda n: "e" in n.get("f", ""))
        typing = f"the tap on the search bar answered {Hub.err(tapped)} and " + ("a text field came up" if field else f"no text field came up (screen: {run.where()})")
        if field is not None:
            await do("type", {"type": {"id": field["id"], "text": "wifi"}}, shot=True)
        await run.adb.ashell(f"am force-stop {SETTINGS_PKG}")
        await hub.ensure_running()
        await run.open_app(SETTINGS_PKG)

    def a_row() -> dict | None:
        rows = [n for n in hub.nodes() if "c" in n.get("f", "") and "e" not in n.get("f", "") and 350 < n["b"][1] < 750 and label(n)]
        return rows[len(rows) // 2] if rows else None

    await do("scroll", {"scroll": {"dir": "down"}})
    await do("swipe", {"swipe": {"x1": 500, "y1": 400, "x2": 500, "y2": 700, "ms": 300}}, shot=True)
    row = a_row()
    if row is not None:
        await do("long_press", {"long_press": row["id"]}, shot=True)
        row = a_row() or row
        await do("tap", {"tap": row["id"]}, shot=True)
        await do("back", {"key": "back"}, shot=True)
    else:
        run.dump_screen("no row for the finger to press")
    await do("home", {"key": "home"}, shot=True)
    await asyncio.sleep(0.5)
    shown = {m.group(1) for m in (re.search(r"finger: \w+ for (\w+), speed (\w+)", line) for line in logcat.lines[lm:]) if m}
    speeds = {m.group(2) for m in (re.search(r"finger: \w+ for (\w+), speed (\w+)", line) for line in logcat.lines[lm:]) if m}
    need = {"tap", "long_press", "swipe", "scroll", "type", "key", "open_app"}
    missing = sorted(need - shown)
    failed = {k: v for k, v in done.items() if v != "ok"}
    decide(
        ch, not missing and not failed,
        f"the app drew the finger for {sorted(shown)} at speed {sorted(speeds)}"
        + (f"; NOT for {missing}" if missing else "")
        + (f" ({typing})" if "type" in missing else "")
        + (f"; actions that did not run: {failed}" if failed else "; every action ran")
        + " (what it looks like is in the screenshots; the log only says that it was drawn)",
    )


async def check_draw(run: Run, ch: Check) -> None:
    """docs/08 §11: the five kinds of drawing, following a target, draw_gone and the X."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(ch, False, "could not open Settings")
        return
    rows = [n for n in hub.nodes() if "c" in n.get("f", "") and "e" not in n.get("f", "") and 250 < n["b"][1] < 800 and label(n)]
    if len(rows) < 3:
        decide(ch, False, f"Settings shows only {len(rows)} rows to draw on")
        return
    a, b2, c3 = rows[1], rows[2], rows[-1]
    lm = logcat.mark()
    since = hub.mark()
    await hub.send({"v": V, "type": "draw", "items": [
        {"did": "d1", "kind": "circle", "target": a["id"], "label": "Tap here", "ms": 0},
        {"did": "d2", "kind": "arrow", "from": {"x": 500, "y": 300}, "target": b2["id"]},
        {"did": "d3", "kind": "note", "at": {"x": 120, "y": 860}, "text": "Dark theme lives under Display"},
        {"did": "d4", "kind": "pointer", "target": c3["id"]},
        {"did": "d5", "kind": "path", "pts": [[700, 180], [760, 150], [820, 190], [880, 160]], "closed": False},
    ]})
    boxes: dict[str, tuple[int, int, int, int]] = {}
    for did in ("d1", "d2", "d3", "d4", "d5"):
        m = await logcat.wait(rf"draw-x: {did} \[(\d+),(\d+),(\d+),(\d+)\]", lm, 4)
        if m:
            boxes[did] = tuple(int(g) for g in m.groups())  # type: ignore[assignment]
    await asyncio.sleep(0.5)
    await run.shot("drawings")
    if SHOT_DIR:
        await asyncio.to_thread(adb.screenshot, SHOT_DIR / "drawings.png")
    error = next((m for _, m in hub.msgs[since:] if m.get("type") == "error"), None)

    # It follows its element: a small scroll moves the circle's X with the row.
    lm2 = logcat.mark()
    await hub.act({"swipe": {"x1": 500, "y1": 600, "x2": 500, "y2": 520, "ms": 300}})
    await hub.settle()
    moved = await logcat.wait(r"draw-x: d1 \[(\d+),(\d+),(\d+),(\d+)\]", lm2, 3)
    follows = moved is not None and "d1" in boxes and int(moved.group(2)) != boxes["d1"][1]
    gone_early = [m for _, m in hub.msgs[since:] if m.get("type") == "draw_gone"]

    # The X closes the note and is not a takeover.
    since2 = hub.mark()
    closed = None
    if "d3" in boxes:
        await tap_box(run, boxes["d3"])
        closed = await hub.wait(lambda m: m.get("type") == "draw_closed" and m.get("did") == "d3", since2, 4)
    await asyncio.sleep(0.6)
    paused = [m for _, m in hub.msgs[since2:] if m.get("type") == "paused"]

    # The target goes away: the drawing fades and the controller is told.
    since3 = hub.mark()
    await hub.ensure_running()
    await hub.act({"key": "home"})
    gone = await hub.wait(lambda m: m.get("type") == "draw_gone" and m.get("did") == "d1", since3, 6)
    await hub.settle()
    gone_all = sorted({m.get("did") for _, m in hub.msgs[since3:] if m.get("type") == "draw_gone"})
    await hub.send({"v": V, "type": "clear"})
    decide(
        ch, len(boxes) == 5 and error is None and follows and closed is not None and not paused and gone is not None,
        f"`draw` with circle, arrow, note, pointer and path: {len(boxes)} of 5 drawings got their X button"
        + (f" (the app answered: {error.get('reason')})" if error else "")
        + f"; after a small scroll the circle's X {'moved with its row' if follows else 'did NOT move'}"
        + (f" (draw_gone already sent for {[m.get('did') for m in gone_early]})" if gone_early and not follows else "")
        + f"; a tap on the note's X gave {'`draw_closed` by ' + str(closed.get('by')) if closed else 'NO `draw_closed`'}"
        + (" and did not pause the agent" if not paused else " and PAUSED the agent")
        + f"; after going home ({hub.pkg()}), `draw_gone` came for {gone_all or 'nothing'}"
        + (f" (why: {gone.get('why')})" if gone else ""),
    )


EXEC_MODEL_NAME = "ff-exec-q35-08b-v5-Q8_0.gguf"
EXEC_MODEL_SHA256 = "3bab52f65256cc21fae2dc1bd4dcb5cd3becef310bb0d6a46c68b40b66d3c16e"


def sha256_of(path: Path) -> str:
    import hashlib
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


async def check_executor(run: Run, ch: Check) -> None:
    """docs/09 §3 and docs/10 on this device: the executor's process starts, loads a model
    through JNI, decides steps for a subgoal from the v1 prompt, sends them as `act`, reports
    each step's numbers, reuses the prompt's beginning and writes the steps to bench.csv.

    With the executor's own model (--exec-model is the v5 file, told by its SHA-256)
    the model is asked to open "Network & internet", a row that is on the Settings home screen,
    and the check also says whether that page came up. Whether it did is reported and is not
    what passes the check: the check is about the path, not about how good the model is. With
    any other file the model is a stand-in that cannot operate a phone: its answer is expected
    to be refused and turned into an `escalate`. Those subgoals are sent in mode "model".

    Then DEVIATIONS item 92, with any model file: the same subgoal and "Open Display" (a row
    below the fold of the Settings home screen) in the default mode have to be carried out by
    the app's own code, without the model, and here the pages do have to come up.
    """
    hub, adb = run.hub, run.adb
    model = run.args.exec_model
    if not model or not Path(model).is_file():
        ch.status, ch.detail = UNVERIFIED, "no model file was given (--exec-model), so the on-device executor was not started"
        return
    abi = adb.prop("ro.product.cpu.abi")
    real = await asyncio.to_thread(sha256_of, Path(model)) == EXEC_MODEL_SHA256
    what = "the executor's own model (docs/10)" if real else "a stand-in model that cannot operate a phone"
    name = EXEC_MODEL_NAME
    code1, _ = await asyncio.to_thread(adb.run, "push", str(Path(model)), f"/data/local/tmp/{name}", timeout=900)
    code2, _ = await asyncio.to_thread(
        adb.run, "shell", "run-as", PKG, "sh", "-c", f"'mkdir -p files/models && cp /data/local/tmp/{name} files/models/{name}'", timeout=600,
    )
    await adb.ashell(f"rm -f /data/local/tmp/{name}")
    listing = adb.shell(f"run-as {PKG} ls -l files/models")[1]
    if name not in listing:
        ch.status, ch.detail = UNVERIFIED, f"could not copy the model into the app with run-as ({code1}, {code2}; {listing.strip()[:80]})"
        return

    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(ch, False, "could not open Settings")
        return
    await hub.settle()
    home_act = hub.screen.meta.get("act")
    wait_s = 300 if real else 120

    def steps_of(sg: str, since: int) -> list[dict]:
        return [m for _, m in hub.msgs[since:] if m.get("type") == "exec_step" and m.get("sg") == sg]

    def target_open() -> bool:
        return (
            hub.pkg() == SETTINGS_PKG and hub.screen.meta.get("act") != home_act
            and hub.find(lambda n: label(n).lower().startswith("hotspot & tethering")) is not None
        )

    seen = {"target": False}

    async def one(sg: str, subgoal: str, goal: str, more: int, mode: str = "") -> tuple[list[dict], dict | None, str]:
        """Sends a subgoal; waits for its first step and for up to [more] further ones or its end.

        mode "model": every step is the model's. Without it a step that names its thing is
        carried out by the app's own code first (DEVIATIONS item 92)."""
        since = hub.mark()
        await hub.send({"v": V, "type": "subgoal", "sg": sg, "subgoal": subgoal, "goal": goal, **({"mode": mode} if mode else {})})
        await hub.wait(lambda m: m.get("type") == "exec_step" and m.get("sg") == sg, since, wait_s)
        deadline = time.monotonic() + (wait_s if more else 0)
        while time.monotonic() < deadline:
            got = steps_of(sg, since)
            seen["target"] = seen["target"] or target_open()
            if not got or len(got) > more or any(w in str(got[-1].get("out")) for w in ('"done"', '"escalate"')) or not got[-1].get("ok"):
                break
            await hub.tick(1.0)
        status = next((m for _, m in reversed(hub.msgs[since:]) if m.get("type") == "exec_status"), None)
        error = next((str(m.get("reason")) for _, m in hub.msgs[since:] if m.get("type") == "error"), "")
        return steps_of(sg, since), status, error

    def nums(m: dict | None) -> str:
        if m is None:
            return "no step"
        return f"{m.get('prompt_tokens')} prompt tokens, {m.get('cached_tokens')} from the cache"

    since0 = hub.mark()
    first, status, error = await one("t1", "Open Network & internet", "Turn on Wi-Fi", 3 if real else 0, mode="model")
    ready = next((m for _, m in hub.msgs[since0:] if m.get("type") == "exec_status" and m.get("state") == "ready"), None)
    if not first:
        decide(ch, False, f"no step came for a subgoal on this {abi} device with {what}; the executor said: {status or 'nothing'}" + (f"; the app answered: {error}" if error else ""))
        return
    act = next((m for _, m in hub.msgs[since0:] if m.get("type") == "action_result" and m.get("aid") == first[0].get("aid")), None)
    await hub.settle()
    after = run.where()
    page_open = seen["target"] or target_open()
    # A second subgoal on whatever screen is up now: the beginning of the prompt is reused.
    second, _, _ = await one("t2", "Go back", "Turn on Wi-Fi", 0, mode="model")

    # The same step, and one for a row below the fold, without the model (DEVIATIONS item 92):
    # the app's own code finds the row by its name, scrolls to it when it has to, taps it and
    # says done. This needs no model, so it is checked with a stand-in file too.
    async def named(sg: str, subgoal: str, goal: str, opened: Callable[[], bool]) -> tuple[list[dict], dict | None, bool]:
        await adb.ashell(f"am force-stop {SETTINGS_PKG}")
        await hub.ensure_running()
        if not await run.open_app(SETTINGS_PKG):
            return [], None, False
        await hub.settle()
        since = hub.mark()
        await hub.send({"v": V, "type": "subgoal", "sg": sg, "subgoal": subgoal, "goal": goal})
        end = await hub.wait(lambda m: m.get("type") == "exec_end" and m.get("sg") == sg, since, 60)
        await hub.settle()
        return steps_of(sg, since), end, opened()

    def display_open() -> bool:
        return hub.pkg() == SETTINGS_PKG and hub.find(lambda n: any(w in label(n) for w in ("Brightness", "Dark theme", "Screen timeout"))) is not None

    n_steps, n_end, n_open = await named("r1", "Open Network & internet", "Turn on Wi-Fi", target_open)
    d_steps, d_end, d_open = await named("r2", "Open Display", "Turn on dark theme", display_open)
    by_rule = [m for m in n_steps + d_steps if m.get("by") == "rule" and not int(m.get("prompt_tokens") or 0)]
    rules_good = (
        bool(n_steps) and len(by_rule) == len(n_steps) + len(d_steps)
        and n_end is not None and n_end.get("result") == "done" and n_open
        and d_end is not None and d_end.get("result") == "done" and d_open
        and any('"scroll"' in str(m.get("out")) for m in d_steps)
    )
    code, csv = await asyncio.to_thread(adb.run, "exec-out", "run-as", PKG, "cat", "files/logs/bench.csv", timeout=30)
    rows = [ln for ln in csv.splitlines() if ln.startswith("exec:")]
    if rows:
        (run.out / "bench-exec.csv").write_text(csv.splitlines()[0] + "\n" + "\n".join(rows) + "\n")
    outs = [str(m.get("out")) for m in first]
    reused = [int(m.get("cached_tokens") or 0) for m in first[1:] + second]

    good = (
        ready is not None and act is not None and bool(second)
        and int(first[0].get("prompt_tokens") or 0) > 0 and any(r > 0 for r in reused) and len(rows) >= 2
        # The ready line names the cores Android allows the executor's process (DEVIATIONS item 75).
        and re.search(r"\d+ threads?\b.*\(allowed [0-9,\-]+", str(ready.get("detail"))) is not None
    )
    if real:
        # The model has to have written an action the app carried out, not something refused.
        good = good and bool(act.get("ok")) and '"escalate"' not in outs[0] and outs[0].startswith('{"a":[')
    good = good and rules_good
    decide(
        ch, good,
        f"with {what} on this {abi} emulator (its timings are in the log and are not the phone's): "
        f"the executor's process reported {'ready: ' + str(ready.get('model'))[:60] + ' (' + str(ready.get('detail'))[:110] + ')' if ready else 'NO ready state'}; "
        f"subgoal “Open Network & internet” on Settings home: {len(first)} step(s), the model wrote {outs}; "
        f"the first went out as an `act` that the app answered {'ok' if act and act.get('ok') else (str(act.get('err')) if act else 'NOT AT ALL')}; "
        + (f"the Network & internet page {'came up' if page_open else 'did NOT come up'} (at the end the screen was {after}); " if real else "")
        + f"step 1: {nums(first[0])}; later steps reused {reused} tokens; bench.csv has {len(rows)} executor row(s). "
        f"Without the model (the app's own code for a step that names its thing): “Open Network & internet” took "
        f"{[str(m.get('out')) for m in n_steps]} and ended {'`' + str(n_end.get('result')) + '`' if n_end else 'NOT AT ALL'}, the page "
        f"{'came up' if n_open else 'did NOT come up'}; “Open Display”, a row below the fold, took {[str(m.get('out')) for m in d_steps]} "
        f"and ended {'`' + str(d_end.get('result')) + '`' + (' (' + str(d_end.get('text'))[:80] + ')' if d_end.get('result') != 'done' else '') if d_end else 'NOT AT ALL'}, "
        f"the Display page {'came up' if d_open else 'did NOT come up'}; {len(by_rule)} of {len(n_steps) + len(d_steps)} of those decisions were made without the model",
    )
    for m in first + second + n_steps + d_steps:
        log(f"  exec_step {m.get('sg')}#{m.get('step')} by {m.get('by') or 'model'}: {nums(m)}, prefill {m.get('prefill_ms')} ms, generate {m.get('generate_ms')} ms, "
            f"total {m.get('total_ms')} ms, out {str(m.get('out'))[:80]}")


SHEET_RX = r"sheet: cancel, allow \[(\d+),(\d+),(\d+),(\d+)\] \[(\d+),(\d+),(\d+),(\d+)\]"


async def check_ask(run: Run, ch: Check) -> None:
    """docs/13: a planner's question (`ask`) comes up as the sheet with Allow and Cancel, and
    the app answers it. Only a tap on Allow is a yes."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await hub.ensure_running()

    async def ask(qid: str, ms: int, press: str | None) -> tuple[bool, str]:
        since, lm = hub.mark(), logcat.mark()
        await hub.send({"v": V, "type": "ask", "qid": qid, "text": "Allow this? press enter in the search field", "ms": ms})
        sheet = await logcat.wait(SHEET_RX, lm, 3)
        if sheet is not None and press:
            first = 1 if press == "cancel" else 5
            x1, y1, x2, y2 = (int(sheet.group(i)) for i in range(first, first + 4))
            await asyncio.sleep(0.4)
            await adb.ashell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
        elif sheet is not None:
            await run.shot("ask-sheet")
        m = await hub.wait(lambda m: m.get("type") == "answer" and m.get("qid") == qid, since, ms / 1000 + 6)
        if press:
            await asyncio.sleep(2.2)  # the press was a user touch; let the quiet time pass
            await hub.ensure_running()
        return sheet is not None, "no answer" if m is None else f"{'yes' if m.get('ok') is True else 'no'} by {m.get('by')}"

    shown1, nobody = await ask("q1", 3000, None)
    shown2, allow = await ask("q2", 9000, "allow")
    shown3, cancel = await ask("q3", 9000, "cancel")
    decide(
        ch, shown1 and shown2 and shown3 and (nobody, allow, cancel) == ("no by timeout", "yes by user", "no by user"),
        f"the sheet was {'shown' if shown1 and shown2 and shown3 else 'NOT shown each time'}; "
        f"nobody answers within 3 s → {nobody}; Allow pressed → {allow}; Cancel pressed → {cancel}",
    )


async def check_sheets(run: Run, ch: Check) -> None:
    """docs/13, "Two safety gates": the review sheet of an action and a planner's question share
    one place on the screen. A question is showing, an action then needs a review, and the user
    presses Allow on the review. That Allow is the review's: the question must have been
    answered no ("busy") when its sheet was replaced, and the action must go through."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await hub.ensure_running()
    if not await run.goto_bench():
        decide(ch, False, "could not reach the app's benchmark screen through the controller")
        return
    send = await run.find_scrolling(text_is("Send"))
    if send is None:
        decide(ch, False, "no “Send” button in the benchmark screen's state")
        return
    await hub.ensure_running()
    since, lm = hub.mark(), logcat.mark()
    await hub.send({"v": V, "type": "ask", "qid": "q9", "text": "Allow this? a question that a review will replace", "ms": 20000})
    if await logcat.wait(SHEET_RX, lm, 3) is None:
        decide(ch, False, "the question's sheet did not come up")
        return
    node = hub.find(text_is("Send")) or send
    aid = hub.ids.aid()
    lm2 = logcat.mark()
    await hub.send({"v": V, "type": "act", "aid": aid, "seq": hub.screen.seq, "actions": [{"tap": node["id"]}]})
    need = await hub.wait(lambda m: m.get("type") == "confirm_needed" and m.get("aid") == aid, since, 5)
    review = await logcat.wait(SHEET_RX, lm2, 2.5) if need is not None else None
    tapped_at = time.monotonic()
    if review is not None:
        x1, y1, x2, y2 = (int(review.group(i)) for i in range(5, 9))  # Allow
        await adb.ashell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    result = await hub.wait(lambda m: m.get("type") == "action_result" and m.get("aid") == aid, since, 8)
    clicked = await logcat.wait(r"Send test button clicked", lm2, 2) is not None
    first = await hub.wait_timed(lambda m: m.get("type") == "answer" and m.get("qid") == "q9", since, 3)
    await asyncio.sleep(2.2)  # the press was a user touch; let the quiet time pass
    await hub.ensure_running()
    answers = [m for _, m in hub.msgs[since:] if m.get("type") == "answer" and m.get("qid") == "q9"]
    said = "no answer" if first is None else f"{'yes' if first[1].get('ok') is True else 'no'} by {first[1].get('by')}"
    action = "no answer" if result is None else str(result.get("err") or "ok")
    good = (
        need is not None and review is not None and len(answers) == 1 and said == "no by busy"
        and first is not None and first[0] <= tapped_at and action == "ok" and clicked
    )
    decide(
        ch, good,
        f"with a question's sheet up, a tap on “Send” raised {'confirm_needed and the review sheet' if review is not None else 'NO review sheet'}; "
        f"the question was answered {said}"
        + (f", {'before' if first[0] <= tapped_at else 'only AFTER'} Allow was pressed" if first is not None else "")
        + f" ({len(answers)} answer(s) in all); Allow on the review sheet → the action answered {action}, button {'clicked' if clicked else 'NOT clicked'}",
    )


BRIDGE_REQUEST = "show me the network settings please"
# What the brain's scripted offline model "writes", one reply per turn (no key, no network).
BRIDGE_SCRIPT = 'open "Settings"\n---\ndo "Open Network & internet"\n---\npress home\n---\ndone "finished"\n'


def free_port() -> int:
    import socket

    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


async def port_open(port: int, proc: subprocess.Popen, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline and proc.poll() is None:
        try:
            _, writer = await asyncio.open_connection("127.0.0.1", port)
            writer.close()
            return True
        except OSError:
            await asyncio.sleep(0.2)
    return False


async def allow_capture(run: Run) -> bool:
    """Screen capture for this session, the way check_frame gets it: pre-approved through adb,
    then the app's own button. True when the app shows that it captures."""
    hub, adb = run.hub, run.adb
    adb.shell(f"appops set {PKG} PROJECT_MEDIA allow")
    if not await run.goto_main():
        return False
    if hub.find(text_is("Stop screen capture")) is not None:
        return True
    button = await run.find_scrolling(text_is("Allow screen capture for this session"), what="Allow screen capture button")
    if button is None:
        return False
    await hub.act({"tap": button["id"]})
    return await hub.wait_screen(lambda h: h.pkg() == PKG and h.find(text_is("Stop screen capture")) is not None, 8)


async def stop_capture(run: Run) -> None:
    hub = run.hub
    if not await run.goto_main():
        return
    stop = await run.find_scrolling(text_is("Stop screen capture"), what="Stop screen capture button")
    if stop is not None:
        await hub.act({"tap": stop["id"]})


async def check_bridge(run: Run, ch: Check) -> None:
    """docs/13, end to end on this device: the brain (with this repository's patches and its
    scripted offline model, so no key and no hosted model) plans a request, and
    tools/brain_bridge.py carries it out through the app: an app opened by name, one step
    handed to the on-device executor (`do`, when the phone runs one), a phone key, done.

    The bridge is the real one, started as its own process. The app stays connected to this
    script, which passes every message on between the app and the bridge unchanged; what is
    not exercised is the app dialling the bridge's address itself.

    What passes the check is the path: each line arrived, was carried out or refused in the
    protocol's words, and the task ended. Whether the small model finished its step is
    reported, not judged (as in check_executor).
    """
    import websockets

    hub, adb = run.hub, run.adb
    py = run.args.brain_python
    if not py or not Path(py).is_file():
        ch.status, ch.detail = UNVERIFIED, "no brain was given (--brain-python, the Python of brain/setup.sh), so no planner ran"
        return
    # The brain is started in a folder of its own. abspath, not resolve: the path has to stay
    # the environment's own python, which is a link to the system's.
    py = os.path.abspath(py)
    await hub.ensure_running()
    # The brain does not plan without a picture. check_frame switched capture off again when it was done.
    allowed = await allow_capture(run)
    await hub.ensure_running()
    since = hub.mark()
    await hub.send({"v": V, "type": "get_frame", "req": "pre-bridge", "max_side": 320})
    frame = await hub.wait(lambda m: m.get("type") == "frame" and m.get("req") == "pre-bridge", since, 12)
    if frame is None or "jpeg_b64" not in frame:
        ch.status, ch.detail = UNVERIFIED, (
            f"the app sends no screenshots here ({'no answer' if frame is None else frame.get('err')}; screen capture "
            f"{'was' if allowed else 'could NOT be'} switched on from the app's button), and the brain does not plan without one"
        )
        return

    # A fresh hello: the one from the start of the run is from before the executor's model was installed.
    before = hub.connections
    if hub.link is not None:
        await hub.link.ws.close()
    deadline = time.monotonic() + 40
    while (hub.connections == before or hub.link is None) and time.monotonic() < deadline:
        await asyncio.sleep(0.2)
    if hub.link is None or hub.hello is None:
        decide(ch, False, "the app did not connect again after its connection was closed")
        return
    has_executor = hub.hello.get("executor") is True
    await hub.ensure_running()
    await hub.act({"key": "home"})
    await hub.settle()

    tmp = run.out / "bridge"
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / "script.txt").write_text(BRIDGE_SCRIPT)
    env = {k: v for k, v in os.environ.items() if not k.endswith("_API_KEY")}  # nothing here may reach a hosted model
    env.update(HOME=str(tmp.resolve()), FREEFALL_FAKE_SCRIPT_FILE=str((tmp / "script.txt").resolve()), PYTHONUNBUFFERED="1")
    brain_port, bridge_port = free_port(), free_port()
    procs: list[subprocess.Popen] = []
    relay: Any = None
    pump: asyncio.Task | None = None
    brain_out, bridge_out = open(tmp / "brain.txt", "w"), open(tmp / "bridge.txt", "w")
    seen = {"target": False}
    code: int | None = None
    try:
        brain = subprocess.Popen(
            [py, "-m", "freefall", "serve", "--provider", "fake:scripted", "--decider", "local", "--port", str(brain_port)],
            env=env, cwd=str(tmp), stdout=brain_out, stderr=subprocess.STDOUT,
        )
        procs.append(brain)
        if not await port_open(brain_port, brain, 60):
            decide(ch, False, "the brain did not start: " + (tmp / "brain.txt").read_text()[-300:])
            return
        bridge = subprocess.Popen(
            [py, str(Path(__file__).with_name("brain_bridge.py")), "--host", "127.0.0.1", "--port", str(bridge_port),
             "--brain", f"ws://127.0.0.1:{brain_port}/v1/session", "--text", BRIDGE_REQUEST, "--step-seconds", "140",
             "--log", str(tmp / "bridge.jsonl")],
            env=env, stdout=bridge_out, stderr=subprocess.STDOUT,
        )
        procs.append(bridge)
        # This script in the app's place on the bridge's socket: the app's hello, then every message both ways.
        for _ in range(100):
            try:
                relay = await websockets.connect(f"ws://127.0.0.1:{bridge_port}", max_size=16 * 2**20)
                break
            except OSError:
                if bridge.poll() is not None:
                    break
                await asyncio.sleep(0.3)
        if relay is None:
            decide(ch, False, "the bridge did not start: " + (tmp / "bridge.txt").read_text()[-300:])
            return
        await relay.send(json.dumps({k: v for k, v in hub.hello.items() if k != "token"}, separators=(",", ":")))

        async def to_app() -> None:
            async for raw in relay:
                await hub.link.send(json.loads(raw))  # type: ignore[union-attr]

        async def to_bridge(raw: str) -> None:
            await relay.send(raw)

        since = hub.mark()
        hub.tap = to_bridge
        pump = asyncio.create_task(to_app())

        deadline = time.monotonic() + 420
        while bridge.poll() is None and time.monotonic() < deadline:
            seen["target"] = seen["target"] or (
                hub.pkg() == SETTINGS_PKG and hub.find(lambda n: label(n).lower().startswith("hotspot & tethering")) is not None
            )
            await asyncio.sleep(0.5)
        code = bridge.poll()
    finally:
        hub.tap = None
        if pump is not None:
            pump.cancel()
        if relay is not None:
            await relay.close()
        for proc in reversed(procs):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(10)
                except subprocess.TimeoutExpired:
                    proc.kill()
        brain_out.close()
        bridge_out.close()

    await hub.settle()
    front = hub.pkg()  # what the task left in front, before this check tidies up
    await stop_capture(run)
    for line in (tmp / "bridge.txt").read_text().splitlines()[-40:]:
        log(f"  bridge: {line[:200]}")
    # What the brain sent and what it was answered, from the bridge's own log.
    lines: dict[str, str] = {}
    results: list[tuple[str, bool, str]] = []
    capabilities: list[str] = []
    sent_subgoal = cancelled = False
    try:
        for raw in (tmp / "bridge.jsonl").read_text().splitlines():
            entry = json.loads(raw)
            m = entry.get("msg") or {}
            if entry.get("dir") == "from_brain" and m.get("type") == "computer.commands":
                for item in (m.get("data") or {}).get("cmds") or []:
                    lines[str(item.get("cmd_id"))] = str(item.get("line"))
            elif entry.get("dir") == "to_brain" and m.get("type") == "computer.command.results":
                for r in (m.get("data") or {}).get("results") or []:
                    results.append((lines.get(str(r.get("cmd_id")), "?"), r.get("ok") is True, str(r.get("error") or "")))
            elif entry.get("dir") == "to_brain" and m.get("type") == "session.create":
                capabilities = list((m.get("data") or {}).get("capabilities") or [])
            elif entry.get("dir") == "to_app" and m.get("type") == "subgoal":
                sent_subgoal = True
            elif entry.get("dir") == "to_app" and m.get("type") == "subgoal_cancel":
                cancelled = True
    except (OSError, json.JSONDecodeError) as e:
        log(f"  could not read the bridge's log: {e}")
    steps = [m for _, m in hub.msgs[since:] if m.get("type") == "exec_step" and str(m.get("sg")).startswith("g")]
    end = next((m for _, m in hub.msgs[since:] if m.get("type") == "exec_end" and str(m.get("sg")).startswith("g")), None)
    by_line = {line.split(" ")[0]: (ok, err) for line, ok, err in results}
    wrote = [line for line, _, _ in results]
    do_ok, do_err = by_line.get("do", (False, "never sent"))

    good = code == 0 and by_line.get("open", (False, ""))[0] and by_line.get("press", (False, ""))[0] and front != SETTINGS_PKG and bool(front)
    if has_executor:
        good = (
            good and "subgoals" in capabilities and sent_subgoal and wrote == ['open "Settings"', 'do "Open Network & internet"', "press home", 'done "finished"']
            and (do_ok or do_err.startswith("step_not_done")) and (end is not None or cancelled)
            and (not do_ok or (end is not None and end.get("result") == "done"))
        )
        how = (
            f"the step went to the on-device executor, which made {len(steps)} decision(s), "
            f"{sum(1 for m in steps if m.get('by') == 'rule')} of them without the model "
            f"({[str(m.get('out'))[:60] for m in steps]}) and ended it as "
            f"{'`' + str(end.get('result')) + '`' + (' (' + str(end.get('text'))[:80] + ')' if end.get('text') else '') if end else 'NOTHING within the time (taken back)'}; "
            f"the brain was answered {'ok' if do_ok else do_err}; the Network & internet page {'came up' if seen['target'] else 'did NOT come up'}"
        )
    else:
        # No executor on this phone: the brain is not offered `do`, reads the line as prose and goes on.
        good = good and "subgoals" not in capabilities and not sent_subgoal and wrote == ['open "Settings"', "press home", 'done "finished"']
        how = "this phone runs no executor (hello has no `executor`), so the brain was not offered `do` and took that line as prose"
    decide(
        ch, good,
        f"the brain (patched, scripted offline model) planned “{BRIDGE_REQUEST}” and the bridge ended with exit code {code}; "
        f"lines the brain sent and their answers: {[(line, 'ok' if ok else err) for line, ok, err in results]}; {how}; "
        f"at the end {front or 'nothing'} was in front. No real model planned anything here"
        + (", and an emulator's timings are not a phone's" if getattr(run, "is_emulator", False) else ""),
    )
    for m in steps:
        log(f"  exec_step {m.get('sg')}#{m.get('step')}: prefill {m.get('prefill_ms')} ms, generate {m.get('generate_ms')} ms, total {m.get('total_ms')} ms, out {str(m.get('out'))[:80]}")


# What the scripted planner "writes" for the measuring check: it opens Settings and hands over one step.
MEASURE_SCRIPT = 'open "Settings"\n---\ndo "Open Display"\n---\ndone "finished"\n'


async def check_measure(run: Run, ch: Check, cmds: Check) -> None:
    """docs/14 on this device: tools/measure.py, as its own process.

    [cmds]: `--check-tasks`. Every task that is checked with adb is reset, read ("not done"),
    changed by adb and read again ("done") on this Android, and the settings are put back.

    [ch]: one task ("Show me the display settings") run the three ways with the brain's scripted
    offline model as the planner. The script opens Settings and writes `do "Open Display"`; it
    has no taps of its own. So `off` cannot get there (the planner is not offered `do`), `model`
    leaves the step to the phone's model, and `auto` lets the phone's code carry it out. What
    passes is that the tool ran all three, counted who decided, and read the result from the
    phone; what the small model did with its step is reported, not judged.

    As in check_bridge the app stays connected to this script, which passes every message on.
    """
    import websockets

    hub, adb = run.hub, run.adb
    tool = str(Path(__file__).with_name("measure.py"))
    serial = ["--serial", adb.base[2]] if len(adb.base) > 2 else []

    # 1. The tasks' own commands.
    try:
        p = await asyncio.to_thread(
            subprocess.run, [sys.executable, tool, "--check-tasks", *serial], capture_output=True, text=True, timeout=600,
        )
        said, code = (p.stdout + p.stderr).strip().splitlines(), p.returncode
    except subprocess.TimeoutExpired:
        said, code = ["it did not end within 600 s"], 124
    for line in said:
        log(f"  measure: {line[:220]}")
    failed = [line.split()[0] for line in said if "FAILED" in line]
    decide(
        cmds, code == 0 and not failed,
        f"`tools/measure.py --check-tasks` ended with exit code {code}: {said[-1] if said else 'no output'}"
        + (f"; failed: {failed}" if failed else "") + ". The settings it changed were put back",
    )
    # Dark theme and the font size were switched back and forth: let the screen come to rest.
    await asyncio.sleep(2)
    await hub.ensure_running()
    await hub.settle()

    # 2. One task, three ways.
    py = run.args.brain_python
    if not py or not Path(py).is_file():
        ch.status, ch.detail = UNVERIFIED, "no brain was given (--brain-python, the Python of brain/setup.sh), so no planner ran"
        return
    py = os.path.abspath(py)
    allowed = await allow_capture(run)
    await hub.ensure_running()
    since = hub.mark()
    await hub.send({"v": V, "type": "get_frame", "req": "pre-measure", "max_side": 320})
    frame = await hub.wait(lambda m: m.get("type") == "frame" and m.get("req") == "pre-measure", since, 12)
    if frame is None or "jpeg_b64" not in frame:
        ch.status, ch.detail = UNVERIFIED, (
            f"the app sends no screenshots here ({'no answer' if frame is None else frame.get('err')}; screen capture "
            f"{'was' if allowed else 'could NOT be'} switched on from the app's button), and the brain does not plan without one"
        )
        return
    if hub.link is None or hub.hello is None:
        decide(ch, False, "the app is not connected")
        return
    has_executor = hub.hello.get("executor") is True

    tmp = run.out / "measure"
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / "script.txt").write_text(MEASURE_SCRIPT)
    plain = {k: v for k, v in os.environ.items() if not k.endswith("_API_KEY")}  # nothing here may reach a hosted model
    env = dict(plain, HOME=str(tmp.resolve()), FREEFALL_FAKE_SCRIPT_FILE=str((tmp / "script.txt").resolve()), PYTHONUNBUFFERED="1")
    brain_port, tool_port = free_port(), free_port()
    out_dir = tmp / "out"
    procs: list[subprocess.Popen] = []
    relay: Any = None
    pump: asyncio.Task | None = None
    brain_out, tool_out = open(tmp / "brain.txt", "w"), open(tmp / "measure.txt", "w")
    code2: int | None = None
    try:
        brain = subprocess.Popen(
            [py, "-m", "freefall", "serve", "--provider", "fake:scripted", "--decider", "local", "--port", str(brain_port)],
            env=env, cwd=str(tmp), stdout=brain_out, stderr=subprocess.STDOUT,
        )
        procs.append(brain)
        if not await port_open(brain_port, brain, 60):
            decide(ch, False, "the brain did not start: " + (tmp / "brain.txt").read_text()[-300:])
            return
        measure = subprocess.Popen(
            [py, tool, "--host", "127.0.0.1", "--port", str(tool_port), "--brain", f"ws://127.0.0.1:{brain_port}/v1/session",
             "--only", "page-display", "--out", str(out_dir), "--task-seconds", "300", "--step-seconds", "140", *serial],
            env=dict(plain, PYTHONUNBUFFERED="1"), stdout=tool_out, stderr=subprocess.STDOUT,
        )
        procs.append(measure)
        for _ in range(100):
            try:
                relay = await websockets.connect(f"ws://127.0.0.1:{tool_port}", max_size=16 * 2**20)
                break
            except OSError:
                if measure.poll() is not None:
                    break
                await asyncio.sleep(0.3)
        if relay is None:
            decide(ch, False, "tools/measure.py did not start: " + (tmp / "measure.txt").read_text()[-300:])
            return
        await relay.send(json.dumps({k: v for k, v in hub.hello.items() if k != "token"}, separators=(",", ":")))

        async def to_app() -> None:
            async for raw in relay:
                await hub.link.send(json.loads(raw))  # type: ignore[union-attr]

        async def to_tool(raw: str) -> None:
            await relay.send(raw)

        hub.tap = to_tool
        pump = asyncio.create_task(to_app())
        deadline = time.monotonic() + 1100
        while measure.poll() is None and time.monotonic() < deadline:
            await asyncio.sleep(0.5)
        code2 = measure.poll()
    finally:
        hub.tap = None
        if pump is not None:
            pump.cancel()
        if relay is not None:
            await relay.close()
        for proc in reversed(procs):
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(10)
                except subprocess.TimeoutExpired:
                    proc.kill()
        brain_out.close()
        tool_out.close()

    await hub.settle()
    await stop_capture(run)
    for line in (tmp / "measure.txt").read_text().splitlines()[-40:]:
        log(f"  measure: {line[:220]}")
    rows: dict[str, dict] = {}
    try:
        for raw in (out_dir / "results.jsonl").read_text().splitlines():
            row = json.loads(raw)
            rows[row["way"]] = row
    except (OSError, json.JSONDecodeError, KeyError) as e:
        log(f"  could not read the results: {e}")

    def told(way: str) -> str:
        r = rows.get(way)
        if r is None:
            return f"{way}: no run"
        if r["ended"] == "not_run":
            return f"{way}: not run ({r.get('why')})"
        return (
            f"{way}: the planner ended with `{r['ended']}`, the phone says {'done' if r['done'] else 'NOT done'}; "
            f"{r['planner_actions']} action(s) of the planner's own, {r['steps']} step(s) handed over {r.get('step_ends')}, "
            f"{r['by_code']} decision(s) by the phone's code and {r['by_model']} by its model"
            + (f"; the phone refused {r['refused']}" if r.get("refused") else "")
        )

    off, model, auto = rows.get("off"), rows.get("model"), rows.get("auto")
    if has_executor:
        good = (
            code2 == 0 and len(rows) == 3
            and off is not None and off["ended"] != "not_run" and off["steps"] == 0 and off["done"] is False
            and model is not None and model["ended"] != "not_run" and model["steps"] == 1 and model["by_model"] >= 1
            and auto is not None and auto["steps"] == 1 and auto["by_code"] >= 1 and auto["done"] is True
        )
        detail = "; ".join(told(w) for w in ("off", "model", "auto"))
    else:
        good = code2 == 0 and list(rows) == ["off"] and off is not None and off["steps"] == 0
        detail = "this phone runs no executor, so only `off` was run; " + told("off")
    decide(
        ch, bool(good),
        f"`tools/measure.py --only page-display` (“Show me the display settings”, planner: the brain's scripted offline model, which opens "
        f"Settings and writes `do \"Open Display\"`) ended with exit code {code2}; {detail}. No real model planned anything here"
        + (", and an emulator's timings are not a phone's" if getattr(run, "is_emulator", False) else ""),
    )


async def check_stops(run: Run, ch: Check) -> None:
    """docs/08 §11: Stop from the bar, the notification and the tile gives `stopped`; the session stays open."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    results: dict[str, str] = {}

    async def start_again() -> bool:
        p = await wait_pill(run, lambda q: "Stopped" in q["words"] and "start" in q["boxes"], 0, 4)
        if p is None:
            return False
        since = hub.mark()
        await tap_box(run, p["boxes"]["start"])
        return await hub.wait(lambda m: m.get("type") == "resumed", since, 5) is not None

    async def stopped_and_open(since: int) -> str:
        m = await hub.wait(lambda m: m.get("type") == "stopped", since, 5)
        if m is None:
            return "NO `stopped`"
        after = await hub.act({"wait": {"ms": 10}}, retry_paused=False, timeout=5)
        still = Hub.err(after) == "stopped" and hub.link is not None
        bar_there = await wait_pill(run, lambda q: "Stopped" in q["words"], 0, 3) is not None
        return f"`stopped` by {m.get('by')}" + ("" if still and bar_there else " but the session did NOT stay open")

    await hub.ensure_running()
    await hub.act({"key": "home"})
    await hub.settle()

    # 1. The stop square on the bar.
    await bar(run, expanded=False)
    p = await wait_pill(run, lambda q: "Running" in q["words"] and "stop" in q["boxes"], 0, 4)
    if p is None:
        results["bar"] = "the running bar reported no stop square"
    else:
        since = hub.mark()
        await tap_box(run, p["boxes"]["stop"])
        results["bar"] = await stopped_and_open(since)
        await run.shot("bar-stopped")
        if SHOT_DIR:
            await asyncio.to_thread(adb.screenshot, SHOT_DIR / "bar-stopped.png")
        await start_again()

    # 2. The Stop action of the notification. Its receiver is not exported, so only root can
    #    send its broadcast; a person taps the button in the shade instead.
    await hub.ensure_running()
    shade = adb.shell("dumpsys notification --noredact", timeout=30)[1]
    ours = [blk for blk in shade.split("NotificationRecord(") if f"pkg={PKG}" in blk and "channel=session" in blk.replace("channelId=", "channel=")]
    has_actions = any("Stop" in blk and "Close" in blk for blk in ours)
    since = hub.mark()
    code, out = await adb.ashell(f"su 0 am broadcast -a dev.zenithblue.freefall.STOP -n {RECEIVER}")
    if "Broadcast completed" in out:
        results["notification"] = await stopped_and_open(since)
        await start_again()
    else:
        results["notification"] = f"not tried: no root on this device to press it ({out.strip()[:50]})"
    results["notification"] += "; the session's notification " + ("is posted with the actions Stop and Close" if has_actions else ("is posted" if ours else "was NOT found in dumpsys"))

    # 3. The tile: a tap opens the bar, a tap while it is open and the agent runs is Stop.
    await hub.ensure_running()
    await bar(run, expanded=False)
    # System UI binds a tile's service when the tile is added or shown; do as the first tile check does.
    await adb.ashell(f"cmd statusbar remove-tile {TILE}")
    await asyncio.sleep(0.5)
    await adb.ashell(f"cmd statusbar add-tile {TILE}")
    await asyncio.sleep(1.5)
    lm = logcat.mark()
    since = hub.mark()
    code, out = await adb.ashell(f"cmd statusbar click-tile {TILE}")
    opened = await logcat.wait(r"bar: expanded (-?\d+) ms after the tile", lm, 8)
    first = await hub.wait(lambda m: m.get("type") == "stopped", since, 0.5)
    if first is not None:
        # The bar was still open, so this tap was already the Stop.
        results["tile"] = await stopped_and_open(since) + " (the bar was open, so the first tap stopped)"
        await start_again()
    elif opened is None:
        results["tile"] = f"not tried: a tile click from adb did nothing on this device ({out.strip()[:60]})"
    else:
        await asyncio.sleep(0.5)
        since = hub.mark()
        await adb.ashell(f"cmd statusbar click-tile {TILE}")
        results["tile"] = await stopped_and_open(since)
        await start_again()
    await hub.ensure_running()
    await bar(run, expanded=False)
    good = [k for k, v in results.items() if v.startswith("`stopped` by user") and "did NOT" not in v]
    bad = [k for k, v in results.items() if "NO `stopped`" in v or "did NOT stay" in v or "reported no" in v]
    if bad or not good:
        decide(ch, False, "; ".join(f"{k}: {v}" for k, v in results.items()))
    elif len(good) == 3:
        decide(ch, True, "; ".join(f"{k}: {v}" for k, v in results.items()) + "; after each one Start on the bar set the agent running again")
    else:
        ch.status, ch.detail = UNVERIFIED, "; ".join(f"{k}: {v}" for k, v in results.items())


async def ui_tour(run: Run, mode: str) -> None:
    """Screenshots of the app's screens and of every state of the bar, for docs/ui (docs/08 §11)."""
    hub, adb, logcat = run.hub, run.adb, run.logcat
    if SHOT_DIR is None:
        return
    n = 0

    async def shot(name: str, wait: float = 0.5) -> None:
        nonlocal n
        n += 1
        await asyncio.sleep(wait)
        await asyncio.to_thread(adb.screenshot, SHOT_DIR / f"{mode}-{n:02d}-{name}.png")

    await hub.ensure_running()
    await bar(run, expanded=False)
    # -- the app's own screens
    if await run.goto_home():
        await shot("home")
        button = hub.find(text_is("Settings"))
        if button is not None:
            await run.step({"tap": button["id"]})
            await shot("settings")
            await run.step({"scroll": {"dir": "down"}})
            await shot("settings-2")
            await run.step({"scroll": {"dir": "down"}})
            await shot("settings-3")
            await run.step({"key": "back"})
        button = hub.find(text_is("Developer"))
        if button is not None:
            await run.step({"tap": button["id"]})
            await shot("developer")
            await run.step({"key": "back"})
        button = hub.find(text_is("Setup"))
        if button is not None:
            await run.step({"tap": button["id"]})
            for card in range(1, ONBOARDING_CARDS + 1):
                # The cards slide into one another; the picture on top needs a moment more.
                await shot(f"onboarding-{card}", 0.9)
                nxt = None
                for name in ("Next", "Skip", "Skip for now", "Get started"):
                    nxt = hub.find(text_is(name))
                    if nxt is not None:
                        break
                if card == ONBOARDING_CARDS or nxt is None:
                    break
                await run.step({"tap": nxt["id"]})
            for _ in range(ONBOARDING_CARDS + 1):
                if run.at() != "onboarding":
                    break
                back = hub.find(text_is("Back"))
                await run.step({"tap": back["id"]} if back else {"key": "back"})
            if run.at() == "onboarding":
                await run.step({"key": "back"})

    # -- the bar over an app. CI runs with animations switched off, which shows the bar's still
    # pictures; they are on from here, so the pictures show the bar as a user sees it.
    scale0 = adb.shell("settings get global animator_duration_scale")[1].strip() or "1"
    await adb.ashell("settings put global animator_duration_scale 1")
    await adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await hub.ensure_running()
    await run.open_app(SETTINGS_PKG)
    await hub.send({"v": V, "type": "clear"})
    await bar(run, expanded=False)
    await shot("bar-collapsed")
    await bar(run, expanded=True)
    await hub.send({"v": V, "type": "status", "text": "Step 2 of 4 · Display settings"})
    await hub.send({"v": V, "type": "say", "text": "Dark theme is under Display. "})
    await hub.send({"v": V, "type": "say", "text": "I can turn it on for you, or point at the switch so you can do it yourself.", "stream": True})
    await shot("bar-expanded-reply")
    await hub.send({"v": V, "type": "notice", "text": "20% of this week's usage", "ms": 6000})
    await shot("bar-notice")
    p = await wait_pill(run, lambda q: "mic" in q["boxes"], 0, 3)
    if p is not None:
        await tap_box(run, p["boxes"]["mic"])
        await shot("bar-listening", 0.8)
        await tap_box(run, p["boxes"]["mic"])
    p = last_pill(run)
    if p is not None and "capsule" in p["boxes"]:
        c2 = p["boxes"]["capsule"]
        x, y = c2[0] + (c2[2] - c2[0]) // 4, (c2[1] + c2[3]) // 2
        await adb.ashell(f"input swipe {x} {y} {x} {y} 800")
        await shot("bar-menu")
    await quiet_resume(run)
    # The finger. CI runs with animations switched off; they are slowed down here instead, so
    # that a screenshot, which takes a while, catches each effect in the middle.
    scale = adb.shell("settings get global animator_duration_scale")[1].strip() or "1"
    await adb.ashell("settings put global animator_duration_scale 4")
    await asyncio.sleep(1.0)
    await hub.send({"v": V, "type": "status", "text": ""})
    await bar(run, expanded=False)

    async def acting(name: str, *actions: dict, wait: float = 0.2) -> None:
        await hub.ensure_running()
        aid = hub.ids.aid()
        await hub.send({"v": V, "type": "act", "aid": aid, "actions": list(actions)})
        await shot(name, wait)
        await asyncio.sleep(2.5)
        await hub.settle()

    def a_row() -> dict | None:
        rows = [nd for nd in hub.nodes() if "c" in nd.get("f", "") and "e" not in nd.get("f", "") and 350 < nd["b"][1] < 750 and label(nd)]
        return rows[len(rows) // 2] if rows else None

    row = a_row()
    if row is not None:
        await acting("finger-long-press", {"long_press": row["id"]}, wait=0.5)
        row = a_row() or row
        await acting("finger-tap", {"tap": row["id"]})
        await acting("finger-back", {"key": "back"})
    await acting("finger-swipe", {"swipe": {"x1": 500, "y1": 700, "x2": 500, "y2": 400, "ms": 400}}, wait=0.4)
    await hub.act({"scroll": {"dir": "up"}})
    await hub.settle()
    search = hub.find(lambda nd: "search" in (nd.get("rid") or "").lower() or label(nd).lower().startswith("search"))
    if search is not None:
        await hub.act({"tap": search["id"]})
        await hub.wait_screen(lambda h2: h2.find(lambda nd: "e" in nd.get("f", "")) is not None, 8)
        await hub.settle()
        field = hub.find(lambda nd: "e" in nd.get("f", ""))
        if field is not None:
            await acting("finger-type", {"type": {"id": field["id"], "text": "wifi"}}, wait=0.4)
        await hub.act({"key": "back"})
        await hub.act({"key": "back"})
    await acting("finger-home", {"key": "home"})
    await acting("finger-open-app", {"open_app": "Settings"}, wait=0.5)
    await adb.ashell(f"settings put global animator_duration_scale {scale}")
    await asyncio.sleep(1.0)
    # Drawings.
    await hub.ensure_running()
    await bar(run, expanded=False)
    await hub.settle()
    rows = [nd for nd in hub.nodes() if "c" in nd.get("f", "") and "e" not in nd.get("f", "") and 250 < nd["b"][1] < 800 and label(nd)]
    if len(rows) >= 3:
        await hub.send({"v": V, "type": "say", "text": "Here is where dark theme lives."})
        await hub.send({"v": V, "type": "draw", "items": [
            {"did": "t1", "kind": "circle", "target": rows[1]["id"], "label": "Tap here"},
            {"did": "t2", "kind": "arrow", "from": {"x": 520, "y": 300}, "target": rows[2]["id"]},
            {"did": "t3", "kind": "note", "at": {"x": 120, "y": 860}, "text": "Dark theme lives under Display"},
            {"did": "t4", "kind": "pointer", "target": rows[-1]["id"]},
            {"did": "t5", "kind": "path", "pts": [[700, 180], [760, 150], [820, 190], [880, 160]], "closed": False},
        ]})
        await shot("drawings", 1.0)
        await hub.send({"v": V, "type": "clear"})
    # Paused and stopped. Each picture waits until the bar has arrived in its new shape.
    lm = logcat.mark()
    await adb.ashell(f"input tap {run.w // 2} {int(run.h * 0.93)}")
    await wait_pill(run, lambda q: "Paused" in q["words"], lm, 4)
    await shot("bar-paused", 0.5)
    await adb.ashell("input keyevent 4")   # leave whatever that touch opened
    await quiet_resume(run)
    p = await wait_pill(run, lambda q: "Running" in q["words"] and "stop" in q["boxes"], 0, 4)
    if p is not None:
        lm = logcat.mark()
        await tap_box(run, p["boxes"]["stop"])
        q = await wait_pill(run, lambda q2: "Stopped" in q2["words"] and "start" in q2["boxes"], lm, 4)
        await shot("bar-stopped", 0.5)
        if q is not None:
            await tap_box(run, q["boxes"]["start"])
    await hub.ensure_running()
    # The notification and the tile.
    await adb.ashell("cmd statusbar expand-notifications")
    await shot("notification", 1.5)
    await adb.ashell(f"cmd statusbar add-tile {TILE}")
    await asyncio.sleep(1.0)
    await adb.ashell("cmd statusbar expand-settings")
    await shot("quick-settings", 1.5)
    await adb.ashell("cmd statusbar collapse")
    await asyncio.sleep(1.0)
    # The review sheet.
    await hub.ensure_running()
    if await run.goto_bench():
        send = await run.find_scrolling(text_is("Send"))
        if send is not None:
            lm = logcat.mark()
            aid = hub.ids.aid()
            await hub.send({"v": V, "type": "act", "aid": aid, "seq": hub.screen.seq, "actions": [{"tap": send["id"]}]})
            await logcat.wait(r"sheet: cancel, allow", lm, 3)
            await shot("review-sheet", 0.4)
            await asyncio.sleep(3.2)
    await adb.ashell(f"settings put global animator_duration_scale {scale0}")
    await hub.ensure_running()
    await hub.act({"key": "back"})
    await hub.act({"key": "home"})
    await hub.settle()


def print_shots(directory: Path, width: int = 432) -> None:
    """Prints the screenshots for docs/ui into the log, scaled down, one block each."""
    try:
        from PIL import Image  # noqa: PLC0415
    except ImportError:
        log("Pillow is not installed, so the screenshots stay in the output folder and are not printed.")
        return
    import io  # noqa: PLC0415

    for path in sorted(directory.glob("*.png")):
        try:
            img = Image.open(path).convert("RGB")
            img = img.resize((width, max(1, img.height * width // img.width)), Image.LANCZOS)
            buf = io.BytesIO()
            img.save(buf, "JPEG", quality=78, optimize=True)
            print_block(f"SHOT {path.stem}", buf.getvalue(), compress=False)
        except Exception as e:  # noqa: BLE001
            log(f"could not print {path.name}: {e}")


async def adb_night(run: Run, on: bool) -> None:
    await run.adb.ashell(f"cmd uimode night {'yes' if on else 'no'}")
    await asyncio.sleep(3.0)
    await run.hub.ensure_running()


async def fresh_state(hub: Hub) -> dict | None:
    """Asks for a full state and returns that message (a diff carries no `ime` or `trunc`)."""
    since = hub.mark()
    await hub.send({"v": V, "type": "get_state"})
    return await hub.wait(lambda m: m.get("type") == "state", since, 5)


def print_block(name: str, data: bytes, compress: bool = True) -> None:
    """Prints a file into the log as base64 (gzipped unless it is an image): CI artifacts cannot be fetched from everywhere."""
    text = base64.b64encode(gzip.compress(data, 9) if compress else data).decode()
    log(f"-----BEGIN {name} ({'gzip, ' if compress else ''}base64)-----")
    for i in range(0, len(text), 100):
        log(text[i:i + 100])
    log(f"-----END {name}-----")


async def dump_tour(run: Run) -> None:
    """Walks through a number of real screens and prints the tree behind each one (`dump_raw`).

    Not a check. The dumps become the inputs of the golden tests for the executor's prompt
    (docs/10): the unit tests rebuild the state from them on the JVM.
    """
    hub, adb = run.hub, run.adb
    taken: list[str] = []

    async def pause(seconds: float = 1.6) -> None:
        # An action is answered before its screen is reported; give the screen time to arrive.
        await asyncio.sleep(seconds)
        await hub.settle(quiet=0.8)

    async def dump(name: str) -> None:
        await hub.ensure_running()
        since = hub.mark()
        await hub.send({"v": V, "type": "dump_raw"})
        raw = await hub.wait(lambda m: m.get("type") in ("raw", "error"), since, 6)
        if raw is None or raw.get("type") != "raw":
            log(f"  {name}: dump_raw was not answered with a dump")
            return
        data = json.dumps(raw["dump"], separators=(",", ":"), ensure_ascii=False).encode()
        label2 = f"{len(taken) + 1:02d}-{name}"
        (run.out / f"raw-tour-{label2}.json").write_bytes(data)
        print_block(f"RAW DUMP tour-{label2}", data)
        taken.append(f"{label2} ({run.where()})")

    async def act(action: dict) -> bool:
        await hub.ensure_running()
        ok = Hub.ok(await hub.act(action))
        await pause()
        return ok

    async def settings_row(prefix: str, name: str) -> None:
        await adb.ashell(f"am force-stop {SETTINGS_PKG}")
        await asyncio.sleep(0.8)
        await act({"open_app": SETTINGS_PKG})
        await hub.wait_screen(lambda h: h.pkg() == SETTINGS_PKG and len(h.nodes()) > 3, 8)
        await pause(0.8)
        for _ in range(4):
            row = hub.find(text_starts(prefix))
            if row is not None:
                if await act({"tap": row["id"]}):
                    await dump(name)
                return
            await act({"scroll": {"dir": "down"}})
        log(f"  {name}: no row starting with “{prefix}”")

    try:
        await act({"key": "home"})
        await dump("launcher")
        await adb.ashell(f"am force-stop {SETTINGS_PKG}")
        await act({"open_app": SETTINGS_PKG})
        await hub.wait_screen(lambda h: h.pkg() == SETTINGS_PKG and len(h.nodes()) > 3, 8)
        await pause(0.8)
        await dump("settings-home")
        await act({"scroll": {"dir": "down"}})
        await dump("settings-home-scrolled")
        for prefix, name in (
            ("Network", "settings-network"), ("Apps", "settings-apps"), ("Notifications", "settings-notifications"),
            ("Battery", "settings-battery"), ("Storage", "settings-storage"), ("Sound", "settings-sound"),
            ("Display", "settings-display"), ("Accessibility", "settings-accessibility"), ("System", "settings-system"),
        ):
            await settings_row(prefix, name)
        # Search, empty and with a query: both have the keyboard up.
        await adb.ashell(f"am force-stop {SETTINGS_PKG}")
        await act({"open_app": SETTINGS_PKG})
        await hub.wait_screen(lambda h: h.pkg() == SETTINGS_PKG and len(h.nodes()) > 3, 8)
        bar = hub.find(lambda n: "search" in (n.get("rid") or "").lower() or label(n).lower().startswith("search"))
        if bar is not None and await act({"tap": bar["id"]}):
            await hub.wait_screen(lambda h: h.find(lambda n: "e" in n.get("f", "")) is not None, 20)
            await pause()
            await dump("search-empty")
            field = hub.find(lambda n: "e" in n.get("f", ""))
            if field is not None and await act({"type": {"id": field["id"], "text": "blue"}}):
                await pause(2.0)
                await dump("search-results")
        await act({"key": "back"})
        await act({"key": "back"})
        # The system's own panels.
        await act({"key": "home"})
        await adb.ashell("cmd statusbar expand-notifications")
        await pause(2.0)
        await dump("notification-shade")
        await adb.ashell("cmd statusbar expand-settings")
        await pause(2.0)
        await dump("quick-settings")
        await adb.ashell("cmd statusbar collapse")
        await pause()
        # Other apps of the image, by name; whatever opens is dumped under the name asked for.
        for app in ("Clock", "Contacts", "Messaging", "Calendar", "Files", "Phone", "Gallery", "WebView Browser Tester"):
            await act({"key": "home"})
            before = hub.pkg()
            if await act({"open_app": app}):
                await hub.wait_screen(lambda h: h.pkg() != before and len(h.nodes()) > 0, 8)
                await pause()
                await dump("app-" + re.sub(r"[^a-z0-9]+", "-", app.lower()).strip("-"))
            else:
                log(f"  open_app “{app}” was refused")
        await act({"open_app": PKG})
        await pause()
        await dump("freefall")
    finally:
        await adb.ashell("cmd statusbar collapse")
        await hub.ensure_running()
        await hub.act({"key": "home"})
        await hub.settle()
        log(f"  dump tour: {len(taken)} screens: " + "; ".join(taken))


async def check_sizes(run: Run, home: Check, keyboard: Check) -> None:
    """docs/09 §1 and §5: Settings home ≤ 500 tokens; Settings search with the keyboard open
    ≤ 900 tokens and no keyboard keys in the state."""
    hub = run.hub
    await run.adb.ashell(f"am force-stop {SETTINGS_PKG}")
    await asyncio.sleep(1.0)
    await hub.ensure_running()
    if not await run.open_app(SETTINGS_PKG):
        decide(home, False, "could not open Settings")
        return
    state = await fresh_state(hub)
    if state is None:
        decide(home, False, "no state after get_state")
        return
    tokens = c.screen_tokens(state)
    decide(
        home, tokens <= 500 and not state.get("trunc"),
        f"Settings home: {len(state.get('nodes', []))} nodes, {tokens} tokens (limit 500), trunc={str(bool(state.get('trunc'))).lower()}",
    )

    def is_search(n: dict) -> bool:
        return "search" in (n.get("rid") or "").lower() or label(n).lower().startswith("search")

    bar = await run.find_scrolling(is_search, direction="up", scrolls=4, what="search bar")
    if bar is None:
        keyboard.status, keyboard.detail = UNVERIFIED, "this Settings app shows no search bar in its state"
        return
    results = await hub.act({"tap": bar["id"]})
    has_field = await hub.wait_screen(lambda h: h.find(lambda n: "e" in n.get("f", "")) is not None, 8)
    await hub.settle()
    if not Hub.ok(results) or not has_field:
        decide(keyboard, False, f"tap on the search bar answered {Hub.err(results)}; no text field appeared (screen: {run.where()})")
        run.dump_screen("no text field after the tap on the search bar")
        return
    field = hub.find(lambda n: "e" in n.get("f", ""))
    results = await hub.act({"type": {"id": field["id"], "text": "wifi"}})  # type: ignore[index]
    await hub.settle(quiet=1.0)
    state = None
    deadline = time.monotonic() + 8
    while time.monotonic() < deadline:
        state = await fresh_state(hub)
        if state is not None and state.get("ime"):
            break
        await asyncio.sleep(0.7)
    await run.shot("search-with-keyboard")
    if state is None or not state.get("ime"):
        keyboard.status, keyboard.detail = UNVERIFIED, (
            f"the on-screen keyboard did not open on this device (type answered {Hub.err(results)}, `ime` stayed false)"
        )
    else:
        nodes = state.get("nodes", [])
        tokens = c.screen_tokens(state)
        markers = [n for n in nodes if n.get("r") == "ime"]
        box = markers[0]["b"] if markers else [0, 1001, 0, 1001]
        window = markers[0].get("w") if markers else None
        in_keyboard = [
            n for n in nodes
            if n.get("r") != "ime" and ((window is not None and n.get("w") == window) or n["b"][1] >= box[1])
        ]
        keys = [n for n in in_keyboard if len(label(n)) <= 1]
        log(f"  keyboard marker: {markers[0] if markers else None}; other nodes in the keyboard area: "
            f"{[label(n)[:20] for n in in_keyboard]}")
        decide(
            keyboard, tokens <= 900 and len(markers) == 1 and len(in_keyboard) <= 3 and not keys,
            f"Settings search with the keyboard open: {len(nodes)} nodes, {tokens} tokens (limit 900), "
            f"{len(markers)} keyboard node(s), {len(in_keyboard)} other node(s) from the keyboard"
            + (f" of which {len(keys)} look like keys" if keys else "") + f", trunc={str(bool(state.get('trunc'))).lower()}",
        )
        # The tree behind this state, for the unit test that rebuilds it on the JVM.
        since = hub.mark()
        await hub.send({"v": V, "type": "dump_raw"})
        raw = await hub.wait(lambda m: m.get("type") in ("raw", "error"), since, 6)
        if raw is not None and raw.get("type") == "raw":
            data = json.dumps(raw["dump"], separators=(",", ":"), ensure_ascii=False).encode()
            (run.out / "raw-settings-search-keyboard.json").write_bytes(data)
            print_block("RAW DUMP settings-search-keyboard", data)
        else:
            log(f"  dump_raw was not answered with a dump: {raw}")
    await hub.act({"key": "back"})
    await hub.act({"key": "back"})
    await hub.act({"key": "home"})
    await hub.settle()


LIVE_PAGE = b"""<!doctype html>
<html><head><meta name="viewport" content="width=device-width, initial-scale=1"><title>Live page</title></head>
<body style="font-size:20px">
<h1>Live page test</h1>
<p id="c">tick 0</p>
<div id="s" style="height:120px;overflow:auto;border:1px solid #888"><div style="height:2400px">A carousel that moves by itself</div></div>
<p id="n">news 0</p>
<script>
var i = 0;
setInterval(function () {
  i++;
  document.getElementById('c').textContent = 'tick ' + i;
  document.getElementById('s').scrollTop = (i * 40) % 2000;
  if (i % 4 == 0) document.getElementById('n').textContent = 'news ' + (i / 4);
}, 250);
</script>
</body></html>
"""


class LivePage(http.server.BaseHTTPRequestHandler):
    def do_GET(self) -> None:  # noqa: N802
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(LIVE_PAGE)))
        self.end_headers()
        self.wfile.write(LIVE_PAGE)

    def log_message(self, *args: Any) -> None:
        pass


async def check_live_page(run: Run, ch: Check) -> None:
    """docs/09 §4 and §5: a page that changes by itself does not pause the agent; a real touch still does."""
    hub, adb = run.hub, run.adb
    port = run.args.port + 1
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), LivePage)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        if run.is_emulator and not run.args.reverse:
            url = f"http://10.0.2.2:{port}/live.html"
        else:
            adb.run("reverse", f"tcp:{port}", f"tcp:{port}")
            url = f"http://127.0.0.1:{port}/live.html"
        await hub.act({"key": "home"})
        await hub.settle()
        if not await hub.ensure_running():
            decide(ch, False, "the agent could not be set to Running")
            return
        lm = run.logcat.mark()
        since = hub.mark()
        t_open = time.monotonic()
        results = await hub.act({"open_url": url}, retry_paused=False)
        if not Hub.ok(results):
            ch.status, ch.detail = UNVERIFIED, f"open_url answered {Hub.err(results)}: no browser on this device took the page"
            return
        shown = await hub.wait_screen(lambda h: h.find(lambda n: label(n).startswith("tick ")) is not None, 12)
        if not shown:
            run.dump_screen("live page")
            ch.status, ch.detail = UNVERIFIED, (
                f"the browser ({hub.pkg()}) did not show the test page's text in its state within 12 s"
            )
            return
        # Well past the 3 s for which the app hides its own action's events.
        ticks = set()
        while time.monotonic() - t_open < 12:
            node = hub.find(lambda n: label(n).startswith("tick "))
            if node is not None:
                ticks.add(label(node))
            await hub.tick(0.3)
        watched = time.monotonic() - t_open
        updates = len([1 for _, m in hub.msgs[since:] if m.get("type") in ("state", "diff")])
        pauses = [m for _, m in hub.msgs[since:] if m.get("type") == "paused"]
        cause = run.logcat.find(r"paused by user \((.*?)\)", lm)
        still = await hub.act({"wait": {"ms": 10}}, retry_paused=False, timeout=5)
        quiet = not pauses and Hub.ok(still)
        await run.shot("live-page")
        # A real touch on the page still pauses, and at once.
        since2 = hub.mark()
        t_touch = time.monotonic()
        await adb.ashell(f"input tap {run.w // 2} {int(run.h * 0.8)}")
        paused = await hub.wait_timed(lambda m: m.get("type") == "paused", since2, 5)
        cause2 = run.logcat.find_last(r"paused by user \((.*?)\)", lm) if paused else None
        decide(
            ch, quiet and len(ticks) >= 3 and paused is not None,
            f"{hub.pkg()} showed a page that changed by itself for {watched:.0f} s "
            f"({len(ticks)} different counter values seen, {updates} state updates): "
            + ("the agent stayed Running" if quiet else
               f"the agent was PAUSED ({len(pauses)} time(s), cause in the app's log: {cause.group(1) if cause else 'not logged'})")
            + "; a touch on the page then "
            + (f"paused it (cause: {cause2.group(1) if cause2 else 'not logged'}; `paused` arrived "
               f"{(paused[0] - t_touch) * 1000:.0f} ms after the adb command started)" if paused else "did NOT pause it"),
        )
        await asyncio.sleep(2.4)
        await hub.ensure_running()
        await hub.act({"key": "home"})
        await hub.settle()
    finally:
        server.shutdown()
        server.server_close()


async def check_open_by_name(run: Run, ch: Check) -> None:
    """open_app with the app's name instead of its package (docs/04)."""
    hub = run.hub
    await hub.ensure_running()

    async def open_named(name: str) -> tuple[list[dict], bool]:
        await hub.act({"key": "home"})
        await hub.settle()
        results = await hub.act({"open_app": name})
        shown = Hub.ok(results) and await hub.wait_screen(lambda h: h.pkg() == SETTINGS_PKG, 8)
        await hub.settle()
        return results, shown

    exact, shown_exact = await open_named("Settings")
    if not shown_exact:
        run.dump_screen("after open_app “Settings”")
    if Hub.err(exact) == "bad_action":
        names = [a.get("name") for a in exact[-1].get("candidates", [])]
        ch.status, ch.detail = UNVERIFIED, f"no single app is called “Settings” on this device (candidates: {names})"
        return
    loose, shown_loose = await open_named("sETTINGS")
    await hub.act({"key": "home"})
    # The launcher's state can arrive a moment after `key home` answers.
    left = await hub.wait_screen(lambda h: h.pkg() != SETTINGS_PKG, 6)
    await hub.settle()
    unknown = await hub.act({"open_app": "No Such App 4711"})
    refused = Hub.err(unknown) == "bad_action" and isinstance(unknown[-1].get("candidates"), list)
    await asyncio.sleep(1.5)
    await hub.settle()
    stayed = left and hub.pkg() != SETTINGS_PKG
    decide(
        ch, shown_exact and shown_loose and refused and stayed,
        f"open_app “Settings” answered {Hub.err(exact)} and Settings {'opened' if shown_exact else 'did NOT open'}; "
        f"“sETTINGS” answered {Hub.err(loose)} and Settings {'opened' if shown_loose else 'did NOT open'}; "
        f"an unknown name answered {Hub.err(unknown)}"
        + (f" with {len(unknown[-1]['candidates'])} candidate(s)" if refused else " WITHOUT a candidates list")
        + ("" if stayed else f"; afterwards the screen was {run.where()}, not the home screen" if left else "; the home screen did not show after `key home`"),
    )


async def check_pause(run: Run, ch: Check) -> None:
    hub, adb = run.hub, run.adb
    await hub.act({"key": "home"})
    await hub.settle()
    if not await hub.ensure_running():
        decide(ch, False, "the agent could not be set to Running")
        return
    lm = run.logcat.mark()
    since = hub.mark()
    aid = hub.ids.aid()
    waits = [{"wait": {"ms": 3000}}] * 3
    await hub.send({"v": V, "type": "act", "aid": aid, "actions": waits})
    await asyncio.sleep(0.5)
    # A touch on an empty part of the home screen: no click, no scroll, just a finger.
    x, y = run.w // 2, int(run.h * 0.42)
    await adb.ashell(f"input tap {x} {y}")
    paused = await hub.wait_timed(lambda m: m.get("type") == "paused", since, 9)
    if paused is None:
        decide(ch, False, "no `paused` message after a touch during the wait batch")
        return
    t_paused = paused[0]
    since2 = hub.mark()
    await hub.send({"v": V, "type": "resume"})
    early = await hub.wait(lambda m: m.get("type") in ("resumed", "paused", "stopped"), since2, 3)
    refused = early is not None and early["type"] == "paused"
    pill = await run.logcat.wait(r"pill: Paused", lm, 3)
    await run.shot("pill-paused")
    await asyncio.sleep(1.0)
    mine = [m for _, m in hub.msgs[since:] if m.get("type") == "action_result" and m.get("aid") == aid]
    dropped = len(mine) == 1 and mine[0].get("err") == "paused"
    cause = run.logcat.find(r"paused by user \((.*?)\)", lm)
    accepted = False
    tries = 0
    while not accepted and tries < 3:
        tries += 1
        await asyncio.sleep(max(0.0, t_paused + 2.3 * tries - time.monotonic()))
        since3 = hub.mark()
        await hub.send({"v": V, "type": "resume"})
        late = await hub.wait(lambda m: m.get("type") in ("resumed", "paused", "stopped"), since3, 3)
        accepted = late is not None and late["type"] == "resumed"
    decide(
        ch, dropped and refused and accepted and pill is not None,
        f"touch → `paused` (cause in the app's log: {cause.group(1) if cause else 'not logged'}); "
        f"batch results: {[m.get('err') or 'ok' for m in mine]} for 3 queued waits; pill "
        f"{'showed Paused' if pill else 'did NOT show Paused'}; resume right away "
        f"{'refused' if refused else 'NOT refused'}; resume {2.3 * tries:.1f} s after the touch "
        f"{'accepted' if accepted else 'NOT accepted'}",
    )


async def check_confirm(run: Run, ch: Check) -> None:
    hub, adb, logcat = run.hub, run.adb, run.logcat
    await hub.ensure_running()
    if not await run.goto_bench():
        decide(ch, False, "could not reach the app's benchmark screen through the controller")
        return
    send = await run.find_scrolling(text_is("Send"))
    if send is None:
        decide(ch, False, "no “Send” button in the benchmark screen's state")
        return

    async def tap_send() -> tuple[str, int, int, dict | None]:
        await hub.ensure_running()
        node = hub.find(text_is("Send")) or send
        aid = hub.ids.aid()
        since, lm = hub.mark(), logcat.mark()
        await hub.send({"v": V, "type": "act", "aid": aid, "seq": hub.screen.seq, "actions": [{"tap": node["id"]}]})
        need = await hub.wait(lambda m: m.get("type") == "confirm_needed" and m.get("aid") == aid, since, 5)
        return aid, since, lm, need

    async def result_of(aid: str, since: int, timeout: float = 8) -> str:
        m = await hub.wait(lambda m: m.get("type") == "action_result" and m.get("aid") == aid, since, timeout)
        return "no answer" if m is None else str(m.get("err") or "ok")

    sheet_rx = r"sheet: cancel, allow \[(\d+),(\d+),(\d+),(\d+)\] \[(\d+),(\d+),(\d+),(\d+)\]"

    # 1. Nobody answers: the countdown runs out and the tap is not made.
    aid, since, lm, need = await tap_send()
    if need is None:
        decide(ch, False, f"tap on “Send” did not raise confirm_needed (result: {await result_of(aid, since, 5)})")
        return
    sheet = await logcat.wait(sheet_rx, lm, 3)
    await run.shot("confirm-sheet")
    r_timeout = await result_of(aid, since)
    clicked_1 = logcat.find(r"Send test button clicked", lm) is not None
    part1 = sheet is not None and r_timeout == "timeout" and not clicked_1

    # 2. The user presses Cancel on the sheet.
    aid, since, lm, need = await tap_send()
    r_cancel = "sheet not shown"
    if need is not None:
        sheet2 = await logcat.wait(sheet_rx, lm, 2.5)
        if sheet2 is not None:
            x1, y1, x2, y2 = (int(sheet2.group(i)) for i in range(1, 5))
            await adb.ashell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
        r_cancel = await result_of(aid, since)
    clicked_2 = logcat.find(r"Send test button clicked", lm) is not None
    part2 = r_cancel == "cancelled_by_user" and not clicked_2
    await asyncio.sleep(2.2)  # the Cancel touch was a user touch; let the quiet time pass

    # 3. The controller approves: the tap goes through when the countdown ends.
    aid, since, lm, need = await tap_send()
    r_ok = "sheet not shown"
    if need is not None:
        await hub.send({"v": V, "type": "confirm", "aid": aid, "i": 0, "ok": True})
        r_ok = await result_of(aid, since)
    clicked_3 = await logcat.wait(r"Send test button clicked", lm, 2) is not None
    part3 = r_ok == "ok" and clicked_3

    decide(
        ch, part1 and part2 and part3,
        f"confirm_needed reason “{need.get('reason') if need else '?'}”, sheet {'shown' if sheet else 'NOT shown'}; "
        f"no answer → {r_timeout}; Cancel pressed on the sheet → {r_cancel}; controller confirm ok → {r_ok}, "
        f"button {'clicked' if clicked_3 else 'NOT clicked'}"
        + (" (the button was clicked without approval!)" if clicked_1 or clicked_2 else ""),
    )


async def check_frame(run: Run, ch: Check) -> None:
    hub, adb = run.hub, run.adb
    await hub.ensure_running()
    since = hub.mark()
    await hub.send({"v": V, "type": "get_frame", "req": "f-none", "max_side": 672})
    first = await hub.wait(lambda m: m.get("type") == "frame" and m.get("req") == "f-none", since, 6)
    before = "no answer" if first is None else ("a frame" if "jpeg_b64" in first else str(first.get("err")))
    # Consent: the system dialog needs a person. adb pre-approves screen capture for this app
    # instead, so the app's own "Allow screen capture" button gets a yes without a dialog.
    adb.shell(f"appops set {PKG} PROJECT_MEDIA allow")
    if not await run.goto_main():
        decide(ch, False, "could not open the app's main screen")
        return
    button = await run.find_scrolling(text_is("Allow screen capture for this session"), what="Allow screen capture button")
    if button is None:
        decide(ch, False, "no “Allow screen capture for this session” button in the state")
        return
    await hub.act({"tap": button["id"]})
    allowed = await hub.wait_screen(lambda h: h.pkg() == PKG and h.find(text_is("Stop screen capture")) is not None, 8)
    if not allowed:
        ch.status = UNVERIFIED
        ch.detail = (
            f"without consent get_frame answers {before}; the system's screen-capture dialog could not be "
            f"answered from adb on this Android version (screen now: {hub.pkg()})"
        )
        await run.shot("capture-dialog")
        await hub.act({"key": "back"})
        return
    await hub.ensure_running()
    since = hub.mark()
    await hub.send({"v": V, "type": "get_frame", "req": "f-test", "max_side": 672})
    frame = await hub.wait(lambda m: m.get("type") == "frame" and m.get("req") == "f-test", since, 12)
    if frame is None or "jpeg_b64" not in frame:
        decide(ch, False, f"get_frame after consent answered {'nothing' if frame is None else frame.get('err')}")
        return
    jpeg = base64.b64decode(frame["jpeg_b64"])
    (run.out / "frame.jpg").write_bytes(jpeg)
    is_jpeg = jpeg[:2] == b"\xff\xd8" and jpeg[-2:] == b"\xff\xd9"
    decide(
        ch, is_jpeg and max(frame.get("w", 0), frame.get("h", 0)) <= 672,
        f"without consent get_frame answers {before}; with consent (pre-approved through adb appops, the system "
        f"dialog itself was not exercised) it returned a {frame.get('w')}x{frame.get('h')} JPEG of {len(jpeg)} bytes",
    )
    stop = hub.find(text_is("Stop screen capture"))
    if stop is not None:
        await hub.act({"tap": stop["id"]})


BENCH_RUNS = [
    ("B1", "native", "local", 100),
    ("B2", "native", "local", 30),
    ("B3", "native", "remote", 100),
    ("B4", "webview", "local", 100),
]


async def bench_run(run: Run, name: str, variant: str, mode: str, debounce: int, n: int) -> None:
    hub, logcat = run.hub, run.logcat
    rows: list[dict] = []
    run.bench_rows[name] = rows
    if not await hub.ensure_running():
        run.bench_notes[name] = "not started: the agent could not be set to Running"
        return
    armed = True

    async def react() -> None:
        # The remote decider of docs/05: tap TARGET the moment a state shows it.
        nonlocal armed
        target = hub.screen.find_text(c.TARGET_TEXT)
        if target is None:
            armed = True
        elif armed and hub.link is not None:
            armed = False
            await hub.link.send({"v": V, "type": "act", "aid": hub.ids.aid(), "seq": hub.screen.seq, "actions": [{"tap": target}]})

    since, lm = hub.mark(), logcat.mark()
    if mode == "remote":
        hub.on_state = react
    try:
        await hub.send({"v": V, "type": "bench_start", "variant": variant, "n": n, "mode": mode, "debounce_ms": debounce})
        started = await logcat.wait(r"bench: run (\S+) started", lm, 12)
        if started is None:
            refused = logcat.find(r"bench: run not started: (.*)$", lm)
            run.bench_notes[name] = "not started" + (f": {refused.group(1)}" if refused else " (no start line in the app's log)")
            return
        run_id = started.group(1)
        i = since
        last_progress = time.monotonic()
        deadline = time.monotonic() + n * 14 + 40
        pauses = 0
        resume_at = 0.0
        while len(rows) < n and time.monotonic() < deadline:
            while i < len(hub.msgs):
                m = hub.msgs[i][1]
                i += 1
                if m.get("type") == "bench" and m.get("run") == run_id:
                    rows.append(m)
                    last_progress = time.monotonic()
                    total = (m["t_clicked_ns"] - m["t_visible_ns"]) / 1e6 if m.get("ok", True) else float("nan")
                    log(f"  {name} trial {m.get('trial')}: {'%.1f ms' % total if m.get('ok', True) else 'failed'}")
                elif m.get("type") == "paused":
                    pauses += 1
                    resume_at = time.monotonic() + 2.2
                    log(f"  {name}: the agent was paused during the run")
                elif m.get("type") == "stopped":
                    run.bench_notes[name] = "the agent was stopped during the run"
                    return
            if resume_at and time.monotonic() >= resume_at:
                resume_at = 0.0
                await hub.ensure_running()
            if time.monotonic() - last_progress > 30:
                run.bench_notes[name] = f"stalled: no trial finished for 30 s after {len(rows)} trial(s)"
                return
            await hub.tick(0.5)
        if len(rows) < n:
            run.bench_notes[name] = f"only {len(rows)} of {n} trials finished in time"
        elif pauses:
            run.bench_notes[name] = f"the agent was paused {pauses} time(s) during the run"
    finally:
        hub.on_state = None
        await asyncio.sleep(1.5)


def bench_stats(rows: list[dict]) -> dict[str, tuple[float, float]] | None:
    """Median and p90 in ms per derived column of docs/05; first trial and failures left out."""
    if not rows:
        return None
    first = min(r["trial"] for r in rows)
    used = [r for r in rows if r.get("ok", True) and r["trial"] != first]
    if not used:
        return None
    cols = {
        "event_lag": [r["t_event_ns"] - r["t_visible_ns"] for r in used],
        "build": [r["t_ready_ns"] - r["t_event_ns"] for r in used],
        "decide": [r["t_recv_ns"] - r["t_ready_ns"] for r in used],
        "act": [r["t_clicked_ns"] - r["t_recv_ns"] for r in used],
        "total": [r["t_clicked_ns"] - r["t_visible_ns"] for r in used],
    }
    out = {k: (c.percentile(v, 50) / 1e6, c.percentile(v, 90) / 1e6) for k, v in cols.items()}
    out["_used"] = (float(len(used)), float(len(rows)))
    return out


async def check_bench(run: Run, b1: Check, rest: Check, web: Check) -> None:
    hub, adb = run.hub, run.adb
    n = run.args.trials
    await hub.ensure_running()
    await run.goto_bench()
    for name, variant, mode, debounce in BENCH_RUNS:
        log(f"-- {name}: {variant}, {mode}, debounce {debounce} ms, {n} trials")
        await bench_run(run, name, variant, mode, debounce, n)
        rows = run.bench_rows.get(name, [])
        log(c.bench_table(rows))
        if name in run.bench_notes:
            log(f"  note: {run.bench_notes[name]}")
        await run.shot(f"bench-{name.lower()}")

    code, csv = adb.run("exec-out", "run-as", PKG, "cat", "files/logs/bench.csv", timeout=30)
    csv_rows = 0
    if code == 0 and csv.startswith("run_id"):
        (run.out / "bench.csv").write_text(csv)
        csv_rows = max(0, len([line for line in csv.splitlines() if line.strip()]) - 1)

    def good(name: str) -> tuple[int, int]:
        rows = run.bench_rows.get(name, [])
        return len([r for r in rows if r.get("ok", True)]), len(rows)

    # The Export CSV button opens the system share sheet with the file.
    shared = "not tried"
    await hub.ensure_running()
    export = await run.find_scrolling(text_is("Export CSV"))
    if export is not None:
        await hub.act({"tap": export["id"]})
        opened = await hub.wait_screen(lambda h: h.pkg() not in (PKG, ""), 6)
        shared = f"opened the share sheet ({hub.pkg()})" if opened else "did NOT open a share sheet"
        await run.shot("export-share-sheet")
        await hub.act({"key": "back"})
        await hub.settle()

    quick = "" if n >= 30 else f" (short run: {n} trials, docs/06 asks for 30)"
    ok1, all1 = good("B1")
    decide(
        b1, all1 == n and ok1 >= max(1, int(n * 0.8)) and csv_rows >= all1 and "opened the share" in shared,
        f"B1: {ok1} of {all1} trials succeeded{quick}; logs/bench.csv on the device has {csv_rows} rows; "
        f"Export CSV {shared}" + (f"; {run.bench_notes['B1']}" if "B1" in run.bench_notes else ""),
    )
    parts, all_ok = [], True
    for name in ("B2", "B3", "B4"):
        ok, total = good(name)
        all_ok = all_ok and total == n and ok >= max(1, int(n * 0.8))
        parts.append(f"{name}: {ok} of {total}" + (f" ({run.bench_notes[name]})" if name in run.bench_notes else ""))
    decide(rest, all_ok, "trials that succeeded: " + "; ".join(parts) + quick)
    ok4, all4 = good("B4")
    decide(
        web, ok4 >= 1,
        f"in {ok4} of {all4} WebView trials the page's TARGET button was in the state and the tap landed on it"
        if all4 else "the WebView run produced no trials",
    )


def press_volume_down_twice(adb: Adb, logcat: Logcat, is_emulator: bool) -> str:
    """Two presses of the hardware volume-down key, 300 ms apart. Returns how it was done.

    Accessibility key filtering sees only keys that come from an input device, not keys injected
    with `adb shell input keyevent`. So the presses are written to the device's own key input
    node (the adb shell user may do that), or sent through the emulator console. After each way
    the app's log shows whether the service saw the key.
    """
    def seen(mark: int) -> bool:
        time.sleep(1.2)
        return any("key: KEYCODE_VOLUME_DOWN down" in line for line in logcat.lines[mark:])

    code, out = adb.shell("getevent -p", timeout=20)
    devices: list[tuple[str, str, bool]] = []
    current, name, in_keys, has_key = None, "", False, False
    for line in out.splitlines() + ["add device 0: end"]:
        m = re.match(r"add device \d+: (\S+)", line)
        if m:
            if current:
                devices.append((current, name, has_key))
            current, name, in_keys, has_key = m.group(1), "", False, False
        elif "name:" in line:
            name = line.split("name:", 1)[1].strip().strip('"')
        elif "KEY (0001):" in line:
            in_keys = True
            has_key = has_key or re.search(r"\b0072\b", line.split(":", 1)[1]) is not None
        elif re.match(r"\s+[A-Z]+ \(", line):
            in_keys = False
        elif in_keys and re.search(r"\b0072\b", line):
            has_key = True
    log(f"  input devices (name, has volume-down): {[(n, k) for _, n, k in devices] or out.strip()[:200]}")
    tried = []
    for device, name, has_key in devices:
        if not has_key:
            continue
        mark = logcat.mark()
        press = f"sendevent {device} 1 114 1; sendevent {device} 0 0 0; sendevent {device} 1 114 0; sendevent {device} 0 0 0"
        code, out = adb.shell(f"{press}; sleep 0.3; {press}", timeout=20)
        tried.append(f"written to input device “{name}”")
        if out.strip():
            log(f"  sendevent on {device}: {out.strip()[:200]}")
        if seen(mark):
            return tried[-1]
        # Emulator images let the shell become root, which may write to the input device.
        mark = logcat.mark()
        code, out = adb.shell(f"su 0 sh -c '{press}; sleep 0.3; {press}'", timeout=20)
        tried.append(f"written to input device “{name}” as root")
        if out.strip():
            log(f"  sendevent as root on {device}: {out.strip()[:200]}")
        if seen(mark):
            return tried[-1]
    if is_emulator:
        mark = logcat.mark()
        watcher = subprocess.Popen(adb.base + ["shell", "getevent", "-l"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        time.sleep(0.5)
        for _ in range(2):
            code, out = adb.run("emu", "event", "send", "EV_KEY:KEY_VOLUMEDOWN:1", "EV_KEY:KEY_VOLUMEDOWN:0", timeout=20)
            time.sleep(0.3)
        log(f"  emulator console answered: {out.strip()[:120]}")
        tried.append("sent through the emulator console")
        ok = seen(mark)
        watcher.terminate()
        try:
            raw = watcher.communicate(timeout=5)[0].decode("utf-8", errors="replace")
        except Exception:  # noqa: BLE001
            raw = ""
        keys = [line.strip() for line in raw.splitlines() if "EV_KEY" in line]
        log(f"  key events the device's input layer saw meanwhile: {keys[:6] or 'none'}")
        if ok:
            return tried[-1]
    _, dump = adb.shell("dumpsys accessibility", timeout=20)
    hints = [line.strip()[:160] for line in dump.splitlines() if re.search(r"freefall|filter|KeyEvent|capabilit", line, re.I)]
    log(f"  accessibility service state: {hints[:12]}")
    return "tried: " + ("; ".join(tried) if tried else "no key input device found")


async def check_stop(run: Run, ch: Check, recover: Check) -> None:
    hub, adb, logcat = run.hub, run.adb, run.logcat
    if not await hub.ensure_running():
        decide(ch, False, "the agent could not be set to Running before the test")
        return
    since, lm = hub.mark(), logcat.mark()
    how = await asyncio.to_thread(press_volume_down_twice, adb, logcat, run.is_emulator)
    stopped = await hub.wait(lambda m: m.get("type") == "stopped", since, 8)
    keys_seen = len([line for line in logcat.lines[lm:] if "key: KEYCODE_VOLUME_DOWN down" in line])
    if stopped is None and keys_seen < 2:
        ch.status = UNVERIFIED
        ch.detail = (
            f"the script could not press the hardware key on this device ({how}; the service saw {keys_seen} "
            "volume-down press(es)); keys injected with `adb shell input` never reach accessibility key filtering"
        )
        recover.detail = "not tried: the stop could not be triggered"
        return
    pill = await logcat.wait(r"pill: Stopped.*?\[(\d+),(\d+),(\d+),(\d+)\]", lm, 4)
    await run.shot("pill-stopped")
    refused = await hub.act({"wait": {"ms": 10}}, retry_paused=False, timeout=5)
    decide(
        ch, stopped is not None and Hub.err(refused) == "stopped",
f"two volume-down key presses ({how}) → {'`stopped` by ' + str(stopped.get('by')) if stopped else 'NO `stopped` message'}; "
        f"pill {'showed Stopped' if pill else 'text not seen in the log'}; an action sent afterwards answered {Hub.err(refused)}",
    )
    if stopped is None:
        recover.detail = "not tried: the stop itself did not work"
        return
    # Getting out of Stopped is the user's call: the Start button that the stopped bar shows.
    bar = await wait_pill(run, lambda p: "Stopped" in p["words"] and "start" in p["boxes"], lm, 4)
    if bar is None:
        recover.detail = "the stopped bar did not report a Start button, so it could not be tapped"
        return
    since = hub.mark()
    await tap_box(run, bar["boxes"]["start"])
    resumed = await hub.wait(lambda m: m.get("type") == "resumed", since, 6)
    still = await hub.act({"wait": {"ms": 10}}, retry_paused=False, timeout=5)
    decide(
        recover, resumed is not None and Hub.ok(still),
        "a tap on Start on the stopped bar "
        + ("set the agent running again, and the next action ran" if resumed and Hub.ok(still) else f"did NOT resume the agent (next action: {Hub.err(still)})"),
    )


# --------------------------------------------------------------------------- report


def write_reports(run: Run) -> None:
    out = run.out
    n = run.args.trials
    lines = [
        "# Freefall on-device run",
        "",
        f"Device: {run.device}",
        f"Service enabled: {run.enabled_how or 'not reached'}",
        "",
        "| Check (docs/06) | Level | Result | What was observed |",
        "|---|---|---|---|",
    ]
    for ch in run.checks:
        lines.append(f"| {ch.title} | {'must' if ch.must else 'should'} | **{ch.status}** | {ch.detail.replace('|', '/')} |")
    (out / "summary.md").write_text("\n".join(lines) + "\n")

    bench = [
        "## Benchmark (docs/05)",
        "",
        f"Device: {run.device}",
        f"{n} trials per run; the first trial of each run is discarded as warm-up, failed trials are left out. "
        "Median / p90 in ms, from the device's own clock.",
        "",
        "| Run | Variant | Mode | Debounce | Trials used | event_lag | build | decide | act | **total** |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    for name, variant, mode, debounce in BENCH_RUNS:
        rows = run.bench_rows.get(name, [])
        stats = bench_stats(rows)
        if stats is None:
            why = run.bench_notes.get(name, "no successful trials" if rows else "not run")
            bench.append(f"| {name} | {variant} | {mode} | {debounce} ms | 0 of {len(rows)} | not measured | | | | {why} |")
            continue
        used, total = stats["_used"]
        cells = " | ".join(f"{stats[k][0]:.0f} / {stats[k][1]:.0f}" for k in ("event_lag", "build", "decide", "act"))
        bench.append(
            f"| {name} | {variant} | {mode} | {debounce} ms | {used:.0f} of {total:.0f} | {cells} | "
            f"**{stats['total'][0]:.0f} / {stats['total'][1]:.0f}** |"
        )
    notes = [f"- {k}: {v}" for k, v in run.bench_notes.items()]
    if notes:
        bench += ["", "Notes:"] + notes
    (out / "bench-summary.md").write_text("\n".join(bench) + "\n")
    (out / "freefall-logcat.txt").write_text("\n".join(run.logcat.lines) + "\n")

    log("\n::group::The app's own log lines (logcat tag Freefall)")
    for line in run.logcat.lines:
        log(line.strip())
    log("::endgroup::")
    crash = (out / "logcat-crash.txt").read_text() if (out / "logcat-crash.txt").exists() else ""
    if "FATAL" in crash or "AndroidRuntime" in crash:
        log("::group::Crash log")
        log(crash[-6000:])
        log("::endgroup::")
    text = "\n".join(lines) + "\n\n" + "\n".join(bench) + "\n"
    log("\n" + text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as f:
            f.write(text)


async def main_async(args: argparse.Namespace) -> int:
    try:
        import websockets
    except ImportError:
        log("This script needs the 'websockets' package:  python -m pip install websockets")
        return 2
    run = Run(args)
    run.out.mkdir(parents=True, exist_ok=True)
    global SHOT_DIR
    if args.ui_shots:
        SHOT_DIR = run.out / "ui"
        SHOT_DIR.mkdir(parents=True, exist_ok=True)
    token = secrets.token_hex(8)
    run.hub = Hub(token, str(run.out / "controller.jsonl"))

    service = run.add("service", "Service enabled; the bar shows it is running", True)
    by_hand = run.add("enable-ui", "(extra) Service switched on from the app's button, as a person does", False)
    onboard = run.add("onboarding", "(08 §11) First-run cards take a fresh install to a working state", False)
    developer = run.add("developer", "(08 §11) Debug controls are on the Developer screen, nothing removed", False)
    tile = run.add("tile", "(08 §11) The Quick Settings tile opens the bar within 300 ms", False)
    bar_typing = run.add("bar-typing", "(08 §11) Typing in the bar shows the keyboard, sends `user_text` and never pauses the agent", False)
    bar_below = run.add("bar-below", "(08 §11) A touch on the app under the bar pauses the agent and still reaches the app", False)
    pill = run.add("pill", "(DEVIATIONS 88, 89) Collapsed, the bar is a pill; it moves to the panel and back; a touch beside it is the app's", False)
    hidden = run.add("overlay-hidden", "(08 §9) The bar and the drawings are not in the state the model gets", False)
    finger = run.add("finger", "(08 §11) The finger is drawn for tap, long press, swipe, scroll, type, back and home", False)
    drawings = run.add("draw", "(08 §11) `draw` renders five kinds, follows its target, sends `draw_gone` and `draw_closed`", False)
    stops = run.add("stops", "(08 §11) Stop from the bar, the notification and the tile gives `stopped`; the session stays open", False)
    pushed = run.add("state", "Open Settings → the app pushes a `state` within ~1 s without being asked", True)
    tapped = run.add("tap", "`tap` on “Display” (by id) opens it", True)
    ids = run.add("ids", "Ids for unchanged rows stay the same after `key back`", True)
    typed = run.add("type", "`type` into Settings search with `submit:true` shows results", True)
    size_home = run.add("size-home", "(09 §5) Settings home fits in 500 tokens", False)
    size_ime = run.add("size-keyboard", "(09 §5) Settings search with the keyboard open fits in 900 tokens, without keyboard keys", False)
    live = run.add("live-page", "(09 §5) A page that changes by itself does not pause the agent; a real touch still does", False)
    by_name = run.add("open-name", "(extra) `open_app` with an app's name opens it; an unknown name is refused", False)
    pause = run.add("pause", "User touch during a `wait{ms:3000}` batch → `paused`, rest dropped, pill Paused; `resume` refused within 2 s, accepted after", True)
    confirm = run.add("confirm", "Tap on “Send” → confirm sheet with countdown; cancel works; controller `confirm ok` proceeds", True)
    b1 = run.add("b1", "Benchmark B1 runs 30 trials and exports CSV", True)
    rest = run.add("b2-4", "B2–B4 run and export CSV", False)
    frame = run.add("frame", "`get_frame` returns a JPEG after MediaProjection consent", False)
    web = run.add("webview", "Works with a WebView page: nodes from web content appear in the state", False)
    stop = run.add("stop", "Volume-down twice → `stopped`", True)
    recover = run.add("recover", "(extra) From Stopped, the bar's Start button resumes", False)
    asked = run.add("ask", "(13) A planner's question shows the sheet: no answer and Cancel are a no, only a tap on Allow is a yes", False)
    sheets = run.add("sheets", "(13) Allow on an action's review sheet is not a yes to a planner's question that the sheet replaced", False)
    bridged = run.add("bridge", "(13) The brain plans a request and the bridge carries it out here, with a step for the on-device executor", False)
    executor = run.add("executor", "(09 §3, 10) The on-device executor starts, decides steps from the v1 prompt, reuses the prompt's beginning and logs to bench.csv", False)
    task_cmds = run.add("measure-tasks", "(14) The measuring tasks that are checked with adb reset, check and solve on this device", False)
    measured = run.add("measure", "(14) tools/measure.py runs a task three ways and reads the result from the phone", False)

    code = 0
    try:
        async with websockets.serve(run.hub.handler, "127.0.0.1", args.port, max_size=16 * 2**20):
            await asyncio.to_thread(lambda: None)
            await setup(run, args.port, token)
            await run.group("Service and pill", [service, by_hand], lambda: check_service(run, service, by_hand), 150)
            if run.hub.link is None:
                log("The app is not connected; the remaining checks cannot run.")
            else:
                await run.group("Onboarding", [onboard], lambda: check_onboarding(run, onboard), 90)
                await run.group("Developer screen", [developer], lambda: check_developer(run, developer), 90)
                await run.group("Settings state tap ids", [pushed, tapped, ids], lambda: check_settings(run, pushed, tapped, ids), 120)
                await run.group("Type into search", [typed], lambda: check_type(run, typed), 90)
                await run.group("State size", [size_home, size_ime], lambda: check_sizes(run, size_home, size_ime), 120)
                await run.group("Open app by name", [by_name], lambda: check_open_by_name(run, by_name), 90)
                await run.group("User touch pauses", [pause], lambda: check_pause(run, pause), 60)
                await run.group("Live page", [live], lambda: check_live_page(run, live), 90)
                await run.group("The bar", [tile, hidden, bar_typing, bar_below], lambda: check_bar(run, tile, bar_typing, bar_below, hidden), 150)
                await run.group("The pill", [pill], lambda: check_pill(run, pill), 90)
                await run.group("The finger", [finger], lambda: check_finger(run, finger), 120)
                await run.group("Drawings", [drawings], lambda: check_draw(run, drawings), 90)
                await run.group("Stop three ways", [stops], lambda: check_stops(run, stops), 120)
                await run.group("Confirm sheet", [confirm], lambda: check_confirm(run, confirm), 120)
                await run.group("Screen frame", [frame], lambda: check_frame(run, frame), 90)
                bench_time = 4 * (args.trials * 14 + 70) + 120
                await run.group("Benchmark", [b1, rest, web], lambda: check_bench(run, b1, rest, web), bench_time)
                if args.dump_tour or os.environ.get("FF_DUMP_TOUR"):
                    await run.group("Dump tour", [], lambda: dump_tour(run), 420)
                await run.group("Volume-down stop", [stop, recover], lambda: check_stop(run, stop, recover), 90)
                await run.group("On-device executor", [executor], lambda: check_executor(run, executor), 1800)
                await run.group("Planner's question", [asked], lambda: check_ask(run, asked), 90)
                await run.group("Question and review", [sheets], lambda: check_sheets(run, sheets), 90)
                await run.group("Brain bridge", [bridged], lambda: check_bridge(run, bridged), 640)
                await run.group("Measuring", [task_cmds, measured], lambda: check_measure(run, measured, task_cmds), 1900)
                if args.ui_shots:
                    for mode in ("light", "dark"):
                        log(f"\n== Screenshots for docs/ui ({mode})")
                        await adb_night(run, mode == "dark")
                        try:
                            await asyncio.wait_for(ui_tour(run, mode), 240)
                        except Exception as e:  # noqa: BLE001
                            traceback.print_exc()
                            log(f"the {mode} tour ended early: {type(e).__name__}: {e}")
                    await adb_night(run, False)
    except Exception as e:  # noqa: BLE001
        traceback.print_exc()
        log(f"The run ended early: {type(e).__name__}: {e}")
        code = 2
    finally:
        try:
            _, warn = run.adb.run("logcat", "-d", "-t", "4000", "*:W", timeout=30)
            (run.out / "logcat-warnings.txt").write_text(warn)
            _, crash = run.adb.run("logcat", "-d", "-b", "crash", timeout=30)
            (run.out / "logcat-crash.txt").write_text(crash)
            (run.out / "windows.txt").write_text(run.adb.shell("dumpsys window windows", timeout=30)[1])
        except Exception:  # noqa: BLE001
            pass
        if not args.keep:
            set_service(run.adb, False)
        run.logcat.stop()
        write_reports(run)
        if args.ui_shots and args.print_shots and SHOT_DIR is not None:
            print_shots(SHOT_DIR)

    failed = [ch for ch in run.checks if ch.must and ch.status != PASS]
    if failed:
        log(f"{len(failed)} must check(s) did not pass: " + ", ".join(ch.key for ch in failed))
    if code == 0 and (failed or run.script_errors) and not args.no_fail:
        code = 1
    return code


def main(argv: list[str] | None = None) -> None:
    p = argparse.ArgumentParser(description="Runs the on-device acceptance checks and the benchmark of the Freefall harness app")
    p.add_argument("--apk", default=None, help="debug APK to install first (default: use the installed app)")
    p.add_argument("--out", default="device-test-out", help="folder for the reports, logs and screenshots")
    p.add_argument("--serial", default=None, help="adb serial, when more than one device is connected")
    p.add_argument("--port", type=int, default=8766, help="port this script listens on for the app")
    p.add_argument("--trials", type=int, default=30, help="trials per benchmark run (docs/05 asks for 30)")
    p.add_argument("--reverse", action="store_true", help="use adb reverse also on an emulator")
    p.add_argument("--no-ui-enable", action="store_true", help="enable the service with adb only, skip the tap-through")
    p.add_argument("--keep", action="store_true", help="leave the accessibility service on when done")
    p.add_argument("--no-fail", action="store_true", help="exit 0 even when a must check did not pass")
    p.add_argument("--dump-tour", action="store_true", help="also walk through a number of screens and print the tree behind each (inputs for the prompt's golden tests)")
    p.add_argument("--exec-model", default=None, help="a GGUF file to start the on-device executor with: the model of docs/10, or a small stand-in (see check_executor)")
    p.add_argument("--brain-python", default=None, help="the Python of the planner brain (brain/.venv/bin/python after brain/setup.sh), for the bridge check of docs/13")
    p.add_argument("--ui-shots", action="store_true", help="also take the screenshots for docs/ui (light and dark) into <out>/ui")
    p.add_argument("--print-shots", action="store_true", help="print those screenshots into the log, scaled down (needs Pillow)")
    args = p.parse_args(argv)
    sys.exit(asyncio.run(main_async(args)))


if __name__ == "__main__":
    main()
