#!/bin/bash
# hitohako/run.sh の試験（BOXP-1529。6体を更新した BOXP-1493 の物に、いまの版が並ぶ形（BOXP-1519）と、固まった Unity を止める場面を足した）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md（順番と片付け）と vrchat-update-spec.md 8節（更新）の表と例から決めた。
# 公式 CLI・VirtualGL・画面は偽物に置き換える。本人の Unity 役のプロセスを残さない場面は、番号を分けて同時に流す。
# 残す場面は、ほかの場面から見えてしまうので、後で1つずつ流す。
# 使い方: bash tests/vrchat-unity/hitohako-run-test.sh [場面の名前…]（本番と同じイメージの中でも流せる）
# shellcheck disable=SC2034 # ok に渡す文の中で使う変数を、使っていないと数えるため
set -u; export LC_ALL=C.UTF-8; want=("$@")
H="${HITOHAKO_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)}"; T=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
holds() { eval "$1"; } # 条件の中の return が ok() まで抜けると、合格も不合格も出ずに消えるので、1段はさむ
ok() { if holds "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && { tail -n 5 "$C/log"; tr '\n' ',' < "$C/calls"; echo; } 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
C=; . "$H/run.sh" || exit 1
title() { awk -F"\t" -v i="$1" "\$1 == i { print \$3 }" "$H/sets.tsv"; } # 着の名前（版が替わっても、この試験を直さなくてよいように、一覧から引く。一覧が仕様の表と同じ事は、下で見る）

# ---- 4節の表（上から最初に当てはまる行。- はどちらでも）。32通りを全部流す。続けて、計画ごとの印の表、更新の段を頼まれた時の表、依頼の言葉
table='no - - - - leave
yes no - - - rest
yes yes yes - - yield
yes yes no no - kit
yes yes no yes yes run
yes yes no yes no idle'
want_of() { while read -r a b c d e w; do [[ ($a = - || $a = "$1") && ($b = - || $b = "$2") && ($c = - || $c = "$3") && ($d = - || $d = "$4") && ($e = - || $e = "$5") ]] && { echo "$w"; return; }; done <<< "$table"; }
n=0; for a in yes no; do for b in yes no; do for c in yes no; do for d in yes no; do for e in yes no; do
  w=$(want_of $a $b $c $d $e); g=$(next_action $a $b $c $d $e); [ "$g" = "$w" ] && n=$((n + 1)) || echo "     設定=$a 期限内=$b 本人=$c 一式=$d 依頼=$e → $g（正しくは $w）"
done; done; done; done; done; ok "順番の表の32通り（合った数 $n）" '[ $n = 32 ]'
while read -r a b w; do ok "計画ごとの印の表: 結果=$a 送信中=$b → $w" '[ "$(update_action $a $b)" = $w ]'; done <<< $'yes yes done\nyes no done\nno yes verify\nno no update'
while read -r a b c w; do ok "更新の段の表: 成否が分からない=$a 残りが全部そろっている=$b 残りがある=$c → $w" '[ "$(send_plan $a $b $c)" = $w ]'; done <<< $'yes yes yes verify\nyes yes no verify\nyes no yes verify\nyes no no verify\nno yes yes update\nno no yes stop\nno yes no none\nno no no none'
for p in 1 '1 build' '2 update' '30 build' '3 build seifuku taiso' '4 build mizugi' '5 build henshin seifuku shifuku kani taiso mizugi'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' build 'update 2' '2 play' '2 upload' '2 update build' '2 update seifuku' '2 update; rm x' '1234 build' $'2 build\nx' '3 build Seifuku' '3 build seifuku;' '3 build  seifuku' '3 seifuku' '3 build henshin henshin henshin henshin henshin henshin henshin'; do ok "依頼として読まない: ${p:-（空）}" '! good_plan "$p"'; done
ok "着の一覧（sets.tsv）は8節の「表情を足した6着」の表と同じ着・名前で、置く場所は前の版と重ならず、この版で変えた所の文がある" '[ "$(cut -f1-4 "$H/sets.tsv" | tr "\t" "|")" = "henshin|HitohakoHenshin5|ひとはこ 変身後 v5|VeryPoor
seifuku|HitohakoSeifuku12|ひとはこ 夏制服 v12|Medium
shifuku|HitohakoShifuku14|ひとはこ 私服 v14|Medium
kani|HitohakoKani9|ひとはこ 簡易フォーム v9|Medium
taiso|HitohakoTaiso8|ひとはこ 体操服 v8|Medium
mizugi|HitohakoMizugi7|ひとはこ スクール水着 v7|Medium" ] && [ "$(awk -F"\t" "NF == 5 && \$5 != \"\"" "$H/sets.tsv" | wc -l)" = 6 ]'
tool="$(cd "$(dirname "$0")/../.." && pwd)/scripts/vrchat-unity/hitohako-update"; for f in HitohakoUpdate.cs HitohakoLine.cs; do ok "一時の仕組みの $f は、置いておく道具と同じ" 'cmp -s "$H/$f" "$tool/$f"'; done
ok "git に置く物に、アバターの ID は入っていない" '! grep -rqE "avtr_[0-9a-f]{8}" "$H" "$tool"'
ok "右下の記録の窓は、案内の窓の下のボタンに重ならない（画面 1600×900。1行 23px・題と枠 25px は、本番のイメージの画面で測った値）" 'r=$(grep -oE "geometry 96x[0-9]+-10-10" "$H/run.sh" | grep -oE "[0-9]+-10-10" | cut -d- -f1); g=$(grep -oE "w.position = new Rect\(745, 30, 800, [0-9]+\)" "$H/HitohakoLine.cs" | grep -oE "[0-9]+\)" | tr -d ")"); [ "$((900 - 10 - 25 - 4 - r * 23))" -ge "$((30 + 25 + g))" ] && [ "$(grep -oE "tail -n [0-9]+ -F" "$H/run.sh" | sort -u)" = "tail -n $r -F" ]'

ok "表紙を撮る写しの三つ編みを起こす角度は、8節の表と同じ（変身後は動かさない）" '[ "$(grep -oE "\{ \"[a-z]+\", [0-9.]+f? \}" "$H/HitohakoStage.cs" | sed -E "s/[{}\" ]//g; s/f$//" | xargs)" = "seifuku,14 shifuku,7.5 kani,9.7 taiso,9.7 mizugi,6.4" ]'
ok "依頼に使える着は、run.sh と relay.py で一覧と同じ" 'i=$(cut -f1 "$H/sets.tsv" | xargs | tr " " "|"); [ "${IDS:-}" = "$i" ] && grep -qF "($i)" "$H/relay.py"'

# ---- 偽物
mkdir -p "$T/bin"; cat > "$T/bin/vrchat-unity-vgl" <<'S'
#!/bin/bash
export VGL=1; exec "$@"
S
printf '#!/bin/sh\nexit 0\n' > "$T/bin/xdotool"; cp "$T/bin/xdotool" "$T/bin/xterm"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/build[.着]・$FAKE/update・$FAKE/verify の1語で決める
j=$(grep -oE 'HitohakoStage\.(Build|Update|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=$3; ids=$HITOHAKO_IDS; one=${ids%% *}; M=$HITOHAKO_STATE; m=$(cat "$FAKE/$j.$one" 2>/dev/null || cat "$FAKE/$j")
dir() { awk -F'\t' -v i="$1" '$1 == i {print $2}' "$HITOHAKO_SETS"; }; scene() { echo "$p/Assets/Scenes/$(dir "$1").unity"; }
echo "$j:${ids// /,} ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; t=$j; [ "$j" = build ] && t=build.$one; env | sort > "$FAKE/env.$t"; echo "$*" > "$FAKE/args.$t"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$t"; cat "$p/Assets/HitohakoUpdate/Editor/HitohakoStage.cs" > "$FAKE/tool.$t"
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); printf 'import ok\n[Licensing] serial number XX-1234\nmail someone@example.com\n' > "$log"
end() { [ -n "${1:-}" ] && echo "$1" > "$HITOHAKO_OUT/end"; exit 0; }
dirty() { echo broken > "$p/Assets/a b.png"; rm -f "$p/Assets/csc.rsp"; echo broken > "$p/Assets/KohakoNavi/k.fbx"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; for v in '' 21 23 26 Henshin Seifuku Henshin2 Seifuku9; do echo broken > "$p/Assets/Hitohako$v/Hitohako.prefab"; rm -f "$p/Assets/Scenes/Hitohako$v.unity"; done
  for i in $(cut -f1 "$HITOHAKO_SETS"); do [[ " $ids " = *" $i "* ]] || [ ! -d "$p/Assets/$(dir $i)" ] || { echo broken > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo broken > "$(scene $i)"; }; done; } # この段の着ではない、前に組み立てた着も汚す
temps() { local d="$p/Packages/nadena.dev.ndmf/__Generated"; mkdir -p "$d/a (Clone)/_assets"; for f in "$d.meta" "$d/a (Clone).meta" "$d/a (Clone)/_assets.meta" "$d/a (Clone)/_assets/assets 1.asset" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab.meta"; do echo "${1:-temp}" > "$f"; done; } # 書き出しが失敗した時に、NDMF と SDK が残す物
waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 600); do [ -e "$FAKE/go.$j" ] && return; sleep 0.1; done; }
save() { echo "scene $one $(date +%N)" > "$(scene $one)"; echo meta > "$(scene $one).meta"; echo "prefab $one" > "$p/Assets/$(dir $one)/Hitohako.prefab"; mkdir -p "$p/$(dir $one)Shots" "$HITOHAKO_OUT/shots"; echo "png $one" > "$HITOHAKO_OUT/shots/a.png"; echo "hyoushi $one" > "$HITOHAKO_OUT/shots/00_hyoushi.png"; }
send() { jq -r --arg f "Assets/$(dir "$1")" '.plans[] | select(.folder == $f) | .state + "/" + .planId' "$HITOHAKO_PLANS"; }; sending() { mkdir -p "$(send $1)"; echo t > "$(send $1)/sending"; echo "saved $1" >> "$(scene $1)"; }; result() { printf '%s\t%s\tid\tname\ttext\n' "$2" "$(basename "$(send $1)")" > "$(send $1)/result"; } # 道具（HitohakoUpdate.cs）が書く印
dry() { for i in $ids; do echo "target $i" >> "$(scene $i)"; echo dry > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo dry > "$p/Assets/$(dir $i)/dry.mat"; done; } # 本人を呼ぶ前に、全部の場面へ更新先の ID が入る
first() { echo ok > "$FAKE/$j.$one"; echo owner > "$p/Assets/a b.png"; env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 300) & echo $! > "$1"' _ "$FAKE/owner" > /dev/null 2>&1; sleep 0.5; } # 本人が先に同じプロジェクトを開いて、直しを保存した
case "$j $m" in
  "build worker") env -i bash -c 'exec -a /opt/unity/Editor/Unity sleep 2' > /dev/null 2>&1 & wait $!; save; end ok ;; # Unity が起こした手伝い。環境変数の印が伝わっていない
  "build ghost") env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 0.3) &' > /dev/null 2>&1; sleep 2; save; end ok ;; # 起こした物から離れて、一瞬だけ残る手伝い
  "build busy") first; exit 1 ;; "update busy") first; waits ;; # 画面なしはすぐ終わる。画面ありは「もう開いています」の窓のまま止まる
  "build brief" | "update brief") trap 'kill "$(cat "$FAKE/owner")"; exit 1' TERM; first; waits ;; # こちらが閉じ始めた時に、本人の方も閉じる
  "build ok") save; end ok ;; "build dirty") dirty; save; end ok ;; "build fail") dirty; save; end "failed: x" ;; "build crash") dirty; save; exit 139 ;; "build wait") dirty; save; echo "動き始めた" > "$HITOHAKO_OUT/ui.txt"; waits; end ok ;; "build nothumb") save; rm "$HITOHAKO_OUT/shots/00_hyoushi.png"; end ok ;;
  "update ok") dirty; dry; for i in $ids; do sending $i; result $i ok; done; end "ok 更新した 全部" ;;
  "update temps") dry; temps; echo new > "$p/Assets/added.asset"; [ ! -e "$FAKE/failrm" ] || sleep 1.1; end "failed: 書き出しの試しが止まった" ;;
  "update one") dry; sending $one; result $one ok; end "later あとにする。更新した 1体" ;; # 本人が、1体目の後に「閉じて、あとにする」
  "update early") dirty; dry; end "failed: 送る前に止まった" ;; "update later") dry; end "later あとにする。更新した 0体" ;; "update hang") dirty; dry; waits ;;
  "update gate") dry; echo "本人の操作待ち: 押してください" > "$HITOHAKO_OUT/ui.txt"; echo mado > "$HITOHAKO_OUT/gate.png"; echo sdk > "$HITOHAKO_OUT/gate.png.sdk.png"; waits; end "later あとにする。更新した 0体" ;;
  "update same2") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; [ $n = 2 ] && { result $i unchanged; end "failed: 2体目は更新されていない（前のまま）"; }; result $i ok; done ;; # 2体目が断られて、前のまま。道具はそこで全部止める
  "update crash") dirty; dry; exit 139 ;; # 番を待つ間に落ちる（まだ何も送っていない）
  "update cut2") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; [ $n = 2 ] && exit 139; result $i ok; done ;; # 2体目の途中で落ちる
  "update lostdirty") dirty; dry; sending $one; exit 139 ;; # 1体目を送っている途中で落ちる。前からあったファイルも変わっている
  "update wait") dry; sending $one; echo "本人の操作待ち: 窓" > "$HITOHAKO_OUT/ui.txt"; waits; result $one ok; [ -e "$HITOHAKO_OUT/stop" ] && end "later あとにする。更新した 1体"; for i in ${ids#$one}; do sending $i; result $i ok; done; end "ok 更新した 全部" ;;
  "update frozen") dirty; dry; sending $one; echo "本人の操作待ち: 窓" > "$HITOHAKO_OUT/ui.txt"; echo 1 > "$HITOHAKO_OUT/alive"; trap '' TERM; waits ;; # 送信の途中で固まった: 「動いている」の印が書き直されず、ふつうの終わりの頼みも聞かない
  "update alive") dry; echo "本人の操作待ち: 押してください" > "$HITOHAKO_OUT/ui.txt"; for _ in $(seq 300); do echo 1 > "$HITOHAKO_OUT/alive"; touch "$FAKE/waiting.update"; [ -e "$FAKE/go.update" ] && break; sleep 0.2; done; for i in $ids; do sending $i; result $i ok; done; end "ok 更新した 全部" ;; # 本人を長く待つ間も、印を書き直し続ける
  "verify frozen") echo "Unity が開きました" > "$HITOHAKO_OUT/ui.txt"; echo 1 > "$HITOHAKO_OUT/alive"; trap '' TERM; waits ;;
  "verify absent") for i in $ids; do result $i unchanged; done; end "ok 読んで確かめた" ;; "verify unknown") end "要確認 情報だけが変わった" ;; "verify wait") echo "Unity が開きました" > "$HITOHAKO_OUT/ui.txt"; waits ;; "verify ok") for i in $ids; do result $i ok; done; end "ok 読んで確かめた" ;;
