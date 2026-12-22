"""A phone for tests: speaks the app's side of docs/04-protocol.md over a WebSocket.

It has a home screen and a small Settings app. Actions change what it shows, the way the
real app would report it: an `action_result` for each action, then the new `state`.
"""
from __future__ import annotations

import asyncio
import base64
import io
import json
from typing import Any

# The smallest JPEG that decoders accept (1 x 1, grey), for tests in which nobody decodes it.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABsSFBcUERsXFhceHBsgKEIrKCUlKFE6PTBCYFVlZF9VXVtqeJmBanGQc1tdhbWGkJ6jq62rZ4C8"
    "ybqmx5moq6T/wAALCAABAAEBAREA/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQR"
    "BRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4"
    "eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/9oACAEB"
    "AAA/ACv/2Q=="
)


def jpeg(width: int, height: int) -> bytes:
    """A real picture of that size when Pillow is there (the brain decodes frames), else the tiny one."""
    try:
        from PIL import Image  # noqa: PLC0415
    except ImportError:
        return TINY_JPEG
    out = io.BytesIO()
    Image.new("RGB", (width, height), (32, 64, 96)).save(out, "JPEG", quality=60)
    return out.getvalue()


def node(node_id: str, role: str, text: str, box: list[int], flags: str = "", **more: Any) -> dict:
    n = {"id": node_id, "r": role, "t": text, "b": box}
    if flags:
        n["f"] = flags
    n.update(more)
    return n


