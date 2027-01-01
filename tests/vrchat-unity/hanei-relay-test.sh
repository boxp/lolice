#!/bin/bash
# 常設の反映の受け口（hanei/relay.py、BOXP-1548）の試験。期待値は vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節「受け口」の表から決めた。一式・計画・依頼・結果の渡し方は、一回限りの受け口（hitohako-relay-test.sh）と同じ決まり。
# 終わった回の置き場は、Pod からは「消えたフォルダーにつながったままの場所」に見える（中にいても、数えると 0 個の名前しか無い）。ここでは、そのフォルダーを今いる場所にしているプロセスの /proc/<番号>/cwd で同じ形を作る。
# 口へ送る担当の道具（scripts/vrchat-unity/hanei/hanei.sh）も、同じ口につないで見る（kubectl は偽物。Prometheus と Loki を読む ready と log は見ない）。
# 使い方: bash tests/vrchat-unity/hanei-relay-test.sh（どこでも流せる。約15秒。場面ごとに別の番号の口で、同時に流す。待つ長さは、機械が混んでいても足りるように取ってある）
set -u; export LC_ALL=C.UTF-8
R="${HANEI_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity" && pwd)/hanei}"; TOP=$(mktemp -d); trap 'kill $(jobs -p) 2>/dev/null; rm -rf "${TOP:?}"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; { tail -n 4 "$T/log"; cat "$T/body"; } 2>/dev/null | sed "s/^/       /"; touch "$TOP/failed"; fi; }
[ -f "$R/relay.py" ] || { echo "FAIL relay.py が無い"; exit 1; }
. "$R/kai.sh" # 依頼に使える言葉の決まり（good_plan）だけを使う
sum() { sha256sum < "$1" | cut -c1-64; }
app() { # $1=許可の番号 $2=期限まで何秒。読む設定を、いまの一式と計画で出す
  mkdir -p "$T/app"; jq -n --arg id "$1" --argjson s "$2" --arg k "$(sum "$T/kit")" --argjson kb "$(stat -c %s "$T/kit")" --arg p "$(sum "$T/plans")" --argjson pb "$(stat -c %s "$T/plans")" '{permit: $id, until: (now + $s | floor | todate), kit: {sha256: $k, bytes: $kb}, plans: {sha256: $p, bytes: $pb}}' > "$T/.k" && mv "$T/.k" "$T/app/kyoka.json"
}
start() { # $*=環境変数
  mkdir -p "$T/s/in" "$T/s/out/dir"; (cd "$T/s/in" && exec sleep 100) & held=$!; IN=/proc/$held/cwd; for _ in $(seq 50); do [ "$(readlink "$IN")" = "$T/s/in" ] && break; sleep 0.1; done
  env UKE_IN="$IN" UKE_OUT="$T/s/out" UKE_APP="$T/app" UKE_PORT="$PORT" UKE_PERMIT=boxp-1-1 UKE_TICK=0.2 "$@" python3 -I "$R/relay.py" > "$T/log" 2>&1 & pid=$!
  for _ in $(seq 150); do [ "$(c "$U/state" 2>/dev/null)" = 200 ] && return; kill -0 $pid 2>/dev/null || return; sleep 0.1; done
}
ends() { local i; for ((i = 0; i < 200; i++)); do kill -0 $pid 2>/dev/null || { wait $pid; return; }; sleep 0.1; done; return 9; } # 自分から正常に終わるか
lives() { kill -0 $pid 2>/dev/null && [ "$(c "$U/state")" = 200 ]; }
over() { rm -rf "${T:?}/s/in"; } # 回が終わって、置き場が外された
c() { curl -sS --noproxy '*' --path-as-is -m 20 -o "$T/body" -w '%{http_code}' "$@"; }
p() { printf '%s' "$1" > "$T/plan"; c -T "$T/plan" "$U/plan"; }
inside() { ls -A "$T/s/in" 2>/dev/null | xargs; }

