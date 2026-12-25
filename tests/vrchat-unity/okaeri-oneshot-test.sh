#!/bin/bash
# oneshot/run.sh の試験（BOXP-1409）。期待値は vault の okaeri-room-upload-spec.md の表と例から決めた。公式 CLI・取得・画面は偽物に置き換える。
# 本番と同じイメージの中で流す（リポジトリを /r に置いて bash /r/tests/vrchat-unity/okaeri-oneshot-test.sh）。
set -u
H="${OKAERI_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/oneshot" && pwd)}"; T=$(mktemp -d); trap 'pkill -f "$T/" 2>/dev/null; rm -rf "$T"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && tail -n 4 "$C/log" | sed "s/^/       /"; touch "$T/failed"; fi; }
. "$H/run.sh"
while read -r sent sending result want; do ok "表 送信済み=$sent 送信中=$sending 結果=$result → $want" '[ "$(next_action '"$sent $sending $result"')" = '"$want"' ]'; done <<'L'
yes yes yes done
yes yes no done
yes no yes done
yes no no done
no yes yes wait
no no yes wait
no yes no verify
no no no upload
L
mkdir "$T/bin"; printf '#!/bin/bash\nexit 1\n' > "$T/bin/xterm"; cp "$T/bin/xterm" "$T/bin/xdotool"
printf '#!/bin/bash\nexec "$@"\n' > "$T/bin/vrchat-unity-vgl"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。GUI の振る舞いは $FAKE/gui の1語で決める
m=$(grep -oE 'OkaeriUpload\.[A-Z][a-z]+|KohakoSetup.Run|importPackage' <<< "$*" | head -n1); echo "$m" >> "$CALLS"
case "$m" in
  KohakoSetup.Run) echo '設定が済んだ 色=Linear 対象=StandaloneWindows64' > "$KOHAKO_OUT/setup.txt" ;;
  importPackage) mkdir -p "$3/Assets/KohakoRoom/Editor" "$3/Assets/KohakoRoom/Model"; touch "$3/Assets/KohakoRoom/Editor/KohakoRoomSetup.cs" "$3/Assets/KohakoRoom/Model/Kohako.fbx" ;;
  OkaeriUpload.Room) echo ok > "$OKAERI_OUT/room.end" ;;
  OkaeriUpload.Upload) case "$(cat "$FAKE/gui")" in
      send) echo 送信を始めました >> "$OKAERI_OUT/ui.txt"; echo wrld_x > "$OKAERI_STATE/sending"; echo "wrld_x private" > "$OKAERI_STATE/sent"; echo "ok wrld_x" > "$OKAERI_OUT/gui.end" ;;
      decline) echo "failed: 送信の前に止まった" > "$OKAERI_OUT/gui.end" ;;
      crash) echo wrld_x > "$OKAERI_STATE/sending" ;;
      hold) exec -a "/x/Editor/Unity -projectPath $3" sleep 300 ;; esac ;;
  OkaeriUpload.Verify) case "$(cat "$FAKE/gui")" in
      absent) mv "$OKAERI_STATE/sending" "$OKAERI_OUT/sending.absent"; echo "failed: サーバーに無い" > "$OKAERI_OUT/gui.end" ;;
      *) echo "wrld_x private" > "$OKAERI_STATE/sent"; echo "ok wrld_x" > "$OKAERI_OUT/gui.end" ;; esac ;;
