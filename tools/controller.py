#!/usr/bin/env python3
"""Reference controller for the Freefall harness app (protocol v1, docs/04-protocol.md).

The app connects OUT to this script over one WebSocket. Needs Python 3.11+ and the
`websockets` package only.

  python tools/controller.py serve --port 8765          REPL: print states, send actions
  python tools/controller.py bench --n 30               remote benchmark (docs/05, run B3)
  python tools/controller.py task  --port 8765          like serve, logs every message to logs/<run>.jsonl
  python tools/controller.py connect --url ws://127.0.0.1:8765   talk to the app's local server instead
  python tools/controller.py serve --demo               play the UI demo of docs/08 §12 once the app connects

REPL commands (several actions can share one batch with " ; " between them):
  tap e14 | tap 500 620          long e14 | long 500 620
  type e3 "hello" [submit]       type "hello" [submit]      (no id = focused field)
  scroll [e20] down              swipe 500 800 500 200 [250]
  key back|home|recents|notifications|quick_settings|enter
  open com.android.settings      open Gmail (the app's name)    url https://example.com
  wait 500 | wait stable         done "text" | escalate "text"
  state | show | frame [672] | highlight e9 [800] | say "text"
  confirm a18 0 yes|no | resume | stop | bench [native|webview] [n]
  dump                           (debug builds: save the raw accessibility tree to logs/raw-*.json)
  status "Step 2 of 4"           say "text" stream (append to the reply)     notice "text" [ms]
  ask "Send it?" [ms]            (a question with Allow and Cancel on the phone; the app answers)
  draw circle e9 [label]         draw pointer e22          draw arrow [x y] e14
  draw note 120 700 text         draw note e9 text         draw path 100 100 140 120 180 160 [closed]
  clear [d1 d2]                  (no ids = every drawing)   demo (the docs/08 §12 script)
  subgoal Open Display | Turn on dark theme   (work for the on-device executor; the goal follows the |)
  subgoal_model Open Display     (the same, but every step is the model's: nothing is done by the name alone)
  subgoal_cancel [s3]            (take a subgoal back; no id = whichever is in work)
  raw {"v":1,...} | help | quit
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import os
import shlex
import sys
import time
import urllib.parse
from typing import Any

V = 1
KEYS = ("back", "home", "recents", "notifications", "quick_settings", "enter")
DIRS = ("up", "down", "left", "right")
TARGET_TEXT = "TARGET"


class CommandError(ValueError):
    """A REPL line that could not be turned into a protocol message."""


# --------------------------------------------------------------------------- commands


def _is_id(tok: str) -> bool:
    return len(tok) >= 2 and tok[0] == "e" and tok[1:].isdigit() and tok[1] != "0"


def _coord(tok: str) -> int:
    try:
        v = int(tok)
    except ValueError:
        raise CommandError(f"'{tok}' is not a number") from None
    if not 0 <= v <= 1000:
        raise CommandError("coordinates are 0..1000")
    return v


def _target(args: list[str], what: str) -> Any:
    if len(args) == 1 and _is_id(args[0]):
        return args[0]
    if len(args) == 2:
        return {"x": _coord(args[0]), "y": _coord(args[1])}
    raise CommandError(f"{what} takes an element id (e14) or x y")


def parse_action(tokens: list[str]) -> dict:
    """One action in REPL form -> one action object of the protocol."""
    if not tokens:
        raise CommandError("empty action")
    cmd, args = tokens[0], tokens[1:]
    if cmd == "tap":
        return {"tap": _target(args, "tap")}
    if cmd in ("long", "long_press"):
        return {"long_press": _target(args, "long")}
    if cmd == "type":
        submit = bool(args) and args[-1] == "submit" and len(args) >= 2
        if submit:
            args = args[:-1]
        if len(args) == 2 and _is_id(args[0]):
            return {"type": {"id": args[0], "text": args[1], "submit": submit}}
        if len(args) == 1:
            return {"type": {"text": args[0], "submit": submit}}
        raise CommandError('type takes [id] "text" [submit]')
    if cmd == "scroll":
        if len(args) == 1 and args[0] in DIRS:
            return {"scroll": {"dir": args[0]}}
        if len(args) == 2 and _is_id(args[0]) and args[1] in DIRS:
            return {"scroll": {"id": args[0], "dir": args[1]}}
        raise CommandError("scroll takes [id] up|down|left|right")
    if cmd == "swipe":
        if len(args) not in (4, 5):
            raise CommandError("swipe takes x1 y1 x2 y2 [ms]")
        body = dict(zip(("x1", "y1", "x2", "y2"), (_coord(a) for a in args[:4])))
        body["ms"] = int(args[4]) if len(args) == 5 else 250
        return {"swipe": body}
    if cmd == "key":
        if len(args) != 1 or args[0] not in KEYS:
            raise CommandError("key takes one of " + ", ".join(KEYS))
        return {"key": args[0]}
    if cmd in ("open", "open_app"):
        if not args or not " ".join(args).strip():
            raise CommandError("open takes a package name or an app name")
        return {"open_app": " ".join(args)}
    if cmd in ("url", "open_url"):
        if len(args) != 1 or not args[0].lower().startswith(("http://", "https://")):
            raise CommandError("url takes an http(s) address")
        return {"open_url": args[0]}
    if cmd == "wait":
        if len(args) == 1 and args[0] == "stable":
            return {"wait": {"until": "stable"}}
        if len(args) == 1 and args[0].isdigit():
            return {"wait": {"ms": int(args[0])}}
        raise CommandError("wait takes milliseconds or 'stable'")
    if cmd == "done":
        return {"done": " ".join(args)}
    if cmd == "escalate":
        return {"escalate": " ".join(args)}
    raise CommandError(f"unknown action '{cmd}'")


def _draw_item(args: list[str], ids: "Ids") -> dict:
    """`draw <kind> …` -> one item of a draw message (docs/04, drawings)."""
    usage = "draw takes: circle <id> [label] | pointer <id> | arrow [x y] <id> | note <x y | id> <text> | path x y x y … [closed]"
    if not args:
        raise CommandError(usage)
    kind, rest = args[0], args[1:]

    def point(a: str, b: str) -> dict:
        if not (a.isdigit() and b.isdigit()) or int(a) > 1000 or int(b) > 1000:
            raise CommandError("coordinates are 0–1000")
        return {"x": int(a), "y": int(b)}

    item: dict = {"did": ids.did(), "kind": kind}
    if kind in ("circle", "pointer"):
        if not rest or not _is_id(rest[0]):
            raise CommandError(usage)
        item["target"] = rest[0]
        if kind == "circle" and len(rest) > 1:
            item["label"] = " ".join(rest[1:])
    elif kind == "arrow":
        if len(rest) == 3 and _is_id(rest[2]):
            item["from"] = point(rest[0], rest[1])
            item["target"] = rest[2]
        elif len(rest) == 1 and _is_id(rest[0]):
            item["target"] = rest[0]
        else:
            raise CommandError(usage)
    elif kind == "note":
        if len(rest) >= 2 and _is_id(rest[0]):
            item["target"] = rest[0]
            item["text"] = " ".join(rest[1:])
        elif len(rest) >= 3:
            item["at"] = point(rest[0], rest[1])
            item["text"] = " ".join(rest[2:])
        else:
            raise CommandError(usage)
    elif kind == "path":
        closed = bool(rest) and rest[-1] == "closed"
        nums = rest[:-1] if closed else rest
        if len(nums) < 4 or len(nums) % 2 or not all(n.isdigit() and int(n) <= 1000 for n in nums):
            raise CommandError(usage)
        item["pts"] = [[int(nums[i]), int(nums[i + 1])] for i in range(0, len(nums), 2)]
        item["closed"] = closed
    else:
        raise CommandError(usage)
    return item


ACTION_WORDS = {
    "tap", "long", "long_press", "type", "scroll", "swipe", "key", "open", "open_app", "url",
    "open_url", "wait", "done", "escalate",
}


class Ids:
    """Hands out action ids a1, a2, ... and frame request ids f1, f2, ..."""

    def __init__(self) -> None:
        self.a = 0
        self.f = 0
        self.d = 0
        self.s = 0
        self.q = 0

    def sg(self) -> str:
        self.s += 1
        return f"s{self.s}"

    def did(self) -> str:
        self.d += 1
        return f"d{self.d}"

    def aid(self) -> str:
        self.a += 1
        return f"a{self.a}"

    def req(self) -> str:
        self.f += 1
        return f"f{self.f}"

    def qid(self) -> str:
        self.q += 1
        return f"q{self.q}"


def parse_command(line: str, ids: Ids, seq: int | None = None) -> dict | None:
    """A REPL line -> a controller message, or None for an empty line.

    Raises CommandError for anything that does not parse.
    """
    line = line.strip()
    if not line:
        return None
    if line.startswith("raw "):
        try:
            msg = json.loads(line[4:])
        except json.JSONDecodeError as e:
            raise CommandError(f"raw: {e}") from None
        if not isinstance(msg, dict):
            raise CommandError("raw takes a JSON object")
        return msg
    try:
        tokens = shlex.split(line)
    except ValueError as e:
        raise CommandError(str(e)) from None
    cmd, args = tokens[0], tokens[1:]

    if cmd in ACTION_WORDS:
        actions, cur = [], []
        for tok in tokens + [";"]:
            if tok == ";":
                if cur:
                    actions.append(parse_action(cur))
                cur = []
            else:
                cur.append(tok)
        if not 1 <= len(actions) <= 8:
            raise CommandError("a batch holds 1 to 8 actions")
        msg = {"v": V, "type": "act", "aid": ids.aid(), "actions": actions}
        if seq is not None:
            msg["seq"] = seq
        return msg
    if cmd == "state":
        return {"v": V, "type": "get_state"}
    if cmd == "dump":
        return {"v": V, "type": "dump_raw"}
    if cmd == "frame":
        side = int(args[0]) if args else 672
        return {"v": V, "type": "get_frame", "req": ids.req(), "max_side": side}
    if cmd == "highlight":
        if not args or not _is_id(args[0]):
            raise CommandError("highlight takes an element id [ms]")
        return {"v": V, "type": "highlight", "id": args[0], "ms": int(args[1]) if len(args) > 1 else 800}
    if cmd == "say":
        # A last word "stream" appends to the reply on the bar instead of replacing it.
        if len(args) > 1 and args[-1] == "stream":
            return {"v": V, "type": "say", "text": " ".join(args[:-1]), "stream": True}
        return {"v": V, "type": "say", "text": " ".join(args)}
    if cmd == "status":
        if not args:
            raise CommandError("status takes a text")
        return {"v": V, "type": "status", "text": " ".join(args)}
    if cmd in ("subgoal", "subgoal_model"):
        # Work for the on-device executor (docs/09 §3): "subgoal <what to do> [| <the overall goal>]".
        # subgoal_model: every step is the model's, also for a step the app could carry out
        # by the name in it (docs/04, "mode").
        text = line.split(None, 1)[1].strip() if len(line.split(None, 1)) > 1 else ""
        sub, _, goal = text.partition("|")
        if not sub.strip():
            raise CommandError(f"{cmd} takes a text, and the overall goal after a |")
        mode = {"mode": "model"} if cmd == "subgoal_model" else {}
        return {"v": V, "type": "subgoal", "sg": ids.sg(), "subgoal": sub.strip(), "goal": goal.strip() or sub.strip(), **mode}
    if cmd == "subgoal_cancel":
        if len(args) > 1:
            raise CommandError("subgoal_cancel takes one id, or none")
        return {"v": V, "type": "subgoal_cancel", "sg": args[0] if args else ""}
    if cmd == "notice":
        if not args:
            raise CommandError("notice takes a text [ms]")
        if len(args) > 1 and args[-1].isdigit():
            return {"v": V, "type": "notice", "text": " ".join(args[:-1]), "ms": int(args[-1])}
        return {"v": V, "type": "notice", "text": " ".join(args)}
    if cmd == "ask":
        # A question for the user (docs/04): the app shows it with Allow and Cancel and sends `answer`.
        if not args:
            raise CommandError("ask takes a text [ms]")
        if len(args) > 1 and args[-1].isdigit():
            return {"v": V, "type": "ask", "qid": ids.qid(), "text": " ".join(args[:-1]), "ms": int(args[-1])}
        return {"v": V, "type": "ask", "qid": ids.qid(), "text": " ".join(args)}
    if cmd == "draw":
        return {"v": V, "type": "draw", "items": [_draw_item(args, ids)]}
    if cmd == "clear":
        return {"v": V, "type": "clear", "dids": args} if args else {"v": V, "type": "clear"}
    if cmd == "confirm":
        if len(args) != 3 or args[2] not in ("yes", "no", "ok", "true", "false"):
            raise CommandError("confirm takes <aid> <index> yes|no")
        return {"v": V, "type": "confirm", "aid": args[0], "i": int(args[1]), "ok": args[2] in ("yes", "ok", "true")}
    if cmd == "resume":
        return {"v": V, "type": "resume"}
    if cmd == "stop":
        return {"v": V, "type": "stop"}
    if cmd == "bench":
        variant = args[0] if args else "native"
        if variant not in ("native", "webview"):
            raise CommandError("bench takes native|webview [n]")
        return {"v": V, "type": "bench_start", "variant": variant, "n": int(args[1]) if len(args) > 1 else 30, "mode": "remote"}
    raise CommandError(f"unknown command '{cmd}' (try help)")


# --------------------------------------------------------------------------- screen model


class Screen:
    """The controller's copy of the phone screen, kept current from `state` and `diff`."""

    def __init__(self) -> None:
        self.seq: int | None = None
        self.meta: dict = {}
        self.nodes: dict[str, dict] = {}

    def apply(self, msg: dict) -> bool:
        """Returns False when a diff does not continue what we have (send get_state)."""
        if msg.get("type") == "state":
            self.seq = msg["seq"]
            self.meta = {k: msg.get(k) for k in ("pkg", "act", "ime", "rot", "stable", "loading", "n", "trunc")}
            self.nodes = {n["id"]: dict(n) for n in msg.get("nodes", [])}
            return True
        if msg.get("type") == "diff":
            if self.seq is None or msg.get("base") != self.seq:
                return False
            for node_id in msg.get("rm", []):
                self.nodes.pop(node_id, None)
            for n in msg.get("add", []):
                self.nodes[n["id"]] = dict(n)
            for n in msg.get("chg", []):
                cur = self.nodes.setdefault(n["id"], {"id": n["id"]})
                for k, v in n.items():
                    if v == "" and k in ("t", "d", "rid", "f"):
                        cur.pop(k, None)  # the field became empty
                    else:
                        cur[k] = v
            self.seq = msg["seq"]
            self.meta["stable"] = msg.get("stable")
            self.meta["loading"] = msg.get("loading")
            self.meta["n"] = len(self.nodes)
            return True
        return True

    def find_text(self, text: str) -> str | None:
        for node_id, n in self.nodes.items():
            if n.get("t") == text:
                return node_id
        return None

    def render(self) -> str:
        m = self.meta
        head = (
            f"#{self.seq} {m.get('pkg', '?')}{m.get('act') or ''} n={len(self.nodes)}"
            f"{' stable' if m.get('stable') else ' moving'}{' loading' if m.get('loading') else ''}"
            f"{' ime' if m.get('ime') else ''}{' trunc' if m.get('trunc') else ''}"
            f" ~{screen_tokens({'pkg': m.get('pkg') or '', 'trunc': m.get('trunc'), 'nodes': list(self.nodes.values())})} tok"
        )
        return "\n".join([head] + ["  " + node_line(n) for n in self.nodes.values()])


