# 點歌房伺服器（songroom-relay）

BitChord+ 的點歌房平常只有同一個 Wi-Fi 或熱點的人進得來。架了這個，朋友用行動網路也能點歌。

它只負責轉送：放歌的手機連出來，朋友開網頁，點歌的請求經過它送到手機。它不放歌、不碰 YouTube，也不把點歌內容存到硬碟。

App 沒有內建任何人的伺服器，**想用的人要自己架一台**。只有拿到金鑰的手機能在上面開房。

## 需要什麼

- 一台一直開著、裝了 Docker 的 Linux 電腦
- 一個指到你家的網域，和它的 HTTPS 憑證

## 安裝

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

最多同時開 5 間房，每間最多 40 人。

## English

A small relay that lets friends reach a BitChord+ song room from any network. The app ships with no shared server: whoever wants this runs their own, and only phones holding its key can open rooms on it. Run `install.sh <domain> [port]` on a Docker host that already runs Caddy in Docker, or `install.sh --behind-proxy https://<domain>` behind your own HTTPS proxy, then scan the code it prints with the phone that plays.
