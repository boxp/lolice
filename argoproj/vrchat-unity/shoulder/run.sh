#!/bin/bash
# BOXP-1436（本人の承認 CD-01）: 本人のアバターの複製にちびコハコを付け、写しの上で確かめ、別アバターとして新規・非公開で送る一回限りの処理。
# 仕様: Obsidian vault Projects/kohako-vrchat-companion/navi-companion-spec.md 8節（付ける・送る）と7節（写しの上の検査。作りは BOXP-1433 と同じ）。使い終わったら shoulder/ ごと外す。
# - 段は3つ。attach＝本物のプロジェクトで複製に付け、新しい場面に保存する。edit・play＝その場面を写しへ持って行って検査する。upload＝担当が結果を見て頼んだ時だけ送る。
# - ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
# - 検査（edit・play）では、原本のプロジェクトは読むだけ。Unity で開くのは写し（$P）だけ。作る物は $S と $R の中だけで、外されたら自分で消す。
# - attach と upload は本物のプロジェクトを開く。始める前に控えを取り、前からあったファイルが変わっていたら控えから戻す（増えてよいのは Assets/KohakoNavi と新しい場面だけ）。
# - 検査中に本人が Unity を開いたら、こちらの Unity だけを止めて譲る。attach と upload は、本人の Unity が開いていない時だけ始める。
# - 一式（公開しない素材と検査の台本）は、一時 Job shoulder-relay が $S/in に置く。kit.txt の sha256 と違う物は使わない。
# - ログイン・権利の確認の窓には触らない。認証情報は読まない（検査では、ライセンスのファイルだけ、中身を見ずに写しを使う）。
# - 検査の Unity とその子は、囲いの中で動かす（fence.py）。原本と本人の HOME は読めず、書けず、外とつながらない。本人の Unity には効かない。
#   本人の Hub にもつながない。
# - 標準出力（Loki）には決めた行と、検査の台本が書いた行だけを出す。Unity は公式 CLI だけで動かす（BOXP-865 CD-04）。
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
  if [ "$1" = yes ]; then echo done; elif [ "$2" = yes ]; then echo verify; else echo upload; fi
}
good_plan() { [[ "$1" =~ ^[0-9]{1,3}(\ (attach|upload|edit|play|plain|fresh|full|nofury|only=[a-z,]{1,80}))*$ ]]; } # 依頼に使える言葉（relay.py と同じ）
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

ONE="$(cd "$(dirname "$0")" && pwd)"; W="${VRCHAT_UNITY_WORK:-/work}"; OWNER_HOME="$HOME"
SRC="$W/projects/vrchat_9-Migrated-Migrated"; SCENE="$SRC/Assets/Scenes/SampleScene.unity" # 原本。読むだけ
S="$W/.ops/shoulder"; P="$S/project"; R="${NAVI_TMP:-/tmp/shoulder}"
TICK="${NAVI_TICK:-5}"; QUIET="${NAVI_QUIET:-120}"; MAX="${NAVI_MAX_SECONDS:-259200}"
K="$S/mark"; B="$S/backup"; NEW_SCENE=Assets/Scenes/IchihakoKohako.unity; TOOL="$SRC/Assets/ShoulderUpload" # 印は番号（id）が変わっても残す
asked() { cat "$ONE/id" "$ONE/kit.txt" 2>/dev/null; }
ASKED="$(asked)"; ID="$(tr -d '[:space:]' 2>/dev/null < "$ONE/id")"; SHA="$(cut -d' ' -f1 "$ONE/kit.txt" 2>/dev/null)"
[[ "$ID" =~ ^[A-Za-z0-9._-]{1,64}$ && "$SHA" =~ ^[0-9a-f]{64}$ ]] || { echo "navi: no request"; exit 0; }
TAG="${SHA:0:8}"; ST="$S/state/$ID"; MARK="SHOULDER_MARK=$ID"; STATE=; PLAN=; seen=; O=
mkdir -p "$S/in" "$S/out" "$ST" "$K" || exit 0
[ -f "$ST/first" ] || date +%s > "$ST/first"

