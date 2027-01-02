#!/bin/bash
# 常設の反映の台本（hanei/run.sh と kai.sh、BOXP-1548）の試験。期待値は vault の Projects/hitohako-3d/vrchat-standing-reflection-spec.md（許可・控え・組み立て・例）の表と例から決めた。
# 送る段と戻し方は、いままでと同じ決まり（vrchat-update-spec.md 8節・vrchat-upload-spec.md 3〜6節）で、場面も、一回限りの仕組みの試験（#2315 の hitohako-run-test.sh。#2338 で外した）から引き継いだ。
# 公式 CLI・VirtualGL・画面は偽物に置き換える。許可の置き場は、本物の ConfigMap と同じ形（..data の付け替え）で作る。
# 本人の Unity 役のプロセスを残さない場面は同時に流す。残す場面は、ほかの場面から見えてしまうので、後で1つずつ流す。
# 使い方: bash tests/vrchat-unity/hanei-run-test.sh [場面の名前…]（本番と同じイメージの中でも流せる）
# shellcheck disable=SC2034 # ok に渡す文の中で使う変数を、使っていないと数えるため
set -u; export LC_ALL=C.UTF-8; want=("$@")
R="${HANEI_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity" && pwd)/hanei}"; T=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
holds() { eval "$1"; } # 条件の中の return が ok() まで抜けると、合格も不合格も出ずに消えるので、1段はさむ
ok() { if holds "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && { tail -n 6 "$C/log"; tr '\n' ' ' < "$C/calls"; echo; } 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
C=; for f in run.sh kai.sh kyoka.jq; do [ -f "$R/$f" ] || { echo "FAIL $f が無い"; exit 1; }; done
. "$R/run.sh"; . "$R/kai.sh" # 表の関数だけを読む
row() { # $1=表 $2…=値 → 上から最初に当てはまる行の答え（- はどちらでも）
  local t=$1 a w i y; shift
  while read -r -a a; do
    w=${a[-1]}; unset 'a[-1]'; y=1
    for i in "${!a[@]}"; do [ "${a[$i]}" = - ] || [ "${a[$i]}" = "${*:$((i + 1)):1}" ] || y=; done
    [ -n "$y" ] && { echo "$w"; return; }
  done <<< "$t"
}

# ---- 2節の表。全部の組み合わせを流す
t1='no - - - - - broken
yes yes - - - - none
yes no yes - - - used
yes no no yes - - broken
yes no no no no - expired
yes no no no yes no broken
yes no no no yes yes open'
n=0; for a in yes no; do for b in yes no; do for c in yes no; do for d in yes no; do for e in yes no; do for f in yes no; do
  w=$(row "$t1" $a $b $c $d $e $f); g=$(yousu $a $b $c $d $e $f); [ "$g" = "$w" ] && n=$((n + 1)) || echo "     読める=$a なし=$b 使い終わり=$c 替わった=$d 期限前=$e 72時間以内=$f → $g（正しくは $w）"
done; done; done; done; done; done; ok "許可の様子の表の64通り（合った数 $n）" '[ $n = 64 ]'
t2='open none - - begin
open same - no go
open same - yes end
open other - - end
expired same yes - hold
expired same no - end
expired other - - end
none same - - end
none other - - end
used same - - end
used other - - end
broken same - - hold
broken other - - hold
- none - - rest'
n=0; for a in broken none used expired open; do for b in none same other; do for c in yes no; do for d in yes no; do
  w=$(row "$t2" $a $b $c $d); g=$(tsugi $a $b $c $d); [ "$g" = "$w" ] && n=$((n + 1)) || echo "     様子=$a 残り=$b 分からない体=$c owari=$d → $g（正しくは $w）"
done; done; done; done; ok "次にする事の表の60通り（合った数 $n）" '[ $n = 60 ]'
t3='yes - - yield
no no - kit
no yes yes run
no yes no idle'
n=0; for a in yes no; do for b in yes no; do for c in yes no; do [ "$(next_action $a $b $c)" = "$(row "$t3" $a $b $c)" ] && n=$((n + 1)); done; done; done; ok "回の中の順番の8通り（合った数 $n）" '[ $n = 8 ]'
while read -r a b w; do ok "計画ごとの印の表: 結果=$a 送信中=$b → $w" '[ "$(update_action $a $b)" = $w ]'; done <<< $'yes yes done\nyes no done\nno yes verify\nno no update'
while read -r a b c w; do ok "更新の段の表: 成否が分からない=$a 残りが全部そろっている=$b 残りがある=$c → $w" '[ "$(send_plan $a $b $c)" = $w ]'; done <<< $'yes yes yes verify\nyes yes no verify\nyes no yes verify\nyes no no verify\nno yes yes update\nno no yes stop\nno yes no none\nno no no none'
for p in 1 '1 build' '2 update' '30 build' '3 build seifuku taiso' '4 build mizugi' '5 build henshin seifuku shifuku kani taiso mizugi' '6 build a b c d e f g h i j k l' '6 owari'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' build 'update 2' '2 play' '2 upload' '2 update build' '2 update seifuku' '2 update; rm x' '1234 build' $'2 build\nx' '3 build Seifuku' '3 build seifuku;' '3 build  seifuku' '3 seifuku' '3 build a b c d e f g h i j k l m' '3 owari now' owari; do ok "依頼として読まない: ${p:-（空）}" '! good_plan "$p"'; done
ok "git に置く物に、アバターの ID は入っていない（許可も台本も公開されるため）" '! grep -rqE "avtr_[0-9a-f]{8}" "$R"'

# ---- 偽物
sets='henshin	HitohakoHenshin5	ひとはこ 変身後 v5	VeryPoor	縁を直した	8	0	2
seifuku	HitohakoSeifuku12	ひとはこ 夏制服 v12	Medium	縁を直した	8	14	2
shifuku	HitohakoShifuku14	ひとはこ 私服 v14	Medium	縁を直した	8	7.5	2
kani	HitohakoKani9	ひとはこ 簡易フォーム v9	Medium	縁を直した	8	9.7	2
taiso	HitohakoTaiso8	ひとはこ 体操服 v8	Medium	縁を直した	8	9.7	2
mizugi	HitohakoMizugi7	ひとはこ スクール水着 v7	Medium	縁を直した	8	6.4	2'
title() { awk -F"\t" -v i="$1" "\$1 == i { print \$3 }" <<< "$sets"; }
mkdir -p "$T/bin"; cat > "$T/bin/vrchat-unity-vgl" <<'S'
#!/bin/bash
export VGL=1; exec "$@"
S
printf '#!/bin/sh\nexit 0\n' > "$T/bin/xdotool"; cp "$T/bin/xdotool" "$T/bin/xterm"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/build[.着]（1着だけで開いた時は $FAKE/solo.着 が先）・$FAKE/update・$FAKE/verify の1語で決める
j=$(grep -oE 'HitohakoRetsu\.(Build|Update|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=${3:?}; ids=$HITOHAKO_IDS; one=${ids%% *}; M=$HITOHAKO_STATE; OUT=${HITOHAKO_OUT:?}
dir() { awk -F'\t' -v i="$1" '$1 == i {print $2}' "$HITOHAKO_SETS"; }; scene() { echo "$p/Assets/Scenes/$(dir "$1").unity"; }
echo "$j:${ids// /,} ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; t=$j; [[ "$j" = build && "$ids" != *" "* ]] && t=build.$one; env | sort > "$FAKE/env.$t"; echo "$*" > "$FAKE/args.$t"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$t"; rm -rf "${FAKE:?}/tool.$t"; cp -R "$p/Assets/HitohakoUpdate/Editor" "$FAKE/tool.$t"
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); printf 'import ok\n[Licensing] serial number XX-1234\nmail someone@example.com\n' > "$log"
end() { [ -n "${1:-}" ] && echo "$1" > "$OUT/end"; exit 0; }
dirty() { [ -e "$FAKE/kirei" ] || { for f in "$p/Assets/"*.png; do echo broken > "$f"; done; rm -f "${p:?}/Assets/csc.rsp"; echo broken > "$p/Assets/KohakoNavi/k.fbx"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; for v in 21 Henshin2 Seifuku9; do echo broken > "$p/Assets/Hitohako$v/Hitohako.prefab"; rm -f "${p:?}/Assets/Scenes/Hitohako$v.unity"; done; } # kirei があれば、前からあったファイルは変えない
  for i in $(cut -f1 "$HITOHAKO_SETS"); do [[ " $ids " = *" $i "* ]] || [ ! -d "$p/Assets/$(dir $i)" ] || { [ -e "$FAKE/kirei" ] && [ -e "$(send $i)/sending" ]; } || { echo broken > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo broken > "$(scene $i)"; }; done; } # この段の着ではない、前に組み立てた着も汚す（kirei の時は、もう送った着のほか。前の回で送った着は、前からあったファイルと同じ）
temps() { local d="$p/Packages/nadena.dev.ndmf/__Generated"; mkdir -p "$d/a (Clone)/_assets"; for f in "$d.meta" "$d/a (Clone).meta" "$d/a (Clone)/_assets.meta" "$d/a (Clone)/_assets/assets 1.asset" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab.meta"; do echo "${1:-temp}" > "$f"; done; } # 書き出しが失敗した時に、NDMF と SDK が残す物
waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 600); do [ -e "$FAKE/go.$j" ] && return; sleep 0.1; done; }
save() { echo "scene $one $(date +%N)" > "$(scene $one)"; echo meta > "$(scene $one).meta"; echo "prefab $one" > "$p/Assets/$(dir $one)/Hitohako.prefab"; mkdir -p "$p/$(dir $one)Shots" "$OUT/$one/shots"; echo "png $one" > "$OUT/$one/shots/a.png"; echo "hyoushi $one" > "$OUT/$one/shots/00_hyoushi.png"; }
fin() { echo "$1" > "$OUT/$one/end"; } # その着の結果
send() { jq -r --arg f "Assets/$(dir "$1")" '.plans[] | select(.folder == $f) | .state + "/" + .planId' "$HITOHAKO_PLANS"; }; sending() { echo "saved $1" >> "$(scene $1)"; mkdir -p "$(send $1)"; echo t > "$(send $1)/sending"; basename "$(send $1)" >> "$FAKE/sends"; }; result() { jq -r --arg f "Assets/$(dir "$1")" --arg v "$2" '.plans[] | select(.folder == $f) | [$v, .planId, .id, (if $v == "ok" then .names[-1] else .name end), "text"] | join("\t")' "$HITOHAKO_PLANS" > "$(send $1)/result.tmp"; /bin/mv "$(send $1)/result.tmp" "$(send $1)/result"; } # 道具（HitohakoUpdate.cs）が書く印。場面を保存し終えてから「送信中」を書き、その後に送る。結果は、書き切ってから名前を付ける。中身は、判定・計画・ID・いまの名前・説明
dry() { for i in $ids; do echo "target $i" >> "$(scene $i)"; echo dry > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo dry > "$p/Assets/$(dir $i)/dry.mat"; done; } # 本人を呼ぶ前に、全部の場面へ更新先の ID が入る
first() { echo ok > "$FAKE/$1"; echo owner > "$p/Assets/a b.png"; env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 300) & echo $! > "$1"' _ "$FAKE/owner" > /dev/null 2>&1; sleep 0.5; } # 本人が先に同じプロジェクトを開いて、直しを保存した
if [ "$j" = build ]; then
  bad=; for one in $ids; do
    m=$(cat "$FAKE/build.$one" 2>/dev/null || cat "$FAKE/build"); f=build; [ ! -e "$FAKE/build.$one" ] || f=build.$one; [[ "$ids" = *" "* || ! -e "$FAKE/solo.$one" ]] || { m=$(cat "$FAKE/solo.$one"); f=solo.$one; }
    [ -e "$OUT/stop" ] && end "failed: 途中で止めた"; mkdir -p "$OUT/$one"
    case $m in
      ok) save; fin ok ;; dirty) dirty; save; fin ok ;; fail) dirty; save; fin "failed: x"; bad+=" $one" ;; crash) dirty; save; exit 139 ;; nothumb) save; rm "${OUT:?}/${one:?}/shots/00_hyoushi.png"; fin ok ;;
      wait) dirty; save; echo "動き始めた $one" >> "$OUT/ui.txt"; waits; fin ok ;;
      worker) env -i bash -c 'exec -a /opt/unity/Editor/Unity sleep 2' > /dev/null 2>&1 & wait $!; save; fin ok ;; # Unity が起こした手伝い。環境変数の印が伝わっていない
      ghost) env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 0.3) &' > /dev/null 2>&1; sleep 2; save; fin ok ;; # 起こした物から離れて、一瞬だけ残る手伝い
      busy) first $f; exit 1 ;; # 画面なしは「もう開いています」ですぐ終わる
      busydirty) dirty; first $f; exit 1 ;; # こちらが先に開いて、前に組み立てた着を汚した。道具が動き始める前に、本人の Unity も立ち上がった
      brief) trap 'kill "$(cat "$FAKE/owner")"; exit 1' TERM; first $f; waits ;; # こちらが閉じ始めた時に、本人の方も閉じる
      *) exit 1 ;;
    esac
  done; [ -z "$bad" ] || end "failed: 不合格$bad"; end "ok 全部合格"
fi
case "$j $(cat "$FAKE/$j")" in
  "update busydry") dry; first update; waits ;; "update busy") first update; waits ;; "update brief") trap 'kill "$(cat "$FAKE/owner")"; exit 1' TERM; first update; waits ;; # 画面ありは「もう開いています」の窓のまま止まる
  "update ok") dirty; dry; for i in $ids; do sending $i; result $i ok; done; end "ok 更新した 全部" ;;
  "update temps") dry; temps; echo new > "$p/Assets/added.asset"; [ ! -e "$FAKE/failrm" ] || sleep 1.1; end "failed: 書き出しの試しが止まった" ;;
  "update one") dry; sending $one; result $one ok; end "later あとにする。更新した 1体" ;; # 本人が、1体目の後に「閉じて、あとにする」
  "update early") dirty; dry; end "failed: 送る前に止まった" ;; "update later") dry; end "later あとにする。更新した 0体" ;; "update hang") dirty; dry; waits ;;
  "update gate") dry; echo "本人の操作待ち: 押してください" > "$OUT/ui.txt"; echo mado > "$OUT/gate.png"; echo sdk > "$OUT/gate.png.sdk.png"; waits; end "later あとにする。更新した 0体" ;;
  "update same2") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; [ $n = 2 ] && { result $i unchanged; end "failed: 2体目は更新されていない（前のまま）"; }; result $i ok; done ;; # 2体目が断られて、前のまま。道具はそこで全部止める
  "update crash") dirty; dry; exit 139 ;; # 番を待つ間に落ちる（まだ何も送っていない）
  "update cut2") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; [ $n = 2 ] && exit 139; result $i ok; done ;; # 2体目の途中で落ちる
  "update lostdirty") dirty; dry; sending $one; exit 139 ;; # 1体目を送っている途中で落ちる。前からあったファイルも変わっている
  "update wait") dry; sending $one; echo "本人の操作待ち: 窓" > "$OUT/ui.txt"; waits; result $one ok; [ -e "$OUT/stop" ] && end "later あとにする。更新した 1体"; for i in ${ids#$one}; do sending $i; result $i ok; done; end "ok 更新した 全部" ;;
  "update frozen") dirty; dry; sending $one; echo "本人の操作待ち: 窓" > "$OUT/ui.txt"; echo 1 > "$OUT/alive"; trap '' TERM; waits ;; # 送信の途中で固まった: 「動いている」の印が書き直されず、ふつうの終わりの頼みも聞かない
  "update alive") dry; echo "本人の操作待ち: 押してください" > "$OUT/ui.txt"; for _ in $(seq 300); do echo 1 > "$OUT/alive"; touch "$FAKE/waiting.update"; [ -e "$FAKE/go.update" ] && break; sleep 0.2; done; for i in $ids; do echo 1 > "$OUT/alive"; sending $i; result $i ok; done; end "ok 更新した 全部" ;; # 本人を長く待つ間も、印を書き直し続ける
  "verify frozen") echo "Unity が開きました" > "$OUT/ui.txt"; echo 1 > "$OUT/alive"; trap '' TERM; waits ;;
  "verify absent") for i in $ids; do result $i unchanged; done; end "ok 読んで確かめた" ;; "verify absentwait") for i in $ids; do result $i unchanged; done; waits ;; "verify unknown") end "要確認 SDK は成功と言ったが、中身が前のまま" ;; "verify wait") echo "Unity が開きました" > "$OUT/ui.txt"; waits ;; "verify ok") for i in $ids; do result $i ok; done; end "ok 読んで確かめた" ;;
