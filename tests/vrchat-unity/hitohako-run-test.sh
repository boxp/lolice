#!/bin/bash
# hitohako/run.sh の試験（BOXP-1530。3体を更新した BOXP-1519 の物を、新しい1体を送る形に直した）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md 12節の表と例（順番と片付けは3〜6節と11節）から決めた。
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

# ---- 4節の表（上から最初に当てはまる行。- はどちらでも）。32通りを全部流す。続けて、12節の印の表、upload を頼まれた時の表、依頼の言葉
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
while read -r a b w; do ok "印の表: 結果=$a 送信中=$b → $w" '[ "$(upload_action $a $b)" = $w ]'; done <<< $'yes yes done\nyes no done\nno yes verify\nno no upload'
while read -r a b c w; do ok "upload の表: 成否が分からない=$a そろっている=$b 残りがある=$c → $w" '[ "$(send_plan $a $b $c)" = $w ]'; done <<< $'yes yes yes verify\nyes yes no verify\nyes no yes verify\nyes no no verify\nno yes yes upload\nno no yes stop\nno yes no none\nno no no none'
for p in 1 '1 build' '2 upload' '30 build' '3 build kunren'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' build 'upload 2' '2 play' '2 update' '2 upload build' '2 upload kunren' '2 upload; rm x' '1234 build' $'2 build\nx' '3 build Kunren' '3 build kunren;' '3 build  kunren' '3 kunren' '3 build kunren kunren' '3 build taiso' '3 build seifuku'; do ok "依頼として読まない: ${p:-（空）}" '! good_plan "$p"'; done
ok "着の一覧（sets.tsv）は、12節の表の1着だけで、本人に見せる文がある" '[ "$(cut -f1-4 "$H/sets.tsv" | tr "\t" "|")" = "kunren|HitohakoKunren1|ひとはこ 訓練着 v1|Medium" ] && [ "$(awk -F"\t" "NF == 5 && \$5 != \"\"" "$H/sets.tsv" | wc -l)" = 1 ]'
ok "検査の道具が使う名前空間は、その着の物" '[ "$(grep "^using Kit = " "$H/HitohakoStage.cs")" = "using Kit = $(cut -f2 "$H/sets.tsv");" ]'
ok "git に置く物に、アバターの ID は入っていない" '! grep -rqE "avtr_[0-9a-f]{8}" "$H"'
ok "道具は、VRChat を読むだけ（作る・消す・更新する・送る呼び出しを持たない）" '[ "$(cat "$H"/*.cs | grep -oE "VRCApi\.[A-Za-z]+" | sort -u | xargs)" = "VRCApi.Get VRCApi.GetAvatar" ] && ! cat "$H"/*.cs | grep -qE "BuildAndUpload|CreateAvatarRecord|CreateNewAvatar|DeleteAvatar|UpdateAvatar|\.Upload\(|(SaveReleaseStatus|\.Save|\.Post|\.Put|\.Delete)\((ApiModel|onSuccess|\"avatars)|OnMainActionClicked|OnBuildAndPublishAction|NavigationSubmitEvent|ClickEvent|MouseDownEvent"'
ok "右下の記録の窓は、案内の窓の下のボタンに重ならない（画面 1600×900。1行 23px・題と枠 25px は、本番のイメージの画面で測った値）" 'r=$(grep -oE "geometry 96x[0-9]+-10-10" "$H/run.sh" | grep -oE "[0-9]+-10-10" | cut -d- -f1); g=$(grep -oE "w.position = new Rect\(745, 30, 800, [0-9]+\)" "$H/HitohakoAddGuide.cs" | grep -oE "[0-9]+\)" | tr -d ")"); [ "$((900 - 10 - 25 - 4 - r * 23))" -ge "$((30 + 25 + g))" ] && [ "$(grep -oE "tail -n [0-9]+ -F" "$H/run.sh" | sort -u)" = "tail -n $r -F" ]'
ok "表紙を撮る写しの三つ編みを起こす角度は、12節の表と同じ" '[ "$(grep -oE "\{ \"[a-z]+\", [0-9.]+f? \}" "$H/HitohakoStage.cs" | sed -E "s/[{}\" ]//g; s/f$//" | xargs)" = "kunren,9.7" ]'
ok "依頼に使える着は、run.sh と relay.py で一覧と同じ" 'i=$(cut -f1 "$H/sets.tsv" | xargs | tr " " "|"); [ "${IDS:-}" = "$i" ] && grep -qF "($i)" "$H/relay.py"'

