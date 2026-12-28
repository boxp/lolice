#!/bin/bash
# BOXP-1397（本人の承認 CD-12）: 「ひとはこ」第26版の複製を、本人の編集用プロジェクトで組み立てて検査し、顔の追従と肩のちびコハコを付けて、新しい別のアバターとして非公開で1体だけ送る、一回限りの処理。
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md（26版で違う所は10節）。使い終わったら hitohako/ ごと外す。作りは23版の時（#2234）と同じ。
# - 段は build（組み立てて検査する）・upload（送る）・verify（サーバーを読むだけ）。どれも本物のプロジェクトを開くので、本人の Unity が開いていない時だけ始める。
# - 始める前に控えを取り、終わったら、前からあったファイルを控えと同じにする。増えてよいのは Assets/Hitohako26 と新しい場面だけ。18版の Assets/Hitohako・21版の Assets/Hitohako21・23版の Assets/Hitohako23、その場面も「前からあったファイル」に入る。
#   送る段では、その2つも検査した時の中身へ戻す（送信の印がある時の場面は、新しい ID が入るので除く）。
# - 送信は1回だけ。「送信中」の印（mark/sending）が残っていたら、次からはサーバーを読むだけで送らない。
# - ログイン・権利の確認の窓には触らない。認証情報は読まない。
# - 一式（公開しない素材）は、一時 Job hitohako-relay が $S/in に置く。kit.txt の sha256 と違う物は使わない。
# - ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
# - 標準出力（Loki）には決めた行と、送る道具が書いた行だけを出す。Unity は公式 CLI だけで動かす（BOXP-865 CD-04）。
# - 消す行の変数は、空なら止まる形（${名前:?}）で書く。
set -uo pipefail

next_action() { # 設定が残っている 期限内 本人のUnityが開いている 一式がある 依頼が残っている（yes/no）→ 次にすること
  if [ "$1" != yes ]; then echo leave
  elif [ "$2" != yes ]; then echo rest
  elif [ "$3" = yes ]; then echo yield
  elif [ "$4" != yes ]; then echo kit
  elif [ "$5" = yes ]; then echo run
  else echo idle; fi
}
upload_action() { # 送信済みの印 送信中の印（yes/no）→ 次にすること
  if [ "$1" = yes ]; then echo "done"; elif [ "$2" = yes ]; then echo verify; else echo upload; fi
}
good_plan() { [[ "$1" =~ ^[0-9]{1,3}(\ (build|upload))?$ ]]; } # 依頼に使える言葉（relay.py と同じ）
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

ONE="$(cd "$(dirname "$0")" && pwd)"; W="${VRCHAT_UNITY_WORK:-/work}"
SRC="$W/projects/vrchat_9-Migrated-Migrated"; AVATAR=Assets/Hitohako26; NEW_SCENE=Assets/Scenes/Hitohako26.unity; SHOTS="$SRC/Hitohako26Shots"
TOOL="$SRC/Assets/HitohakoUpload"; EDITOR_BIN="$HOME/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
S="$W/.ops/hitohako26"; K="$S/mark"; B="$S/backup" # 印（mark）は、番号（id）が変わっても残す
TICK="${HITOHAKO_TICK:-5}"; QUIET="${HITOHAKO_QUIET:-120}"; MAX="${HITOHAKO_MAX_SECONDS:-259200}"
asked() { cat "$ONE/id" "$ONE/kit.txt" 2>/dev/null; }
ASKED="$(asked)"; ID="$(tr -d '[:space:]' 2>/dev/null < "$ONE/id")"; SHA="$(cut -d' ' -f1 "$ONE/kit.txt" 2>/dev/null)"
[[ "$ID" =~ ^[A-Za-z0-9._-]{1,64}$ && "$SHA" =~ ^[0-9a-f]{64}$ ]] || { echo "hitohako: no request"; exit 0; }
TAG="${SHA:0:8}"; ST="$S/state/$ID"; MARK="HITOHAKO_MARK=$ID"; STATE=; PLAN=; REAL=unknown; seen=; O=
mkdir -p "$S/in" "$S/out" "$ST" "$K" || exit 0
[ -f "$ST/first" ] || date +%s > "$ST/first"

