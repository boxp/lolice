#!/bin/bash
# hitohako/run.sh の試験（BOXP-1493）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md の表と例（6着で違う所は11節）から決めた。
# 公式 CLI・VirtualGL・画面は偽物に置き換える。本人の Unity 役のプロセスを残さない場面は、番号を分けて同時に流す。
# 残す場面は、ほかの場面から見えてしまうので、後で1つずつ流す。
# 使い方: bash tests/vrchat-unity/hitohako-run-test.sh [場面の名前…]（本番と同じイメージの中でも流せる）
set -u; export LC_ALL=C.UTF-8; want=("$@")
H="${HITOHAKO_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)}"; T=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
holds() { eval "$1"; } # 条件の中の return が ok() まで抜けると、合格も不合格も出ずに消えるので、1段はさむ
ok() { if holds "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && { tail -n 5 "$C/log"; tr '\n' ',' < "$C/calls"; echo; } 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
C=; . "$H/run.sh" || exit 1

# ---- 4節の表（上から最初に当てはまる行。- はどちらでも）。32通りを全部流す。続けて、3節の印の表、11節の「送る段を頼まれた時」の表、依頼の言葉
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
while read -r a b w; do ok "印の表: 送信済み=$a 送信中=$b → $w" '[ "$(upload_action $a $b)" = $w ]'; done <<< $'yes yes done\nyes no done\nno yes verify\nno no upload'
while read -r a b w; do ok "送る段の表: 成否が分からない着=$a 送れる着=$b → $w" '[ "$(send_plan $a $b)" = $w ]'; done <<< $'yes yes verify\nyes no verify\nno yes upload\nno no none'
for p in 1 '1 build' '2 upload' '30 build' '3 upload seifuku taiso' '4 build mizugi' '5 upload henshin seifuku shifuku kani taiso mizugi'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' build 'upload 2' '2 play' '2 upload build' '2 upload; rm x' '1234 build' $'2 build\nx' '3 upload Seifuku' '3 upload seifuku;' '3 upload  seifuku' '3 seifuku' '3 upload henshin henshin henshin henshin henshin henshin henshin'; do ok "依頼として読まない: ${p:-（空）}" '! good_plan "$p"'; done
ok "着の一覧（sets.tsv）は11節の表と同じ順・場所・名前・段階で、指摘の文がある" '[ "$(cut -f1-4 "$H/sets.tsv" | tr "\t" "|")" = "henshin|HitohakoHenshin|ひとはこ 変身後 v1|VeryPoor
seifuku|HitohakoSeifuku|ひとはこ 夏制服 v6|Medium
shifuku|HitohakoShifuku|ひとはこ 私服 v5|Medium
kani|HitohakoKani|ひとはこ 簡易フォーム v1|Medium
taiso|HitohakoTaiso|ひとはこ 体操服 v1|Medium
mizugi|HitohakoMizugi|ひとはこ スクール水着 v1|Medium" ] && [ "$(awk -F"\t" "NF == 5 && \$5 != \"\"" "$H/sets.tsv" | wc -l)" = 6 ]'
memo() { awk -F'\t' -v w="$1" 'index($5, w) {print $1}' "$H/sets.tsv" | xargs; }
ok "着ごとの指摘は3つ: 布の質感は3着、胸まわりの形は変身後のほかの5着、左の三つ編みの編み始めは6着とも（花飾りの無い4着で目立つ。変身後と簡易フォームには桜の髪飾りがある）。どの着も「ご指摘を受けている版」" '[ "$(memo 布の質感)" = "kani taiso mizugi" ] && [ "$(memo 胸まわりの形)" = "seifuku shifuku kani taiso mizugi" ] && [ "$(memo 左の三つ編みの編み始め)" = "henshin seifuku shifuku kani taiso mizugi" ] && [ "$(memo 花飾りが無い)" = "seifuku shifuku taiso mizugi" ] && [ "$(memo ご指摘を受けている版)" = "henshin seifuku shifuku kani taiso mizugi" ]'
ok "道具の窓の上にも、3つの指摘と、送るのは直す前の版・直した版は改めて許可をもらって別に送る事を出す" 'g=$(sed -n "s/^    const string Before = //p" "$H/HitohakoGate.cs"); [ -n "$g" ] && for w in 今回送るのは、ご指摘を直す前の版です 改めて許可をいただいてから、別に送ります 簡易フォーム・スクール水着・体操服の布の質感 上半身（胸まわり）の形 ひとはこさんの左の三つ編みの編み始め 花飾りの無い4着で特に目立つ "new approval"; do [[ "$g" == *"$w"* ]] || return; done; [ "$(grep -c "GUILayout.Label(Before" "$H/HitohakoGate.cs")" = 1 ]'
ok "右下の記録の窓は、道具の窓の下のボタンに重ならない（画面 1600×900。1行 23px・題と枠 25px は、本番のイメージの画面で測った値）" 'r=$(grep -oE "geometry 96x[0-9]+-10-10" "$H/run.sh" | grep -oE "[0-9]+-10-10" | cut -d- -f1); g=$(grep -oE "w.position = new Rect\(745, 30, 800, [0-9]+\)" "$H/HitohakoGate.cs" | grep -oE "[0-9]+\)" | tr -d ")"); [ "$((900 - 10 - 25 - 4 - r * 23))" -ge "$((30 + 25 + g))" ] && [ "$(grep -oE "tail -n [0-9]+ -F" "$H/run.sh" | sort -u)" = "tail -n $r -F" ]'
ok "送った着は、場面に新しい ID を保存してから「送信済み」の印を付ける（間で止まっても「送信中」のままなので、次の読み直しで保存し直せる）" 'b=$(sed -n "/static async Task<SendLine.Result> Reread(/,/^    }/p" "$H/HitohakoUpload.cs"); s=$(grep -obF "EditorSceneManager.SaveScene(" <<< "$b" | cut -d: -f1); m=$(grep -obF "Mark(\"sent\"" <<< "$b" | cut -d: -f1); [ -n "$s" ] && [ -n "$m" ] && [ "$s" -lt "$m" ]'
ok "依頼に使える着は、run.sh と relay.py で一覧と同じ" 'i=$(cut -f1 "$H/sets.tsv" | xargs | tr " " "|"); [ "${IDS:-}" = "$i" ] && grep -qF "($i)" "$H/relay.py"'

# ---- 偽物
mkdir -p "$T/bin"; cat > "$T/bin/vrchat-unity-vgl" <<'S'
#!/bin/bash
export VGL=1; exec "$@"
S
printf '#!/bin/sh\nexit 0\n' > "$T/bin/xdotool"; cp "$T/bin/xdotool" "$T/bin/xterm"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/build[.着]・$FAKE/upload・$FAKE/verify の1語で決める
j=$(grep -oE 'HitohakoUpload\.(Build|Upload|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=$3; ids=$HITOHAKO_IDS; one=${ids%% *}; M=$HITOHAKO_STATE; m=$(cat "$FAKE/$j.$one" 2>/dev/null || cat "$FAKE/$j")
dir() { awk -F'\t' -v i="$1" '$1 == i {print $2}' "$HITOHAKO_SETS"; }; scene() { echo "$p/Assets/Scenes/$(dir "$1").unity"; }
echo "$j:${ids// /,} ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; t=$j; [ "$j" = build ] && t=build.$one; env | sort > "$FAKE/env.$t"; echo "$*" > "$FAKE/args.$t"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$t"; cat "$p/Assets/HitohakoUpload/Editor/HitohakoUpload.cs" > "$FAKE/tool.$t"
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); printf 'import ok\n[Licensing] serial number XX-1234\nmail someone@example.com\n' > "$log"
end() { [ -n "${1:-}" ] && echo "$1" > "$HITOHAKO_OUT/end"; exit 0; }
dirty() { echo broken > "$p/Assets/a b.png"; rm -f "$p/Assets/csc.rsp"; echo broken > "$p/Assets/KohakoNavi/k.fbx"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; for v in '' 21 23 26; do echo broken > "$p/Assets/Hitohako$v/Hitohako.prefab"; rm -f "$p/Assets/Scenes/Hitohako$v.unity"; done
  for i in $(cut -f1 "$HITOHAKO_SETS"); do [[ " $ids " = *" $i "* ]] || [ ! -d "$p/Assets/$(dir $i)" ] || { echo broken > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo broken > "$(scene $i)"; }; done; } # この段の着ではない、前に組み立てた着も汚す
waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 600); do [ -e "$FAKE/go.$j" ] && return; sleep 0.1; done; }
save() { echo "scene $one $(date +%N)" > "$(scene $one)"; echo meta > "$(scene $one).meta"; echo "prefab $one" > "$p/Assets/$(dir $one)/Hitohako.prefab"; mkdir -p "$p/$(dir $one)Shots" "$HITOHAKO_OUT/shots"; echo "png $one" > "$HITOHAKO_OUT/shots/a.png"; echo "hyoushi $one" > "$HITOHAKO_OUT/shots/00_hyoushi.png"; }
sending() { echo t > "$M/$1/sending"; echo "reserved $1" >> "$(scene $1)"; }; sent() { echo "avtr_$1 private" > "$M/$1/sent"; echo "with-id $1" >> "$(scene $1)"; }; dry() { for i in $ids; do echo dry >> "$(scene $i)"; echo dry > "$p/Assets/$(dir $i)/Hitohako.prefab"; echo dry > "$p/Assets/$(dir $i)/dry.mat"; done; }
first() { echo ok > "$FAKE/$j.$one"; echo owner > "$p/Assets/a b.png"; env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 300) & echo $! > "$1"' _ "$FAKE/owner" > /dev/null 2>&1; sleep 0.5; } # 本人が先に同じプロジェクトを開いて、直しを保存した
case "$j $m" in
  "build worker") env -i bash -c 'exec -a /opt/unity/Editor/Unity sleep 2' > /dev/null 2>&1 & wait $!; save; end ok ;; # Unity が起こした手伝い。環境変数の印が伝わっていない
  "build ghost") env -i bash -c '(exec -a /opt/unity/Editor/Unity sleep 0.3) &' > /dev/null 2>&1; sleep 2; save; end ok ;; # 起こした物から離れて、一瞬だけ残る手伝い
  "build busy") first; exit 1 ;; "upload busy") first; waits ;; # 画面なしはすぐ終わる。画面ありは「もう開いています」の窓のまま止まる
  "build brief" | "upload brief") trap 'kill "$(cat "$FAKE/owner")"; exit 1' TERM; first; waits ;; # こちらが閉じ始めた時に、本人の方も閉じる
  "build ok") save; end ok ;; "build dirty") dirty; save; end ok ;; "build fail") dirty; save; end "failed: x" ;; "build crash") dirty; save; exit 139 ;; "build wait") dirty; save; waits; end ok ;; "build nothumb") save; rm "$HITOHAKO_OUT/shots/00_hyoushi.png"; end ok ;;
  "upload ok") dirty; dry; for i in $ids; do sending $i; sent $i; done; end "ok 全部" ;;
  "upload one") dry; sending $one; sent $one; end "ok 1体" ;; # 本人が、1着だけに印を入れた
  "upload early") dirty; dry; end "failed: 送る前に止まった" ;; "upload later") dry; end "later 本人があとにした" ;; "upload hang") dirty; dry; waits ;;
  "upload gate") dry; echo "本人の操作待ち: 印を入れてください" > "$HITOHAKO_OUT/ui.txt"; echo mado > "$HITOHAKO_OUT/gate.png"; waits; end "later 本人があとにした" ;;
  "upload cancel") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; if [ $n = 2 ]; then mv "$M/$i/sending" "$HITOHAKO_OUT/$i.absent"; else sent $i; fi; done; end "ok 取りやめ 1体" ;;
  "upload cut2") dry; n=0; for i in $ids; do n=$((n + 1)); sending $i; [ $n = 2 ] && exit 139; sent $i; done ;; # 2着目の途中で落ちる
  "upload wait") sending $one; echo "本人の操作待ち: 窓" > "$HITOHAKO_OUT/ui.txt"; waits; sent $one; [ -e "$HITOHAKO_OUT/stop" ] && end "failed: 設定が外された"; for i in ${ids#$one}; do sending $i; sent $i; done; end "ok 全部" ;;
  "verify absent") for i in $ids; do mv "$M/$i/sending" "$HITOHAKO_OUT/$i.absent"; done; end "failed: サーバーに無い" ;; "verify unknown") end "要確認 予約だけが残っている" ;; "verify wait") echo "Unity が開きました" > "$HITOHAKO_OUT/ui.txt"; waits ;; "verify ok") for i in $ids; do sent $i; done; end "ok" ;;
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
chmod +x "$T/bin/"*
sum() { sha256sum < "$1" | cut -c1-64; }
q="$T/k/hitohako"; while IFS=$'\t' read -r i d _; do mkdir -p "$q/$d/Textures" "$q/$d/Kohako"; echo "navi $i" > "$q/$d/Kohako/KohakoNavi.fbx"; echo "fbx $i" > "$q/$d/Hitohako.fbx"; echo m > "$q/$d/Hitohako.fbx.meta"; echo png > "$q/$d/Textures/face.png"; echo "guid $i" > "$q/$d.meta"; done < "$H/sets.tsv"; echo follow > "$q/follow.tsv"
N6="${N6:-3}" # ふだんの場面は、表の上から3着で流す（6着の全部は s_build6 で流す）
new() { # $1=名前 $2=組み立ての段の振る舞い $3=送る段の振る舞い
  C="$T/$1"; A="$C/home"; O="$C/work/projects/vrchat_9-Migrated-Migrated"; S="$C/work/.ops/hitohako6"; M="$S/mark"; E="$A/.vrchat-unity/editors/2022.3.22f1/Editor"
  mkdir -p "$C/one" "$E" "$O/Assets/Scenes" "$O/Assets/KohakoNavi" "$O/Packages" "$O/ProjectSettings" "$O/Library" "$S/in"; printf '#!/bin/sh\n' > "$E/Unity"; chmod +x "$E/Unity"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo navi > "$O/Assets/Scenes/IchihakoKohako.unity"; echo k > "$O/Assets/KohakoNavi/k.fbx"; echo png > "$O/Assets/a b.png"; echo rsp > "$O/Assets/csc.rsp"; echo '{}' > "$O/Packages/manifest.json"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo big > "$O/Library/ArtifactDB"
  for v in '' 21 23 26; do mkdir "$O/Assets/Hitohako$v"; echo "fbx$v" > "$O/Assets/Hitohako$v/Hitohako.fbx"; echo "prefab$v" > "$O/Assets/Hitohako$v/Hitohako.prefab"; echo "guid$v" > "$O/Assets/Hitohako$v.meta"; echo "scene$v avtr_$v" > "$O/Assets/Scenes/Hitohako$v.unity"; echo "guid$v" > "$O/Assets/Scenes/Hitohako$v.unity.meta"; done # 前からある18版・21版・23版・26版
  cp -R "$T/k" "$C/k"; kit "$C/kit.tgz"; cp "$H/run.sh" "$H/HitohakoUpload.cs" "$H/HitohakoGate.cs" "$C/one/"; head -n "$N6" "$H/sets.tsv" > "$C/one/sets.tsv"; echo "$1" > "$C/one/id"; use_kit "$C/kit.tgz"
  echo "$2" > "$C/build"; echo "${3:-ok}" > "$C/upload"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; was=$(plain)
}
kit() { tar -C "$C/k" -czf "$1" hitohako; }
use_kit() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/kit.txt"; }
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="$C/work" HITOHAKO_START="${START:-0}" HITOHAKO_TICK=0.2 HITOHAKO_QUIET="${QUIET:-2}" HITOHAKO_GRACE=1 HITOHAKO_BOOT_SECONDS="${BOOT:-3600}" HITOHAKO_MAX_SECONDS=600 HITOHAKO_MIN_FREE="${FREE:-0}" FAKE="$C" DISPLAY= bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
put() { cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
ship() { put "$C/kit.tgz" kit.tgz; }
until_() { for _ in $(seq "${TRIES:-900}"); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { [ "$(jq -r .state "$S/out/status.json" 2>/dev/null)" = "$1" ]; }
calls() { cut -d' ' -f1 "$C/calls" | xargs; }
D() { echo "Hitohako${1^}"; }; sc() { echo "$O/Assets/Scenes/$(D "$1").unity"; }
plain() { (cd "$O" && find . -type f ! -path './Assets/Hitohako[HSKTM]*' ! -path './Assets/Scenes/Hitohako[HSKTM]*' ! -name added.asset ! -path './Library/*' -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Scenes/IchihakoKohako.unity" "$O"/Assets/Hitohako{,21,23,26}/* "$O"/Assets/Scenes/Hitohako{,21,23,26}.unity 2>/dev/null); } # 前からあったファイル（18版・21版・23版・26版を含む）の中身と更新の時刻
kept() { (cd "$O" && for i in "$@"; do find "Assets/$(D "$i")" "Assets/$(D "$i").meta" "Assets/Scenes/$(D "$i").unity" "Assets/Scenes/$(D "$i").unity.meta" -type f -printf '%H/%P %s %T@\n' | sort; cat "Assets/$(D "$i")/Hitohako.prefab" "Assets/Scenes/$(D "$i").unity"; done) 2>/dev/null; } # 組み立てた着の中身と時刻
res() { tar xOf "$(ls "$S/out"/*-"$1".tar)" --wildcards "*/$2"; }
done_n() { until_ "[ \"\$(cat $S/state/${C##*/}/*.last 2>/dev/null)\" = $1 ]" && until_ "state idle"; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; until_ 'pgrep -f "^/opt/unity/Editor/Unity" >/dev/null'; }
stop_pod() { kill -9 $pid; wait $pid 2>/dev/null; pkill -f "$T/bin/unity .*$C/"; }
off() { rm -rf "${C:?}/one"; until_ '! kill -0 $pid 2>/dev/null'; }
gone() { [ ! -e "$S" ] && ! grep -lsxzF "HITOHAKO_MARK=${C##*/}" /proc/[0-9]*/environ >/dev/null; }
no_tool() { [ ! -e "$O/Assets/HitohakoUpload" ] && [ ! -e "$O/Assets/HitohakoUpload.meta" ] && ! ls -d "$O"/Hitohako*Shots >/dev/null 2>&1 && [ ! -e "$S/backup" ]; }
rest() { plain | grep -v '^Assets/a b.png ' | grep -vxE 'png|owner'; } # 本人が直す1つのほかの、前からあったファイル
none() { local i; for i in "$@"; do ! ls -d "$O/Assets/$(D "$i")"* "$(sc "$i")"* >/dev/null 2>&1 || return 1; done; } # その着の物が何も無い
clean() { none henshin seifuku shifuku kani taiso mizugi && no_tool && [ "$(plain)" = "$was" ]; } # 始める前と同じ
B3='build:henshin build:seifuku build:shifuku'

# ---- 11節: 1着ずつ組み立てて検査する
s_build6() {
local N6=6 i; new build6 dirty; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo broken > "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式は使わない" 'until_ "grep -q 使いません $C/log" && sleep 0.5 && [ ! -s "$C/calls" ] && none henshin seifuku shifuku kani taiso mizugi'
ship; ok "正しい一式で、頼まなくても6着を表の順に1回ずつ組み立てる（画面なし・GPU あり）" 'done_n 1 && [ "$(calls)" = "$B3 build:kani build:taiso build:mizugi" ] && [ "$(cut -d" " -f2 "$C/calls" | sort -u)" = gpu ] && [ "$(grep -l -- --batchmode "$C"/args.build.* | wc -l)" = 6 ]'
ok "その着の一式だけを置いてから、本人の設定で開く（前に組み立てた着は残っている）" 'for f in HitohakoUpload/Editor/HitohakoUpload.cs HitohakoUpload/Editor/HitohakoGate.cs HitohakoShifuku/Hitohako.fbx HitohakoShifuku/Hitohako.fbx.meta HitohakoShifuku/Textures/face.png HitohakoShifuku/Kohako/KohakoNavi.fbx HitohakoShifuku.meta HitohakoHenshin/Hitohako.prefab HitohakoSeifuku/Hitohako.prefab; do grep -qx "Assets/$f" "$C/files.build.shifuku" || return; done; ! grep -qE "HitohakoKani|HitohakoTaiso|HitohakoMizugi" "$C/files.build.shifuku" && grep -qx "HOME=$A" "$C/env.build.shifuku"'
ok "道具の名前空間の行は、着ごとに替わる" 'for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(grep -c "^using Kit = " "$C/tool.build.$i")" = 1 ] && grep -qx "using Kit = $(D $i);" "$C/tool.build.$i" && [ "$(grep -v "^using Kit = " "$C/tool.build.$i" | cksum)" = "$(grep -v "^using Kit = " "$H/HitohakoUpload.cs" | cksum)" ] || return; done'
ok "着の一覧と、追従の動きの試しの表を渡す" 't=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.build.kani"); cmp -s "$t" "$C/one/sets.tsv" && t=$(sed -n "s/^HITOHAKO_FOLLOW=//p" "$C/env.build.kani") && [ "$(cat "$t")" = follow ]'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、18版・21版・23版・26版の物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1-henshin build/restored.txt | LC_ALL=C sort | xargs -d "\n" printf "%s,")" = "Assets/Hitohako/Hitohako.prefab,Assets/Hitohako21/Hitohako.prefab,Assets/Hitohako23/Hitohako.prefab,Assets/Hitohako26/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako.unity,Assets/Scenes/Hitohako21.unity,Assets/Scenes/Hitohako23.unity,Assets/Scenes/Hitohako26.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "前に組み立てた着が、次の着の組み立てで変わっても、検査した時の中身へ戻る" 'res 1-seifuku build/restored.txt | grep -qx Assets/HitohakoHenshin/Hitohako.prefab && res 1-mizugi build/restored.txt | grep -qx Assets/Scenes/HitohakoTaiso.unity && for i in henshin seifuku shifuku kani taiso mizugi; do [ "$(cat "$O/Assets/$(D $i)/Hitohako.prefab")" = "prefab $i" ] && grep -q "^scene $i " "$(sc $i)" || return; done'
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
local m; for m in fail crash nothumb; do new "onebad$m" ok; echo $m > "$C/build.seifuku"; ship; go; ok "2着目だけが$m: その着だけを外し、ほかの着は残る" 'done_n 1 && [ "$(calls)" = "$B3" ] && none seifuku && [ "$(cat "$O/Assets/HitohakoShifuku/Hitohako.prefab")" = "prefab shifuku" ] && [ -s "$(sc henshin)" ] && no_tool && [ "$(plain)" = "$was" ] && [ "$(jq -r .built "$S/out/status.json")" = "henshin shifuku" ]'
echo ok > "$C/build.seifuku"; plan '2 build'; ok "$m の後、もう一度頼めば、その着だけを組み立てる" 'done_n 2 && [ "$(calls)" = "$B3 build:seifuku" ] && [ -s "$(sc seifuku)" ]'; plan '3 upload'; ok "$m の後も、3着とも送れる" 'done_n 3 && [ "$(calls)" = "$B3 build:seifuku upload:henshin,seifuku,shifuku" ]'; off; done
}
s_pickbuild() {
new pickbuild ok; plan '1 build shifuku henshin'; ship; go; ok "着を並べて頼むと、その着だけを表の順に組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && none seifuku'
plan '2 build kani'; ok "一覧に無い着は、何もしない" 'done_n 2 && [ "$(calls)" = "build:henshin build:shifuku" ] && grep -q "決めた着ではない" "$C/log"'; off
}
s_there() {
new there ok; mkdir "$O/Assets/HitohakoSeifuku"; echo mine > "$O/Assets/HitohakoSeifuku/Hitohako.fbx"; ship; go; ok "同じ場所に前から物がある着は、触らずに飛ばす。ほかの着は組み立てる" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$O/Assets/HitohakoSeifuku/Hitohako.fbx")" = mine ]'; off; ok "外しても、その物は残る" '[ "$(cat "$O/Assets/HitohakoSeifuku/Hitohako.fbx")" = mine ]'
new therescene ok; echo mine > "$(sc seifuku)"; ship; go; ok "新しい場面と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$(sc seifuku)")" = mine ] && [ ! -e "$O/Assets/HitohakoSeifuku" ]'; off
new thereshots ok; mkdir "$O/HitohakoSeifukuShots"; echo mine > "$O/HitohakoSeifukuShots/a.png"; ship; go; ok "絵の置き場と同じ名前の物が前からある着は、触らずに飛ばす" 'done_n 1 && [ "$(calls)" = "build:henshin build:shifuku" ] && [ "$(cat "$O/HitohakoSeifukuShots/a.png")" = mine ]'; off
}
s_full() {
local FREE=999999999999999; new full ok; ship; go; ok "空きが足りなければ始めない" 'done_n 1 && [ ! -s "$C/calls" ] && clean'; off
}
s_cut() {
new cut ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; k=$(kept henshin | grep -v ' [0-9.]*$'); stop_pod; echo ok > "$C/build.seifuku"; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/HitohakoUpload" ] && [ "$(plain)" != "$was" ]'
go; ok "2着目の途中で Pod が落ちたら、元に戻してから、2着目から組み立てる（1着目は作り直さない）" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(plain)" = "$was" ] && [ -s "$(sc seifuku)" ] && [ "$(cat "$O/Assets/HitohakoHenshin/Hitohako.prefab")" = "prefab henshin" ] && no_tool'; off
}
s_running() {
new running ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; ok "2着目の途中で外されたら、止めて2着目だけを元に戻す" 'off && gone && none seifuku shifuku && [ "$(cat "$O/Assets/HitohakoHenshin/Hitohako.prefab")" = "prefab henshin" ] && no_tool && [ "$(plain)" = "$was" ]'
}
s_swap() {
new swap ok; ship; go; done_n 1; echo mine > "$O/Assets/HitohakoSeifuku/Hitohako.prefab"; echo v2 > "$C/k/hitohako/HitohakoHenshin/v2"; kit "$C/kit2.tgz"; use_kit "$C/kit2.tgz"; ok "決めた sha256 が変わったら、新しい一式を待つ" 'until_ "[ \$(grep -c 一式が届くのを待っています $C/log) -ge 1 ]" && until_ "state kit" && [ "$(calls)" = "$B3" ]'
put "$C/kit2.tgz" kit.tgz; ok "手が入っていない着は、外して組み立て直す。本人が手を入れた着は外さない" 'until_ "[ \"\$(calls)\" = \"$B3 build:henshin build:shifuku\" ]" && until_ "state idle" && [ -e "$O/Assets/HitohakoHenshin/v2" ] && [ "$(cat "$O/Assets/HitohakoSeifuku/Hitohako.prefab")" = mine ] && grep -q 手が入っている "$C/log"'; off
}
s_swapup() { # 着の一覧（送る名前）は一式と一緒に変わる。前の一式で組み立てた着を、新しい名前で送ってしまわないように
new swapup ok; ship; go; done_n 1; echo v2 > "$C/k/hitohako/HitohakoHenshin/v2"; kit "$C/kit2.tgz"; plan '1 upload'; use_kit "$C/kit2.tgz"; until_ 'state kit'; put "$C/kit2.tgz" kit.tgz; t="$S/state/swapup/$(cut -c1-8 "$C/one/kit.txt").last"
ok "一式が新しくなった後、組み立て直す前に送る段を頼まれても、前の一式で組み立てた着は送らない" 'until_ "[ \"\$(cat $t 2>/dev/null)\" = 1 ]" && until_ "state idle" && [ "$(calls)" = "$B3" ] && [ "$(grep -c "いまの一式で組み立てた物ではないので送りません" "$C/log")" = 3 ]'
plan '2 build'; until_ '[ "$(cat "$t")" = 2 ]'; plan '3 upload'; ok "組み立て直せば送れる" 'until_ "[ \"\$(cat $t)\" = 3 ]" && until_ "state idle" && [ "$(calls)" = "$B3 $B3 upload:henshin,seifuku,shifuku" ] && [ -e "$O/Assets/HitohakoHenshin/v2" ]'; off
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

# ---- 11節: 送る段
s_early() {
new early fail; plan '1 upload'; ship; go; ok "検査の前に頼まれても、送らない" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(grep -c "検査が済んでいないので送りません" "$C/log")" = 3 ]'
plan '2 build'; done_n 2; plan '3 upload'; ok "検査に通っていなければ、送らない" 'done_n 3 && [ "$(calls)" = "$B3" ] && clean'; off
}
s_upload() {
new upload ok; ship; go; done_n 1; plan '2 upload'; ok "頼むと、画面あり・本人の設定で、Unity を1回だけ開いて3着を渡す" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "upload:henshin,seifuku,shifuku gpu" ] && ! grep -q -- --batchmode "$C/args.upload" && grep -qx "HOME=$A" "$C/env.upload" && [ "$(res 2 upload/end)" = "ok 全部" ] && grep -qx "using Kit = HitohakoHenshin;" "$C/tool.upload"'
ok "表紙は、検査の時に撮った物を印の場所から渡す" 't=$(sed -n "s/^HITOHAKO_STATE=//p" "$C/env.upload"); [ "$(cat "$t/shifuku/thumb.png")" = "hyoushi shifuku" ]'
ok "送った後も、前からあったファイルと検査した材質は同じ。場面に入った新しい ID は残る" '[ "$(plain)" = "$was" ] && for i in henshin seifuku shifuku; do [ "$(cat "$O/Assets/$(D $i)/Hitohako.prefab")" = "prefab $i" ] && [ ! -e "$O/Assets/$(D $i)/dry.mat" ] && grep -qx "with-id $i" "$(sc $i)" || return; done; no_tool && [ "$(jq -r .sent "$S/out/status.json")" = "henshin seifuku shifuku" ]'
plan '3 upload'; ok "2回目は送らない" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ] && [ "$(grep -c "もう送りません" "$C/log")" = 3 ]'
kill $pid; wait $pid 2>/dev/null; echo upload2 > "$C/one/id"; go; until_ "[ -d $S/state/upload2 ]"; until_ 'state idle'; plan '7 upload'; ok "番号を変えて始め直しても、送らない・組み立て直さない" 'until_ "[ \"\$(cat $S/state/upload2/*.last)\" = 7 ]" && until_ "state idle" && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ]'; off; ok "片付けた後も、場面に入った ID は残る" 'gone && grep -qx "with-id seifuku" "$(sc seifuku)"'
}
s_pick() {
new pick ok; ship; go; done_n 1; k=$(kept seifuku); plan '2 upload shifuku henshin'; ok "着を並べて頼むと、その着だけを表の順に渡す" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,shifuku" ] && [ "$(kept seifuku)" = "$k" ]'
k=$(kept henshin shifuku); plan '3 upload'; ok "次に頼むと、残りの着だけ。先に送った着は、ID の入った場面も材質も変わらない" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,shifuku upload:seifuku" ] && [ "$(kept henshin shifuku)" = "$k" ] && res 3 upload/restored.txt | grep -qx Assets/Scenes/HitohakoHenshin.unity && [ "$(plain)" = "$was" ]'; off
new pickone ok one; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 upload'; ok "本人が1着だけに印を入れたら、印の無い着は検査した時のまま" 'done_n 2 && [ "$(kept seifuku shifuku)" = "$k" ] && grep -qx "with-id henshin" "$(sc henshin)" && [ "$(jq -r .sent "$S/out/status.json")" = henshin ]'
echo ok > "$C/upload"; plan '3 upload'; ok "その後に頼むと、残りの2着だけ" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:seifuku,shifuku" ]'; off
}
s_changed() {
new changed ok; ship; go; done_n 1; cp -p "$(sc seifuku)" "$C/n"; echo x >> "$(sc seifuku)"; echo x >> "$O/Assets/HitohakoHenshin/Hitohako.prefab"; echo x > "$O/Assets/HitohakoShifuku/new.mat"; plan '2 upload'; ok "検査の後に場面・材質が変わった着や、物が増えた着は、送らない" 'done_n 2 && [ "$(calls)" = "$B3" ] && [ "$(grep -c 変わっているので送りません "$C/log")" = 3 ]'
cp -p "$C/n" "$(sc seifuku)"; plan '3 upload'; ok "検査した時の中身と同じ着だけを送る" 'done_n 3 && [ "$(calls)" = "$B3 upload:seifuku" ] && grep -qx "using Kit = HitohakoSeifuku;" "$C/tool.upload"'; off
}
s_retry() {
local m; for m in early later cancelall; do new "retry$m" ok $m; [ $m = cancelall ] && echo later > "$C/upload"; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 upload'; ok "送らずに終わったら（$m）、書き換わった場面と材質を、検査した時の中身へ戻す" 'done_n 2 && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
echo ok > "$C/upload"; plan '3 upload'; ok "その後、頼み直せば送れる（$m）" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && grep -q with-id "$(sc shifuku)"'; off; done
}
s_retrynew() { # 番号を変えて始め直すと、残っている同じ依頼がもう一度流れる
new retrynew ok early; ship; go; done_n 1; plan '2 upload'; done_n 2; echo ok > "$C/upload"; echo retry2 > "$C/one/id"; ok "番号を変えて始め直しても、1着を送るのは1回だけ" 'until_ "[ -e $M/shifuku/sent ]" && until_ "state idle" && sleep 0.5 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && [ "$(grep -c with-id "$(sc henshin)")" = 1 ]'; off
}
s_cancel() {
new cancel ok cancel; ship; go; done_n 1; k=$(kept seifuku); plan '2 upload'; ok "2着目だけを本人が取りやめたら、1・3着目は送信済み、2着目は検査した時の中身のまま" 'done_n 2 && [ -e "$M/henshin/sent" ] && [ -e "$M/shifuku/sent" ] && [ ! -e "$M/seifuku/sending" ] && [ "$(kept seifuku)" = "$k" ] && [ "$(plain)" = "$was" ]'
echo ok > "$C/upload"; plan '3 upload'; ok "取りやめた着は、頼み直せば送れる" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:seifuku" ]'; off
}
s_lost() {
new lost ok cut2; ship; go; done_n 1; k=$(kept shifuku); plan '2 upload'; done_n 2; ok "2着目の途中で切れたら、1着目は送信済み、2着目は場面に入った予約の ID を消さない、3着目は手つかず" '[ -e "$M/henshin/sent" ] && grep -q reserved "$(sc seifuku)" && [ -e "$M/seifuku/sending" ] && [ ! -e "$M/shifuku/sending" ] && [ "$(kept shifuku)" = "$k" ] && [ "$(plain)" = "$was" ]'
h=$(kept henshin); echo unknown > "$C/verify"; plan '3 upload'; ok "その次は、2着目をサーバーで読むだけ。分からなければ印を残し、3着目も送らない" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku verify:seifuku" ] && [ -e "$M/seifuku/sending" ] && [ ! -e "$M/shifuku/sending" ]'
plan '4 upload shifuku'; ok "分からない着がある間は、ほかの着だけを頼まれても、読むだけ" 'done_n 4 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku verify:seifuku verify:seifuku" ] && [ ! -e "$M/shifuku/sending" ]'
echo absent > "$C/verify"; plan '5 upload'; done_n 5; ok "無いと分かったら、2着目の場面を検査した時の中身へ戻す。1着目は変わらない" '[ ! -e "$M/seifuku/sending" ] && ! grep -q reserved "$(sc seifuku)" && [ "$(kept henshin)" = "$h" ]'; echo ok > "$C/upload"; plan '6 upload'; ok "無いと分かった後だけ、頼み直せば2・3着目を送る" 'done_n 6 && [ "$(tail -n1 "$C/calls")" = "upload:seifuku,shifuku gpu" ] && grep -qx "with-id seifuku" "$(sc seifuku)"'; off
}
s_lostmine() {
new lostmine ok cut2; ship; go; done_n 1; plan '2 upload'; done_n 2; echo owner >> "$(sc seifuku)"; echo absent > "$C/verify"; plan '3 upload'; ok "読み直しの前に本人が場面に手を入れていたら、無いと分かっても戻さない" 'done_n 3 && [ ! -e "$M/seifuku/sending" ] && grep -qx owner "$(sc seifuku)"'; off
}
s_lostpod() {
new lostpod ok wait; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; stop_pod; go; ok "1着目の窓を待つ間に Pod が落ちたら、次はサーバーを読むだけで、どの着も送らない" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku verify:henshin" ] && [ -e "$M/henshin/sent" ] && [ ! -e "$M/seifuku/sending" ]'; echo ok > "$C/upload"; plan '3 upload'; ok "成否が分かった後に頼めば、残りの着を送る" 'done_n 3 && [ "$(tail -n1 "$C/calls")" = "upload:seifuku,shifuku gpu" ]'; off
}
s_lostoff() {
new lostoff ok cut2; ship; go; done_n 1; plan '2 upload'; done_n 2; off; ok "成否が分からないまま外されたら、印だけは残す" '[ -e "$M/seifuku/sending" ] && [ -e "$M/henshin/sent" ] && [ "$(ls "$S")" = mark ] && [ -s "$(sc shifuku)" ]'
}
s_verifyoff() {
new verifyoff ok cut2; ship; go; done_n 1; plan '2 upload'; done_n 2; echo wait > "$C/verify"; plan '3 upload'; until_ '[ -e "$C/waiting.verify" ]'; ok "サーバーを読むだけの段の途中で外されたら、待たずに閉じて、印だけを残す" 'off && [ -e "$M/seifuku/sending" ] && [ ! -e "$M/seifuku/sent" ] && [ "$(ls "$S")" = mark ] && [ "$(plain)" = "$was" ]'
}
s_queue() {
new queue ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; plan '2 upload'; touch "$C/go.build"; ok "組み立ての途中で送る段を頼まれたら、残りの着を組み立ててから送る" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ] && [ "$(cat "$S/state/queue/"*.last)" = 2 ] && ls "$S/out"/*-1-shifuku.tar >/dev/null'; off
}
s_waiting() {
new waiting ok wait; ship; go; done_n 1; k=$(kept seifuku shifuku); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
mv "$C/one" "$C/away"; ok "1着目の窓を待つ間に外されても、その着が終わるまで閉じない" 'until_ "[ -e $S/res/*/upload/stop ]" && sleep 1.5 && kill -0 $pid && [ ! -e "$M/henshin/sent" ]'; touch "$C/go.upload"; ok "その着が終わったら、次の着を始めずに片付ける" 'until_ "! kill -0 $pid 2>/dev/null" && gone && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ] && grep -qx "with-id henshin" "$(sc henshin)" && [ "$(kept seifuku shifuku)" = "$k" ]'
}
s_gate() {
local BOOT=2; new gateoff ok gate; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人が印を入れるのを待つ間は、期限無しで待ち続ける" 'until_ "grep -q 本人の操作待ち $C/log" && sleep 3 && kill -0 $pid && state upload'; ok "待つ間に、道具の窓の写しを受け口で見られる" '[ "$(cat "$S/out/gate.png")" = mado ]'; off; ok "その間に外されたら、何も送らずに閉じ、前からあったファイルと検査した着は元のまま" 'gone && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'
new gatepod ok gate; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; stop_pod; echo ok > "$C/upload"; go; ok "印を待つ間に Pod が落ちたら、VRChat に何も作っていないので、最初からやり直す" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && [ "$(plain)" = "$was" ] && [ "$(grep -c with-id "$(sc henshin)")" = 1 ]'; off
}
s_sets() {
new sets ok gate; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; sed -i 's/ご指摘/指摘/' "$C/one/sets.tsv"; ok "印を待つ間に一覧の文が変わったら、何も送らずに閉じて、新しい中身で始め直す" 'until_ "grep -q 新しい中身で始め直します $C/log" && until_ "state idle" && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ] && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ]'
echo ok > "$C/upload"; plan '3 upload'; ok "頼み直せば、新しい文を渡して送る" 'done_n 3 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && t=$(sed -n "s/^HITOHAKO_SETS=//p" "$C/env.upload") && grep -q 指摘 "$t" && ! grep -q ご指摘 "$t"'; off
}
s_hang() {
local BOOT=2; new hang ok hang; ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 upload'; ok "送る道具が動き始めなければ、決めた時間で閉じて元に戻す" 'done_n 2 && grep -q 動き始めない "$C/log" && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ "$(plain)" = "$was" ] && no_tool'; off
}

