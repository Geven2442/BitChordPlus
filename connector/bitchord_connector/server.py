"""BitChord+ connector for Claude: a remote MCP server that relays to the phone.

Claude talks MCP (Streamable HTTP) to ``/mcp``; the phone holds a WebSocket on
``/device``; every tool here is one command passed from the first to the second.
The phone does the real work with its own YouTube Music sign-in, so no music
account credential ever reaches this server.

Run with ``python -m bitchord_connector`` (see ``__main__.py``) or through the
Docker image in this folder.
"""

from __future__ import annotations

import hmac
import logging
import os
from dataclasses import dataclass
from typing import Annotated, Any, Literal

from fastmcp import FastMCP
from fastmcp.exceptions import ToolError
from fastmcp.server.auth import AuthProvider
from fastmcp.server.auth.auth import AccessToken
from fastmcp.server.auth.providers.github import GitHubProvider
from mcp.types import ToolAnnotations
from pydantic import Field
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import WebSocketRoute
from starlette.websockets import WebSocket

from .relay import CLOSE_BAD_TOKEN, DeviceError, DeviceHub, DeviceOffline, DeviceTimeout

log = logging.getLogger("bitchord_connector")

INSTRUCTIONS = """\
Controls BitChord+, the owner's YouTube Music app on their Android phone.
Every tool is carried out by the phone itself, so the phone has to be online
with BitChord+ running; device_status says whether it is.
To play something by name: search first, then play with the video_id or
playlist_id from the results. Playing a single song starts a radio from it,
the way tapping a search result in the app does.
like_song, add_to_playlist and create_playlist change the owner's YouTube Music
library; only call them when the owner asked for that change.
While the phone is in a Listen Together party that someone else hosts, playback
controls are refused by the app; say so rather than retrying.
"""


@dataclass(frozen=True)
class Settings:
    public_url: str
    device_token: str
    github_client_id: str | None = None
    github_client_secret: str | None = None
    allowed_github_login: str | None = None
    jwt_signing_key: str | None = None

    @classmethod
    def from_env(cls) -> "Settings":
        def need(name: str) -> str:
            value = os.environ.get(name, "").strip()
            if not value:
                raise SystemExit(f"{name} is not set (see .env.example)")
            return value

        token = need("DEVICE_TOKEN")
        if len(token) < 32:
            raise SystemExit("DEVICE_TOKEN must be at least 32 characters; make one with `openssl rand -hex 32`")
        return cls(
            public_url=need("PUBLIC_URL").rstrip("/"),
            device_token=token,
            github_client_id=need("GITHUB_CLIENT_ID"),
            github_client_secret=need("GITHUB_CLIENT_SECRET"),
            allowed_github_login=need("ALLOWED_GITHUB_LOGIN"),
            jwt_signing_key=os.environ.get("JWT_SIGNING_KEY") or None,
        )


class SingleUserGitHubProvider(GitHubProvider):
    """GitHub sign-in that lets exactly one GitHub account through.

    GitHub will happily sign in anybody with an account; being able to sign in
    is not the same as being the owner. Every request's token is checked
    against the one login named in the settings, so a stranger who completes
    the GitHub flow still gets a 401 on every call.
    """

    def __init__(self, *, allowed_login: str, **kwargs: Any) -> None:
        super().__init__(**kwargs)
        self._allowed_login = allowed_login.casefold()

    async def load_access_token(self, token: str) -> AccessToken | None:  # type: ignore[override]
        result = await super().load_access_token(token)
        if result is None:
            return None
        login = str((result.claims or {}).get("login") or "").casefold()
        if login != self._allowed_login:
            log.warning("refused a signed-in GitHub account that is not the owner")
            return None
        return result


def make_auth(settings: Settings) -> AuthProvider:
    assert settings.github_client_id and settings.github_client_secret and settings.allowed_github_login
    return SingleUserGitHubProvider(
        allowed_login=settings.allowed_github_login,
        client_id=settings.github_client_id,
        client_secret=settings.github_client_secret,
        base_url=settings.public_url,
        # read:user is all /user needs; the default "user" scope would also
        # grant write access to the profile, which nothing here uses.
        required_scopes=["read:user"],
        # One GitHub API round trip per tool call otherwise.
        cache_ttl_seconds=300,
        jwt_signing_key=settings.jwt_signing_key,
    )


READ = ToolAnnotations(readOnlyHint=True, openWorldHint=False)
CONTROL = ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=True, openWorldHint=False)
LIBRARY = ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=False, openWorldHint=True)

