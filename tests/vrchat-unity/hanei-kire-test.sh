#!/bin/bash
# 常設の反映の台本（hanei/run.sh と kai.sh、BOXP-1548）は、どこで切れても元に戻るか。「物を変える命令」の1つずつの直前で Pod ごと落とし、起こし直して最後まで流し、終わりの形を見る。
# 終わりの形は、vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md 2節の条件4・5、「終わった後」、3節の5から決めた。偽物と場面の作り方は hanei-run-test.sh から借りる。
# 命令の途中（写しかけ・消しかけ）で切れる所は、hanei-run-test.sh の cutback・cutout・cutadopt・cutplace・cutsweep で見る。
# 使い方: bash tests/vrchat-unity/hanei-kire-test.sh [流れ…]（本番と同じイメージの中で）。流れ: okuru 3着を送る・yameru 送らずに終える・dame 1着が不合格・fumei 2着目の成否が分からなくなり、前のままと分かる・tsugi それを次の回で確かめる
#   STEP=1 で全部の所（流れ1つに6〜10分）。何も付けなければ15か所おき。JOBS=同時の数。KARA=番号 で、その番号から。K=番号 なら、その1か所だけを流して記録も出す
# shellcheck disable=SC2034,SC2154,SC1090 # 借りた部品の中の変数と、文の中で使う変数を、数え違えるため
set -u; export LC_ALL=C.UTF-8; HERE=$(cd "$(dirname "$0")" && pwd); R="${HANEI_SRC:-$(cd "$HERE/../../argoproj/vrchat-unity" && pwd)/hanei}"; T=$(mktemp -d); flows=("$@"); [ $# -gt 0 ] || flows=(okuru yameru dame fumei tsugi)
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
. <(sed -n '/^# ---- 偽物/,/^# ---- 許可/p' "$HERE/hanei-run-test.sh")

cat > "$T/kire.sh" <<'S'
# BASH_ENV で読ませる。台本の、物を変える命令の直前で、番号 cutat の所に来たら止まる（試験の側が、Pod ごと落とす）
{ IFS= read -r -d '' __a; IFS= read -r -d '' __a; } < "/proc/$$/cmdline"
case "$__a" in */code/kai.sh | */live/run.sh)
  __kire() {
    case "$1" in
      "rm "* | "mv "* | "cp "* | "touch "* | "mkdir "* | "rmdir "* | "tar "* | "sync "* | "find "* | "xargs "* | "sed "*">"* | "jq "*">"* | "cat "*">"* | "echo "*">"* | ": >"* | "date "*">"* | "listing "*">"* | "now_seen "*">"* | "tools "*">"* | "sha256sum"* | "exec "* | "kill "* | "pkill "*) ;;
      *) return ;;
    esac
    [ -e "$FAKE/cutat" ] || return # 番号は、鍵を取って1つずつ配る（管の両側は、同時に来る）
    [ "$({ flock 9; echo "$2:$3 ${1%%$'\n'*}" >> "$FAKE/steps"; wc -l < "$FAKE/steps"; } 9> "$FAKE/steps.lock")" = "$(cat "$FAKE/cutat")" ] || return
    echo "$2:$3 ${1%%$'\n'*}" > "$FAKE/cutwhere"; /bin/rm "$FAKE/cutat"; : > "$FAKE/cut"; sleep 20
  }
  set -T; trap '__kire "$BASH_COMMAND" "${BASH_SOURCE[0]##*/}" "$LINENO" 2> /dev/null' DEBUG ;;