def node_line(n: dict) -> str:
    label = n.get("t") or n.get("d") or ""
    rid = f" #{n['rid']}" if n.get("rid") else ""
    b = n.get("b")
    box = f" [{b[0]},{b[1]} {b[2]},{b[3]}]" if b else ""
    win = f" w{n['w']}" if "w" in n else ""
    return f"{n['id']:<5} {n.get('r', '?'):<5} {n.get('f', ''):<5} {label!r}{rid}{box}{win}"


def describe(msg: dict, screen: Screen) -> str:
    """One readable block for a message from the app."""
    t = msg.get("type")
    if t == "state":
        return screen.render()
    if t == "diff":
        parts = [f"#{msg.get('seq')} diff of #{msg.get('base')}{' stable' if msg.get('stable') else ' moving'}"]
        parts += ["  + " + node_line(n) for n in msg.get("add", [])]
        parts += ["  ~ " + json.dumps(n, ensure_ascii=False) for n in msg.get("chg", [])]
        parts += ["  - " + i for i in msg.get("rm", [])]
        return "\n".join(parts)
    if t == "answer":
        return f"answer to {msg.get('qid')}: {'yes' if msg.get('ok') else 'no'} (by {msg.get('by')})"
    if t == "action_result":
        took = (msg.get("t_exec_end_ns", 0) - msg.get("t_recv_ns", 0)) / 1e6
        settle = msg.get("t_next_stable_ns")
        extra = f", settled +{(settle - msg['t_exec_end_ns']) / 1e6:.0f} ms" if settle else ""
        hint = "  (the user touched the phone: send 'resume' 2 s after the last touch)" if msg.get("err") == "paused" else ""
        if "candidates" in msg:  # an open_app by name that matched no app, or several
            names = ", ".join(f"{a.get('name')} ({a.get('pkg')})" for a in msg["candidates"]) or "none"
            hint += f"  (apps with a name like that: {names})"
        return f"result {msg.get('aid')}[{msg.get('i')}] {'ok' if msg.get('ok') else msg.get('err')} in {took:.1f} ms{extra}{hint}"
    if t == "frame":
        if "err" in msg:
            return f"frame {msg.get('req')}: {msg['err']}"
        return f"frame {msg.get('req')}: {msg.get('w')}x{msg.get('h')} jpeg, {len(msg.get('jpeg_b64', '')) * 3 // 4} bytes"
    if t == "user_text":
        return f"the user typed: {msg.get('text')}"
    if t == "exec_status":
        model = f" ({msg.get('model')})" if msg.get("model") else ""
        return f"on-device executor {msg.get('state')}: {msg.get('detail')}{model}"
    if t == "exec_step":
        return (
            f"executor step {msg.get('step')} of {msg.get('sg')}: {msg.get('prompt_tokens')} prompt tokens, "
            f"{msg.get('cached_tokens')} cached, prefill {msg.get('prefill_ms')} ms, generate {msg.get('generate_ms')} ms, "
            f"total {msg.get('total_ms')} ms{'' if msg.get('ok') else ' (action refused)'}: {msg.get('out')}"
        )
    if t == "exec_end":
        text = f": {msg.get('text')}" if msg.get("text") else ""
        return f"executor ended {msg.get('sg')} after {msg.get('steps')} step(s), {msg.get('result')}{text}"
    if t == "user_voice":
        return f"microphone {msg.get('state')}"
    if t == "draw_closed":
        return f"drawing {msg.get('did')} closed by the {msg.get('by')}"
    if t == "draw_gone":
        return f"drawing {msg.get('did')} gone: {msg.get('why')}"
    if t == "reset_memory":
        return "the user asked to reset memory"
    if t == "raw":
        return f"raw tree of #{msg.get('seq')}: {len(msg.get('dump', {}).get('windows', []))} window(s)"
    if t == "hello":
        return f"hello from {msg.get('device')} app {msg.get('app')} {msg.get('w')}x{msg.get('h')}"
    return json.dumps(msg, ensure_ascii=False)