esac; exit 1
S
cat > "$T/bin/mkdir" <<'S'
#!/bin/bash
/bin/mkdir "$@"; r=$?; [ -e "$FAKE/openowner" ] && [[ "${*: -1}" == */build ]] && { rm "${FAKE:?}/openowner"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; sleep 0.5; }; exit $r
S
cat > "$T/bin/cp" <<'S'
#!/bin/bash
# まるごとの控えの回数を数える（full）。控えを取っている間に、本人が Unity を開く（opencp。中に場所があれば、そこへ直しも保存する）・控えの1つを写し損なう（shortcp）・写している間に、本物の1つが変わる（midcp）
# 控えから戻せない（failcp。空きが無い時の本物の cp と同じく、写し先は空で残る）・控えから戻している途中で Pod が落ちる（cutcp。写し先は途中まで）・本人が直した物の、始める前の中身を残せない（failkept）
# 一式を置いた直後、Unity を起こす前に: 本人が開いて直して閉じる（quickedit。中に場所がある）・本人が直した所で Pod が落ちる（cutplace）・許可が消える（offplace）。1つ目の着を写した所で Pod が落ちる（cutcopy）
[ -e "$FAKE/failcp" ] && [[ "$*" == "-p "*/backup/* ]] && { : > "${*: -1}"; exit 1; }
[ -e "$FAKE/fullcp" ] && [[ "$1" == */in/* ]] && { echo x >> "$FAKE/fullcp"; echo half > "${*: -1}"; exit 1; } # 届いた一式と計画を写す途中で、空きが尽きる
[ -e "$FAKE/failkept" ] && [[ "$*" == "-p "*/backup/*/backup.kept/* ]] && { : > "${*: -1}"; exit 1; }
[ -e "$FAKE/cutcp" ] && [[ "$*" == "-p "*/backup/* ]] && { /bin/rm "${FAKE:?}/cutcp"; head -c 3 "${*: -2:1}" > "${*: -1}"; touch "$FAKE/cut"; sleep 30; }
/bin/cp "$@"; r=$?; l="${*: -1}"; [ -e "$FAKE/cutcopy" ] && [[ "$*" == "-R "*/kit/hitohako/* ]] && { /bin/rm "${FAKE:?}/cutcopy"; touch "$FAKE/cut"; sleep 30; }; [[ "$*" == -a*/Assets*/ProjectSettings* && "$l" == */backup/ ]] && { echo full >> "$FAKE/full"; [ ! -e "$FAKE/midcp" ] || { echo owner > "$(cat "$FAKE/midcp")"; rm "${FAKE:?}/midcp"; }; }
[ -e "$FAKE/shortcp" ] && [[ "$l" == */backup/ ]] && { rm "${FAKE:?}/shortcp"; : > "$l/Assets/a b.png"; }
[ -e "$FAKE/opencp" ] && [[ "$l" == */backup/ ]] && { f=$(cat "$FAKE/opencp"); rm "${FAKE:?}/opencp"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; [ -z "$f" ] || echo owner > "$f"; sleep 0.5; }
if [[ "$*" == *HitohakoUpdate.cs*/Editor/ ]]; then
  [ -e "$FAKE/quickedit" ] && { f=$(cat "$FAKE/quickedit"); rm "${FAKE:?}/quickedit"; sleep 0.05; echo owner > "$f"; }
  [ -e "$FAKE/cutplace" ] && { f=$(cat "$FAKE/cutplace"); rm "${FAKE:?}/cutplace"; sleep 0.05; echo owner > "$f"; touch "$FAKE/cut"; sleep 30; }
  [ -e "$FAKE/offplace" ] && { rm "${FAKE:?}/offplace"; touch "$FAKE/cut"; for _ in $(seq 100); do [ -e "$FAKE/cut" ] || break; sleep 0.1; done; }
