#!/usr/bin/env python3
"""A bridge between the Freefall app and a planner "brain".

The app speaks the protocol of docs/04-protocol.md. The brain is the server of
the open-source desktop agent that is also called Freefall
(github.com/walidboulanouar/freefall, MIT): a planner model, a fast decision
model and a safety gate behind one WebSocket, with a protocol of its own
(`protocol/freefall-protocol.v1.json` there). This script sits between the two
and translates, so that brain can plan for the phone (docs/13-brain-bridge.md).

  python tools/brain_bridge.py --port 8766
        the app dials this port (enter ws://<this computer>:8766 in the app's
        developer settings); the bridge dials the brain on this computer
  python tools/brain_bridge.py --port 8766 --text "turn on dark theme"
        send one request as if it was typed on the phone, leave when the brain
        has finished it (exit code 0: done, 1: stopped)

What goes where:

  app                          bridge                         brain
  hello                   ->   session.create
  state, diff             ->   screen frame (JPEG) + media.frame.meta + ax.elements
  user_text               ->   input.text.append
  act                     <-   computer.commands (one line per command)
  action_result           ->   computer.command.results
  paused, stopped         ->   computer.input.nack
  say, status, notice     <-   say, computer.label.updated, error
  ask                     <-   confirm.request
  answer                  ->   confirm.reply
  draw, clear             <-   drawing lines (box, arrow, label, step, point, ...)

Needs the 'websockets' package and nothing else.
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import os
import re
import struct
import sys
import time
from dataclasses import dataclass, field
from typing import Any

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from controller import Screen  # noqa: E402  the same copy of the phone screen the console keeps

V = 1
# The brain's media header: kind (1 = screen frame), client time in seconds, frame number.
MEDIA_HEADER = struct.Struct(">BdI")
SCREEN_FRAME = 1
MAX_ELEMENTS = 150  # what the brain's prompt may carry
MAX_TEXT = 200
GRID = 1000  # the app's coordinates: 0-1000 on both axes
DEFAULT_BRAIN = "ws://127.0.0.1:8765/v1/session"
DEFAULT_PORT = 8766  # the brain and tools/controller.py both default to 8765
DEFAULT_FRAME_SIDE = 672
MAX_STEP_TEXT = 200  # a `do` step, as the brain allows it
# How long the model on the phone gets for one step. The brain waits 150 s for the answer to a
# `do` line (patch 0002); the bridge takes the step back before that.
STEP_SECONDS = 120.0


class Unsupported(ValueError):
    """A line the phone has no action for. `code` is what the brain is told."""

    def __init__(self, reason: str, code: str = "bad_command") -> None:
        super().__init__(reason)
        self.code = code


# --------------------------------------------------------------------------- the brain's lines

VERB_ALIASES = {
    "doubleclick": "double",
    "double_click": "double",
    "dblclick": "double",
    "rightclick": "click",
    "right_click": "click",
    "mouse_move": "move",
    "hover": "move",
    "key": "press",
    "hotkey": "press",
    "keypress": "press",
    "sleep": "wait",
    "finish": "done",
    "write": "type",
}
STRING_VERBS = {"type", "say", "done", "note", "open", "point"}
# Lines that draw on the screen and never act (the brain's `x-draw`).
DRAW_VERBS = {"box", "highlight", "circle", "ellipse", "arrow", "line", "stroke", "step", "label", "card", "text",
              "pen", "marker", "erase", "clear", "answer"}
_NUM = r"-?\d+(?:\.\d+)?"
_ELEMENT = re.compile(r"#(\d{1,6})\b(.*)$", re.S)


@dataclass
class Line:
    """One command line of the brain, parsed."""

    verb: str
    args: dict[str, Any] = field(default_factory=dict)
    raw: str = ""


def unquote(text: str) -> str:
    """The text of a quoted string as the brain writes it (\\n, \\t, \\", \\\\)."""
    s = text.strip()
    if len(s) >= 2 and s[0] == s[-1] and s[0] in "\"'":
        s = s[1:-1]
        out, i = [], 0
        while i < len(s):
            ch = s[i]
            if ch == "\\" and i + 1 < len(s):
                nxt = s[i + 1]
                out.append({"n": "\n", "t": "\t", '"': '"', "'": "'", "\\": "\\"}.get(nxt, "\\" + nxt))
                i += 2
                continue
            out.append(ch)
            i += 1
        return "".join(out)
    return s


def _nums(tokens: list[str], n: int, what: str) -> list[int]:
    if len(tokens) < n or not all(re.fullmatch(_NUM, t) for t in tokens[:n]):
        raise Unsupported(f"{what}: {n} numbers expected")
    return [round(float(t)) for t in tokens[:n]]


def parse_line(line: str) -> Line:
    """Reads a line as the brain sends it in `computer.commands`.

    The brain has parsed and checked the line already; what arrives is the model's own
    wording, so the same loose forms are read here: `click 10,20`, `rightclick 10 20`,
    `key return`, single quotes.
    """
    raw = line.strip()
    m = re.match(r"([A-Za-z_]+)\b(.*)$", raw, re.S)
    if not m:
        raise Unsupported(f"not a command: {raw[:60]!r}")
    word = m.group(1).lower()
    verb = VERB_ALIASES.get(word, word)
    rest = m.group(2).strip()
    if verb == "ink":  # an optional prefix of drawing lines
        sub = re.match(r"([A-Za-z_]+)\b(.*)$", rest, re.S)
        if not sub:
            raise Unsupported("ink without a shape")
        verb, rest = sub.group(1).lower(), sub.group(2).strip()

    if verb in DRAW_VERBS or (verb == "point" and re.match(rf"#\d|{_NUM}", rest)):
        return Line("draw", {"shape": verb, **parse_draw(rest)}, raw)

    if verb == "focus" or (verb in {"press", "click", "type"} and rest.startswith("#")):
        em = _ELEMENT.match(rest)
        if not em:
            raise Unsupported(f"{verb} needs #N")
        n, tail = int(em.group(1)), em.group(2).strip()
        if tail.startswith(":"):
            tail = tail[1:].strip()
        if verb == "type":
            return Line("el_type", {"n": n, "text": unquote(tail)}, raw)
        return Line("el_focus" if verb == "focus" else "el_press", {"n": n}, raw)

    if verb in STRING_VERBS and not (verb == "point" and re.match(_NUM, rest)):
        if rest.startswith(":"):
            rest = rest[1:].strip()
        return Line(verb, {"text": unquote(rest)}, raw)

    if verb == "do":  # a step for the model on the phone (brain patch 0002)
        if rest.startswith(":"):
            rest = rest[1:].strip()
        text = " ".join(unquote(rest).split())
        if not text:
            raise Unsupported("do needs a step")
        return Line("do", {"text": text[:MAX_STEP_TEXT]}, raw)

    tokens = [t for t in re.split(r"[\s,]+", rest) if t]
    if verb in {"move", "double"}:
        x, y = _nums(tokens, 2, verb)
        return Line(verb, {"x": x, "y": y}, raw)
    if verb == "click":
        x, y = _nums(tokens, 2, verb)
        button = "right" if word in {"rightclick", "right_click"} else "left"
        count = 1
        for t in tokens[2:]:
            tl = t.lower()
            if tl in {"left", "right", "middle"}:
                button = tl
            elif re.fullmatch(r"x[1-3]", tl):
                count = int(tl[1:])
        return Line("click", {"x": x, "y": y, "button": button, "count": count}, raw)
    if verb == "drag":
        x1, y1, x2, y2 = _nums(tokens, 4, verb)
        return Line("drag", {"x1": x1, "y1": y1, "x2": x2, "y2": y2}, raw)
    if verb == "scroll":
        x, y, dx, dy = _nums(tokens, 4, verb)
        return Line("scroll", {"x": x, "y": y, "dx": dx, "dy": dy}, raw)
    if verb == "press":
        if not tokens:
            raise Unsupported("press needs a key")
        combo = rest.replace(" ", "") if "+" in rest else tokens[0]
        return Line("press", {"keys": [k.lower() for k in combo.split("+") if k]}, raw)
    if verb == "wait":
        (ms,) = _nums(tokens, 1, verb)
        return Line("wait", {"ms": ms}, raw)
    if verb in {"hold", "release", "inspect", "copy", "task"}:
        return Line(verb, {"rest": rest}, raw)
    return Line(verb, {"rest": rest}, raw)


def parse_draw(rest: str) -> dict[str, Any]:
    """The parts of a drawing line after its verb: numbers, an element number, the quoted
    text, and the options the phone has a use for (`@id`, `keep`). Colours, widths, speeds
    and icons are read and dropped."""
    text = None
    m = re.search(r"""(["'])((?:\\.|(?!\1).)*)\1""", rest, re.S)
    if m:
        text = unquote(m.group(0))
        rest = rest[: m.start()] + " " + rest[m.end():]
    out: dict[str, Any] = {"nums": [], "n": None, "text": text, "id": None, "keep": False}
    for token in re.split(r"[\s,]+", rest):
        if not token:
            continue
        if re.fullmatch(_NUM, token):
            out["nums"].append(round(float(token)))
        elif re.fullmatch(r"#\d{1,6}", token):
            out["n"] = int(token[1:])
        elif re.fullmatch(r"@[A-Za-z0-9_-]{1,24}", token):
            out["id"] = token[1:]
        elif token.lower() == "keep":
            out["keep"] = True
    return out


# --------------------------------------------------------------------------- elements

# The brain names roles as macOS does; it shows them to the model without the "AX".
ROLE_TO_AX = {
    "btn": "AXButton",
    "edit": "AXTextField",
    "sw": "AXCheckBox",
    "chk": "AXCheckBox",
    "tab": "AXTab",
    "list": "AXScrollArea",
    "img": "AXImage",
    "txt": "AXStaticText",
}
_ACTS_ON = set("clek")  # flags of a node something can be done with


def _text(v: Any) -> str:
    return " ".join(str(v).split())[:MAX_TEXT] if isinstance(v, str) else ""


def _usable(node: dict) -> bool:
    flags = node.get("f") or ""
    if node.get("r") == "ime":
        return False  # the keyboard's area: not a target (docs/04)
    if "p" in flags:
        return False  # a password field is never listed, with or without text
    b = node.get("b")
    return isinstance(b, list) and len(b) == 4 and b[2] > b[0] and b[3] > b[1]


def element_table(nodes: list[dict], width: int, height: int, limit: int = MAX_ELEMENTS) -> tuple[list[dict], dict[int, str], bool]:
    """The app's nodes as the brain's element table.

    Returns the elements, which of the app's ids each number stands for, and whether
    some were left out. Numbers run from 1 in the app's own order. Bounds go from the
    app's 0-1000 grid to the pixels of a frame of `width` x `height`.
    When there are more than `limit`, plain text goes before anything that can be acted on.
    """
    usable = [n for n in nodes if _usable(n)]
    truncated = len(usable) > limit
    if truncated:
        keep = [n for n in usable if _ACTS_ON & set(n.get("f") or "")][:limit]
        room = limit - len(keep)
        chosen = {id(n) for n in keep}
        for n in usable:
            if room <= 0:
                break
            if id(n) not in chosen:
                chosen.add(id(n))
                room -= 1
        usable = [n for n in usable if id(n) in chosen]
    elements: list[dict] = []
    ids: dict[int, str] = {}
    for number, node in enumerate(usable, start=1):
        x1, y1, x2, y2 = node["b"]
        x, y = round(x1 * width / GRID), round(y1 * height / GRID)
        el: dict[str, Any] = {
            "n": number,
            "role": ROLE_TO_AX.get(node.get("r") or "", "AXGroup"),
            "x": x,
            "y": y,
            "w": max(1, round(x2 * width / GRID) - x),
            "h": max(1, round(y2 * height / GRID) - y),
        }
        flags = node.get("f") or ""
        title, label, rid = _text(node.get("t")), _text(node.get("d")), _text(node.get("rid"))
        if title:
            el["title"] = title
        if label and label != title:
            el["label"] = label
        if rid:
            el["id"] = rid
        if "k" in flags:
            el["value"] = "on" if "K" in flags else "off"
        if "x" in flags:
            el["enabled"] = False
        elements.append(el)
        ids[number] = node["id"]
    return elements, ids, truncated


def focused(nodes: list[dict]) -> dict | None:
    """`ax_focus` for client.state: the element the next typed text or Enter goes to."""
    for node in nodes:
        flags = node.get("f") or ""
        if "F" in flags and "p" not in flags and node.get("r") != "ime":
            name = _text(node.get("t")) or _text(node.get("d")) or _text(node.get("rid"))
            return {"role": ROLE_TO_AX.get(node.get("r") or "", "AXGroup"), "title": name}
    return None


# --------------------------------------------------------------------------- lines to actions

# Keys a phone has (docs/04). Escape is what a desktop planner writes for "go back".
KEYS = {
    "return": "enter",
    "enter": "enter",
    "escape": "back",
    "esc": "back",
    "back": "back",
    "home": "home",
    "recents": "recents",
    "notifications": "notifications",
    "quick_settings": "quick_settings",
}
# Without this set a desktop brain's `press home` (the Home key: start of the line) would
# leave the app. A brain that knows Android may use every key.
DESKTOP_KEYS = {"return", "enter", "escape", "esc"}
SWIPE_MS = 300
DRAG_MS = 450


def _grid(value: float, size: int) -> int:
    return max(0, min(GRID, round(value * GRID / max(1, size))))


def scroll_swipe(x: int, y: int, dx: int, dy: int, width: int, height: int) -> dict:
    """`scroll X Y DX DY` as a swipe: content moves by DX, DY, so the finger goes the other way."""
    x1, y1 = _grid(x, width), _grid(y, height)
    gx, gy = round(dx * GRID / max(1, width)), round(dy * GRID / max(1, height))
    # Keep the distance when the start is near an edge: move the start, not the length.
    lo, hi = 60, GRID - 60
    span_x, span_y = max(-(hi - lo), min(hi - lo, gx)), max(-(hi - lo), min(hi - lo, gy))
    x1 = max(lo + max(0, span_x), min(hi + min(0, span_x), x1))
    y1 = max(lo + max(0, span_y), min(hi + min(0, span_y), y1))
    return {"swipe": {"x1": x1, "y1": y1, "x2": x1 - span_x, "y2": y1 - span_y, "ms": SWIPE_MS}}


def actions_for(line: Line, item: dict, tables: dict[str, dict[int, str]], width: int, height: int, android: bool = False) -> list[dict]:
    """The app's actions for one line of the brain. An empty list: nothing to do on a phone.

    `item` is the command as it came over the wire (an element line names its table there),
    `tables` the tables sent so far, `width` x `height` the frame the coordinates are in.
    """
    v, a = line.verb, line.args

    def point(x: int, y: int) -> dict:
        return {"x": _grid(x, width), "y": _grid(y, height)}

    if v in {"el_press", "el_focus", "el_type"}:
        ref = item.get("element") if isinstance(item.get("element"), dict) else {}
        table = tables.get(str(ref.get("table")))
        node_id = table.get(ref.get("n", a["n"])) if table else None
        if node_id is None:
            raise Unsupported("that element table is gone", "stale_target")
        if v == "el_type":
            return [type_action(a["text"], node_id)]
        return [{"tap": node_id}]
    if v == "click":
        if a["button"] != "left":
            return [{"long_press": point(a["x"], a["y"])}]
        return [{"tap": point(a["x"], a["y"])}] * a["count"]
    if v == "double":
        return [{"tap": point(a["x"], a["y"])}] * 2
    if v == "drag":
        p1, p2 = point(a["x1"], a["y1"]), point(a["x2"], a["y2"])
        return [{"swipe": {"x1": p1["x"], "y1": p1["y"], "x2": p2["x"], "y2": p2["y"], "ms": DRAG_MS}}]
    if v == "scroll":
        if a["dx"] == 0 and a["dy"] == 0:
            return []
        return [scroll_swipe(a["x"], a["y"], a["dx"], a["dy"], width, height)]
    if v == "type":
        return [type_action(a["text"], None)]
    if v == "press":
        keys = a["keys"]
        key = KEYS.get(keys[0]) if len(keys) == 1 and (android or keys[0] in DESKTOP_KEYS) else None
        if key is None:
            raise Unsupported(f"a phone has no key {'+'.join(keys)}: use back, home, recents, notifications or enter")
        return [{"key": key}]
    if v == "open":
        text = a["text"].strip()
        if re.match(r"(?i)https?://", text):
            return [{"open_url": text}]
        if re.match(r"(?i)[a-z][a-z0-9+.\-]*:", text):
            raise Unsupported("only web links and app names can be opened on the phone")
        return [{"open_app": text}]
    if v == "wait":
        return [{"wait": {"ms": max(0, min(10_000, a["ms"]))}}] if a["ms"] > 0 else []
    if v in {"move", "inspect", "say", "done", "note", "task", "draw"}:
        return []  # no pointer to move; drawings go another way; the rest is the brain's own business
    raise Unsupported(f"a phone has no '{v}'")


FADE_MS = 6000  # a drawing without `keep` goes away by itself, as on the brain's own clients
NOTE_CHARS = 120
SAY_CHARS = 600


def drawing_for(line: Line, item: dict, tables: dict[str, dict[int, str]], width: int, height: int, did: str) -> tuple[str, Any]:
    """A drawing line of the brain as a message for the app.

    Returns ("draw", items), ("clear", dids or None), ("say", text) or ("none", None).
    The app has five kinds (docs/04): circle, arrow, note, pointer, path. Outlines of every
    shape become its circle, every text a note, every stroke a path.
    """
    a = line.args
    shape, nums, text = a["shape"], a["nums"], (a["text"] or "")
    did = a["id"] or did
    ms = 0 if a["keep"] else FADE_MS

    def point(x: int, y: int) -> dict:
        return {"x": _grid(x, width), "y": _grid(y, height)}

    anchor: dict[str, Any] = {}
    if a["n"] is not None:
        ref = item.get("element") if isinstance(item.get("element"), dict) else {}
        table = tables.get(str(ref.get("table")))
        node_id = table.get(ref.get("n", a["n"])) if table else None
        if node_id is None:
            raise Unsupported("that element table is gone", "stale_target")
        anchor = {"target": node_id}

    def base(kind: str, **more: Any) -> dict:
        return {"did": did, "kind": kind, **more, **({"ms": ms} if ms else {})}

    def need(count: int) -> None:
        if not anchor and len(nums) < count:
            raise Unsupported(f"{shape} needs a place")

    if shape == "clear":
        return "clear", None
    if shape == "erase":
        return ("clear", [a["id"]]) if a["id"] else ("none", None)
    if shape == "answer":
        return ("say", text[:SAY_CHARS]) if text.strip() else ("none", None)
    if shape in {"box", "highlight", "ellipse", "circle"}:
        need(3 if shape == "circle" else 4)
        if not anchor:
            cx, cy = (nums[0], nums[1]) if shape == "circle" else (nums[0] + nums[2] // 2, nums[1] + nums[3] // 2)
            anchor = {"at": point(cx, cy)}
        return "draw", [base("circle", **anchor, **({"label": text[:NOTE_CHARS]} if text else {}))]
    if shape == "arrow":
        need(4)
        if not anchor:
            anchor = {"from": point(nums[0], nums[1]), "at": point(nums[2], nums[3])}
        items = [base("arrow", **anchor)]
        if text:
            where = {"target": anchor["target"]} if "target" in anchor else {"at": anchor["at"]}
            items.append({**base("note", **where, text=text[:NOTE_CHARS]), "did": did + ".t"})
        return "draw", items
    if shape == "point":
        need(2)
        if not anchor:
            anchor = {"at": point(nums[0], nums[1])}
        items = [base("pointer", **anchor)]
        if text:
            items.append({**base("note", **anchor, text=text[:NOTE_CHARS]), "did": did + ".t"})
        return "draw", items
    if shape == "step":
        if not nums:
            raise Unsupported("step needs its number")
        k, nums = nums[0], nums[1:]
        need(2)
        if not anchor:
            anchor = {"at": point(nums[0], nums[1])}
        return "draw", [base("note", **anchor, text=(f"{k}. {text}" if text else str(k))[:NOTE_CHARS])]
    if shape in {"label", "card", "text"}:
        need(2)
        if not text.strip():
            raise Unsupported(f"{shape} needs text")
        if not anchor:
            anchor = {"at": point(nums[0], nums[1])}
        return "draw", [base("note", **anchor, text=" ".join(text.split())[:NOTE_CHARS])]
    if shape in {"line", "stroke", "pen", "marker"}:
        if len(nums) < 4:
            raise Unsupported(f"{shape} needs at least two points")
        if shape in {"pen", "marker"}:  # a start, then moves relative to the point before
            pts, (x, y) = [(nums[0], nums[1])], (nums[0], nums[1])
            for dx, dy in zip(nums[2::2], nums[3::2]):
                x, y = x + dx, y + dy
                pts.append((x, y))
        else:
            pts = list(zip(nums[0::2], nums[1::2]))
        return "draw", [base("path", pts=[[_grid(x, width), _grid(y, height)] for x, y in pts[:200]])]
    raise Unsupported(f"a phone cannot draw '{shape}'")


def type_action(text: str, node_id: str | None) -> dict:
    """`type`: a text that ends in a new line is sent with submit (the keyboard's Enter)."""
    submit = text.endswith("\n")
    body: dict[str, Any] = {"text": text[:-1] if submit else text, "submit": submit}
    if node_id is not None:
        body = {"id": node_id, **body}
    return {"type": body}


# What the app answers (docs/04) in the brain's words. The first four let the planner try
# another way; anything else stops its task, as it should.
ERRORS = {
    "stale_id": "stale_target",
    "not_found": "stale_target",
    "not_actionable": "element_disabled",
    "paused": "stopped: the user touched the phone",
    "stopped": "stopped: the user pressed stop",
    "cancelled_by_user": "stopped: the user cancelled it",
    "gesture_cancelled": "stopped: the gesture was cancelled",
    "timeout": "no acknowledgement",
}


def brain_error(result: dict, action: dict) -> str:
    """An `action_result` that failed, as the `error` of a command result."""
    err = str(result.get("err") or "failed")
    if err == "bad_action" and "open_app" in action:
        return "open_not_found"
    if err.startswith("blocked:"):
        return "blocked by the phone's safety gate (" + err[len("blocked:"):].strip() + ")"
    return ERRORS.get(err, err)


def step_error(end: dict) -> str | None:
    """How a step for the phone's model ended (`exec_end`), as the `error` of its `do` line.

    None: the model said the step is finished. `step_not_done` lets the planner go on from the
    next screenshot; a stop by the user is a stop, as for any other line. The reason is the
    phone model's own text or the app's error word, cut short and made one line: it is shown
    to the planner, which treats it as untrusted like everything read from the phone.
    """
    result, text = str(end.get("result") or ""), str(end.get("text") or "")
    if result == "done":
        return None
    if result == "stopped" or (result == "failed" and text in ("stopped", "paused", "cancelled_by_user")):
        return ERRORS.get(text, ERRORS["stopped"])
    if result == "failed" and text.startswith("blocked:"):
        why = "the phone's safety gate refused a tap (" + text[len("blocked:"):].strip() + ")"
    elif result == "escalate":
        why = text or "the phone's model gave up"
    elif result == "failed":
        why = "the app refused an action (" + text + ")"
    else:
        why = {"replaced": "another step replaced it", "cancelled": "it took too long", "none": "no model runs on the phone now",
               "timeout": "it took too long"}.get(result, result or "no answer")
    why = "".join(ch for ch in " ".join(why.split()) if ch.isprintable())[:120]
    return f"step_not_done: {why}"


def observed(action: dict | None) -> dict:
    """What the client did, in the brain's list of ways (`x-observed-via`)."""
    if action is None:
        return {"via": "noop"}
    if "open_app" in action:
        return {"via": "pid-events", "open": "app"}
    if "open_url" in action:
        return {"via": "pid-events", "open": "url"}
    if isinstance(action.get("tap"), str):
        return {"via": "ax-press"}
    if "type" in action:
        return {"via": "ax-insert"}
    return {"via": "pid-events"}


# --------------------------------------------------------------------------- the two links


def _websockets() -> Any:
    try:
        import websockets  # noqa: PLC0415
    except ImportError:
        sys.exit("This script needs the 'websockets' package:  python -m pip install websockets")
    return websockets


class Bridge:
    """One phone and one brain session."""

    def __init__(self, app: Any, brain: Any, hello: dict, args: argparse.Namespace, out: Any = print) -> None:
        self.app, self.brain, self.hello, self.args, self.out = app, brain, hello, args, out
        self.screen = Screen()
        self.t0 = time.monotonic()
        self.frame_seq = 0
        self.frame_size = frame_size(hello.get("w") or 1080, hello.get("h") or 2400, args.frame_side)
        self.tables: dict[str, dict[int, str]] = {}
        self.table_seq: dict[str, int] = {}  # the app's state number each table was made from
        self.frames: dict[str, asyncio.Future] = {}
        self.results: dict[tuple[str, int], asyncio.Future] = {}
        self.aid = 0
        self.req = 0
        self.running: set[str] = set()  # commands of the brain that are with the app
        self.dirty = asyncio.Event()
        self.pushed_seq: int | None = None
        self.session: dict = {}
        self.finished: asyncio.Future = asyncio.get_running_loop().create_future()
        self.capture_said = False
        self.asks: dict[str, asyncio.Task] = {}  # the brain's confirm requests that are with the user
        # Steps for the model on the phone (`do`): offered to the brain only when the app says
        # that an executor runs there (hello.executor) and the brain plans for a phone.
        self.steps = bool(hello.get("executor") is True) and args.platform == "android" and getattr(args, "steps", "auto") != "off"
        self.step_waits: dict[str, asyncio.Future] = {}  # sg -> how the step ended (an exec_end)
        self.sgs = 0
        self.goal = ""  # the user's request the steps belong to
        self.executor_down = ""  # why no step can run now (exec_status unavailable)
        self.dids = 0
        self.tasks: list[asyncio.Task] = []
        self.log = open(args.log, "a", encoding="utf-8") if getattr(args, "log", None) else None

    # ---- small helpers

    def now(self) -> float:
        return time.monotonic() - self.t0

    def _log(self, direction: str, msg: dict) -> None:
        if self.log:
            slim = {k: (f"<{len(v)} chars>" if k == "jpeg_b64" else v) for k, v in msg.items()}
            self.log.write(json.dumps({"t": round(self.now(), 3), "dir": direction, "msg": slim}, ensure_ascii=False) + "\n")
            self.log.flush()

    async def to_app(self, type_: str, **fields: Any) -> None:
        msg = {"v": V, "type": type_, **fields}
        self._log("to_app", msg)
        await self.app.send(json.dumps(msg, separators=(",", ":"), ensure_ascii=False))

    async def to_brain(self, type_: str, **data: Any) -> None:
        self._log("to_brain", {"type": type_, "data": data})
        await self.brain.send(json.dumps({"type": type_, "data": data}, separators=(",", ":"), ensure_ascii=False))

    # ---- start

    def create_message(self) -> dict:
        """`session.create`: what this client is and can do."""
        w, h = self.hello.get("w") or 1080, self.hello.get("h") or 2400
        data: dict[str, Any] = {
            "client": f"freefall-android-bridge/{self.hello.get('app') or '?'}"[:128],
            "displays": [{"id": 1, "width_pt": w, "height_pt": h, "scale": round(self.frame_size[0] / w, 4), "origin": [0, 0]}],
            "modes": ["dry-run", "background"],
            "mode": self.args.mode,
            "input_backend": "android-accessibility",
            # One name for the whole phone. The brain takes element tables only from a client
            # that is bound to one "app"; here that is the screen the user sees (docs/13).
            "target_app": self.args.target,
            "capture": "app",
            # draw: the brain may mark up the screen (the app's `draw`), in every mode.
            # subgoals: the phone has a model of its own for small steps (`do "step"`).
            "capabilities": ["ax.elements", "draw"] + (["subgoals"] if self.steps else []),
            "platform": self.args.platform,
        }
        return data

    async def start(self) -> None:
        await self.to_brain("session.create", **self.create_message())
        notes = self.hello.get("instructions")
        if isinstance(notes, str) and notes.strip():
            await self.to_brain("memory.set", text=notes.strip()[:2000])
        await self.to_app("get_state")

    # ---- app -> brain

    async def on_app(self, msg: dict) -> None:
        t = msg.get("type")
        if t in ("state", "diff"):
            if not self.screen.apply(msg):
                await self.to_app("get_state")
                return
            if self.screen.meta.get("stable") and not self.running:
                self.dirty.set()
        elif t == "frame":
            fut = self.frames.pop(str(msg.get("req")), None)
            if fut and not fut.done():
                fut.set_result(msg)
        elif t == "action_result":
            fut = self.results.pop((str(msg.get("aid")), int(msg.get("i") or 0)), None)
            if fut and not fut.done():
                fut.set_result(msg)
        elif t == "user_text":
            text = msg.get("text")
            if isinstance(text, str) and text.strip():
                # In a task of its own: the request waits for a frame, and this is the reader.
                self.tasks.append(asyncio.create_task(self.request(text.strip())))
        elif t == "paused" and msg.get("by") == "user":
            # The user took the phone: a step that is with the phone's model must not go on
            # when they let go again, since the planner does not wait for it any more.
            self.end_steps({"result": "failed", "text": "paused"})
            await self.to_brain("computer.input.nack", scope="user-input", cmd_ids=sorted(self.running), released=[])
        elif t == "stopped":
            self.end_steps({"result": "stopped"})
            await self.to_brain("computer.input.nack", scope="escape", cmd_ids=sorted(self.running), released=[])
        elif t == "exec_end":
            fut = self.step_waits.get(str(msg.get("sg")))
            if fut and not fut.done():
                fut.set_result(msg)
        elif t == "exec_status":
            state = msg.get("state")
            self.executor_down = str(msg.get("detail") or "not available")[:120] if state == "unavailable" else ""
            if state == "unavailable":
                self.end_steps({"result": "none"})
        elif t == "error" and self.step_waits and str(msg.get("reason") or "").startswith("subgoal"):
            # "subgoal: no on-device executor runs on this phone": nothing was started.
            self.end_steps({"result": "none"})
        elif t == "reset_memory":
            await self.to_brain("memory.set", text="")
        elif t == "answer":
            # Only a press of Allow by the user is a yes; a timeout or a busy phone is a no.
            await self.answer(str(msg.get("qid")), msg.get("ok") is True and msg.get("by") == "user")
        elif t == "draw_closed":
            await self.to_brain("draw.event", kind="dismissed", ids=[str(msg.get("did"))[:24]], by="user")
        elif t == "error" and self.asks:
            # An app from before `ask` answers "unknown type": nobody was asked, so the answer is no.
            for qid in list(self.asks):
                await self.answer(qid, False)

    async def request(self, text: str) -> None:
        """A request of the user. The brain plans from the newest frame, so it gets one first."""
        if not await self.push():
            # Without a picture the brain refuses to plan; say so where the user is looking.
            await self.to_app("say", text="I can't see the screen yet. Allow screen capture in Freefall, then ask again.")
            if not self.finished.done() and self.args.text:
                self.finished.set_result("stopped")
            return
        self.goal = text
        await self.to_brain("input.text.append", text=text)

    def end_steps(self, how: dict) -> None:
        """Ends the wait for every step that is with the phone's model."""
        for fut in self.step_waits.values():
            if not fut.done():
                fut.set_result(how)

    async def step(self, text: str) -> str | None:
        """A `do` line: hands one step to the model on the phone and waits for how it ends.

        Returns the error for the brain, or None when that model said the step is finished.
        The taps are the phone's: every one of them goes through the app's own safety gate,
        which asks the user where it has to.
        """
        if not self.steps:
            return "bad_command: this phone has no model for steps"
        if self.executor_down:
            return step_error({"result": "none"})
        self.sgs += 1
        sg = f"g{self.sgs}"
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self.step_waits[sg] = fut
        try:
            # `mode` is left out for the app's default: named steps first without the model (docs/04).
            mode = {"mode": "model"} if getattr(self.args, "steps", "auto") == "model" else {}
            await self.to_app("subgoal", sg=sg, subgoal=text, goal=(self.goal or text)[:500], **mode)
            try:
                end = await asyncio.wait_for(asyncio.shield(fut), getattr(self.args, "step_seconds", None) or STEP_SECONDS)
            except asyncio.TimeoutError:
                end = {"result": "timeout"}
            if end.get("type") != "exec_end":
                # Not the executor's own word: it may still be at work. Take the step back.
                await self.to_app("subgoal_cancel", sg=sg)
        finally:
            self.step_waits.pop(sg, None)
        self.out(f"step {sg} ended: {end.get('result')}" + (f" after {end.get('steps')} step(s)" if end.get("steps") is not None else ""))
        return step_error(end)

    async def answer(self, qid: str, approved: bool) -> None:
        """Passes the answer to a confirm request on, once."""
        watchdog = self.asks.pop(qid, None)
        if watchdog is None:
            return
        if watchdog is not asyncio.current_task():
            watchdog.cancel()
        await self.to_brain("confirm.reply", confirm_id=qid, approved=approved)
        self.out(f"confirm request answered {'yes' if approved else 'no'}")

    async def ask(self, qid: str, summary: str, seconds: float) -> None:
        """A confirm request of the brain, as a question on the phone. No answer in time is a no."""
        ms = int(max(3.0, min(120.0, seconds)) * 1000)
        await self.to_app("ask", qid=qid, text=("Allow this? " + " ".join(summary.split()))[:200], ms=ms)
        await asyncio.sleep(ms / 1000 + 3)
        await self.answer(qid, False)

    async def frame(self) -> dict | None:
        self.req += 1
        req = f"b{self.req}"
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self.frames[req] = fut
        await self.to_app("get_frame", req=req, max_side=self.args.frame_side)
        try:
            msg = await asyncio.wait_for(fut, 10)
        except asyncio.TimeoutError:
            self.frames.pop(req, None)
            return None
        return msg if isinstance(msg.get("jpeg_b64"), str) else None

    async def push(self) -> bool:
        """Sends the brain what the phone shows now: a frame, then the elements on it."""
        asked = self.now()
        seq = self.screen.seq
        nodes = list(self.screen.nodes.values())
        msg = await self.frame()
        if msg is None:
            if not self.capture_said:
                self.capture_said = True
                await self.to_app("notice", text="The planner needs screen capture: allow it in Freefall", ms=20000)
                self.out("no frame from the app: allow screen capture on the phone (Developer > Screen capture)")
            return False
        self.capture_said = False
        jpeg = base64.b64decode(msg["jpeg_b64"])
        width, height = int(msg.get("w") or self.frame_size[0]), int(msg.get("h") or self.frame_size[1])
        self.frame_size = (width, height)
        self.frame_seq += 1
        n = self.frame_seq
        await self.brain.send(MEDIA_HEADER.pack(SCREEN_FRAME, self.now(), n) + jpeg)
        scale = round(width / max(1, self.hello.get("w") or width), 4)
        await self.to_brain("media.frame.meta", seq=n, width=width, height=height, display=1, scale=scale, changed_rect=[], captured=round(asked, 4))
        elements, ids, truncated = element_table(nodes, width, height)
        table = f"t{n}"
        self.tables[table] = ids
        if seq is not None:
            self.table_seq[table] = seq
        for old in list(self.tables)[:-6]:  # a late line may still name the table before
            self.tables.pop(old, None)
            self.table_seq.pop(old, None)
        await self.to_brain("ax.elements", table=table, frame_seq=n, frame=[width, height], elements=elements, truncated=truncated)
        state: dict[str, Any] = {"held": [], "frontmost_app": self.args.target, "pointer": {"x": 0, "y": 0}}
        focus = focused(nodes)
        if focus:
            state["ax_focus"] = focus
        await self.to_brain("client.state", **state)
        self.pushed_seq = seq
        return True

    async def pusher(self) -> None:
        """Keeps the brain's picture current: one push per settled screen."""
        while True:
            await self.dirty.wait()
            self.dirty.clear()
            if self.screen.seq != self.pushed_seq and not self.running:
                await self.push()

    # ---- brain -> app

    async def on_brain(self, event: dict) -> None:
        t, d = event.get("type"), event.get("data") or {}
        self._log("from_brain", event)
        if t == "session.created":
            self.session = d
            self.out(f"brain session: planner {d.get('provider')}, decision model {d.get('decider')}")
        elif t == "computer.commands":
            for item in d.get("cmds") or []:
                self.tasks.append(asyncio.create_task(self.run(item)))
        elif t == "say":
            await self.to_app("say", text=str(d.get("text") or "")[:600])
            self.out(f"say: {d.get('text')}")
        elif t == "computer.label.updated":
            label = str(d.get("label") or "")
            # "Listening" is the brain's resting label; the phone has no open microphone.
            await self.to_app("status", text="" if label in ("Listening", "Idle") else label[:80])
        elif t == "confirm.request":
            # The user answers on the phone (the app's `ask`); the bridge never says yes itself.
            qid = str(d.get("confirm_id"))
            self.out(f"confirm request: {d.get('summary')}")
            try:
                seconds = float(d.get("countdown_s") or 30)
            except (TypeError, ValueError):
                seconds = 30.0
            self.asks[qid] = asyncio.create_task(self.ask(qid, str(d.get("summary") or ""), seconds))
        elif t == "task.updated":
            state = d.get("state")
            self.out(f"task {state}: {d.get('title')}")
            if state in ("done", "stopped"):
                await self.to_app("status", text="")
                if not self.finished.done():
                    self.finished.set_result(state)
        elif t == "error":
            self.out(f"brain error {d.get('code')}: {d.get('message')}")
            await self.to_app("notice", text=str(d.get("message") or d.get("code") or "")[:160], ms=20000)

    async def run(self, item: dict) -> None:
        """One command of the brain: act on the phone, then report."""
        cmd_id = str(item.get("cmd_id"))
        self.running.add(cmd_id)
        error: str | None = None
        last: dict | None = None
        try:
            width, height = self.frame_size
            line = parse_line(str(item.get("line") or ""))
            if line.verb == "draw":
                await self.draw(line, item, cmd_id)
                return
            dry = item.get("mode") == "dry-run"  # planned, shown in the brain's log, never done
            if line.verb == "do":
                actions: list[dict] = []
                if not dry:
                    error = await self.step(line.args["text"])
                    last = {"do": line.args["text"]} if error is None else None
            else:
                actions = actions_for(line, item, self.tables, width, height, android=self.args.platform == "android")
            if dry:
                actions = []
            if actions:
                ref = item.get("element") if isinstance(item.get("element"), dict) else {}
                seq = self.table_seq.get(str(ref.get("table")), self.screen.seq)
                self.aid += 1
                aid = f"b{self.aid}"
                waits = []
                for i in range(len(actions)):
                    fut: asyncio.Future = asyncio.get_running_loop().create_future()
                    self.results[(aid, i)] = fut
                    waits.append(fut)
                await self.to_app("act", aid=aid, seq=seq, actions=actions)
                for i, fut in enumerate(waits):
                    try:
                        result = await asyncio.wait_for(fut, 25)
                    except asyncio.TimeoutError:
                        error = "no acknowledgement"
                        break
                    last = actions[i]
                    if not result.get("ok"):
                        error = brain_error(result, actions[i])
                        break
                for i in range(len(actions)):
                    self.results.pop((aid, i), None)
        except Unsupported as e:
            error = f"{e.code}: {e}" if e.code == "bad_command" else e.code
        finally:
            self.running.discard(cmd_id)
        result: dict[str, Any] = {"cmd_id": cmd_id, "ok": error is None, "at": round(self.now(), 4)}
        if error is None:
            result["observed"] = observed(last)
        else:
            result["error"] = error
        await self.to_brain("computer.command.results", results=[result])
        self.out(f"{'ok ' if error is None else 'no '} {item.get('line')}" + (f"   ({error})" if error else ""))
        # The brain waits for a frame that shows what the command did, changed screen or not.
        await self.push()

    async def draw(self, line: Line, item: dict, cmd_id: str) -> None:
        """A drawing line: shown by the app, never an action, and no new frame is needed after it."""
        width, height = self.frame_size
        self.dids += 1
        try:
            kind, what = drawing_for(line, item, self.tables, width, height, f"b{self.dids}")
        except Unsupported as e:
            error = f"{e.code}: {e}" if e.code == "bad_command" else e.code
            await self.to_brain("computer.command.results", results=[{"cmd_id": cmd_id, "ok": False, "at": round(self.now(), 4), "error": error}])
            return
        if kind == "draw":
            await self.to_app("draw", items=what)
        elif kind == "clear":
            await (self.to_app("clear", dids=what) if what else self.to_app("clear"))
        elif kind == "say":
            await self.to_app("say", text=what)
        result = {"cmd_id": cmd_id, "ok": True, "at": round(self.now(), 4), "observed": {"via": "overlay"}}
        await self.to_brain("computer.command.results", results=[result])
        self.out(f"ok  {item.get('line')}")

    def close(self) -> None:
        for task in list(self.asks.values()) + self.tasks:
            task.cancel()
        if self.log:
            self.log.close()


def frame_size(w: int, h: int, side: int) -> tuple[int, int]:
    """The size of a frame the app sends for `max_side` (docs/04, get_frame)."""
    longest = max(w, h, 1)
    return max(1, round(w * side / longest)), max(1, round(h * side / longest))


# --------------------------------------------------------------------------- main


async def serve_app(app: Any, args: argparse.Namespace, out: Any = print) -> str | None:
    """Runs one app connection to its end. Returns how the --text request ended, if there was one."""
    ws = _websockets()
    try:
        raw = await asyncio.wait_for(app.recv(), 10)
        hello = json.loads(raw)
    except Exception:  # noqa: BLE001 - nothing, or not JSON
        return None
    if not isinstance(hello, dict) or hello.get("type") != "hello" or hello.get("v") != V:
        return None
    if args.token and hello.get("token") != args.token:
        out("refused a connection: wrong token")
        return None
    out(f"app connected: {hello.get('device')} {hello.get('w')}x{hello.get('h')}")
    try:
        brain = await ws.connect(args.brain, max_size=None)
    except OSError as e:
        out(f"no brain at {args.brain} ({e}). Start it first, see docs/13-brain-bridge.md")
        await app.send(json.dumps({"v": V, "type": "notice", "text": "The planner is not running on the computer", "ms": 20000}))
        return None
    bridge = Bridge(app, brain, hello, args, out)
    ended: str | None = None

    async def from_app() -> None:
        async for raw in app:
            try:
                msg = json.loads(raw)
            except (json.JSONDecodeError, UnicodeDecodeError):
                continue
            if isinstance(msg, dict):
                bridge._log("from_app", msg)
                await bridge.on_app(msg)

    async def from_brain() -> None:
        async for raw in brain:
            if isinstance(raw, bytes):
                continue  # the brain's voice: the phone has no player for it yet
            try:
                event = json.loads(raw)
            except json.JSONDecodeError:
                continue
            if isinstance(event, dict):
                await bridge.on_brain(event)

    async def one_request() -> None:
        # Wait for the first screen, then ask.
        for _ in range(100):
            if bridge.screen.seq is not None and bridge.session:
                break
            await asyncio.sleep(0.1)
        await bridge.request(args.text)
        nonlocal ended
        ended = await bridge.finished

    await bridge.start()
    jobs = [asyncio.create_task(from_app()), asyncio.create_task(from_brain()), asyncio.create_task(bridge.pusher())]
    if args.text:
        jobs.append(asyncio.create_task(one_request()))
    try:
        done, _ = await asyncio.wait(jobs, return_when=asyncio.FIRST_COMPLETED)
        for job in done:
            if job.exception() and not isinstance(job.exception(), ws.ConnectionClosed):
                out(f"stopped: {job.exception()!r}")
    finally:
        for job in jobs:
            job.cancel()
        bridge.close()
        await brain.close()
    return ended


async def run_server(args: argparse.Namespace) -> int:
    ws = _websockets()
    outcome: asyncio.Future = asyncio.get_running_loop().create_future()

    async def handler(app: Any, _path: Any = None) -> None:
        ended = await serve_app(app, args)
        if args.text and ended and not outcome.done():
            outcome.set_result(ended)

    async with ws.serve(handler, args.host, args.port, max_size=None):
        print(f"waiting for the app on ws://{args.host}:{args.port} (set this URL in the app); brain at {args.brain}", flush=True)
        if args.text:
            return 0 if await outcome == "done" else 1
        await asyncio.Future()
    return 0


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Bridge between the Freefall app and a planner brain (docs/13-brain-bridge.md)")
    p.add_argument("--host", default="0.0.0.0", help="where the app can reach this computer (default: every interface)")
    p.add_argument("--port", type=int, default=DEFAULT_PORT)
    p.add_argument("--token", help="refuse an app whose hello carries another token")
    p.add_argument("--brain", default=DEFAULT_BRAIN, help=f"the brain's session address (default {DEFAULT_BRAIN})")
    p.add_argument("--mode", choices=["background", "dry-run"], default="background", help="dry-run: the brain plans, nothing is done on the phone")
    p.add_argument("--platform", choices=["android", "macos", "windows", "linux"], default="android",
                   help="what the brain plans for. android needs the brain of brain/setup.sh; an unchanged brain knows only the three computers")
    p.add_argument("--steps", choices=["auto", "model", "off"], default="auto",
                   help="auto: when the phone runs its own model, the planner may hand it small steps (do \"step\"), and the phone "
                        "carries out a step that names its thing without the model; model: the same, but every step is the model's; "
                        "off: the planner makes every tap")
    p.add_argument("--step-seconds", type=float, default=STEP_SECONDS,
                   help=f"how long the phone's model gets for one step (default {STEP_SECONDS:.0f}; the brain itself waits 150 s for the answer)")
    p.add_argument("--target", default="Phone", help="the name the brain gets for what it works in")
    p.add_argument("--frame-side", type=int, default=DEFAULT_FRAME_SIDE, help="longest side of the screenshots, in pixels")
    p.add_argument("--text", help="send this one request, leave when the brain has finished it")
    p.add_argument("--log", help="write every message to this JSONL file")
    return p


def main(argv: list[str] | None = None) -> None:
    args = parser().parse_args(argv)
    try:
        sys.exit(asyncio.run(run_server(args)))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