s_give() { # 受け取りと、渡すこと
head -c 3000000 /dev/urandom > "$T/kit"; app boxp-1-1 3600; mkdir -p "$T/s/in"; touch "$T/s/in/.fixed-old" "$T/s/in/.plan-old"; start
ok "始まると、前の受け口の書きかけを外し、番号と期限を見せる" '[ "$(c "$U/state")" = 200 ] && [ "$(jq -c "[.permit,.open,.in,.out,.status]" "$T/body")" = "[\"boxp-1-1\",true,[],[],null]" ] && [ "$(jq -r .until "$T/body")" = "$(jq -r .until "$T/app/kyoka.json")" ] && [ -z "$(inside)" ]'
head -c 3000000 /dev/urandom > "$T/other"; ok "sha256 が違う一式は置かない" '[ "$(c -T "$T/other" "$U/kit")" = 422 ] && [ -z "$(inside)" ]'
head -c 10 "$T/kit" > "$T/short"; ok "大きさが違う一式は置かない" '[ "$(c -T "$T/short" "$U/kit")" = 422 ] && [ -z "$(inside)" ]'
ok "許可に書いた一式を置く" '[ "$(c -T "$T/kit" "$U/kit")" = 200 ] && cmp -s "$T/kit" "$T/s/in/kit.tgz" && [ "$(inside)" = kit.tgz ]'
printf 'PUT /kit HTTP/1.1\r\nHost: x\r\nContent-Length: 3000000\r\n\r\nabc' | timeout 5 python3 -I -c 'import socket,sys; s=socket.create_connection(("127.0.0.1",int(sys.argv[1]))); s.sendall(sys.stdin.buffer.read()); s.close()' "$PORT"; sleep 0.5
ok "途中で切れた物は置かず、前の物はそのまま" 'cmp -s "$T/kit" "$T/s/in/kit.tgz" && [ "$(inside)" = kit.tgz ]'
echo '{"plans":{}}' > "$T/plansx"; ok "sha256 が違う計画は置かない" '[ "$(c -T "$T/plansx" "$U/plans")" = 422 ] && [ "$(inside)" = kit.tgz ]'
ok "一式の口に計画を、計画の口に一式を送っても置かない" '[ "$(c -T "$T/plans" "$U/kit")" = 422 ] && [ "$(c -T "$T/kit" "$U/plans")" = 422 ] && [ "$(inside)" = kit.tgz ]'
ok "許可に書いた計画を置く" '[ "$(c -T "$T/plans" "$U/plans")" = 200 ] && cmp -s "$T/plans" "$T/s/in/plans.json" && [ "$(inside)" = "kit.tgz plans.json" ]'
long="5 $(printf 'a%.0s' {1..300})"; n=0; m=0
for w in 1 '2 build' '30 update' '5 build seifuku taiso' '6 build henshin seifuku shifuku kani taiso mizugi' '7 build dress2' '8 owari' '4 build' '' build owari '2; rm x' '2 play' '2 upload' '2 update build' '1234 build' $'2 update\nx' $'2 update\n' '2 update seifuku' '2 owari now' '2 build ../x' '2 build Dress' '2 seifuku' '2 build  taiso' '2 build taiso ' '2 build a b c d e f g h i j k l' '2 build a b c d e f g h i j k l m' "9 build$(printf ' abcdefghijklmno%s' p{,,,,,,,,,,,})" '２ build' "$long"; do
  rm -f "$T/s/in/plan"; code=$(p "$w"); m=$((m + 1)); if good_plan "$w"; then [ "$code" = 200 ] && [ "$(cat "$T/s/in/plan")" = "$w" ] && n=$((n + 1)) || echo "     置かない: $w（$code）"; else [ "$code" = 400 ] && [ ! -e "$T/s/in/plan" ] && n=$((n + 1)) || echo "     置いた: $w（$code）"; fi
done; ok "依頼に使える言葉は、流す側（kai.sh）と同じ（$n / $m）" '[ $n = $m ] && [ $m = 30 ]'
p '4 build' > /dev/null; echo result > "$T/s/out/1.tar"; echo '{"state":"idle"}' > "$T/s/out/status.json"; echo secret > "$T/secret"; ln -s "$T/secret" "$T/s/out/link"; echo half > "$T/s/out/.half"
ok "結果を取る" '[ "$(c "$U/out/1.tar")" = 200 ] && [ "$(cat "$T/body")" = result ]'
ok "様子が見える" '[ "$(c "$U/state")" = 200 ] && [ "$(jq -c "[.in[].name,.out[].name,.status.state]" "$T/body")" = "[\"kit.tgz\",\"plan\",\"plans.json\",\"1.tar\",\"status.json\",\"idle\"]" ]'
for x in out/../secret out/%2e%2e/secret out/link out/dir out/.half out/none out/ 'out/dir/../1.tar' in/kit.tgz app/kyoka.json kit ''; do ok "返さない: /$x" '[ "$(c "$U/$x")" = 404 ] && ! grep -q secret "$T/body"'; done
ok "決めた操作のほかは断る" '[ "$(c -T "$T/short" "$U/out/1.tar")" = 404 ] && [ "$(c -X POST -d x "$U/plan")" = 501 ] && [ "$(c -X DELETE "$U/kit")" = 501 ] && [ "$(cat "$T/s/out/1.tar")" = result ]'
}
s_closed() { # 表の、受け取らない3行
refuses() { local w; w=$(inside); [ "$(c -T "$T/kit" "$U/kit") $(c -T "$T/plans" "$U/plans") $(p '9 update')" = "409 409 409" ] && [ "$(inside)" = "$w" ] && [ "$(c "$U/state")" = 200 ] && [ "$(jq .open "$T/body")" = false ] && [ "$(c "$U/out/1.tar")" = 200 ]; } # 何も受け取らないが、様子と結果は渡す
app boxp-1-1 3600; start; echo result > "$T/s/out/1.tar"
app boxp-1-2 3600; ok "許可の番号が、口の番号と違う間（入れ替わりの途中）は、受け取らない" refuses
echo '{"permit": "none"}' > "$T/app/kyoka.json"; ok "許可が none なら、受け取らない" refuses
echo '{' > "$T/app/kyoka.json"; ok "許可が読めなければ、受け取らない" refuses
app boxp-1-1 -1; ok "期限の後は、受け取らない" refuses
jq '.until = "いつか"' "$T/app/kyoka.json" > "$T/k" && mv "$T/k" "$T/app/kyoka.json"; ok "期限が読めなければ、受け取らない" refuses
app boxp-1-1 3600; ok "許可が戻れば、また受け取る" '[ "$(p "9 update")" = 200 ] && [ "$(cat "$T/s/in/plan")" = "9 update" ]'
over; ok "回が終わった後は、受け取らない" refuses
}
s_tool() { # 担当の側の道具（scripts/vrchat-unity/hanei/hanei.sh）を、本物の口につないで流す
local S=${HANEI_TOOL:-$(cd "$(dirname "$0")/../../scripts/vrchat-unity/hanei" && pwd)/hanei.sh}; mkdir -p "$T/bin"; h() { env PATH="$T/bin:$PATH" HANEI_PORT="$PORT" HANEI_KYOKA="$T/app/kyoka.json" bash "$S" "$@" > "$T/body" 2>&1; }
printf '#!/bin/sh\necho "$*" >> %s/kubectl\ncat %s/pods\n' "$T" "$T" > "$T/bin/kubectl"; chmod +x "$T/bin/kubectl"; echo '{"items": []}' > "$T/pods"
app boxp-1-1 3600; start; ok "口の Pod がまだ無ければ、何も送らない" '! h send "$T/kit" "$T/plans" && [ -z "$(inside)" ]'
echo '{"items": [{"status": {"phase": "Pending"}}, {"status": {"phase": "Running", "podIP": "127.0.0.1"}}]}' > "$T/pods"
ok "一式と計画を送る。いまの許可の番号の口だけを探す" 'h send "$T/kit" "$T/plans" && [ "$(inside)" = "kit.tgz plans.json" ] && grep -q "app=hanei-uke,hanei-kyoka=boxp-1-1" "$T/kubectl"'
echo x > "$T/other"; ok "受け取られなければ、失敗で終わる" '! h send "$T/other" "$T/plans" && grep -q 大きさが違う "$T/body"'
ok "依頼を送る" 'h plan "2 update" && [ "$(cat "$T/s/in/plan")" = "2 update" ]'; ok "決めた言葉でない依頼は、失敗で終わる" '! h plan "2 play" && [ "$(cat "$T/s/in/plan")" = "2 update" ]'
echo '{"state":"idle","built":"kani"}' > "$T/s/out/status.json"; echo one > "$T/s/out/1.tar"; echo png > "$T/s/out/gate.png"; ok "様子を見る" 'h state && [ "$(jq -r .status.built "$T/body")" = kani ]'
ok "条件が合うまで待つ" 'h matsu ".status.state == \"idle\"" 1 && grep -q idle "$T/body"'
for m in 1.5 0 -1 分; do ok "待つ分が、1から上の整数でなければ、待たずに訳を出して失敗で終わる（$m）" '! h matsu ".status.state == \"idle\"" '"$m"' && grep -q "分は、1から上の整数で" "$T/body"'; done
ok "結果と様子を受け取る" 'h get "$T/got" && [ "$(cat "$T/got/1.tar" "$T/got/gate.png" | xargs)" = "one png" ] && [ "$(jq -r .status.state "$T/got/state.json")" = idle ]'
echo two > "$T/s/out/1.tar"; echo b > "$T/s/out/2.tar"; ok "中身の変わった結果は取り直し、前の物も残す。名前で選べる" 'h get "$T/got" "^1\\.tar" && [ "$(cat "$T/got/1.tar")" = two ] && [ "$(cat "$T/got/mae/"*1.tar)" = one ] && [ ! -e "$T/got/2.tar" ]'
chmod 000 "$T/s/out/1.tar"; ok "1つでも受け取れなければ、失敗で終わる。受け取れた物は残す" '! h get "$T/got2" && grep -q "受け取れない: 1.tar" "$T/body" && [ "$(cat "$T/got2/2.tar")" = b ] && [ ! -e "$T/got2/1.tar" ] && [ ! -e "$T/got2/1.tar.part" ]'; chmod 644 "$T/s/out/1.tar"
ok "知らない言葉では、使い方を出して失敗で終わる" '! h nani && grep -q matsu "$T/body"'
}
s_asked() { app boxp-1-1 3600; start UKE_AFTER=1; p '3 owari' > /dev/null; sleep 1.5; ok "owari を頼んでも、回が終わるまでは終わらない" lives; over; ok "担当が頼んだ owari で回が終わったら、少し後に自分で終わる" ends; }
s_again() { app boxp-1-1 3600; mkdir -p "$T/s/in"; printf '3 owari' > "$T/s/in/plan"; start UKE_AFTER=1; over; ok "口が起こし直されても、前に受け取った owari を覚えている" ends; }
s_unasked() { app boxp-1-1 3600; start UKE_AFTER=1; echo result > "$T/s/out/1.tar"; over; sleep 2.5; ok "頼んでいないのに回が終わった時は、結果を渡すために残る" 'lives && [ "$(c "$U/out/1.tar")" = 200 ] && [ "$(cat "$T/body")" = result ]'; }
s_late() { app boxp-1-1 1; start UKE_LATE=6; sleep 1.6; ok "期限が過ぎても、すぐには終わらない" lives; ok "期限の後、決めた時間がたつと、自分で終わる" ends; }
s_longer() { app boxp-1-1 1; start UKE_LATE=6; app boxp-1-1 3600; sleep 8; ok "期限が延びたら、延びた期限で数える" lives; app boxp-1-1 -10; ok "決めた時間が、もう過ぎていれば終わる" ends; }
s_lost() { app boxp-9-1 3600; start UKE_LOST=6; sleep 1; ok "番号の違う許可を見ても、すぐには終わらない（設定が後から届く事がある）" lives; app boxp-1-1 3600; sleep 6; ok "その間に、自分の番号の許可が届けば続ける" 'lives && [ "$(p "1")" = 200 ]'; app boxp-9-1 3600; ok "番号の違う許可が続いたら、自分で終わる" ends; }

i=0; for s in s_give s_closed s_tool s_asked s_again s_unasked s_late s_longer s_lost; do i=$((i + 1)); ( T=$TOP/$s; PORT=$((${PORT:-18540} + i)); U="http://127.0.0.1:$PORT"; pid=; held=; mkdir -p "$T"; trap 'kill $pid $held 2>/dev/null' EXIT; echo kit > "$T/kit"; echo '{"plans":[]}' > "$T/plans"; $s ) > "$TOP/$s.out" 2>&1 & done; wait
cat "$TOP"/*.out; n=$(cat "$TOP"/*.out | grep -c '^ok '); [ ! -e "$TOP/failed" ] && [ "$n" = 57 ] && echo "all ok（$n 件）" || { echo "FAILED（ok $n 件）"; exit 1; }