esac; exit 1
S
cat > "$T/bin/mkdir" <<'S'
#!/bin/bash
/bin/mkdir "$@"; r=$?; [ -e "$FAKE/openowner" ] && [[ "${*: -1}" == */build ]] && { rm "$FAKE/openowner"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; sleep 0.5; }; exit $r
S
cat > "$T/bin/cp" <<'S'
#!/bin/bash
# 控えを取っている間に、本人が Unity を開く（opencp。中に場所があれば、そこへ直しも保存する）・控えから戻せない（failcp）
[ -e "$FAKE/failcp" ] && [[ "$*" == "-p "*/backup/* ]] && exit 1
/bin/cp "$@"; r=$?; [ -e "$FAKE/opencp" ] && [[ "${*: -1}" == */backup/ ]] && { f=$(cat "$FAKE/opencp"); rm "$FAKE/opencp"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; [ -z "$f" ] || echo owner > "$f"; sleep 0.5; }; exit $r
S
cat > "$T/bin/rm" <<'S'
#!/bin/bash
# 書き出しの一時の物を消せない（failrm）
[ -e "$FAKE/failrm" ] && [[ "$*" == "-f "*/prefab-id-* ]] && exit 1
exec /bin/rm "$@"
S
cat > "$T/bin/mv" <<'S'
#!/bin/bash
# 前の回の一時の物を外している間に、本人が Unity を開く（opensweep。中に場所があれば、そこへ新しい物もできる）・Pod が落ちる（cutsweep。落とすまで、2つ目を移した所で止まっている）
/bin/mv "$@"; r=$?; [ -e "$FAKE/cutsweep" ] && [[ "${*: -1}" == */.sweep/out/* ]] && { echo x >> "$FAKE/cutsweep"; [ "$(wc -l < "$FAKE/cutsweep")" -lt 2 ] || { rm "$FAKE/cutsweep"; touch "$FAKE/cut"; sleep 30; }; }; [ -e "$FAKE/opensweep" ] && [[ "${*: -1}" == */.sweep/out/* ]] && { f=$(cat "$FAKE/opensweep"); rm "$FAKE/opensweep"; [ -z "$f" ] || echo owner > "$f"; (exec -a /opt/unity/Editor/Unity sleep 300 > /dev/null 2>&1) & echo $! > "$FAKE/owner"; sleep 0.5; }; exit $r
S
cat > "$T/bin/pkill" <<'S'
#!/bin/bash
# こちらの Unity が閉じた直後に、本人が開いて直しを保存する（after。中に場所がある）
[ -e "$FAKE/after" ] && [[ "$*" == *-logFile* ]] && f=$(cat "$FAKE/after") && [ -d "${f%/*}" ] && { sleep 0.05; echo owner > "$f"; }; exec /usr/bin/pkill "$@"
S
chmod +x "$T/bin/"*
sum() { sha256sum < "$1" | cut -c1-64; }
q="$T/k/hitohako"; while IFS=$'\t' read -r i d _; do mkdir -p "$q/$d/Textures" "$q/$d/Kohako"; echo "navi $i" > "$q/$d/Kohako/KohakoNavi.fbx"; echo "fbx $i" > "$q/$d/Hitohako.fbx"; echo m > "$q/$d/Hitohako.fbx.meta"; echo png > "$q/$d/Textures/face.png"; echo "guid $i" > "$q/$d.meta"; done < "$H/sets.tsv"; echo follow > "$q/follow.tsv"
N6="${N6:-3}" # ふだんの場面は、表の上から3着で流す（6着の全部は s_build6 で流す）
new() { # $1=名前 $2=組み立ての段の振る舞い $3=送る段の振る舞い
  C="$T/$1"; A="$C/home"; O="$C/work/projects/vrchat_9-Migrated-Migrated"; S="$C/work/.ops/hitohako-update"; M="$S/mark"; N="$S/send"; E="$A/.vrchat-unity/editors/2022.3.22f1/Editor"
  mkdir -p "$C/one" "$E" "$O/Assets/Scenes" "$O/Assets/KohakoNavi" "$O/Packages" "$O/ProjectSettings" "$O/Library" "$S/in"; printf '#!/bin/sh\n' > "$E/Unity"; chmod +x "$E/Unity"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo navi > "$O/Assets/Scenes/IchihakoKohako.unity"; echo k > "$O/Assets/KohakoNavi/k.fbx"; echo png > "$O/Assets/a b.png"; echo rsp > "$O/Assets/csc.rsp"; echo '{}' > "$O/Packages/manifest.json"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo big > "$O/Library/ArtifactDB"
  for v in '' 21 23 26 Henshin Seifuku Shifuku Kani Taiso Mizugi Henshin2 Seifuku8 Seifuku9 Shifuku7 Shifuku10 Kani5 Kani6 Taiso5 Mizugi4; do mkdir "$O/Assets/Hitohako$v"; echo "fbx$v" > "$O/Assets/Hitohako$v/Hitohako.fbx"; echo "prefab$v" > "$O/Assets/Hitohako$v/Hitohako.prefab"; echo "guid$v" > "$O/Assets/Hitohako$v.meta"; echo "scene$v avtr_$v" > "$O/Assets/Scenes/Hitohako$v.unity"; echo "guid$v" > "$O/Assets/Scenes/Hitohako$v.unity.meta"; done # 前からある18版・21版・23版・26版と、この6体の前の版・いまの版
  cp -R "$T/k" "$C/k"; kit "$C/kit.tgz"; cp "$H/run.sh" "$H/HitohakoStage.cs" "$H/HitohakoUpdate.cs" "$H/HitohakoLine.cs" "$C/one/"; head -n "$N6" "$H/sets.tsv" > "$C/one/sets.tsv"; echo "$1" > "$C/one/id"; use_kit "$C/kit.tgz"; plans "$C/plans.json" 1; use_plans "$C/plans.json"
  echo "$2" > "$C/build"; echo "${3:-ok}" > "$C/update"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; was=$(plain)
}
kit() { tar -C "$C/k" -czf "$1" hitohako; }
use_kit() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/kit.txt"; }
use_plans() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/plans.txt"; }
plans() { # $1=書く場所 $2=計画の通し番号
  jq -Rn --arg state "$N" --arg n "$2" '{plans: [inputs | split("\t") | {planId: ("p-" + .[0] + "-" + $n), series: ("s-" + .[0]), set: .[0], revision: 2, id: ("avtr_" + (.[0] | explode | map(. % 10 | tostring) | join("") | (. + "00000000")[0:8]) + "-0000-4000-8000-000000000000"), name: (.[2] + " いま"), names: [(.[2] + " いま"), .[2]], folder: ("Assets/" + .[1]), scene: ("Assets/Scenes/" + .[1] + ".unity"), checker: (.[1] + ".HitohakoChecker"), state: $state}]}' "$C/one/sets.tsv" > "$1"
}
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="$C/work" HITOHAKO_START="${START:-0}" HITOHAKO_TICK=0.2 HITOHAKO_QUIET="${QUIET:-2}" HITOHAKO_GRACE=1 HITOHAKO_BOOT_SECONDS="${BOOT:-3600}" HITOHAKO_HANG_SECONDS="${HANG:-10800}" HITOHAKO_MAX_SECONDS=600 HITOHAKO_MIN_FREE="${FREE:-0}" FAKE="$C" DISPLAY= bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
put() { cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
ship() { put "$C/kit.tgz" kit.tgz; put "$C/plans.json" plans.json; }
until_() { for _ in $(seq "${TRIES:-900}"); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { [ "$(jq -r .state "$S/out/status.json" 2>/dev/null)" = "$1" ]; }
calls() { cut -d' ' -f1 "$C/calls" | xargs; }
declare -A NEWDIR; while IFS=$'\t' read -r i d _; do NEWDIR[$i]=$d; done < "$H/sets.tsv"; D() { echo "${NEWDIR[$1]}"; }; sc() { echo "$O/Assets/Scenes/$(D "$1").unity"; }
plain() { (cd "$O" && find . -regextype posix-extended -type f ! -regex './Assets/(Scenes/)?('"$(cut -f2 "$H/sets.tsv" | xargs | tr " " "|")"')[./].*' ! -name added.asset ! -path './Library/*' -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Scenes/IchihakoKohako.unity" "$O"/Assets/Hitohako{,21,23,26,Henshin,Seifuku,Shifuku,Kani,Taiso,Mizugi,Henshin2,Seifuku8,Seifuku9,Shifuku7,Shifuku10,Kani5,Kani6,Taiso5,Mizugi4}/* "$O"/Assets/Scenes/Hitohako{,21,23,26,Henshin,Seifuku,Shifuku,Kani,Taiso,Mizugi,Henshin2,Seifuku8,Seifuku9,Shifuku7,Shifuku10,Kani5,Kani6,Taiso5,Mizugi4}.unity 2>/dev/null); } # 前からあったファイル（18版・21版・23版・26版と、この6体の前の版・いまの版を含む）の中身と更新の時刻
kept() { (cd "$O" && for i in "$@"; do find "Assets/$(D "$i")" "Assets/$(D "$i").meta" "Assets/Scenes/$(D "$i").unity" "Assets/Scenes/$(D "$i").unity.meta" -type f -printf '%H/%P %s %T@\n' | sort; cat "Assets/$(D "$i")/Hitohako.prefab" "Assets/Scenes/$(D "$i").unity"; done) 2>/dev/null; } # 組み立てた着の中身と時刻
res() { tar xOf "$(ls "$S/out"/*-"$1".tar)" --wildcards "*/$2"; }
done_n() { until_ "[ \"\$(cat $S/state/${C##*/}/*.last 2>/dev/null)\" = $1 ]" && until_ "state idle"; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; until_ 'pgrep -f "^/opt/unity/Editor/Unity" >/dev/null'; }
stop_pod() { kill -9 $pid; wait $pid 2>/dev/null; pkill -f "$T/bin/unity .*$C/"; }
off() { rm -rf "${C:?}/one"; until_ '! kill -0 $pid 2>/dev/null'; }
gone() { [ ! -e "$S" ] && ! grep -lsxzF "HITOHAKO_MARK=${C##*/}" /proc/[0-9]*/environ >/dev/null; }
no_tool() { [ ! -e "$O/Assets/HitohakoUpdate" ] && [ ! -e "$O/Assets/HitohakoUpdate.meta" ] && ! ls -d "$O"/Hitohako*Shots >/dev/null 2>&1 && [ ! -e "$S/backup" ]; }
rest() { plain | grep -v '^Assets/a b.png ' | grep -vxE 'png|owner'; } # 本人が直す1つのほかの、前からあったファイル
none() { local i; for i in "$@"; do ! ls -d "$O/Assets/$(D "$i")"* "$(sc "$i")"* >/dev/null 2>&1 || return 1; done; } # その着の物が何も無い
clean() { none henshin seifuku shifuku kani taiso mizugi && no_tool && [ "$(plain)" = "$was" ]; } # 始める前と同じ
B3='build:henshin build:seifuku build:shifuku'

# ---- 11節: 1着ずつ組み立てて検査する
s_build6() {
local N6=6 i; new build6 dirty; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo broken > "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式は使わない" 'until_ "grep -q 使いません $C/log" && sleep 0.5 && [ ! -s "$C/calls" ] && none henshin seifuku shifuku kani taiso mizugi'
ship; ok "正しい一式で、頼まなくても6着を表の順に1回ずつ組み立てる（画面なし・GPU あり）" 'done_n 1 && [ "$(calls)" = "$B3 build:kani build:taiso build:mizugi" ] && [ "$(cut -d" " -f2 "$C/calls" | sort -u)" = gpu ] && [ "$(grep -l -- --batchmode "$C"/args.build.* | wc -l)" = 6 ]'
ok "その着の一式だけを置いてから、本人の設定で開く（前に組み立てた着は残っている）" 'for f in HitohakoUpdate/Editor/HitohakoStage.cs HitohakoUpdate/Editor/HitohakoUpdate.cs HitohakoUpdate/Editor/HitohakoLine.cs $(D shifuku)/Hitohako.fbx $(D shifuku)/Hitohako.fbx.meta $(D shifuku)/Textures/face.png $(D shifuku)/Kohako/KohakoNavi.fbx $(D shifuku).meta $(D henshin)/Hitohako.prefab $(D seifuku)/Hitohako.prefab; do grep -qx "Assets/$f" "$C/files.build.shifuku" || return; done; ! grep -qE "$(D kani)|$(D taiso)|$(D mizugi)" "$C/files.build.shifuku" && grep -qx "HOME=$A" "$C/env.build.shifuku"'
ok "道具の名前空間の行は、着ごとに替わる" 'for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(grep -c "^using Kit = " "$C/tool.build.$i")" = 1 ] && grep -qx "using Kit = $(D $i);" "$C/tool.build.$i" && [ "$(grep -v "^using Kit = " "$C/tool.build.$i" | cksum)" = "$(grep -v "^using Kit = " "$H/HitohakoStage.cs" | cksum)" ] || return; done'
ok "着の一覧と、追従の動きの試しの表を渡す" 't=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.build.kani"); cmp -s "$t" "$C/one/sets.tsv" && t=$(sed -n "s/^HITOHAKO_FOLLOW=//p" "$C/env.build.kani") && [ "$(cat "$t")" = follow ]'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、18版・21版・23版・26版の物も、この6体のいまの版の物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1-henshin build/restored.txt | LC_ALL=C sort | xargs -d "\n" printf "%s,")" = "Assets/Hitohako/Hitohako.prefab,Assets/Hitohako21/Hitohako.prefab,Assets/Hitohako23/Hitohako.prefab,Assets/Hitohako26/Hitohako.prefab,Assets/HitohakoHenshin/Hitohako.prefab,Assets/HitohakoHenshin2/Hitohako.prefab,Assets/HitohakoSeifuku/Hitohako.prefab,Assets/HitohakoSeifuku9/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako.unity,Assets/Scenes/Hitohako21.unity,Assets/Scenes/Hitohako23.unity,Assets/Scenes/Hitohako26.unity,Assets/Scenes/HitohakoHenshin.unity,Assets/Scenes/HitohakoHenshin2.unity,Assets/Scenes/HitohakoSeifuku.unity,Assets/Scenes/HitohakoSeifuku9.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "前に組み立てた着が、次の着の組み立てで変わっても、検査した時の中身へ戻る" 'res 1-seifuku build/restored.txt | grep -qx Assets/$(D henshin)/Hitohako.prefab && res 1-mizugi build/restored.txt | grep -qx Assets/Scenes/$(D taiso).unity && for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(cat "$O/Assets/$(D $i)/Hitohako.prefab")" = "prefab $i" ] && grep -q "^scene $i " "$(sc $i)" || return; done'
ok "ほかに増えた物は、消さずに知らせる" '[ -e "$O/Assets/added.asset" ] && [ "$(res 1-henshin build/added.txt)" = Assets/added.asset ]'
ok "道具・控え・絵の置き場は残らない" no_tool
ok "結果は1着ずつ分かれ、絵が入る。ログにライセンスの値とメールが無い" '[ "$(jq -r ".results | length" "$S/out/status.json")" = 6 ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin seifuku shifuku kani taiso mizugi" ] && [ "$(res 1-taiso shots/a.png)" = "png taiso" ] && res 1-taiso build/editor.log | grep -q "import ok" && ! res 1-taiso build/editor.log | grep -qE "XX-1234|someone@"'
ok "表紙は、その着を撮った物" 'for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(cat "$M/$i/thumb.png")" = "hyoushi $i" ] || return; done'
plan '2 build'; ok "もう組み立ててあれば、作り直さない" 'done_n 2 && [ "$(wc -l < "$C/calls")" = 6 ]'
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、済んだ依頼は流し直さない" 'until_ "[ \$(grep -c 流し終わりました $C/log) -ge 3 ]" && sleep 0.5 && [ "$(wc -l < "$C/calls")" = 6 ]'
for p in '3 build; rm x' '2 build' '4 play' '5 upload build' '6 upload dress'; do plan "$p"; sleep 0.3; done; ok "決めた言葉でない依頼・前と同じ番号では何もしない" '[ "$(wc -l < "$C/calls")" = 6 ]'
k=$(kept henshin seifuku shifuku kani taiso mizugi); off; ok "外しても、組み立てた物は残る。ほかは残らない" 'gone && [ "$(kept henshin seifuku shifuku kani taiso mizugi)" = "$k" ] && [ "$(plain)" = "$was" ]'
}
s_onebad() {
local m; for m in fail crash nothumb; do new "onebad$m" ok; echo $m > "$C/build.seifuku"; ship; go; ok "2着目だけが$m: その着だけを外し、ほかの着は残る" 'done_n 1 && [ "$(calls)" = "$B3" ] && none seifuku && [ "$(cat "$O/Assets/$(D shifuku)/Hitohako.prefab")" = "prefab shifuku" ] && [ -s "$(sc henshin)" ] && no_tool && [ "$(plain)" = "$was" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ]'
echo ok > "$C/build.seifuku"; plan '2 build'; ok "$m の後、もう一度頼めば、その着だけを組み立てる" 'done_n 2 && [ "$(calls)" = "$B3 build:seifuku" ] && [ -s "$(sc seifuku)" ]'; plan '3 update'; ok "$m の後も、3着とも送れる" 'done_n 3 && [ "$(calls)" = "$B3 build:seifuku update:henshin,seifuku,shifuku" ]'; off; done
}
s_pickbuild() {
new pickbuild ok; plan '1 build shifuku henshin'; ship; go; ok "着を並べて頼むと、その着だけを表の順に組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && none seifuku'
plan '2 build kani'; ok "一覧に無い着は、何もしない" 'done_n 2 && [ "$(calls)" = "build:henshin build:shifuku" ] && grep -q "決めた着ではない" "$C/log"'; off
}
s_there() {
new there ok; mkdir "$O/Assets/$(D seifuku)"; echo mine > "$O/Assets/$(D seifuku)/Hitohako.fbx"; ship; go; ok "同じ場所に前から物がある着は、触らずに飛ばす。ほかの着は組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.fbx")" = mine ]'; off; ok "外しても、その物は残る" '[ "$(cat "$O/Assets/$(D seifuku)/Hitohako.fbx")" = mine ]'
new therescene ok; echo mine > "$(sc seifuku)"; ship; go; ok "新しい場面と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$(sc seifuku)")" = mine ] && [ ! -e "$O/Assets/$(D seifuku)" ]'; off
new thereshots ok; mkdir "$O/$(D seifuku)Shots"; echo mine > "$O/$(D seifuku)Shots/a.png"; ship; go; ok "絵の置き場と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$O/$(D seifuku)Shots/a.png")" = mine ]'; off
new theretool ok; mkdir "$O/Assets/HitohakoUpdate"; echo mine > "$O/Assets/HitohakoUpdate/x.cs"; echo mine > "$O/Assets/HitohakoUpdate.meta"; ship; go; ok "道具の置き場所に前から物があれば、触らず、どの着も始めない" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/HitohakoUpdate/x.cs" "$O/Assets/HitohakoUpdate.meta" | xargs)" = "mine mine" ] && [ "$(grep -c 道具の置き場所に別の物がある "$C/log")" = 3 ] && none henshin seifuku shifuku'; off; ok "外しても、その物は残る" 'gone && [ "$(cat "$O/Assets/HitohakoUpdate/x.cs" "$O/Assets/HitohakoUpdate.meta" | xargs)" = "mine mine" ]'
}
s_full() {
local FREE=999999999999999; new full ok; ship; go; ok "空きが足りなければ始めない" 'done_n 1 && [ ! -s "$C/calls" ] && clean'; off
}
s_cut() {
new cut ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; k=$(kept henshin | grep -v ' [0-9.]*$'); stop_pod; echo ok > "$C/build.seifuku"; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/HitohakoUpdate" ] && [ "$(plain)" != "$was" ]'
go; ok "2着目の途中で Pod が落ちたら、元に戻してから、2着目から組み立てる（1着目は作り直さない）" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(plain)" = "$was" ] && [ -s "$(sc seifuku)" ] && [ "$(cat "$O/Assets/$(D henshin)/Hitohako.prefab")" = "prefab henshin" ] && no_tool'; off
}
s_running() {
new running ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; ok "2着目の途中で外されたら、止めて2着目だけを元に戻す" 'off && gone && none seifuku shifuku && [ "$(cat "$O/Assets/$(D henshin)/Hitohako.prefab")" = "prefab henshin" ] && no_tool && [ "$(plain)" = "$was" ]'
}
s_swap() {
new swap ok; ship; go; done_n 1; echo mine > "$O/Assets/$(D seifuku)/Hitohako.prefab"; echo v2 > "$C/k/hitohako/$(D henshin)/v2"; kit "$C/kit2.tgz"; use_kit "$C/kit2.tgz"; ok "決めた sha256 が変わったら、新しい一式を待つ" 'until_ "[ \$(grep -c 一式と計画が届くのを待っています $C/log) -ge 1 ]" && until_ "state kit" && [ "$(calls)" = "$B3" ]'
put "$C/kit2.tgz" kit.tgz; ok "手が入っていない着は、外して組み立て直す。本人が手を入れた着は外さない" 'until_ "[ \"\$(calls)\" = \"$B3 build:henshin build:shifuku\" ]" && until_ "state idle" && [ -e "$O/Assets/$(D henshin)/v2" ] && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.prefab")" = mine ] && grep -q 手が入っている "$C/log"'; off
}
s_retool() { # 検査の道具（HitohakoStage.cs）を直して、番号を変えて出す。前の道具で撮った表紙を送らないように、組み立て直す
new retool ok; ship; go; done_n 1; echo "// v2" >> "$C/one/HitohakoStage.cs"; touch "$C/t"; echo retool2 > "$C/one/id"; ok "検査の道具が変わると、頼まなくても、手が入っていない着を全部外して組み立て直し、表紙も撮り直す。一式と計画は届け直さない" 'until_ "[ \"\$(calls)\" = \"$B3 $B3\" ]" && until_ "[ \"\$(cat $S/state/retool2/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && for i in henshin seifuku shifuku; do [ "$M/$i/thumb.png" -nt "$C/t" ] && grep -qx "// v2" "$C/tool.build.$i" || return; done && [ "$(plain)" = "$was" ] && no_tool'
echo retool3 > "$C/one/id"; ok "道具が前と同じなら、番号を変えて始め直しても、組み立て直さない" 'until_ "[ \"\$(cat $S/state/retool3/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "$B3 $B3" ]'
plan '2 update'; ok "組み立て直した3着は、そのまま送れる" 'until_ "[ \"\$(cat $S/state/retool3/*.last)\" = 2 ]" && until_ "state idle" && [ "$(calls)" = "$B3 $B3 update:henshin,seifuku,shifuku" ] && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'; off
new retoolkeep ok one; ship; go; done_n 1; plan '2 update'; done_n 2; k=$(kept henshin); echo mine > "$O/Assets/$(D seifuku)/Hitohako.prefab"; plan '3 build'; done_n 3; rm -f "$S/in/plan"; echo "// v2" >> "$C/one/HitohakoStage.cs"; echo retoolkeep2 > "$C/one/id"; ok "検査の道具が変わっても、もう送った着と、本人が手を入れた着は作り直さない" 'until_ "[ \"\$(cat $S/state/retoolkeep2/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku build:shifuku" ] && [ "$(kept henshin)" = "$k" ] && [ "$(cat "$O/Assets/$(D seifuku)/Hitohako.prefab")" = mine ] && [ "$(grep -c "作り直しません" "$C/log")" = 2 ]'; off
}
s_swapup() { # 着の一覧（送る名前）は一式と一緒に変わる。前の一式で組み立てた着を、新しい名前で送ってしまわないように
new swapup ok; ship; go; done_n 1; echo v2 > "$C/k/hitohako/$(D henshin)/v2"; kit "$C/kit2.tgz"; plan '1 update'; use_kit "$C/kit2.tgz"; until_ 'state kit'; put "$C/kit2.tgz" kit.tgz; t="$S/state/swapup/$(cut -c1-8 "$C/one/kit.txt").last"
ok "一式が新しくなった後、組み立て直す前に更新の段を頼まれても、前の一式で組み立てた着は送らない" 'until_ "[ \"\$(cat $t 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "$B3" ] && [ "$(grep -c "いまの一式で組み立てた物ではないので送れません" "$C/log")" = 3 ]'
plan '2 build'; until_ '[ "$(cat "$t")" = 2 ]'; plan '3 update'; ok "組み立て直せば送れる" 'until_ "[ \"\$(cat $t)\" = 3 ]" && until_ "state idle" && [ "$(calls)" = "$B3 $B3 update:henshin,seifuku,shifuku" ] && [ -e "$O/Assets/$(D henshin)/v2" ]'; off
}
s_none() {
local f; for f in id sets.tsv kit.txt; do new "none${f%%.*}" ok; rm "${C:?}/one/$f"; go; ok "$f が無ければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'; done
new nonebad ok; printf 'henshin\t../x\ta\tMedium\tm\n' > "$C/one/sets.tsv"; go; ok "一覧の場所の名前がおかしければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'
}
s_start() {
local START=6; new start ok; ship; go; ok "起動してすぐは、一式があっても流さない（本人の Hub が先）" 'until_ "state wait" && sleep 1.5 && [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = "$B3" ]'; off
}
s_late() {
new late ok; go; until_ 'state kit'; echo 1 > "$S/state/late/first"; ship; ok "3日を過ぎたら、一式と依頼があっても流さない" 'until_ "state rest" && plan "2 build" && sleep 0.8 && [ ! -s "$C/calls" ]' # 待つ代わりに、始めた時刻を昔にする
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、期限は延びない" 'until_ "[ \$(grep -c もう流しません $C/log) -ge 2 ]" && sleep 0.5 && state rest && [ ! -s "$C/calls" ]'; off; ok "期限の後も片付く" gone
}

