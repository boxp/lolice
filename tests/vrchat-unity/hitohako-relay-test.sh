#!/bin/bash
# hitohako/relay.py の試験（BOXP-1529。6体を更新した BOXP-1493 の物と同じ）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md 6節の表と、vrchat-update-spec.md 8節から決めた。
set -u
H="${HITOHAKO_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)}"; T=$(mktemp -d); PORT=${PORT:-18493}; U="http://127.0.0.1:$PORT"
trap 'kill $pid 2>/dev/null; rm -rf "${T:?}"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; tail -n 4 "$T/log" 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
mkdir "$T/in" "$T/out" "$T/out/dir"; head -c 3000000 /dev/urandom > "$T/kit"; echo "$(sha256sum < "$T/kit" | cut -c1-64) 3000000" > "$T/kit.txt"; echo '{"plans":[]}' > "$T/plans"; echo "$(sha256sum < "$T/plans" | cut -c1-64) $(stat -c %s "$T/plans")" > "$T/plans.txt"
RELAY_IN="$T/in" RELAY_OUT="$T/out" RELAY_APP="$T" RELAY_PORT=$PORT RELAY_SECONDS="${SECONDS_LIMIT:-60}" python3 -I "$H/relay.py" > "$T/log" 2>&1 & pid=$!
c() { curl -sS --noproxy '*' --path-as-is -m 20 -o "$T/body" -w '%{http_code}' "$@"; }
for _ in $(seq 50); do [ "$(c "$U/state" 2>/dev/null)" = 200 ] && break; sleep 0.1; done
ok "まだ何も無い" '[ "$(c "$U/state")" = 200 ] && [ "$(jq -c "[.in,.out,.status]" "$T/body")" = "[[],[],null]" ]'
head -c 3000000 /dev/urandom > "$T/other"; ok "sha256 が違う一式は置かない" '[ "$(c -T "$T/other" "$U/kit")" = 422 ] && [ -z "$(ls -A "$T/in")" ]'
head -c 10 "$T/kit" > "$T/short"; ok "大きさが違う一式は置かない" '[ "$(c -T "$T/short" "$U/kit")" = 422 ] && [ -z "$(ls -A "$T/in")" ]'
ok "正しい一式を置く" '[ "$(c -T "$T/kit" "$U/kit")" = 200 ] && cmp -s "$T/kit" "$T/in/kit.tgz" && [ "$(ls -A "$T/in")" = kit.tgz ]'
printf 'PUT /kit HTTP/1.1\r\nHost: x\r\nContent-Length: 3000000\r\n\r\nabc' | timeout 5 python3 -I -c 'import socket,sys; s=socket.create_connection(("127.0.0.1",int(sys.argv[1]))); s.sendall(sys.stdin.buffer.read()); s.close()' "$PORT"; sleep 0.5
ok "途中で切れた物は置かず、前の物はそのまま" 'cmp -s "$T/kit" "$T/in/kit.tgz" && [ "$(ls -A "$T/in")" = kit.tgz ]'
echo '{"plans":{}}' > "$T/plansx"; ok "sha256 が違う計画は置かない" '[ "$(c -T "$T/plansx" "$U/plans")" = 422 ] && [ "$(ls -A "$T/in")" = kit.tgz ]'
ok "一式の口に計画を、計画の口に一式を送っても置かない" '[ "$(c -T "$T/plans" "$U/kit")" = 422 ] && [ "$(c -T "$T/kit" "$U/plans")" = 422 ] && cmp -s "$T/kit" "$T/in/kit.tgz" && [ "$(ls -A "$T/in")" = kit.tgz ]'
ok "正しい計画を置く" '[ "$(c -T "$T/plans" "$U/plans")" = 200 ] && cmp -s "$T/plans" "$T/in/plans.json" && [ "$(ls -A "$T/in" | xargs)" = "kit.tgz plans.json" ]'
p() { printf '%s' "$1" > "$T/plan"; c -T "$T/plan" "$U/plan"; }
for w in 1 '2 build' '30 update' '5 build seifuku taiso' '6 build henshin seifuku shifuku kani taiso mizugi' '7 build mizugi' '4 build'; do ok "依頼を置く: $w" '[ "$(p "$w")" = 200 ] && [ "$(cat "$T/in/plan")" = "$w" ]'; done
for w in '' build '2; rm x' '2 play' '2 upload' '2 update build' '1234 build' $'2 update\nx' '2 update seifuku' '2 build ../x' '2 build dress' '2 seifuku' '2 build  taiso' '2 build taiso ' '2 build build' '2 build henshin henshin henshin henshin henshin henshin henshin' "5 $(printf 'a%.0s' {1..300})"; do ok "依頼を断る: ${w:0:20}" '[ "$(p "$w")" = 400 ] && [ "$(cat "$T/in/plan")" = "4 build" ]'; done
echo result > "$T/out/a1-1.tar"; echo '{"state":"idle"}' > "$T/out/status.json"; echo secret > "$T/secret"; ln -s "$T/secret" "$T/out/link"; echo half > "$T/out/.half"
ok "結果を取る" '[ "$(c "$U/out/a1-1.tar")" = 200 ] && [ "$(cat "$T/body")" = result ]'
ok "様子が見える" '[ "$(c "$U/state")" = 200 ] && [ "$(jq -c "[.in[].name,.out[].name,.status.state]" "$T/body")" = "[\"kit.tgz\",\"plan\",\"plans.json\",\"a1-1.tar\",\"status.json\",\"idle\"]" ]'
for x in out/../secret out/%2e%2e/secret out/link out/dir out/.half out/none out/ 'out/dir/../a1-1.tar' in/kit.tgz kit ''; do ok "返さない: /$x" '[ "$(c "$U/$x")" = 404 ] && ! grep -q secret "$T/body"'; done
ok "決めた操作のほかは断る" '[ "$(c -T "$T/short" "$U/out/a1-1.tar")" = 404 ] && [ "$(c -X POST -d x "$U/plan")" = 501 ] && [ "$(c -X DELETE "$U/kit")" = 501 ] && [ "$(cat "$T/out/a1-1.tar")" = result ]'
kill $pid; wait $pid 2>/dev/null
RELAY_IN="$T/in" RELAY_OUT="$T/out" RELAY_APP="$T" RELAY_PORT=$PORT RELAY_SECONDS=1 timeout 20 python3 -I "$H/relay.py" > "$T/log" 2>&1; ok "決めた時間で、自分から正常に終わる" '[ '$?' = 0 ]'
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