fi; exit $r
S
cat > "$T/bin/rm" <<'S'
#!/bin/bash
# 書き出しの一時の物を消せない（failrm）・組み立てた着を外している途中で Pod が落ちる（cutrm。1つ目の着の中のファイルを1つ消した所で止まっている）
[ -e "$FAKE/failrm" ] && [[ "$*" == "-f "*/prefab-id-* ]] && exit 1
[ -e "$FAKE/cutrm" ] && [[ "$*" == "-rf /"*"/Assets/Hitohako"* ]] && { /bin/rm "${FAKE:?}/cutrm"; find "$2" -type f -print -quit | xargs -d '\n' /bin/rm; touch "$FAKE/cut"; sleep 30; }
exec /bin/rm "$@"
S
cat > "$T/bin/tar" <<'S'
#!/bin/bash
# 結果をまとめられない（failpack。回の終わりの分だけなら failtar）・届いた一式を開いている途中で、空きが尽きる（fulltar）
[ -e "$FAKE/failtar" ] && [[ "$*" == *" owari" ]] && exit 1
[ -e "$FAKE/failpack" ] && [[ "$*" == *"/out/.result "* ]] && { echo half > "${*: -2:1}"; exit 2; }
[ -e "$FAKE/fulltar" ] && [[ "$1" == xzf ]] && { echo x >> "$FAKE/fulltar"; echo half > "$4/half"; exit 2; }
exec /usr/bin/tar "$@"
S
cat > "$T/bin/comm" <<'S'
#!/bin/bash
# 残す控えを、本物と違う物だけにする途中で Pod が落ちる（cutthin）
[ -e "$FAKE/cutthin" ] && [ "$1" = -12 ] && { /bin/rm "${FAKE:?}/cutthin"; touch "$FAKE/cut"; sleep 30; }
exec /usr/bin/comm "$@"
S
cat > "$T/bin/sha256sum" <<'S'
#!/bin/bash
# 検査に通った着の控え（中身の sha256）を数えている途中で Pod が落ちる（cutsum）
[ -e "$FAKE/cutsum" ] && [[ "$*" == Assets/Hitohako*" Assets/Scenes/Hitohako"* ]] && { /bin/rm "${FAKE:?}/cutsum"; touch "$FAKE/cut"; sleep 30; }
exec /usr/bin/sha256sum "$@"
S
cat > "$T/bin/sync" <<'S'
#!/bin/bash
# 書き終えた物を覚える（synced がある時だけ）
/usr/bin/sync "$@"; r=$?; [ ! -e "$FAKE/synced" ] || find "$@" -maxdepth 0 -type f -printf '%p\t%i\t%T@\n' >> "$FAKE/synced"; exit $r
S
cat > "$T/bin/mv" <<'S'
#!/bin/bash
# 横に書いてから名前を付け替える物を、付け替える前に書き終えていたかを見る（synced がある時だけ。終わっていない物は nosync へ）。起き上がった後に使わない物（控えの一覧 backup.seen と、着ごとの途中の結果 <番号>-<着>.tar）は見ない
[ ! -e "$FAKE/synced" ] || case "${*: -2:1} " in */backup.new\ *) ;; *.new\ * | */.code\ * | */.plans\ * | */.back\ * | */.result\ *) l="${*: -1}"; [[ "${l##*/}" == *-*.tar ]] || { echo "${*: -2:1}" >> "$FAKE/renamed"; find "${*: -2:1}" -type f -printf '%p\t%i\t%T@\n' | grep -vxFf "$FAKE/synced" >> "$FAKE/nosync"; } ;; esac
# 前の段の一時の物を外している間に、本人が Unity を開く（opensweep。中に場所があれば、そこへ新しい物もできる）・Pod が落ちる（cutsweep。落とすまで、2つ目を移した所で止まっている）
/bin/mv "$@"; r=$?; [ -e "$FAKE/cutsweep" ] && [[ "${*: -1}" == */.sweep/out/* ]] && { echo x >> "$FAKE/cutsweep"; [ "$(wc -l < "$FAKE/cutsweep")" -lt 2 ] || { rm "${FAKE:?}/cutsweep"; touch "$FAKE/cut"; sleep 30; }; }; [ -e "$FAKE/opensweep" ] && [[ "${*: -1}" == */.sweep/out/* ]] && { f=$(cat "$FAKE/opensweep"); rm "${FAKE:?}/opensweep"; [ -z "$f" ] || echo owner > "$f"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; sleep 0.5; }; exit $r
S
cat > "$T/bin/pkill" <<'S'
#!/bin/bash
# こちらの Unity が閉じた直後に、本人が開いて直しを保存する（after。中に場所がある）・本人が開いたままにする（openafter）
[ -e "$FAKE/openafter" ] && [[ "$*" == *-logFile* ]] && { /bin/rm "${FAKE:?}/openafter"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; sleep 0.5; }
[ -e "$FAKE/after" ] && [[ "$*" == *-logFile* ]] && f=$(cat "$FAKE/after") && [ -d "${f%/*}" ] && { sleep 0.05; echo owner > "$f"; }; exec /usr/bin/pkill "$@"
S
chmod +x "$T/bin/"*
sum() { sha256sum < "$1" | cut -c1-64; }
q="$T/k/hitohako"; while IFS=$'\t' read -r i d _; do mkdir -p "$q/$d/Textures" "$q/$d/Kohako"; echo "navi $i" > "$q/$d/Kohako/KohakoNavi.fbx"; echo "fbx $i" > "$q/$d/Hitohako.fbx"; echo m > "$q/$d/Hitohako.fbx.meta"; echo png > "$q/$d/Textures/face.png"; echo "guid $i" > "$q/$d.meta"; done <<< "$sets"; echo follow > "$q/follow.tsv"
olds='21 26 Henshin2 Seifuku9 Shifuku10 Kani6 Taiso5 Mizugi4' # 前からある、前の版・いまの版
N6="${N6:-3}" # ふだんの場面は、表の上から3着で流す（6着の全部は s_build6 で流す）
new() { # $1=名前 $2=組み立ての段の振る舞い $3=送る段の振る舞い
  C="$T/$1"; A="$C/home"; O="$C/work/projects/vrchat_9-Migrated-Migrated"; H="$C/work/.ops/hanei"; N="$H/send"; E="$A/.vrchat-unity/editors/2022.3.22f1/Editor"
  mkdir -p "$C/src" "$C/live" "$E" "$O/Assets/Scenes" "$O/Assets/KohakoNavi" "$O/Packages" "$O/ProjectSettings" "$O/Library"; printf '#!/bin/sh\n' > "$E/Unity"; chmod +x "$E/Unity"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo navi > "$O/Assets/Scenes/IchihakoKohako.unity"; echo k > "$O/Assets/KohakoNavi/k.fbx"; echo png > "$O/Assets/a b.png"; echo rsp > "$O/Assets/csc.rsp"; echo '{}' > "$O/Packages/manifest.json"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo big > "$O/Library/ArtifactDB"
  for v in $olds; do mkdir "$O/Assets/Hitohako$v"; echo "fbx$v" > "$O/Assets/Hitohako$v/Hitohako.fbx"; echo "prefab$v" > "$O/Assets/Hitohako$v/Hitohako.prefab"; echo "guid$v" > "$O/Assets/Hitohako$v.meta"; echo "scene$v avtr_$v" > "$O/Assets/Scenes/Hitohako$v.unity"; echo "guid$v" > "$O/Assets/Scenes/Hitohako$v.unity.meta"; done
  cp -R "$T/k" "$C/k"; tar -C "$C/k" -czf "$C/kit.tgz" hitohako; for f in run.sh kai.sh kyoka.jq relay.py HitohakoStage.cs HitohakoRetsu.cs HitohakoUpdate.cs HitohakoLine.cs; do cp "$R/$f" "$C/src/"; done; head -n "$N6" <<< "$sets" > "$C/sets.tsv"; plans "$C/plans.json" 1
  permit "$1-1"; echo "$2" > "$C/build"; echo "${3:-ok}" > "$C/update"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; : > "$C/full"; was=$(plain)
}
plans() { # $1=書く場所 $2=計画の通し番号
  jq -Rn --arg state "$N" --arg n "$2" '{plans: [inputs | split("\t") | {planId: ("p-" + .[0] + "-" + $n), series: ("s-" + .[0]), set: .[0], revision: 2, id: ("avtr_" + (.[0] | explode | map(. % 10 | tostring) | join("") | (. + "00000000")[0:8]) + "-0000-4000-8000-000000000000"), name: (.[2] + " いま"), names: [(.[2] + " いま"), .[2]], folder: ("Assets/" + .[1]), scene: ("Assets/Scenes/" + .[1] + ".unity"), checker: (.[1] + ".HitohakoChecker"), state: $state}]}' "$C/sets.tsv" > "$1"
}
permit() { # $1=許可の番号 $2=足す直し（jq）。いまの一式・計画・着の一覧で許可を作って、置き場へ出す
  ID=$1; S="$H/kai/$1"; M="$S/mark"; jq -Rn --arg id "$1" --arg k "$(sum "$C/kit.tgz")" --argjson kb "$(stat -c %s "$C/kit.tgz")" --arg p "$(sum "$C/plans.json")" --argjson pb "$(stat -c %s "$C/plans.json")" \
    '{permit: $id, until: (now + 7200 | todate), try: 1, together: '"${TOGETHER:-true}"', basis: {ticket: "BOXP-1", cd: "CD-01", approval: "0123456789ab", mark: "ba9876543210"}, kit: {sha256: $k, bytes: $kb}, plans: {sha256: $p, bytes: $pb}, outfits: [inputs | split("\t") | {id: .[0], folder: .[1], name: .[2], rank: .[3], memo: .[4], tracking: (.[5] | tonumber), braid: (.[6] | tonumber), extras: (.[7] | tonumber)}]} | '"${2:-.}" "$C/sets.tsv" > "$C/src/kyoka.json"; publish
}
alter() { jq "$1" "$C/src/kyoka.json" > "$C/k.json" && mv "$C/k.json" "$C/src/kyoka.json"; publish; } # いまの許可を直して出す
nashi() { echo '{"permit": "none"}' > "$C/src/kyoka.json"; publish; }
publish() { # 本物の ConfigMap と同じく、新しい場所に全部置いて、..data を付け替え、前の場所を消す
  local v f was_at; v="..v$(date +%s%N)"; was_at=$(readlink "$C/live/..data"); mkdir "$C/live/$v"; cp "$C/src/"* "$C/live/$v/"; ln -s "$v" "$C/live/..tmp"; mv -T "$C/live/..tmp" "$C/live/..data"; for f in "$C/src/"*; do [ -L "$C/live/${f##*/}" ] || ln -s "..data/${f##*/}" "$C/live/${f##*/}"; done; [ -z "$was_at" ] || rm -rf "${C:?}/live/${was_at:?}"
}
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="$C/work" HANEI_REST=0.3 HANEI_RETRY=1 HANEI_START="${START:-0}" HANEI_TICK="${TICK:-0.2}" HANEI_QUIET="${QUIET:-2}" HANEI_GRACE=1 HANEI_AGAIN="${AGAIN:-1}" HANEI_BOOT_SECONDS="${BOOT:-3600}" HANEI_HANG_SECONDS="${HANG:-10800}" HANEI_MIN_FREE="${FREE:-0}" HANEI_POD="${POD:-}" FAKE="$C" DISPLAY= bash "$C/live/run.sh" ${1:-} >> "$C/log" 2>&1 & pid=$!; }
put() { mkdir -p "$S/in"; cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
ship() { put "$C/kit.tgz" kit.tgz; put "$C/plans.json" plans.json; }
until_() { for _ in $(seq "${TRIES:-900}"); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { grep -qs "^  \"state\": \"$1\"" "$S/out/status.json"; } # 何度も見るので、jq は起こさない
calls() { cut -d' ' -f1 "$C/calls" | xargs; }
fulls() { wc -l < "$C/full"; } # まるごとの控えの回数
declare -A NEWDIR; while IFS=$'\t' read -r i d _; do NEWDIR[$i]=$d; done <<< "$sets"; D() { echo "${NEWDIR[$1]}"; }; sc() { echo "$O/Assets/Scenes/$(D "$1").unity"; }
plain() { (cd "$O" && find . -regextype posix-extended -type f ! -regex './Assets/(Scenes/)?('"$(cut -f2 <<< "$sets" | xargs | tr " " "|")"')[./].*' ! -name added.asset ! -path './Library/*' -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Scenes/IchihakoKohako.unity"; for v in $olds; do cat "$O/Assets/Hitohako$v"/* "$O/Assets/Scenes/Hitohako$v.unity"; done) 2>/dev/null; } # 前からあったファイル（前の版・いまの版を含む）の中身と更新の時刻
kept() { (cd "$O" && for i in "$@"; do find "Assets/$(D "$i")" "Assets/$(D "$i").meta" "Assets/Scenes/$(D "$i").unity" "Assets/Scenes/$(D "$i").unity.meta" -type f -printf '%H/%P %s %T@\n' | sort; cat "Assets/$(D "$i")/Hitohako.prefab" "Assets/Scenes/$(D "$i").unity"; done) 2>/dev/null; } # 組み立てた着の中身と時刻
res() { tar xOf "$S/out/$1.tar" --wildcards "*/$2"; }
done_n() { until_ "[ \"\$(cat $S/last 2>/dev/null)\" = $1 ]" && until_ "state idle"; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; until_ 'pgrep -f "^/opt/unity/Editor/Unity" >/dev/null'; }
halt() { kill -9 $pid 2>/dev/null; wait $pid 2>/dev/null; pkill -9 -f "$C/work/.ops/hanei/kai/.*/code/kai.sh"; } # 常駐の台本は、自分では終わらない
stop_pod() { halt; pkill -f "$T/bin/unity .*$C/"; }
gone() { [ -z "$(find "$S" -mindepth 1 -maxdepth 1 ! -name out 2>/dev/null)" ] && [ -e "$H/used/$ID" ] && ! grep -lsxzF "HANEI_MARK=$ID" /proc/[0-9]*/environ >/dev/null; } # 回の置き場に結果のほかは無く、使い終わりの印がある
off() { nashi; until_ gone; halt; }
no_tool() { [ ! -e "$O/Assets/HitohakoUpdate" ] && [ ! -e "$O/Assets/HitohakoUpdate.meta" ] && ! ls -d "$O"/Hitohako*Shots >/dev/null 2>&1 && [ ! -e "$S/backup.ok" ] && [ ! -e "$S/stage" ]; }
rest() { plain | grep -v '^Assets/a b.png ' | grep -vxE 'png|owner'; } # 本人が直す1つのほかの、前からあったファイル
none() { local i; for i in "$@"; do ! ls -d "$O/Assets/$(D "$i")"* "$(sc "$i")"* >/dev/null 2>&1 || return 1; done; } # その着の物が何も無い
clean() { none henshin seifuku shifuku kani taiso mizugi && no_tool && [ "$(plain)" = "$was" ]; } # 始める前と同じ
B3='build:henshin,seifuku,shifuku'; U3='update:henshin,seifuku,shifuku'

# ---- 許可（仕様2節と6節の例）
s_rest() { # 例1・2・5・6
new rest ok; nashi; go; ok "例1: 許可が none の間は、何もしない。Unity は開かず、プロジェクトも置き場も変わらず、記録は1行だけ" 'until_ "grep -q 許可なし $C/log" && sleep 2 && [ ! -s "$C/calls" ] && clean && [ ! -e "$H" ] && [ "$(wc -l < "$C/log")" = 1 ]'
permit rest-1; ship; done_n 1; plan '2 update'; done_n 2; plan '3 owari'; ok "例2: 許可が入ると、再起動なしで始まる。依頼 owari で片付けて休み、送った着と場面は残る" 'until_ gone && until_ "grep -q 使い終わった許可 $C/log" && [ "$(calls)" = "$B3 $U3" ] && [ "$(fulls)" = 1 ] && grep -qx "saved henshin" "$(sc henshin)" && no_tool && [ "$(plain)" = "$was" ]'
ok "終わった回の結果は残る。様子に、片付けた事が出る" 'state owari && grep -q 片付けました "$S/out/status.json" && [ -s "$S/out/1.tar" ] && [[ "$(res 2 send/p-henshin-1/result)" == ok* ]]'
ship; sleep 1; ok "使い終わった許可が git に残っていても、一式や依頼が届いても、何もしない" '[ "$(calls)" = "$B3 $U3" ] && [ ! -e "$S/kyoka.json" ]'
mkdir -p "$S/mark/henshin" "$S/kit"; ok "片付けの途中で切れて残った物は、次に外す。結果は残す" 'until_ gone && [ -s "$S/out/2.tar" ]'
stop_pod; go; ok "例5: Pod が作り直されても、使い終わった許可では動かない" 'until_ "[ \$(grep -c 使い終わった許可 $C/log) -ge 2 ]" && sleep 1 && [ "$(calls)" = "$B3 $U3" ] && [ ! -e "$S/kyoka.json" ]'
nashi; mkdir -p "$H/kai/mada-1/in"; touch -d '2 days ago 23 hours ago' "$S"; sleep 1; ok "結果は、3日たつまで残す。まだ始まっていない回の置き場（受け口が先に作った物）にも触らない" '[ -s "$S/out/2.tar" ] && [ -d "$H/kai/mada-1/in" ]'
touch -d '3 days ago 1 hour ago' "$S" "$H/kai/mada-1"; ok "3日たったら、終わった回も、始まらなかった回も、置き場ごと外す" 'until_ "[ ! -e $S ] && [ ! -e $H/kai/mada-1 ]"'; permit rest-1; ship; ok "例6: git を前の許可へ戻しても、動かない" 'sleep 1.5; [ "$(calls)" = "$B3 $U3" ] && [ ! -e "$S/kyoka.json" ]'
permit rest-1 '.until = (now - 5 | todate)'; mkdir -p "$S/out" "$S/mark"; ok "例30: 使い終わった許可は、口を作り直しても、期限が過ぎても、「始まらなかった」とは書かない" 'until_ "[ ! -e $S/mark ]" && sleep 1 && [ -d "$S/out" ] && [ -z "$(ls -A "$S/out")" ] && ! grep -q 期限の過ぎた許可 "$C/log"'
echo '# v2' >> "$C/src/run.sh"; publish; ok "常駐の台本が直ったら、休みの間に自分で終わる（呼び出し元が、新しい物を起こす）" 'until_ "! kill -0 $pid 2>/dev/null"'; halt
}
s_shape() { # 読めない・期限のおかしい許可では始めない（中身の形は、hanei-kyoka-test.bb で1つずつ見る）
new shape ok; echo '{' > "$C/src/kyoka.json"; publish; go; ok "読めない許可では、始めない" 'until_ "grep -q 決まりに合いません $C/log" && [ ! -s "$C/calls" ] && [ ! -e "$H" ]'
permit shape-1 '.until = (now + 72 * 3600 + 120 | todate)'; ship; ok "期限が72時間より先の許可では、始めない" 'sleep 1.2; [ ! -s "$C/calls" ] && [ ! -e "$S/kyoka.json" ]'
permit shape-1 '.until = (now - 5 | todate)'; ok "期限の過ぎた許可では、始めない" 'until_ "grep -q 期限の過ぎた許可 $C/log" && [ ! -s "$C/calls" ] && [ ! -e "$S/kyoka.json" ]'
sleep 0.7; ok "口がまだ無ければ、様子の置き場は作らない" '[ ! -e "$S/out" ]'; mkdir "$S/out"; ok "例31: 始まらないまま期限が来たら、口の様子にそう書く" 'until_ "state expired" && [ "$(jq -r .id "$S/out/status.json")" = shape-1 ] && grep -q 始まらないまま "$S/out/status.json" && [ ! -e "$H/used/shape-1" ]'
mv "$C/src/kai.sh" "$C/kai"; echo 'sleep 0.3' > "$C/src/kai.sh"; permit shape-1; ok "期限が延びて始める時は、始める前に、その様子を消す（何も書かずに止まる台本でも、始まらなかった回に見えない）" 'until_ "[ -e $S/kyoka.json ]" && [ ! -e "$S/out/status.json" ]'
mv "$C/kai" "$C/src/kai.sh"; permit shape-1 '.try = 2'; ok "正しい許可なら始まる" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off
}
s_changedpermit() { # 例7
new changedpermit ok; ship; go; done_n 1; alter '.outfits[0].memo = "書き直した文"'; plan '2 update'; ok "例7: 同じ番号のまま中身が替わったら、続けない。元に戻す片付けもしない（待つ）" 'until_ "grep -q 直るまで待ちます $C/log" && sleep 1 && [ "$(calls)" = "$B3" ] && [ -s "$(sc henshin)" ] && [ -e "$S/kyoka.json" ] && [ ! -e "$H/used/$ID" ]'
alter '.outfits[0].memo = "縁を直した"'; ok "中身が元に戻れば、続きから動く" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ]'; off
new changedmid ok gate; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; alter '.kit.bytes += 1'; ok "番を出している間に中身が替わったら、何も送らずに閉じて、前からあったファイルを戻して待つ" 'until_ "grep -q 直るまで待ちます $C/log" && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool && [ ! -e "$H/used/$ID" ]'; off
}
s_expire() { # 例4・8
new expire ok; ship; go; done_n 1; alter '.until = (now - 1 | todate)'; ok "流し終わって待っている間に期限が来たら、片付けて休む。送らなかった着は外す" 'until_ gone && until_ "grep -q 使い終わった許可 $C/log" && clean'; alter '.until = (now + 600 | todate)'; ship; ok "片付けた後に期限を延ばしても、もう動かない" 'sleep 1.2; [ "$(calls)" = "$B3" ] && [ ! -e "$S/kyoka.json" ]'; halt
new expirebuild ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; alter '.until = (now - 1 | todate)'; ok "組み立ての途中で期限が来たら、止めて、元に戻して、休む" 'until_ gone && clean && [ "$(calls)" = "$B3" ]'; halt
new expireturn ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; alter '.until = (now - 1 | todate)'; ok "例4: 1体目を送っている間に期限が来ても、その体が終わるまで閉じない" 'until_ "[ -e $S/res/2/update/stop ]" && sleep 1.5 && [ ! -e "$N/p-henshin-1/result" ] && [ ! -e "$H/used/$ID" ]'
touch "$C/go.update"; ok "その体が終わったら、次の体を始めずに片付けて休む。送った着は残り、送らなかった着は外す" 'until_ gone && [ "$(calls)" = "$B3 $U3" ] && grep -qx "saved henshin" "$(sc henshin)" && none seifuku shifuku && [ "$(plain)" = "$was" ] && no_tool && [ ! -e "$N/p-seifuku-1/sending" ]'; halt
new expirelost ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; alter '.until = (now - 1 | todate)'; plan '3 update'; ok "例8: 成否が分からない体があるまま期限が来たら、何も始めずに待つ" 'until_ "grep -q 送信の成否が分からない体があるので $C/log" && sleep 1 && [ "$(calls)" = "$B3 $U3" ] && [ -e "$S/kyoka.json" ] && [ ! -e "$H/used/$ID" ]'
alter '.until = (now + 600 | todate)'; ok "期限を延ばすと、読むだけから続く" 'done_n 3 && [ "$(calls)" = "$B3 $U3 verify:seifuku" ]'; off
}
s_replace() { # 許可が、別の番号に替わった
local old; new replace ok; ship; go; done_n 1; old=$S; plans "$C/plans.json" 2; permit replace-2; ok "別の番号の許可に替わったら、前の回を片付けて（送らなかった着は外す）、新しい回を始める。前の依頼と一式は使わない" 'until_ "[ -e $H/used/replace-1 ]" && until_ "state kit" && [ "$(ls -A "$old")" = out ] && none henshin seifuku shifuku && [ "$(calls)" = "$B3" ]'
ship; ok "新しい回は、同じ場所に組み立て直せる" 'done_n 1 && [ "$(calls)" = "$B3 $B3" ] && plan "2 update" && done_n 2 && [ -e "$N/p-henshin-2/result" ] && [ ! -e "$N/p-henshin-1" ]'; off
new replacemid ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; old=$ID; plans "$C/plans.json" 2; permit replacemid-2; ok "送っている間に別の許可に替わっても、その体が終わるまで閉じない" 'until_ "[ -e $H/kai/$old/res/2/update/stop ]" && sleep 1.2 && [ ! -e "$H/used/$old" ]'; echo ok > "$C/update"; touch "$C/go.update"; ok "終わってから、新しい回を始める" 'until_ "[ -e $H/used/$old ]" && until_ "state kit" && grep -qx "saved henshin" "$(sc henshin)"'; off
}
s_offbuild() { # 例9
new offbuild ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/HitohakoUpdate" ] && [ "$(plain)" != "$was" ]'; nashi; go; ok "例9: 組み立ての途中で Pod が落ち、戻る前に許可が消えていたら、片付けだけをして休む。Unity は開かない" 'until_ gone && clean && [ "$(calls)" = "$B3" ]'; halt
new offcrash ok; ship; go; done_n 1; stop_pod; mkdir -p "$H/used"; : > "$H/used/$ID"; go; ok "使い終わりの印を付けた後、片付ける前に Pod が落ちても、次に続きを片付ける" 'until_ gone && clean && [ "$(calls)" = "$B3" ]'; halt
}
s_try() { # 直した台本は、try を上げた時だけ使う
new try ok; ship; go; done_n 1; echo "// v2" >> "$C/src/HitohakoStage.cs"; publish; plan '2 build'; ok "回の間に台本だけを直しても、始めた時の台本を使い続ける" 'done_n 2 && [ "$(calls)" = "$B3" ]'
touch "$C/t"; alter '.try = 2'; plan '3 build'; ok "try を上げると、同じ許可のまま、直した台本で組み立て直す（手が入っていない着だけ）" 'done_n 3 && [ "$(calls)" = "$B3 $B3" ] && grep -qx "// v2" "$C/tool.build/HitohakoStage_$(D seifuku).cs" && [ "$M/seifuku/thumb.png" -nt "$C/t" ] && [ "$(plain)" = "$was" ] && no_tool'
alter '.try = 3'; plan '4 update'; ok "台本が同じなら、try を上げても組み立て直さず、そのまま送れる" 'done_n 4 && [ "$(calls)" = "$B3 $B3 $U3" ]'; alter '.try = 4'; plan '5 update'; ok "try を上げても、1つの計画で送るのは1回だけ" 'done_n 5 && [ "$(calls)" = "$B3 $B3 $U3" ]'; off
new trykeep ok one; ship; go; done_n 1; plan '2 update'; done_n 2; k=$(kept henshin); echo mine > "$O/Assets/$(D seifuku)/Hitohako.prefab"; echo "// v2" >> "$C/src/HitohakoStage.cs"; alter '.try = 2'; plan '3 build'; ok "台本が直っても、もう送った着と、本人が手を入れた着は作り直さない" 'done_n 3 && [ "$(calls)" = "$B3 $U3 build:shifuku" ] && [ "$(kept henshin)" = "$k" ] && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.prefab")" = mine ] && [ "$(grep -c "作り直しません" "$C/log")" = 2 ]'; off
}
s_midcopy() { # 3節: 控えを取っている間に、本物の方が変わった
new midcopy ok; r=$(rest); echo "$O/Assets/a b.png" > "$C/midcp"; ship; go; ok "控えを取っている間に変わった物があったら（Unity は見えない）、失敗にせず、待って取り直してから組み立てる。その直しは消えない" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(fulls)" = 2 ] && grep -q 控えを取る間に変わった物がある "$C/log" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_abort() { # 台本が思わぬ所で止まった
new abort ok; sed -i 's/^take_kit() {.*/&\n  [ ! -e "$W\/boom" ] || { echo boom; exit 7; }/' "$C/src/kai.sh"; publish; touch "$C/work/boom"; ship; go; ok "台本が思わぬ所で止まったら、繰り返さずに待つ" 'until_ "grep -q 途中で止まりました $C/log" && sleep 1.5 && [ "$(grep -c "^boom" "$C/log")" = 1 ] && [ ! -s "$C/calls" ] && clean'
rm "${C:?}/work/boom"; sleep 0.8; ok "直っても、try を上げるまでは待つ" '[ ! -s "$C/calls" ]'; alter '.try = 2'; ok "try を上げると、続きから動く" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off
new abortmid ok; sed -i 's/^tidy_log() {.*/&\n  [ ! -e "$W\/boom" ] || { rm "$W\/boom"; exit 7; }/' "$C/src/kai.sh"; publish; touch "$C/work/boom"; echo dirty > "$C/build"; ship; go; ok "Unity を閉じた後、戻す前に台本が止まっても、前からあったファイルは戻し、道具と途中の着は外す" 'until_ "grep -q 途中で止まりました $C/log" && until_ clean && sleep 1 && [ "$(calls)" = "$B3" ]'; off
}
s_kataduke() { # Pod が立ち上がった時、一回限りの別の仕組みより先に、前の段の片付けだけをする（ops/run.sh が呼ぶ）
new kataduke ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; go kataduke; ok "kataduke は、前の段の片付けだけをして、成功で終わる。続きは始めない" 'until_ "! kill -0 $pid 2>/dev/null" && wait $pid && clean && [ -e "$S/kyoka.json" ] && [ "$(calls)" = "$B3" ]'
echo after > "$O/Assets/a b.png"; echo dirty > "$C/build.seifuku"; go; ok "その後にほかの仕組みが変えた物は、次の段の前からあった物として残る" 'done_n 1 && [ "$(cat "$O/Assets/a b.png")" = after ]'; off
new katadukenone ok; nashi; go kataduke; ok "残りが無ければ、kataduke は何もせず、成功で終わる" 'until_ "! kill -0 $pid 2>/dev/null" && wait $pid && clean && [ ! -e "$H" ] && [ ! -s "$C/log" ]'
new katadukestuck dirty; touch "$C/failcp"; ship; go; done_n 1; stop_pod; go kataduke; ok "例32: 控えから戻せず、片付けが終わらない時は、kataduke は失敗で終わる（呼び出し元が、ほかの操作をとばすため）" 'until_ "! kill -0 $pid 2>/dev/null" && ! wait $pid && [ -e "$S/backup.ok" ]'
rm "${C:?}/failcp"; go kataduke; ok "…戻せるようになれば、戻して、成功で終わる" 'until_ "! kill -0 $pid 2>/dev/null" && wait $pid && no_tool && [ "$(plain)" = "$was" ]'; halt
}
s_owari() {
local old; new owari ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; plan '3 owari'; ok "成否が分からない体がある間は、owari を受けない" 'done_n 3 && grep -q "まだ終われません" "$C/log" && [ -e "$S/kyoka.json" ] && [ ! -e "$H/used/$ID" ]'
echo absent > "$C/verify"; plan '4 update'; done_n 4; plan '5 owari'; ok "分かった後は、片付ける。前のままだった着と、送らなかった着は外す。送った着は残す" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)" && [ "$(plain)" = "$was" ]'; halt
new owarimine ok; ship; go; done_n 1; echo mine > "$O/Assets/$(D seifuku)/Hitohako.prefab"; plan '2 owari'; ok "送らなかった着でも、本人が手を入れていた着は外さない" 'until_ gone && none henshin shifuku && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.prefab")" = mine ] && [ -s "$(sc seifuku)" ]'; halt
new owaristuck dirty; touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある時は、控えを残す）" '[ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log"'; nashi; ok "控えから戻せない間は、片付けを終わりにしない。印は付いているので、同じ許可では動かない" 'until_ "[ -e $H/used/$ID ]" && until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/backup.ok" ]'
old=$S; permit owaristuck-2; ok "その間は、次の許可でも始めない" 'sleep 1.5; [ ! -e "$S/kyoka.json" ] && [ -e "$old/backup.ok" ]'; rm "${C:?}/failcp"; ok "戻せるようになったら、片付けてから、次の許可を始める" 'until_ "[ ! -e $old/kyoka.json ]" && until_ "state kit" && [ "$(plain)" = "$was" ]'; off
new owarifix ok; ship; go; done_n 1; echo 'exit 1' > "$S/code/kai.sh"; nashi; ok "始めた時の台本では片付かなくても、その時に置いてある台本でやり直して片付く" 'until_ gone && clean && grep -q 片付けが終わりません "$C/log"'; halt
}

# ---- 控えの使い回し（3節）
s_cache() {
local f t; new cache dirty later; ship; go; done_n 1; plan '2 update'; done_n 2; ok "1つの回で、まるごとの控えは最初の1回だけ。次の段の後も、前からあったファイルは同じ" '[ "$(fulls)" = 1 ] && [ "$(plain)" = "$was" ] && grep -qx "prefab henshin" "$O/Assets/$(D henshin)/Hitohako.prefab"'
echo later > "$O/Assets/a b.png"; echo new > "$O/Assets/mine.txt"; rm "${O:?}/Assets/csc.rsp"; mkdir -p "$O/Assets/新しい 場所"; echo x > "$O/Assets/新しい 場所/y z.txt"; was=$(plain); echo early > "$C/update"; plan '3 update'; done_n 3
ok "段の間に、変わった・増えた・無くなった物は、次の控えに写る（段の後も、その時のまま）" '[ "$(fulls)" = 1 ] && [ "$(calls)" = "$B3 $U3 $U3" ] && [ "$(cat "$O/Assets/a b.png")" = later ] && [ "$(cat "$O/Assets/mine.txt")" = new ] && [ ! -e "$O/Assets/csc.rsp" ] && [ "$(cat "$O/Assets/新しい 場所/y z.txt")" = x ] && [ "$(plain)" = "$was" ]'; off
new cachesame ok early; ship; go; done_n 1; f="$O/Assets/a b.png"; t=$(stat -c %y "$f"); printf 'PNG\n' > "$f"; touch -d "$t" "$f"; plan '2 update'; ok "大きさと更新の時刻が同じまま中身だけ変わった物も、写し直す" 'done_n 2 && [ "$(fulls)" = 1 ] && [ "$(cat "$f")" = PNG ]'; off
new cachebad ok early; ship; go; done_n 1; : > "$S/backup/Assets/csc.rsp"; rm "${S:?}/backup/Packages/manifest.json"; plan '2 update'; ok "取ってある控えが本物と合わなくなっていたら、まるごと取り直す" 'done_n 2 && [ "$(fulls)" = 2 ] && [ "$(calls)" = "$B3 $U3" ] && [ "$(plain)" = "$was" ]'; off
new cacheshort ok; touch "$C/shortcp"; ship; go; ok "写し損なった控えでは、始めない" 'done_n 1 && [ ! -s "$C/calls" ] && grep -q "控えを取れないので始めません" "$C/log" && clean'; off
new cachepod dirty; ship; go; done_n 1; stop_pod; go; until_ '[ "$(grep -c 流し終わりました "$C/log")" -ge 2 ]'; plan '2 update'; ok "Pod が作り直された後は、まるごと取り直す" 'done_n 2 && [ "$(fulls)" = 2 ] && [ "$(plain)" = "$was" ]'; off
}
s_look() { # 開く直前の見直し（2節の条件2）と、「閉じた時刻」の印（3節の5）
local f r; new look dirty; f="$O/Assets/a b.png"; echo "$f" > "$C/quickedit"; r=$(rest); ship; go; ok "控えの後、開く前に本人が直して閉じていたら、その回は開かずにやり直す。直しは消えない" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(cat "$f")" = owner ] && [ "$(rest)" = "$r" ] && grep -q "控えの後に変わった物がある" "$C/log" && no_tool'; off
new lookcut dirty; f="$O/Assets/a b.png"; echo "$f" > "$C/cutplace"; r=$(rest); ship; go; until_ '[ -e "$C/cut" ]'; stop_pod; go; ok "置いた後、開く前に Pod が落ちて、その間に本人が直していても、直しは消えない" 'done_n 1 && [ "$(cat "$f")" = owner ] && [ "$(rest)" = "$r" ] && no_tool && [ "$(calls)" = "$B3" ]'; off
new lookoff ok; touch "$C/offplace"; ship; go; until_ '[ -e "$C/cut" ]'; nashi; rm "${C:?}/cut"; ok "控えを取って置いた後、開く前に許可が消えたら、開かない" 'until_ gone && [ ! -s "$C/calls" ] && clean'; halt
}

# ---- 組み立て（4節）
s_build6() {
local N6=6 i; new build6 dirty; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo broken > "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式は使わない" 'until_ "grep -q 使いません $C/log" && sleep 0.5 && [ ! -s "$C/calls" ] && none henshin seifuku shifuku kani taiso mizugi'
ship; ok "正しい一式で、頼まなくても6着を、Unity を1回だけ開いて、表の順に組み立てる（画面なし・GPU あり）" 'done_n 1 && [ "$(cat "$C/calls")" = "build:henshin,seifuku,shifuku,kani,taiso,mizugi gpu" ] && grep -q -- --batchmode "$C/args.build" && [ "$(fulls)" = 1 ]'
ok "全部の着の一式と道具を置いてから、本人の設定で開く" 'for f in HitohakoUpdate/Editor/HitohakoRetsu.cs HitohakoUpdate/Editor/HitohakoUpdate.cs HitohakoUpdate/Editor/HitohakoLine.cs $(for i in henshin seifuku shifuku kani taiso mizugi; do echo "HitohakoUpdate/Editor/HitohakoStage_$(D $i).cs $(D $i)/Hitohako.fbx $(D $i)/Hitohako.fbx.meta $(D $i)/Textures/face.png $(D $i)/Kohako/KohakoNavi.fbx $(D $i).meta"; done); do grep -qx "Assets/$f" "$C/files.build" || return; done; ! grep -q "HitohakoStage.cs" "$C/files.build" && grep -qx "HOME=$A" "$C/env.build"'
ok "着ごとの道具は、名前空間の行と、入れ物の名前だけが違う" 'for i in henshin seifuku shifuku kani taiso mizugi; do f="$C/tool.build/HitohakoStage_$(D $i).cs"; grep -qx "using Kit = $(D $i);" "$f" && grep -qx "public static class HitohakoStage_$(D $i)" "$f" && [ "$(sed -e "s/^using Kit = .*/K/" -e "s/^public static class HitohakoStage.*/C/" "$f" | cksum)" = "$(sed -e "s/^using Kit = .*/K/" -e "s/^public static class HitohakoStage.*/C/" "$R/HitohakoStage.cs" | cksum)" ] || return; done'
ok "着の一覧（追従の検査の数・三つ編みの角度・足した表情の数も）と、追従の動きの試しの表を渡す" 't=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.build"); [ "$(cat "$t")" = "$sets" ] && t=$(sed -n "s/^HITOHAKO_FOLLOW=//p" "$C/env.build") && [ "$(cat "$t")" = follow ]'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、前の版・いまの版の物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1 build/restored.txt | LC_ALL=C sort | xargs -d "\n" printf "%s,")" = "Assets/Hitohako21/Hitohako.prefab,Assets/HitohakoHenshin2/Hitohako.prefab,Assets/HitohakoSeifuku9/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako21.unity,Assets/Scenes/HitohakoHenshin2.unity,Assets/Scenes/HitohakoSeifuku9.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "ほかに増えた物は、消さずに知らせる" '[ -e "$O/Assets/added.asset" ] && [ "$(res 1 build/added.txt)" = Assets/added.asset ]'
ok "道具・段の印・絵の置き場は残らない" no_tool
ok "結果は着ごとに分かれ、絵が入る。ログにライセンスの値とメールが無い" 'for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(res 1-$i build/$i/shots/a.png)" = "png $i" ] && [ "$(res 1-$i build/$i/end)" = ok ] && ! tar tf "$S/out/1-$i.tar" | grep -v "/$i\(/\|$\)" | grep -q . || return; done; [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku kani taiso mizugi" ] && [ "$(jq -r .adopted.taiso "$S/out/status.json")" = 1-taiso.tar ] && res 1 build/editor.log | grep -q "import ok" && ! res 1 build/editor.log | grep -qE "XX-1234|someone@"'
ok "表紙は、その着を撮った物" 'for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(cat "$M/$i/thumb.png")" = "hyoushi $i" ] || return; done'
plan '2 build'; ok "もう組み立ててあれば、作り直さない" 'done_n 2 && [ "$(wc -l < "$C/calls")" = 1 ]'
n=$(grep -c 流し終わりました "$C/log"); stop_pod; go; ok "Pod が作り直されても、済んだ依頼は流し直さない" 'until_ "[ \$(grep -c 流し終わりました $C/log) -gt $n ]" && sleep 0.5 && [ "$(wc -l < "$C/calls")" = 1 ]'
for p in '3 build; rm x' '2 build' '4 play' '5 upload build' '6 upload dress'; do plan "$p"; sleep 0.3; done; ok "決めた言葉でない依頼・前と同じ番号では何もしない" '[ "$(wc -l < "$C/calls")" = 1 ]'
off; rm "${O:?}/Assets/added.asset"; ok "許可が消えたら、送らなかった着を外して、始める前と同じに戻る" clean
}
s_early1() { # 結果は、着ごとに出た順に受け取れる
new early1 ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; ok "2着目を組み立てている間に、1着目の結果を受け取れる。まだ「検査が済んだ着」には数えない" 'until_ "[ -s $S/out/1-henshin.tar ]" && [ "$(res 1-henshin build/henshin/shots/a.png)" = "png henshin" ] && [ ! -e "$S/out/1-seifuku.tar" ] && [ -z "$(jq -r .built "$S/out/status.json")" ]'; touch "$C/go.build"; ok "全部終わると、3着とも検査が済む" 'done_n 1 && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ] && [ "$(plain)" = "$was" ]'; off
}
s_onebad() { # 4節の例と、例3
local m; for m in fail nothumb; do new "onebad$m" ok; echo $m > "$C/build.seifuku"; ship; go; ok "2着目だけが$m: その着だけを外して1着だけで開き直し、また$m なら外したまま。ほかの着は残る" 'done_n 1 && [ "$(calls)" = "$B3 build:seifuku" ] && none seifuku && [ "$(cat "$O/Assets/$(D shifuku)/Hitohako.prefab")" = "prefab shifuku" ] && [ -s "$(sc henshin)" ] && no_tool && [ "$(plain)" = "$was" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ] && [ "$(fulls)" = 1 ]'
plan '2 update'; ok "$m の着があれば、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3 build:seifuku" ]'; echo ok > "$C/build.seifuku"; plan '3 build'; ok "$m の後、もう一度頼めば、その着だけを組み立てる" 'done_n 3 && [ "$(calls)" = "$B3 build:seifuku build:seifuku" ] && [ -s "$(sc seifuku)" ]'; plan '4 update'; ok "$m の後も、3着とも送れる" 'done_n 4 && [ "$(calls)" = "$B3 build:seifuku build:seifuku $U3" ]'; off; done
new onebadsolo ok; echo fail > "$C/build.seifuku"; echo dirty > "$C/solo.seifuku"; ship; go; ok "まとめて開いた時だけ通らない着は、1着だけで開いて通れば、検査が済んだ着になる。ほかの着は変わらない" 'done_n 1 && [ "$(calls)" = "$B3 build:seifuku" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ] && [ "$(jq -r .adopted.seifuku "$S/out/status.json")" = 1-seifuku-hitori.tar ] && [ "$(cat "$O/Assets/$(D henshin)/Hitohako.prefab")" = "prefab henshin" ] && [ "$(plain)" = "$was" ]'; off
new onebadcrash ok; echo crash > "$C/build.seifuku"; echo ok > "$C/solo.seifuku"; ship; go; ok "例3: まとめて開いた Unity が2着目で落ちたら、前からあったファイルを戻し、3着とも外して、1着ずつ組み立てる" 'done_n 1 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:shifuku" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ] && [ "$(jq -r .adopted.henshin "$S/out/status.json")" = 1-henshin-hitori.tar ] && [ "$(plain)" = "$was" ] && no_tool && [ "$(fulls)" = 1 ]'; off
new onebadtwice ok; echo crash > "$C/build.seifuku"; ship; go; ok "1着だけで開いても落ちる着は外したまま、ほかの着は続ける。まとめて開くのは1回だけ" 'done_n 1 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:shifuku" ] && none seifuku && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ] && [ "$(plain)" = "$was" ]'; off
local w n=0; for w in 'del(.together)' '.together = false'; do n=$((n + 1)); new "apart$n" ok; permit "apart$n-1" "$w"; echo dirty > "$C/build"; ship; go; ok "許可に together: true が無ければ（$w）、初めから1着ずつ開く。まるごとの控えは1回で、1着ごとに、前からあったファイルを元へ戻す" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:shifuku" ] && [ "$(fulls)" = 1 ] && [ "$(grep -c 始める前と同じです "$C/log")" = 3 ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ] && [ "$(jq -r .adopted.shifuku "$S/out/status.json")" = 1-shifuku-hitori.tar ] && [ "$(plain)" = "$was" ] && no_tool'
plan '2 update'; ok "1着ずつ組み立てても（$w）、番は1回の起動で全部" 'done_n 2 && [ "$(calls)" = "build:henshin build:seifuku build:shifuku $U3" ]'; off; done
}
s_pickbuild() {
new pickbuild ok; plan '1 build shifuku henshin'; ship; go; ok "着を並べて頼むと、その着だけを表の順に組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin,shifuku" ] && none seifuku'
plan '2 build kani'; ok "許可に無い着は、何もしない" 'done_n 2 && [ "$(calls)" = "build:henshin,shifuku" ] && grep -q "決めた着ではない" "$C/log"'; plan '3 build seifuku henshin'; ok "済んだ着は飛ばし、残りの1着だけを開く" 'done_n 3 && [ "$(calls)" = "build:henshin,shifuku build:seifuku" ]'; off
}
s_there() {
new there ok; mkdir "$O/Assets/$(D seifuku)"; echo mine > "$O/Assets/$(D seifuku)/Hitohako.fbx"; ship; go; ok "同じ場所に前から物がある着は、触らずに飛ばす。ほかの着は組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin,shifuku" ] && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.fbx")" = mine ]'; off; ok "片付けた後も、その物は残る" '[ "$(cat "$O/Assets/$(D seifuku)/Hitohako.fbx")" = mine ]'
new therescene ok; echo mine > "$(sc seifuku)"; ship; go; ok "新しい場面と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin,shifuku" ] && [ "$(cat "$(sc seifuku)")" = mine ] && [ ! -e "$O/Assets/$(D seifuku)" ]'; off
new thereshots ok; mkdir "$O/$(D seifuku)Shots"; echo mine > "$O/$(D seifuku)Shots/a.png"; ship; go; ok "絵の置き場と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin,shifuku" ] && [ "$(cat "$O/$(D seifuku)Shots/a.png")" = mine ]'; off
new theretool ok; mkdir "$O/Assets/HitohakoUpdate"; echo mine > "$O/Assets/HitohakoUpdate/x.cs"; echo mine > "$O/Assets/HitohakoUpdate.meta"; ship; go; ok "道具の置き場所に前から物があれば、触らず、どの着も始めない。繰り返さない" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/HitohakoUpdate/x.cs" "$O/Assets/HitohakoUpdate.meta" | xargs)" = "mine mine" ] && [ "$(grep -c 道具の置き場所に別の物がある "$C/log")" = 1 ] && none henshin seifuku shifuku'; off; ok "片付けた後も、その物は残る" '[ "$(cat "$O/Assets/HitohakoUpdate/x.cs" "$O/Assets/HitohakoUpdate.meta" | xargs)" = "mine mine" ]'
}
s_full() {
local FREE=999999999999999; new full ok; ship; go; ok "空きが足りなければ始めない" 'done_n 1 && [ ! -s "$C/calls" ] && clean && [ "$(grep -c 空きが "$C/log")" = 1 ]'; off
}
s_cut() {
new cut ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo ok > "$C/build.seifuku"; go; ok "まとめて組み立てている途中で Pod が落ちたら、元に戻してから、1着ずつ組み立てる" 'done_n 1 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:shifuku" ] && [ "$(plain)" = "$was" ] && [ -s "$(sc seifuku)" ] && no_tool'; off
new cutsolo ok; echo crash > "$C/build.shifuku"; echo wait > "$C/solo.seifuku"; echo ok > "$C/solo.shifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo ok > "$C/solo.seifuku"; go; ok "1着ずつの途中で Pod が落ちたら、済んだ着は作り直さず（検査した時の中身へ戻し）、その着から続ける" 'done_n 1 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:seifuku build:shifuku" ] && cmp -s "$(sc henshin)" "$M/henshin/scene.unity" && [ "$(cat "$O/Assets/$(D henshin)/Hitohako.prefab")" = "prefab henshin" ] && [ "$(plain)" = "$was" ]'; off
}
s_start() {
local START=6; new start ok; ship; go; ok "起動してすぐは、一式があっても流さない（本人の Hub が先）" 'until_ "state wait" && sleep 1.5 && [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = "$B3" ]'; off
}

