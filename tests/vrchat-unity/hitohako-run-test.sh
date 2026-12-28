#!/bin/bash
# hitohako/run.sh の試験（BOXP-1397）。期待値は vault の Projects/hitohako-3d/vrchat-upload-spec.md の表と例（26版で違う所は10節）から決めた。
# 公式 CLI・VirtualGL・画面は偽物に置き換える。本人の Unity 役のプロセスを残さない場面は、番号を分けて同時に流す。
# 残す場面は、ほかの場面から見えてしまうので、後で1つずつ流す。
# 使い方: bash tests/vrchat-unity/hitohako-run-test.sh [場面の名前…]（本番と同じイメージの中でも流せる）
set -u; want=("$@")
H="${HITOHAKO_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/hitohako" && pwd)}"; T=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && { tail -n 4 "$C/log"; tr '\n' ',' < "$C/calls"; echo; } 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
C=; . "$H/run.sh" || exit 1

# ---- 4節の表（上から最初に当てはまる行。- はどちらでも）。32通りを全部流す。続けて、3節の印の表と、依頼の言葉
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
for p in 1 '1 build' '2 upload' '30 build'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' build 'upload 2' '2 play' '2 upload build' '2 upload; rm x' '1234 build' $'2 build\nx'; do ok "依頼として読まない: ${p:-（空）}" '! good_plan "$p"'; done

mkdir "$T/bin"; printf '#!/bin/bash\nexit 1\n' | tee "$T/bin/xterm" > "$T/bin/xdotool"; printf '#!/bin/bash\nVGL=1 exec "$@"\n' > "$T/bin/vrchat-unity-vgl"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/build・$FAKE/upload・$FAKE/verify の1語で決める
j=$(grep -oE 'HitohakoUpload\.(Build|Upload|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=$3; m=$(cat "$FAKE/$j"); K=$HITOHAKO_STATE; N="$p/Assets/Scenes/Hitohako26.unity"
echo "$j ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; env | sort > "$FAKE/env.$j"; echo "$*" > "$FAKE/args.$j"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$j"
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); printf 'import ok\n[Licensing] serial number XX-1234\nmail someone@example.com\n' > "$log"
end() { [ -n "${1:-}" ] && echo "$1" > "$HITOHAKO_OUT/end"; exit 0; }
dirty() { echo broken > "$p/Assets/a b.png"; rm -f "$p/Assets/csc.rsp"; echo broken > "$p/Assets/KohakoNavi/k.fbx"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; echo broken > "$p/Assets/Hitohako/Hitohako.prefab"; rm -f "$p/Assets/Scenes/Hitohako.unity"; for v in 21 23; do echo broken > "$p/Assets/Hitohako$v/Hitohako.prefab"; rm -f "$p/Assets/Scenes/Hitohako$v.unity"; done; }
waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 300); do [ -e "$FAKE/go.$j" ] && return; sleep 0.1; done; }
save() { echo "scene $(date +%N)" > "$N"; echo meta > "$N.meta"; echo prefab > "$p/Assets/Hitohako26/Hitohako.prefab"; mkdir -p "$p/Hitohako26Shots" "$HITOHAKO_OUT/shots"; echo png > "$HITOHAKO_OUT/shots/a.png"; }
case "$j $m" in
  "build ok") save; end ok ;; "build dirty") dirty; save; end ok ;; "build fail") dirty; save; end "failed: x" ;; "build crash") dirty; save; exit 139 ;; "build wait") dirty; save; waits; end ok ;;
  "upload ok") echo t > "$K/sending"; dirty; echo touched > "$p/Assets/Hitohako26/Hitohako.prefab"; echo "avtr_new private" > "$K/sent"; echo with-id >> "$N"; end "ok avtr_new" ;;
  "upload early") echo dry >> "$N"; echo dry > "$p/Assets/Hitohako26/Hitohako.prefab"; end "failed: 送る前に止まった" ;;
  "upload cut") echo t > "$K/sending"; echo reserved >> "$N"; exit 139 ;;
  "upload wait") echo t > "$K/sending"; echo "本人の操作待ち: 窓" > "$HITOHAKO_OUT/ui.txt"; waits; echo "avtr_new private" > "$K/sent"; end "ok avtr_new" ;;
  "verify absent") mv "$K/sending" "$HITOHAKO_OUT/"; end "failed: サーバーに無い" ;; "verify unknown") end "要確認 予約だけが残っている" ;; "verify ok") echo "avtr_new private" > "$K/sent"; end "ok avtr_new" ;;