esac
S
cat > "$T/bin/curl" <<'S'
#!/bin/bash
echo x > "${@: -2:1}"
S
printf '#!/bin/bash\nexit 0\n' > "$T/bin/unzip"; chmod +x "$T/bin/"*
real=$(command -v sha256sum) # 部品と部屋の照合（-c）は偽の中身なので通す。一式の照合は本物
printf '#!/bin/bash\n[ "$1" = -c ] && [ -z "${BADSUM:-}" ] && exit 0\nexec %s "$@"\n' "$real" > "$T/bin/sha256sum"; chmod +x "$T/bin/sha256sum"
mkdir -p "$T/k/okaeri/base/Packages" "$T/k/okaeri/base/ProjectSettings"; touch "$T/k/okaeri/"{KohakoRoom.unitypackage,KohakoSetup.cs,okaeri-thumbnail.png,tgz.sha256}; tar -C "$T/k" -czf "$T/kit.tgz" okaeri
sum=$("$real" < "$T/kit.tgz" | cut -c1-64)
new() { # $1=名前 $2=GUI の振る舞い
  C="$T/$1"; mkdir -p "$C/one" "$C/home" "$C/work/projects/vrchat_9-Migrated-Migrated/Assets/Scenes" "$C/work/projects/avatar"; cp "$H/run.sh" "$H/OkaeriUpload.cs" "$C/one/"; echo a1 > "$C/one/id"; echo "$2" > "$C/gui"; : > "$C/calls"
  echo "  blueprintId: avtr_6b1ce8f3-0000-0000-0000-000000000000" > "$C/work/projects/vrchat_9-Migrated-Migrated/Assets/Scenes/SampleScene.unity"; S="$C/work/.ops/okaeri-upload"; I="$S/okaeri-20261224-1"; mkdir -p "$I"
}
go() { env PATH="$T/bin:$PATH" HOME="$C/home" VRCHAT_UNITY_WORK="$C/work" CALLS="$C/calls" FAKE="$C" OKAERI_TICK=0.1 OKAERI_MIN_FREE=0 OKAERI_KIT_SHA="$sum" DISPLAY= bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
until_() { for _ in $(seq 150); do eval "$1" && return 0; sleep 0.1; done; return 1; }
off() { rm -f "$C/one/"*; until_ '! kill -0 $pid 2>/dev/null'; } # 撤去
n() { grep -c "$1" "$C/calls"; }


# 場面どうしは別の場所を使うので並べて流す
( new normal send; go
ok "一式が届くまで待つ" 'until_ "grep -q 一式が届くのを待っています $C/log" && [ "$(n Setup)" = 0 ]'
echo broken > "$I/kohako-1409-okaeri.tgz"; ok "中身の違う一式は使わない" 'until_ "grep -q 中身が違う $C/log" && [ "$(n Setup)" = 0 ]'
cp "$T/kit.tgz" "$I/new" && mv "$I/new" "$I/kohako-1409-okaeri.tgz"
ok "送信まで進む" 'until_ "[ -f $S/sent ]" && until_ "grep -q もう送りません $C/log"'
ok "順番は 設定→取り込み→組み立て→送信" '[ "$(tr "\n" " " < "$C/calls")" = "KohakoSetup.Run importPackage OkaeriUpload.Room OkaeriUpload.Upload " ]'
ok "道具と写しを残さない・ほかのプロジェクトは触らない" '[ ! -e "$C/work/projects/okaeri-room/Assets/OkaeriUpload" ] && [ ! -e "$S/kit" ] && [ ! -e "$I/kohako-1409-okaeri.tgz" ] && [ -d "$C/work/projects/avatar" ]'
echo a2 > "$C/one/id"; ok "済んだ後は新しい id でも送らない" 'until_ "grep -q \"\[a2\].*もう送りません\" $C/log" && [ "$(n Upload.Upload)" = 1 ]'
ok "撤去で自分から終わる" 'off'
) > "$T/1.out" 2>&1 &

( new decline decline; cp "$T/kit.tgz" "$I/kohako-1409-okaeri.tgz"; go
ok "窓でやめたら待つ・勝手に出し直さない" 'until_ "grep -q 新しい依頼か撤去 $C/log" && sleep 1 && [ "$(n Upload.Upload)" = 1 ] && [ ! -e "$S/sending" ]'
kill $pid; sleep 0.3; go; sleep 1; ok "Pod が作り直されても同じ id では出し直さない" '[ "$(n Upload.Upload)" = 1 ]'
echo send > "$C/gui"; echo a2 > "$C/one/id"; ok "新しい id で1回だけやり直す。用意は使い回す" 'until_ "[ -f $S/sent ]" && [ "$(n Upload.Upload)" = 2 ] && [ "$(n KohakoSetup)" = 1 ]'; off
) > "$T/2.out" 2>&1 &

( new crash crash; cp "$T/kit.tgz" "$I/kohako-1409-okaeri.tgz"; go
ok "送信中に落ちたら結果を残して待つ" 'until_ "grep -q 新しい依頼か撤去 $C/log" && [ -e "$S/sending" ]'
echo absent > "$C/gui"; echo a2 > "$C/one/id"; ok "次は読むだけ。無ければ印を外して待つ" 'until_ "[ -f $S/a2/result ]" && [ "$(n Upload.Upload)" = 1 ] && [ "$(n Verify)" = 1 ] && [ ! -e "$S/sending" ] && sleep 0.5 && [ "$(n Upload.Upload)" = 1 ]'; off
) > "$T/3.out" 2>&1 &

( new found found; mkdir -p "$S"; echo wrld_x > "$S/sending"; go
ok "結果の前に Pod が落ちた: 読むだけで送信済みになる" 'until_ "[ -f $S/sent ]" && [ "$(n Upload.Upload)" = 0 ] && [ "$(n Verify)" = 1 ]'; off
) > "$T/4.out" 2>&1 &

( new other send; cp "$T/kit.tgz" "$I/kohako-1409-okaeri.tgz"; mkdir -p "$C/work/projects/okaeri-room"; echo x > "$C/work/projects/okaeri-room/y"; go
ok "同じ場所の別の物は消さない" 'until_ "grep -q 別の物がある $C/log" && [ -f "$C/work/projects/okaeri-room/y" ] && [ "$(n Upload.Upload)" = 0 ]'; off
) > "$T/8.out" 2>&1 &

( new hasid send; mkdir -p "$C/work/projects/okaeri-room/Assets/KohakoRoom"; touch "$C/work/projects/okaeri-room/.okaeri-done"; echo "  blueprintId: wrld_1" > "$C/work/projects/okaeri-room/Assets/KohakoRoom/KohakoRoom.unity"; go
ok "本人が先に送っていた部屋は組み直さず、送らない" 'until_ "grep -q 既存のワールド $C/log" && [ "$(n Room)$(n Upload.Upload)" = 00 ] && [ -f "$C/work/projects/okaeri-room/Assets/KohakoRoom/KohakoRoom.unity" ]'; off
) > "$T/6.out" 2>&1 &

( new switch send; go; until_ "grep -q 一式が届くのを待っています $C/log"; echo a2 > "$C/one/id"
ok "待つ間に id が変わったら、新しい中身で待ち直す" 'until_ "grep -q \"\[a2\].*一式が届くのを待っています\" $C/log" && [ ! -s "$C/calls" ]'
mkdir -p "$S/kit/okaeri"; tar xzf "$T/kit.tgz" -C "$S/kit"; touch "$S/kit/okaeri/.ok"; echo a3 > "$C/one/id"
ok "受取済みなら、もう一度待たずに進む" 'until_ "[ -f $S/sent ]" && ! grep -q "\[a3\].*一式が届くのを" "$C/log"'; off
) > "$T/9.out" 2>&1 &

( new none send; rm "$C/one/id"; go; ok "id が無ければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ]'
) > "$T/7.out" 2>&1 &

wait # 次の場面は Editor の役のプロセスを残すので、ほかが終わってから
( new hold hold; cp "$T/kit.tgz" "$I/kohako-1409-okaeri.tgz"; go
ok "OK を待つ間は待ち続ける" 'until_ "grep -q Upload $C/calls" && sleep 1 && kill -0 $pid && [ ! -e "$S/a1/result" ]'
ok "待つ間に撤去されたら Editor を閉じて終わる" 'off && ! pgrep -f "Editor/Unity.*okaeri-room" >/dev/null && [ ! -e "$S/sent" ]'
) > "$T/5.out" 2>&1
for f in "$T"/*.out; do cat "$f"; done; [ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