say() { echo "hitohako[$ID]: $*"; echo "$(date +%H:%M) $*" >> "$S/progress.txt"; }
yn() { if "$@"; then echo yes; else echo no; fi; }
sha() { sha256sum 2>/dev/null < "$1" | cut -c1-64; }
state() { # $1=いまの状態 $2=知らせる文。変わった時だけ、知らせて status.json に書く
  local done=(); [ "$STATE" = "$1" ] && return 0; STATE=$1; say "$2"
  shopt -s nullglob; done=("$S"/out/*.tar); shopt -u nullglob
  jq -n --arg state "$1" --arg detail "$2" --arg request "$PLAN" --arg at "$(date -u +%FT%TZ)" --arg id "$ID" --arg kit "$TAG" --arg original "$REAL" \
    --arg built "$(yn test -f "$K/built")" --arg sent "$(yn test -f "$K/sent")" '$ARGS.named + {results: $ARGS.positional}' \
    --args "${done[@]##*/}" > "$S/out/.status" && mv -f "$S/out/.status" "$S/out/status.json"
}
wanted() { [ "$(asked)" = "$ASKED" ]; } # 外されておらず、番号と一式の値も同じか
in_time() { [ $(($(date +%s) - $(cat "$ST/first"))) -lt "$MAX" ]; }
kit_ready() { [ -f "$S/kit/.ok-$SHA" ]; }
request() { # 残っている依頼。一式の最初の1回は、頼まれなくても流す（組み立ての段）
  local p; p="$(cat "$S/in/plan" 2>/dev/null)"; good_plan "$p" || p=1
  [ "$((10#${p%% *}))" -gt "$(cat "$ST/$TAG.last" 2>/dev/null || echo 0)" ] && echo "$p"
}

# ---- プロセス。こちらが起こした物には、環境変数の印が付いている
ours() { grep -lsxzF "$MARK" /proc/[0-9]*/environ 2>/dev/null | cut -d/ -f3; }
editor_open() { # $1=owner | ours。その Unity Editor が動いているか
  local d a e who
  for d in /proc/[0-9]*; do
    a=; { IFS= read -r -d '' a < "$d/cmdline"; } 2>/dev/null; [ "${a##*/}" = Unity ] || continue
    who=owner; e="$(tr '\0' '\n' 2>/dev/null < "$d/environ")"; grep -qxF "$MARK" <<< "$e" && who=ours
    if [ -z "$e" ]; then a=; { IFS= read -r -d '' a < "$d/cmdline"; } 2>/dev/null; [ "${a##*/}" = Unity ] || continue; fi # 終わりかけは数えない。読めない物は本人の物とみなす
    [ $who = "$1" ] && return 0
  done
  return 1
}
stop_ours() { # こちらの印がある物だけを止める
  local i p
  for ((i = 0; i < 60; i++)); do
    p="$(ours)"; [ -n "$p" ] || return 0
    # shellcheck disable=SC2086 # PID の並び
    if [ $i = 0 ]; then kill $p 2>/dev/null; elif [ $i -ge 40 ]; then kill -9 $p 2>/dev/null; fi
    sleep 0.5
  done
}

take_kit() { # 決めた sha256 の一式が届いていれば開く。自分の写しを照合して、その写しを開く
  local now; now="$(stat -c '%i %s %Y' "$S/in/kit.tgz" 2>/dev/null)" || return 1
  [ "$now" != "$seen" ] || return 1
  seen=$now; rm -rf "${S:?}/kit"; mkdir -p "$S/kit" && cp "$S/in/kit.tgz" "$S/kit/kit.tgz" || return 1
  if [ "$(sha "$S/kit/kit.tgz")" != "$SHA" ]; then say "届いた一式の中身が違うので使いません"; rm -rf "${S:?}/kit"; return 1; fi
  tar xzf "$S/kit/kit.tgz" -C "$S/kit" --no-same-owner && touch "$S/kit/.ok-$SHA" && rm -f "${S:?}/in/kit.tgz" "${S:?}/kit/kit.tgz" && say "一式を受け取りました"
}