class FakePhone:
    W, H = 1080, 2400

    def __init__(self, token: str | None = None, capture: bool = True, instructions: str | None = None) -> None:
        self.token, self.capture, self.instructions = token, capture, instructions
        self.seq = 0
        self.stack = ["home"]
        self.dark = False
        self.search = ""
        self.acts: list[dict] = []  # every action that arrived, in order
        self.shown: list[dict] = []  # say, status, notice, draw, clear, subgoal ...
        self.frames_sent = 0
        self.ws: Any = None
        self.hold_results = False  # True: act is taken but never answered (for the pause test)
        # What the "user" does with a question (`ask`): True presses Allow, False presses Cancel,
        # None lets the time run out, "old" is an app from before `ask`.
        self.answers: Any = True
        self.asked: list[dict] = []
        # The on-device executor. None: this phone has none. Otherwise what its model makes of
        # a subgoal, by the subgoal's text: a list of actions it takes one screen at a time and
        # then says done; "escalate" (it gives up); "hang" (it never ends); "unavailable" (the
        # model could not be loaded). A subgoal it does not know is escalated.
        self.executor: dict[str, Any] | None = None
        self.subgoals: list[dict] = []
        self.cancelled: list[str] = []
        self._steps: dict[str, asyncio.Task] = {}

    # ---- what it shows

    @property
    def screen(self) -> str:
        return self.stack[-1]

    def nodes(self) -> list[dict]:
        if self.screen == "home":
            return [
                node("e3", "btn", "Settings", [60, 700, 260, 800], "cl"),
                node("e5", "btn", "Clock", [300, 700, 500, 800], "cl"),
                node("e8", "txt", "Mon, Dec 22", [60, 100, 500, 150]),
            ]
        if self.screen == "settings":
            return [
                node("e11", "edit", self.search or "Search settings", [42, 95, 958, 140], "ceF" if self.search else "ce", rid="search_action_bar"),
                node("e12", "btn", "Network & internet", [0, 250, 1000, 310], "c", d="Mobile, Wi-Fi, hotspot"),
                node("e17", "btn", "Display", [0, 330, 1000, 390], "c"),
                node("e21", "sw", "Dark theme", [820, 420, 960, 460], "ckK" if self.dark else "ck"),
                node("e30", "edit", "", [0, 500, 1000, 560], "cep"),
                node("e31", "ime", "keyboard", [0, 620, 1000, 960]),
                node("e40", "btn", "Reset", [0, 580, 1000, 610], "cx"),
            ]
        if self.screen == "network":
            return [
                node("e2", "txt", "Network & internet", [40, 80, 900, 130]),
                node("e4", "sw", "Airplane mode", [820, 300, 960, 340], "ck"),
            ]
        return []

    def state(self) -> dict:
        self.seq += 1
        nodes = self.nodes()
        pkg = "com.android.launcher3" if self.screen == "home" else "com.android.settings"
        return {"v": 1, "type": "state", "seq": self.seq, "pkg": pkg, "act": "." + self.screen, "ime": False, "rot": 0,
                "stable": True, "loading": False, "n": len(nodes), "trunc": False, "t_event_ns": 1, "t_ready_ns": 2, "nodes": nodes}

    # ---- what actions do

    def apply(self, action: dict) -> str | None:
        """Does one action. Returns the error word of docs/04, or None when it worked."""
        ids = {n["id"]: n for n in self.nodes()}
        if "tap" in action or "long_press" in action:
            target = action.get("tap", action.get("long_press"))
            if isinstance(target, dict):
                return None
            if target not in ids:
                return "stale_id"
            if "x" in (ids[target].get("f") or ""):
                return "not_actionable"
            if self.screen == "home" and target == "e3":
                self.stack.append("settings")
            elif self.screen == "settings" and target == "e12":
                self.stack.append("network")
            elif self.screen == "settings" and target == "e21":
                self.dark = not self.dark
            return None
        if "type" in action:
            t = action["type"]
            if t.get("id") is not None and t["id"] not in ids:
                return "stale_id"
            if self.screen == "settings":
                self.search = t.get("text", "")
            return None
        if "key" in action:
            if action["key"] == "back" and len(self.stack) > 1:
                self.stack.pop()
            elif action["key"] == "home":
                self.stack = ["home"]
            return None
        if "open_app" in action:
            if action["open_app"].lower() in ("settings", "com.android.settings"):
                self.stack = ["home", "settings"]
                return None
            return "bad_action"
        if "open_url" in action or "swipe" in action or "scroll" in action or "wait" in action:
            return None
        return "bad_action"

    # ---- the wire

    async def send(self, msg: dict) -> None:
        await self.ws.send(json.dumps(msg, separators=(",", ":")))

    async def user_text(self, text: str) -> None:
        await self.send({"v": 1, "type": "user_text", "text": text, "t_ns": 0})

    async def touch(self) -> None:
        await self.send({"v": 1, "type": "paused", "by": "user", "t_ns": 0})

    async def execute(self, sg: str, subgoal: str) -> None:
        """The executor at work on one subgoal: an action per settled screen, then its end."""
        plan = (self.executor or {}).get(subgoal, "escalate")
        if plan == "unavailable":
            await self.send({"v": 1, "type": "exec_status", "state": "unavailable", "detail": "the model file is damaged", "model": ""})
            return
        if plan == "hang":
            await asyncio.sleep(3600)
        steps = 0
        if isinstance(plan, list):
            for action in plan:
                steps += 1
                self.acts.append(action)
                err = self.apply(action)
                await self.send({"v": 1, "type": "exec_step", "sg": sg, "step": steps, "seq": self.seq, "aid": f"x{steps}", "ok": err is None, "out": json.dumps({"a": [action]})})
                await asyncio.sleep(0.01)
                await self.send(self.state())
                if err in ("stopped", "cancelled_by_user") or (err or "").startswith("blocked"):
                    await self.send({"v": 1, "type": "exec_end", "sg": sg, "result": "failed", "text": err, "steps": steps})
                    return
            await self.send({"v": 1, "type": "exec_end", "sg": sg, "result": "done", "text": subgoal, "steps": steps + 1})
        else:
            text = plan[len("escalate:"):].strip() if isinstance(plan, str) and plan.startswith("escalate:") else "nothing on this screen is called that"
            await self.send({"v": 1, "type": "exec_end", "sg": sg, "result": "escalate", "text": text, "steps": 1})

    async def run(self, url: str) -> None:
        import websockets  # noqa: PLC0415

        async with websockets.connect(url, max_size=None) as ws:
            self.ws = ws
            hello = {"v": 1, "type": "hello", "device": "Fake phone / API 34", "app": "0.1.0", "w": self.W, "h": self.H}
            if self.token:
                hello["token"] = self.token
            if self.instructions:
                hello["instructions"] = self.instructions
            if self.executor is not None:
                hello["executor"] = True
            await self.send(hello)
            await self.send(self.state())
            async for raw in ws:
                await self.on_message(json.loads(raw))

    async def on_message(self, msg: dict) -> None:
        t = msg.get("type")
        if t == "get_state":
            await self.send(self.state())
        elif t == "get_frame":
            if not self.capture:
                await self.send({"v": 1, "type": "frame", "req": msg["req"], "err": "no_capture"})
                return
            side = int(msg.get("max_side") or 672)
            w, h = round(self.W * side / self.H), side
            self.frames_sent += 1
            await self.send({"v": 1, "type": "frame", "req": msg["req"], "jpeg_b64": base64.b64encode(jpeg(w, h)).decode(), "w": w, "h": h, "t_capture_ns": 0})
        elif t == "act":
            if self.hold_results:
                self.acts.extend(msg["actions"])
                return
            before = (list(self.stack), self.dark, self.search)
            failed = False
            for i, action in enumerate(msg["actions"]):
                self.acts.append(action)
                err = "stopped" if failed else self.apply(action)
                failed = failed or err is not None
                await self.send({"v": 1, "type": "action_result", "aid": msg["aid"], "i": i, "ok": err is None, "err": err,
                                 "t_recv_ns": 1, "t_exec_start_ns": 2, "t_exec_end_ns": 3, "t_next_stable_ns": 4, "state_seq": self.seq})
            if (list(self.stack), self.dark, self.search) != before:
                await asyncio.sleep(0.01)
                await self.send(self.state())
        elif t == "subgoal":
            self.subgoals.append(msg)
            if self.executor is None:
                await self.send({"v": 1, "type": "error", "reason": "subgoal: no on-device executor runs on this phone (On-device: off)"})
            else:
                self._steps[msg["sg"]] = asyncio.create_task(self.execute(msg["sg"], msg["subgoal"]))
        elif t == "subgoal_cancel":
            self.cancelled.append(msg.get("sg", ""))
            task = self._steps.pop(msg.get("sg", ""), None)
            if task and not task.done():
                task.cancel()
                await self.send({"v": 1, "type": "exec_end", "sg": msg["sg"], "result": "cancelled", "text": "", "steps": 0})
        elif t == "ask":
            self.asked.append(msg)
            if self.answers == "old":
                await self.send({"v": 1, "type": "error", "reason": "unknown type ask"})
            elif self.answers is None:
                await asyncio.sleep(msg.get("ms", 30000) / 1000)
                await self.send({"v": 1, "type": "answer", "qid": msg["qid"], "ok": False, "by": "timeout"})
            else:
                await self.send({"v": 1, "type": "answer", "qid": msg["qid"], "ok": bool(self.answers), "by": "user"})
        else:
            self.shown.append(msg)