# ---- 更新の段（vrchat-update-spec 8節）
s_early() {
new early fail; plan '1 update'; ship; go; ok "検査の前に頼まれても、送らない" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(grep -c "検査が済んでいないので送れません" "$C/log")" = 3 ] && grep -q "そろっていない着があるので、どの着も送りません" "$C/log"'
plan '2 build'; done_n 2; plan '3 update'; ok "検査に通っていなければ、送らない" 'done_n 3 && [ "$(calls)" = "$B3" ] && clean'; off
}
s_update() {
new update ok; ship; go; done_n 1; plan '2 update'; ok "頼むと、画面あり・本人の設定で、Unity を1回だけ開いて3着を渡す" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "update:henshin,seifuku,shifuku gpu" ] && ! grep -q -- --batchmode "$C/args.update" && grep -qx "HOME=$A" "$C/env.update" && [ "$(res 2 update/end)" = "ok 更新した 全部" ] && grep -qx "using Kit = $(D henshin);" "$C/tool.update" && grep -qx "Assets/HitohakoUpdate/Editor/HitohakoLine.cs" "$C/files.update" && grep -qx "Assets/HitohakoUpdate/Editor/HitohakoUpdate.cs" "$C/files.update"'
ok "表紙は検査の時に撮った物を、計画は受け取った物を渡す" 't=$(sed -n "s/^HITOHAKO_STATE=//p" "$C/env.update"); [ "$(cat "$t/shifuku/thumb.png")" = "hyoushi shifuku" ] && t=$(sed -n "s/^HITOHAKO_PLANS=//p" "$C/env.update") && cmp -s "$t" "$C/plans.json"'
ok "送った後も、前からあったファイル（いまの版も）と、検査した材質は同じ。場面に入った更新先の ID は残る" '[ "$(plain)" = "$was" ] && for i in henshin seifuku shifuku; do [ "$(cat "$O/Assets/$(D $i)/Hitohako.prefab")" = "prefab $i" ] && [ ! -e "$O/Assets/$(D $i)/dry.mat" ] && grep -qx "saved $i" "$(sc $i)" || return; done; no_tool && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'
ok "結果に、計画ごとの印と計画が入る" '[ "$(res 2 send/p-seifuku-1/result | cut -f1,2)" = "ok	p-seifuku-1" ] && [ "$(res 2 plans.json | sha256sum)" = "$(sha256sum < "$C/plans.json")" ]'
plan '3 update'; ok "同じ計画では、2回目は送らない" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ] && [ "$(grep -c "もう送りません" "$C/log")" = 3 ]'
kill $pid; wait $pid 2>/dev/null; echo update2 > "$C/one/id"; go; until_ "[ -d $S/state/update2 ]"; until_ 'state idle'; plan '7 update'; ok "番号を変えて始め直しても、送らない・組み立て直さない" 'until_ "[ \"\$(cat $S/state/update2/*.last)\" = 7 ]" && until_ "state idle" && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ]'; off; ok "片付けた後も、場面に入った ID は残る。印と計画は残らない" 'gone && grep -qx "saved seifuku" "$(sc seifuku)"'
}
s_rest() {
new rest ok one; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 update'; ok "1体目の後に「あとにする」: 残りの着は、検査した時のまま（場面に入った ID も消える）" 'done_n 2 && [ "$(kept seifuku shifuku)" = "$k" ] && grep -qx "saved henshin" "$(sc henshin)" && [ "$(jq -r .updated "$S/out/status.json")" = henshin=ok ]'
k=$(kept henshin); echo ok > "$C/update"; plan '3 update'; ok "その後に頼むと、残りの2着だけ。先に送った着は、場面も材質も変わらない" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:seifuku,shifuku" ] && [ "$(kept henshin)" = "$k" ] && [ "$(plain)" = "$was" ]'; off
new same ok same2; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 update'; ok "2体目が前のままで止まったら、2体目の場面は検査した時の中身へ戻す" 'done_n 2 && [ "$(kept seifuku shifuku)" = "$k" ] && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=unchanged" ] && [ -z "$(jq -r .unsure "$S/out/status.json")" ]'
echo ok > "$C/update"; plan '3 update'; ok "前のままだった体は、同じ計画では送り直さない。残りの1着だけ" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:shifuku" ]'
plans "$C/plans2.json" 2; use_plans "$C/plans2.json"; until_ 'grep -q 新しい中身で始め直します "$C/log"'; until_ 'state kit'; put "$C/plans2.json" plans.json; until_ 'state idle'; ok "新しい計画にすると、また送れる（前の版を送らないよう、組み立てた物は同じかを見る）" 'plan "4 update"; until_ "[ \"\$(cat $S/state/same/*.last)\" = 4 ]" && until_ "state idle" && grep -q "henshin: 検査の後に" "$C/log" && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:shifuku" ]'; off
}
s_changed() {
new changed ok; ship; go; done_n 1; cp -p "$(sc seifuku)" "$C/n"; echo x >> "$(sc seifuku)"; plan '2 update'; ok "検査の後に場面が変わった着が1つでもあれば、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3" ] && [ "$(grep -c 変わっているので送れません "$C/log")" = 1 ]'
cp -p "$C/n" "$(sc seifuku)"; echo x > "$O/Assets/$(D shifuku)/new.mat"; plan '3 update'; ok "物が増えた着があっても、どの着も送らない" 'done_n 3 && [ "$(calls)" = "$B3" ]'
rm "$O/Assets/$(D shifuku)/new.mat"; plan '4 update'; ok "検査した時の中身と同じに戻れば送る" 'done_n 4 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ]'; off
}
s_retry() {
local m; for m in early later; do new "retry$m" ok $m; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "送らずに終わったら（$m）、書き換わった場面と材質を、検査した時の中身へ戻す" 'done_n 2 && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
echo ok > "$C/update"; plan '3 update'; ok "その後、頼み直せば送れる（$m）" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && grep -q saved "$(sc shifuku)"'; off; done
}
s_temps() { # 書き出しの試しが失敗した時に残る、SDK と NDMF の一時の物
local g f; new temps ok temps; g="$O/Packages/nadena.dev.ndmf"; ship; go; done_n 1; plan '2 update'; ok "書き出しの試しが失敗したら、残った一時の物を、入れ物ごと外す。知らない物は消さずに知らせる" 'done_n 2 && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && ! ls "$O/Assets/"prefab-id-* > /dev/null 2>&1 && [ -e "$O/Assets/added.asset" ] && [ "$(res 2 update/added.txt)" = Assets/added.asset ] && [ "$(plain)" = "$was" ]'; off
new tempsold ok temps; g="$O/Packages/nadena.dev.ndmf"; mkdir -p "$g/__Generated/kara"; echo old > "$g/__Generated.meta"; f="$O/Assets/prefab-id-v1_avtr_0000-bbbb_99.prefab"; echo mine > "$f"; was=$(plain); ship; go; done_n 1; plan '2 update'; ok "前からあった同じ名前の形の物と、前からあった入れ物（札の無い空の物も）は残す" 'done_n 2 && [ "$(cat "$f")" = mine ] && [ -d "$g/__Generated" ] && [ "$(cat "$g/__Generated.meta")" = old ] && [ "$(ls "$g/__Generated")" = kara ] && [ "$(plain)" = "$was" ]'; off
new tempsfail ok temps; f="$O/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab"; touch "$C/failrm"; ship; go; done_n 1; plan '2 update'; ok "一時の物を消せない時は、消したと書かず、「増えた物」に書く" 'done_n 2 && [ -e "$f" ] && [ -e "$f.meta" ] && [ "$(res 2 update/added.txt | xargs)" = "Assets/added.asset ${f#"$O/"} ${f#"$O/"}.meta" ]'
rm "$C/failrm"; plan '3 build'; ok "消せるようになった後の回が、それを外す。知らない物は残す" 'done_n 3 && [ ! -e "$f" ] && [ ! -e "$f.meta" ] && [ -e "$O/Assets/added.asset" ] && grep -q "外しました（2 個）" "$C/log"'; off
}
s_sweep() { # 前の番号の時に残した一時の物（結果の added.txt に書いてある）は、番号を変えて始める時と、依頼を流す時に外す
local g q0 t p m f now had='find "$g" "$O/Assets/"prefab-id-* -type f -printf "%p %s %T@\n" | sort'; eval "$(sed -n '/^temps() {/p' "$T/bin/unity")"
leftover() { # 2分前にこちらの Unity が残した6個・前からあった1個（記録に無い）・こちらの Unity が終わった後に本人の側でできた1個（記録にはある）
  g="$O/Packages/nadena.dev.ndmf"; q0="$O/Assets/prefab-id-v1_avtr_0000"; p=$O; t="$C/t/x-2/update"; mkdir -p "$t"; temps; find "$g"/__Generated* "$q0"-aaaa* -type f -exec touch -d '-2 minutes' {} +; echo mae > "$q0-cccc_7.prefab"; touch -d '-2 minutes' "$q0-cccc_7.prefab"; echo failed > "$t/end"; touch -d '-1 minute' "$t/end"; echo ato > "$q0-dddd_8.prefab"
  (cd "$O" && find Packages/nadena.dev.ndmf Assets/prefab-id-v1_avtr_0000-aaaa* Assets/prefab-id-v1_avtr_0000-dddd* -type f | sort) > "$t/added.txt"; (cd "$O" && find Assets Packages ProjectSettings -type f -printf '%H/%P\t%s\t%T@\n' | sort) > "$t/after.txt"; tar -C "$C/t" -cf "$S/out/x-2.tar" x-2; }
new sweep ok; ship; go; done_n 1; leftover; echo more >> "$q0-aaaa_012345.prefab.meta"; echo sweep2 > "$C/one/id"
ok "番号を変えて始め直すと、前に残した一時の物だけを外す。その後で変わった物・前からあった物・こちらの Unity が終わった後にできた物は残す" 'until_ "grep -q 一時の物を外しました $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ ! -e "$q0-aaaa_012345.prefab" ] && [ -e "$q0-aaaa_012345.prefab.meta" ] && [ "$(cat "$q0-cccc_7.prefab" "$q0-dddd_8.prefab" | xargs)" = "mae ato" ] && grep -q "外しました（5 個）" "$C/log" && until_ "[ ! -e $S/.sweep ]"'; off
new sweepopen ok; ship; go; done_n 1; leftover; was="$(eval "$had")"; touch "$C/opensweep"; echo sweepopen2 > "$C/one/id"
ok "外している間に本人が Unity を開いたら、1つも外さずに元へ戻す（中身も時刻も同じ）" 'until_ "grep -q 元のまま残します $C/log" && until_ "[ ! -e $S/.sweep ]" && [ "$(eval "$had")" = "$was" ] && [ "$(wc -l <<< "$was")" = 8 ] && ! grep -q 一時の物を外しました "$C/log"'
kill "$(cat "$C/owner")"; plan '9 build'; ok "本人が閉じた後、次の依頼を流す時に外す" 'until_ "grep -q 一時の物を外しました（6 $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ "$(ls "$O/Assets" | grep -c ^prefab-id-)" = 2 ]'; off
new sweepclash ok; ship; go; done_n 1; leftover; echo "$q0-aaaa_012345.prefab" > "$C/opensweep"; echo sweepclash2 > "$C/one/id"
ok "戻す場所に、本人の側の新しい物ができていたら、それを残し、外した物は控えに置く" 'until_ "grep -q 控えに残します $C/log" && [ "$(cat "$q0-aaaa_012345.prefab")" = owner ] && [ "$(cat "$S"/backup.kept/*-temp/Assets/*.prefab)" = temp ] && [ -e "$q0-aaaa_012345.prefab.meta" ] && [ -e "$g/__Generated.meta" ] && [ -e "$g/__Generated/a (Clone)/_assets/assets 1.asset" ] && ! grep -q 一時の物を外しました "$C/log"'; kill "$(cat "$C/owner")"; off
for m in open clash; do new "sweepcut$m" ok; ship; go; done_n 1; leftover; was="$(eval "$had")"; touch "$C/cutsweep"; echo "sweepcut2$m" > "$C/one/id"; until_ '[ -e "$C/cut" ]'; now="$(eval "$had")"; stop_pod; open_owner; [ $m = open ] || while IFS= read -r f; do [ -e "$f" ] || { echo owner > "$f"; break; }; done < <(cut -d' ' -f1-2 <<< "$was" | sed 's/ [0-9]*$//'); go
if [ $m = open ]; then ok "外している途中で Pod が落ちたら、次に始まった時に、移した物を元へ戻す（その間に本人が Unity を開いていても。中身も時刻も同じ）" '[ "$(wc -l <<< "$now")" = 6 ] && until_ "grep -q 元へ戻します $C/log" && until_ "state yield" && [ ! -e "$S/.sweep" ] && [ "$(eval "$had")" = "$was" ] && ! grep -q 一時の物を外しました "$C/log"'
  kill $owner; plan '9 build'; ok "本人が閉じた後、次の依頼を流す時に、改めて外す" 'until_ "grep -q 一時の物を外しました（6 $C/log" && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && [ "$(ls "$O/Assets" | grep -c ^prefab-id-)" = 2 ]'
else ok "落ちている間に、同じ場所へ本人の側の新しい物ができていたら、それを残し、移した物は控えに置く" 'until_ "grep -q 控えに残します $C/log" && until_ "state yield" && [ ! -e "$S/.sweep" ] && [ "$(cat "$f")" = owner ] && [ "$(cat "$S"/backup.kept/*-temp/"${f#"$O/"}")" = temp ] && [ "$(find "$S"/backup.kept/*-temp -type f | wc -l)" = 1 ] && [ "$(eval "$had" | wc -l)" = 8 ]'; kill $owner; fi; off; done
}
s_retrynew() { # 番号を変えて始め直すと、残っている同じ依頼がもう一度流れる
new retrynew ok early; ship; go; done_n 1; plan '2 update'; done_n 2; echo ok > "$C/update"; echo retry2 > "$C/one/id"; ok "番号を変えて始め直しても、1つの計画で送るのは1回だけ" 'until_ "[ -e $N/p-shifuku-1/result ]" && until_ "state idle" && sleep 0.5 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && [ "$(grep -c saved "$(sc henshin)")" = 1 ]'; off
}
s_lost() {
new lost ok cut2; ship; go; done_n 1; k=$(kept shifuku); plan '2 update'; done_n 2; ok "2体目の途中で切れたら、1体目は済み、2体目は場面に入った ID を消さない、3体目は検査した時のまま" '[ -e "$N/p-henshin-1/result" ] && grep -q "saved seifuku" "$(sc seifuku)" && [ -e "$N/p-seifuku-1/sending" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ ! -e "$N/p-shifuku-1/sending" ] && [ "$(kept shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && [ "$(jq -r .unsure "$S/out/status.json")" = seifuku ]'
ok "その時の結果の行は「要確認」で、成否が分からない2体目だけを書く（記録にも、結果の中の end にも）" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: 要確認 Unity が途中で終わった"*"体がある: $(title seifuku)。印は残した"* ]] && [[ "$l" != *変身後* ]] && [[ "$l" != *私服* ]] && [ "$(tar -xOf "$S"/out/*-2.tar --wildcards "*/update/end")" = "${l#*: }" ]'
h=$(kept henshin); echo unknown > "$C/verify"; plan '3 update'; ok "その次は、2体目を読むだけ。分からなければ印を残し、3体目も送らない" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:seifuku" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ ! -e "$N/p-shifuku-1/sending" ]'
plan '4 update'; ok "分からない間は、何度頼まれても読むだけ" 'done_n 4 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:seifuku verify:seifuku" ] && [ ! -e "$N/p-shifuku-1/sending" ]'
echo absent > "$C/verify"; plan '5 update'; done_n 5; ok "前のままと分かったら、2体目の場面を検査した時の中身へ戻す。1体目は変わらない" '[ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && ! grep -q saved "$(sc seifuku)" && [ "$(kept henshin)" = "$h" ]'; echo ok > "$C/update"; plan '6 update'; ok "分かった後だけ、残りの3体目を送る" 'done_n 6 && [ "$(tail -n1 "$C/calls")" = "update:shifuku gpu" ] && grep -qx "saved shifuku" "$(sc shifuku)"'; off
}
s_died() {
new died ok crash; ship; go; done_n 1; plan '2 update'; done_n 2; ok "番を待つ間に Unity が落ちた: まだ何も送っていないので「要確認」とは書かない。前からあったファイルは戻す" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: Unity が途中で終わった"* ]] && [[ "$l" != *要確認* ]] && [ "$(jq -r .unsure "$S/out/status.json")" = "" ] && [ "$(plain)" = "$was" ] && no_tool'
echo ok > "$C/update"; plan '3 update'; ok "次に頼むと、同じ体から送る" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'; off
}
s_lostok() {
new lostok ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; plan '3 update'; ok "2体目が届いていたと分かったら、場面の ID はそのまま残す" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:seifuku" ] && [ "$(cut -f1 "$N/p-seifuku-1/result")" = ok ] && grep -q "saved seifuku" "$(sc seifuku)"'; off
}
s_lostmine() {
new lostmine ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo owner >> "$(sc seifuku)"; echo absent > "$C/verify"; plan '3 update'; ok "読み直しの前に本人が場面に手を入れていたら、前のままと分かっても戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && grep -qx owner "$(sc seifuku)"'; off
}
s_lostpod() {
new lostpod ok wait; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; go; ok "1体目を送っている間に Pod が落ちたら、次は読むだけで、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:henshin" ] && [ -e "$N/p-henshin-1/result" ] && [ ! -e "$N/p-seifuku-1/sending" ]'; echo ok > "$C/update"; plan '3 update'; ok "成否が分かった後に頼めば、残りの着を送る" 'done_n 3 && [ "$(tail -n1 "$C/calls")" = "update:seifuku,shifuku gpu" ]'; off
}
s_lostoff() {
new lostoff ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; off; ok "成否が分からないまま外されたら、印と計画だけは残す" '[ -e "$N/p-seifuku-1/sending" ] && [ -e "$N/p-henshin-1/result" ] && [ "$(ls "$S" | xargs)" = "mark plans.json send" ] && [ -s "$(sc shifuku)" ]'
}
s_stray() {
new stray ok; ship; go; done_n 1; mkdir -p "$N/p-kani-9"; echo t > "$N/p-kani-9/sending"; plan '2 update'; ok "いまの計画に無い送信の成否が分からないままなら、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3" ] && grep -q "どの着も送りません: p-kani-9" "$C/log"'; echo ok > "$N/p-kani-9/result"; plan '3 update'; ok "その結果が決まれば送れる" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ]'; off
}
s_verifyoff() {
new verifyoff ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; echo wait > "$C/verify"; plan '3 update'; until_ '[ -e "$C/waiting.verify" ]'; ok "読むだけの段の途中で外されたら、待たずに閉じて、印と計画だけを残す" 'off && [ -e "$N/p-seifuku-1/sending" ] && [ ! -e "$N/p-seifuku-1/result" ] && [ "$(ls "$S" | xargs)" = "mark plans.json send" ] && [ "$(plain)" = "$was" ]'
}
s_queue() {
new queue ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; plan '2 update'; touch "$C/go.build"; ok "組み立ての途中で更新の段を頼まれたら、残りの着を組み立ててから送る" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ] && [ "$(cat "$S/state/queue/"*.last)" = 2 ] && ls "$S/out"/*-1-shifuku.tar >/dev/null'; off
}
s_waiting() {
new waiting ok wait; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
mv "$C/one" "$C/away"; ok "1体目を送っている間に外されても、その体が終わるまで閉じない" 'until_ "[ -e $S/res/*/update/stop ]" && sleep 1.5 && kill -0 $pid && [ ! -e "$N/p-henshin-1/result" ]'; touch "$C/go.update"; ok "その体が終わったら、次の体を始めずに片付ける" 'until_ "! kill -0 $pid 2>/dev/null" && gone && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ] && grep -qx "saved henshin" "$(sc henshin)" && [ "$(kept seifuku shifuku)" = "$k" ]'
}
s_gate() {
local BOOT=2; new gateoff ok gate; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "本人が押すのを待つ間は、期限無しで待ち続ける" 'until_ "grep -q 本人の操作待ち $C/log" && sleep 3 && kill -0 $pid && state update'; ok "待つ間に、案内の窓と SDK の窓の写しを受け口で見られる" '[ "$(cat "$S/out/gate.png")" = mado ] && [ "$(cat "$S/out/gate.png.sdk.png")" = sdk ]'; off; ok "その間に外されたら、何も送らずに閉じ、前からあったファイルと検査した着は元のまま" 'gone && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
new gatepod ok gate; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; stop_pod; echo ok > "$C/update"; go; ok "待つ間に Pod が落ちたら、何も送っていないので、最初からやり直す" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && [ "$(plain)" = "$was" ] && [ "$(grep -c saved "$(sc henshin)")" = 1 ]'; off
}
s_sets() {
new sets ok gate; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; sed -i '1s/$/。書き直した文/' "$C/one/sets.tsv"; ok "待つ間に一覧の文が変わったら、何も送らずに閉じて、新しい中身で始め直す" 'until_ "grep -q 新しい中身で始め直します $C/log" && until_ "state idle" && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ] && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ]'
echo ok > "$C/update"; plan '3 update'; ok "頼み直せば、新しい文を渡して送る" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && t=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.update") && grep -q 書き直した文 "$t"'; off
}
s_hang() {
local BOOT=2; new hang ok hang; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "更新の道具が動き始めなければ、決めた時間で閉じて元に戻す" 'done_n 2 && grep -q 動き始めない "$C/log" && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'; off
}
s_frozen() { # Unity が固まった（道具の中の時計も止まるので、外から見る）
local HANG=3; new frozen ok frozen; ship; go; done_n 1; plan '2 update'; ok "送信の途中で Unity が固まったら、決めた時間で止める。送信中の印は残し、ほかは元に戻す" 'done_n 2 && grep -q "update: Unity が固まっている" "$C/log" && [ -e "$N/p-henshin-1/sending" ] && [ ! -e "$N/p-henshin-1/result" ] && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ] && [ "$(plain)" = "$was" ] && no_tool'
echo frozen > "$C/verify"; plan '3 update'; ok "読むだけの段で固まっても、同じように止める。印は残る" 'done_n 3 && grep -q "verify: Unity が固まっている" "$C/log" && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ] && [ "$(plain)" = "$was" ] && no_tool'
ok "どちらの結果の行も「要確認」で、成否が分からない体を書く" '[ "$(grep -cE "(update|verify) の結果（.*）: 要確認 Unity が途中で終わった.*体がある: $(title henshin)。印は残した" "$C/log")" = 2 ]'
echo absent > "$C/verify"; plan '4 update'; ok "次も読むだけで、もう送らない" 'done_n 4 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:henshin verify:henshin" ] && [ "$(cut -f1 "$N/p-henshin-1/result")" = unchanged ]'; off
}
s_alive() {
local HANG=2; new alive ok alive; ship; go; done_n 1; plan '2 update'; until_ '[ -e "$C/waiting.update" ]'; ok "画面のコマが動いている間は、決めた時間を過ぎて本人を待っても、止めない" 'sleep 5 && kill -0 $pid && state update && ! grep -q 固まっている "$C/log"'; touch "$C/go.update"; ok "その後に本人が押した分の結果を受け取る" 'done_n 2 && [ "$(jq -r .updated "$S/out/status.json")" = "henshin=ok seifuku=ok shifuku=ok" ]'; off
}
s_plans() { # 計画（更新先の ID が入る）は、一式と同じく sha256 と中身を照合する
new plans ok; put "$C/kit.tgz" kit.tgz; go; ok "一式だけでは始めない" 'until_ "grep -q 一式を受け取りました $C/log" && until_ "state kit" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo '{}' > "$C/x"; put "$C/x" plans.json; ok "sha256 が違う計画は使わない" 'until_ "grep -q 届いた計画の中身が違う $C/log" && [ ! -s "$C/calls" ]'; put "$C/plans.json" plans.json; ok "正しい計画が届いたら始める" 'done_n 1 && [ "$(calls)" = "$B3" ] && grep -q "計画を受け取りました（3体）" "$C/log"'; off
local e n=0; for e in '.plans[1].folder = "Assets/HitohakoSeifuku"' '.plans[1].scene = "Assets/Scenes/HitohakoSeifuku.unity"' '.plans[0].names[1] = "ひとはこ 別の名前"' '.plans[2].state = "/tmp/x"' '.plans[1].id = .plans[0].id' '.plans[1].planId = .plans[0].planId' '.plans[1].series = .plans[0].series' '.plans |= .[:2]' '.plans |= [.[1], .[0], .[2]]' '.plans[0].id = "avtr_1"' '.plans[0].planId = "../x"' '.plans[0].checker = "X.Check"' '.plans[0].name = "別の今の名前"'; do
n=$((n + 1)); new "badplan$n" ok; jq "$e" "$C/plans.json" > "$C/y" && mv "$C/y" "$C/plans.json"; use_plans "$C/plans.json"; ship; go; ok "着の一覧と合わない計画は使わない: $e" 'until_ "grep -q 着の一覧と合わない $C/log" && until_ "state kit" && [ ! -s "$C/calls" ]'; off; done
}

