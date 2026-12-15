"""End-to-end: a fake phone on /device, a real MCP client on /mcp.

Runs without GitHub sign-in (auth=None); the sign-in itself is FastMCP's and
is exercised by hand once the server is deployed.
"""

from __future__ import annotations

import asyncio
import json
import socket
import threading
import time

import pytest
import uvicorn
import websockets
from fastmcp import Client
from fastmcp.exceptions import ToolError

from bitchord_connector.relay import CLOSE_BAD_TOKEN
from bitchord_connector.server import Settings, build_app

TOKEN = "t" * 40


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture(scope="module")
def server():
    port = free_port()
    settings = Settings(public_url=f"http://127.0.0.1:{port}", device_token=TOKEN)
    app = build_app(settings, auth=None)
    config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="warning")
    srv = uvicorn.Server(config)
    thread = threading.Thread(target=srv.run, daemon=True)
    thread.start()
    for _ in range(100):
        if srv.started:
            break
        time.sleep(0.05)
    yield port
    srv.should_exit = True
    thread.join(timeout=5)


async def fake_phone(port: int, handler, ready: asyncio.Event, stop: asyncio.Event):
    async with websockets.connect(
        f"ws://127.0.0.1:{port}/device",
        additional_headers={"Authorization": f"Bearer {TOKEN}"},
    ) as ws:
        await ws.send(json.dumps({"type": "hello", "device": "Test phone", "version": "1.46-test"}))
        await ws.send(json.dumps({"type": "state", "data": {"videoId": "abc12345678", "isPlaying": True}}))
        ready.set()
        while not stop.is_set():
            try:
                raw = await asyncio.wait_for(ws.recv(), 0.2)
            except asyncio.TimeoutError:
                continue
            msg = json.loads(raw)
            reply = handler(msg)
            if reply is not None:
                await ws.send(json.dumps({"id": msg["id"], "type": "result", **reply}))


def test_tools_reach_the_phone(server):
    port = server
    seen = []

    def handler(msg):
        seen.append(msg)
        if msg["name"] == "now_playing":
            return {"ok": True, "data": {"title": "Song", "is_playing": True}}
        if msg["name"] == "status":
            return {"ok": True, "data": {"in_party": False}}
        if msg["name"] == "skip":
            return {"ok": False, "error": "The party host controls playback."}
        if msg["name"] == "search":
            return None  # never answers
        return {"ok": True, "data": {"done": True}}

    async def run():
        ready, stop = asyncio.Event(), asyncio.Event()
        phone = asyncio.create_task(fake_phone(port, handler, ready, stop))
        await asyncio.wait_for(ready.wait(), 5)
        await asyncio.sleep(0.2)
        try:
            async with Client(f"http://127.0.0.1:{port}/mcp") as client:
                names = {t.name for t in await client.list_tools()}
                assert len(names) == 17, names

                result = await client.call_tool("now_playing", {})
                assert result.data["title"] == "Song"

                status = await client.call_tool("device_status", {})
                assert status.data["connected"] is True
                assert status.data["device"] == "Test phone"
                assert status.data["in_party"] is False

                await client.call_tool("set_volume", {"percent": 30})
                assert seen[-1]["args"] == {"percent": 30}

                # None-valued arguments are not sent to the phone.
                await client.call_tool("set_mode", {"shuffle": True})
                assert seen[-1]["args"] == {"shuffle": True}

                with pytest.raises(ToolError, match="party host"):
                    await client.call_tool("skip", {"direction": "next"})

                with pytest.raises(ToolError, match="exactly one"):
                    await client.call_tool("play", {})

                with pytest.raises(ToolError):
                    await client.call_tool("set_volume", {"percent": 150})
        finally:
            stop.set()
            await phone

    asyncio.run(run())


def test_offline_phone_is_a_clear_error(server):
    async def run():
        await asyncio.sleep(0.3)  # let the previous phone's disconnect land
        async with Client(f"http://127.0.0.1:{server}/mcp") as client:
            with pytest.raises(ToolError, match="not connected"):
                await client.call_tool("now_playing", {})
            status = await client.call_tool("device_status", {})
            assert status.data["connected"] is False

    asyncio.run(run())


def test_wrong_device_token_is_refused(server):
    async def run():
        async with websockets.connect(
            f"ws://127.0.0.1:{server}/device",
            additional_headers={"Authorization": "Bearer wrong"},
        ) as ws:
            with pytest.raises(websockets.ConnectionClosed) as info:
                await ws.recv()
            assert info.value.rcvd.code == CLOSE_BAD_TOKEN

    asyncio.run(run())


def test_newer_phone_replaces_older(server):
    async def run():
        hdr = {"Authorization": f"Bearer {TOKEN}"}
        async with websockets.connect(f"ws://127.0.0.1:{server}/device", additional_headers=hdr) as first:
            await first.send(json.dumps({"type": "hello", "device": "old"}))
            await asyncio.sleep(0.1)
            async with websockets.connect(f"ws://127.0.0.1:{server}/device", additional_headers=hdr) as second:
                await second.send(json.dumps({"type": "hello", "device": "new"}))
                with pytest.raises(websockets.ConnectionClosed) as info:
                    await asyncio.wait_for(first.recv(), 3)
                assert info.value.rcvd.code == 4409

    asyncio.run(run())
