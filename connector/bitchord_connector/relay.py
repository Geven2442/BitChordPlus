"""The phone side of the connector: one WebSocket per BitChord+ device.

The phone dials out to the server (it has no public address of its own), says
hello, and from then on answers commands. Nothing here knows what a command
means; the tools in ``server.py`` decide that and the app carries them out.

Wire format, one JSON object per text frame:

    server -> phone   {"id": "c1", "type": "cmd", "name": "skip", "args": {...}}
    phone  -> server  {"id": "c1", "type": "result", "ok": true, "data": {...}}
    phone  -> server  {"id": "c1", "type": "result", "ok": false, "error": "..."}
    phone  -> server  {"type": "hello", "device": "Pixel", "app": "BitChord+", "version": "1.46"}
    phone  -> server  {"type": "state", "data": {"videoId": ..., "title": ..., ...}}
"""

from __future__ import annotations

import asyncio
import itertools
import json
import logging
import time
from dataclasses import dataclass, field
from typing import Any

from starlette.websockets import WebSocket, WebSocketDisconnect

log = logging.getLogger("bitchord_connector.relay")

# Close codes the app reads to tell "fix your settings" from "try again later".
CLOSE_BAD_TOKEN = 4401
CLOSE_REPLACED = 4409

MAX_FRAME_BYTES = 512 * 1024


class DeviceOffline(Exception):
    """No phone is connected, so there is nobody to carry the command out."""


class DeviceTimeout(Exception):
    """The phone took the command but did not answer in time."""


class DeviceError(Exception):
    """The phone answered, and the answer was a refusal or a failure."""


@dataclass
class Device:
    socket: WebSocket
    name: str = "phone"
    app_version: str | None = None
    connected_at: float = field(default_factory=time.time)
    last_seen: float = field(default_factory=time.time)
    state: dict[str, Any] | None = None
    state_at: float | None = None
    pending: dict[str, asyncio.Future] = field(default_factory=dict)
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class DeviceHub:
    """Holds the one live phone connection and matches answers to commands.

    One device at a time on purpose: "pause the music" has an obvious meaning
    with one phone and a surprising one with two. A second phone that connects
    takes over and the first is told why it was dropped.
    """

    def __init__(self) -> None:
        self._device: Device | None = None
        self._ids = itertools.count(1)
        self._lock = asyncio.Lock()

    @property
    def device(self) -> Device | None:
        return self._device

    async def serve(self, ws: WebSocket) -> None:
        """Runs for as long as the phone stays connected. ``ws`` is accepted already."""
        device = Device(socket=ws)
        async with self._lock:
            old = self._device
            self._device = device
        if old is not None:
            self._fail_pending(old, DeviceOffline("another device took over"))
            try:
                await old.socket.close(code=CLOSE_REPLACED, reason="replaced by a newer connection")
            except Exception:  # already gone
                pass
        log.info("device connected")
        try:
            while True:
                raw = await ws.receive_text()
                device.last_seen = time.time()
                if len(raw) > MAX_FRAME_BYTES:
                    log.warning("dropped an oversized frame (%d bytes)", len(raw))
                    continue
                try:
                    msg = json.loads(raw)
                except ValueError:
                    log.warning("dropped a frame that is not JSON")
                    continue
                if isinstance(msg, dict):
                    self._on_message(device, msg)
        except WebSocketDisconnect:
            pass
        finally:
            async with self._lock:
                if self._device is device:
                    self._device = None
            self._fail_pending(device, DeviceOffline("the phone disconnected"))
            log.info("device disconnected")

    def _on_message(self, device: Device, msg: dict[str, Any]) -> None:
        kind = msg.get("type")
        if kind == "hello":
            device.name = str(msg.get("device") or "phone")[:80]
            device.app_version = str(msg.get("version") or "")[:40] or None
        elif kind == "state":
            data = msg.get("data")
            if isinstance(data, dict):
                device.state = data
                device.state_at = time.time()
        elif kind == "result":
            future = device.pending.pop(str(msg.get("id")), None)
            if future is not None and not future.done():
                future.set_result(msg)
        # "pong" and anything unknown only count as a sign of life.

    @staticmethod
    def _fail_pending(device: Device, error: Exception) -> None:
        for future in device.pending.values():
            if not future.done():
                future.set_exception(error)
        device.pending.clear()

    async def call(self, name: str, args: dict[str, Any] | None = None, timeout: float = 15.0) -> Any:
        """Sends one command and waits for its answer's ``data``."""
        device = self._device
        if device is None:
            raise DeviceOffline("the phone is not connected")
        cmd_id = f"c{next(self._ids)}"
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        device.pending[cmd_id] = future
        frame = json.dumps(
            {"id": cmd_id, "type": "cmd", "name": name, "args": args or {}},
            ensure_ascii=False,
        )
        try:
            async with device.send_lock:
                await device.socket.send_text(frame)
        except Exception as exc:
            device.pending.pop(cmd_id, None)
            raise DeviceOffline("could not reach the phone") from exc
        try:
            reply = await asyncio.wait_for(future, timeout)
        except asyncio.TimeoutError as exc:
            device.pending.pop(cmd_id, None)
            raise DeviceTimeout(f"the phone did not answer within {timeout:.0f} s") from exc
        if not reply.get("ok"):
            raise DeviceError(str(reply.get("error") or "the phone could not do that"))
        return reply.get("data")

    def status(self) -> dict[str, Any]:
        device = self._device
        if device is None:
            return {"connected": False}
        now = time.time()
        return {
            "connected": True,
            "device": device.name,
            "app_version": device.app_version,
            "connected_for_seconds": round(now - device.connected_at),
            "last_message_seconds_ago": round(now - device.last_seen),
            "last_state_seconds_ago": round(now - device.state_at) if device.state_at else None,
        }
