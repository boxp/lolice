#!/bin/bash
# 常設の反映（BOXP-1548）を、担当の手順書（scripts/vrchat-unity/hanei/README.md の1〜7）の順に、道具（kyoka.bb・hanei.sh）・口（relay.py）・台本（run.sh・kai.sh）を本当につないで通す試験。
# ほかの試験は部品ごとなので、つなぎ目（道具が書いた許可と計画を台本が使えるか・口が渡す様子と結果で台帳を締められるか）は、ここで見る。期待値は手順書と、vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節から決めた。
# 偽物: Unity（hanei-run-test.sh の物を借りる）・本人の返事・票を読む道具・kubectl。台帳と git は、その場で作る使い捨て。通信は、この機械の中の口だけ。
# 使い方: bash tests/vrchat-unity/hanei-tooshi-test.sh（bb・python3・jq・git がある所。約20秒、混んでいると1分ほど。ほかの試験の「本人の Unity 役」が見える所では待ったり、その着を外したりするので、同時に流さない。別の票のコンテナの中の物も、ここから見える）
#   本物の一式で見る時は KIT=<kit.tgz> SETS=<sets.tsv> を付ける（読むだけ）
# shellcheck disable=SC2034,SC2154,SC1090 # 借りた部品の中の変数と、ok に渡す文の中で使う変数を、数え違えるため
set -u; export LC_ALL=C.UTF-8; HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../.." && pwd); T=$(mktemp -d); PORT="${PORT:-18690}"
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
n=0; ok() { if eval "$2"; then echo "ok   $1"; n=$((n + 1)); else echo "FAIL $1"; { tail -n 6 "$C/log"; tail -n 4 "$T/say" "$T/uke.log"; } 2>/dev/null | cut -c1-300 | sed "s/^/       /"; touch "$T/failed"; [ -z "${3:-}" ] || { echo "FAILED（ここで止める。ok $n 件）"; exit 1; }; fi; } # $3=これが駄目なら先へ進めない

# ---- 使い捨ての木（main に、常設の仕組みがつないである形）
D="$T/repo"; R="$D/argoproj/vrchat-unity/hanei"; mkdir -p "$D/argoproj" "$D/scripts"; cp -R "$ROOT/argoproj/vrchat-unity" "$D/argoproj/"; cp -R "$ROOT/scripts/vrchat-unity" "$D/scripts/"
f="$D/argoproj/vrchat-unity/kustomization.yaml"; sed -i '/^ *- hitohako *$/d' "$f"; grep -qE '^ *- hanei *$' "$f" || sed -i 's/^  - networkpolicy\.yaml$/&\n  - hanei/' "$f"
f="$D/scripts/vrchat-unity/hanei/kyoka.bb"; sed -i "s#^(def send-marks \"/work/#(def send-marks \"$T/tooshi/work/#" "$f"; grep -q "\"$T/tooshi/work/.ops/hanei/send\"" "$f" || { echo "FAIL 送った印の置き場を替えられない"; exit 1; }
G() { git -C "$D" -c user.name=t -c user.email=t@example.invalid "$@" > /dev/null 2>&1; }; merge() { G add -A && G commit -m x --allow-empty && G update-ref refs/remotes/origin/main HEAD; } # PR をマージした所
G init && echo '{"permit": "none"}' > "$R/kyoka.json" && merge || { echo "FAIL 木を作れない"; exit 1; }

