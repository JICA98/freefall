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
        self.on_state: Callable[[], Awaitable[None]] | None = None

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

    async def settle(self, quiet: float = 0.7, timeout: float = 6.0) -> None:
        """Waits until the screen copy is stable and nothing new arrived for [quiet] seconds."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            last = max((t for t, m in self.msgs if m.get("type") in ("state", "diff")), default=0.0)
            if self.screen.meta.get("stable") and time.monotonic() - last >= quiet:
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

    async def goto_main(self) -> bool:
        """The app's main screen in front (a launch may land on the bench screen)."""
        hub = self.hub
        if not await self.open_app(PKG):
            return False
        for _ in range(3):
            if hub.find(text_starts("B1 ")) is None:
                break
            since = hub.mark()
            await hub.act({"key": "back"})
            await hub.wait(lambda m: m.get("type") in ("state", "diff"), since, 2.5)
            await hub.settle(quiet=1.0)
            log(f"  key back: now at {self.where()}")
        return hub.pkg() == PKG and hub.find(text_starts("B1 ")) is None

    async def goto_bench(self) -> bool:
        hub = self.hub
        if not await self.open_app(PKG):
            return False
        if hub.find(text_starts("B1 ")) is not None:
            return True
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


def enable_from_app(adb: Adb) -> bool:
    """Turns the service on the way a person does: app button, system settings, Allow."""
    # Started the way a launcher does it, so that a later open_app brings this same task back.
    adb.shell(f"am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {PKG}/.ui.MainActivity")
    time.sleep(3)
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
    has_window = "Freefall status" in windows
    hello = hub.hello or {}
    await run.shot("pill-running")
    decide(
        ch, pill is not None and has_window,
        f"service enabled {how}; hello from “{hello.get('device')}”; status pill window "
        f"{'present' if has_window else 'MISSING'}, pill text "
        f"{'“Running”' if pill else 'not seen in the log'}",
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
    has_field = await hub.wait_screen(lambda h: h.find(lambda n: "e" in n.get("f", "")) is not None, 8)
    await hub.settle()
    if not Hub.ok(results) or not has_field:
        decide(ch, False, f"tap on the search bar answered {Hub.err(results)}; no text field appeared (screen: {hub.pkg()})")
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


async def fresh_state(hub: Hub) -> dict | None:
    """Asks for a full state and returns that message (a diff carries no `ime` or `trunc`)."""
    since = hub.mark()
    await hub.send({"v": V, "type": "get_state"})
    return await hub.wait(lambda m: m.get("type") == "state", since, 5)


def print_block(name: str, data: bytes) -> None:
    """Prints a file into the log as gzip + base64: CI artifacts cannot be fetched from everywhere."""
    text = base64.b64encode(gzip.compress(data, 9)).decode()
    log(f"-----BEGIN {name} (gzip, base64)-----")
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
        decide(keyboard, False, f"tap on the search bar answered {Hub.err(results)}; no text field appeared")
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
    if Hub.err(exact) == "bad_action":
        names = [a.get("name") for a in exact[-1].get("candidates", [])]
        ch.status, ch.detail = UNVERIFIED, f"no single app is called “Settings” on this device (candidates: {names})"
        return
    loose, shown_loose = await open_named("sETTINGS")
    await hub.act({"key": "home"})
    await hub.settle()
    unknown = await hub.act({"open_app": "No Such App 4711"})
    refused = Hub.err(unknown) == "bad_action" and isinstance(unknown[-1].get("candidates"), list)
    decide(
        ch, shown_exact and shown_loose and refused and hub.pkg() != SETTINGS_PKG,
        f"open_app “Settings” answered {Hub.err(exact)} and Settings {'opened' if shown_exact else 'did NOT open'}; "
        f"“sETTINGS” answered {Hub.err(loose)} and Settings {'opened' if shown_loose else 'did NOT open'}; "
        f"an unknown name answered {Hub.err(unknown)}"
        + (f" with {len(unknown[-1]['candidates'])} candidate(s)" if refused else " WITHOUT a candidates list"),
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
    # Getting out of Stopped is the user's call: tap the pill, then "Set to Running" in the app.
    if pill is None:
        recover.detail = "the pill's position was not logged, so it could not be tapped"
        return
    x1, y1, x2, y2 = (int(pill.group(i)) for i in range(1, 5))
    await adb.ashell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    await hub.wait_screen(lambda h: h.pkg() == PKG, 6)
    button = None
    for _ in range(5):
        await hub.send({"v": V, "type": "get_state"})
        await hub.settle(timeout=4)
        button = hub.find(text_is("Set to Running"))
        if button is not None:
            break
        await adb.ashell(f"input swipe {run.w // 2} {int(run.h * 0.7)} {run.w // 2} {int(run.h * 0.35)} 300")
        await asyncio.sleep(1.0)
    if button is None:
        decide(recover, False, f"tapping the pill did not bring up the app's “Set to Running” button (screen: {hub.pkg()})")
        return
    since = hub.mark()
    x, y = run.px(button)
    await adb.ashell(f"input tap {x} {y}")
    resumed = await hub.wait(lambda m: m.get("type") == "resumed", since, 6)
    decide(
        recover, resumed is not None,
        "a tap on the Stopped pill opened the app, and its “Set to Running” button "
        + ("set the agent running again" if resumed else "did NOT resume the agent"),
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
    token = secrets.token_hex(8)
    run.hub = Hub(token, str(run.out / "controller.jsonl"))

    service = run.add("service", "Service enabled; overlay pill shows “Running”", True)
    by_hand = run.add("enable-ui", "(extra) Service switched on from the app's button, as a person does", False)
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
    recover = run.add("recover", "(extra) From Stopped, the pill opens the app and “Set to Running” resumes", False)

    code = 0
    try:
        async with websockets.serve(run.hub.handler, "127.0.0.1", args.port, max_size=16 * 2**20):
            await asyncio.to_thread(lambda: None)
            await setup(run, args.port, token)
            await run.group("Service and pill", [service, by_hand], lambda: check_service(run, service, by_hand), 150)
            if run.hub.link is None:
                log("The app is not connected; the remaining checks cannot run.")
            else:
                await run.group("Settings state tap ids", [pushed, tapped, ids], lambda: check_settings(run, pushed, tapped, ids), 120)
                await run.group("Type into search", [typed], lambda: check_type(run, typed), 90)
                await run.group("State size", [size_home, size_ime], lambda: check_sizes(run, size_home, size_ime), 120)
                await run.group("Open app by name", [by_name], lambda: check_open_by_name(run, by_name), 90)
                await run.group("User touch pauses", [pause], lambda: check_pause(run, pause), 60)
                await run.group("Live page", [live], lambda: check_live_page(run, live), 90)
                await run.group("Confirm sheet", [confirm], lambda: check_confirm(run, confirm), 120)
                await run.group("Screen frame", [frame], lambda: check_frame(run, frame), 90)
                bench_time = 4 * (args.trials * 14 + 70) + 120
                await run.group("Benchmark", [b1, rest, web], lambda: check_bench(run, b1, rest, web), bench_time)
                if args.dump_tour or os.environ.get("FF_DUMP_TOUR"):
                    await run.group("Dump tour", [], lambda: dump_tour(run), 420)
                await run.group("Volume-down stop", [stop, recover], lambda: check_stop(run, stop, recover), 90)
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
    args = p.parse_args(argv)
    sys.exit(asyncio.run(main_async(args)))


if __name__ == "__main__":
    main()
