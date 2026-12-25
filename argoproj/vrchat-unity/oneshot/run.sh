#!/bin/bash
# BOXP-1409 CD-11（本人の承認は追加の1回だけ）: 「おかえりの一室」1件を、本人のログインのまま新規・非公開で送る一回限りの処理。
# 仕様: Obsidian vault Projects/kohako-vrchat-companion/okaeri-room-upload-spec.md。送信を確かめたら oneshot/ ごと外す。
# - ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
# - 一式（公開しない素材）は、一時 Job kit-drop（drop/）がクラスタの中だけで $INBOX に置く。sha256 が違う物は使わない。
# - ログイン・権利の確認の窓・公開設定には触らない。認証情報は読まない。標準出力（Loki）には決めた行だけを出す。
# - Unity は公式 CLI（unity open / run）だけで動かす（BOXP-865 CD-04）。
set -uo pipefail

next_action() { # $1=送信済みの印 $2=送信中の印 $3=この id の結果（それぞれ yes/no）→ done | wait | verify | upload
  if [ "$1" = yes ]; then echo done
  elif [ "$3" = yes ]; then echo wait
  elif [ "$2" = yes ]; then echo verify
  else echo upload; fi
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

ONE="$(cd "$(dirname "$0")" && pwd)"
W="${VRCHAT_UNITY_WORK:-/work}"; P="$W/projects/okaeri-room"; S="$W/.ops/okaeri-upload"; TICK="${OKAERI_TICK:-5}"
KIT_SHA="${OKAERI_KIT_SHA:-0c5a6817b76c396ad87e6aa878c5e818bffaf7405128f28961e273c74092746e}"
PKG_SHA=7cd8a30f793ff048e844ca3645dcf874baf1655236ff69c23a2540ba45b249fc
KIT=kohako-1409-okaeri.tgz; INBOX="$S/okaeri-20261224-1" # drop/job.yaml の subPath と同じ（最初の id が作ったフォルダー）
AVATAR_SCENE="$W/projects/vrchat_9-Migrated-Migrated/Assets/Scenes/SampleScene.unity"
LINK="$HOME/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"; TG=/opt/unity/Editor/Data/Resources/PackageManager/Editor
read_id() { tr -d '[:space:]' < "$ONE/id" 2>/dev/null; }
ID="$(read_id)"
[[ "$ID" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || { echo "okaeri: no request"; exit 0; }
O="$S/$ID"; mkdir -p "$O" || exit 0
say() { echo "okaeri[$ID]: $*"; echo "$(date +%H:%M) $*" >> "$S/progress.txt"; }
has() { if [ -e "$1" ]; then echo yes; else echo no; fi; }
wanted() { [ "$(read_id)" = "$ID" ]; } # 撤去されておらず、id も同じか
editors() { pgrep -f "/Editor/Unity .*$1" || true; }
stop_editor() { # この部屋のプロジェクトを開いている Editor だけを閉じる
  local i p; p=$(editors "$P"); [ -n "$p" ] || return 0
  kill $p 2>/dev/null; for ((i = 0; i < 30; i++)); do [ -z "$(editors "$P")" ] && return 0; sleep 1; done
  kill -9 $(editors "$P") 2>/dev/null; sleep 1
}
tidy() { rm -rf "$P/Assets/OkaeriUpload" "$P/Assets/OkaeriUpload.meta"; } # 本人のプロジェクトに送信の道具を残さない
leave() { # 撤去された・id が変わった: 送信中でなければ片付けて、終わるか新しい中身で始め直す
  [ $ours = yes ] && stop_editor # 本人が開いた Editor は閉じない
  tidy
  if [ -f "$ONE/run.sh" ] && [ -n "$(read_id)" ]; then say "新しい依頼でやり直します"; exec /bin/bash "$ONE/run.sh"; fi
  rm -rf "$S/kit"; say "一回限りの処理が外されたので終わります"; pkill -f 'okaeri-upload/progress.txt' 2>/dev/null; exit 0
}
result() { echo "$1" > "$O/result"; say "結果: $1"; }
fail() { result "failed: $*"; return 1; }
pause() { sleep "$TICK"; wanted || leave; }

get_kit() { # 決めた sha256 の一式が $INBOX に届くのを待ち、$S/kit に開く
  local f="$INBOX/$KIT" shown=no seen="" now
  [ -f "$P/.okaeri-done" ] || [ -f "$S/kit/okaeri/.ok" ] && return 0
  while :; do
    now=$(stat -c '%i %s %Y' "$f" 2>/dev/null)
    if [ -n "$now" ] && [ "$now" != "$seen" ]; then
      seen=$now; rm -rf "$S/kit"; mkdir -p "$S/kit"
      cp "$f" "$S/kit/$KIT" || { fail "一式を写せない"; return 1; } # 自分の写しを照合して、その写しを開く
      [ "$(sha256sum < "$S/kit/$KIT" | cut -c1-64)" = "$KIT_SHA" ] || { say "届いた一式の中身が違うので使いません"; continue; }
      tar xzf "$S/kit/$KIT" -C "$S/kit" --no-same-owner || { fail "一式を開けない"; return 1; }
      echo "$PKG_SHA  $S/kit/okaeri/KohakoRoom.unitypackage" | sha256sum -c --quiet >/dev/null 2>&1 || { fail "部屋の一式が検証済みの物と違う"; return 1; }
      touch "$S/kit/okaeri/.ok"; rm -f "$f" "$S/kit/$KIT"; say "一式を受け取りました。部屋を用意します（20〜40分）"; return 0
    fi
    if [ $shown = no ]; then
      shown=yes; say "一式が届くのを待っています（担当がクラスタの中で置きます。ご本人の操作はいりません）"
    fi
    pause
  done
}
prepare() { # 新しいワールド用プロジェクト。sha256 の決まった公式の部品だけを入れる
  local H="$S/kit/okaeri" L="$O" n f V=https://github.com/vrchat/packages/releases/download/3.10.7
  [ -f "$P/.okaeri-done" ] && return 0
  [ "$(df -B1 --output=avail "$W" | tail -n1)" -gt "${OKAERI_MIN_FREE:-12884901888}" ] || { fail "空き容量が 12GB より少ない"; return 1; }
  if [ -e "$P" ]; then [ -f "$P/.okaeri-kit" ] || { fail "同じ場所に別の物がある"; return 1; }; rm -rf "$P"; fi
  mkdir -p "$P/Files/tgz" "$P/Assets/KohakoSetup/Editor" && touch "$P/.okaeri-kit" && cp -r "$H/base/Packages" "$H/base/ProjectSettings" "$P/" || { fail "プロジェクトを置けない"; return 1; }
  get() { curl -fsSL --retry 2 -m 600 -o "$2" "$1" || { fail "受け取れない: ${1##*/}"; return 1; }; }
  while read -r n url sum; do
    get "$url" "$P/Files/$n.zip" || return 1
    echo "$sum  $P/Files/$n.zip" | sha256sum -c --quiet >/dev/null 2>&1 || { fail "中身が違う: $n"; return 1; }
    mkdir "$P/Packages/$n" && unzip -q "$P/Files/$n.zip" -d "$P/Packages/$n" || { fail "開けない: $n"; return 1; }
    rm "$P/Files/$n.zip"
  done <<L
com.vrchat.base $V/com.vrchat.base-3.10.7.zip da629dd08857007ad8f1dcb26938a17a9d673a74b6a3f664f384f3e17f352171
com.vrchat.worlds $V/com.vrchat.worlds-3.10.7.zip be95c256bd98693cd64e3d5735dbe528f82cdd7f25308e07199350c788417aff
jp.lilxyzw.liltoon https://github.com/lilxyzw/lilToon/releases/download/2.3.2/jp.lilxyzw.liltoon-2.3.2.zip ecb8fe038f05b73217513d9160f410479b7722426f653e983f630169b1c54474
L
  while read -r _ f; do
    if [ -f "$TG/$f" ]; then cp "$TG/$f" "$P/Files/tgz/"; else n=${f%-*}; get "https://download.packages.unity.com/$n/-/$f" "$P/Files/tgz/$f" || return 1; fi
  done < "$H/tgz.sha256"
  (cd "$P/Files/tgz" && sha256sum -c --quiet "$H/tgz.sha256") >/dev/null 2>&1 || { fail "Unity の部品の中身が違う"; return 1; }
  [ -x "$LINK" ] || { mkdir -p "$HOME/.vrchat-unity/editors"; ln -sfn /opt/unity "$HOME/.vrchat-unity/editors/2022.3.22f1"; }
  say "公式の部品がそろいました。Unity の設定をしています"
  cp "$H/KohakoSetup.cs" "$P/Assets/KohakoSetup/Editor/"; : > "$L/setup.txt"
  KOHAKO_OUT="$L" timeout 2700 unity --non-interactive open "$P" --editor-path "$LINK" --build-target StandaloneWindows64 --wait --batchmode \
    --args "-logFile $L/setup.log -executeMethod Kohako.Verify.KohakoSetup.Run" > "$L/setup.cli" 2>&1 || { fail "Unity の設定の段"; return 1; }
  grep -q '設定が済んだ.*対象=StandaloneWindows64' "$L/setup.txt" || { fail "Unity の設定が終わらない"; return 1; }
  rm -rf "$P/Assets/KohakoSetup" "$P/Assets/KohakoSetup.meta"
  wanted || leave
  say "部屋の一式を入れています"
  timeout 2000 unity --non-interactive run "$P" --editor-path "$LINK" --log-file "$L/import.log" --no-tail --timeout 1800 -- \
    -buildTarget Win64 -importPackage "$H/KohakoRoom.unitypackage" > "$L/import.cli" 2>&1 || { fail "一式を入れる段"; return 1; }
  [ -f "$P/Assets/KohakoRoom/Editor/KohakoRoomSetup.cs" ] && [ -f "$P/Assets/KohakoRoom/Model/Kohako.fbx" ] || { fail "一式が入っていない"; return 1; }
  cp "$H/okaeri-thumbnail.png" "$P/okaeri-thumbnail.png" && touch "$P/.okaeri-done"
}
tool() { mkdir -p "$P/Assets/OkaeriUpload/Editor" && cp "$ONE/OkaeriUpload.cs" "$P/Assets/OkaeriUpload/Editor/"; }
relay() { # Editor の中の道具が書いた行（決めた文だけ）を、まだ出していない分だけ出す
  local n; [ -f "$O/ui.txt" ] || return 0; n=$(wc -l < "$O/ui.txt")
  [ "$n" -gt "$shown_lines" ] && { sed -n "$((shown_lines + 1)),${n}p" "$O/ui.txt" | while IFS= read -r l; do say "$l"; done; shown_lines=$n; }
}
room() { # 本人と同じメニューで組み立てる（画面なし）
  [ -f "$S/room-ok" ] && return 0
  grep -qs 'blueprintId: wrld_' "$P/Assets/KohakoRoom/KohakoRoom.unity" && { fail "部屋のシーンに既存のワールド ID がある"; return 1; } # 組み直して消さない
  tool || { fail "道具を置けない"; return 1; }
  say "部屋を組み立てています"
  OKAERI_OUT="$O" timeout 2400 unity --non-interactive open "$P" --editor-path "$LINK" --build-target StandaloneWindows64 --wait --batchmode \
    --args "-logFile $O/room.log -executeMethod OkaeriUpload.Room" > "$O/room.cli" 2>&1
  relay
  [ "$(cat "$O/room.end" 2>/dev/null)" = ok ] || { fail "部屋の組み立て"; return 1; }
  touch "$S/room-ok"
}
gui() { # $1=Upload | Verify。画面に Unity を開き、道具の結果 gui.end を待つ
  local pid t avatar titles last="" gone=0
  tool || { fail "道具を置けない"; return 1; }
  avatar=$(grep -ohE 'avtr_6b1ce8f3-[0-9a-f-]{27}' "$AVATAR_SCENE" 2>/dev/null | sort -u); [ "$(wc -w <<< "$avatar")" = 1 ] || { fail "本人のアバターの ID が1つに決まらない"; return 1; }
  rm -f "$O/gui.end"
  OKAERI_OUT="$O" OKAERI_STATE="$S" OKAERI_AVATAR="$avatar" OKAERI_THUMB="$P/okaeri-thumbnail.png" \
    vrchat-unity-vgl unity --non-interactive open "$P" --editor-path "$LINK" --build-target StandaloneWindows64 --wait \
    --args "-logFile $O/gui.log -executeMethod OkaeriUpload.$1" > "$O/gui.cli" 2>&1 &
  pid=$!; t=$SECONDS
  while [ ! -f "$O/gui.end" ]; do
    relay
    if kill -0 "$pid" 2>/dev/null || [ -n "$(editors "$P")" ]; then gone=0; else gone=$((gone + 1)); fi
    [ $gone -ge 3 ] && break
    # 窓の題だけを記録する（中身は見ない）。知らない確認の窓で止まった時に分かるように
    titles=$(xdotool search --onlyvisible --class '^Unity$' getwindowname %@ 2>/dev/null | cut -c1-80 | sort -u | tr '\n' '|'); [ "$titles" != "$last" ] && { last=$titles; echo "okaeri[$ID]: 窓 $titles"; }
    sleep "$TICK"
    wanted || [ -f "$S/sending" ] || leave # 送信中は、終わるまで閉じない
  done
  wait_end=0; while [ -n "$(editors "$P")" ] && [ $wait_end -lt 60 ]; do sleep 1; wait_end=$((wait_end + 1)); done
  stop_editor; relay
  if [ -f "$O/gui.end" ]; then result "$(head -n1 "$O/gui.end")"; else fail "Unity が途中で終わった（$((SECONDS - t))秒）"; fi
}

shown_lines=0; ours=no
command -v xterm >/dev/null && [ -n "${DISPLAY:-}" ] && ! pgrep -f 'okaeri-upload/progress.txt' >/dev/null && {
  touch "$S/progress.txt"; (for _ in 1 2 3 4 5 6; do xterm -fa 'Noto Sans Mono CJK JP' -fs 11 -geometry 84x9-10-10 -title "おかえりの一室" -e tail -n 7 -F "$S/progress.txt" && break; sleep 5; done) >/dev/null 2>&1 &
}
told=no
while :; do
  a=$(next_action "$(has "$S/sent")" "$(has "$S/sending")" "$(has "$O/result")")
  case "$a" in
    done) [ $told = yes ] || { told=yes; tidy; rm -rf "$S/kit"; say "送信は済んでいます。もう送りません: $(head -n1 "$S/sent")"; }; pause ;;
    wait) [ $told = yes ] || { told=yes; say "この依頼は終わっています（$(head -n1 "$O/result")）。新しい依頼か撤去を待ちます"; }; pause ;;
    *)
      if [ -n "$(editors '')" ]; then [ $told = yes ] || { told=yes; say "ほかの Unity が開いているので、閉じるのを待ちます"; }; pause; continue; fi
      told=no; ours=yes
      if [ "$a" = verify ]; then say "前の送信が途中で切れたので、サーバーを読むだけにします（送りません）"; gui Verify
      else get_kit && prepare && { wanted || leave; } && room && { wanted || leave; } && gui Upload; fi; ours=no ;;
  esac
done