# ---- 更新の段（vrchat-update-spec 8節。いままでと同じ）
s_early() {
new early fail; plan '1 update'; ship; go; ok "検査の前に頼まれても、送らない" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(grep -c "検査が済んでいないので送れません" "$C/log")" = 3 ] && grep -q "そろっていない着があるので、どの着も送りません" "$C/log"'
plan '2 build'; done_n 2; plan '3 update'; ok "検査に通っていなければ、送らない" 'done_n 3 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:shifuku" ] && clean'; off
}
s_update() {
new update ok; ship; go; done_n 1; plan '2 update'; ok "頼むと、画面あり・本人の設定で、Unity を1回だけ開いて3着を渡す" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "$U3 gpu" ] && ! grep -q -- --batchmode "$C/args.update" && grep -qx "HOME=$A" "$C/env.update" && [ "$(res 2 update/end)" = "ok 更新した 全部" ] && grep -qx "using Kit = $(D henshin);" "$C/tool.update/HitohakoStage_$(D henshin).cs" && [ "$(ls "$C/tool.update" | xargs)" = "HitohakoLine.cs HitohakoRetsu.cs HitohakoStage_$(D henshin).cs HitohakoUpdate.cs" ]'
ok "表紙は検査の時に撮った物を、計画は受け取った物を渡す" 't=$(sed -n "s/^HITOHAKO_STATE=//p" "$C/env.update"); [ "$(cat "$t/shifuku/thumb.png")" = "hyoushi shifuku" ] && t=$(sed -n "s/^HITOHAKO_PLANS=//p" "$C/env.update") && cmp -s "$t" "$C/plans.json"'
ok "送った後も、前からあったファイル（いまの版も）と、検査した材質は同じ。場面に入った更新先の ID は残る" '[ "$(plain)" = "$was" ] && for i in henshin seifuku shifuku; do [ "$(cat "$O/Assets/$(D $i)/Hitohako.prefab")" = "prefab $i" ] && [ ! -e "$O/Assets/$(D $i)/dry.mat" ] && grep -qx "saved $i" "$(sc $i)" || return; done; no_tool && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'
ok "結果に、計画ごとの印と計画が入る" '[ "$(res 2 send/p-seifuku-1/result | cut -f1,2)" = "ok	p-seifuku-1" ] && [ "$(res 2 plans.json | sha256sum)" = "$(sha256sum < "$C/plans.json")" ]'
plan '3 update'; ok "同じ計画では、2回目は送らない" 'done_n 3 && [ "$(calls)" = "$B3 $U3" ] && [ "$(grep -c "もう送りません" "$C/log")" = 3 ]'; k=$(kept henshin seifuku shifuku); off; ok "片付けた後も、送った着と、場面に入った ID は残る。送った印も残る" '[ "$(kept henshin seifuku shifuku)" = "$k" ] && grep -qx "saved seifuku" "$(sc seifuku)" && [ -e "$N/p-seifuku-1/result" ]'
permit update-2; go; until_ 'state kit'; ship; ok "同じ計画の許可を出し直しても、もう送らない。送った着のある場所には組み立て直さない" 'done_n 1 && plan "2 update" && done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(kept henshin seifuku shifuku)" = "$k" ]'; off
}
s_later() {
new later1 ok one; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 update'; ok "1体目の後に「あとにする」: 残りの着は、検査した時のまま（場面に入った ID も消える）" 'done_n 2 && [ "$(kept seifuku shifuku)" = "$k" ] && grep -qx "saved henshin" "$(sc henshin)" && [ "$(jq -r .updated "$S/out/status.json")" = henshin=ok ]'
k=$(kept henshin); echo ok > "$C/update"; plan '3 update'; ok "その後に頼むと、残りの2着だけ。先に送った着は、場面も材質も変わらない" 'done_n 3 && [ "$(calls)" = "$B3 $U3 update:seifuku,shifuku" ] && [ "$(kept henshin)" = "$k" ] && [ "$(plain)" = "$was" ]'; off
new same ok same2; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 update'; ok "2体目が前のままで止まったら、2体目の場面は検査した時の中身へ戻す" 'done_n 2 && [ "$(kept seifuku shifuku)" = "$k" ] && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=unchanged" ] && [ -z "$(jq -r .unsure "$S/out/status.json")" ]'
echo ok > "$C/update"; plan '3 update'; ok "前のままだった体は、同じ計画では送り直さない。残りの1着だけ" 'done_n 3 && [ "$(calls)" = "$B3 $U3 update:shifuku" ]'
plan '4 owari'; until_ gone; k=$(kept henshin shifuku); sed -n 2p <<< "$sets" > "$C/sets.tsv"; plans "$C/plans.json" 2; permit same-2; until_ 'state kit'; ship; ok "新しい計画の許可（前のままだった体だけ）で、組み立て直して送れる。先に送った着は変わらない" 'done_n 1 && plan "2 update" && done_n 2 && [ "$(calls)" = "$B3 $U3 update:shifuku build:seifuku update:seifuku" ] && [ "$(kept henshin shifuku)" = "$k" ] && grep -qx "saved seifuku" "$(sc seifuku)"'; off
}
s_changed() {
new changed ok; ship; go; done_n 1; cp -p "$(sc seifuku)" "$C/n"; echo x >> "$(sc seifuku)"; plan '2 update'; ok "検査の後に場面が変わった着が1つでもあれば、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3" ] && [ "$(grep -c 変わっているので送れません "$C/log")" = 1 ]'
cp -p "$C/n" "$(sc seifuku)"; echo x > "$O/Assets/$(D shifuku)/new.mat"; plan '3 update'; ok "物が増えた着があっても、どの着も送らない" 'done_n 3 && [ "$(calls)" = "$B3" ]'
rm "${O:?}/Assets/$(D shifuku)/new.mat"; plan '4 update'; ok "検査した時の中身と同じに戻れば送る" 'done_n 4 && [ "$(calls)" = "$B3 $U3" ]'; off
}
s_retry() {
local m; for m in early later; do new "retry$m" ok $m; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "送らずに終わったら（$m）、書き換わった場面と材質を、検査した時の中身へ戻す" 'done_n 2 && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
echo ok > "$C/update"; plan '3 update'; ok "その後、頼み直せば送れる（$m）" 'done_n 3 && [ "$(calls)" = "$B3 $U3 $U3" ] && grep -q saved "$(sc shifuku)" && [ "$(fulls)" = 1 ]'; off; done
}
s_temps() { # 書き出しの試しが失敗した時に残る、SDK と NDMF の一時の物
local g f; new temps ok temps; g="$O/Packages/nadena.dev.ndmf"; ship; go; done_n 1; plan '2 update'; ok "書き出しの試しが失敗したら、残った一時の物を、入れ物ごと外す。知らない物は消さずに知らせる" 'done_n 2 && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && ! ls "$O/Assets/"prefab-id-* > /dev/null 2>&1 && [ -e "$O/Assets/added.asset" ] && [ "$(res 2 update/added.txt)" = Assets/added.asset ] && [ "$(plain)" = "$was" ]'; off
new tempsold ok temps; g="$O/Packages/nadena.dev.ndmf"; mkdir -p "$g/__Generated/kara"; echo old > "$g/__Generated.meta"; f="$O/Assets/prefab-id-v1_avtr_0000-bbbb_99.prefab"; echo mine > "$f"; was=$(plain); ship; go; done_n 1; plan '2 update'; ok "前からあった同じ名前の形の物と、前からあった入れ物（札の無い空の物も）は残す" 'done_n 2 && [ "$(cat "$f")" = mine ] && [ -d "$g/__Generated" ] && [ "$(cat "$g/__Generated.meta")" = old ] && [ "$(ls "$g/__Generated")" = kara ] && [ "$(plain)" = "$was" ]'; off
new tempsfail ok temps; f="$O/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab"; touch "$C/failrm"; ship; go; done_n 1; plan '2 update'; ok "一時の物を消せない時は、消したと書かず、「増えた物」に書く" 'done_n 2 && [ -e "$f" ] && [ -e "$f.meta" ] && [ "$(res 2 update/added.txt | xargs)" = "Assets/added.asset ${f#"$O/"} ${f#"$O/"}.meta" ]'
rm "${C:?}/failrm"; plan '3 build'; ok "消せるようになった後の回が、それを外す。知らない物は残す" 'done_n 3 && [ ! -e "$f" ] && [ ! -e "$f.meta" ] && [ -e "$O/Assets/added.asset" ] && grep -q "外しました（2 個）" "$C/log"'; off
}
s_sweep() { # この回の前の段が残した一時の物（結果の added.txt に書いてある）は、始め直した時と、依頼を流す時・片付ける時に外す
local g q0 t p m f now had='find "$g" "$O/Assets/"prefab-id-* -type f -printf "%p %s %T@\n" | sort'; eval "$(sed -n '/^temps() {/p' "$T/bin/unity")"
leftover() { # 2分前にこちらの Unity が残した6個・前からあった1個（記録に無い）・こちらの Unity が終わった後に本人の側でできた1個（記録にはある）
  g="$O/Packages/nadena.dev.ndmf"; q0="$O/Assets/prefab-id-v1_avtr_0000"; p=$O; t="$C/t/x/update"; mkdir -p "$t"; temps; find "$g"/__Generated* "$q0"-aaaa* -type f -exec touch -d '-2 minutes' {} +; echo mae > "$q0-cccc_7.prefab"; touch -d '-2 minutes' "$q0-cccc_7.prefab"; echo failed > "$t/end"; touch -d '-1 minute' "$t/end"; echo ato > "$q0-dddd_8.prefab"
  (cd "$O" && find Packages/nadena.dev.ndmf Assets/prefab-id-v1_avtr_0000-aaaa* Assets/prefab-id-v1_avtr_0000-dddd* -type f | sort) > "$t/added.txt"; (cd "$O" && find Assets Packages ProjectSettings -type f -printf '%H/%P\t%s\t%T@\n' | sort) > "$t/after.txt"; tar -C "$C/t" -cf "$S/out/x.tar" x; }
new sweep ok; ship; go; done_n 1; stop_pod; leftover; echo more >> "$q0-aaaa_012345.prefab.meta"; touch -d '-90 seconds' "$q0-aaaa_012345.prefab.meta"; go
ok "始め直すと、前に残した一時の物だけを外す。その後で変わった物（時刻が古いままでも）・前からあった物・こちらの Unity が終わった後にできた物は残す" 'until_ "grep -q 一時の物を外しました $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ ! -e "$q0-aaaa_012345.prefab" ] && [ -e "$q0-aaaa_012345.prefab.meta" ] && [ "$(cat "$q0-cccc_7.prefab" "$q0-dddd_8.prefab" | xargs)" = "mae ato" ] && grep -q "外しました（5 個）" "$C/log" && until_ "[ ! -e $S/.sweep ]"'; off
new sweepopen ok; ship; go; done_n 1; stop_pod; leftover; was="$(eval "$had")"; touch "$C/opensweep"; go
ok "外している間に本人が Unity を開いたら、1つも外さずに元へ戻す（中身も時刻も同じ）" 'until_ "grep -q 元のまま残します $C/log" && until_ "[ ! -e $S/.sweep ]" && [ "$(eval "$had")" = "$was" ] && [ "$(wc -l <<< "$was")" = 8 ] && ! grep -q 一時の物を外しました "$C/log"'
kill "$(cat "$C/owner")"; plan '9 build'; ok "本人が閉じた後、次の依頼を流す時に外す" 'until_ "grep -q 一時の物を外しました（6 $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ "$(ls "$O/Assets" | grep -c ^prefab-id-)" = 2 ]'; off
new sweepclash ok; ship; go; done_n 1; stop_pod; leftover; echo "$q0-aaaa_012345.prefab" > "$C/opensweep"; go
ok "戻す場所に、本人の側の新しい物ができていたら、それを残し、外した物は控えに置く" 'until_ "grep -q 控えに残します $C/log" && [ "$(cat "$q0-aaaa_012345.prefab")" = owner ] && [ "$(cat "$H"/backup.kept/*-temp/Assets/*.prefab)" = temp ] && [ -e "$q0-aaaa_012345.prefab.meta" ] && [ -e "$g/__Generated.meta" ] && [ -e "$g/__Generated/a (Clone)/_assets/assets 1.asset" ] && ! grep -q 一時の物を外しました "$C/log"'; kill "$(cat "$C/owner")"; off
for m in open clash; do new "sweepcut$m" ok; ship; go; done_n 1; stop_pod; leftover; was="$(eval "$had")"; touch "$C/cutsweep"; go; until_ '[ -e "$C/cut" ]'; now="$(eval "$had")"; stop_pod; open_owner; [ $m = open ] || while IFS= read -r f; do [ -e "$f" ] || { echo owner > "$f"; break; }; done < <(cut -d' ' -f1-2 <<< "$was" | sed 's/ [0-9]*$//'); go
if [ $m = open ]; then ok "外している途中で Pod が落ちたら、次に始まった時に、移した物を元へ戻す（その間に本人が Unity を開いていても。中身も時刻も同じ）" '[ "$(wc -l <<< "$now")" = 6 ] && until_ "grep -q 元へ戻します $C/log" && until_ "state yield" && [ ! -e "$S/.sweep" ] && [ "$(eval "$had")" = "$was" ] && ! grep -q 一時の物を外しました "$C/log"'
  kill $owner; plan '9 build'; ok "本人が閉じた後、次の依頼を流す時に、改めて外す" 'until_ "grep -q 一時の物を外しました（6 $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ "$(ls "$O/Assets" | grep -c ^prefab-id-)" = 2 ]'
else ok "落ちている間に、同じ場所へ本人の側の新しい物ができていたら、それを残し、移した物は控えに置く" 'until_ "grep -q 控えに残します $C/log" && until_ "state yield" && [ ! -e "$S/.sweep" ] && [ "$(cat "$f")" = owner ] && [ "$(cat "$H"/backup.kept/*-temp/"${f#"$O/"}")" = temp ] && [ "$(find "$H"/backup.kept/*-temp -type f | wc -l)" = 1 ] && [ "$(eval "$had" | wc -l)" = 8 ]'; kill $owner; fi; off; done
}
s_lost() {
new lost ok cut2; ship; go; done_n 1; k=$(kept shifuku); plan '2 update'; done_n 2; ok "2体目の途中で切れたら、1体目は済み、2体目は場面に入った ID を消さない、3体目は検査した時のまま" '[ -e "$N/p-henshin-1/result" ] && grep -q "saved seifuku" "$(sc seifuku)" && [ -e "$N/p-seifuku-1/sending" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ ! -e "$N/p-shifuku-1/sending" ] && [ "$(kept shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && [ "$(jq -r .unsure "$S/out/status.json")" = seifuku ]'
ok "その時の結果の行は「要確認」で、成否が分からない2体目だけを書く（記録にも、結果の中の end にも）" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: 要確認 Unity が途中で終わった"*"体がある: $(title seifuku)。印は残した"* ]] && [[ "$l" != *変身後* ]] && [[ "$l" != *私服* ]] && [ "$(res 2 update/end)" = "${l#*: }" ]'
h=$(kept henshin); echo unknown > "$C/verify"; plan '3 update'; ok "その次は、2体目を読むだけ。分からなければ印を残し、3体目も送らない" 'done_n 3 && [ "$(calls)" = "$B3 $U3 verify:seifuku" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ ! -e "$N/p-shifuku-1/sending" ]'
plan '4 update'; ok "分からない間は、何度頼まれても読むだけ" 'done_n 4 && [ "$(calls)" = "$B3 $U3 verify:seifuku verify:seifuku" ] && [ ! -e "$N/p-shifuku-1/sending" ]'
echo absent > "$C/verify"; plan '5 update'; done_n 5; ok "前のままと分かったら、2体目の場面を検査した時の中身へ戻す。1体目は変わらない" '[ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && ! grep -q saved "$(sc seifuku)" && [ "$(kept henshin)" = "$h" ]'; echo ok > "$C/update"; plan '6 update'; ok "分かった後だけ、残りの3体目を送る" 'done_n 6 && [ "$(tail -n1 "$C/calls")" = "update:shifuku gpu" ] && grep -qx "saved shifuku" "$(sc shifuku)"'; off
}
s_died() {
new died ok crash; ship; go; done_n 1; plan '2 update'; done_n 2; ok "番を待つ間に Unity が落ちた: まだ何も送っていないので「要確認」とは書かない。前からあったファイルは戻す" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: Unity が途中で終わった"* ]] && [[ "$l" != *要確認* ]] && [ "$(jq -r .unsure "$S/out/status.json")" = "" ] && [ "$(plain)" = "$was" ] && no_tool'
echo ok > "$C/update"; plan '3 update'; ok "次に頼むと、同じ体から送る" 'done_n 3 && [ "$(calls)" = "$B3 $U3 $U3" ] && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'; off
}
s_lostok() {
new lostok ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; plan '3 update'; ok "2体目が届いていたと分かったら、場面の ID はそのまま残す" 'done_n 3 && [ "$(calls)" = "$B3 $U3 verify:seifuku" ] && [ "$(cut -f1 "$N/p-seifuku-1/result")" = ok ] && grep -q "saved seifuku" "$(sc seifuku)"'; off
new lostmine ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo owner >> "$(sc seifuku)"; echo absent > "$C/verify"; plan '3 update'; ok "読み直しの前に本人が場面に手を入れていたら、前のままと分かっても戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && grep -qx owner "$(sc seifuku)"'; off
}
s_lostpod() {
new lostpod ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; go; ok "1体目を送っている間に Pod が落ちたら、次は読むだけで、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3 $U3 verify:henshin" ] && [ -e "$N/p-henshin-1/result" ] && [ ! -e "$N/p-seifuku-1/sending" ]'; echo ok > "$C/update"; plan '3 update'; ok "成否が分かった後に頼めば、残りの着を送る" 'done_n 3 && [ "$(tail -n1 "$C/calls")" = "update:seifuku,shifuku gpu" ]'; off
}
s_lostoff() {
new lostoff ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; off; ok "成否が分からないまま許可が消えたら、送った印を残し、分からない着は外さない" '[ -e "$N/p-seifuku-1/sending" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ -e "$N/p-henshin-1/result" ] && grep -q "saved seifuku" "$(sc seifuku)" && none shifuku && [ "$(plain)" = "$was" ]'
cp "$C/plans.json" "$C/plans1.json"; sed -n 3p <<< "$sets" > "$C/sets.tsv"; plans "$C/plans.json" 2; permit lostoff-2; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; ok "次の許可の計画に、その体が無ければ、どの体も送らない" 'done_n 2 && [ "$(calls)" = "$B3 $U3 build:shifuku" ] && grep -q "どの着も送りません: p-seifuku-1" "$C/log"'; off
head -n 3 <<< "$sets" > "$C/sets.tsv"; cp "$C/plans1.json" "$C/plans.json"; echo ok > "$C/update"; permit lostoff-3; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; ok "同じ計画の許可を出し直せば、読むだけで確かめられる" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "verify:seifuku gpu" ] && [ -e "$N/p-seifuku-1/result" ] && [ ! -e "$N/p-shifuku-1/sending" ]'; off
}
s_verifyoff() {
new verifyoff ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo wait > "$C/verify"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; nashi; ok "読むだけの段の途中で許可が消えたら、待たずに閉じて片付ける。送った印は残る" 'until_ gone && [ -e "$N/p-seifuku-1/sending" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ "$(plain)" = "$was" ]'; halt
}
s_queue() {
new queue ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; plan '2 update'; touch "$C/go.build"; ok "組み立ての途中で更新の段を頼まれたら、残りの着を組み立ててから送る" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(cat "$S/last")" = 2 ] && [ -s "$S/out/1-shifuku.tar" ]'; off
}
s_waiting() {
new waiting ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
nashi; ok "1体目を送っている間に許可が消えても、その体が終わるまで閉じない" 'until_ "[ -e $S/res/2/update/stop ]" && sleep 1.5 && [ ! -e "$N/p-henshin-1/result" ] && [ -e "$S/kyoka.json" ]'; touch "$C/go.update"; ok "その体が終わったら、次の体を始めずに片付ける" 'until_ gone && [ "$(calls)" = "$B3 $U3" ] && grep -qx "saved henshin" "$(sc henshin)" && none seifuku shifuku'; halt
}
s_gate() {
local BOOT=2; new gateoff ok gate; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "本人が押すのを待つ間は、期限の前なら待ち続ける" 'until_ "grep -q 本人の操作待ち $C/log" && sleep 3 && kill -0 $pid && state update'; ok "待つ間に、案内の窓と SDK の窓の写しを受け口で見られる" '[ "$(cat "$S/out/gate.png")" = mado ] && [ "$(cat "$S/out/gate.png.sdk.png")" = sdk ]'; nashi; ok "その間に許可が消えたら、何も送らずに閉じて、始める前と同じに戻す" 'until_ gone && clean'; halt
new gatepod ok gate; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; echo ok > "$C/update"; go; ok "待つ間に Pod が落ちたら、何も送っていないので、最初からやり直す" 'done_n 2 && [ "$(calls)" = "$B3 $U3 $U3" ] && [ "$(plain)" = "$was" ] && [ "$(grep -c saved "$(sc henshin)")" = 1 ]'; off
}
s_hang() {
local BOOT=2; new hang ok hang; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "更新の道具が動き始めなければ、決めた時間で閉じて元に戻す" 'done_n 2 && grep -q 動き始めない "$C/log" && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'; off
}
s_frozen() { # Unity が固まった（道具の中の時計も止まるので、外から見る）
local HANG=3; new frozen ok frozen; ship; go; done_n 1; plan '2 update'; ok "送信の途中で Unity が固まったら、決めた時間で止める。送信中の印は残し、ほかは元に戻す" 'done_n 2 && grep -q "update: Unity が固まっている" "$C/log" && [ -e "$N/p-henshin-1/sending" ] && [ ! -e "$N/p-henshin-1/result" ] && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ] && [ "$(plain)" = "$was" ] && no_tool'
echo frozen > "$C/verify"; plan '3 update'; ok "読むだけの段で固まっても、同じように止める。印は残る" 'done_n 3 && grep -q "verify: Unity が固まっている" "$C/log" && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ] && [ "$(plain)" = "$was" ] && no_tool'
ok "どちらの結果の行も「要確認」で、成否が分からない体を書く" '[ "$(grep -cE "(update|verify) の結果（.*）: 要確認 Unity が途中で終わった.*体がある: $(title henshin)。印は残した" "$C/log")" = 2 ]'
echo absent > "$C/verify"; plan '4 update'; ok "次も読むだけで、もう送らない" 'done_n 4 && [ "$(calls)" = "$B3 $U3 verify:henshin verify:henshin" ] && [ "$(cut -f1 "$N/p-henshin-1/result")" = unchanged ]'; off
}
s_alive() {
local HANG=4; new alive ok alive; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "画面のコマが動いている間は、決めた時間を過ぎて本人を待っても、止めない" 'sleep 7 && kill -0 $pid && state update && ! grep -q 固まっている "$C/log"'; touch "$C/go.update"; ok "その後に本人が押した分の結果を受け取る" 'done_n 2 && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'; off
}
s_plans() { # 計画（更新先の ID が入る）は、一式と同じく sha256 と中身を照合する
new plans ok; put "$C/kit.tgz" kit.tgz; go; ok "一式だけでは始めない" 'until_ "grep -q 一式を受け取りました $C/log" && until_ "state kit" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo '{}' > "$C/x"; put "$C/x" plans.json; ok "sha256 が違う計画は使わない" 'until_ "grep -q 届いた計画の中身が違う $C/log" && [ ! -s "$C/calls" ]'; put "$C/plans.json" plans.json; ok "正しい計画が届いたら始める" 'done_n 1 && [ "$(calls)" = "$B3" ] && grep -q "計画を受け取りました（3体）" "$C/log"'; off
local e n=0; for e in '.plans[1].folder = "Assets/HitohakoSeifuku"' '.plans[1].scene = "Assets/Scenes/HitohakoSeifuku.unity"' '.plans[0].names[1] = "ひとはこ 別の名前"' '.plans[2].state = "/tmp/x"' '.plans[1].id = .plans[0].id' '.plans[1].planId = .plans[0].planId' '.plans[1].series = .plans[0].series' '.plans |= .[:2]' '.plans |= [.[1], .[0], .[2]]' '.plans[0].id = "avtr_1"' '.plans[0].planId = "../x"' '.plans[0].checker = "X.Check"' '.plans[0].name = "別の今の名前"'; do
n=$((n + 1)); new "badplan$n" ok; jq "$e" "$C/plans.json" > "$C/y" && mv "$C/y" "$C/plans.json"; permit "badplan$n-1"; ship; go; ok "着の一覧と合わない計画は使わない: $e" 'until_ "grep -q 着の一覧と合わない $C/log" && until_ "state kit" && [ ! -s "$C/calls" ]'; off; done
}

