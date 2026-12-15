"""Only the configured GitHub login gets through, whoever else signs in."""

import asyncio
from unittest.mock import patch

from fastmcp.server.auth.auth import AccessToken
from fastmcp.server.auth.providers.github import GitHubProvider

from bitchord_connector.server import Settings, make_auth


def provider(tmp_path, monkeypatch):
    monkeypatch.setenv("FASTMCP_HOME", str(tmp_path))
    s = Settings(
        public_url="https://music.example.com",
        device_token="x" * 40,
        github_client_id="Ov23liTEST",
        github_client_secret="secret-secret-secret",
        allowed_github_login="Geven2442",
    )
    return make_auth(s)


def token(login):
    return AccessToken(token="t", client_id="c", scopes=["read:user"], claims={"login": login})


def test_owner_passes_and_others_do_not(tmp_path, monkeypatch):
    p = provider(tmp_path, monkeypatch)
    for login, allowed in [("Geven2442", True), ("geven2442", True), ("someone-else", False), (None, False)]:
        with patch.object(GitHubProvider, "load_access_token", return_value=token(login)):
            result = asyncio.run(p.load_access_token("jwt"))
        assert (result is not None) is allowed, login
    with patch.object(GitHubProvider, "load_access_token", return_value=None):
        assert asyncio.run(p.load_access_token("jwt")) is None
