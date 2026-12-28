#!/bin/bash
# drop/receive.py の試験（BOXP-1409）。期待値は vault の okaeri-room-upload-spec.md「一式の直接配置」の表から決めた。
set -u
R="$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/drop" && pwd)/receive.py"; T=$(mktemp -d); trap 'kill $(jobs -p) 2>/dev/null; rm -rf "$T"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; sed 's/^/       /' "$D/log"; bad=1; fi; }
bad=0; port=18080
head -c 3000000 /dev/urandom > "$T/kit"; head -c 3000000 /dev/urandom > "$T/other"; head -c 2000000 "$T/kit" > "$T/short"
sum=$(sha256sum < "$T/kit" | cut -c1-64)
new() { D="$T/$1"; mkdir -p "$D/d"; port=$((port + 1)); }
go() { DROP_DIR="$D/d" DROP_NAME=k.tgz DROP_BYTES=3000000 DROP_SHA256="$sum" DROP_PORT=$port DROP_WAIT="${1:-60}" python3 -I "$R" >> "$D/log" 2>&1 & pid=$!; for _ in $(seq 50); do grep -q 待っています "$D/log" || ! kill -0 $pid 2>/dev/null && return; sleep 0.1; done; }
put() { curl -s -m 20 --noproxy '*' -T "$1" "http://127.0.0.1:$port/"; }
files() { (cd "$D/d" && find . -type f | sort | tr '\n' ' '); }

new normal; go
ok "大きさが違えば置かない" 'put "$T/short" | grep -q 大きさ && [ -z "$(files)" ]'
ok "中身が違えば置かない" 'put "$T/other" | grep -q 中身 && [ -z "$(files)" ]'
exec 3<>"/dev/tcp/127.0.0.1/$port"; printf 'PUT / HTTP/1.1\r\nHost: x\r\nContent-Length: 3000000\r\n\r\nabc' >&3; exec 3>&-
ok "途中で切れたら置かない" 'for _ in $(seq 50); do grep -q 途中で "$D/log" && break; sleep 0.1; done; grep -q 途中で "$D/log" && [ -z "$(files)" ]'
ok "その後でも、同じ物なら置いて終わる" '[ "$(put "$T/kit")" = ok ] && wait $pid && cmp -s "$T/kit" "$D/d/k.tgz" && [ "$(files)" = "./k.tgz ./k.tgz.received " ]'
go; ok "同じ物があれば受けずに終わる" 'wait $pid && grep -q already "$D/log"'
rm "$D/d/k.tgz"; : > "$D/log"; go; ok "使われて消えた後も、印があれば受けない" 'wait $pid && grep -q already "$D/log" && [ ! -e "$D/d/k.tgz" ]'

new exists; echo mine > "$D/d/k.tgz"; go
ok "同じ名前の別の物は上書きせず失敗" '! wait $pid && [ "$(cat "$D/d/k.tgz")" = mine ]'

new race; go; echo mine > "$D/d/k.tgz"
ok "待つ間に別の物ができても上書きしない" 'put "$T/kit" | grep -q 置けません && [ "$(cat "$D/d/k.tgz")" = mine ] && [ "$(files)" = "./k.tgz " ]'; kill $pid

new late; go 1; ok "期限まで来なければ失敗で終わる" '! wait $pid && [ -z "$(files)" ]'
[ $bad = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
