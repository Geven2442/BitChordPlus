# 點歌房伺服器（songroom-relay）

BitChord+ 的點歌房平常只有同一個 Wi-Fi 或熱點的人進得來。架了這個，朋友用行動網路也能點歌。

它只負責轉送：放歌的手機連出來，朋友開網頁，點歌的請求經過它送到手機。它不放歌、不碰 YouTube，也不把點歌內容存到硬碟。

App 沒有內建任何人的伺服器，**想用的人要自己架一台**。只有拿到金鑰的手機能在上面開房。

**第一次架，看[使用說明](https://geven2442.github.io/BitChordPlus/songroom/)比較快**，幾種方法都有一步一步寫，也能按「複製給 AI」讓 AI 帶你做。這頁是詳細資料。

## Cloudflare 免費版

不用電腦、網域，也不用設定路由器：

[![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/Geven2442/BitChordPlus/tree/main/songroom-relay/cloudflare)

部署後打開它給的 `workers.dev` 網址，在放歌的手機上按「這是我的伺服器」，再按「加到 BitChord+」。第一個按的人就是主人。免費方案每天 10 萬次請求，大約 10 個人連續點 6 個多小時。

金鑰弄丟時，在 Worker 的變數新增 `RESET`，填一個沒用過的值再部署，就能重新設定。

以下是裝在自己電腦上的方法。

## 需要什麼

- 一台一直開著的 Linux 電腦（舊電腦、迷你主機、樹莓派或租的雲端主機都行），裝好 [Docker](https://docs.docker.com/engine/install/)
- 一個指到這台電腦的網域
- 從外面連得進來。家裡的網路要有公用 IP，並在路由器設定通訊埠轉發

## 安裝

看你的情況選一種。

### 從零開始

先把網域指到你的公用 IP，再到路由器把外部 TCP 80 和 443 轉到這台電腦，然後把 `ktv.example.com` 換成你的網域，跑這兩行：

```bash
docker run -d --name caddy --restart unless-stopped --network host -v caddy_data:/data caddy:2 caddy reverse-proxy --from ktv.example.com --to 127.0.0.1:8790
curl -fsSL https://raw.githubusercontent.com/Geven2442/BitChordPlus/main/songroom-relay/install.sh | bash -s -- --behind-proxy https://ktv.example.com
```

第一行的 Caddy 負責申請和更新 HTTPS 憑證，第二行裝點歌房伺服器。80 或 443 已經有別的程式在用，就看下面兩種。

### 已經有 Caddy 跑在 Docker 裡

直接沿用 Caddy 的憑證，不會動到 Caddy 的設定：

```bash
curl -fsSL https://raw.githubusercontent.com/Geven2442/BitChordPlus/main/songroom-relay/install.sh | bash -s -- 你的網域 8443
```

再到路由器加一條通訊埠轉發：外部 TCP 8443 → 這台電腦的 8443。

憑證放在別處（例如 certbot）就指定資料夾。容器會讀到整個資料夾，權限是唯讀：

```bash
curl -fsSL https://raw.githubusercontent.com/Geven2442/BitChordPlus/main/songroom-relay/install.sh | CERTS=/etc/letsencrypt bash -s -- 你的網域 8443
```

### 用自己的反向代理

```bash
curl -fsSL https://raw.githubusercontent.com/Geven2442/BitChordPlus/main/songroom-relay/install.sh | bash -s -- --behind-proxy https://ktv.example.com
```

它會用一般 HTTP 開在 `127.0.0.1:8790`，由你的代理處理 HTTPS。代理要放行 WebSocket，並把訪客的 IP 接在 `X-Forwarded-For` 最後面。Caddy 只要這樣：

```
ktv.example.com {
	reverse_proxy 127.0.0.1:8790
}
```

請給它一個獨立的網域或埠，不要掛在別的服務底下的路徑。

## 加到手機

裝好後畫面會出現 QR code。用**放歌的那支手機**掃，再按「加到 BitChord+」（要 1.65 以上）。也可以複製那串連結，貼到「設定 → 點歌房 → 任何網路都能點歌」。

這個連結帶有金鑰，**別傳給來點歌的人**。他們掃的是 App 開房後的那個 QR code。

## 之後

| 要做什麼 | 指令 |
|---|---|
| 再看一次設定連結 | `docker exec songroom-relay /relay link` |
| 更新 | 再跑一次安裝指令，金鑰不變 |
| 換金鑰 | `rm ~/bitchord-songroom/key` 後再跑一次安裝指令 |
| 看紀錄 | `docker logs songroom-relay` |
| 移除 | `docker rm -f songroom-relay`，再刪掉 `~/bitchord-songroom` |

### 換手機

伺服器只認金鑰，不認手機，金鑰也不會跟著備份搬過去。

- **舊手機還在**：舊手機到「設定 → 點歌房 → 加到另一支手機或給朋友」，用新手機掃那個 QR code（要 1.66 以上）。
- **舊手機不在了**：在伺服器上執行 `docker exec songroom-relay /relay link`，用新手機掃。

舊手機的金鑰不會自動失效：還在手上就到「設定 → 點歌房」按「移除這台伺服器」，弄丟了就照上面換金鑰，再把還在用的手機重新加一次。

### 給朋友用

只是來點歌的人不用設定，掃房間的 QR code 就好。

朋友想用你的伺服器開自己的房，就讓他掃「加到另一支手機或給朋友」的 QR code。所有人用的是同一組金鑰，只給信得過的人；要收回就得換金鑰，其他人也要重新加一次。

最多同時開 5 間房，每間最多 40 人。

## English

A small relay that lets friends reach a BitChord+ song room from any network. The app ships with no shared server: whoever wants this runs their own, and only phones holding its key can open rooms on it. The easiest way is the Deploy to Cloudflare button above (free plan). On your own machine, run `install.sh <domain> [port]` on a Docker host that already runs Caddy in Docker, or `install.sh --behind-proxy https://<domain>` behind your own HTTPS proxy, then scan the code it prints with the phone that plays.