esac; exit 1
S
chmod +x "$T/bin/"*
sum() { sha256sum < "$1" | cut -c1-64; }
q="$T/k/hitohako"; mkdir -p "$q/Hitohako26/Textures" "$q/Hitohako26/Kohako"; echo navi > "$q/Hitohako26/Kohako/KohakoNavi.fbx"; echo fbx > "$q/Hitohako26/Hitohako.fbx"; echo m > "$q/Hitohako26/Hitohako.fbx.meta"; echo png > "$q/Hitohako26/Textures/face.png"; echo guid > "$q/Hitohako26.meta"; echo thumb > "$q/thumb.png"; echo follow > "$q/follow.tsv"
new() { # $1=名前 $2=組み立ての段の振る舞い $3=送る段の振る舞い
  C="$T/$1"; A="$C/home"; O="$C/work/projects/vrchat_9-Migrated-Migrated"; S="$C/work/.ops/hitohako26"; E="$A/.vrchat-unity/editors/2022.3.22f1/Editor"; N="$O/Assets/Scenes/Hitohako26.unity"
  mkdir -p "$C/one" "$E" "$O/Assets/Scenes" "$O/Assets/KohakoNavi" "$O/Packages" "$O/ProjectSettings" "$O/Library" "$S/in"; printf '#!/bin/sh\n' > "$E/Unity"; chmod +x "$E/Unity"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo navi > "$O/Assets/Scenes/IchihakoKohako.unity"; echo k > "$O/Assets/KohakoNavi/k.fbx"; echo png > "$O/Assets/a b.png"; echo rsp > "$O/Assets/csc.rsp"; echo '{}' > "$O/Packages/manifest.json"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo big > "$O/Library/ArtifactDB"
  mkdir "$O/Assets/Hitohako"; echo fbx18 > "$O/Assets/Hitohako/Hitohako.fbx"; echo prefab18 > "$O/Assets/Hitohako/Hitohako.prefab"; echo guid18 > "$O/Assets/Hitohako.meta"; echo "scene18 avtr_18" > "$O/Assets/Scenes/Hitohako.unity"; echo guid18 > "$O/Assets/Scenes/Hitohako.unity.meta" # 前からある18版
  for v in 21 23; do mkdir "$O/Assets/Hitohako$v"; echo "fbx$v" > "$O/Assets/Hitohako$v/Hitohako.fbx"; echo "prefab$v" > "$O/Assets/Hitohako$v/Hitohako.prefab"; echo "guid$v" > "$O/Assets/Hitohako$v.meta"; echo "scene$v avtr_$v" > "$O/Assets/Scenes/Hitohako$v.unity"; echo "guid$v" > "$O/Assets/Scenes/Hitohako$v.unity.meta"; done # 前からある21版・23版
  cp -R "$T/k" "$C/k"; kit "$C/kit.tgz"; cp "$H/run.sh" "$H/HitohakoUpload.cs" "$C/one/"; echo "$1" > "$C/one/id"; use_kit "$C/kit.tgz"
  echo "$2" > "$C/build"; echo "${3:-ok}" > "$C/upload"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; was=$(plain)
}
kit() { tar -C "$C/k" -czf "$1" hitohako; }
use_kit() { echo "$(sum "$1") $(stat -c %s "$1")" > "$C/one/kit.txt"; }
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="$C/work" HITOHAKO_START="${START:-0}" HITOHAKO_TICK=0.2 HITOHAKO_QUIET="${QUIET:-2}" HITOHAKO_MAX_SECONDS=600 HITOHAKO_MIN_FREE="${FREE:-0}" FAKE="$C" DISPLAY= bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
put() { cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
ship() { put "$C/kit.tgz" kit.tgz; }
until_() { for _ in $(seq 250); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { [ "$(jq -r .state "$S/out/status.json" 2>/dev/null)" = "$1" ]; }
calls() { cut -d' ' -f1 "$C/calls" | tr '\n' ' '; }
plain() { (cd "$O" && find . -type f ! -path './Assets/Hitohako26/*' ! -name 'Hitohako26.*' ! -name added.asset ! -path './Library/*' -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp" "$O/Assets/KohakoNavi/k.fbx" "$O/Assets/Scenes/IchihakoKohako.unity" "$O/Assets/Hitohako/"* "$O/Assets/Scenes/Hitohako.unity" "$O/Assets/Hitohako21/"* "$O/Assets/Scenes/Hitohako21.unity" "$O/Assets/Hitohako23/"* "$O/Assets/Scenes/Hitohako23.unity" 2>/dev/null); } # 前からあったファイル（18版・21版・23版を含む）の中身と更新の時刻
res() { tar xOf "$(ls "$S/out"/*-"$1".tar)" --wildcards "*/$2"; }
done_n() { until_ "ls $S/out/*-$1.tar >/dev/null 2>&1" && until_ "state idle"; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; until_ 'pgrep -f "^/opt/unity/Editor/Unity" >/dev/null'; }
stop_pod() { kill -9 $pid; wait $pid 2>/dev/null; pkill -f "$T/bin/unity .*$C/"; }
off() { rm -rf "${C:?}/one"; until_ '! kill -0 $pid 2>/dev/null'; }
gone() { [ ! -e "$S" ] && ! grep -lsxzF "HITOHAKO_MARK=${C##*/}" /proc/[0-9]*/environ >/dev/null; }
clean() { [ ! -e "$O/Assets/Hitohako26" ] && [ ! -e "$O/Assets/Hitohako26.meta" ] && [ ! -e "$N" ] && [ ! -e "$N.meta" ] && no_tool && [ "$(plain)" = "$was" ]; } # 始める前と同じ
no_tool() { [ ! -e "$O/Assets/HitohakoUpload" ] && [ ! -e "$O/Assets/HitohakoUpload.meta" ] && [ ! -e "$O/Hitohako26Shots" ] && [ ! -e "$S/backup" ]; }

# ---- 2節: 組み立てて検査する
s_build() {
new build dirty; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo broken > "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式は使わない" 'until_ "grep -q 使いません $C/log" && sleep 0.5 && [ ! -s "$C/calls" ] && [ ! -e "$O/Assets/Hitohako26" ]'
ship; ok "正しい一式で、頼まなくても組み立ての段を1回だけ流す（画面なし・GPU あり）" 'done_n 1 && [ "$(cat "$C/calls")" = "build gpu" ] && grep -q -- --batchmode "$C/args.build"'
ok "道具と26版の一式（ちびコハコの組を含む）を置いてから、本人の設定で開く" 'for f in HitohakoUpload/Editor/HitohakoUpload.cs Hitohako26/Hitohako.fbx Hitohako26/Hitohako.fbx.meta Hitohako26/Textures/face.png Hitohako26/Kohako/KohakoNavi.fbx Hitohako26.meta; do grep -qx "Assets/$f" "$C/files.build" || return; done; grep -qx "HOME=$A" "$C/env.build"'
ok "追従の動きの試しの表は、一式の中の物" 't=$(sed -n "s/^HITOHAKO_FOLLOW=//p" "$C/env.build"); [ "$(cat "$t")" = follow ]'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、18版・21版・23版の物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1 build/restored.txt | LC_ALL=C sort | tr "\n" ,)" = "Assets/Hitohako/Hitohako.prefab,Assets/Hitohako21/Hitohako.prefab,Assets/Hitohako23/Hitohako.prefab,Assets/KohakoNavi/k.fbx,Assets/Scenes/Hitohako.unity,Assets/Scenes/Hitohako21.unity,Assets/Scenes/Hitohako23.unity,Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "ほかに増えた物は、消さずに知らせる" '[ -e "$O/Assets/added.asset" ] && [ "$(res 1 build/added.txt)" = Assets/added.asset ]'
ok "組み立てた物と場面は残り、道具・控え・絵の置き場は残らない" '[ -s "$N" ] && [ -e "$O/Assets/Hitohako26/Hitohako.prefab" ] && [ -e "$O/Assets/Hitohako26.meta" ] && no_tool'
ok "結果は1つにまとまり、絵が入る。ログにライセンスの値とメールが無い" '[ "$(jq -r ".results[0]" "$S/out/status.json")" = "$(basename "$S"/out/*-1.tar)" ] && [ "$(res 1 shots/a.png)" = png ] && res 1 build/editor.log | grep -q "import ok" && ! res 1 build/editor.log | grep -qE "XX-1234|someone@"'
plan '2 build'; ok "もう組み立ててあれば、作り直さない" 'done_n 2 && [ "$(calls)" = "build " ]'
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、済んだ依頼は流し直さない" 'until_ "[ \$(grep -c 流し終わりました $C/log) -ge 3 ]" && sleep 0.5 && [ "$(calls)" = "build " ]'
for p in '3 build; rm x' '2 build' '4 play' '5 upload build'; do plan "$p"; sleep 0.3; done; ok "決めた言葉でない依頼・前と同じ番号では何もしない" '[ "$(calls)" = "build " ]'
off; ok "外しても、組み立てた物は残る。ほかは残らない" 'gone && [ -s "$N" ] && [ -e "$O/Assets/Hitohako26/Hitohako.prefab" ] && [ "$(plain)" = "$was" ]'
}
s_buildbad() {
local m; for m in fail crash; do new "build$m" $m; ship; go; ok "組み立ての段が$m: 作った物を残さず、始める前に戻る" 'done_n 1 && [ "$(calls)" = "build " ] && clean'
echo ok > "$C/build"; plan '2 build'; ok "$m の後、もう一度頼めば最初から組み立てる" 'done_n 2 && [ "$(calls)" = "build build " ] && [ -s "$N" ]'; off; done
}
s_there() {
new there ok; mkdir "$O/Assets/Hitohako26"; echo mine > "$O/Assets/Hitohako26/Hitohako.fbx"; ship; go; ok "同じ場所に前から物があれば、触らずに止まる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/Hitohako26/Hitohako.fbx")" = mine ]'; off; ok "外しても、その物は残る" '[ "$(cat "$O/Assets/Hitohako26/Hitohako.fbx")" = mine ]'
new therescene ok; echo mine > "$N"; ship; go; ok "新しい場面と同じ名前の物が前からあっても、触らずに止まる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$N")" = mine ] && [ ! -e "$O/Assets/Hitohako26" ]'; off
new thereshots ok; mkdir "$O/Hitohako26Shots"; echo mine > "$O/Hitohako26Shots/a.png"; ship; go; ok "絵の置き場と同じ名前の物が前からあっても、触らずに止まる" 'done_n 1 && [ ! -s "$C/calls" ] && [ "$(cat "$O/Hitohako26Shots/a.png")" = mine ]'; off
}
s_full() {
local FREE=999999999999999; new full ok; ship; go; ok "空きが足りなければ始めない" 'done_n 1 && [ ! -s "$C/calls" ] && clean'; off
}
s_cut() {
new cut wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo ok > "$C/build"; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/HitohakoUpload" ] && [ "$(plain)" != "$was" ]'
go; ok "組み立ての途中で Pod が落ちたら、次に動いた時に元に戻してから、最初から組み立てる" 'done_n 1 && [ "$(calls)" = "build build " ] && [ "$(plain)" = "$was" ] && [ -s "$N" ] && no_tool'; off
}
s_running() {
new running wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; ok "組み立ての途中で外されたら、止めて元に戻す" 'off && gone && clean'
}
s_swap() {
new swap ok; ship; go; done_n 1; echo v2 > "$C/k/hitohako/Hitohako26/v2"; kit "$C/kit2.tgz"; use_kit "$C/kit2.tgz"; ok "決めた sha256 が変わったら、新しい一式を待つ" 'until_ "state kit" && [ "$(calls)" = "build " ]'
put "$C/kit2.tgz" kit.tgz; ok "手が入っていなければ、前の物を外して組み立て直す" 'until_ "[ \"\$(calls)\" = \"build build \" ]" && until_ "state idle" && [ -e "$O/Assets/Hitohako26/v2" ] && [ -s "$N" ]'; off
new swapmine ok; ship; go; done_n 1; echo mine > "$O/Assets/Hitohako26/Hitohako.prefab"; echo v2 > "$C/k/hitohako/Hitohako26/v2"; kit "$C/kit2.tgz"; use_kit "$C/kit2.tgz"; until_ 'state kit'; put "$C/kit2.tgz" kit.tgz
ok "本人が手を入れていたら、一式が替わっても外さない" 'until_ "grep -q 手が入っている $C/log" && until_ "state idle" && [ "$(calls)" = "build " ] && [ "$(cat "$O/Assets/Hitohako26/Hitohako.prefab")" = mine ]'; off
}
s_none() {
new none ok; rm "${C:?}/one/id"; go; ok "設定が無ければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ] && clean'
}
s_start() {
local START=6; new start ok; ship; go; ok "起動してすぐは、一式があっても流さない（本人の Hub が先）" 'until_ "state wait" && sleep 1.5 && [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = "build " ]'; off
}
s_late() {
new late ok; go; until_ 'state kit'; echo 1 > "$S/state/late/first"; ship; ok "3日を過ぎたら、一式と依頼があっても流さない" 'until_ "state rest" && plan "2 build" && sleep 0.8 && [ ! -s "$C/calls" ]' # 待つ代わりに、始めた時刻を昔にする
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、期限は延びない" 'until_ "[ \$(grep -c もう流しません $C/log) -ge 2 ]" && sleep 0.5 && state rest && [ ! -s "$C/calls" ]'; off; ok "期限の後も片付く" gone
}

# ---- 3節: 送る
s_early() {
new early fail; plan '1 upload'; ship; go; ok "検査の前に頼まれても、送らない" 'done_n 1 && [ ! -s "$C/calls" ] && grep -q "済んでいないので送りません" "$C/log"'
plan '2 build'; done_n 2; plan '3 upload'; ok "検査に通っていなければ、送らない" 'done_n 3 && [ "$(calls)" = "build " ] && clean'; off
}
s_upload() {
new upload ok; ship; go; done_n 1; made=$(cat "$O/Assets/Hitohako26/Hitohako.prefab"); plan '2 upload'; ok "頼むと、画面あり・本人の設定で1回だけ送る" 'done_n 2 && [ "$(tail -n1 "$C/calls")" = "upload gpu" ] && ! grep -q -- --batchmode "$C/args.upload" && grep -qx "HOME=$A" "$C/env.upload" && [ "$(res 2 upload/end)" = "ok avtr_new" ]'
ok "サムネイルは、一式の中の物" 't=$(sed -n "s/^HITOHAKO_THUMB=//p" "$C/env.upload"); [ "$(cat "$t")" = thumb ]'
ok "送った後も、前からあったファイルと検査した材質は同じ。場面に入った新しい ID は残る" '[ "$(plain)" = "$was" ] && [ "$(cat "$O/Assets/Hitohako26/Hitohako.prefab")" = "$made" ] && grep -q with-id "$N" && no_tool'
plan '3 upload'; ok "2回目は送らない" 'done_n 3 && [ "$(calls)" = "build upload " ] && grep -q "もう送りません" "$C/log"'
kill $pid; wait $pid 2>/dev/null; echo upload2 > "$C/one/id"; go; until_ "[ -d $S/state/upload2 ]"; until_ 'state idle'; plan '7 upload'; ok "番号を変えて始め直しても、送らない・組み立て直さない" 'done_n 7 && [ "$(calls)" = "build upload " ]'; off; ok "片付けた後も、場面に入った ID は残る" 'gone && grep -q with-id "$N"'
}
s_changed() {
new changed ok; ship; go; done_n 1; cp "$N" "$C/n"; echo x >> "$N"; plan '2 upload'; ok "検査の後に場面が変わっていたら、送らない" 'done_n 2 && [ "$(calls)" = "build " ]'
cp "$C/n" "$N"; echo x >> "$O/Assets/Hitohako26/Hitohako.prefab"; plan '3 upload'; ok "検査の後に材質や形が変わっていても、送らない" 'done_n 3 && [ "$(calls)" = "build " ]'
echo prefab > "$O/Assets/Hitohako26/Hitohako.prefab"; echo x > "$O/Assets/Hitohako26/new.mat"; plan '4 upload'; ok "検査の後に物が増えていても、送らない" 'done_n 4 && [ "$(calls)" = "build " ]'
rm "$O/Assets/Hitohako26/new.mat"; plan '5 upload'; ok "検査した時の中身と同じなら、送る" 'done_n 5 && [ "$(calls)" = "build upload " ]'; off
}
s_retry() {
new retry ok early; ship; go; done_n 1; cp "$N" "$C/n"; plan '2 upload'; ok "送る前に止まったら、書き換わった場面と材質を、検査した時の中身へ戻す" 'done_n 2 && cmp -s "$N" "$C/n" && [ "$(cat "$O/Assets/Hitohako26/Hitohako.prefab")" = prefab ]'
echo ok > "$C/upload"; plan '3 upload'; ok "その後、頼み直せば送れる" 'done_n 3 && [ "$(calls)" = "build upload upload " ] && grep -q with-id "$N"'; off
}
s_retrynew() { # 番号を変えて始め直すと、残っている同じ依頼がもう一度流れる
new retrynew ok early; ship; go; done_n 1; plan '2 upload'; done_n 2; echo ok > "$C/upload"; echo retry2 > "$C/one/id"; ok "番号を変えて始め直しても、送るのは1回だけ" 'until_ "[ -e $S/mark/sent ]" && until_ "state idle" && sleep 0.5 && [ "$(calls)" = "build upload upload " ] && [ "$(grep -c with-id "$N")" = 1 ]'; off
}
s_lost() {
new lost ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; ok "送る途中で切れたら、場面に入った予約の ID を消さない" 'grep -q reserved "$N"'; echo unknown > "$C/verify"; plan '3 upload'; ok "その次は、サーバーを読むだけ。分からなければ印を残す" 'done_n 3 && [ "$(calls)" = "build upload verify " ] && [ -e "$S/mark/sending" ]'
echo absent > "$C/verify"; plan '4 upload'; done_n 4; ok "無いと分かったら、場面を検査した時の中身へ戻す" '[ ! -e "$S/mark/sending" ] && ! grep -q reserved "$N"'; echo ok > "$C/upload"; plan '5 upload'; ok "無いと分かった後だけ、頼み直せば送れる" 'done_n 5 && [ "$(calls)" = "build upload verify verify upload " ]'; off
}
s_lostpod() {
new lostpod ok wait; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; stop_pod; go; ok "窓を待つ間に Pod が落ちたら、次はサーバーを読むだけで、送らない" 'done_n 2 && [ "$(calls)" = "build upload verify " ] && [ -e "$S/mark/sent" ]'; off
}
s_lostoff() {
new lostoff ok cut; ship; go; done_n 1; plan '2 upload'; done_n 2; off; ok "成否が分からないまま外されたら、印と控えだけは残す" '[ -e "$S/mark/sending" ] && [ "$(ls "$S")" = mark ] && [ -s "$N" ]'
}
s_waiting() {
new waiting ok wait; ship; go; done_n 1; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
mv "$C/one" "$C/away"; sleep 1.5; ok "窓を待つ間に外されても、終わるまで閉じない" 'kill -0 $pid && [ ! -e "$S/mark/sent" ]'; touch "$C/go.upload"; ok "終わってから片付ける" 'until_ "! kill -0 $pid 2>/dev/null" && gone && [ "$(calls)" = "build upload " ]'
}

# ---- 本人が先（本人の Unity 役が、ほかの場面からも見えるので、1つずつ流す）
s_owner() {
new owner ok; open_owner; ship; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && done_n 1 && [ "$(calls)" = "build " ]'
open_owner; until_ 'state yield'; plan '2 upload'; ok "本人の Unity が開いている間は、頼まれても送らない" 'sleep 1; [ "$(calls)" = "build " ]'; kill $owner; ok "閉じたら送る" 'done_n 2 && [ "$(calls)" = "build upload " ]'
open_owner; until_ 'state yield'; off; ok "外す時、本人の Unity は動いたまま" 'gone && kill -0 $owner'; kill $owner
}
s_cutowner() {
new cutowner wait; ship; go; until_ '[ -e "$C/waiting.build" ]'; stop_pod; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "途中で切れた後に本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/HitohakoUpload" ] && [ -e "$S/backup.kept/Assets/a b.png" ] && [ "$(calls)" = "build " ]'; kill $owner; off
}

par=(s_build s_buildbad s_there s_full s_cut s_running s_swap s_none s_start s_late s_early s_upload s_changed s_retry s_retrynew s_lost s_lostpod s_lostoff s_waiting); seq=(s_owner s_cutowner)
[ ${#want[@]} = 0 ] || { par=(); seq=("${want[@]}"); } # 名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do $f > "$T/$f.out" 2>&1 & done; wait
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