# ---- 偽の Unity と、置き場の作り方を借りる。着は、次に使う見込みの7着
. <(sed -n '/^# ---- 偽物/,/^# ---- 許可/p' "$HERE/hanei-run-test.sh")
sets="$(cat "${SETS:-/dev/null}")"; [ -n "$sets" ] || sets=$'henshin\tHitohakoHenshin7\tひとはこ 変身後 v7\tVeryPoor\t薙刀を足した\t8\t0\t2\nseifuku\tHitohakoSeifuku13\tひとはこ 夏制服 v13\tMedium\tリボンに触れる\t8\t14\t2\nshifuku\tHitohakoShifuku15\tひとはこ 私服 v15\tMedium\t髪に触れる\t8\t7.5\t2\nkani\tHitohakoKani10\tひとはこ 簡易フォーム v10\tMedium\t薙刀を足した\t8\t9.7\t2\ntaiso\tHitohakoTaiso9\tひとはこ 体操服 v9\tMedium\t髪に触れる\t8\t9.7\t2\nmizugi\tHitohakoMizugi8\tひとはこ スクール水着 v8\tMedium\t髪に触れる\t8\t6.4\t2\nkunren\tHitohakoKunren4\tひとはこ 訓練着 v4\tMedium\t髪に触れる\t8\t9.7\t2'
N6=$(wc -l <<< "$sets"); ids=$(cut -f1 <<< "$sets" | xargs); NEWDIR=(); rm -rf "${T:?}/k"
while IFS=$'\t' read -r i d t _; do NEWDIR[$i]=$d; mkdir -p "$q/$d/Editor"; echo "fbx $i" > "$q/$d/Hitohako.fbx"; echo "guid $i" > "$q/$d.meta"; echo "{\"series\": \"hitohako-$i\", \"set\": \"$i\", \"revision\": ${t##* v}}" > "$q/$d/series.json"; done <<< "$sets"; echo follow > "$q/follow.tsv"
new tooshi ok; [ -z "${KIT:-}" ] || cp "$KIT" "$C/kit.tgz"; nashi; go

# ---- 偽の票・台帳・本人の返事
V="$T/vault"; L="$V/Projects/hitohako-3d/vrchat-series.json"; TICKET="$V/Tickets/BOXP-9.md"; RUN=20261231T000000Z-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee; mkdir -p "${L%/*}" "${TICKET%/*}" "$T/x" "$T/hbin"; echo mae > "$T/mae.tgz"; tar xzf "$C/kit.tgz" -C "$T/x" --wildcards '*/series.json'
while IFS=$'\t' read -r i d t _; do jq -c --arg t "$t" --arg i "$i" '(.revision - 1) as $v | {key: .series, value: {set, current: {id: ("avtr_" + ($i | explode | map(. % 10 | tostring) | join("") | (. + "00000000")[0:8]) + "-0000-4000-8000-000000000000"), revision: $v, name: ($t | sub("[0-9]+$"; "\($v)")), kit: {file: $f, sha256: $s}}}}' --arg f "$T/mae.tgz" --arg s "$(sum "$T/mae.tgz")" "$T/x/hitohako/$d/series.json"; done <<< "$sets" | jq -s '{series: from_entries}' > "$L"
echo '(print (slurp (System/getenv "SHONIN")))' > "$T/todos.bb"; printf '#!/bin/sh\necho '"'"'{"items": [{"status": {"phase": "Running", "podIP": "127.0.0.1"}}]}'"'"'\n' > "$T/hbin/kubectl"; printf '#!/bin/sh\nexec /bin/sleep 0.3\n' > "$T/hbin/sleep"; chmod +x "$T/hbin/"*
k() { SHONIN="$T/shonin.json" bb "$D/scripts/vrchat-unity/hanei/kyoka.bb" "$@" --vault "$V" --todos "$T/todos.bb" > "$T/say" 2>&1; }
h() { PATH="$T/hbin:$PATH" HANEI_PORT="$PORT" bash "$D/scripts/vrchat-unity/hanei/hanei.sh" "$@" > "$T/say" 2>&1; }
answer() { jq -n --arg t "$1" --arg h "$(printf '%s' "$1" | sha256sum | cut -c1-64)" --arg e "BOXP-9-$RUN-blocked" '[{id: "CD-01", kind: "approval", "in-force?": true, text: $t, hash: $h, children: ["  - 由来: hermes-agent event=\($e) reply_id=x"]}]' > "$T/shonin.json"; } # 本人の返事が、票の【承認】になった所
things="--ticket BOXP-9 --sets $C/sets.tsv --kit $C/kit.tgz"; versions() { jq -r '.series[] | "\(.current.name)\(if .pending then " 結果待ち" else "" end)"' "$L" | sort; }; before=$(versions)