# ---- 本人が先（本人の Unity 役が、ほかの場面からも見えるので、1つずつ流す）
s_owner() {
new owner ok; open_owner; ship; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
echo wait > "$C/build.henshin"; kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && until_ "[ -e $C/waiting.build ]" && [ "$(calls)" = build:henshin ]'
open_owner; touch "$C/go.build"; ok "1着目の組み立ての間に本人が開いたら、2着目の前で待つ" 'until_ "state yield" && sleep 1 && [ "$(calls)" = build:henshin ] && [ -s "$(sc henshin)" ]'; kill $owner; ok "閉じたら、2着目から続ける" 'done_n 1 && [ "$(calls)" = "$B3" ]'
open_owner; until_ 'state yield'; plan '2 upload'; ok "本人の Unity が開いている間は、頼まれても送らない" 'sleep 1; [ "$(calls)" = "$B3" ]'; kill $owner; ok "閉じたら送る" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku" ]'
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
new busybuild ok; r=$(rest); echo busy > "$C/build.seifuku"; ship; go; ok "2着目で本人に先に開かれて、こちらが開けなかったら、本人が保存した直しを控えで消さない。道具と2着目の物は外して待つ" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && none seifuku && [ "$(calls)" = "build:henshin build:seifuku" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、2着目から続ける" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
new busyup ok busy; r=$(rest); ship; go; done_n 1; k=$(kept henshin seifuku shifuku); plan '2 upload'; ok "送る段で本人に先に開かれたら、「もう開いています」の窓のまま待たず、閉じて譲る。直しは消えない" 'until_ "[ -e $C/owner ]" && until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && no_tool && [ "$(kept henshin seifuku shifuku)" = "$k" ] && [ ! -e "$M/henshin/sending" ]'
kill "$(cat "$C/owner")"; ok "閉じたら、送る段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ]'; off
}
s_brief() { # こちらが閉じている間に本人の方も閉じると、その後に見ても、先に開かれていた事が分からない
local QUIET=4; new briefbuild ok; r=$(rest); echo brief > "$C/build.seifuku"; ship; go; ok "本人が先に開いて、すぐ閉じた時も、閉じて決めた時間がたつまでは始めない" 'until_ "state yield" && ! pgrep -f "^/opt/unity/Editor/Unity" >/dev/null && sleep 1.5 && state yield && [ "$(calls)" = "build:henshin build:seifuku" ]'
ok "本人が先に開いて直しを保存し、こちらが閉じている間に閉じても、直しを控えで消さない。2着目から続ける" 'done_n 1 && [ "$(calls)" = "build:henshin build:seifuku build:seifuku build:shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
new briefup ok brief; r=$(rest); ship; go; done_n 1; plan '2 upload'; ok "送る段でも同じ。直しを消さずに、送る段を最初から始める" 'done_n 2 && [ "$(calls)" = "$B3 upload:henshin,seifuku,shifuku upload:henshin,seifuku,shifuku" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(rest)" = "$r" ] && no_tool'; off
}
s_worker() {
new worker ok; echo worker > "$C/build.henshin"; echo ghost > "$C/build.seifuku"; ship; go; ok "こちらの Unity が起こした手伝いのプロセスは、印が無くても、一瞬だけ離れて残っても、本人の Unity と取り違えない" 'done_n 1 && [ "$(calls)" = "$B3" ] && ! grep -q 先に開いた "$C/log"'; off
}
s_stuck() {
new stuck dirty; touch "$C/failcp"; ship; go; done_n 1; ok "（控えから戻せないファイルがある時は、控えを残す）" '[ -e "$S/backup.ok" ] && grep -q 戻せないファイル "$C/log"'; rm "$C/failcp"
open_owner; until_ 'state yield'; echo owner > "$O/Assets/a b.png"; kill $owner; plan '2 build'; ok "その後に本人が直した物は、次の回でも控えで消さない。控えは残す" 'done_n 2 && [ "$(calls)" = "build:henshin $B3" ] && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ]'; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}
s_cutowner() {
new cutowner ok; echo wait > "$C/build.seifuku"; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "途中で切れた後に本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/HitohakoUpload" ] && [ "$(cat "$S/backup.kept/"*"/Assets/a b.png")" = png ] && [ "$(calls)" = "build:henshin build:seifuku" ]'; kill $owner; off; ok "外されても、その控えは残す" '[ "$(ls "$S")" = backup.kept ]'
}

par=(s_build6 s_onebad s_pickbuild s_there s_full s_cut s_running s_swap s_swapup s_none s_start s_late s_early s_upload s_pick s_changed s_retry s_retrynew s_cancel s_lost s_lostmine s_lostpod s_lostoff s_waiting s_gate s_sets s_hang s_verifyoff s_queue); seq=(s_owner s_edge s_during s_busy s_brief s_worker s_stuck s_cutowner)
[ ${#want[@]} = 0 ] || { par=(); seq=("${want[@]}"); } # 名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-6}" ]; do sleep 0.2; done; $f > "$T/$f.out" 2>&1 & done; wait # 一度に6つまで
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