# ---- 偽物
mkdir -p "$T/bin"; cat > "$T/bin/vrchat-unity-vgl" <<'S'
#!/bin/bash
export VGL=1; exec "$@"
S
printf '#!/bin/sh\nexit 0\n' > "$T/bin/xdotool"; cp "$T/bin/xdotool" "$T/bin/xterm"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/build・$FAKE/upload・$FAKE/verify の1語で決める
j=$(grep -oE 'HitohakoStage\.(Build|Upload|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=$3; i=$HITOHAKO_IDS; m=$(cat "$FAKE/$j"); d=$(awk -F'\t' -v i="$i" '$1 == i {print $2}' "$HITOHAKO_SETS"); scene="$p/Assets/Scenes/$d.unity"
echo "$j:${i// /,} ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; env | sort > "$FAKE/env.$j"; echo "$*" > "$FAKE/args.$j"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$j"; cat "$p/Assets/HitohakoAdd/Editor/HitohakoStage.cs" > "$FAKE/tool.$j"
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); printf 'import ok\n[Licensing] serial number XX-1234\nmail someone@example.com\n' > "$log"
end() { [ -n "${1:-}" ] && echo "$1" > "$HITOHAKO_OUT/end"; exit 0; }
dirty() { echo broken > "$p/Assets/a b.png"; rm -f "$p/Assets/csc.rsp"; echo broken > "$p/Assets/KohakoNavi/k.fbx"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; for v in '' 21 23 26 Henshin2 Kani6 Taiso Taiso5; do echo broken > "$p/Assets/Hitohako$v/Hitohako.prefab"; rm -f "$p/Assets/Scenes/Hitohako$v.unity"; done; }
temps() { local d="$p/Packages/nadena.dev.ndmf/__Generated"; mkdir -p "$d/a (Clone)/_assets"; for f in "$d.meta" "$d/a (Clone).meta" "$d/a (Clone)/_assets.meta" "$d/a (Clone)/_assets/assets 1.asset" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab" "$p/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab.meta"; do echo "${1:-temp}" > "$f"; done; } # 書き出しが失敗した時に、NDMF と SDK が残す物
waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 600); do [ -e "$FAKE/go.$j" ] && return; [ "${1:-}" = stop ] && [ -e "$HITOHAKO_OUT/stop" ] && return; sleep 0.1; done; }
save() { echo "scene $i $(date +%N)" > "$scene"; echo meta > "$scene.meta"; echo "prefab $i" > "$p/Assets/$d/Hitohako.prefab"; mkdir -p "$p/${d}Shots" "$HITOHAKO_OUT/shots"; echo "png $i" > "$HITOHAKO_OUT/shots/a.png"; echo "hyoushi $i" > "$HITOHAKO_OUT/shots/00_hyoushi.png"; }
# 道具（HitohakoAdd.cs）が書く印と、SDK が場面へ書く新しい ID
N="$(jq -r '.plans[0] | .state + "/" + .planId' "$HITOHAKO_PLANS" 2>/dev/null)"; mark() { mkdir -p "$N"; for f in "$@"; do echo t > "$N/$f"; done; }; reserve() { mark pressed; echo "new-$1" > "$N/id"; echo "saved new-$1" >> "$scene"; }; result() { printf '%s\t%s\tnew-1\tnew-1 作者=本人 公開設定=private 版=1 名前=同じ\n' "$1" "$(basename "$N")" > "$N/result"; }; clear() { mkdir -p "$N/absent-1"; for f in pressed id sending; do [ ! -e "$N/$f" ] || mv "$N/$f" "$N/absent-1/"; done; }
dry() { echo "target" >> "$scene"; echo dry > "$p/Assets/$d/Hitohako.prefab"; echo dry > "$p/Assets/$d/dry.mat"; } # 用意と書き出しの試しの間に、書き換わる物
wake() { echo "$1" > "$HITOHAKO_OUT/ui.txt"; }
first() { echo ok > "$FAKE/$j"; echo owner > "$p/Assets/a b.png"; env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 300) & echo $! > "$1"' _ "$FAKE/owner" > /dev/null 2>&1; sleep 0.5; } # 本人が先に同じプロジェクトを開いて、直しを保存した
case "$j $m" in
  "build worker") env -i bash -c 'exec -a /opt/unity/Editor/Unity sleep 2' > /dev/null 2>&1 & wait $!; save; end ok ;; # Unity が起こした手伝い。環境変数の印が伝わっていない
  "build ghost") env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 0.3) &' > /dev/null 2>&1; sleep 2; save; end ok ;; # 起こした物から離れて、一瞬だけ残る手伝い
  "build busy") first; exit 1 ;; "upload busy") first; waits ;; # 画面なしはすぐ終わる。画面ありは「もう開いています」の窓のまま止まる
  "build brief" | "upload brief") trap 'kill "$(cat "$FAKE/owner")"; exit 1' TERM; first; waits ;; # こちらが閉じ始めた時に、本人の方も閉じる
  "build ok") save; end ok ;; "build dirty") dirty; save; end ok ;; "build fail") dirty; save; end "failed: x" ;; "build crash") dirty; save; exit 139 ;; "build wait") dirty; save; waits; end ok ;; "build nothumb") save; rm "$HITOHAKO_OUT/shots/00_hyoushi.png"; end ok ;;
  "upload ok") dirty; dry; mark sending; reserve 1; result ok; end "ok new-1 作者=本人 公開設定=private 版=1 名前=同じ" ;;
  "upload again") dirty; dry; mark sending; reserve 0; clear; mark sending; reserve 1; result ok; end "ok new-1 作者=本人 公開設定=private 版=1 名前=同じ" ;; # 1回目は権利の確認を閉じて、2回目に送った
  "upload check") dry; mark sending; reserve 1; result check; end "要確認 送ったが、決まりと違う所がある。もう送らない。new-1" ;;
  "upload early") dirty; dry; end "failed: 送れる形になっていない（x）。何も送っていない" ;;
  "upload later") dry; mark sending; rm "$N/sending"; end "later あとにする。何も送っていない" ;; # 本人が、押さずに「閉じて、あとにする」
  "upload lost") dirty; dry; mark sending; reserve 1; end "要確認 new-1 の予約だけが残っている" ;; # 押した後の成否が分からないまま終わった
  "upload noid") dry; mark sending pressed; end "要確認 本人が押した後、新しい ID を受け取れていない" ;; # 場面に ID は入っていない
  "upload cut") dirty; dry; mark sending; reserve 1; exit 139 ;; # 送っている途中で落ちる
  "upload crash") dirty; dry; exit 139 ;; "upload crashturn") dirty; dry; mark sending; exit 139 ;; # 番の用意の間（「送信中」の印を付ける前）に落ちる・番を待つ間に落ちる
  "upload crashok" | "upload crashcheck") dirty; dry; mark sending; reserve 1; result "${m#crash}"; exit 139 ;; # 送信済みと読めた後、終わりの案内を出している間に落ちる
  "upload temps") dry; temps; echo new > "$p/Assets/added.asset"; [ ! -e "$FAKE/failrm" ] || sleep 1.1; end "failed: 書き出しの試しが止まった" ;;
  "upload hang") dirty; dry; waits ;;
  "upload frozen") dirty; dry; mark sending; reserve 1; wake "新しいアバターを送り始めました"; echo 1 > "$HITOHAKO_OUT/alive"; trap '' TERM; waits ;; # 途中で固まった: 「動いている」の印が書き直されず、ふつうの終わりの頼みも聞かない
  "upload alive") dry; mark sending; reserve 1; wake "本人の操作待ち: 権利の確認"; for _ in $(seq 300); do echo 1 > "$HITOHAKO_OUT/alive"; touch "$FAKE/waiting.upload"; [ -e "$FAKE/go.upload" ] && break; sleep 0.2; done; result ok; end "ok new-1 作者=本人" ;; # 長く待つ間も、印を書き直し続ける
  "upload turn") dry; mark sending; wake "本人の操作待ち: 押してください"; echo mado > "$HITOHAKO_OUT/gate.png"; echo sdk > "$HITOHAKO_OUT/gate.png.sdk.png"; waits stop; rm "$N/sending"; end "later 設定が外された。何も送っていない" ;; # 本人が押すのを待つ
  "upload wait") dry; mark sending; reserve 1; wake "本人の操作待ち: 権利の確認"; waits; result ok; end "ok new-1 作者=本人" ;; # 押した後。外されても、終わるまで続ける
  "verify absent") clear; end "ok 送信は成立していない。印を外した。前からのアバター 7体は同じ" ;; "verify unknown") end "要確認 new-1 の予約だけが残っている" ;; "verify wait") wake "Unity が開きました"; waits ;; "verify crash") wake "Unity が開きました"; exit 139 ;;
  "verify ok") grep -q "saved new-1" "$scene" || echo "saved new-1" >> "$scene"; result ok; end "ok new-1 作者=本人 公開設定=private 版=1 名前=同じ" ;;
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
# こちらの Unity が閉じた直後に、本人が開いて直しを保存する（after。中に場所がある。afterslow もあれば、こちらが続きをするまで1秒より長くあく）
[ -e "$FAKE/after" ] && [[ "$*" == *-logFile* ]] && f=$(cat "$FAKE/after") && [ -d "${f%/*}" ] && { sleep 0.05; echo owner > "$f"; [ ! -e "$FAKE/afterslow" ] || sleep 1.1; }; exec /usr/bin/pkill "$@"
S
chmod +x "$T/bin/"*
sum() { sha256sum < "$1" | cut -c1-64; }
D=HitohakoKunren1; q="$T/k/hitohako"; mkdir -p "$q/$D/Textures" "$q/$D/Kohako"; echo navi > "$q/$D/Kohako/KohakoNavi.fbx"; echo fbx > "$q/$D/Hitohako.fbx"; echo m > "$q/$D/Hitohako.fbx.meta"; echo png > "$q/$D/Textures/face.png"; echo guid > "$q/$D.meta"; echo follow > "$q/follow.tsv"
OLD=('' 21 23 26 Henshin Seifuku Shifuku Kani Taiso Mizugi Henshin2 Seifuku8 Shifuku7 Kani5 Taiso5 Mizugi4 Seifuku9 Shifuku10 Kani6) # 前からある18版・21版・23版・26版と、6着の全部の版（いま VRChat にある7体の版も）
new() { # $1=名前 $2=組み立ての段の振る舞い $3=upload の段の振る舞い
  C="$T/$1"; A="$C/home"; O="$C/work/projects/vrchat_9-Migrated-Migrated"; S="$C/work/.ops/hitohako-kunren"; M="$S/mark/kunren"; N="$S/send/p-1"; E="$A/.vrchat-unity/editors/2022.3.22f1/Editor"; sc="$O/Assets/Scenes/$D.unity"
  mkdir -p "$C/one" "$E" "$O/Assets/Scenes" "$O/Assets/KohakoNavi" "$O/Packages" "$O/ProjectSettings" "$O/Library" "$S/in"; printf '#!/bin/sh\n' > "$E/Unity"; chmod +x "$E/Unity"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo navi > "$O/Assets/Scenes/IchihakoKohako.unity"; echo k > "$O/Assets/KohakoNavi/k.fbx"; echo png > "$O/Assets/a b.png"; echo rsp > "$O/Assets/csc.rsp"; echo '{}' > "$O/Packages/manifest.json"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo big > "$O/Library/ArtifactDB"
  for v in "${OLD[@]}"; do mkdir "$O/Assets/Hitohako$v"; echo "fbx$v" > "$O/Assets/Hitohako$v/Hitohako.fbx"; echo "prefab$v" > "$O/Assets/Hitohako$v/Hitohako.prefab"; echo "guid$v" > "$O/Assets/Hitohako$v.meta"; echo "scene$v avtr_$v" > "$O/Assets/Scenes/Hitohako$v.unity"; echo "guid$v" > "$O/Assets/Scenes/Hitohako$v.unity.meta"; done
  cp -R "$T/k" "$C/k"; kit "$C/kit.tgz"; cp "$H/run.sh" "$H"/*.cs "$H/sets.tsv" "$C/one/"; echo "$1" > "$C/one/id"; use_kit "$C/kit.tgz"; plans "$C/plans.json" 1; use_plans "$C/plans.json"
  echo "$2" > "$C/build"; echo "${3:-ok}" > "$C/upload"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; was=$(plain)
}
kit() { tar -C "$C/k" -czf "$1" hitohako; }
use_kit() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/kit.txt"; }
use_plans() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/plans.txt"; }
plans() { # $1=書く場所 $2=計画の番号の末尾
  jq -n --arg state "$S/send" --arg n "$2" --arg d "$D" '{plans: [{planId: ("p-" + $n), series: "hitohako-kunren", set: "kunren", revision: 1, name: "ひとはこ 訓練着 v1", folder: ("Assets/" + $d), scene: ("Assets/Scenes/" + $d + ".unity"), checker: ($d + ".HitohakoChecker"), state: $state, keep: [range(7) | {id: ("avtr_0000000" + tostring + "-0000-4000-8000-000000000000"), name: ("前の体 " + tostring), series: ("s-" + tostring)}]}]}' > "$1"
}
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="$C/work" HITOHAKO_START="${START:-0}" HITOHAKO_TICK=0.2 HITOHAKO_QUIET="${QUIET:-2}" HITOHAKO_GRACE=1 HITOHAKO_BOOT_SECONDS="${BOOT:-3600}" HITOHAKO_HANG_SECONDS="${HANG:-10800}" HITOHAKO_MAX_SECONDS=600 HITOHAKO_MIN_FREE="${FREE:-0}" FAKE="$C" DISPLAY= bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
put() { cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
ship() { put "$C/kit.tgz" kit.tgz; put "$C/plans.json" plans.json; }
until_() { for _ in $(seq "${TRIES:-900}"); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { [ "$(jq -r .state "$S/out/status.json" 2>/dev/null)" = "$1" ]; }
status() { jq -r ".$1" "$S/out/status.json"; }
calls() { cut -d' ' -f1 "$C/calls" | sed 's/:kunren$//' | xargs; } # 開いた段の並び（どれも、渡す着は kunren だけ）
plain() { (cd "$O" && find . -regextype posix-extended -type f ! -regex "./Assets/(Scenes/)?$D[./].*" ! -name added.asset ! -path './Library/*' -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Scenes/IchihakoKohako.unity"; for v in "${OLD[@]}"; do cat "$O/Assets/Hitohako$v/"* "$O/Assets/Scenes/Hitohako$v.unity"; done) 2>/dev/null; } # 前からあったファイル（前からある版の全部を含む）の中身と更新の時刻
kept() { (cd "$O" && find "Assets/$D" "Assets/$D.meta" "Assets/Scenes/$D.unity" "Assets/Scenes/$D.unity.meta" -type f -printf '%H/%P %s %T@\n' | sort; cat "Assets/$D/Hitohako.prefab" "Assets/Scenes/$D.unity") 2>/dev/null; } # 組み立てた着の中身と時刻
line() { grep -o "$1 の結果（.*" "$C/log" | tail -n1; } # 記録に出た、その段の最後の結果の行
CUT='upload の結果（kunren）: 要確認 Unity が途中で終わった（*秒）。送信の成否が分からない。印は残した。もう一度送らない'; UNPUT='。前からあったファイルを、控えから戻せなかった' # 12節: Unity ごと落ちた時に、起動の台本が書く文
res() { tar xOf "$(ls "$S/out"/*-"$1".tar)" --wildcards "*/$2"; }
done_n() { until_ "[ \"\$(cat $S/state/${C##*/}/*.last 2>/dev/null)\" = $1 ]" && until_ "state idle"; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; until_ 'pgrep -f "^/opt/unity/Editor/Unity" >/dev/null'; }
stop_pod() { kill -9 $pid; wait $pid 2>/dev/null; pkill -f "$T/bin/unity .*$C/"; }
off() { rm -rf "${C:?}/one"; until_ '! kill -0 $pid 2>/dev/null'; }
gone() { [ ! -e "$S" ] && ! grep -lsxzF "HITOHAKO_MARK=${C##*/}" /proc/[0-9]*/environ >/dev/null; }
no_tool() { [ ! -e "$O/Assets/HitohakoAdd" ] && [ ! -e "$O/Assets/HitohakoAdd.meta" ] && ! ls -d "$O"/Hitohako*Shots >/dev/null 2>&1 && [ ! -e "$S/backup" ]; }
rest() { plain | grep -v '^Assets/a b.png ' | grep -vxE 'png|owner'; } # 本人が直す1つのほかの、前からあったファイル
none() { ! ls -d "$O/Assets/$D"* "$sc"* >/dev/null 2>&1; } # 訓練着の物が何も無い
clean() { none && no_tool && [ "$(plain)" = "$was" ]; } # 始める前と同じ
unmarked() { [ ! -e "$N/sending" ] && [ ! -e "$N/pressed" ] && [ ! -e "$N/id" ] && [ ! -e "$N/result" ]; } # 送った印が何も残っていない
doubt() { [ -e "$N/sending" ] && [ ! -e "$N/result" ]; } # 成否が分からないまま

# ---- 組み立てて検査する
s_build() {
new build dirty; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo hyoujou > "$C/k/hitohako/$D/v1h"; kit "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式（後で決まった、表情を足した版など）は使わない" 'until_ "grep -q 届いた一式の中身が違う $C/log && [ ! -e $S/kit ]" && sleep 0.5 && [ ! -s "$C/calls" ] && none'
ship; ok "正しい一式と計画で、頼まなくても1回だけ組み立てる（画面なし・GPU あり）" 'done_n 1 && [ "$(cat "$C/calls")" = "build:kunren gpu" ] && grep -q -- --batchmode "$C/args.build"'
ok "一式と道具だけを置いてから、本人の設定で開く" 'for x in HitohakoAdd/Editor/HitohakoStage.cs HitohakoAdd/Editor/HitohakoAdd.cs HitohakoAdd/Editor/HitohakoAddGuide.cs $D/Hitohako.fbx $D/Hitohako.fbx.meta $D/Textures/face.png $D/Kohako/KohakoNavi.fbx $D.meta HitohakoTaiso5/Hitohako.prefab; do grep -qx "Assets/$x" "$C/files.build" || return; done; [ "$(grep -c "^Assets/HitohakoAdd" "$C/files.build")" = 3 ] && ! grep -q v1h "$C/files.build" && grep -qx "HOME=$A" "$C/env.build"'
ok "道具は、git に置いた物と同じ" 'cmp -s "$C/tool.build" "$H/HitohakoStage.cs"'
ok "着の一覧と、追従の動きの試しの表を渡す" 't=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.build"); cmp -s "$t" "$C/one/sets.tsv" && t=$(sed -n "s/^HITOHAKO_FOLLOW=//p" "$C/env.build") && [ "$(cat "$t")" = follow ]'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、前からある版の物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1-kunren build/restored.txt | LC_ALL=C sort | xargs -d "\n" printf "%s,")" = "Assets/Hitohako/Hitohako.prefab,Assets/Hitohako21/Hitohako.prefab,Assets/Hitohako23/Hitohako.prefab,Assets/Hitohako26/Hitohako.prefab,Assets/HitohakoHenshin2/Hitohako.prefab,Assets/HitohakoKani6/Hitohako.prefab,Assets/HitohakoTaiso/Hitohako.prefab,Assets/HitohakoTaiso5/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako.unity,Assets/Scenes/Hitohako21.unity,Assets/Scenes/Hitohako23.unity,Assets/Scenes/Hitohako26.unity,Assets/Scenes/HitohakoHenshin2.unity,Assets/Scenes/HitohakoKani6.unity,Assets/Scenes/HitohakoTaiso.unity,Assets/Scenes/HitohakoTaiso5.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "ほかに増えた物は、消さずに知らせる" '[ -e "$O/Assets/added.asset" ] && [ "$(res 1-kunren build/added.txt)" = Assets/added.asset ]'
ok "道具・控え・絵の置き場は残らない" no_tool
ok "結果に絵が入る。ログにライセンスの値とメールが無い" '[ "$(status "results | length")" = 1 ] && [ "$(status built)" = kunren ] && [ -z "$(status sent)" ] && [ -z "$(status unsure)" ] && [ "$(res 1-kunren shots/a.png)" = "png kunren" ] && res 1-kunren build/editor.log | grep -q "import ok" && ! res 1-kunren build/editor.log | grep -qE "XX-1234|someone@"'
ok "表紙は、検査の時に撮った物" '[ "$(cat "$M/thumb.png")" = "hyoushi kunren" ]'
k=$(kept); off; ok "外しても、組み立てた物は残る。ほかは残らない" 'gone && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ]'
}
s_bad() {
local m; for m in fail crash nothumb; do new "bad$m" $m; ship; go; ok "組み立てか検査が$m: 訓練着の物を外し、始める前と同じに戻る" 'done_n 1 && { [ $m != crash ] || [[ "$(line build)" == "build の結果（kunren）: Unity が途中で終わった（"*"秒）" ]]; } && [ "$(calls)" = build ] && none && no_tool && [ "$(plain)" = "$was" ] && [ -z "$(status built)" ]'
echo ok > "$C/build"; plan '2 build'; ok "$m の後、もう一度頼めば組み立てる" 'done_n 2 && [ "$(calls)" = "build build" ] && [ -s "$sc" ]'; plan '3 upload'; ok "$m の後も、検査に通れば番を出せる" 'done_n 3 && [ "$(calls)" = "build build upload" ]'; off; done
}
s_words() {
new words ok; plan '1 build kunren'; ship; go; ok "着の名前を付けて頼んでも、同じ" 'done_n 1 && [ "$(calls)" = build ] && [ -s "$sc" ]'; off
}
s_there() {
new there ok; mkdir "$O/Assets/$D"; echo mine > "$O/Assets/$D/Hitohako.fbx"; ship; go; ok "同じ場所に前から物があれば、触らずに終わる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/$D/Hitohako.fbx")" = mine ] && grep -q 同じ場所に別の物がある "$C/log"'; off; ok "外しても、その物は残る" 'gone && [ "$(cat "$O/Assets/$D/Hitohako.fbx")" = mine ]'
new therescene ok; echo mine > "$sc"; ship; go; ok "新しい場面と同じ名前の物が前からあれば、触らずに終わる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$sc")" = mine ] && [ ! -e "$O/Assets/$D" ]'; off
new thereshots ok; mkdir "$O/${D}Shots"; echo mine > "$O/${D}Shots/a.png"; ship; go; ok "絵の置き場と同じ名前の物が前からあれば、触らずに終わる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/${D}Shots/a.png")" = mine ]'; off
new theretool ok; mkdir "$O/Assets/HitohakoAdd"; echo mine > "$O/Assets/HitohakoAdd/x.cs"; echo mine > "$O/Assets/HitohakoAdd.meta"; ship; go; ok "道具の置き場所に前から物があれば、触らずに終わる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/HitohakoAdd/x.cs" "$O/Assets/HitohakoAdd.meta" | xargs)" = "mine mine" ] && grep -q 道具の置き場所に別の物がある "$C/log" && none'; off; ok "外しても、その物は残る" 'gone && [ "$(cat "$O/Assets/HitohakoAdd/x.cs" "$O/Assets/HitohakoAdd.meta" | xargs)" = "mine mine" ]'
new otherkit ok; sed -i 's/^using Kit = .*/using Kit = HitohakoTaiso5;/' "$C/one/HitohakoStage.cs"; ship; go; ok "検査の道具が別の着の物なら、始めずに元へ戻す" 'done_n 1 && [ ! -s "$C/calls" ] && clean && grep -q 道具を置けない "$C/log"'; off
}
s_full() {
local FREE=999999999999999; new full ok; ship; go; ok "空きが足りなければ始めない" 'done_n 1 && [ ! -s "$C/calls" ] && clean'; off
}
s_cut() {
new cut wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo ok > "$C/build"; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/HitohakoAdd" ] && [ "$(plain)" != "$was" ]'
go; ok "組み立ての途中で Pod が落ちたら、元に戻してから、組み立て直す" 'done_n 1 && [ "$(calls)" = "build build" ] && [ "$(plain)" = "$was" ] && [ -s "$sc" ] && no_tool'; off
}
s_running() {
new running wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; ok "組み立ての途中で外されたら、止めて元に戻す" 'off && gone && clean'
}
s_swap() {
new swap ok; ship; go; done_n 1; echo v2 > "$C/k/hitohako/$D/v2"; kit "$C/kit2.tgz"; use_kit "$C/kit2.tgz"; ok "決めた sha256 が変わったら、新しい一式を待つ" 'until_ "[ \$(grep -c 一式と計画が届くのを待っています $C/log) -ge 1 ]" && until_ "state kit" && [ "$(calls)" = build ]'
put "$C/kit2.tgz" kit.tgz; ok "手が入っていなければ、外して組み立て直す" 'until_ "[ \"\$(calls)\" = \"build build\" ]" && until_ "state idle" && [ -e "$O/Assets/$D/v2" ] && [ "$(plain)" = "$was" ]'
echo mine > "$O/Assets/$D/Hitohako.prefab"; echo v3 > "$C/k/hitohako/$D/v3"; kit "$C/kit3.tgz"; use_kit "$C/kit3.tgz"; until_ 'state kit'; put "$C/kit3.tgz" kit.tgz; ok "本人が手を入れていたら、外さない" 'until_ "grep -q 手が入っている $C/log" && until_ "state idle" && [ "$(calls)" = "build build" ] && [ "$(cat "$O/Assets/$D/Hitohako.prefab")" = mine ] && [ ! -e "$O/Assets/$D/v3" ]'; off
}
s_retool() { # 検査の道具（HitohakoStage.cs）を直して、番号を変えて出す。前の道具で撮った表紙を送らないように、組み立て直す
new retool ok; ship; go; done_n 1; echo "// v2" >> "$C/one/HitohakoStage.cs"; touch "$C/t"; echo retool2 > "$C/one/id"; ok "検査の道具が変わると、頼まなくても、手が入っていない着を外して組み立て直し、表紙も撮り直す。一式と計画は届け直さない" 'until_ "[ \"\$(calls)\" = \"build build\" ]" && until_ "[ \"\$(cat $S/state/retool2/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$M/thumb.png" -nt "$C/t" ] && grep -qx "// v2" "$C/tool.build" && [ "$(plain)" = "$was" ] && no_tool'
echo retool3 > "$C/one/id"; ok "道具が前と同じなら、番号を変えて始め直しても、組み立て直さない" 'until_ "[ \"\$(cat $S/state/retool3/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "build build" ]'
plan '2 upload'; ok "組み立て直した物は、そのまま番を出せる" 'until_ "[ \"\$(cat $S/state/retool3/*.last)\" = 2 ]" && until_ "state idle" && [ "$(calls)" = "build build upload" ] && [ "$(status sent)" = kunren=ok ]'
k=$(kept); rm -f "$S/in/plan"; echo "// v3" >> "$C/one/HitohakoStage.cs"; echo retool4 > "$C/one/id"; ok "検査の道具が変わっても、もう送った物は作り直さない" 'until_ "[ \"\$(cat $S/state/retool4/*.last 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "build build upload" ] && [ "$(kept)" = "$k" ] && grep -q "作り直しません" "$C/log"'; off
}
s_swapup() { # 着の一覧（送る名前）は一式と一緒に変わる。前の一式で組み立てた物を送ってしまわないように
new swapup ok; ship; go; done_n 1; echo v2 > "$C/k/hitohako/$D/v2"; kit "$C/kit2.tgz"; plan '1 upload'; use_kit "$C/kit2.tgz"; until_ 'state kit'; put "$C/kit2.tgz" kit.tgz; t="$S/state/swapup/$(cut -c1-8 "$C/one/kit.txt").last"
ok "一式が新しくなった後、組み立て直す前に upload を頼まれても、前の一式で組み立てた物は送らない" 'until_ "[ \"\$(cat $t 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = build ] && grep -q "いまの一式で組み立てた物ではないので送れません" "$C/log"'
plan '2 build'; until_ '[ "$(cat "$t")" = 2 ]'; plan '3 upload'; ok "組み立て直せば番を出せる" 'until_ "[ \"\$(cat $t)\" = 3 ]" && until_ "state idle" && [ "$(calls)" = "build build upload" ] && [ -e "$O/Assets/$D/v2" ]'; off
}
s_none() {
local x; for x in id sets.tsv kit.txt plans.txt; do new "none${x%%.*}" ok; rm "${C:?}/one/$x"; go; ok "$x が無ければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'; done
new nonebad ok; printf 'kunren\t../x\ta\tMedium\tm\n' > "$C/one/sets.tsv"; go; ok "一覧の場所の名前がおかしければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'
new nonetwo ok; { cat "$H/sets.tsv"; printf 'taiso\tHitohakoTaiso5\ta\tMedium\tm\n'; } > "$C/one/sets.tsv"; go; ok "一覧に、決めた着のほかの着があれば何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'
}
s_start() {
local START=6; new start ok; ship; go; ok "起動してすぐは、一式があっても流さない（本人の Hub が先）" 'until_ "state wait" && sleep 1.5 && [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = build ]'; off
}
s_late() {
new late ok; go; until_ 'state kit'; echo 1 > "$S/state/late/first"; ship; ok "3日を過ぎたら、一式と依頼があっても流さない" 'until_ "state rest" && plan "2 build" && sleep 0.8 && [ ! -s "$C/calls" ]' # 待つ代わりに、始めた時刻を昔にする
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、期限は延びない" 'until_ "[ \$(grep -c もう流しません $C/log) -ge 2 ]" && sleep 0.5 && state rest && [ ! -s "$C/calls" ]'; off; ok "期限の後も片付く" gone
}