VideoId = Annotated[str, Field(description="YouTube video id from search, now_playing or a playlist, e.g. 'dQw4w9WgXcQ'", min_length=5, max_length=20)]
PlaylistId = Annotated[str, Field(description="Playlist id from list_my_playlists or search (with or without the 'VL' prefix)", min_length=2, max_length=80)]


def build_mcp(hub: DeviceHub, auth: AuthProvider | None) -> FastMCP:
    mcp = FastMCP("BitChord+", instructions=INSTRUCTIONS, auth=auth)

    async def relay(name: str, args: dict[str, Any] | None = None, timeout: float = 15.0) -> Any:
        try:
            return await hub.call(name, {k: v for k, v in (args or {}).items() if v is not None}, timeout)
        except DeviceOffline as exc:
            raise ToolError(f"BitChord+ on the phone is not connected ({exc}). Ask the owner to open the app or check its connection.") from exc
        except DeviceTimeout as exc:
            raise ToolError(f"The phone did not answer in time ({exc}).") from exc
        except DeviceError as exc:
            raise ToolError(str(exc)) from exc

    # ---- reading -------------------------------------------------------

    @mcp.tool(annotations=READ)
    async def now_playing() -> dict:
        """What is playing on the phone right now: song, artist, position, play/pause, shuffle, repeat and volume."""
        return await relay("now_playing")

    @mcp.tool(annotations=READ)
    async def get_queue(
        limit: Annotated[int, Field(ge=1, le=100, description="How many upcoming songs to return")] = 20,
    ) -> dict:
        """The play queue: the current song and what plays after it."""
        return await relay("get_queue", {"limit": limit})

    @mcp.tool(annotations=READ)
    async def search(
        query: Annotated[str, Field(min_length=1, max_length=200)],
        kind: Literal["songs", "videos", "albums", "artists", "playlists", "all"] = "songs",
        limit: Annotated[int, Field(ge=1, le=25)] = 8,
    ) -> dict:
        """Searches YouTube Music through the phone's own account. Songs and videos come back with a video_id; albums, artists and playlists with a browse_id (playlists and albums can be played with play(playlist_id=...))."""
        return await relay("search", {"query": query, "kind": kind, "limit": limit}, timeout=30)

    @mcp.tool(annotations=READ)
    async def list_my_playlists() -> dict:
        """The owner's YouTube Music playlists (including Liked Music and saved ones), with their ids."""
        return await relay("list_playlists", timeout=30)

    @mcp.tool(annotations=READ)
    async def get_playlist(
        playlist_id: PlaylistId,
        limit: Annotated[int, Field(ge=1, le=200)] = 50,
    ) -> dict:
        """The songs in one playlist or album."""
        return await relay("get_playlist", {"playlist_id": playlist_id, "limit": limit}, timeout=45)

    @mcp.tool(annotations=READ)
    async def recently_played(limit: Annotated[int, Field(ge=1, le=50)] = 20) -> dict:
        """Songs the owner played recently, newest first, from their YouTube Music history."""
        return await relay("recently_played", {"limit": limit}, timeout=30)

    @mcp.tool(annotations=READ)
    async def device_status() -> dict:
        """Whether the phone is connected, which device and app version, and whether it is in a Listen Together party."""
        status = hub.status()
        if status.get("connected"):
            try:
                status.update(await hub.call("status", {}, timeout=5) or {})
            except (DeviceOffline, DeviceTimeout, DeviceError) as exc:
                status["note"] = f"connected, but the app did not answer a status check ({exc})"
        return status

    # ---- playback ------------------------------------------------------

    @mcp.tool(annotations=CONTROL)
    async def set_playing(playing: Annotated[bool, Field(description="true to play/resume, false to pause")]) -> dict:
        """Plays or pauses."""
        return await relay("set_playing", {"playing": playing})

    @mcp.tool(annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=False, openWorldHint=False))
    async def skip(direction: Literal["next", "previous"] = "next") -> dict:
        """Skips to the next song, or back to the previous one."""
        return await relay("skip", {"direction": direction})

    @mcp.tool(annotations=CONTROL)
    async def seek(
        position_seconds: Annotated[float | None, Field(ge=0, description="Jump to this point in the song")] = None,
        offset_seconds: Annotated[float | None, Field(description="Or move by this much; negative goes back")] = None,
    ) -> dict:
        """Moves within the current song. Give position_seconds or offset_seconds."""
        if (position_seconds is None) == (offset_seconds is None):
            raise ToolError("Give exactly one of position_seconds or offset_seconds.")
        return await relay("seek", {"position_seconds": position_seconds, "offset_seconds": offset_seconds})

    @mcp.tool(annotations=CONTROL)
    async def set_volume(percent: Annotated[int, Field(ge=0, le=100)]) -> dict:
        """Sets the phone's media volume, 0 to 100."""
        return await relay("set_volume", {"percent": percent})

    @mcp.tool(annotations=CONTROL)
    async def set_mode(
        shuffle: bool | None = None,
        repeat: Literal["off", "one", "all"] | None = None,
    ) -> dict:
        """Turns shuffle on or off and/or sets repeat. Leave out what should not change."""
        if shuffle is None and repeat is None:
            raise ToolError("Give shuffle, repeat or both.")
        return await relay("set_mode", {"shuffle": shuffle, "repeat": repeat})

    @mcp.tool(annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=False, openWorldHint=False))
    async def play(
        video_id: VideoId | None = None,
        playlist_id: PlaylistId | None = None,
        start_index: Annotated[int, Field(ge=0, description="With playlist_id: which song to start from")] = 0,
        shuffle: Annotated[bool | None, Field(description="With playlist_id: shuffle it")] = None,
    ) -> dict:
        """Starts playing now. video_id plays that one song (the app's AutoPlay, if on, continues after it); playlist_id plays a playlist or album from start_index. Refused while the phone is in a Listen Together party; use add_to_queue there."""
        if (video_id is None) == (playlist_id is None):
            raise ToolError("Give exactly one of video_id or playlist_id.")
        return await relay(
            "play",
            {"video_id": video_id, "playlist_id": playlist_id, "start_index": start_index, "shuffle": shuffle},
            timeout=45,
        )

    @mcp.tool(annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, idempotentHint=False, openWorldHint=False))
    async def add_to_queue(
        video_ids: Annotated[list[VideoId], Field(min_length=1, max_length=25)],
        play_next: Annotated[bool, Field(description="true: right after the current song; false: after the other queued songs")] = False,
    ) -> dict:
        """Adds songs to the play queue without interrupting the current song."""
        return await relay("add_to_queue", {"video_ids": video_ids, "play_next": play_next}, timeout=30)

    # ---- library (changes the owner's YouTube Music account) -----------

    @mcp.tool(annotations=LIBRARY)
    async def like_song(
        video_id: VideoId,
        rating: Literal["like", "dislike", "none"] = "like",
    ) -> dict:
        """Likes a song (adds it to Liked Music), dislikes it, or clears the rating. Changes the owner's YouTube Music account."""
        return await relay("rate", {"video_id": video_id, "rating": rating}, timeout=20)

    @mcp.tool(annotations=LIBRARY)
    async def add_to_playlist(
        playlist_id: PlaylistId,
        video_ids: Annotated[list[VideoId], Field(min_length=1, max_length=50)],
    ) -> dict:
        """Adds songs to one of the owner's playlists. Changes the owner's YouTube Music account."""
        return await relay("add_to_playlist", {"playlist_id": playlist_id, "video_ids": video_ids}, timeout=30)

    @mcp.tool(annotations=LIBRARY)
    async def create_playlist(
        title: Annotated[str, Field(min_length=1, max_length=150)],
        video_ids: Annotated[list[VideoId], Field(max_length=100)] = [],
        privacy: Literal["private", "unlisted", "public"] = "private",
    ) -> dict:
        """Creates a new playlist in the owner's account, optionally with songs in it. Private unless the owner asked otherwise."""
        return await relay("create_playlist", {"title": title, "video_ids": video_ids, "privacy": privacy}, timeout=30)

    return mcp