# ---- 本人が先（本人の Unity 役が、ほかの場面からも見えるので、1つずつ流す）
s_owner() {
new owner ok; open_owner; ship; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo wait > "$C/build.henshin"; kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && until_ "[ -e $C/waiting.build ]" && [ "$(calls)" = "$B3" ]'; touch "$C/go.build"; done_n 1
open_owner; until_ 'state yield'; plan '2 update'; ok "本人の Unity が開いている間は、頼まれても送らない" 'sleep 1; [ "$(calls)" = "$B3" ]'; kill $owner; ok "閉じたら送る。本人の Unity が開いた後なので、控えはまるごと取り直す" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(fulls)" = 2 ]'
open_owner; until_ 'state yield'; nashi; ok "片付ける時、本人の Unity は動いたまま" 'until_ gone && kill -0 $owner'; halt; kill $owner
}
s_ownerleft() { # 途中の着が残っていて、本人の Unity が開いている
new ownerleft ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; open_owner; nashi; go; ok "途中の着を外せない間（本人の Unity が開いている）は、片付けを終わりにしない" 'until_ "[ -e $H/used/$ID ]" && until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/kyoka.json" ] && [ ! -e "$O/Assets/HitohakoUpdate" ]'; kill $owner; ok "閉じたら、途中の着を外して休む" 'until_ gone && none henshin seifuku shifuku && no_tool'; halt
}
s_edge() {
new edge ok; touch "$C/openowner"; ship; go; ok "見た後、始める直前に本人が開いたら、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/last" 2>/dev/null)" ]'; kill "$(cat "$C/owner")"; ok "閉じたら、まとめて組み立てる" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off
}
s_during() {
local m; for m in open save; do new "during$m" ok; r=$(rest); f="$O/Assets/a b.png"; [ $m = save ] && echo "$f" > "$C/opencp" || echo > "$C/opencp"; ship; go; ok "始める前の控えを取る間に本人が開いたら（$m）、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/last" 2>/dev/null)" ] && no_tool'
echo owner > "$f"; kill "$(cat "$C/owner")"; ok "閉じたら、まとめて組み立てる。本人が保存した直しは消えない（$m）" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(cat "$f")" = owner ] && [ "$(rest)" = "$r" ]'; off; done
}
s_busy() {
new busybuild ok; r=$(rest); echo busy > "$C/build.henshin"; ship; go; ok "本人に先に開かれて、こちらが開けなかったら、本人が保存した直しを控えで消さない。道具と置いた着は外して待つ。外した物は消さずに残す" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && none henshin seifuku shifuku && [ "$(calls)" = "$B3" ] && [ "$(cat "$H/backup.kept/"*-seifuku/$(D seifuku)/Hitohako.fbx "$H/backup.kept/"*-seifuku/$(D seifuku).meta | xargs)" = "fbx seifuku guid seifuku" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、まとめて組み立て直す（まだ始まっていなかったので、まとめて開いた1回には数えない）" 'done_n 1 && [ "$(calls)" = "$B3 $B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
new busyup ok busy; r=$(rest); ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "更新の段で本人に先に開かれたら、「もう開いています」の窓のまま待たず、閉じて譲る。直しは消えない" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && [ "$(kept henshin seifuku shifuku)" = "$k" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、更新の段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 $U3 $U3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_brief() { # こちらが閉じている間に本人の方も閉じると、その後に見ても、先に開かれていた事が分からない
local QUIET=4; new briefbuild ok; r=$(rest); echo brief > "$C/build.henshin"; ship; go; ok "本人が先に開いて、すぐ閉じた時も、閉じて決めた時間がたつまでは始めない" 'until_ "state yield" && ! pgrep -f "^/opt/unity/Editor/Unity" >/dev/null && sleep 1.5 && state yield && [ "$(calls)" = "$B3" ]'
ok "本人が先に開いて直しを保存し、こちらが閉じている間に閉じても、直しを控えで消さない" 'done_n 1 && [ "$(calls)" = "$B3 $B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
new briefup ok brief; r=$(rest); ship; go; done_n 1; plan '2 update'; ok "更新の段でも同じ。直しを消さずに、更新の段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 $U3 $U3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
}
s_after() { # 同じプロジェクトは2つの Unity で開けないので、こちらの Unity が動いている間は、本人は保存できない。閉じた後なら保存できる
new after dirty; r=$(rest); echo "$O/Assets/a b.png" > "$C/after"; ship; go; ok "こちらの Unity が閉じた直後に本人が保存した物は、控えで戻さない（ほかの物は戻す）" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && [ "$(res 1 build/owner.txt)" = "Assets/a b.png" ] && ! res 1 build/restored.txt | grep -q "a b.png" && res 1 build/restored.txt | grep -qx Assets/csc.rsp && no_tool && [ "$(cat "$H/backup.kept/"*-owner/"Assets/a b.png" | head -n1)" = png ]'
rm "${C:?}/after"; plan '2 update'; ok "次の段の後も、本人が保存した物はそのまま" 'done_n 2 && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_afterfail() {
new afterfail ok; echo fail > "$C/build.seifuku"; echo "$O/Assets/$(D seifuku)/mine.mat" > "$C/after"; ship; go; ok "組み立てが通らずに外す着に、本人が手を入れていたら、消さずに移す" 'done_n 1 && none seifuku && [ "$(cat "$H/backup.kept/"*-seifuku/$(D seifuku)/mine.mat | head -n1)" = owner ] && no_tool'; off
new afterok ok; echo "$O/Assets/$(D seifuku)/mine.mat" > "$C/after"; ship; go; ok "組み立ては通っても、閉じた直後に手が入った着は、検査が済んだ事にしない" 'done_n 1 && none seifuku && [ ! -e "$M/seifuku/built" ] && [ "$(cat "$H/backup.kept/"*-seifuku/$(D seifuku)/mine.mat | head -n1)" = owner ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ]'; off
}
s_afterlost() {
local f; new afterlost ok cut2; ship; go; done_n 1; f=$(sc seifuku); echo "$f" > "$C/after"; plan '2 update'; done_n 2; rm "${C:?}/after"; echo absent > "$C/verify"; plan '3 update'; ok "成否が分からないまま閉じた直後に、本人が直した場面は、前のままと分かっても戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && [ "$(cat "$f")" = owner ]'; off
new afterverify ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; f=$(sc seifuku); echo "$f" > "$C/after"; echo absent > "$C/verify"; plan '3 update'; ok "読むだけの段が閉じた直後に直した場面も、戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && [ "$(cat "$f")" = owner ]'; off
}
s_afterstuck() {
new afterstuck dirty; r=$(rest); touch "$C/failcp"; ship; go; done_n 1; rm "${C:?}/failcp"; echo owner > "$O/Assets/a b.png"; plan '2 build'; ok "控えから戻せなかった後に、見ていない間に本人が直した物も、次の回で戻さない（ほかの物は戻す）" 'done_n 2 && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ]'; off
}
s_worker() {
new worker ok; echo worker > "$C/build.henshin"; echo ghost > "$C/build.seifuku"; ship; go; ok "こちらの Unity が起こした手伝いのプロセスは、印が無くても、一瞬だけ離れて残っても、本人の Unity と取り違えない" 'done_n 1 && [ "$(calls)" = "$B3" ] && ! grep -q 先に開いた "$C/log"'; off
}
s_stuck() {
new stuck dirty; touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある時は、控えを残す）" '[ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log"'; rm "${C:?}/failcp"
open_owner; until_ 'state yield'; echo owner > "$O/Assets/a b.png"; kill $owner; plan '2 build'; ok "その後に本人が直した物は、次の回でも控えで消さない。控えは残す" 'done_n 2 && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$H/backup.kept/"*"/Assets/a b.png" | head -n1)" = png ]'; off; ok "回が終わっても、その控えは残す。回の置き場は、結果だけになる" '[ -d "$H/backup.kept" ] && gone'
}
s_stucklost() {
new stucklost ok lostdirty; ship; go; done_n 1; touch "$C/failcp"; plan '2 update'; done_n 2; ok "送っている間に Unity が落ち、前からあったファイルも控えから戻せなかった: それでも結果の行に「要確認」と、どの体かを書く。控えは残す" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: 要確認 Unity が途中で終わった"*"体がある: $(title henshin)。印は残した"* ]] && grep -q 戻せないファイル "$C/log" && [ -e "$S/backup.ok" ] && [ -e "$N/p-henshin-1/sending" ] && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ]'
rm "${C:?}/failcp"; plan '3 update'; ok "控えから戻せるようになった次の回は、1体目を読むだけ" 'done_n 3 && [ "$(calls)" = "$B3 $U3 verify:henshin" ]'; off
}
s_cutowner() {
new cutowner ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "途中で切れた後に本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/HitohakoUpdate" ] && [ "$(cat "$H/backup.kept/"*"/Assets/a b.png")" = png ] && [ "$(calls)" = "$B3" ]'
ok "残す控えは、本物と違う物（こちらが変えた・消した物と、本人が直した物）だけ。まるごとは残さない" '[ "$(cd "$H"/backup.kept/*/ && find . -type f | sort | sed "s|^./||" | xargs -d "\n" printf "%s,")" = "Assets/Hitohako21/Hitohako.prefab,Assets/HitohakoHenshin2/Hitohako.prefab,Assets/HitohakoSeifuku9/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako21.unity,Assets/Scenes/HitohakoHenshin2.unity,Assets/Scenes/HitohakoSeifuku9.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'; kill $owner; off
}
s_settleopen() { # 「前のまま」と分かって、戻す前に切れ、起き上がった時には本人の Unity が開いている
local k; new settleopen ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; k=$(kept seifuku); echo absentwait > "$C/verify"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; stop_pod; open_owner; nashi; go; ok "本人の Unity が開いている間は、「前のまま」の着の場面にも触らず、片付けを終わりにしない" 'until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ "$(kept seifuku)" = "$k" ] && [ -e "$S/kyoka.json" ]'; kill $owner; ok "…閉じたら、戻して外して休む" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)"'; halt
N6=2 new settlelast ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo absentwait > "$C/verify"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; stop_pod; open_owner; nashi; go; ok "…残っているのが「前のまま」の着だけでも、片付けを終わりにしない" 'until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/kyoka.json" ]'; kill $owner; ok "…閉じたら、その着を外して休む" 'until_ gone && none seifuku && grep -qx "saved henshin" "$(sc henshin)"'; halt
new settleafter ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; k=$(kept seifuku); touch "$C/openafter"; echo absent > "$C/verify"; plan '3 update'; ok "読むだけの段が閉じた直後に本人が開いても、「前のまま」の着の場面に触らない" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && [ "$(kept seifuku)" = "$k" ]'; kill "$(cat "$C/owner")"; plan '4 owari'; ok "…閉じたら、回の終わりに、戻して外す" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)"'; halt
}
s_names() { # 名前が UTF-8 でないファイル（古い zip から開いた素材など）
new names dirty; echo sjis > "$O/Assets/$(printf '\203e\203N.png')"; was=$(plain); ship; go; done_n 1; plan '2 update'; ok "UTF-8 でない名前のファイルがあっても、いつもどおり流れて、そのファイルも変わらない" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(fulls)" = 1 ] && [ "$(plain)" = "$was" ]'; off
}
s_tryfile() { # やり直しの番号の控え（try）が、空のまま残った（書く途中で落ちた・空きが無かった）
new tryfile ok; ship; go; done_n 1; stop_pod; : > "$S/try"; go; plan '2 update'; ok "番号の控えが空でも、いまの台本に替えて続ける" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(cat "$S/try")" = 1 ]'
stop_pod; : > "$S/try"; nashi; go; ok "番号の控えが空でも、回を終えられる" 'until_ gone'; halt
}
s_lastfile() { # 流し終わった依頼の番号の控え（last）が、空のまま残った
new lastfile ok; ship; go; done_n 1; stop_pod; : > "$S/last"; go; plan '2 update'; ok "流し終わった番号の控えが空でも、次の依頼を受ける。もう検査した着は、開き直さない" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ]'; off
}
s_cutadopt() {
new cutadopt ok; touch "$C/cutsum"; ship; go; until_ '[ -e "$C/cut" ]'; stop_pod; rm "${C:?}/cut"; go; ok "検査に通った着の控えを書く途中で Pod が落ちても、その着は組み立て直して、全部そろう" 'done_n 1 && [[ "$(calls)" == "$B3 build:"* ]] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ]'
plan '2 update'; ok "…その後は、いつもどおり送れる" 'done_n 2 && [ -e "$N/p-shifuku-1/result" ]'; off
}
s_cutback() { # 3節の5: 戻す時は、書きかけの物を本物の場所に残さない
new cutback dirty; touch "$C/cutcp"; ship; go; until_ '[ -e "$C/cut" ]'; stop_pod; rm "${C:?}/cut"; go; ok "控えから戻している途中で Pod が落ちても、次に全部戻る。書きかけの物を、本人が直した物と取り違えない" 'done_n 1 && [ "$(plain)" = "$was" ] && [ ! -e "$H/backup.kept" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ]'; off
new failkept dirty; echo "$O/Assets/a b.png" > "$C/after"; touch "$C/failkept"; ship; go; done_n 1; rm "${C:?}/after"; ok "本人が直した物の、始める前の中身を残せない間は、もとの控えを捨てない" '[ -e "$S/backup.ok" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$S/backup/Assets/a b.png")" = png ]'
rm "${C:?}/failkept"; plan '2 build'; ok "残せるようになったら、次の依頼の前に残す。本人の直しは消えない" 'done_n 2 && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$H/backup.kept/"*-owner/"Assets/a b.png")" = png ] && [ "$(calls)" = "$B3 $B3" ]'; off
}
s_settle() { # 2節の条件4: 送信が成立していなかった（前のまま）着は、場面を検査した時の中身へ戻し、送らなかった着と同じに外す
local k; new settle ok cut2; ship; go; done_n 1; k=$(kept seifuku); plan '2 update'; done_n 2; echo absentwait > "$C/verify"; echo later > "$C/update"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; stop_pod; go; ok "「前のまま」と分かった後、場面を戻す前に Pod が落ちても、次に、検査した時の中身へ戻す" 'done_n 3 && [ "$(kept seifuku)" = "$k" ] && [ "$(calls)" = "$B3 $U3 verify:seifuku update:shifuku" ]'
plan '4 owari'; ok "…回の終わりに、送らなかった着と同じに外れる。送った着は残る" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)" && [ "$(plain)" = "$was" ]'; halt
new settlemine ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo owner >> "$(sc seifuku)"; echo absentwait > "$C/verify"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; stop_pod; nashi; go; ok "…読み直しの前に本人が場面に手を入れていたら、戻さず、外さない" 'until_ gone && grep -qx owner "$(sc seifuku)" && grep -qx "saved seifuku" "$(sc seifuku)" && none shifuku'; halt
}
s_lostnext() { # 2節の条件4: 成否が分からないまま終わった回の着を、後の回が確かめる
local k; new lostnext ok cut2; ship; go; done_n 1; k=$(kept seifuku); plan '2 update'; done_n 2; off; permit lostnext-2; echo unknown > "$C/verify"; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; done_n 2; ok "（次の回でも、まだ分からない）" '[ "$(tail -n1 "$C/calls")" = "verify:seifuku gpu" ] && [ "$(jq -r .unsure "$S/out/status.json")" = seifuku ]'; off
permit lostnext-3; echo absent > "$C/verify"; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; ok "成否が分からないまま終わった回の着でも、後の回が「前のまま」と確かめたら、場面を、検査した時の中身へ戻す" 'done_n 2 && [ "$(kept seifuku)" = "$k" ]'
plan '3 owari'; ok "…回の終わりに、送らなかった着と同じに外れる。送った着は残る" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)" && [ "$(plain)" = "$was" ]'; halt
sed -n 2p <<< "$sets" > "$C/sets.tsv"; plans "$C/plans.json" 2; echo ok > "$C/update"; permit lostnext-4; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; ok "…次の計画で、同じ場所に組み立てて送れる" 'done_n 2 && [ "$(tail -n2 "$C/calls" | cut -d" " -f1 | xargs)" = "build:seifuku update:seifuku" ] && grep -qx "saved seifuku" "$(sc seifuku)"'; off
new lostnextmine ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; off; echo owner >> "$(sc seifuku)"; permit lostnextmine-2; echo absent > "$C/verify"; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; done_n 2; plan '3 owari'; ok "回と回の間に本人が場面に手を入れていたら、後の回が「前のまま」と確かめても、戻さず、外さない" 'until_ gone && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && grep -qx owner "$(sc seifuku)" && grep -qx "saved seifuku" "$(sc seifuku)"'; halt
}
s_owaritar() { # 2節「終わった後」: 台帳を締めるための結果は、どう終わっても、回の終わりに渡す
new owaritar ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; echo $'ok\tp-henshin-1\tid\tname\ttext' > "$N/p-henshin-1/result"; stop_pod; alter '.until = (now - 1 | todate)'; go; ok "1体を送り終えた所で Pod が落ち、そのまま期限が来ても、計画ごとの結果と計画を渡す" 'until_ gone && [ "$(res owari send/p-henshin-1/result | cut -f1,2)" = "ok	p-henshin-1" ] && [ "$(res owari plans.json | sha256sum)" = "$(sha256sum < "$C/plans.json")" ] && jq -e ".results | index(\"owari.tar\")" "$S/out/status.json" > /dev/null'; halt
new owarinone ok; go; until_ 'state kit'; nashi; ok "一式も計画も届かないまま終わった回でも、渡す物はある（送っていない、と分かる）" 'until_ gone && tar tf "$S/out/owari.tar" | grep -q . && ! tar tf "$S/out/owari.tar" | grep -q result'; halt
new owarifail ok one; ship; go; done_n 1; plan '2 update'; done_n 2; touch "$C/failtar"; plan '3 owari'; ok "結果を渡せない間は、回を終わりにしない" 'until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/kyoka.json" ] && ! grep -q 片付けました "$C/log"'; rm "${C:?}/failtar"; ok "渡せるようになったら、終わる" 'until_ gone && [ "$(res owari send/p-henshin-1/result | cut -f1)" = ok ]'; halt
new owariplan ok one; ship; go; done_n 1; plan '2 update'; done_n 2; stop_pod; mv "$S/plans.json" "$C/p.json"; echo '{' > "$S/plans.json"; nashi; go; ok "計画を読めない間も、終わりにしない（送った体を、送っていないと書かない）" 'until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/kyoka.json" ] && ! grep -q 片付けました "$C/log"'; mv "$C/p.json" "$S/plans.json"; ok "読めるようになったら、終わる" 'until_ gone && [ "$(jq -r .updated "$S/out/status.json")" = henshin=ok ]'; halt
}
s_nolist() { # 3節の5: いまのファイルの一覧を作れない（空きが無い）時は、「何も変わっていない」とみなさない
new nolist wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; mkdir -p "$S/recovered/after.txt"; echo ok > "$C/build"; go; ok "いまのファイルの一覧を作れない間は、始める前と同じとみなさず、控えを残す" 'done_n 1 && [ -e "$S/backup.ok" ] && [ "$(cat "$S/backup/Assets/a b.png")" = png ] && ! grep -q 始める前と同じです "$C/log"'
rmdir "$S/recovered/after.txt"; plan '2 build'; ok "…作れるようになったら、控えから戻して、組み立てられる" 'done_n 2 && [ "$(plain)" = "$was" ] && [ "$(calls)" = "$B3 $B3" ]'; off
}
s_power() { # 3節の5: 電源が切れると、書いたばかりの物が欠けて残る事がある（Pod が落ちるだけなら残る）
local b k; no_tool0() { ! ls -d "$O/Assets/HitohakoUpdate"* > /dev/null 2>&1; }; for b in "Assets/csc.rsp" list; do
  new power${b##*.} wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo ok > "$C/build"
  if [ $b = list ]; then cp -p "$S/backup.txt" "$C/moto"; : > "$S/backup.txt"; else cp -p "$S/backup/$b" "$C/moto"; : > "$S/backup/$b"; fi
  k=$(plain | grep -v HitohakoUpdate); go; ok "控えが欠けて残っていたら（$b）、そこからは戻さず、前からあったファイルにも控えにも触らずに止まる" 'done_n 1 && no_tool0 && [ "$(plain)" = "$k" ] && [ -e "$S/backup.ok" ] && [ "$(calls)" = "$B3" ]'
  if [ $b = list ]; then cp -p "$C/moto" "$S/backup.txt"; else cp -p "$C/moto" "$S/backup/$b"; fi; plan '2 build'; ok "…控えがそろえば、戻して、組み立てられる" 'done_n 2 && [ "$(plain)" = "$was" ] && [ "$(calls)" = "$B3 $B3" ]'; off
done
new powersync dirty; echo 0 > "$C/synced"; ship; go; done_n 1; plan '2 update'; done_n 2; plan '3 owari'; ok "横に書いてから名前を付け替える物（台本の写し・印・計画・戻したファイル・結果）は、どれも、付け替える前に書き終えてある" 'until_ gone && [ "$(sed "s|.*[./]||" "$C/renamed" | sort -u | xargs)" = "back code new plans result" ] && [ ! -s "$C/nosync" ]'
ok "一式と、検査した時の場面と表紙も、「済んだ」の印より前に書き終えてある" '[ "$(cut -f1 "$C/synced" | grep -c "/kit/hitohako/")" = "$(find "$C/k/hitohako" -type f | wc -l)" ] && [ "$(cut -f1 "$C/synced" | grep -cE "/mark/[a-z]+/(scene.unity|thumb.png)$")" = 6 ]'; halt
new powercode wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; : > "$S/code/kai.sh"; nashi; go; ok "台本の写しが空で残っていても、片付いたとみなさない。いまの台本に替えて、戻してから終わる" 'until_ gone && [ "$(plain)" = "$was" ] && none henshin seifuku shifuku && [ -e "$S/out/owari.tar" ]'; halt
}
s_nospace() { # 印を書けない（空きが無い）時
local b AGAIN=5; for b in cp tar; do new "full$b" ok; touch "$C/full$b"; ship; go; ok "届いた一式か計画を開けない間（空きが無い。$b）は、始めない。書きかけを残さず、その訳を様子に出し、間をあけてやり直す" 'until_ "grep -q やり直します $C/log" && sleep 1.5 && [ ! -s "$C/calls" ] && [ ! -e "$S/kit" ] && [ ! -e "$S/.plans" ] && [[ "$(jq -r .detail "$S/out/status.json")" == *空き* ]] && [ "$(wc -l < "$C/full$b")" -le 2 ]'; rm "${C:?}/full$b"; ok "…空きが戻れば、送り直さなくても、届いていた物で始める" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off; done
AGAIN=1; new packfull ok; touch "$C/failpack"; ship; go; ok "結果をまとめられない間（空きが無い）は、その依頼を流し終わった事にしない。訳を様子に出す" 'until_ "grep -q 結果をまとめられない $C/log" && sleep 1.5 && [ ! -s "$S/last" ] && [[ "$(jq -r .detail "$S/out/status.json")" == *空き* ]]'
rm "${C:?}/failpack"; ok "…空きが戻れば、組み立て直さずに、絵と記録を渡す" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(for i in henshin seifuku shifuku; do res 1 build/$i/shots/00_hyoushi.png; done | wc -l)" = 3 ] && [ -z "$(ls -A "$S/res")" ]'
touch "$C/failpack"; plan '2 update'; until_ '[ "$(grep -c 結果をまとめられない "$C/log")" = 2 ]'; rm "${C:?}/failpack"; ok "…送った後も同じ。送り直さずに、体ごとの結果を渡す" 'done_n 2 && [ "$(calls)" = "$B3 $U3" ] && [ "$(res 2 send/p-shifuku-1/result | cut -f1)" = ok ]'
touch "$C/failpack"; plan '3 update'; until_ '[ "$(grep -c 結果をまとめられない "$C/log")" = 3 ]'; nashi; ok "…待つ間に許可が終わったら、待つのをやめて、片付けに入る" 'until_ "grep -q 片付けが終わりません $C/log"'; rm "${C:?}/failpack"; ok "…送った結果は、回の終わりに渡す" 'until_ gone && [ "$(calls)" = "$B3 $U3" ] && [ "$(res owari send/p-henshin-1/result | cut -f1)" = ok ]'; halt
new nospace ok; mkdir -p "$S/stage.new"; ship; go; ok "段の印を書けない時は、開かない。道具も一式も残さない" 'done_n 1 && [ ! -s "$C/calls" ] && clean && grep -q 始めません "$C/log"'; rmdir "$S/stage.new"; plan '2 build'; ok "…書けるようになれば、組み立てられる" 'done_n 2 && [ "$(calls)" = "$B3" ]'; off
local TICK=1 a b; new spin ok; mkdir -p "$S/last.new"; ship; go; until_ 'grep -q もう組み立てて検査してあります "$C/log"'; a=$(grep -c もう組み立てて検査してあります "$C/log"); sleep 3; b=$(grep -c もう組み立てて検査してあります "$C/log"); ok "流し終わった番号を書けない間、同じ依頼を休みなく繰り返さない（3秒で $((b - a)) 行）" '[ $((b - a)) -le 12 ]'; rmdir "$S/last.new"; ok "…書けるようになれば、次へ進む" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off
}
s_moved() { # 3節の5・例20: 控えから戻せないまま、やり直しを待つ間に、本人がファイルを動かす・消す・持って来る
local f; new moved dirty; for f in ugoku kesu; do echo $f > "$O/Assets/$f.mat"; echo "guid $f" > "$O/Assets/$f.mat.meta"; touch -d '3 days ago' "$O/Assets/$f.mat"*; done; mkdir "$O/Assets/Seiri"; r=$(rest | grep -v -e ugoku.mat -e kesu.mat)
touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある）" '[ -e "$S/backup.ok" ] && [ "$(cat "$O/Assets/a b.png")" = broken ]'
mv "$O/Assets/ugoku.mat" "$O/Assets/ugoku.mat.meta" "$O/Assets/Seiri/"; rm "$O/Assets/kesu.mat" "$O/Assets/kesu.mat.meta"; echo owner > "$O/Assets/a b.png"; touch -d '2 days ago' "$O/Assets/a b.png"; rm "${C:?}/failcp"; plan '2 build'
ok "本人が消した物を元に戻さず、動かした物を2か所にしない。こちらの Unity が変えた、ほかの物は戻す" 'done_n 2 && [ "$(cd "$O/Assets" && find . -name "*.mat*" | sort | xargs)" = "./Seiri/ugoku.mat ./Seiri/ugoku.mat.meta" ] && [ "$(rest | grep -v -e ugoku.mat -e kesu.mat)" = "$r" ]'
ok "本人が古い日付の物を持って来て置き換えても、それを消さない。始める前の中身は残す" '[ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$H/backup.kept/"*-owner/"Assets/a b.png")" = png ]'; ok "こちらの Unity が触っていなかった物は、控えに残さない（消して空けた分を、また使わない）" '[ "$(find "$H/backup.kept" -type f | wc -l)" = 1 ]'; off
new movedin ok early; echo ugoku > "$O/Assets/ugoku.mat"; touch -d '3 days ago' "$O/Assets/ugoku.mat"; ship; go; done_n 1; touch "$C/failcp"; plan '2 update'; done_n 2; mv "$O/Assets/ugoku.mat" "$O/Assets/$(D henshin)/"; rm "${C:?}/failcp"; echo later > "$C/update"; plan '3 update'; ok "本人が、組み立てた着のフォルダへ入れた物も消さない。こちらの Unity が増やした物は外す" 'done_n 3 && [ -e "$O/Assets/$(D henshin)/ugoku.mat" ] && ! ls "$O/Assets/"Hitohako*/dry.mat > /dev/null 2>&1'
plan '4 owari'; ok "…その着は、本人の手が入った着として残す。ほかの着は外す" 'until_ gone && [ -e "$O/Assets/$(D henshin)/ugoku.mat" ] && none seifuku shifuku'; halt
}

s_soon() { # 3節の5・例21: Pod ごと落ちて起き上がった後、片付けより先に、本人が直して保存した
local m; for m in kataduke ''; do new soon$m wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; sleep 1.1; POD=$EPOCHSECONDS; sleep 1.1; echo owner > "$O/Assets/a b.png"; echo owner > "$O/Assets/Scenes/SampleScene.unity"; echo ok > "$C/build"; go $m
  if [ -n "$m" ]; then until_ '! kill -0 $pid 2>/dev/null'; else done_n 1; fi; ok "起き上がってすぐに本人が直した物は、片付けで消さない。こちらの Unity が変えた、ほかの物は戻す（${m:-ふつうの起動}）" '[ "$(cat "$O/Assets/a b.png" "$O/Assets/Scenes/SampleScene.unity" | xargs)" = "owner owner" ] && [ "$(cat "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Hitohako21/Hitohako.prefab" | xargs)" = "rsp k prefab21" ] && no_tool'; unset POD; [ -n "$m" ] && go; off; done
}

s_plansopen() { # 2節の条件1: 計画が読めない間も、道具だけは外す
new plansopen wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo '{' > "$S/plans.json"; echo ok > "$C/build"; open_owner; go; ok "計画が読めず、本人の Unity が開いていても、置いた道具は外す" 'until_ "state yield" && until_ "[ ! -e $O/Assets/HitohakoUpdate ]"'
kill $owner; ship; ok "…計画がもう一度届けば、組み立てられる（一度落ちたので、1着ずつ）" 'done_n 1 && [ "$(calls)" = "$B3 build:henshin build:seifuku build:shifuku" ] && no_tool'; off; ok "…回が終われば、何も残らない" 'gone && none henshin seifuku shifuku && no_tool'
}

s_openturn() { # 2節の条件4・例22: 本人の番の途中で Pod が落ち、片付けの時には、もう本人の Unity が開いていた
new openturn ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; open_owner; go; until_ 'state yield'; ok "（本人の Unity が開いている間は、着に触らない）" 'grep -qx "target seifuku" "$(sc seifuku)" && no_tool'; echo owner >> "$(sc shifuku)"; kill $owner; echo absent > "$C/verify"
ok "閉じた後: 送ったか分からない着は、読むだけで確かめる" 'done_n 2 && [ "$(cut -f1 "$N/p-henshin-1/result")" = unchanged ] && [ "$(calls)" = "$B3 $U3 verify:henshin" ]'; ok "…送っていない着は外す。本人が手を入れた着は残す" 'none seifuku && grep -qx owner "$(sc shifuku)"'
plan '3 build seifuku'; ok "…外した着は、同じ回で組み立て直せる" 'done_n 3 && [ "$(calls)" = "$B3 $U3 verify:henshin build:seifuku" ] && [[ " $(jq -r .built "$S/out/status.json") " == *" seifuku "* ]]'; plan '4 owari'; ok "…回が終わると、送らなかった着は全部外れ、本人が手を入れた着だけが残る" 'until_ gone && none henshin seifuku && grep -qx owner "$(sc shifuku)" && [ "$(plain)" = "$was" ]'; halt
new openturnend ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; open_owner; nashi; go; ok "許可が消えていても、本人の Unity が開いている間は、汚れた着を残したまま終わりにしない。後で外す着を「残します」と書かない" 'until_ "grep -q 片付けが終わりません $C/log" && sleep 1 && [ -e "$S/kyoka.json" ] && [ -e "$(sc seifuku)" ] && ! grep -q "ので、残します" "$C/log"'; kill $owner; ok "…閉じたら、送っていない着を外して休む。送ったか分からない着は残す" 'until_ gone && none seifuku shifuku && grep -qx "saved henshin" "$(sc henshin)" && no_tool'; halt
permit openturnend-2; echo absent > "$C/verify"; echo later > "$C/update"; go; until_ 'state kit'; ship; done_n 1; plan '2 update'; done_n 2; plan '3 owari'; ok "…次の回が「前のまま」と確かめたら、その着も外れる" 'until_ gone && [ "$(cut -f1 "$N/p-henshin-1/result")" = unchanged ] && none henshin seifuku shifuku && [ "$(plain)" = "$was" ]'; halt
}

s_openbuild() { # 2節の条件4・例27: 1着ずつ組み立てている途中で止まり、こちらが前に組み立てた着も汚していて、戻す前に本人の Unity が開いた
new openbuild ok; permit openbuild-1 '.together = false'; touch "$C/kirei"; echo wait > "$C/build.shifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; open_owner; go; until_ 'state yield'; ok "（本人の Unity が開いている間は、汚れた着にも触らない）" '[ "$(cat "$(sc henshin)")" = broken ] && [ "$(cat "$(sc seifuku)")" = broken ] && no_tool'
echo owner >> "$(sc seifuku)"; echo ok > "$C/build.shifuku"; kill $owner; ok "閉じた後: こちらが汚したままの着は、消さずに移して外し、残りの着から続ける。本人が手を入れた着は残す" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:shifuku build:shifuku" ] && none henshin && [ "$(cat "$H/backup.kept/"*-henshin/"$(D henshin).unity")" = broken ] && [ "$(cat "$H/backup.kept/"*-henshin/"$(D henshin)"/Hitohako.fbx)" = "fbx henshin" ] && grep -qx owner "$(sc seifuku)" && [[ " $(jq -r .built "$S/out/status.json") " != *" henshin "* ]]'
plan '2 build henshin'; ok "…外した着は、頼めば組み立て直せる" 'done_n 2 && [[ " $(jq -r .built "$S/out/status.json") " = *" henshin "* ]] && [ "$(cat "$O/Assets/$(D henshin)/Hitohako.prefab")" = "prefab henshin" ]'
plan '3 owari'; ok "…回が終わると、本人が手を入れた着だけが残り、残した事が記録に出る" 'until_ gone && none henshin shifuku && grep -qx owner "$(sc seifuku)" && [ "$(plain)" = "$was" ] && grep -q "seifuku: .*残します" "$C/log" && ! grep -q "henshin: .*残します" "$C/log"'; halt
new openbuildowner ok; touch "$C/kirei"; echo fail > "$C/build.shifuku"; ship; go; done_n 1; echo owner >> "$(sc henshin)"; echo wait > "$C/build.shifuku"; plan '2 build shifuku'; until_ '[ -e "$C/waiting.build" ]'; stop_pod; sleep 1.1; local POD=$EPOCHSECONDS; sleep 1.1; open_owner; echo owner >> "$(sc seifuku)"; go; until_ 'state yield'; echo ok > "$C/build.shifuku"; kill $owner; ok "段の前から本人の手が入っていた着も、起き上がった直後に本人が直した着も、こちらが汚した後でも外さない。段の前に本人が直した中身は、控えに残す" 'done_n 2 && [ -e "$(sc henshin)" ] && grep -hqx owner "$H/backup.kept/"*"/Assets/Scenes/$(D henshin).unity" && grep -qx owner "$(sc seifuku)"'; plan '3 owari'; until_ gone; ok "（回が終わっても残り、どちらも記録に出る）" '[ -e "$(sc henshin)" ] && grep -qx owner "$(sc seifuku)" && none shifuku && grep -q "henshin: .*残します" "$C/log" && grep -q "seifuku: .*残します" "$C/log"'; halt; POD=
new openbuildbusy ok; permit openbuildbusy-1 '.together = false'; touch "$C/kirei"; echo busydirty > "$C/build.shifuku"; ship; go; until_ '[ -e "$C/owner" ]'; ok "組み立ての段で本人に先に開かれた時も、同じに外す" 'until_ "state yield" && kill "$(cat "$C/owner")" && done_n 1 && none henshin seifuku && [ "$(cat "$H/backup.kept/"*-henshin/"$(D henshin).unity" "$H/backup.kept/"*-seifuku/"$(D seifuku).unity" | xargs)" = "broken broken" ] && [ "$(jq -r .built "$S/out/status.json")" = shifuku ]'; plan '2 build'; ok "…全部そろえ直せる" 'done_n 2 && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku" ]'; plan '3 owari'; ok "…回が終わると、何も残らない" 'until_ gone && none henshin seifuku shifuku && [ "$(rest)" = "$(grep -v "^Assets/a b.png " <<< "$was" | grep -vxE "png|owner")" ]'; halt
new openbuildturn ok busydry; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/owner" ]'; ok "番を出す段で、全部の着の場面を書き替えた後に本人が先に開いた時も、同じに外す。送らない" 'until_ "state yield" && kill "$(cat "$C/owner")" && done_n 2 && none henshin seifuku shifuku && ! ls "$N"/*/sending > /dev/null 2>&1'; plan '3 build'; done_n 3; plan '4 update'; ok "…組み立て直してから、送れる" 'done_n 4 && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ] && [ "$(sort "$C/sends" | uniq -d)" = "" ]'; off
new openbuildup ok busydry; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/owner" ]' && until_ 'state yield'; stop_pod; go kataduke; ok "例32: 汚れたままの着があり、本人の Unity が開いていて外せない間は、kataduke は失敗で終わる" 'until_ "! kill -0 $pid 2>/dev/null" && ! wait $pid && [ -e "$(sc henshin)" ] && [ -e "$S/mark/henshin/stained" ]'
kill "$(cat "$C/owner")"; sleep 0.3; go kataduke; ok "…閉じた後は、移して外し、成功で終わる" 'until_ "! kill -0 $pid 2>/dev/null" && wait $pid && none henshin seifuku shifuku'; halt
}
s_cutcopy() { # 例24: 一式を置いている途中で Pod が落ちる
local m; for m in '' owner; do
  new cutcopy$m ok; touch "$C/cutcopy"; ship; go; until_ '[ -e "$C/cut" ]'; stop_pod; rm "${C:?}/cut"; [ -z "$m" ] || echo owner > "$O/Assets/$(D henshin)/Textures/face.png"; go
  if [ -z "$m" ]; then ok "例24: 一式を置いている途中で Pod が落ちたら、置きかけの物は控えに残さずに外して、組み立てる" 'done_n 1 && [ ! -e "$H/backup.kept" ] && [ "$(calls)" = "$B3" ]'
  else ok "…その間に本人が手を入れていたら、消さずに控えへ移す" 'done_n 1 && [ "$(cat "$H/backup.kept/"*-henshin/"$(D henshin)/Textures/face.png")" = owner ] && [ "$(calls)" = "$B3" ]'; fi; off; ok "…終われば、何も残らない" 'clean'
done
}

s_thin() { # 3節の6: 残す控えを、違う物だけにする途中で Pod が落ちる
new thin wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; open_owner; touch "$C/cutthin"; go; until_ '[ -e "$C/cut" ]'; stop_pod; rm "${C:?}/cut"; go; ok "残す控えを薄くする途中で落ちても、次に続きをして、違う物だけにする" 'until_ "state yield" && [ "$(ls "$H/backup.kept" | wc -l)" = 1 ] && [[ "$(ls "$H/backup.kept")" =~ ^[0-9]+$ ]] && [ "$(find "$H/backup.kept" -type f | wc -l)" = 10 ] && [ "$(cat "$H/backup.kept/"*"/Assets/a b.png")" = png ]'; kill $owner; echo ok > "$C/build"; off
}

s_cutout() {
new cutout ok; ship; go; done_n 1; touch "$C/cutrm"; plan '2 owari'; until_ '[ -e "$C/cut" ]'; stop_pod; rm "${C:?}/cut"; go; ok "送らなかった着を外している途中で Pod が落ちても、起き上がった後に、残りも外して終わる" 'until_ gone && clean'; halt
}

par=(s_rest s_shape s_changedpermit s_expire s_replace s_offbuild s_try s_midcopy s_abort s_kataduke s_owari s_cache s_look s_build6 s_early1 s_onebad s_pickbuild s_there s_full s_cut s_start s_early s_update s_later s_changed s_retry s_temps s_lost s_died s_stucklost s_lostok s_lostpod s_lostoff s_waiting s_gate s_hang s_frozen s_alive s_verifyoff s_queue s_plans s_after s_afterfail s_afterlost s_afterstuck s_names s_tryfile s_lastfile s_cutadopt s_cutout s_cutback s_settle s_lostnext s_owaritar s_nolist s_power s_moved s_soon s_cutcopy s_nospace); seq=(s_sweep s_owner s_ownerleft s_edge s_during s_busy s_brief s_worker s_stuck s_cutowner s_settleopen s_plansopen s_openturn s_openbuild s_thin)
for f in "${want[@]}"; do [[ " ${par[*]} ${seq[*]} " == *" $f "* ]] || { echo "FAIL 無い場面の名前: $f（s_ から始まる名前を渡す）"; exit 1; }; done; [ ${#want[@]} = 0 ] || { par=(); seq=("${want[@]}"); } # 名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-6}" ]; do sleep 0.2; done; $f > "$T/$f.out" 2>&1 & done; wait # 一度に6つまで
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