# --------------------------------------------------------------------------- benchmark maths


def screen_tokens(state: dict) -> int:
    """Size of a `state` as the on-device model reads it (docs/09 §1): the screen object
    `{"pkg","n","trunc","nodes"}` as compact JSON, at about 4 characters per token."""
    nodes = state.get("nodes", [])
    screen = {"pkg": state.get("pkg", ""), "n": len(nodes), "trunc": bool(state.get("trunc")), "nodes": nodes}
    return -(-len(json.dumps(screen, separators=(",", ":"), ensure_ascii=False)) // 4)


def percentile(values: list[float], p: float) -> float:
    """Linear interpolation between closest ranks (same as the app's BenchStats)."""
    s = sorted(values)
    if len(s) == 1:
        return s[0]
    rank = p / 100 * (len(s) - 1)
    lo = int(rank)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (rank - lo)


def bench_table(rows: list[dict]) -> str:
    """Median/p90 of the derived columns of docs/05, first trial and failures left out."""
    if not rows:
        return "no trials"
    first = min(r["trial"] for r in rows)
    used = [r for r in rows if r.get("ok", True) and r["trial"] != first]
    if not used:
        return f"no successful trials ({len(rows)} run)"
    cols = {
        "event_lag": [r["t_event_ns"] - r["t_visible_ns"] for r in used],
        "build": [r["t_ready_ns"] - r["t_event_ns"] for r in used],
        "decide": [r["t_recv_ns"] - r["t_ready_ns"] for r in used],
        "act": [r["t_clicked_ns"] - r["t_recv_ns"] for r in used],
        "total": [r["t_clicked_ns"] - r["t_visible_ns"] for r in used],
    }
    lines = [
        f"trials used: {len(used)} of {len(rows)} (first trial discarded as warm-up)",
        f"{'stage':<10} {'median ms':>10} {'p90 ms':>10}",
    ]
    for name, ns in cols.items():
        lines.append(f"{name:<10} {percentile(ns, 50) / 1e6:>10.1f} {percentile(ns, 90) / 1e6:>10.1f}")
    return "\n".join(lines)


# --------------------------------------------------------------------------- transport


class Link:
    """One connected app: its socket, screen copy and optional JSONL log."""

    def __init__(self, ws: Any, log_path: str | None = None) -> None:
        self.ws = ws
        self.screen = Screen()
        self.ids = Ids()
        self.frames = 0
        self.log = open(log_path, "a", encoding="utf-8") if log_path else None
        # The latest action_result per action id, for scripts that wait for one.
        self.results: dict[str, dict] = {}

    def _log(self, direction: str, msg: dict) -> None:
        if self.log:
            slim = {k: (f"<{len(v)} chars>" if k == "jpeg_b64" else v) for k, v in msg.items()}
            self.log.write(json.dumps({"t_ms": int(time.time() * 1000), "dir": direction, "msg": slim}, ensure_ascii=False) + "\n")
            self.log.flush()

    async def send(self, msg: dict) -> None:
        self._log("out", msg)
        await self.ws.send(json.dumps(msg, separators=(",", ":"), ensure_ascii=False))

    def receive(self, raw: str | bytes) -> dict | None:
        try:
            msg = json.loads(raw)
        except (json.JSONDecodeError, UnicodeDecodeError):
            return None
        if not isinstance(msg, dict):
            return None
        self._log("in", msg)
        if msg.get("type") == "action_result" and isinstance(msg.get("aid"), str):
            self.results[msg["aid"]] = msg
        return msg

    def save_frame(self, msg: dict, directory: str = "logs") -> str | None:
        if "jpeg_b64" not in msg:
            return None
        os.makedirs(directory, exist_ok=True)
        self.frames += 1
        path = os.path.join(directory, f"frame-{int(time.time())}-{self.frames}.jpg")
        with open(path, "wb") as f:
            f.write(base64.b64decode(msg["jpeg_b64"]))
        return path

    def save_raw(self, msg: dict, directory: str = "logs") -> str | None:
        """Saves the answer to `dump` (the tree behind a state) as one JSON file."""
        if "dump" not in msg:
            return None
        os.makedirs(directory, exist_ok=True)
        path = os.path.join(directory, f"raw-{int(time.time())}-seq{msg.get('seq')}.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(msg["dump"], f, separators=(",", ":"), ensure_ascii=False)
        return path

    def close(self) -> None:
        if self.log:
            self.log.close()


def _websockets() -> Any:
    try:
        import websockets  # noqa: PLC0415
    except ImportError:
        sys.exit("This script needs the 'websockets' package:  python -m pip install websockets")
    return websockets


async def _expect_hello(link: Link, token: str | None) -> dict | None:
    """The app speaks first. Returns the hello, or None when it is missing or the token is wrong."""
    try:
        raw = await asyncio.wait_for(link.ws.recv(), timeout=10)
    except Exception:  # noqa: BLE001 - timeout or closed socket
        return None
    msg = link.receive(raw)
    if not msg or msg.get("type") != "hello" or msg.get("v") != V:
        return None
    if token and msg.get("token") != token:
        print("refused a connection: wrong token", flush=True)
        return None
    return msg


async def _stdin_lines() -> Any:
    loop = asyncio.get_running_loop()
    while True:
        line = await loop.run_in_executor(None, sys.stdin.readline)
        if not line:
            return
        yield line


async def _pump(link: Link, on_message: Any) -> None:
    """Reads app messages until the socket closes. Keeps the screen copy current."""
    async for raw in link.ws:
        msg = link.receive(raw)
        if msg is None:
            continue
        if msg.get("type") in ("state", "diff") and not link.screen.apply(msg):
            await link.send({"v": V, "type": "get_state"})  # we missed the base of this diff
            continue
        await on_message(msg)


async def repl_session(link: Link, quiet_states: bool = False, demo: bool = False) -> None:
    """Interactive session: print what the app says, send what the user types.
    [demo] plays the UI demo once before reading commands."""

    async def show(msg: dict) -> None:
        if msg.get("type") == "frame":
            path = link.save_frame(msg)
            print(describe(msg, link.screen) + (f" -> {path}" if path else ""), flush=True)
        elif msg.get("type") == "raw":
            print(f"raw tree of #{msg.get('seq')} -> {link.save_raw(msg)}", flush=True)
        elif not (quiet_states and msg.get("type") in ("state", "diff")):
            print(describe(msg, link.screen), flush=True)

    async def typing() -> None:
        async for line in _stdin_lines():
            word = line.strip()
            if word in ("quit", "exit"):
                return
            if word == "help":
                print(__doc__)
                continue
            if word == "show":
                print(link.screen.render())
                continue
            if word == "demo":
                await run_demo(link)
                continue
            try:
                msg = parse_command(line, link.ids, link.screen.seq)
            except CommandError as e:
                print(f"? {e}")
                continue
            if msg:
                await link.send(msg)

    reader = asyncio.create_task(_pump(link, show))
    if demo:
        player = asyncio.create_task(run_demo(link))
        player.add_done_callback(lambda t: t.cancelled() or t.exception())
    writer = asyncio.create_task(typing())
    done, pending = await asyncio.wait({reader, writer}, return_when=asyncio.FIRST_COMPLETED)
    for task in pending:
        task.cancel()
    for task in done:
        if task.exception() and not isinstance(task.exception(), asyncio.CancelledError):
            print(f"connection ended: {task.exception()}")


def demo_target(screen: Screen) -> dict | None:
    """The element the demo points at: the first switch on the screen, else the first thing that can be tapped."""
    nodes = list(screen.nodes.values())
    for n in nodes:
        if n.get("r") == "sw":
            return n
    for n in nodes:
        if "c" in n.get("f", "") and "e" not in n.get("f", ""):
            return n
    return None


async def run_demo(link: Link, say: Any = print, pause: float = 3.0) -> bool:
    """The script of docs/08 §12, to see the UI work without a planner: a status line, a
    streamed reply, a circle around the first switch, three seconds, the circle cleared, a tap
    on that switch, a note and a notice. Something else must keep reading the socket.
    Returns False when the screen has nothing to point at."""
    for _ in range(100):
        if link.screen.seq is not None:
            break
        await asyncio.sleep(0.1)
    await link.send({"v": V, "type": "status", "text": "Demo · step 1 of 4 · finding a switch"})
    words = "This is Freefall's demo. ", "I'll circle a switch, ", "wait three seconds, ", "then tap it for you."
    for i, part in enumerate(words):
        await link.send({"v": V, "type": "say", "text": part, "stream": i > 0})
        await asyncio.sleep(0.35)
    target = demo_target(link.screen)
    if target is None:
        await link.send({"v": V, "type": "say", "text": "There is nothing to tap on this screen. Open Settings > Display and run the demo again."})
        say("demo: no switch and nothing clickable on this screen")
        return False
    did = link.ids.did()
    await link.send({"v": V, "type": "status", "text": "Demo · step 2 of 4 · showing it"})
    await link.send({"v": V, "type": "draw", "items": [{"did": did, "kind": "circle", "target": target["id"], "label": "This one"}]})
    say(f"demo: circled {target['id']} ({node_line(target)})")
    await asyncio.sleep(pause)
    await link.send({"v": V, "type": "clear", "dids": [did]})
    await link.send({"v": V, "type": "status", "text": "Demo · step 3 of 4 · tapping it"})
    aid = link.ids.aid()
    act: dict = {"v": V, "type": "act", "aid": aid, "actions": [{"tap": target["id"]}]}
    if link.screen.seq is not None:
        act["seq"] = link.screen.seq
    await link.send(act)
    for _ in range(100):
        if aid in link.results:
            break
        await asyncio.sleep(0.1)
    result = link.results.get(aid)
    say("demo: tap " + ("answered " + str(result.get("err") or "ok") if result else "got no answer"))
    await link.send({"v": V, "type": "status", "text": "Demo · step 4 of 4 · done"})
    await link.send({"v": V, "type": "say", "text": "Done. I tapped it." if result and result.get("ok") else "The tap did not go through."})
    await link.send({"v": V, "type": "draw", "items": [{
        "did": link.ids.did(), "kind": "note", "at": {"x": 60, "y": 760},
        "text": "A note stays until you close it with its X, or the controller clears it.",
    }]})
    await link.send({"v": V, "type": "notice", "text": "20% of this week's usage", "ms": 20000})
    say("demo: finished")
    return True


async def bench_session(link: Link, variant: str, n: int, debounce_ms: int | None = None) -> list[dict]:
    """Remote benchmark: tap TARGET the moment a state shows it. Returns the app's bench rows."""
    rows: list[dict] = []
    armed = True
    finished = asyncio.Event()
    start = {"v": V, "type": "bench_start", "variant": variant, "n": n, "mode": "remote"}
    if debounce_ms is not None:
        start["debounce_ms"] = debounce_ms  # not in docs/04, see docs/DEVIATIONS.md
    await link.send(start)

    async def on_message(msg: dict) -> None:
        nonlocal armed
        t = msg.get("type")
        if t in ("state", "diff"):
            target = link.screen.find_text(TARGET_TEXT)
            if target is None:
                armed = True
            elif armed:
                armed = False
                await link.send({"v": V, "type": "act", "aid": link.ids.aid(), "seq": link.screen.seq, "actions": [{"tap": target}]})
        elif t == "bench":
            rows.append(msg)
            total = (msg["t_clicked_ns"] - msg["t_visible_ns"]) / 1e6 if msg.get("ok", True) else float("nan")
            print(f"trial {msg.get('trial')}: {total:.1f} ms", flush=True)
            if len(rows) >= n:
                finished.set()
        elif t in ("paused", "stopped", "error"):
            print(describe(msg, link.screen), flush=True)

    reader = asyncio.create_task(_pump(link, on_message))
    waiter = asyncio.create_task(finished.wait())
    await asyncio.wait({reader, waiter}, return_when=asyncio.FIRST_COMPLETED)
    reader.cancel()
    waiter.cancel()
    return rows


async def run_server(args: argparse.Namespace) -> None:
    ws_lib = _websockets()
    busy = asyncio.Lock()
    stop = asyncio.Event()

    async def handler(ws: Any, _path: Any = None) -> None:
        if busy.locked():
            await ws.close(1013, "one app at a time")
            return
        async with busy:
            log_path = None
            if args.mode == "task":
                os.makedirs("logs", exist_ok=True)
                log_path = os.path.join("logs", f"{args.run or time.strftime('%Y%m%d-%H%M%S')}.jsonl")
            link = Link(ws, log_path)
            try:
                hello = await _expect_hello(link, args.token)
                if hello is None:
                    await ws.close(1008, "hello expected")
                    return
                print(describe(hello, link.screen), flush=True)
                if log_path:
                    print(f"logging to {log_path}", flush=True)
                if args.mode == "bench":
                    rows = await bench_session(link, args.variant, args.n, getattr(args, "debounce", None))
                    print(bench_table(rows), flush=True)
                    stop.set()
                else:
                    await repl_session(link, quiet_states=args.quiet, demo=getattr(args, "demo", False))
                    stop.set()
            finally:
                link.close()

    async with ws_lib.serve(handler, args.host, args.port, max_size=16 * 2**20):
        print(f"waiting for the app on ws://{args.host}:{args.port} (set this URL in the app)", flush=True)
        await stop.wait()


async def run_client(args: argparse.Namespace) -> None:
    ws_lib = _websockets()
    url = args.url
    if args.token:
        url += ("&" if "?" in url else "?") + "token=" + urllib.parse.quote(args.token, safe="")
    async with ws_lib.connect(url, max_size=16 * 2**20) as ws:
        link = Link(ws)
        hello = await _expect_hello(link, None)
        if hello is None:
            print("no hello from the app")
            return
        print(describe(hello, link.screen), flush=True)
        await repl_session(link, quiet_states=args.quiet, demo=args.demo)


def main(argv: list[str] | None = None) -> None:
    p = argparse.ArgumentParser(description="Reference controller for the Freefall harness app")
    sub = p.add_subparsers(dest="mode", required=True)
    for name in ("serve", "bench", "task"):
        s = sub.add_parser(name)
        s.add_argument("--host", default="0.0.0.0", help="address to listen on (default: all interfaces)")
        s.add_argument("--port", type=int, default=8765)
        s.add_argument("--token", default=None, help="refuse apps whose hello carries another token")
        s.add_argument("--quiet", action="store_true", help="do not print states and diffs")
        if name == "bench":
            s.add_argument("--n", type=int, default=30)
            s.add_argument("--variant", choices=("native", "webview"), default="native")
            s.add_argument("--debounce", type=int, default=None, help="debounce in ms for this run (default: the app's setting)")
        if name == "task":
            s.add_argument("--run", default=None, help="name of the log file, logs/<run>.jsonl")
        if name != "bench":
            s.add_argument("--demo", action="store_true", help="play the UI demo of docs/08 §12 when the app connects")
    c = sub.add_parser("connect")
    c.add_argument("--url", default="ws://127.0.0.1:8765")
    c.add_argument("--token", default=None)
    c.add_argument("--quiet", action="store_true")
    c.add_argument("--demo", action="store_true", help="play the UI demo of docs/08 §12 after connecting")
    args = p.parse_args(argv)
    try:
        asyncio.run(run_client(args) if args.mode == "connect" else run_server(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