# ---- 本人が先（本人の Unity 役が、ほかの場面からも見えるので、1つずつ流す）
s_owner() {
new owner ok; open_owner; ship; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo wait > "$C/build.henshin"; kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && until_ "[ -e $C/waiting.build ]" && [ "$(calls)" = build:henshin ]'
open_owner; touch "$C/go.build"; ok "1着目の組み立ての間に本人が開いたら、2着目の前で待つ" 'until_ "state yield" && sleep 1 && [ "$(calls)" = build:henshin ] && [ -s "$(sc henshin)" ]'; kill $owner; ok "閉じたら、2着目から続ける" 'done_n 1 && [ "$(calls)" = "$B3" ]'
open_owner; until_ 'state yield'; plan '2 update'; ok "本人の Unity が開いている間は、頼まれても送らない" 'sleep 1; [ "$(calls)" = "$B3" ]'; kill $owner; ok "閉じたら送る" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku" ]'
open_owner; until_ 'state yield'; off; ok "外す時、本人の Unity は動いたまま" 'gone && kill -0 $owner'; kill $owner
}
s_edge() {
new edge ok; touch "$C/openowner"; ship; go; ok "見た後、始める直前に本人が開いたら、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/state/edge/"*.last 2>/dev/null)" ]'; kill "$(cat "$C/owner")"; ok "閉じたら、同じ着から組み立てる" 'done_n 1 && [ "$(calls)" = "$B3" ]'; off
}
s_during() {
local m; for m in open save; do new "during$m" ok; r=$(rest); f="$O/Assets/a b.png"; [ $m = save ] && echo "$f" > "$C/opencp" || echo > "$C/opencp"; ship; go; ok "始める前の控えを取る間に本人が開いたら（$m）、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/state/${C##*/}/"*.last 2>/dev/null)" ] && no_tool'
echo owner > "$f"; kill "$(cat "$C/owner")"; ok "閉じたら1着目から組み立てる。本人が保存した直しは消えない（$m）" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(cat "$f")" = owner ] && [ "$(rest)" = "$r" ]'; off; done
}
s_busy() {
new busybuild ok; r=$(rest); echo busy > "$C/build.seifuku"; ship; go; ok "2着目で本人に先に開かれて、こちらが開けなかったら、本人が保存した直しを控えで消さない。道具と2着目の物は外して待つ。外した物は消さずに残す" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && none seifuku && [ "$(calls)" = "build:henshin build:seifuku" ] && [ "$(cat "$S/backup.kept/"*-seifuku/$(D seifuku)/Hitohako.fbx "$S/backup.kept/"*-seifuku/$(D seifuku).meta | xargs)" = "fbx seifuku guid seifuku" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、2着目から続ける" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
new busyup ok busy; r=$(rest); ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 update'; ok "更新の段で本人に先に開かれたら、「もう開いています」の窓のまま待たず、閉じて譲る。直しは消えない" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ ! -e "$M/henshin/sending" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、更新の段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_brief() { # こちらが閉じている間に本人の方も閉じると、その後に見ても、先に開かれていた事が分からない
local QUIET=4; new briefbuild ok; r=$(rest); echo brief > "$C/build.seifuku"; ship; go; ok "本人が先に開いて、すぐ閉じた時も、閉じて決めた時間がたつまでは始めない" 'until_ "state yield" && ! pgrep -f "^/opt/unity/Editor/Unity" >/dev/null && sleep 1.5 && state yield && [ "$(calls)" = "build:henshin build:seifuku" ]'
ok "本人が先に開いて直しを保存し、こちらが閉じている間に閉じても、直しを控えで消さない。2着目から続ける" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
new briefup ok brief; r=$(rest); ship; go; done_n 1; plan '2 update'; ok "更新の段でも同じ。直しを消さずに、更新の段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku update:henshin,seifuku,shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
}
s_after() { # 同じプロジェクトは2つの Unity で開けないので、こちらの Unity が動いている間は、本人は保存できない。閉じた後なら保存できる
new after dirty; r=$(rest); echo "$O/Assets/a b.png" > "$C/after"; ship; go; ok "こちらの Unity が閉じた直後に本人が保存した物は、控えで戻さない（ほかの物は戻す）" 'done_n 1 && [ "$(calls)" = "$B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && [ "$(res 1-seifuku build/owner.txt)" = "Assets/a b.png" ] && ! res 1-seifuku build/restored.txt | grep -q "a b.png" && res 1-seifuku build/restored.txt | grep -qx Assets/csc.rsp && no_tool && [ "$(cat "$S/backup.kept/"*-owner/"Assets/a b.png" | head -n1)" = png ]'; off
}
s_afternew() {
local f; new afternew ok; echo wait > "$C/build.seifuku"; f="$O/Assets/$(D henshin)/mine.mat"; ship; go; until_ '[ -e "$C/waiting.build" ]'; echo "$f" > "$C/after"; touch "$C/go.build"; ok "その時に、組み立ての済んだ着へ本人が足した物は、消さない" 'done_n 1 && [ "$(cat "$f")" = owner ] && res 1-seifuku build/added.txt | grep -qx "${f#"$O/"}"'; plan '2 update'; ok "その着は検査した時と違うので、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3" ] && [ "$(cat "$f")" = owner ]'; off
}
s_afterfail() {
new afterfail ok; echo fail > "$C/build.seifuku"; echo "$O/Assets/$(D seifuku)/mine.mat" > "$C/after"; ship; go; ok "組み立てが通らずに外す着に、本人が手を入れていたら、消さずに移す" 'done_n 1 && none seifuku && [ "$(cat "$S/backup.kept/"*-seifuku/$(D seifuku)/mine.mat)" = owner ] && no_tool'; off
new afterok ok; echo "$O/Assets/$(D seifuku)/mine.mat" > "$C/after"; ship; go; ok "組み立ては通っても、閉じた直後に手が入った着は、検査が済んだ事にしない" 'done_n 1 && none seifuku && [ ! -e "$M/seifuku/built" ] && [ "$(cat "$S/backup.kept/"*-seifuku/$(D seifuku)/mine.mat)" = owner ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ]'; off
}
s_afterlost() {
local f; new afterlost ok cut2; ship; go; done_n 1; f=$(sc seifuku); echo "$f" > "$C/after"; plan '2 update'; done_n 2; rm "$C/after"; echo absent > "$C/verify"; plan '3 update'; ok "成否が分からないまま閉じた直後に、本人が直した場面は、前のままと分かっても戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && [ "$(cat "$f")" = owner ]'; off
new afterverify ok cut2; ship; go; done_n 1; plan '2 update'; done_n 2; f=$(sc seifuku); echo "$f" > "$C/after"; echo absent > "$C/verify"; plan '3 update'; ok "読むだけの段が閉じた直後に直した場面も、戻さない" 'done_n 3 && [ "$(cut -f1 "$N/p-seifuku-1/result")" = unchanged ] && [ "$(cat "$f")" = owner ]'; off
}
s_afterstuck() {
new afterstuck dirty; r=$(rest); touch "$C/failcp"; ship; go; done_n 1; rm "$C/failcp"; echo owner > "$O/Assets/a b.png"; plan '2 build'; ok "控えから戻せなかった後に、見ていない間に本人が直した物も、次の回で戻さない（ほかの物は戻す）" 'done_n 2 && [ "$(calls)" = "build:henshin $B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_worker() {
new worker ok; echo worker > "$C/build.henshin"; echo ghost > "$C/build.seifuku"; ship; go; ok "こちらの Unity が起こした手伝いのプロセスは、印が無くても、一瞬だけ離れて残っても、本人の Unity と取り違えない" 'done_n 1 && [ "$(calls)" = "$B3" ] && ! grep -q 先に開いた "$C/log"'; off
}
s_stuck() {
new stuck dirty; touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある時は、控えを残す）" '[ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log"'; rm "$C/failcp"
open_owner; until_ 'state yield'; echo owner > "$O/Assets/a b.png"; kill $owner; plan '2 build'; ok "その後に本人が直した物は、次の回でも控えで消さない。控えは残す" 'done_n 2 && [ "$(calls)" = "build:henshin $B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ]'; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}
s_stucklost() {
new stucklost ok lostdirty; ship; go; done_n 1; touch "$C/failcp"; plan '2 update'; done_n 2; ok "送っている間に Unity が落ち、前からあったファイルも控えから戻せなかった: それでも結果の行に「要確認」と、どの体かを書く。控えは残す" 'l=$(grep -o "update の結果.*" "$C/log") && [[ "$l" == "update の結果（henshin seifuku shifuku）: 要確認 Unity が途中で終わった"*"体がある: $(title henshin)。印は残した"* ]] && grep -q 戻せないファイル "$C/log" && [ -e "$S/backup.ok" ] && [ -e "$N/p-henshin-1/sending" ] && [ "$(jq -r .unsure "$S/out/status.json")" = henshin ]'
rm "$C/failcp"; plan '3 update'; ok "控えから戻せるようになった次の回は、1体目を読むだけ" 'done_n 3 && [ "$(calls)" = "$B3 update:henshin,seifuku,shifuku verify:henshin" ]'; off
}
s_cutowner() {
new cutowner ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "途中で切れた後に本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/HitohakoUpdate" ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ] && [ "$(calls)" = "build:henshin build:seifuku" ]'; kill $owner; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}

par=(s_build6 s_onebad s_pickbuild s_there s_full s_cut s_running s_swap s_retool s_swapup s_none s_start s_late s_early s_update s_rest s_changed s_retry s_temps s_retrynew s_lost s_died s_stucklost s_lostok s_lostmine s_lostpod s_lostoff s_stray s_waiting s_gate s_sets s_hang s_frozen s_alive s_verifyoff s_queue s_plans s_after s_afternew s_afterfail s_afterlost s_afterstuck); seq=(s_sweep s_owner s_edge s_during s_busy s_brief s_worker s_stuck s_cutowner)
[ ${#want[@]} = 0 ] || { par=(); seq=("${want[@]}"); } # 名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-6}" ]; do sleep 0.2; done; $f > "$T/$f.out" 2>&1 & done; wait # 一度に6つまで
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
