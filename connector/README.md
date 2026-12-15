# BitChord+ Claude 連接器

讓 Claude（網頁、桌面、手機 App 都可以）直接控制你手機上的 BitChord+：查現在在放什麼、搜尋、播放、加入佇列、按讚、加進播放清單。

```
Claude ──HTTPS──▶ Caddy (443) ──▶ 連接器 (127.0.0.1:8080) ◀──WebSocket── 手機上的 BitChord+
```

- 手機不用開任何對外的埠，是手機主動連回伺服器（`/device`）。
- Claude 要先用 **你的 GitHub 帳號** 登入，其他帳號登入了也會被擋（`ALLOWED_GITHUB_LOGIN`）。
- `/mcp` 只放行 Anthropic 伺服器的 IP（Caddyfile 裡），其他人連進來會拿到 403。

## 17 個工具

| 類型 | 工具 |
|---|---|
| 讀取 | `now_playing`、`get_queue`、`search`、`list_my_playlists`、`get_playlist`、`recently_played`、`device_status` |
| 控制 | `set_playing`、`skip`、`seek`、`set_volume`、`set_mode`、`play`、`add_to_queue` |
| 資料庫（會改你的 YouTube Music 帳號） | `like_song`、`add_to_playlist`、`create_playlist` |

在「一起聽」派對裡：主持人鎖住控制時，只有播放／暫停和讀取能用；`play` 會被拒絕（會讓手機離開派對的佇列），請改用 `add_to_queue`，最多 25 首。

## 架設（小主機：HP ProDesk 600 G3 Mini + Proxmox）

1. **建 LXC**：Debian 12 範本，1 核、1 GB 記憶體、8 GB 硬碟就夠。建立時勾 `Nesting`（Options → Features → nesting=1），Docker 才跑得起來。Options → Start at boot 打開。
2. **裝 Docker**（在 LXC 裡）：
   ```sh
   apt update && apt install -y curl git
   curl -fsSL https://get.docker.com | sh
   ```
3. **DNS**：在你的網域加一筆 A 紀錄，`music.lee.imi.tw` 指向家裡的對外 IP。
4. **路由器**：把 TCP 80 和 443 轉到這台 LXC 的區網 IP（建議在路由器把它設成固定 IP）。80 是 Caddy 申請憑證用的。
5. **GitHub OAuth App**：GitHub → Settings → Developer settings → OAuth Apps → New OAuth App
   - Homepage URL：`https://music.lee.imi.tw`
   - Authorization callback URL：`https://music.lee.imi.tw/auth/callback`
   - 建好後產生一組 Client secret。
6. **抓程式、填設定**：
   ```sh
   git clone -b claude-connector https://github.com/Geven2442/BitChordPlus.git
   cd BitChordPlus/connector
   cp .env.example .env
   openssl rand -hex 32   # 這串當 DEVICE_TOKEN
   nano .env
   ```
   Client ID、Client secret、DEVICE_TOKEN 都只填在這台機器的 `.env`，**不要貼到任何聊天裡**。
7. **啟動**：
   ```sh
   docker compose up -d --build
   docker compose logs -f
   ```
   看到 Caddy 拿到憑證、`curl https://music.lee.imi.tw/healthz` 回 `{"ok": true, ...}` 就成功了。
8. **接上 Claude**：claude.ai → 設定 → Connectors → Add custom connector，網址填 `https://music.lee.imi.tw/mcp`，按 Connect 後用 GitHub 登入。
9. **接上手機**：BitChord+ → 設定 → Claude 連接器，填 `https://music.lee.imi.tw` 和同一串 DEVICE_TOKEN，打開「連線」。看到「已連線」就好了。
10. **試試看**：跟 Claude 說「現在在放什麼？」或「放周杰倫的晴天」。

## 樹莓派備案

同一份 `docker-compose.yml` 在樹莓派上也能跑（映像檔是 `python:3.13-slim` 和 `caddy:2`，都有 arm64）。路由器的 80／443 改轉到樹莓派就行，兩台不要同時開。

## 常見問題

- **Claude 說 403**：Anthropic 可能換了 IP。看 <https://platform.claude.com/docs/en/api/ip-addresses>，把新的範圍填到 `.env` 的 `MCP_ALLOWED_IPS`（用空格分開），再 `docker compose up -d`。
- **Claude 說手機沒連線**：手機的 BitChord+ 被系統關掉了，或在省電模式。打開 App 一下就會重連。
- **手機顯示「伺服器不接受這個裝置權杖」**：手機和 `.env` 的 DEVICE_TOKEN 不一樣，重新貼一次。
- **手機顯示「另一台裝置已經連上」**：同一時間只能接一台；在想用的那台把「連線」關掉再打開。
- **換掉 GitHub Client secret 之後 Claude 要重新登入**：沒設 `JWT_SIGNING_KEY` 時，登入用的金鑰是從 secret 算出來的。

## 開發

```sh
python -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt pytest httpx websockets
pytest -q
```