esac
S
matsu() { # $1=条件。切れる所に来たら、Pod ごと落として起こし直す
  local i; for ((i = 0; i < 700; i++)); do [ ! -e "$C/cut" ] || { rm "${C:?}/cut"; stop_pod; go; }; eval "$1" && return 0; sleep 0.1; done; return 1
}
idle() { [ "$(cat "$S/last" 2>/dev/null)" = "$1" ] && state idle; }
now() { jq -r ".$1" "$S/out/status.json"; }
nagasu() { # $1=流れ $2=切る所の番号（0 は切らない）→ 終わりの形が違えば、その訳
  local nagare=$1 k=$2 n=1 i p why=''; new "$nagare$k" ok; echo "$k" > "$C/cutat"; : > "$C/steps"; : > "$C/sends"
  case $nagare in dame) echo fail > "$C/build.seifuku" ;; fumei | tsugi) echo cut2 > "$C/update"; echo absent > "$C/verify" ;; esac
  ship; BASH_ENV="$T/kire.sh" go; matsu 'idle 1' || why+="組み立てが終わらない/"
  if [ $nagare = tsugi ]; then # 成否が分からないまま許可が消え、同じ計画の許可を出し直す
    for i in 2 3 4 5; do n=$i; plan "$n update"; matsu 'idle $n' || why+="依頼$n が終わらない/"; [ -z "$(now unsure)" ] || break; done
    nashi; matsu gone || why+="前の回が片付かない/"; permit "$nagare$k-2"; matsu 'state kit' || why+="次の回が始まらない/"; ship; matsu 'idle 1' || why+="次の回の組み立てが終わらない/"; n=1
  fi
  [ $nagare = yameru ] || for i in 2 3 4 5 6 7; do
    n=$i; plan "$n update"; matsu 'idle $n' || { why+="依頼$n が終わらない/"; break; }
    case $nagare in okuru) [ "$(now updated)" = "henshin=ok seifuku=ok shifuku=ok" ] ;; dame) true ;; *) [ -z "$(now unsure)" ] && [[ "$(now updated)" == *=unchanged* ]] ;; esac && break
  done; [ $nagare != okuru ] || [ "$(now updated)" = "henshin=ok seifuku=ok shifuku=ok" ] || why+="送り終わらない（$(now updated)）/"
  plan "$((n + 1)) owari"; matsu gone || why+="片付かない/"
  [ "$(plain)" = "$was" ] || why+="前からあったファイルが違う/"; no_tool || why+="道具か控えの印が残る/"; [ -e "$S/out/owari.tar" ] || why+="結果を渡していない/"
  for i in henshin seifuku shifuku; do
    p=p-$i-1; [ "$(grep -cx "$p" "$C/sends")" -le 1 ] || why+="$i を2回送った/"
    if [ "$(cut -f1 "$N/$p/result" 2>/dev/null)" = ok ]; then grep -qx "saved $i" "$(sc $i)" && grep -qx "prefab $i" "$O/Assets/$(D $i)/Hitohako.prefab" || why+="送った $i が残っていない/"; else none $i || why+="送っていない $i が残る/"; fi
    [ "$(res owari "send/$p/result" 2>/dev/null)" = "$(cat "$N/$p/result" 2>/dev/null)" ] || why+="$i の結果を渡していない/"
  done
  halt; wc -l < "$C/steps" > "$T/kazu.$nagare"; echo "$k [$(cat "$C/cutwhere" 2>/dev/null || echo 切れる所まで来なかった)] ${why:-よし}" >> "$T/kekka.$nagare"
  if [ -n "${K:-}" ]; then cat "$C/log"; elif [ -n "$why" ]; then tail -n 25 "$C/log" | sed "s/^/       $nagare $k: /" >> "$T/log.$nagare"; fi; rm -rf "${C:?}"
}

bad=0; for w in "${flows[@]}"; do
  if [ -n "${K:-}" ]; then ( nagasu "$w" "$K" ); cat "$T/kekka.$w"; grep -q ' よし$' "$T/kekka.$w" || bad=1; continue; fi
  ( nagasu "$w" 0 ); grep -q '^0 .* よし$' "$T/kekka.$w" || { echo "FAIL $w: 切らなくても、終わりの形が違う"; cat "$T/kekka.$w" "$T/log.$w"; bad=1; continue; }
  all=$(cat "$T/kazu.$w"); : > "$T/kekka.$w"; s=$SECONDS
  for ((i = ${KARA:-1}; i <= all; i += ${STEP:-15})); do while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-8}" ]; do sleep 0.2; done; ( nagasu "$w" $i ) & done; wait
  n=$(grep -c . "$T/kekka.$w"); g=$(grep -c ' よし$' "$T/kekka.$w"); m=$(grep -c 切れる所まで来なかった "$T/kekka.$w")
  if [ "$n" -gt 0 ] && [ "$n" = "$g" ] && [ "$m" -lt $((n / 4 + 2)) ]; then echo "ok   $w: 物を変える命令 $all か所のうち $((n - m)) か所の直前で切って、どれも、起こし直した後に正しい形で終わる（$((SECONDS - s))秒）"
  else echo "FAIL $w: $n か所のうち $((n - g)) か所で、終わりの形が違う（切れる所まで来なかった物 $m）"; grep -v ' よし$' "$T/kekka.$w" | sort -n | cut -c1-400; head -n 80 "$T/log.$w" 2>/dev/null; bad=1; fi
done
[ $bad = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