def build_app(settings: Settings, auth: AuthProvider | None = None, hub: DeviceHub | None = None):
    """The ASGI app: MCP on /mcp, the phone on /device, a health check on /healthz."""
    hub = hub or DeviceHub()
    mcp = build_mcp(hub, auth)

    @mcp.custom_route("/healthz", methods=["GET"])
    async def healthz(_: Request) -> JSONResponse:
        return JSONResponse({"ok": True, "phone_connected": hub.device is not None})

    async def device_endpoint(ws: WebSocket) -> None:
        header = ws.headers.get("authorization", "")
        presented = header[7:] if header.lower().startswith("bearer ") else ""
        if not presented or not hmac.compare_digest(presented.encode(), settings.device_token.encode()):
            # Accept-then-close so the app can read the code and stop retrying.
            await ws.accept()
            await ws.close(code=CLOSE_BAD_TOKEN, reason="wrong device token")
            log.warning("refused a device connection with a wrong token")
            return
        await ws.accept()
        await hub.serve(ws)

    host = settings.public_url.split("://", 1)[-1].split("/", 1)[0]
    app = mcp.http_app(path="/mcp", allowed_hosts=[host])
    app.router.routes.append(WebSocketRoute("/device", device_endpoint))
    app.state.hub = hub
    return app