say() { echo "navi[$ID]: $*"; echo "$(date +%H:%M) $*" >> "$S/progress.txt"; }
yn() { if "$@"; then echo yes; else echo no; fi; }
fact() { if [ $# = 2 ]; then echo "$2" > "$ST/$TAG.$1"; else cat "$ST/$TAG.$1" 2>/dev/null || echo unknown; fi; }
state() { # $1=いまの状態 $2=知らせる文。変わった時だけ、知らせて status.json に書く
  local done=(); [ "$STATE" = "$1" ] && return 0; STATE=$1; say "$2"
  shopt -s nullglob; done=("$S"/out/*.tar); shopt -u nullglob
  jq -n --arg state "$1" --arg detail "$2" --arg request "$PLAN" --arg at "$(date -u +%FT%TZ)" --arg id "$ID" --arg kit "$TAG" --arg scene "$(fact scene)" \
    --arg scene_sha256 "$(fact scene_sha256)" --arg files "$(fact files)" --arg original "$(fact original)" '$ARGS.named + {results: $ARGS.positional}' \
    --args "${done[@]##*/}" > "$S/out/.status" && mv -f "$S/out/.status" "$S/out/status.json"
}
wanted() { [ "$(asked)" = "$ASKED" ]; } # 外されておらず、番号と一式の値も同じか
in_time() { [ $(($(date +%s) - $(cat "$ST/first"))) -lt "$MAX" ]; }
kit_ready() { [ -f "$S/kit/.ok-$SHA" ]; }
request() { # 残っている依頼。一式の最初の1回は、頼まれなくても流す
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
hub_links() { grep -cE " 03 +[0-9]+ ${NAVI_HUB:-/tmp/Unity-hubIPCService.sock}\$" /proc/net/unix; } # 本人の Hub の受け口につながっている数（場所は Unity の決まりで、HOME を変えても同じ）
stop_ours() { # こちらの印がある物だけを止める
  local i p
  for ((i = 0; i < 60; i++)); do
    p="$(ours)"; [ -n "$p" ] || return 0
    # shellcheck disable=SC2086 # PID の並び
    if [ $i = 0 ]; then kill $p 2>/dev/null; elif [ $i -ge 40 ]; then kill -9 $p 2>/dev/null; fi
    sleep 0.5
  done
}

# ---- 一式と写し
take_kit() { # 決めた sha256 の一式が届いていれば開く。自分の写しを照合して、その写しを開く
  local now; now="$(stat -c '%i %s %Y' "$S/in/kit.tgz" 2>/dev/null)" || return 1
  [ "$now" != "$seen" ] || return 1
  seen=$now; rm -rf "${S:?}/kit"; mkdir -p "$S/kit" && cp "$S/in/kit.tgz" "$S/kit/kit.tgz" || return 1
  if [ "$(sha256sum < "$S/kit/kit.tgz" | cut -c1-64)" != "$SHA" ]; then say "届いた一式の中身が違うので使いません"; rm -rf "${S:?}/kit"; return 1; fi
  tar xzf "$S/kit/kit.tgz" -C "$S/kit" --no-same-owner && touch "$S/kit/.ok-$SHA" && rm -f "${S:?}/in/kit.tgz" "${S:?}/kit/kit.tgz" && say "一式を受け取りました"
}
clean_home() { # 空の設定フォルダー。本人の物は、ライセンスのファイルの写しだけ
  local f v; rm -rf "${R:?}"; (umask 077; mkdir -p "$R/home/.vrchat-unity/editors" "$R/tmp" "$R/run") || return 1
  for f in "$OWNER_HOME"/.config/unity3d/Unity/licenses/* "$OWNER_HOME/.local/share/unity3d/Unity/Unity_lic.ulf"; do
    [ -f "$f" ] && install -D -m 600 "$f" "$R/home/${f#"$OWNER_HOME"/}"
  done
  v="$(sed -n 's/^m_EditorVersion: //p' "$SRC/ProjectSettings/ProjectVersion.txt" | tr -d '\r')"; ln -s /opt/unity "$R/home/.vrchat-unity/editors/$v"
  EDITOR_BIN="$R/home/.vrchat-unity/editors/$v/Editor/Unity"
}
no() { say "写しを作れません: $1"; return 1; }
copy_project() { # 原本から、対象1体が使うファイルと部品だけの写しを作り直す。取り込みの控え（Library）は残す
  local KIT="$S/kit/navi" N="$P/Assets/NaviCheck" d n v f sum miss=0 diff=0
  rm -rf "${P:?}/Assets" "${P:?}/Packages" "${P:?}/ProjectSettings" "${P:?}/Temp"; mkdir -p "$P/Assets" "$P/Packages" "$P/ProjectSettings" || { no "置き場所"; return 1; }
  for d in "$SRC"/Packages/*/; do
    d="${d%/}"; n="${d##*/}"
    case "$n" in com.vrchat.core.vpm-resolver | jp.boxp.*) continue ;; com.vrcfury.* | com.anatawa12.avatar-optimizer) [[ "$PLAN" == *nofury* ]] && continue ;; esac
    cp -a "$d" "$P/Packages/" || { no "部品 $n"; return 1; }
  done
  # Unity の公式の部品は、上の部品が使う物だけを、原本の控えにある決まった版から tgz にして渡す（通信なしで開けるように。Packages に直に置くと、部品の試験まで組み立てられる）。
  # test-framework は、上の部品の中の試験が前提にしている
  jq '{dependencies: (.dependencies | with_entries(select(.key == "com.unity.ugui" or (.key | startswith("com.unity.modules.")))))}' "$SRC/Packages/manifest.json" > "$P/Packages/manifest.json" || { no "部品の一覧"; return 1; }
  while IFS=@ read -r n v; do
    d="$SRC/Library/PackageCache/$n@$v"; f="$P/Files/$n-$v.tgz"; [ -f "$d/package.json" ] || { no "公式の部品が原本の控えに無い $n@$v"; return 1; }
    [ -f "$f" ] || { mkdir -p "$P/Files" && tar -C "$d" --format=pax --transform 's|^\.|package|' -I 'gzip -1' -cf "$f.part" . && mv "$f.part" "$f"; } || { no "公式の部品 $n"; return 1; }
    jq --arg n "$n" --arg f "file:../Files/$n-$v.tgz" '.dependencies[$n] = $f' "$P/Packages/manifest.json" > "$P/Packages/.manifest" && mv "$P/Packages/.manifest" "$P/Packages/manifest.json" || { no "部品の一覧 $n"; return 1; }
  done < <(jq -r '.dependencies as $d | def reach: . as $s | ([$s[] | $d[.].dependencies // {} | keys[]] + $s | unique) as $n | if $n == $s then $s else $n | reach end;
    [$d | to_entries[] | select(.value.source == "embedded" and (.key | test("^(com\\.vrchat\\.core\\.vpm-resolver$|jp\\.boxp\\.)") | not)) | .key] + ["com.unity.test-framework" | select($d[.])] | unique | reach[] | select($d[.].source == "registry") | "\(.)@\($d[.].version)"' "$SRC/Packages/packages-lock.json")
  cp -a "$SRC/ProjectSettings/." "$P/ProjectSettings/" || { no "設定"; return 1; }
  sed -i -E 's/^( +(cloudProjectId|organizationId|projectName):).*/\1 /' "$P/ProjectSettings/ProjectSettings.asset" # 組織の番号・名前は写しに残さない
  sed -i 's/m_EnterPlayModeOptionsEnabled: 1/m_EnterPlayModeOptionsEnabled: 0/' "$P/ProjectSettings/EditorSettings.asset"
  : > "$O/copy.txt"
  while IFS=$'\t' read -r sum f; do # 切り出した時の一覧（sha256 と場所）
    [[ "$f" == Assets/* && "/$f/" != */../* ]] || { no "一覧の場所 $f"; return 1; }
    if [ ! -f "$SRC/$f" ]; then echo "無い $f" >> "$O/copy.txt"; miss=$((miss + 1)); continue; fi
    mkdir -p "$P/${f%/*}"; cp -p "$SRC/$f" "$P/$f" || { no "$f"; return 1; }; [ -f "$SRC/$f.meta" ] && cp -p "$SRC/$f.meta" "$P/$f.meta"
    [ "$(sha256sum < "$P/$f" | cut -c1-64)" = "$sum" ] || { echo "違う $f" >> "$O/copy.txt"; diff=$((diff + 1)); }
  done < "$KIT/files.txt"
  fact files "無い${miss} 違う${diff}"
  cp -r "$KIT/NaviCheck" "$P/Assets/" || { no "一式"; return 1; }
  cp -a "$SRC/Assets/KohakoNavi" "$P/Assets/" && cp -p "$SRC/$NEW_SCENE" "$N/delivered.unity" || { no "付けた物"; return 1; } # 3体目は、保存した場面の物そのもの
  sum="$(sha256sum < "$SCENE" | cut -c1-64)"; fact scene_sha256 "$sum"; fact scene "$(if [ "$sum" = "$(cat "$KIT/scene.sha256")" ]; then echo same; else echo changed; fi)"
  if [ "$(fact scene)" = changed ] || [[ " $PLAN " == *" full "* ]]; then # いまの場面から、対象以外を消して使う（写しの中で台本が行う）
    rm -f "${N:?}/target.unity" "${N:?}/target.unity.meta"; cp -p "$SCENE" "$N/full.unity" || { no "場面"; return 1; }
  fi
  # 対象（blueprintId は公開済みの前半だけで探す）が入っている場面の一覧。新しい場面が別にあれば分かるように
  find "$SRC/Assets" -name '*.unity' -type f -exec grep -lF avtr_6b1ce8f3 {} + 2>/dev/null | while IFS= read -r f; do stat -c '%y %s' "$f" | tr '\n' ' '; echo "${f#"$SRC"/}"; done > "$O/scenes.txt"
  return 0 # 上の一覧は、見つからなくてもよい
}
census() { find "$SRC" -type f -printf '%P\t%s\t%T@\t%C@\n' 2>/dev/null | LC_ALL=C sort; } # 場所・大きさ・更新と変更の時刻
check_original() { # 流す前の一覧と比べる。違っても戻さない。本人が Unity を使った時は比べない
  [ -f "$ST/before" ] || return 0
  if [ -f "$ST/owner-used" ]; then fact original owner-used; return 0; fi
  census > "$ST/now"
  if cmp -s "$ST/now" "$ST/before"; then [ "$(fact original)" = changed ] || fact original same; return 0; fi
  LC_ALL=C comm -3 "$ST/before" "$ST/now" | sed 's/^\t//' | cut -f1 | sort -u | head -n 200 > "${O:-$ST}/original.txt"
  fact original changed; say "原本に、流す前と違うファイルがあります（戻さずに知らせます）"; return 1
}

# ---- Unity を流す
FENCE=(python3 -I "$ONE/fence.py" --hide "$W" --hide "$OWNER_HOME" --write "$P" --write "$S/res" --write "$R" --write /tmp --write /dev --write /proc --) # この後のコマンドとその子だけを囲う
tidy_log() { # $1→$2。ライセンスの行は、失敗の理由だけを値を伏せて残す。メールと長い値も伏せる
  [ -f "$1" ] || return 0
  sed -E -e '/licens|entitlement|serial number|machine ?(id|binding)|access ?token|session ?id/I{/error|fail|invalid|expired|mismatch|unable|no valid|not (found|active|valid)/I!d;s/[[:alnum:]_.+\/=-]*[0-9][[:alnum:]_.+\/=-]{4,}/<…>/g}' \
    -e 's/[[:alnum:]._%+-]+@[[:alnum:]-]+\.[[:alnum:].-]+/<…>/g' -e 's/[[:alnum:]_+=-]{40,}/<…>/g' "$1" > "$2"; rm -f "${1:?}"
}
stage() { # $1=edit | play $2=gpu | plain → 0 最後まで流れた / 1 途中で落ちた / 2 こちらから止めた / 3 流し直しても同じ（台本の書き間違い・Hub につながった）
  local L="$O/$1" how=() limit pid t beat moved size last='' why='' f hub links; hub="$(hub_links)"
  if [ "$1" = edit ]; then limit="${NAVI_EDIT_SECONDS:-7200}"; else limit="${NAVI_PLAY_SECONDS:-5400}"; fi
  [ "$2" = gpu ] && how=(vrchat-unity-vgl)
  rm -rf "${L:?}"; mkdir -p "$L"
  (
    unset DBUS_SESSION_BUS_ADDRESS GNOME_KEYRING_CONTROL SSH_AUTH_SOCK XDG_CONFIG_HOME XDG_DATA_HOME XDG_CACHE_HOME
    export "${MARK?}" HOME="$R/home" TMPDIR="$R/tmp" XDG_RUNTIME_DIR="$R/run" NAVI_OUT="$L" NAVI_PLAN="$PLAN"
    export UNITY_NO_EDITOR_IDENTITY_SERVER=1 UNITY_NO_AUTH_BROKER=1 # 公式 CLI の切り替え。本人の Hub に話しかけず、Editor にも -useHub・-hubIPC を渡さない。認証の係も残さない
    export http_proxy=http://127.0.0.1:65535 no_proxy=localhost,127.0.0.1,::1 # 誰も聞いていない中継先。外を断るのは囲いで、これは待たずに「断られた」で済ませるため
    export https_proxy="$http_proxy" HTTP_PROXY="$http_proxy" HTTPS_PROXY="$http_proxy" NO_PROXY="$no_proxy"
    exec nice -n 10 "${FENCE[@]}" "${how[@]}" unity --non-interactive open "$P" --editor-path "$EDITOR_BIN" --build-target StandaloneWindows64 --wait --batchmode \
      --args "-logFile $L/editor.raw -executeMethod KohakoNavi.Check.NaviCheck.${1^}"
  ) > "$L/cli.raw" 2>&1 &
  pid=$!; t=$SECONDS; beat=$t; moved=$t
  while kill -0 "$pid" 2>/dev/null || { ! grep -qs '^終わり ' "$L/check.txt" && editor_open ours; }; do
    links="$(hub_links)" # 本人の Unity を見る前に数える（本人がつないだ分を、こちらの分と間違えない）
    if ! wanted || ! in_time || editor_open owner; then why=stop; elif [ "$links" -gt "$hub" ]; then why=hub; elif [ $((SECONDS - t)) -ge "$limit" ]; then why=limit; elif [ $((SECONDS - moved)) -ge "${NAVI_STALL_SECONDS:-1200}" ]; then why=stall; fi
    [ -n "$why" ] && break
    size="$(stat -c %s "$L"/* 2>/dev/null)"; [ "$size" = "$last" ] || { last=$size; moved=$SECONDS; } # 記録か絵が増えていれば、進んでいる
    if [ $((SECONDS - beat)) -ge 300 ]; then beat=$SECONDS; say "$1 $(((SECONDS - t) / 60))分 メモリ$(($(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) >> 20))MB $(tail -n1 "$L/check.txt" 2>/dev/null | cut -c1-120)"; fi
    sleep "$TICK"
  done
  stop_ours; wait "$pid" 2>/dev/null
  tidy_log "$L/editor.raw" "$L/editor.log"; tidy_log "$L/cli.raw" "$L/cli.txt"
  echo "$1 $2 $((SECONDS - t))秒 ${why:-end} $(tail -n1 "$L/check.txt" 2>/dev/null | cut -c1-80)" >> "$O/stages.txt"
  if [ "$why" = hub ]; then say "$1 の Unity が、本人の Hub につながったので止めました"; return 3; fi
  if grep -qs '^終わり ' "$L/check.txt"; then return 0; elif [ "$why" = stop ]; then return 2; elif grep -qsE 'error CS[0-9]+' "$L/editor.log"; then return 3; fi
  for f in "$P"/Logs/*.log; do [ -f "$f" ] && tail -n 400 "$f" > "$L/worker.raw" && tidy_log "$L/worker.raw" "$L/${f##*/}"; done
  grep -E ' - (WARN|ERROR) *- ' "$R/home/.config/unity3d/Unity/Unity.Licensing.Client.log" > "$L/licensing.raw" 2>/dev/null; tidy_log "$L/licensing.raw" "$L/licensing.txt"; return 1
}
attempt() { # $1=edit | play。落ちたら、GPU なし、（編集時だけ）控えを消して、の順に1回ずつやり直す
  local how rc=1 n=0 ladder=(gpu plain); [ "$1" = edit ] && ladder+=(fresh); { [[ " $PLAN " == *" plain "* ]] || [ -f "$ST/$TAG.no-gpu" ]; } && ladder=("${ladder[@]:1}")
  for how in "${ladder[@]}"; do
    [ "$how" = fresh ] && { rm -rf "${P:?}/Library"; how=plain; }
    say "$1 を流しています（$how）"; stage "$1" "$how"; rc=$?; n=$((n + 1)); [ $rc = 1 ] || return $rc
    say "$1 が途中で落ちました（$how）"; [ "$how" = gpu ] && touch "$ST/$TAG.no-gpu"; mv -T "$O/$1" "$O/$1-$n-$(date +%s)"
  done
  return 1
}
# ---- 本物のプロジェクトを開く段（attach・upload・verify）
listing() { (cd "$1" && find Assets Packages ProjectSettings -type f -printf '%P\t%s\t%T@\t%H\n' 2>/dev/null | awk -F'\t' '{print $4 "/" $1 "\t" $2 "\t" $3}' | LC_ALL=C sort); }
ours_path() { case "$1" in Assets/KohakoNavi/* | Assets/KohakoNavi.meta | "$NEW_SCENE" | "$NEW_SCENE.meta") return 0 ;; esac; return 1; }
backup() { # 前の控えは捨てて、いまの中身を取り直す
  rm -rf "${B:?}"; mkdir -p "$B" && cp -a "$SRC/Assets" "$SRC/Packages" "$SRC/ProjectSettings" "$B/" && listing "$B" > "$S/backup.txt" && [ -s "$S/backup.txt" ] && [ "$(listing "$SRC")" = "$(cat "$S/backup.txt")" ] && touch "$S/backup.ok"
}
put_back() { # $1=記録の場所。前からあったファイルが変わった・消えていたら控えから戻す。増えた物は消さずに書く。控えと同じになれば 0
  local f n=0 bad=0; [ -f "$S/backup.ok" ] || return 0
  listing "$SRC" > "$1/after.txt"; : > "$1/restored.txt"; : > "$1/added.txt"
  while IFS= read -r f; do # 中身が同じで時刻だけ違う物も戻す
    ours_path "$f" && continue
    mkdir -p "$SRC/${f%/*}" && cp -p "$B/$f" "$SRC/$f" && cmp -s "$B/$f" "$SRC/$f" && n=$((n + 1)) || bad=1; echo "$f" >> "$1/restored.txt"
  done < <(LC_ALL=C comm -23 "$S/backup.txt" "$1/after.txt" | cut -f1)
  LC_ALL=C comm -13 <(cut -f1 "$S/backup.txt") <(cut -f1 "$1/after.txt") | while IFS= read -r f; do ours_path "$f" || echo "$f"; done > "$1/added.txt"
  [ $bad = 0 ] || { say "控えから戻せないファイルがあります"; fact real broken; return 1; }
  fact real "戻した$n 増えた$(wc -l < "$1/added.txt")"; say "前からあったファイルは、始める前と同じです（控えから戻した物 $n、ほかに増えた物 $(wc -l < "$1/added.txt")）"; rm -rf "${B:?}" "${S:?}/backup.ok"
}
untool() { rm -rf "${TOOL:?}" "${TOOL:?}.meta"; }
real_stage() { # $1=attach | upload | verify → 0 結果が ok / 1 それ以外
  local L="$O/$1" how=() pid t shown=0 n titles last='' gone=0 link="$OWNER_HOME/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
  [ "$1" = attach ] || how=(vrchat-unity-vgl)
  rm -rf "${L:?}"; mkdir -p "$L"; [ -x "$link" ] || { say "$1: Editor の置き場所が無い"; return 1; }
  recover || return 1; editor_open owner && { say "$1: ご本人の Unity が開いているので始めません"; return 1; }
  [ "$(df -B1 --output=avail "$W" | tail -n1)" -gt "${NAVI_MIN_FREE:-21474836480}" ] || { say "$1: 空きが 20GB より少ないので始めません"; return 1; }
  say "$1: 始める前の控えを取っています"; rm -f "${S:?}/backup.ok"; backup || { say "$1: 控えを取れないので始めません"; return 1; }
  if [ "$1" = attach ]; then echo "$SHA" > "$K/placed"; cp -r "$S/kit/navi/KohakoNavi" "$SRC/Assets/" || return 1; fi
  mkdir -p "$TOOL/Editor" && cp "$ONE/ShoulderUpload.cs" "$TOOL/Editor/" || return 1
  say "$1: 編集用のプロジェクトを開いています"; t=$SECONDS
  ( export "${MARK?}" SHOULDER_OUT="$L" SHOULDER_STATE="$K" SHOULDER_THUMB="$K/thumb.png"
    batch=(); [ "$1" = attach ] && batch=(--batchmode)
    exec "${how[@]}" unity --non-interactive open "$SRC" --editor-path "$link" --build-target StandaloneWindows64 --wait "${batch[@]}" --args "-logFile $L/editor.raw -executeMethod ShoulderUpload.${1^}" ) > "$L/cli.raw" 2>&1 &
  pid=$!
  while :; do
    n=$(wc -l 2>/dev/null < "$L/ui.txt" || echo 0); [ "$n" -gt "$shown" ] && { sed -n "$((shown + 1)),${n}p" "$L/ui.txt" | while IFS= read -r l; do say "$l"; done; shown=$n; }
    [ -f "$L/end" ] && break
    if kill -0 "$pid" 2>/dev/null || editor_open ours; then gone=0; else gone=$((gone + 1)); fi; [ $gone -ge 3 ] && break
    # 窓の題だけを記録する（中身は見ない）。知らない確認の窓で止まった時に分かるように
    titles=$(xdotool search --onlyvisible --class '^Unity$' getwindowname %@ 2>/dev/null | cut -c1-80 | sort -u | tr '\n' '|'); [ "$titles" != "$last" ] && { last=$titles; echo "navi[$ID]: 窓 $titles"; }
    [ "$1" = attach ] && [ $((SECONDS - t)) -ge "${NAVI_ATTACH_SECONDS:-5400}" ] && { say "$1: 時間がかかりすぎたので止めます"; break; }
    wanted || [ -f "$K/sending" ] || break # 送信中は、終わるまで閉じない
    sleep "$TICK"
  done
  for ((n = 0; n < 60; n++)); do kill -0 "$pid" 2>/dev/null || editor_open ours || break; [ -f "$L/end" ] || break; sleep 1; done
  stop_ours; pkill -f -- "-logFile $L/editor.raw" 2>/dev/null; wait "$pid" 2>/dev/null; untool
  tidy_log "$L/editor.raw" "$L/editor.log"; tidy_log "$L/cli.raw" "$L/cli.txt"
  put_back "$L" || { echo broken >> "$L/end"; return 1; }
  n="$(head -n1 "$L/end" 2>/dev/null)"; say "$1 の結果: ${n:-Unity が途中で終わった（$((SECONDS - t))秒）}"; [[ "$n" == ok* ]]
}
drop_new() { # この処理が作った物（複製の場面と部品）だけを外す
  [ -f "$K/placed" ] && [ ! -e "$K/sending" ] && [ ! -e "$K/sent" ] || return 1
  rm -rf "${SRC:?}/Assets/KohakoNavi" "${SRC:?}/Assets/KohakoNavi.meta" "${SRC:?}/${NEW_SCENE:?}" "${SRC:?}/${NEW_SCENE:?}.meta" "${K:?}/placed" "${K:?}/attached" "${K:?}/checked" "${K:?}/thumb.png"
}
recover() { # 前の起動が、本物を開いている途中で止まっていた: 道具を外し、控えから戻す
  if [ -e "$TOOL" ] || [ -f "$S/backup.ok" ]; then
    if editor_open owner; then # 本人が使い始めた後に戻すと、本人の変更を消してしまう
      rm -f "${S:?}/backup.ok"; rm -rf "${S:?}/backup.kept"; mv "$B" "$S/backup.kept" 2>/dev/null; untool; say "前の回が途中で止まりましたが、ご本人の Unity が開いているので、控えからは戻しません（控えは残します）"; return 0
    fi
    say "前の回が途中で止まっていたので、片付けます"; untool; mkdir -p "$S/recovered"; put_back "$S/recovered" || return 1
  fi
  [ ! -f "$K/placed" ] || [ -f "$K/attached" ] || drop_new; return 0
}
do_attach() { # 一式が替わった時は、前に付けた物（手が入っていない時だけ）を外して付け直す
  if [ -f "$K/attached" ]; then
    [ "$(cat "$K/placed")" = "$SHA" ] && return 0
    [ "$(sha256sum < "$SRC/$NEW_SCENE" | cut -c1-64)" = "$(cat "$K/attached")" ] && drop_new || { say "attach: 前に付けた場面に手が入っているか、もう送っているので、付け直しません"; return 1; }
  fi
  [ ! -e "$SRC/Assets/KohakoNavi" ] && [ ! -e "$SRC/$NEW_SCENE" ] || { say "attach: 同じ場所に別の物がある"; return 1; }
  if real_stage attach && [ -f "$SRC/$NEW_SCENE" ]; then sha256sum < "$SRC/$NEW_SCENE" | cut -c1-64 > "$K/attached"; cp -p "$SRC/$NEW_SCENE" "$O/attach/"; return 0; fi
  drop_new; return 1
}
undo_trial() { # 送る前に止まった回が書き換えた新しい場面を、確かめた時の中身へ戻す。その回の終わりの大きさ・時刻と同じ時だけ（後から手が入った物は戻さない）
  local f now want ours= good= new="$SRC/$NEW_SCENE"; want="$(cat "$K/checked")"
  [ "$(sha256sum < "$new" | cut -c1-64)" != "$want" ] || return 0
  now="$NEW_SCENE$(find "$new" -printf '\t%s\t%T@')"
  for f in "$S"/out/*.tar; do
    tar xOf "$f" --wildcards '*/upload/after.txt' 2>/dev/null | grep -xF -- "$now" >/dev/null && ours=1
    [ "$(tar xOf "$f" --wildcards "*/attach/${NEW_SCENE##*/}" 2>/dev/null | sha256sum | cut -c1-64)" = "$want" ] && good=$f
  done
  [ -n "$ours" ] && [ -n "$good" ] && tar xOf "$good" --wildcards "*/attach/${NEW_SCENE##*/}" > "$S/scene.new" && [ "$(sha256sum < "$S/scene.new" | cut -c1-64)" = "$want" ] && mv -f "$S/scene.new" "$new" &&
    say "前の回の書き出しで変わった新しい場面を、確かめた時の中身へ戻しました"
}
do_upload() {
  local a; a="$(upload_action "$(yn test -f "$K/sent")" "$(yn test -f "$K/sending")")"
  case "$a" in
    done) say "送信は済んでいます。もう送りません: $(head -n1 "$K/sent")"; return 0 ;;
    verify) say "前の送信が途中で切れたので、サーバーを読むだけにします（送りません）"; real_stage verify ;;
    upload)
      [ -f "$K/attached" ] && [ -f "$K/checked" ] && [ -s "$K/thumb.png" ] || { say "確かめる段が済んでいないので送りません"; return 1; }
      undo_trial
      [ "$(sha256sum < "$SRC/$NEW_SCENE" | cut -c1-64)" = "$(cat "$K/checked")" ] || { say "確かめた後に、新しい場面が変わっているので送りません"; return 1; }
      real_stage upload ;;
  esac
}
run_request() { # 残っている依頼を1つ流す。途中で止めた時は、次にその続きから流す
  local n jobs=() j rc=0
  PLAN="$(request)"; n=$((10#${PLAN%% *})); O="$S/res/$TAG-$n"; mkdir -p "$O"
  if [ "${PLAN#* }" = upload ]; then # 送る依頼は、単独の時だけ受ける
    state upload "別アバターとして送る用意をしています。ご本人の操作が要る時は、ここに書きます"; do_upload; finish_request "$n"; return
  fi
  for j in attach edit play; do [[ " $PLAN " == *" $j "* ]] && jobs+=("$j"); done; [ ${#jobs[@]} = 0 ] && jobs=(attach edit play)
  if [ "${jobs[0]}" = attach ]; then
    state attach "アバターの複製に、ちびコハコを付けています（元の場面は保存しません）。終わるまで Unity を開かないでください"
    do_attach || { say "付ける段が終わらないので、ここで止まります"; finish_request "$n"; return; }; jobs=("${jobs[@]:1}")
  fi
  [ -f "$K/attached" ] || { say "付ける段が済んでいないので、検査は流しません"; jobs=(); }
  [ ${#jobs[@]} = 0 ] && { finish_request "$n"; return; }
  [ "${jobs[0]}" = play ] && [ ! -f "$ST/$TAG.edit" ] && jobs=(edit play)                      # 編集時の検査が作る場面が要る
  [ "${jobs[0]}" = edit ] && [ "$(cat "$ST/$TAG.edit" 2>/dev/null)" = "$n" ] && jobs=("${jobs[@]:1}") # この回の編集時の検査は済んでいる
  state run "写しの上で検査をしています。ご本人の操作はいりません。Unity を開いてもだいじょうぶです（検査が止まって譲ります）"
  if [ "$(df -B1 --output=avail "$W" | tail -n1)" -le "${NAVI_MIN_FREE:-21474836480}" ]; then say "空きが 20GB より少ないので流しません"; jobs=(); fi
  [[ " $PLAN " == *" fresh "* ]] && rm -rf "${P:?}/Library"
  rm -f "${ST:?}/owner-used"; census > "$ST/before"; clean_home || jobs=()
  mkdir -p "$P" && "${FENCE[@]}" true || { say "検査の Unity の囲いを作れないので、流しません"; jobs=(); }
  for j in "${jobs[@]}"; do
    if [ "$j" = edit ]; then rm -f "${ST:?}/${TAG:?}.edit"; copy_project || break; fi
    attempt "$j"; rc=$?; editor_open owner && touch "$ST/owner-used"
    check_original || rc=4
    [ $rc = 2 ] && return
    [ "$j" = edit ] && [ -f "$P/Assets/NaviCheck/work.unity" ] && echo "$n" > "$ST/$TAG.edit"
    [ "$j" = edit ] && [ -s "$O/edit/thumb.png" ] && cp "$O/edit/thumb.png" "$K/thumb.png"
    [ "$j" = play ] && [ $rc = 0 ] && cp "$K/attached" "$K/checked" # 最後まで流れた。合否は、担当が結果を読んで決める
    [ $rc = 0 ] && [ -f "$ST/$TAG.edit" ] || { say "$j は最後まで流れませんでした（$rc）"; break; }
  done
  finish_request "$n"
}
finish_request() { # 結果を1つにまとめて置く
  local n=$1
  tar -C "$S/res" -cf "$S/out/.result" "$TAG-$n" && mv -f "$S/out/.result" "$S/out/$TAG-$n.tar"
  echo "$n" > "$ST/$TAG.last"; rm -rf "${O:?}"; O=
}
leave() { # 外された、または設定が変わった
  local was; stop_ours; check_original
  if [ -s "$ONE/run.sh" ] && [ -s "$ONE/id" ] && [ -s "$ONE/kit.txt" ]; then say "設定が変わったので、新しい中身で始め直します"; exec /bin/bash "$ONE/run.sh"; fi
  recover; was="$(fact original)"; pkill -f "tail -n 7 -F $S/progress.txt" 2>/dev/null; if [ -f "$K/sending" ] && [ ! -f "$K/sent" ]; then find "${S:?}" -mindepth 1 -maxdepth 1 ! -name mark -exec rm -rf {} +; rm -rf "${R:?}"; else rm -rf "${S:?}" "${R:?}"; fi # 送信の成否が片付くまで、印は消さない
  echo "navi[$ID]: 外されたので、作った物を消して終わります（原本: $was）"; exit 0
}

main() {
  local calm=$SECONDS
  stop_ours # 前の起動の残り
  recover
  [ -n "${DISPLAY:-}" ] && ! pgrep -f "tail -n 7 -F $S/progress.txt" >/dev/null && {
    touch "$S/progress.txt"; (for _ in 1 2 3 4 5 6; do xterm -fa 'Noto Sans Mono CJK JP' -fs 11 -geometry 96x9-10-10 -title "ちびコハコの取り付け" -e tail -n 7 -F "$S/progress.txt" && break; sleep 5; done) >/dev/null 2>&1 &
  }
  state wait "始めました。ご本人の Hub が立ち上がるのを待っています"; while wanted && [ $((SECONDS - calm)) -lt "${NAVI_START:-120}" ]; do sleep "$TICK"; done
  while :; do
    case "$(next_action "$(yn wanted)" "$(yn in_time)" "$(yn editor_open owner)" "$(yn kit_ready)" "$(if [ -n "$(request)" ]; then echo yes; else echo no; fi)")" in
      leave) leave ;;
      rest) stop_ours; state rest "決めた時間になったので、もう流しません。外されるのを待ちます" ;;
      yield)
        stop_ours; touch "$ST/owner-used"; state yield "Unity が開いているので、閉じるまで検査を止めます"; calm=$SECONDS
        while wanted && in_time && [ $((SECONDS - calm)) -lt "$QUIET" ]; do editor_open owner && calm=$SECONDS; sleep "$TICK"; done; continue ;;
      kit) take_kit && continue; state kit "検査の一式が届くのを待っています（担当がクラスタの中で置きます。ご本人の操作はいりません）" ;;
      run) run_request; continue ;;
      idle) state idle "頼まれた分は流し終わりました。次の依頼か、外されるのを待っています" ;;
    esac
    sleep "$TICK"
  done
}
main