ok "つないだ直後は、許可なしで何もしない" 'until_ "grep -q 許可なし $C/log" && [ ! -s "$C/calls" ] && [ "$(plain)" = "$was" ]'
ok "手順1: 着の版と照合の印が入った、本人に聞く文を作る" 'k kiku $things --page p --run $RUN && [ "$(grep -c "^・.*→" "$T/say")" = "$N6" ] && grep -q "許可の照合: BOXP-9" "$T/say"' must; cat "$T/say" >> "$TICKET"
answer "2"; ok "本人が「2」（見た目だけ）と答えた時は、許可を作れない" '! k tsukuru $things --cd CD-01 --out "$C/hanei" && [ "$(cat "$R/kyoka.json")" = "{\"permit\": \"none\"}" ] && [ "$(versions)" = "$before" ]'
answer "1"; ok "手順2: 「1」への返事から、許可・計画・台帳の「結果待ち」を作る" 'k tsukuru $things --cd CD-01 --out "$C/hanei" && [ "$(jq -r .permit "$R/kyoka.json")" = boxp-9-1 ] && [ "$(versions | grep -c 結果待ち)" = "$N6" ] && k miru' must
ID=$(jq -r .permit "$R/kyoka.json"); S="$H/kai/$ID"; M="$S/mark"; merge; cp "$R/kyoka.json" "$C/src/"; publish
ok "手順3: 許可が届くと、作り直しなしで回を始めて、一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]' must
env UKE_IN="$S/in" UKE_OUT="$S/out" UKE_APP="$C/live" UKE_PORT="$PORT" UKE_PERMIT="$ID" UKE_TICK=0.2 UKE_AFTER=3 python3 -I "$R/relay.py" > "$T/uke.log" 2>&1 & uke=$!; until_ 'h state'
ok "手順4: 道具が書いた許可の一式と計画を、口が受け取る" 'h send "$C/kit.tgz" "$C/hanei/plans.json"' must
built="build:${ids// / build:}"; ok "頼まなくても、全部の着の組み立てと検査が、1着ずつの起動で終わる" 'h matsu ".status.state == \"idle\"" 40 && [ "$(calls)" = "$built" ] && [ "$(jq -r .built <<< "$(cat "$T/say")")" = "$ids" ]'
ok "着ごとの絵と記録を受け取れる" 'h get "$C/out" && for i in $ids; do tar xOf "$C/out/1-$i-hitori.tar" "$(tar tf "$C/out/1-$i-hitori.tar" | grep "shots/a.png$")" | grep -qx "png $i" || exit 1; done'
ok "手順5: 本人の番を出す" 'h plan "2 update" && h matsu ".status.request == \"2 update\" and .status.state == \"idle\"" 40 && [ "$(calls)" = "$built update:${ids// /,}" ] && h get "$C/out" && [ -s "$C/out/2.tar" ]'
ok "回が終わる前は、台帳を締められない" '! k tojiru --plans "$C/hanei/plans.json" --state "$C/out/state.json" --kekka "$C/out/2.tar" && grep -q まだ終わっていない "$T/say" && [ "$(versions | grep -c 結果待ち)" = "$N6" ]'
ok "手順6: 回を終える。様子で終わりが分かり、結果（owari.tar）を受け取れる" 'h plan "3 owari" && h matsu ".status.detail | startswith(\"片付けました\")" 2 && h get "$C/out" && [ -s "$C/out/owari.tar" ]'
ok "送った着と場面だけが残り、前からあったファイルは始める前と同じ" 'until_ gone && no_tool && [ "$(plain)" = "$was" ] && for i in $ids; do grep -qx "saved $i" "$(sc "$i")" || exit 1; done'
ok "手順7: 受け取った様子と結果で、台帳を締められる。全部の着が、入れた版になる" 'k tojiru --plans "$C/hanei/plans.json" --state "$C/out/state.json" --kekka "$C/out/owari.tar" && [ "$(versions)" = "$(cut -f3 <<< "$sets" | sort)" ]'
ok "口は、渡し終わる時間を置いて、自分で終わる" 'until_ "! kill -0 $uke 2>/dev/null" && wait $uke'
ok "同じ返事から、もう1枚は作れない（全部入っている）" '! k tsukuru $things --cd CD-01 --mae "$ID" --out "$C/hanei2" && grep -q もう全部入っている "$T/say" && [ "$(jq -r .permit "$R/kyoka.json")" = "$ID" ]'
ok "使い終わった許可が残っていても、何もしない" 'until_ "grep -q 使い終わった許可 $C/log" && [ "$(calls)" = "$built update:${ids// /,}" ]'
halt; [ ! -e "$T/failed" ] && [ $n = 16 ] && echo "all ok（$n 件、${N6}着）" || { echo "FAILED（ok $n 件）"; exit 1; }
