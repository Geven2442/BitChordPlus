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

## 裝在現有的 Docker VM（小主機 VM 101）

這台 VM 已經有一個 Caddy 在幫 `lee.imi.tw` 轉到 Home Assistant，路由器的 80／443 也已經指到它（192.168.31.169）。80／443 只能給一個程式用，所以連接器**不開自己的 Caddy**，改成讓同一個 Caddy 多服務一個子網域 `music.lee.imi.tw`。Home Assistant 那邊不用動。

1. **DNS**：在管理 `lee.imi.tw` 的地方，加一筆 `music.lee.imi.tw`，CNAME 指向 `lee.imi.tw`（或 A 紀錄指向同一個對外 IP）。等它生效：`nslookup music.lee.imi.tw` 回的 IP 和 `lee.imi.tw` 一樣。
2. **GitHub OAuth App**：GitHub → Settings → Developer settings → OAuth Apps → New OAuth App
   - Homepage URL：`https://music.lee.imi.tw`
   - Authorization callback URL：`https://music.lee.imi.tw/auth/callback`
   - 建好後產生一組 Client secret。
3. **抓程式、填設定**（在 VM 101 裡）：
   ```sh
   git clone -b claude-connector https://github.com/Geven2442/BitChordPlus.git ~/BitChordPlus
   cd ~/BitChordPlus/connector
   cp .env.example .env
   openssl rand -hex 32   # 這串當 DEVICE_TOKEN
   nano .env
   ```
   Client ID、Client secret、DEVICE_TOKEN 都只填在這台 VM 的 `.env`，**不要貼到任何聊天裡**。
4. **啟動連接器**（只有連接器，不含 Caddy）：
   ```sh
   docker compose up -d --build
   curl http://127.0.0.1:8080/healthz    # 回 {"ok": true, ...} 就對了
   ```
5. **把舊的單行 Caddy 換成設定檔版**：先 `docker ps` 確認現在那個叫 `caddy` 的容器還是筆記裡那行指令（如果你之後改過，先告訴我）。然後：
   ```sh
   mkdir -p ~/caddy
   cp ~/BitChordPlus/connector/Caddyfile.shared ~/caddy/Caddyfile
   docker run --rm -v ~/caddy/Caddyfile:/etc/caddy/Caddyfile:ro caddy:2 caddy validate --config /etc/caddy/Caddyfile
   docker rm -f caddy
   docker run -d --name caddy --restart unless-stopped --network host \
     -v caddy_data:/data -v caddy_config:/config \
     -v ~/caddy/Caddyfile:/etc/caddy/Caddyfile:ro caddy:2
   docker logs -f caddy
   ```
   沿用同一個 `caddy_data`，`lee.imi.tw` 的憑證會留著，`music.lee.imi.tw` 會自己去申請新的。換的時候 Home Assistant 的外網會斷幾秒。之後改設定只要 `docker exec caddy caddy reload --config /etc/caddy/Caddyfile`。
6. **確認兩邊都通**：手機用行動網路開 `https://lee.imi.tw`（Home Assistant）和 `https://music.lee.imi.tw/healthz`（連接器）。
7. **接上 Claude**：claude.ai → 設定 → Connectors → Add custom connector，網址填 `https://music.lee.imi.tw/mcp`，按 Connect 後用 GitHub 登入。
8. **接上手機**：BitChord+ → 設定 → Claude 連接器，填 `https://music.lee.imi.tw` 和同一串 DEVICE_TOKEN，打開「連線」。看到「已連線」就好了。
9. **試試看**：跟 Claude 說「現在在放什麼？」或「放周杰倫的晴天」。

**萬一要退回去**：`docker rm -f caddy`，再跑一次筆記裡原本那行 `caddy reverse-proxy --from lee.imi.tw --to 192.168.31.114:80`。

## 樹莓派備案（沒有現成 Caddy 的機器）

連接器自己帶一個 Caddy：在 `.env` 填好 `PUBLIC_HOST`，用 `docker compose --profile standalone up -d --build` 啟動，路由器的 80／443 改轉到那台。兩台不要同時接同一個網域。

## 常見問題

- **Claude 說 403**：Anthropic 可能換了 IP。看 <https://platform.claude.com/docs/en/api/ip-addresses>，把新的範圍改進 `~/caddy/Caddyfile` 的 `remote_ip` 那行再 reload（樹莓派版是填 `.env` 的 `MCP_ALLOWED_IPS`）。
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