# ---- 控えと片付け
listing() { (cd "$1" && find Assets Packages ProjectSettings -type f -printf '%H/%P\t%s\t%T@\n' 2>/dev/null | LC_ALL=C sort); }
made() { (cd "$SRC" && { printf '%s\n' "$NEW_SCENE" "$NEW_SCENE.meta" "$AVATAR.meta"; find "$AVATAR" -type f; } | LC_ALL=C sort | tr '\n' '\0' | xargs -0 sha256sum) 2>/dev/null | sha256sum | cut -c1-64; } # 組み立てた物の中身の控え
backup() { # 前の控えは捨てて、いまの中身を取り直す
  rm -rf "${B:?}" "${S:?}/backup.ok"; mkdir -p "$B" && cp -a "$SRC/Assets" "$SRC/Packages" "$SRC/ProjectSettings" "$B/" && listing "$B" > "$S/backup.txt" && [ -s "$S/backup.txt" ] && [ "$(listing "$SRC")" = "$(cat "$S/backup.txt")" ] && touch "$S/backup.ok"
}
may_differ() { # $1=場所 $2=段。控えと違っていてもよい物
  case "$1" in
    "$NEW_SCENE" | "$NEW_SCENE.meta") [ "$2" = build ] || [ -e "$K/sending" ] || [ -e "$K/sent" ] ;;
    "$AVATAR"/* | "$AVATAR.meta") [ "$2" = build ] ;;
    *) return 1 ;;
  esac
}
put_back() { # $1=記録の場所 $2=段。前からあったファイルが変わった・消えていたら控えから戻す。ほかに増えた物は消さずに書く。控えと同じになれば 0
  local f n=0 bad=0; [ -f "$S/backup.ok" ] || return 0
  listing "$SRC" > "$1/after.txt"; : > "$1/restored.txt"; : > "$1/added.txt"
  while IFS= read -r f; do # 中身が同じで時刻だけ違う物も戻す
    may_differ "$f" "$2" && continue
    mkdir -p "$SRC/${f%/*}" && cp -p "$B/$f" "$SRC/$f" && cmp -s "$B/$f" "$SRC/$f" && n=$((n + 1)) || bad=1; echo "$f" >> "$1/restored.txt"
  done < <(LC_ALL=C comm -23 "$S/backup.txt" "$1/after.txt" | cut -f1)
  while IFS= read -r f; do
    if may_differ "$f" "$2"; then continue; elif [[ "$f" == "$AVATAR"/* ]]; then rm -f "${SRC:?}/$f"; else echo "$f" >> "$1/added.txt"; fi # 送る段で一式の中に増えた物は外す
  done < <(LC_ALL=C comm -13 <(cut -f1 "$S/backup.txt" | LC_ALL=C sort) <(cut -f1 "$1/after.txt" | LC_ALL=C sort))
  sha "$SRC/$NEW_SCENE" > "$K/left"
  [ $bad = 0 ] || { REAL=broken; say "控えから戻せないファイルがあります（控えは残します）"; return 1; }
  REAL="戻した$n 増えた$(wc -l < "$1/added.txt")"; say "前からあったファイルは、始める前と同じです（控えから戻した物 $n、ほかに増えた物 $(wc -l < "$1/added.txt")）"; rm -rf "${B:?}" "${S:?}/backup.ok" "${S:?}/backup.txt" "${S:?}/stage"
}
untool() { # 道具と、組み立ての段が描く絵の置き場を外す（始める前に、前から無いことを確かめてある）
  rm -rf "${TOOL:?}" "${TOOL:?}.meta"; [ "$(cat "$S/stage" 2>/dev/null)" != build ] || rm -rf "${SHOTS:?}"
}
drop_new() { # この処理が置いた物だけを外す。送信の印がある時は外さない
  [ -f "$K/placed" ] && [ ! -e "$K/sending" ] && [ ! -e "$K/sent" ] || return 1
  rm -rf "${SRC:?}/${AVATAR:?}" "${SRC:?}/${AVATAR:?}.meta" "${SRC:?}/${NEW_SCENE:?}" "${SRC:?}/${NEW_SCENE:?}.meta" "${K:?}/built" "${K:?}/scene.unity" "${K:?}/thumb.png" "${K:?}/left" "${K:?}/placed"
}
recover() { # 前の起動が、本物を開いている途中で止まっていた: 道具を外し、控えから戻す
  if [ -e "$TOOL" ] || [ -f "$S/backup.ok" ]; then
    if editor_open owner; then # 本人が使い始めた後に戻すと、本人の変更を消してしまう
      rm -rf "${S:?}/backup.kept"; mv "$B" "$S/backup.kept" 2>/dev/null; untool; rm -f "${S:?}/backup.ok" "${S:?}/stage"
      say "前の回が途中で止まりましたが、ご本人の Unity が開いているので、控えからは戻しません（控えは残します）"
    else
      say "前の回が途中で止まっていたので、片付けます"; untool; mkdir -p "$S/recovered"; put_back "$S/recovered" "$(cat "$S/stage" 2>/dev/null)" || return 1
    fi
  fi
  if [ -f "$K/placed" ] && [ ! -f "$K/built" ] && ! editor_open owner; then drop_new; fi
  return 0
}

# ---- 本物のプロジェクトを開く段
tidy_log() { # $1→$2。ライセンスの行は、失敗の理由だけを値を伏せて残す。メールと長い値も伏せる
  [ -f "$1" ] || return 0
  sed -E -e '/licens|entitlement|serial number|machine ?(id|binding)|access ?token|session ?id/I{/error|fail|invalid|expired|mismatch|unable|no valid|not (found|active|valid)/I!d;s/[[:alnum:]_.+\/=-]*[0-9][[:alnum:]_.+\/=-]{4,}/<…>/g}' \
    -e 's/[[:alnum:]._%+-]+@[[:alnum:]-]+\.[[:alnum:].-]+/<…>/g' -e 's/[[:alnum:]_+=-]{40,}/<…>/g' "$1" > "$2"; rm -f "${1:?}"
}
stage() { # $1=build | upload | verify → 0 結果が ok / 1 それ以外
  local L="$O/$1" batch=() pid t shown=0 n titles last='' gone=0
  [ "$1" = build ] && batch=(--batchmode)
  rm -rf "${L:?}"; mkdir -p "$L"; [ -x "$EDITOR_BIN" ] || { say "$1: Editor の置き場所が無い"; return 1; }
  editor_open owner && { say "$1: ご本人の Unity が開いているので始めません"; return 1; }
  [ "$(df -B1 --output=avail "$W" | tail -n1)" -gt "${HITOHAKO_MIN_FREE:-21474836480}" ] || { say "$1: 空きが 20GB より少ないので始めません"; return 1; }
  say "$1: 始める前の控えを取っています"; backup || { say "$1: 控えを取れないので始めません"; return 1; }
  echo "$1" > "$S/stage"
  if [ "$1" = build ]; then echo "$SHA" > "$K/placed"; cp -R "$S/kit/hitohako/Hitohako26" "$S/kit/hitohako/Hitohako26.meta" "$SRC/Assets/" || { untool; put_back "$L" "$1"; return 1; }; fi
  mkdir -p "$TOOL/Editor" && cp "$ONE/HitohakoUpload.cs" "$TOOL/Editor/" || { untool; put_back "$L" "$1"; return 1; }
  say "$1: 編集用のプロジェクトを開いています"; t=$SECONDS
  ( export "${MARK?}" HITOHAKO_OUT="$L" HITOHAKO_STATE="$K" HITOHAKO_THUMB="$K/thumb.png" HITOHAKO_FOLLOW="$S/kit/hitohako/follow.tsv"
    exec vrchat-unity-vgl unity --non-interactive open "$SRC" --editor-path "$EDITOR_BIN" --build-target StandaloneWindows64 --wait "${batch[@]}" --args "-logFile $L/editor.raw -executeMethod HitohakoUpload.${1^}" ) > "$L/cli.raw" 2>&1 &
  pid=$!
  while :; do
    n=$(wc -l 2>/dev/null < "$L/ui.txt" || echo 0); [ "$n" -gt "$shown" ] && { sed -n "$((shown + 1)),${n}p" "$L/ui.txt" | while IFS= read -r l; do say "$l"; done; shown=$n; }
    [ -f "$L/end" ] && break
    if kill -0 "$pid" 2>/dev/null || editor_open ours; then gone=0; else gone=$((gone + 1)); fi; [ $gone -ge 3 ] && break
    # 窓の題だけを記録する（中身は見ない）。知らない確認の窓で止まった時に分かるように
    titles=$(xdotool search --onlyvisible --class '^Unity$' getwindowname %@ 2>/dev/null | cut -c1-80 | sort -u | tr '\n' '|'); [ "$titles" != "$last" ] && { last=$titles; echo "hitohako[$ID]: 窓 $titles"; }
    [ "$1" = build ] && [ $((SECONDS - t)) -ge "${HITOHAKO_BUILD_SECONDS:-7200}" ] && { say "$1: 時間がかかりすぎたので止めます"; break; }
    wanted || [ -e "$K/sending" ] || break # 送信中は、終わるまで閉じない
    sleep "$TICK"
  done
  for ((n = 0; n < 60; n++)); do kill -0 "$pid" 2>/dev/null || editor_open ours || break; [ -f "$L/end" ] || break; sleep 1; done
  stop_ours; pkill -f -- "-logFile $L/editor.raw" 2>/dev/null; wait "$pid" 2>/dev/null; untool
  tidy_log "$L/editor.raw" "$L/editor.log"; tidy_log "$L/cli.raw" "$L/cli.txt"
  put_back "$L" "$1" || { echo broken >> "$L/end"; return 1; }
  n="$(head -n1 "$L/end" 2>/dev/null)"; say "$1 の結果: ${n:-Unity が途中で終わった（$((SECONDS - t))秒）}"; [[ "$n" == ok* ]]
}
do_build() {
  local f
  if [ -f "$K/built" ]; then
    [ "$(cat "$K/placed" 2>/dev/null)" = "$SHA" ] && { say "もう組み立てて検査してあります"; return 0; }
    [ "$(made)" = "$(cat "$K/built")" ] && drop_new || { say "前に組み立てた物に手が入っているか、もう送っているので、作り直しません"; return 1; }
  fi
  for f in "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" Hitohako26Shots; do [ ! -e "$SRC/$f" ] || { say "build: 同じ場所に別の物があるので始めません: $f"; return 1; }; done
  if stage build && [ -s "$SRC/$NEW_SCENE" ] && cp -p "$SRC/$NEW_SCENE" "$K/scene.unity" && cp "$S/kit/hitohako/thumb.png" "$K/thumb.png"; then made > "$K/built"; return 0; fi
  drop_new; return 1
}
do_upload() {
  local same
  case "$(upload_action "$(yn test -e "$K/sent")" "$(yn test -e "$K/sending")")" in
    done) say "送信は済んでいます。もう送りません: $(head -n1 "$K/sent")" ;;
    verify)
      say "前の送信の結果が分からないので、サーバーを読むだけにします（送りません）"; same="$(yn test "$(sha "$SRC/$NEW_SCENE")" = "$(cat "$K/left" 2>/dev/null)")"; stage verify
      if [ "$same" = yes ] && [ ! -e "$K/sending" ] && [ ! -e "$K/sent" ]; then cp -p "$K/scene.unity" "$SRC/$NEW_SCENE" && say "送信は成立していないので、新しい場面を検査した時の中身へ戻しました"; fi ;;
    upload)
      [ -f "$K/built" ] && [ -s "$K/thumb.png" ] || { say "検査が済んでいないので送りません"; return 1; }
      [ "$(made)" = "$(cat "$K/built")" ] || { say "検査の後に、場面か形・材質が変わっているので送りません"; return 1; }
      stage upload ;;
  esac
}
run_request() { # 残っている依頼を1つ流し、結果を1つにまとめて置く
  local n; PLAN="$(request)"; n=$((10#${PLAN%% *})); O="$S/res/$TAG-$n"; mkdir -p "$O"
  if recover; then
    if [ "${PLAN#* }" = upload ]; then state upload "新しいアバターとして送る用意をしています。ご本人の操作が要る時は、ここに書きます"; do_upload
    else state build "ひとはこ第26版を組み立てて検査しています（ほかの場面は変えません）。終わるまで Unity を開かないでください"; do_build || say "組み立てと検査が終わらないので、ここで止まります"; fi
  fi
  tar -C "$S/res" -cf "$S/out/.result" "$TAG-$n" && mv -f "$S/out/.result" "$S/out/$TAG-$n.tar"
  echo "$n" > "$ST/$TAG.last"; rm -rf "${O:?}"; O=
}
leave() { # 外された、または設定が変わった
  stop_ours
  if [ -s "$ONE/run.sh" ] && [ -s "$ONE/id" ] && [ -s "$ONE/kit.txt" ]; then say "設定が変わったので、新しい中身で始め直します"; exec /bin/bash "$ONE/run.sh"; fi
  recover; pkill -f "tail -n 7 -F $S/progress.txt" 2>/dev/null
  if { [ -e "$K/sending" ] && [ ! -e "$K/sent" ]; } || [ -e "$S/backup.ok" ]; then # 送信の成否が片付くまで、印は消さない。戻せていない控えも消さない
    find "${S:?}" -mindepth 1 -maxdepth 1 ! -name mark ! -name backup ! -name backup.ok ! -name backup.txt ! -name stage -exec rm -rf {} +
  else rm -rf "${S:?}"; fi
  echo "hitohako[$ID]: 外されたので、作業用の物を消して終わります（組み立てたアバターと場面は残します）"; exit 0
}

main() {
  local calm=$SECONDS
  stop_ours; recover # 前の起動の残り
  [ -n "${DISPLAY:-}" ] && ! pgrep -f "tail -n 7 -F $S/progress.txt" >/dev/null && {
    touch "$S/progress.txt"; (for _ in 1 2 3 4 5 6; do xterm -fa 'Noto Sans Mono CJK JP' -fs 11 -geometry 96x9-10-10 -title "ひとはこの検査と送信" -e tail -n 7 -F "$S/progress.txt" && break; sleep 5; done) >/dev/null 2>&1 &
  }
  state wait "始めました。ご本人の Hub が立ち上がるのを待っています"; while wanted && [ $((SECONDS - calm)) -lt "${HITOHAKO_START:-120}" ]; do sleep "$TICK"; done
  while :; do
    case "$(next_action "$(yn wanted)" "$(yn in_time)" "$(yn editor_open owner)" "$(yn kit_ready)" "$(if [ -n "$(request)" ]; then echo yes; else echo no; fi)")" in
      leave) leave ;;
      rest) state rest "決めた時間になったので、もう流しません。外されるのを待ちます" ;;
      yield)
        state yield "Unity が開いているので、閉じるまで待ちます"; calm=$SECONDS
        while wanted && in_time && [ $((SECONDS - calm)) -lt "$QUIET" ]; do editor_open owner && calm=$SECONDS; sleep "$TICK"; done; continue ;;
      kit) take_kit && continue; state kit "一式が届くのを待っています（担当がクラスタの中で置きます。ご本人の操作はいりません）" ;;
      run) run_request; continue ;;
      idle) state idle "頼まれた分は流し終わりました。次の依頼か、外されるのを待っています" ;;
    esac
    sleep "$TICK"
  done
}
main