# ---- 番を出す（12節）
s_early() {
new early fail; plan '1 upload'; ship; go; ok "検査の前に頼まれても、番を出さない" 'done_n 1 && [ ! -s "$C/calls" ] && grep -q "検査が済んでいないので送れません" "$C/log" && grep -q "番は出しません" "$C/log"'
plan '2 build'; done_n 2; plan '3 upload'; ok "検査に通っていなければ、番を出さない" 'done_n 3 && [ "$(calls)" = build ] && clean'; off
}
s_upload() {
new upload ok; ship; go; done_n 1; plan '2 upload'; ok "頼むと、画面あり・本人の設定で、Unity を1回だけ開く" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "upload:kunren gpu" ] && [ "$(calls)" = "build upload" ] && ! grep -q -- --batchmode "$C/args.upload" && grep -qx "HOME=$A" "$C/env.upload" && [[ "$(res 2 upload/end)" == "ok new-1 "* ]] && cmp -s "$C/tool.upload" "$H/HitohakoStage.cs" && [ "$(grep -c "^Assets/HitohakoAdd" "$C/files.upload")" = 3 ]'
ok "表紙は検査の時に撮った物を、計画は受け取った物を渡す" 't=$(sed -n "s/^HITOHAKO_STATE=//p" "$C/env.upload"); [ "$(cat "$t/kunren/thumb.png")" = "hyoushi kunren" ] && t=$(sed -n "s/^HITOHAKO_PLANS=//p" "$C/env.upload") && cmp -s "$t" "$C/plans.json"'
ok "送った後も、前からあったファイル（前からある版も）と、検査した材質は同じ。場面に入った新しい ID は残る" '[ "$(plain)" = "$was" ] && [ "$(cat "$O/Assets/$D/Hitohako.prefab")" = "prefab kunren" ] && [ ! -e "$O/Assets/$D/dry.mat" ] && grep -qx "saved new-1" "$sc" && no_tool && [ "$(status sent)" = kunren=ok ] && [ -z "$(status unsure)" ]'
ok "結果に、印と計画が入る" '[ "$(res 2 send/p-1/result | cut -f1,2)" = "ok	p-1" ] && [ "$(res 2 plans.json | sha256sum)" = "$(sha256sum < "$C/plans.json")" ]'
plan '3 upload'; ok "送信済みの後にもう一度頼まれても、送らない" 'done_n 3 && [ "$(calls)" = "build upload" ] && grep -q "もう送りません" "$C/log"'
plan '4 build'; ok "送った後に組み立てを頼まれても、作り直さない" 'done_n 4 && [ "$(calls)" = "build upload" ] && grep -qx "saved new-1" "$sc"'
kill $pid; wait $pid 2>/dev/null; echo upload2 > "$C/one/id"; go; until_ "[ -d $S/state/upload2 ]"; until_ 'state idle'; plan '7 upload'; ok "番号を変えて始め直しても、送らない・組み立て直さない" 'until_ "[ \"\$(cat $S/state/upload2/*.last)\" = 7 ]" && until_ "state idle" && [ "$(calls)" = "build upload" ]'; off; ok "片付けた後も、場面に入った ID は残る。印と計画は残らない" 'gone && grep -qx "saved new-1" "$sc"'
new again ok again; ship; go; done_n 1; plan '2 upload'; ok "権利の確認を1回閉じてから送っても、送信済みと分かり、もう送らない" 'done_n 2 && [ "$(status sent)" = kunren=ok ] && grep -qx "saved new-1" "$sc" && [ "$(plain)" = "$was" ] && plan "3 upload" && done_n 3 && [ "$(calls)" = "build upload" ]'; off
new check ok check; ship; go; done_n 1; plan '2 upload'; done_n 2; k=$(kept); plan '3 upload'; ok "送ったが決まりと違う所がある時も、もう送らない。場面の ID は残す" 'done_n 3 && [ "$(calls)" = "build upload" ] && [ "$(status sent)" = kunren=check ] && [ -z "$(status unsure)" ] && [ "$(kept)" = "$k" ] && grep -qx "saved new-1" "$sc"'; off
}
s_changed() {
new changed ok; ship; go; done_n 1; cp -p "$sc" "$C/n"; echo x >> "$sc"; plan '2 upload'; ok "検査の後に場面が変わっていれば、番を出さない" 'done_n 2 && [ "$(calls)" = build ] && [ "$(grep -c 変わっているので送れません "$C/log")" = 1 ]'
cp -p "$C/n" "$sc"; echo x > "$O/Assets/$D/new.mat"; plan '3 upload'; ok "材質が増えていれば、番を出さない" 'done_n 3 && [ "$(calls)" = build ]'
rm "$O/Assets/$D/new.mat"; plan '4 upload'; ok "検査した時の中身と同じに戻れば、番を出す" 'done_n 4 && [ "$(calls)" = "build upload" ]'; off
}
s_retry() {
local m; for m in early later; do new "retry$m" ok $m; ship; go; done_n 1; k=$(kept); plan '2 upload'; ok "送らずに終わったら（$m）、書き換わった場面と材質を、検査した時の中身へ戻す。印は残らない。結果の行は、道具が書いたまま" 'done_n 2 && [ "$(line upload)" = "upload の結果（kunren）: $([ $m = later ] && echo "later あとにする。何も送っていない" || echo "failed: 送れる形になっていない（x）。何も送っていない")" ] && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool && unmarked && [ -z "$(status unsure)" ]'
echo ok > "$C/upload"; plan '3 upload'; ok "その後、頼み直せば、また番を出す（$m）" 'done_n 3 && [ "$(calls)" = "build upload upload" ] && grep -q "saved new-1" "$sc"'; off; done
}
s_temps() { # 書き出しの試しが失敗した時に残る、SDK と NDMF の一時の物
local g f; new temps ok temps; g="$O/Packages/nadena.dev.ndmf"; ship; go; done_n 1; plan '2 upload'; ok "書き出しの試しが失敗したら、残った一時の物を、入れ物ごと外す。知らない物は消さずに知らせる" 'done_n 2 && [ ! -e "$g/__Generated" ] && [ ! -e "$g/__Generated.meta" ] && ! ls "$O/Assets/"prefab-id-* > /dev/null 2>&1 && [ -e "$O/Assets/added.asset" ] && [ "$(res 2 upload/added.txt)" = Assets/added.asset ] && [ "$(plain)" = "$was" ]'; off
new tempsold ok temps; g="$O/Packages/nadena.dev.ndmf"; mkdir -p "$g/__Generated/kara"; echo old > "$g/__Generated.meta"; f="$O/Assets/prefab-id-v1_avtr_0000-bbbb_99.prefab"; echo mine > "$f"; was=$(plain); ship; go; done_n 1; plan '2 upload'; ok "前からあった同じ名前の形の物と、前からあった入れ物（札の無い空の物も）は残す" 'done_n 2 && [ "$(cat "$f")" = mine ] && [ -d "$g/__Generated" ] && [ "$(cat "$g/__Generated.meta")" = old ] && [ "$(ls "$g/__Generated")" = kara ] && [ "$(plain)" = "$was" ]'; off
new tempsfail ok temps; f="$O/Assets/prefab-id-v1_avtr_0000-aaaa_012345.prefab"; touch "$C/failrm"; ship; go; done_n 1; plan '2 upload'; ok "一時の物を消せない時は、消したと書かず、「増えた物」に書く" 'done_n 2 && [ -e "$f" ] && [ -e "$f.meta" ] && [ "$(res 2 upload/added.txt | xargs)" = "Assets/added.asset ${f#"$O/"} ${f#"$O/"}.meta" ]'
rm "$C/failrm"; plan '3 build'; ok "消せるようになった後の回が、それを外す。知らない物は残す" 'done_n 3 && [ ! -e "$f" ] && [ ! -e "$f.meta" ] && [ -e "$O/Assets/added.asset" ] && grep -q "外しました（2 個）" "$C/log"'; off
}
s_sweep() { # 前の番号の時に残した一時の物（結果の added.txt に書いてある）は、番号を変えて始める時と、依頼を流す時に外す
local g q0 t p m f now had='find "$g" "$O/Assets/"prefab-id-* -type f -printf "%p %s %T@\n" | sort'; eval "$(sed -n '/^temps() {/p' "$T/bin/unity")"
leftover() { # 2分前にこちらの Unity が残した6個・前からあった1個（記録に無い）・こちらの Unity が終わった後に本人の側でできた1個（記録にはある）
  g="$O/Packages/nadena.dev.ndmf"; q0="$O/Assets/prefab-id-v1_avtr_0000"; p=$O; t="$C/t/x-2/upload"; mkdir -p "$t"; temps; find "$g"/__Generated* "$q0"-aaaa* -type f -exec touch -d '-2 minutes' {} +; echo mae > "$q0-cccc_7.prefab"; touch -d '-2 minutes' "$q0-cccc_7.prefab"; echo failed > "$t/end"; touch -d '-1 minute' "$t/end"; echo ato > "$q0-dddd_8.prefab"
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
new retrynew ok early; ship; go; done_n 1; plan '2 upload'; done_n 2; echo ok > "$C/upload"; echo retry2 > "$C/one/id"; ok "番号を変えて始め直しても、送るのは1回だけ" 'until_ "[ -e $N/result ]" && until_ "state idle" && sleep 0.5 && [ "$(calls)" = "build upload upload" ] && [ "$(grep -c "saved new-1" "$sc")" = 1 ]'; echo retry3 > "$C/one/id"; ok "もう1度始め直して、同じ依頼がまた流れても、送らない" 'until_ "[ \"\$(cat $S/state/retry3/*.last 2>/dev/null)\" = 2 ]" && until_ "state idle" && [ "$(calls)" = "build upload upload" ]'; off
}
s_lost() { # 押した後の成否が分からないまま終わった・途中で落ちた。どちらも、次からは読むだけ
local m CUT=$CUT; for m in cut lost; do new "lost$m" ok $m; ship; go; done_n 1; k=$(kept); plan '2 upload'; done_n 2; ok "成否が分からなければ（$m）、印と、場面に入った ID を残す。前からあったファイルと材質は元のまま" 'doubt && [ "$(cat "$N/id")" = new-1 ] && grep -qx "saved new-1" "$sc" && [ "$(plain)" = "$was" ] && [ "$(cat "$O/Assets/$D/Hitohako.prefab")" = "prefab kunren" ] && no_tool && [ "$(status unsure)" = kunren ] && [ -z "$(status sent)" ]'
[ $m = cut ] || CUT='upload の結果（kunren）: 要確認 new-1 の予約だけが残っている'; ok "その時の結果の行は「要確認」（$m。結果の中の end も同じ）" '[[ "$(line upload)" == $CUT ]] && [ "$(res 2 upload/end)" = "$(line upload | cut -d: -f2- | cut -c2-)" ]'
echo unknown > "$C/verify"; plan '3 upload'; ok "その次は、読むだけで番を出さない。分からなければ印を残す（$m）" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && doubt && grep -q "番は出しません" "$C/log" && ! grep -q -- --batchmode "$C/args.verify"'
plan '4 upload'; ok "分からない間は、何度頼まれても読むだけ（$m）" 'done_n 4 && [ "$(calls)" = "build upload verify verify" ] && doubt && grep -qx "saved new-1" "$sc"'
echo absent > "$C/verify"; plan '5 upload'; done_n 5; ok "送信は成立していないと分かったら、印を外し、場面を検査した時の中身へ戻す（$m）" '[ "$(calls)" = "build upload verify verify verify" ] && unmarked && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && [ -z "$(status unsure)" ] && [ "$(cat "$N/absent-1/id")" = new-1 ]'
echo ok > "$C/upload"; plan '6 upload'; ok "その後に頼めば、また番を出す（$m）" 'done_n 6 && [ "$(calls)" = "build upload verify verify verify upload" ] && [ "$(grep -c "^saved" "$sc")" = 1 ] && [ "$(status sent)" = kunren=ok ]'; off; done
new noid ok noid; ship; go; done_n 1; k=$(kept); plan '2 upload'; done_n 2; echo unknown > "$C/verify"; plan '3 upload'; ok "押した後に新しい ID を受け取れていない時も、次は読むだけ" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && doubt && [ "$(plain)" = "$was" ]'; off
}
s_died() { # Unity ごと落ちると、道具は結びの文を書けない。起動の台本が、印を見て書く
local m w='new-1 作者=本人 公開設定=private 版=1 名前=同じ'; new died ok crash; ship; go; done_n 1; k=$(kept); plan '2 upload'; done_n 2; ok "番の用意の間に落ちたら、結果の行に「要確認」とは書かない。検査した時の中身へ戻す" '[[ "$(line upload)" == "upload の結果（kunren）: Unity が途中で終わった（"*"秒）" ]] && unmarked && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && [ -z "$(status unsure)" ] && no_tool'
echo ok > "$C/upload"; plan '3 upload'; ok "もう一度頼めば、また番が出る" 'done_n 3 && [ "$(calls)" = "build upload upload" ] && [ "$(status sent)" = kunren=ok ]'; off
new diedturn ok crashturn; ship; go; done_n 1; plan '2 upload'; done_n 2; ok "番を待つ間に落ちたら、押されたかは外から分からないので「要確認」と書く" '[[ "$(line upload)" == $CUT ]] && doubt && [ "$(status unsure)" = kunren ] && [ "$(plain)" = "$was" ]'
echo crash > "$C/verify"; plan '3 upload'; ok "読むだけの段で落ちても、同じに書く。印は残る" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && [[ "$(line verify)" == ${CUT/upload/verify} ]] && doubt'; off
for m in ok check; do new "died$m" ok crash$m; ship; go; done_n 1; plan '2 upload'; done_n 2; [ $m = ok ] && w="ok $w" || w="要確認 送ったが、決まりと違う所がある。もう送らない。${w#ok }"; ok "送信済みと読めた後に落ちたら（$m）、その結果を、道具と同じ形で書く（結果の中の end も同じ。台帳に渡せる）。もう送らない" '[ "$(line upload)" = "upload の結果（kunren）: $w" ] && [ "$(res 2 upload/end)" = "$w" ] && [ "$(status sent)" = kunren=$m ] && plan "3 upload" && done_n 3 && [ "$(calls)" = "build upload" ]'; off; done
}
s_diedstuck() {
new diedstuck ok cut; ship; go; done_n 1; touch "$C/failcp"; plan '2 upload'; done_n 2; ok "送信の途中で落ち、前からあったファイルも控えから戻せなかったら、結果の行に両方を書く。控えは残す" '[[ "$(line upload)" == $CUT$UNPUT ]] && [ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log" && doubt && [ "$(status unsure)" = kunren ]'
rm "$C/failcp"; echo unknown > "$C/verify"; plan '3 upload'; ok "戻せるようになった次の回は、控えから戻して、読むだけ" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && [ "$(plain)" = "$was" ] && doubt'; off
}
s_diedafter() {
local f; new diedafter ok cut; f="$O/Assets/prefab-id-v1_avtr_0000-eeee_9.prefab"; ship; go; done_n 1; echo "$f" > "$C/after"; touch "$C/afterslow"; plan '2 upload'; done_n 2; rm "$C/after"; echo unknown > "$C/verify"; plan '3 upload'; ok "Unity ごと落ちた直後に本人の側でできた物は、次の回の掃除でも外さない" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && [ "$(cat "$f")" = owner ]'; off
}
s_lostok() {
local m; for m in cut noid; do new "lostok$m" ok $m; ship; go; done_n 1; plan '2 upload'; done_n 2; plan '3 upload'; ok "届いていたと分かったら、場面に新しい ID を残し、もう送らない（$m）" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && [ "$(cut -f1 "$N/result")" = ok ] && [ "$(grep -c "saved new-1" "$sc")" = 1 ] && [ "$(status sent)" = kunren=ok ] && [ "$(plain)" = "$was" ] && plan "4 upload" && done_n 4 && [ "$(calls)" = "build upload verify" ]'; off; done
}
s_lostmine() {
new lostmine ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; echo owner >> "$sc"; echo absent > "$C/verify"; plan '3 upload'; ok "読み直しの前に本人が場面に手を入れていたら、成立していないと分かっても戻さない" 'done_n 3 && unmarked && grep -qx owner "$sc"'; plan '4 upload'; ok "その場面は検査した物と違うので、番を出さない" 'done_n 4 && [ "$(calls)" = "build upload verify" ] && grep -qx owner "$sc"'; off
}
s_lostpod() {
new lostpod ok wait; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; stop_pod; go; ok "押した後に Pod が落ちたら、次は読むだけで、番を出さない" 'done_n 2 && [ "$(calls)" = "build upload verify" ] && [ -e "$N/result" ] && [ "$(plain)" = "$was" ] && no_tool'; off
new turnpod ok turn; ship; go; done_n 1; k=$(kept); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; stop_pod; echo absent > "$C/verify"; ok "（番を待つ間に落ちた時は、「送信中」の印だけが残っている）" 'doubt && [ ! -e "$N/pressed" ]'
go; ok "番を待つ間に Pod が落ちたら、次は読むだけ。増えていなければ印を外す" 'done_n 2 && [ "$(calls)" = "build upload verify" ] && unmarked && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'; echo ok > "$C/upload"; plan '3 upload'; ok "その次から、また番を出せる" 'done_n 3 && [ "$(calls)" = "build upload verify upload" ] && [ "$(status sent)" = kunren=ok ]'; off
}
s_lostoff() {
new lostoff ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; off; ok "成否が分からないまま外されたら、印と計画だけは残す" 'doubt && [ "$(ls "$S" | xargs)" = "mark plans.json send" ] && [ -s "$sc" ] && [ "$(plain)" = "$was" ]'
}
s_stray() {
new stray ok; ship; go; done_n 1; mkdir -p "$S/send/p-9"; echo t > "$S/send/p-9/sending"; plan '2 upload'; ok "いまの計画に無い送信の成否が分からないままなら、番を出さない" 'done_n 2 && [ "$(calls)" = build ] && grep -q "番は出しません: p-9" "$C/log"'; echo ok > "$S/send/p-9/result"; plan '3 upload'; ok "その結果が決まれば番を出せる" 'done_n 3 && [ "$(calls)" = "build upload" ]'; off
}
s_verifyoff() {
new verifyoff ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; echo wait > "$C/verify"; plan '3 upload'; until_ '[ -e "$C/waiting.verify" ]'; ok "読むだけの段の途中で外されたら、待たずに閉じて、印と計画だけを残す" 'off && doubt && [ "$(ls "$S" | xargs)" = "mark plans.json send" ] && [ "$(plain)" = "$was" ]'
}
s_queue() {
new queue wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; plan '2 upload'; touch "$C/go.build"; ok "組み立ての途中で upload を頼まれたら、組み立て終わってから番を出す" 'done_n 2 && [ "$(calls)" = "build upload" ] && [ "$(cat "$S/state/queue/"*.last)" = 2 ] && ls "$S/out"/*-1-kunren.tar >/dev/null'; off
}
s_waiting() {
new waiting ok wait; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
mv "$C/one" "$C/away"; ok "本人が押した後に外されても、終わるまで閉じない" 'until_ "[ -e $S/res/*/upload/stop ]" && sleep 1.5 && kill -0 $pid && doubt'; touch "$C/go.upload"; ok "終わったら片付ける" 'until_ "! kill -0 $pid 2>/dev/null" && gone && [ "$(calls)" = "build upload" ] && grep -qx "saved new-1" "$sc" && [ "$(plain)" = "$was" ]'
}
s_turn() {
local BOOT=2; new turnoff ok turn; ship; go; done_n 1; k=$(kept); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人が押すのを待つ間は、期限無しで待ち続ける" 'until_ "grep -q 本人の操作待ち $C/log" && sleep 3 && kill -0 $pid && state upload'; ok "待つ間に、案内の窓と SDK の窓の写しを受け口で見られる" '[ "$(cat "$S/out/gate.png")" = mado ] && [ "$(cat "$S/out/gate.png.sdk.png")" = sdk ]'; off; ok "その間に外されたら、何も送らずに閉じ、前からあったファイルと検査した着は元のまま" 'gone && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
}
s_sets() {
new sets ok turn; ship; go; done_n 1; k=$(kept); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; sed -i 's/7着目/七着目/' "$C/one/sets.tsv"; ok "待つ間に一覧の文が変わったら、何も送らずに閉じて、新しい中身で始め直す" 'until_ "grep -q 新しい中身で始め直します $C/log" && until_ "state idle" && [ "$(calls)" = "build upload" ] && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && unmarked'
echo ok > "$C/upload"; plan '3 upload'; ok "頼み直せば、新しい文を渡して番を出す" 'done_n 3 && [ "$(calls)" = "build upload upload" ] && t=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.upload") && grep -q 七着目 "$t"'; off
}
s_hang() {
local BOOT=2; new hang ok hang; ship; go; done_n 1; k=$(kept); plan '2 upload'; ok "道具が動き始めなければ、決めた時間で閉じて元に戻す" 'done_n 2 && grep -q 動き始めない "$C/log" && [ "$(kept)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool && unmarked'; off
}
s_plans() { # 計画（変えない7体の ID が入る）は、一式と同じく sha256 と中身を照合する
new plans ok; put "$C/kit.tgz" kit.tgz; go; ok "一式だけでは始めない" 'until_ "grep -q 一式を受け取りました $C/log" && until_ "state kit" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo '{}' > "$C/x"; put "$C/x" plans.json; ok "sha256 が違う計画は使わない" 'until_ "grep -q 届いた計画の中身が違う $C/log" && [ ! -s "$C/calls" ]'; put "$C/plans.json" plans.json; ok "正しい計画が届いたら始める" 'done_n 1 && [ "$(calls)" = build ] && grep -q "計画を受け取りました（1体）" "$C/log"'; off
local e n=0; for e in '.plans[0].folder = "Assets/HitohakoTaiso5"' '.plans[0].scene = "Assets/Scenes/HitohakoTaiso5.unity"' '.plans[0].checker = "X.Check"' '.plans[0].name = "ひとはこ 別の名前"' '.plans[0].set = "taiso"' '.plans[0].revision = 2' '.plans[0].state = "/tmp/x"' '.plans[0].planId = "../x"' '.plans[0].series = ""' '.plans[0].id = "avtr_00000009-0000-4000-8000-000000000000"' '.plans += .plans' '.plans = []' 'del(.plans[0].keep)' '.plans[0].keep |= .[:6]' '.plans[0].keep += [.plans[0].keep[0]]' '.plans[0].keep[1].id = .plans[0].keep[0].id' '.plans[0].keep[3].id = "avtr_1"' '.plans[0].keep[2].name = ""' '.plans[0].keep[2].name = "ひとはこ 訓練着 v1"'; do
n=$((n + 1)); new "badplan$n" ok; jq "$e" "$C/plans.json" > "$C/y" && mv "$C/y" "$C/plans.json"; use_plans "$C/plans.json"; ship; go; ok "新しい1体と、変えない7体の計画になっていない物は使わない: $e" 'until_ "grep -q 着の一覧と合わない $C/log" && until_ "state kit" && [ ! -s "$C/calls" ]'; off; done
}

# ---- 本人が先（本人の Unity 役が、ほかの場面からも見えるので、1つずつ流す）
s_owner() {
new owner ok; open_owner; ship; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = build ]'
open_owner; until_ 'state yield'; plan '2 upload'; ok "本人の Unity が開いている間は、頼まれても番を出さない" 'sleep 1; [ "$(calls)" = build ]'; kill $owner; ok "閉じたら番を出す" 'done_n 2 && [ "$(calls)" = "build upload" ]'
open_owner; until_ 'state yield'; off; ok "外す時、本人の Unity は動いたまま" 'gone && kill -0 $owner'; kill $owner
}
s_edge() {
new edge ok; touch "$C/openowner"; ship; go; ok "見た後、始める直前に本人が開いたら、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/state/edge/"*.last 2>/dev/null)" ]'; kill "$(cat "$C/owner")"; ok "閉じたら、組み立てる" 'done_n 1 && [ "$(calls)" = build ]'; off
}
s_during() {
local m; for m in open save; do new "during$m" ok; r=$(rest); f="$O/Assets/a b.png"; [ $m = save ] && echo "$f" > "$C/opencp" || echo > "$C/opencp"; ship; go; ok "始める前の控えを取る間に本人が開いたら（$m）、始めずに待つ。依頼は残る" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ ! -s "$C/calls" ] && [ -z "$(cat "$S/state/${C##*/}/"*.last 2>/dev/null)" ] && no_tool'
echo owner > "$f"; kill "$(cat "$C/owner")"; ok "閉じたら組み立てる。本人が保存した直しは消えない（$m）" 'done_n 1 && [ "$(calls)" = build ] && [ "$(cat "$f")" = owner ] && [ "$(rest)" = "$r" ]'; off; done
}
s_busy() {
new busybuild busy; r=$(rest); ship; go; ok "本人に先に開かれて、こちらが開けなかったら、本人が保存した直しを控えで消さない。道具と訓練着の物は外して待つ。外した物は消さずに残す" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && none && [ "$(calls)" = build ] && [ "$(cat "$S/backup.kept/"*-kunren/"$D/Hitohako.fbx" "$S/backup.kept/"*-kunren/"$D.meta" | xargs)" = "fbx guid" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、組み立て直す" 'done_n 1 && [ "$(calls)" = "build build" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
new busyup ok busy; r=$(rest); ship; go; done_n 1; k=$(kept); plan '2 upload'; ok "番を出す段で本人に先に開かれたら、「もう開いています」の窓のまま待たず、閉じて譲る。直しは消えない" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && [ "$(kept)" = "$k" ] && unmarked'
kill "$(cat "$C/owner")"; ok "閉じたら、その段を最初から始める" 'done_n 2 && [ "$(calls)" = "build upload upload" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_brief() { # こちらが閉じている間に本人の方も閉じると、その後に見ても、先に開かれていた事が分からない
local QUIET=4; new briefbuild brief; r=$(rest); ship; go; ok "本人が先に開いて、すぐ閉じた時も、閉じて決めた時間がたつまでは始めない" 'until_ "state yield" && ! pgrep -f "^/opt/unity/Editor/Unity" >/dev/null && sleep 1.5 && state yield && [ "$(calls)" = build ]'
ok "本人が先に開いて直しを保存し、こちらが閉じている間に閉じても、直しを控えで消さない。組み立て直す" 'done_n 1 && [ "$(calls)" = "build build" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
new briefup ok brief; r=$(rest); ship; go; done_n 1; plan '2 upload'; ok "番を出す段でも同じ。直しを消さずに、その段を最初から始める" 'done_n 2 && [ "$(calls)" = "build upload upload" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
}
s_after() { # 同じプロジェクトは2つの Unity で開けないので、こちらの Unity が動いている間は、本人は保存できない。閉じた後なら保存できる
new after dirty; r=$(rest); echo "$O/Assets/a b.png" > "$C/after"; ship; go; ok "こちらの Unity が閉じた直後に本人が保存した物は、控えで戻さない（ほかの物は戻す）" 'done_n 1 && [ "$(calls)" = build ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && [ "$(res 1-kunren build/owner.txt)" = "Assets/a b.png" ] && ! res 1-kunren build/restored.txt | grep -q "a b.png" && res 1-kunren build/restored.txt | grep -qx Assets/csc.rsp && no_tool && [ "$(cat "$S/backup.kept/"*-owner/"Assets/a b.png" | head -n1)" = png ]'; off
}
s_afterup() {
local f; new afterup ok later; f="$O/Assets/$D/mine.mat"; ship; go; done_n 1; echo "$f" > "$C/after"; plan '2 upload'; ok "番を出す段が閉じた直後に、組み立ての済んだ物へ本人が足した物は、消さない" 'done_n 2 && [ "$(cat "$f")" = owner ] && res 2 upload/added.txt | grep -qx "${f#"$O/"}"'; rm "$C/after"; plan '3 upload'; ok "検査した時と違うので、番を出さない" 'done_n 3 && [ "$(calls)" = "build upload" ] && [ "$(cat "$f")" = owner ]'; off
}
s_afterfail() {
new afterfail fail; echo "$O/Assets/$D/mine.mat" > "$C/after"; ship; go; ok "組み立てが通らずに外す物に、本人が手を入れていたら、消さずに移す" 'done_n 1 && none && [ "$(cat "$S/backup.kept/"*-kunren/"$D/mine.mat")" = owner ] && no_tool'; off
new afterok ok; echo "$O/Assets/$D/mine.mat" > "$C/after"; ship; go; ok "組み立ては通っても、閉じた直後に手が入ったら、検査が済んだ事にしない" 'done_n 1 && none && [ ! -e "$M/built" ] && [ "$(cat "$S/backup.kept/"*-kunren/"$D/mine.mat")" = owner ] && [ -z "$(status built)" ]'; off
}
s_frozen() { # Unity が固まった（道具の中の時計も止まるので、外から見る）
local HANG=3; new frozen ok frozen; ship; go; done_n 1; plan '2 upload'; ok "Unity が固まったら、決めた時間で止める。印と、場面に入った ID は残し、ほかは元に戻す。結果の行は「要確認」" 'done_n 2 && grep -q 固まっている "$C/log" && [[ "$(line upload)" == $CUT ]] && doubt && grep -qx "saved new-1" "$sc" && [ "$(plain)" = "$was" ] && no_tool && [ "$(status unsure)" = kunren ]'; echo absent > "$C/verify"; plan '3 upload'; ok "　次は読むだけ" 'done_n 3 && [ "$(calls)" = "build upload verify" ] && unmarked'; off
}
s_alive() {
local HANG=2; new alive ok alive; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "画面のコマが動いている間は、決めた時間を過ぎて待っても、止めない" 'sleep 5 && kill -0 $pid && state upload && ! grep -q 固まっている "$C/log"'; touch "$C/go.upload"; ok "　本人が押した後の結果を受け取る" 'done_n 2 && [ "$(status sent)" = kunren=ok ]'; off
}
s_afterlost() {
new afterlost ok cut; ship; go; done_n 1; echo "$sc" > "$C/after"; plan '2 upload'; done_n 2; rm "$C/after"; echo absent > "$C/verify"; plan '3 upload'; ok "成否が分からないまま閉じた直後に、本人が直した場面は、成立していないと分かっても戻さない" 'done_n 3 && unmarked && [ "$(cat "$sc")" = owner ]'; off
new afterverify ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; echo "$sc" > "$C/after"; echo absent > "$C/verify"; plan '3 upload'; ok "読むだけの段が閉じた直後に直した場面も、戻さない" 'done_n 3 && unmarked && [ "$(cat "$sc")" = owner ]'; off
}
s_afterstuck() {
new afterstuck dirty; r=$(rest); touch "$C/failcp"; ship; go; done_n 1; rm "$C/failcp"; echo owner > "$O/Assets/a b.png"; plan '2 build'; ok "控えから戻せなかった後に、見ていない間に本人が直した物も、次の回で戻さない（ほかの物は戻す）" 'done_n 2 && [ "$(calls)" = "build build" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_worker() {
local m; for m in worker ghost; do new "$m" $m; ship; go; ok "こちらの Unity が起こした手伝いのプロセスは（$m）、印が無くても、一瞬だけ離れて残っても、本人の Unity と取り違えない" 'done_n 1 && [ "$(calls)" = build ] && [ -s "$sc" ] && ! grep -q 先に開いた "$C/log"'; off; done
}
s_stuck() {
new stuck dirty; touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある時は、控えを残す）" '[ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log" && [ "$(line build)" = "build の結果（kunren）: ok$UNPUT" ] && [ -z "$(status built)" ]'; rm "$C/failcp"
open_owner; until_ 'state yield'; echo owner > "$O/Assets/a b.png"; kill $owner; plan '2 build'; ok "その後に本人が直した物は、次の回でも控えで消さない。控えは残す" 'done_n 2 && [ "$(calls)" = "build build" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ]'; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}
s_cutowner() {
new cutowner wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "途中で切れた後に本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/HitohakoAdd" ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ] && [ "$(calls)" = build ]'; kill $owner; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}

par=(s_build s_bad s_words s_there s_full s_cut s_running s_swap s_retool s_swapup s_none s_start s_late s_early s_upload s_changed s_retry s_temps s_retrynew s_lost s_died s_diedstuck s_diedafter s_lostok s_lostmine s_lostpod s_lostoff s_stray s_waiting s_turn s_sets s_hang s_frozen s_alive s_verifyoff s_queue s_plans s_after s_afterup s_afterfail s_afterlost s_afterstuck); seq=(s_sweep s_owner s_edge s_during s_busy s_brief s_worker s_stuck s_cutowner)
[ ${#want[@]} = 0 ] || { par=(); seq=("${want[@]}"); } # 名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-6}" ]; do sleep 0.2; done; $f > "$T/$f.out" 2>&1 & done; wait # 一度に6つまで
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
