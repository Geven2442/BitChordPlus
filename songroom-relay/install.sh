#!/usr/bin/env bash
# Puts the 點歌房 relay on a machine with Docker, or updates it. Safe to run again:
# the key is kept. It only ever touches its own container, image and folder.
#
#   install.sh ktv.example.com [port]                     uses the certificate Caddy keeps in Docker
#   CERTS=/etc/letsencrypt install.sh ktv.example.com     or the one in this folder or Docker volume
#   install.sh --behind-proxy https://ktv.example.com [port]   plain HTTP on 127.0.0.1 for your own proxy
set -euo pipefail

SOURCE=https://raw.githubusercontent.com/Geven2442/BitChordPlus/main/songroom-relay
FILES="Dockerfile go.mod go.sum main.go certs.go relay.go limiter.go setup.html closed.html"
NAME=songroom-relay
FOLDER="${HOME:-/root}/bitchord-songroom"

stop() { printf '\n✗ %s\n' "$*" >&2; exit 1; }
step() { printf '\n▸ %s\n' "$*"; }

proxy=
if [ "${1:-}" = --behind-proxy ]; then
  proxy=1
  shift
  url="${1:-}"
  url="${url%/}"
  [[ "$url" =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?$ ]] || stop "用法：install.sh --behind-proxy https://ktv.example.com [埠]"
  port="${2:-8790}"
  retry="--behind-proxy $url"
else
  domain="${1:-}"
  [[ "$domain" =~ ^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+$ ]] || stop "用法：install.sh 你的網域 [埠]，例如 install.sh ktv.example.com 8443"
  port="${2:-8443}"
  url="https://$domain"
  [ "$port" = 443 ] || url="$url:$port"
  retry="$domain"
fi
if ! [[ "$port" =~ ^[0-9]{1,5}$ ]] || [ "$port" -lt 1 ] || [ "$port" -gt 65535 ]; then
  stop "埠要是 1 到 65535 的數字"
fi

command -v docker >/dev/null || stop "這台機器沒有 Docker"
docker=(docker)
if ! docker info >/dev/null 2>&1; then
  if command -v sudo >/dev/null; then docker=(sudo docker); fi
  "${docker[@]}" info >/dev/null 2>&1 || stop "連不到 Docker，確認它有在跑，而且你有權限用"
fi

certs="${CERTS:-}"
if [ -z "$proxy" ] && [ -z "$certs" ]; then
  # The volume or folder a running Caddy keeps its certificates in.
  while read -r id image; do
    [[ "$image" =~ (^|/)caddy([:@]|$) ]] || continue
    certs=$("${docker[@]}" inspect -f '{{range .Mounts}}{{if eq .Destination "/data"}}{{if eq .Type "volume"}}{{.Name}}{{else}}{{.Source}}{{end}}{{end}}{{end}}' "$id" </dev/null)
    if [ -n "$certs" ]; then break; fi
  done < <("${docker[@]}" ps --format '{{.ID}} {{.Image}}')
  [ -n "$certs" ] || stop "找不到 Caddy 的憑證。用 CERTS=憑證資料夾 指定，或改用 --behind-proxy（說明在 README）"
fi

own=$("${docker[@]}" ps -aq -f "name=^/$NAME\$")
if [ -z "$own" ] && (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
  stop "埠 $port 已經有別的程式在用，換一個，例如：install.sh $retry 8444"
fi

step "下載程式"
mkdir -p "$FOLDER/src"
chmod 700 "$FOLDER"
for file in $FILES; do
  curl -fsSL --retry 3 "${RELAY_SOURCE:-$SOURCE}/$file" -o "$FOLDER/src/$file" || stop "下載 $file 失敗"
done

if [ ! -s "$FOLDER/key" ]; then
  (umask 077; head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' >"$FOLDER/key")
fi
(
  umask 077
  {
    echo "HOST_KEY=$(cat "$FOLDER/key")"
    echo "PUBLIC_URL=$url"
    echo "PORT=8443"
    if [ -n "$proxy" ]; then echo "TRUST_PROXY=1"; else echo "CERT_DIR=/certs"; fi
  } >"$FOLDER/env"
)

step "建立映像檔（第一次要一兩分鐘）"
"${docker[@]}" build -q -t "$NAME" "$FOLDER/src" >/dev/null || stop "建立失敗，錯誤在上面"

step "啟動"
if [ -n "$own" ]; then "${docker[@]}" rm -f "$NAME" >/dev/null; fi
run=(--name "$NAME" --restart unless-stopped --env-file "$FOLDER/env" --read-only --cap-drop ALL
  --security-opt no-new-privileges --memory 128m --pids-limit 100 --log-opt max-size=1m --log-opt max-file=2)
if [ -n "$proxy" ]; then
  run+=(--user 65534:65534 -p "127.0.0.1:$port:8443")
else
  run+=(-p "$port:8443" -v "$certs:/certs:ro")
fi
"${docker[@]}" run -d "${run[@]}" "$NAME" >/dev/null || stop "啟動失敗，錯誤在上面"
up=
for _ in $(seq 20); do
  if "${docker[@]}" exec "$NAME" /relay check >/dev/null 2>&1; then up=1; break; fi
  sleep 0.5
done
if [ -z "$up" ]; then
  "${docker[@]}" logs --tail 2 "$NAME" >&2 || true
  "${docker[@]}" rm -f "$NAME" >/dev/null
  stop "伺服器起不來，原因在上面那幾行"
fi

step "好了，用放歌的那支手機掃這個，再按「加到 BitChord+」"
"${docker[@]}" exec "$NAME" /relay link
echo
echo "這個連結帶有金鑰，只給你自己的手機用，別貼到公開的地方。"

if curl -fsS -m 8 "$url/healthz" >/dev/null 2>&1; then
  echo "從這台機器用 $url 連得到。最後請用手機的行動網路確認一次。"
elif [ -n "$proxy" ]; then
  echo "還差一步：讓你的 HTTPS 代理把 $url 轉到 127.0.0.1:$port（要保留 WebSocket）。"
else
  address=$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n 's/.* src \([0-9.]*\).*/\1/p' || true)
  echo "還差一步：在路由器加一條通訊埠轉發，外部 TCP $port → ${address:-這台機器的 IP} 的 $port。"
fi
