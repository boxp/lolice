#!/bin/bash
# BOXP-1530（反映は、本人がその票で承認した後だけ）: 「ひとはこ」の7着目（訓練着 v1。sets.tsv）を、本人の編集用プロジェクトで組み立てて検査し、非公開の新しいアバターとして1体だけ足す、一回限りの処理。
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md 12節（順番と片付けは 3〜6節と11節）。使い終わったら hitohako/ ごと外す。作りは、3体を更新した時（BOXP-1519、#2294）と同じ。
# - 段は build（組み立てて検査する）・upload（番を出す）・verify（サーバーを読むだけ）。どれも本物のプロジェクトを開くので、本人の Unity が開いていない時だけ始める。
# - 始める前に控えを取り、終わったら、前からあったファイルを控えと同じにする。増えてよいのは、sets.tsv の Assets/<場所> と場面だけ。前からある版（いま VRChat にある7体の版も）は「前からあったファイル」に入る。
#   upload の段で控えと違ってよいのは、送った（か、送ったか分からない）時の、その場面だけ（新しい ID が入る）。
# - 送信を始めるのは本人（公式 SDK の画面の Build & Publish）。権利の確認の窓も本人。この処理も道具も、どちらも押さない。増えるのは1体だけで、前からあるアバターは更新も削除もしない。
# - 送るのは1回だけ。「送信中」の印（send/<計画>/sending）があって「結果」が無ければ、サーバーを読むだけで、番は出さない。
# - ログインには触らない。認証情報は読まない。
# - 一式（公開しない素材）と計画（変えない7体の ID が入る）は git に置かず、一時 Job hitohako-relay が $S/in に置く。kit.txt・plans.txt の sha256 と違う物は使わない。
# - ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
# - 標準出力（Loki）には決めた行と、送る道具が書いた行だけを出す。Unity は公式 CLI だけで動かす（BOXP-865 CD-04）。
# - 消す行の変数は、空なら止まる形（${名前:?}）で書く。
set -uo pipefail

IDS='kunren' # 依頼に使える着（relay.py と同じ）
next_action() { # 設定が残っている 期限内 本人のUnityが開いている 一式がある 依頼が残っている（yes/no）→ 次にすること
  if [ "$1" != yes ]; then echo leave
  elif [ "$2" != yes ]; then echo rest
  elif [ "$3" = yes ]; then echo yield
  elif [ "$4" != yes ]; then echo kit
  elif [ "$5" = yes ]; then echo run
  else echo idle; fi
}
upload_action() { # その計画の 結果の印 送信中の印（yes/no）→ その計画の扱い
  if [ "$1" = yes ]; then echo "done"; elif [ "$2" = yes ]; then echo verify; else echo upload; fi
}
send_plan() { # 成否が分からない計画がある 残りが全部そろっている 残りがある（yes/no）→ upload を頼まれた時にすること
  if [ "$1" = yes ]; then echo verify; elif [ "$3" != yes ]; then echo none; elif [ "$2" = yes ]; then echo upload; else echo stop; fi
}
good_plan() { local re="^[0-9]{1,3}( (upload|build( ($IDS))?))?\$"; [[ "$1" =~ $re ]]; } # 依頼に使える言葉（relay.py と同じ）
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

ONE="$(cd "$(dirname "$0")" && pwd)"; W="${VRCHAT_UNITY_WORK:-/work}"; SRC="$W/projects/vrchat_9-Migrated-Migrated"
TOOL="$SRC/Assets/HitohakoAdd"; EDITOR_BIN="$HOME/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
S="$W/.ops/hitohako-kunren"; M="$S/mark"; N="$S/send"; B="$S/backup"; SETS="$S/sets.tsv"; PLANS="$S/plans.json" # 組み立てた着の控え（mark/<着>/）と、送った印（send/<計画>/。HitohakoAdd.cs が書く）は、番号（id）が変わっても残す
TICK="${HITOHAKO_TICK:-5}"; QUIET="${HITOHAKO_QUIET:-120}"; MAX="${HITOHAKO_MAX_SECONDS:-259200}"
asked() { cat "$ONE/id" "$ONE/kit.txt" "$ONE/plans.txt" "$ONE/sets.tsv" 2>/dev/null; }
good_sets() { # $1=着の一覧。決めた形の行だけで、着も置く場所も重ならない
  local t=$'\t' n; n="$(grep -cE "^($IDS)${t}Hitohako[A-Z][a-z]+[0-9]+${t}[^$t]+${t}(Medium|VeryPoor)${t}[^$t]+\$" "$1" 2>/dev/null)"
  [ "${n:-0}" -gt 0 ] && [ "$n" = "$(wc -l < "$1")" ] && [ -z "$(cut -f1,2 "$1" | tr '\t' '\n' | sort | uniq -d)" ]
}
ASKED="$(asked)"; ID="$(tr -d '[:space:]' 2>/dev/null < "$ONE/id")"; SHA="$(cut -d' ' -f1 "$ONE/kit.txt" 2>/dev/null)"; PSHA="$(cut -d' ' -f1 "$ONE/plans.txt" 2>/dev/null)"
[[ "$ID" =~ ^[A-Za-z0-9._-]{1,64}$ && "$SHA" =~ ^[0-9a-f]{64}$ && "$PSHA" =~ ^[0-9a-f]{64}$ ]] && good_sets "$ONE/sets.tsv" || { echo "hitohako: no request"; exit 0; }
TAG="${SHA:0:8}"; ST="$S/state/$ID"; MARK="HITOHAKO_MARK=$ID"; STATE=; PLAN=; REAL=unknown; seen=; pseen=; O=; ALL=(); declare -A DIR TITLE PID
mkdir -p "$S/in" "$S/out" "$ST" "$M" "$N" && cp "$ONE/sets.tsv" "$SETS" || exit 0 # 一覧は写しを使う（外された後の片付けでも要る）
while IFS=$'\t' read -r i d t _; do ALL+=("$i"); DIR[$i]=$d; TITLE[$i]=$t; mkdir -p "$M/$i"; done < "$SETS"
[ -f "$ST/first" ] || date +%s > "$ST/first"

pick() { CUR=$1; NAME=${DIR[$1]:?}; AVATAR="Assets/$NAME"; NEW_SCENE="Assets/Scenes/$NAME.unity"; K="$M/$1"; } # この後の処理が見る着
in_order() { # $*=着（無ければ全部）→ 重なりを除いて、一覧の順に。一覧に無い着があれば 1
  local i out=(); for i in "$@"; do [ -n "${DIR[$i]:-}" ] || return 1; done
  for i in "${ALL[@]}"; do { [ $# = 0 ] || [[ " $* " == *" $i "* ]]; } && out+=("$i"); done; echo "${out[*]}"
}
marked() { local i out=(); for i in "${ALL[@]}"; do [ -e "$M/$i/$1" ] && out+=("$i"); done; echo "${out[*]}"; } # その控えがある着
has() { [ -n "${PID[$1]:-}" ] && [ -e "$N/${PID[$1]}/$2" ]; } # その着の計画に、その印があるか
verdict() { has "$1" result && cut -f1 "$N/${PID[$1]}/result"; } # ok（決めたとおりに送れた）か check（送ったが、決まりと違う所がある）
action() { upload_action "$(yn has "$1" result)" "$(yn has "$1" sending)"; }
unsure() { local i out=(); for i in "${ALL[@]}"; do [ "$(action "$i")" = verify ] && out+=("$i"); done; echo "${out[*]}"; } # 送信の成否が分からない着
lost() { # $1=段 $2=着 $3=何があったか。道具が結びの文を書けずに終わった時（Unity ごと落ちた・固まったので止めた）の、結びの文。印を見て、道具が書く文（HitohakoAdd.Cut）と同じ形で書く
  if [ "$1" != build ] && has "$2" result; then if [ "$(verdict "$2")" = ok ]; then echo -n 'ok '; else echo -n '要確認 送ったが、決まりと違う所がある。もう送らない。'; fi; cut -f4- "$N/${PID[$2]}/result"
  elif [ "$1" != build ] && has "$2" sending; then echo "要確認 $3。送信の成否が分からない。印は残した。もう一度送らない"; else echo "$3"; fi
}
stray() { local d; for d in "$N"/*/; do d=${d%/}; [ -e "$d/sending" ] && [ ! -e "$d/result" ] && [[ " ${PID[*]} " != *" ${d##*/} "* ]] && echo "${d##*/}"; done; } # いまの計画に無い、成否が分からないままの計画（台帳の道具は作らせないが、あれば何もしない）
results() { local i out=(); for i in "${ALL[@]}"; do has "$i" result && out+=("$i=$(verdict "$i")"); done; echo "${out[*]}"; }

say() { echo "hitohako[$ID]: $*"; echo "$(date +%H:%M) $*" >> "$S/progress.txt"; }
yn() { if "$@"; then echo yes; else echo no; fi; }
sha() { sha256sum 2>/dev/null < "$1" | cut -c1-64; }
state() { # $1=いまの状態 $2=知らせる文。変わった時だけ、知らせて status.json に書く
  local done=(); [ "$STATE" = "$1 $2" ] && return 0; STATE="$1 $2"; say "$2"
  shopt -s nullglob; done=("$S"/out/*.tar); shopt -u nullglob
  jq -n --arg state "$1" --arg detail "$2" --arg request "$PLAN" --arg at "$(date -u +%FT%TZ)" --arg id "$ID" --arg kit "$TAG" --arg original "$REAL" \
    --arg built "$(marked built)" --arg sent "$(results)" --arg unsure "$(unsure)" '$ARGS.named + {results: $ARGS.positional}' \
    --args "${done[@]##*/}" > "$S/out/.status" && mv -f "$S/out/.status" "$S/out/status.json"
}
wanted() { [ "$(asked)" = "$ASKED" ]; } # 外されておらず、番号・一式の値・着の一覧も同じか
in_time() { [ $(($(date +%s) - $(cat "$ST/first"))) -lt "$MAX" ]; }
kit_ready() { [ -f "$S/kit/.ok-$SHA" ] && [ ${#PID[@]} -gt 0 ]; } # 一式と計画の両方
request() { # 残っている依頼。組み立ての途中なら、その残りが先。一式の最初の1回は、頼まれなくても流す（組み立ての段）
  local p; [ -s "$ST/$TAG.now" ] && { cat "$ST/$TAG.now"; return; }
  p="$(cat "$S/in/plan" 2>/dev/null)"; good_plan "$p" || p=1
  [ "$((10#${p%% *}))" -gt "$(cat "$ST/$TAG.last" 2>/dev/null || echo 0)" ] && echo "$p"
}

# ---- プロセス。こちらが起こした物には、環境変数の印が付いている
ours() { grep -lsxzF "$MARK" /proc/[0-9]*/environ 2>/dev/null | cut -d/ -f3; }
from_ours() { # $1=PID。こちらの印がある物が起こしたか。印は子へ伝わるはずだが、伝わらない物（取り込みの手伝いなど）のために、親もたどる
  local p=$1 i; for ((i = 0; i < 16 && ${p:-0} > 1; i++)); do grep -qsxzF "$MARK" "/proc/$p/environ" && return 0; p="$(sed -n 's/^PPid:[[:space:]]*//p' "/proc/$p/status" 2>/dev/null)"; done; return 1
}
editor_open() { # $1=owner | ours。その Unity Editor が動いているか
  local d a e who
  for d in /proc/[0-9]*; do
    a=; { IFS= read -r -d '' a < "$d/cmdline"; } 2>/dev/null; [ "${a##*/}" = Unity ] || continue
    who=owner; e="$(tr '\0' '\n' 2>/dev/null < "$d/environ")"; from_ours "${d#/proc/}" && who=ours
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
shut() { stop_ours; [ -e "$S/closed" ] || : > "$S/closed"; } # こちらの Unity を全部止めて、その時刻を残す（印は、段を始める時に消す）。この後に書かれた物は、本人の物とみなす
late() { [ -e "$S/closed" ] && [ "$SRC/$1" -nt "$S/closed" ]; } # こちらの Unity が閉じた後に書かれたファイルか
touched() { [ -n "$(cd "$SRC" && find "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" -type f -newer "$S/closed" -print -quit 2>/dev/null)" ]; } # いま見ている着に、その後で手が入ったか

good_plans() { # $1=計画のファイル。足すのは1体だけ（ID はまだ無い）で、着の一覧と、置き場所・名前・印の場所が同じ。変えない7体の ID が、重ならずにそろっている
  jq -e --rawfile sets "$SETS" --arg state "$N" '($sets | split("\n") | map(select(. != "") | split("\t"))) as $s | .plans as $p | ($s | length) == 1 and ($p | length) == 1 and
    ($s[0] as $w | $p[0] | .set == $w[0] and .folder == "Assets/" + $w[1] and .scene == "Assets/Scenes/" + $w[1] + ".unity" and .checker == $w[1] + ".HitohakoChecker" and .name == $w[2] and .state == $state
      and (.series | test("^[a-z0-9][a-z0-9-]{0,63}$")) and .revision == 1 and (has("id") | not) and (.planId | test("^[a-z0-9][a-z0-9-]{0,63}$"))
      and (.keep | length) == 7 and ([.keep[].id] | unique | length) == 7 and all(.keep[]; (.id | test("^avtr_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")) and (.name | length) > 0 and .name != $w[2]))' "$1" > /dev/null 2>&1
}
load_plans() { # 照合の済んだ計画を読む
  local i=0 p; PID=(); [ "$(sha "$PLANS")" = "$PSHA" ] && good_plans "$PLANS" || return 1
  while IFS= read -r p; do PID[${ALL[$i]}]=$p; i=$((i + 1)); done < <(jq -r '.plans[].planId' "$PLANS")
}
take_plans() { # 決めた sha256 の計画が届いていれば、自分の写しを照合して使う
  local now; now="$(stat -c '%i %s %Y' "$S/in/plans.json" 2>/dev/null)" || return 1
  [ "$now" != "$pseen" ] || return 1
  pseen=$now; cp "$S/in/plans.json" "$S/.plans" || return 1
  if [ "$(sha "$S/.plans")" != "$PSHA" ]; then say "届いた計画の中身が違うので使いません"; rm -f "${S:?}/.plans"; return 1; fi
  if ! good_plans "$S/.plans"; then say "届いた計画が、着の一覧と合わないので使いません"; rm -f "${S:?}/.plans"; return 1; fi
  mv -f "$S/.plans" "$PLANS" && rm -f "${S:?}/in/plans.json" && load_plans && say "計画を受け取りました（${#PID[@]}体）"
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
made() { (cd "$SRC" && { printf '%s\n' "$NEW_SCENE" "$NEW_SCENE.meta" "$AVATAR.meta"; find "$AVATAR" -type f; } | LC_ALL=C sort | tr '\n' '\0' | xargs -0 sha256sum) 2>/dev/null | sha256sum | cut -c1-64; } # 組み立てた着の中身の控え
backup() { # 前の控えは捨てて、いまの中身を取り直す
  rm -rf "${B:?}" "${S:?}/backup.ok"; mkdir -p "$B" && cp -a "$SRC/Assets" "$SRC/Packages" "$SRC/ProjectSettings" "$B/" && listing "$B" > "$S/backup.txt" && [ -s "$S/backup.txt" ] && [ "$(listing "$SRC")" = "$(cat "$S/backup.txt")" ] && touch "$S/backup.ok"
}
may_differ() { # $1=場所 $2=段 $3…=この段の着。控えと違っていてもよい物。組み立ての段はその着の全部、ほかの段は、送った（か、送ったか分からない）時の場面だけ
  local f=$1 v=$2 i; shift 2
  for i in "$@"; do
    case "$f" in
      "Assets/Scenes/${DIR[$i]}.unity" | "Assets/Scenes/${DIR[$i]}.unity.meta") [ "$v" = build ] || has "$i" sending || has "$i" result; return ;;
      "Assets/${DIR[$i]}"/* | "Assets/${DIR[$i]}.meta") [ "$v" = build ]; return ;;
    esac
  done
  return 1
}
GEN=Packages/nadena.dev.ndmf/__Generated
temp() { [[ "$1" = "$GEN.meta" || "$1" = "$GEN"/* || "$1" =~ ^Assets/prefab-id-v1_avtr_[0-9a-f-]+_[0-9]+\.prefab(\.meta)?$ ]]; } # 書き出しの間だけ、NDMF と SDK が作る物。ふだんは自分で消す。書き出しが失敗した時だけ残る
hollow() { # 外した物（標準入力）が入っていた __Generated の中の入れ物のうち、空になって札も無い物を、下から外す。$1=始める前の控え（その中にある入れ物は、前からあった物なので残す。前の回の分には控えが無いが、__Generated は NDMF が次の書き出しで丸ごと消す場所なので、空の入れ物は残さなくてよい）
  local f d; while IFS= read -r f; do d=${f%/*}; while [[ "$d" = "$GEN" || "$d" = "$GEN"/* ]]; do echo "$d"; d=${d%/*}; done; done | LC_ALL=C sort -ru | while IFS= read -r d; do [ -e "$SRC/$d.meta" ] || { [ -n "${1:-}" ] && [ -d "$1/$d" ]; } || rmdir "$SRC/$d" 2>/dev/null; done; return 0
}
unsweep() { # 掃除で横へ移した物を、元へ戻す（途中で止まった前の掃除の分も）。同じ場所に新しい物ができていたら、そちらを残し、移した物は控えに置く
  local f t d="$S/.sweep"
  while IFS= read -r -d '' f; do mkdir -p "$SRC/${f%/*}" && mv -n "$d/out/$f" "$SRC/$f"; done < <(find "$d/out" -type f -printf '%P\0' 2>/dev/null)
  if [ -n "$(find "$d/out" -type f -print -quit 2>/dev/null)" ]; then t="$S/backup.kept/$(date +%s%N)-temp"; mkdir -p "${t%/*}" && mv "$d/out" "$t" || return 1; say "同じ場所に新しい物ができていて戻せない物は、控えに残します: ${t#"$W/"}"; fi
  rm -rf "${d:?}"
}
sweep() { # 前の回の失敗で残した一時の物を外す。その回の結果に「増えた物」と書いてあり、こちらの Unity が終わるより前の物で、いまもその時のまま（大きさと時刻が同じ）の物だけ。先に横へ移し、その間に本人が開いていたら、元へ戻す
  local t f n=0 d="$S/.sweep"; [ ! -e "$d/out" ] || say "前の掃除が途中で止まっていたので、横へ移した物を元へ戻します"
  unsweep || return 0; editor_open owner && return 0
  for t in "$S"/out/*.tar; do
    [ -f "$t" ] && rm -rf "${d:?}/in" && mkdir -p "$d/in" || continue
    tar -xf "$t" -C "$d/in" --strip-components=2 --wildcards '*/added.txt' '*/after.txt' '*/end' 2>/dev/null; [ -s "$d/in/added.txt" ] && [ -s "$d/in/after.txt" ] && [ -e "$d/in/end" ] || continue
    while IFS= read -r f; do
      temp "$f" && [ -f "$SRC/$f" ] && [ ! "$SRC/$f" -nt "$d/in/end" ] && grep -qxF -- "$f$(find "$SRC/$f" -printf '\t%s\t%T@')" "$d/in/after.txt" && mkdir -p "$d/out/${f%/*}" && mv "$SRC/$f" "$d/out/$f" && n=$((n + 1))
    done < "$d/in/added.txt"
  done
  if [ $n != 0 ] && editor_open owner; then say "ご本人の Unity が開いたので、前の回が残した一時の物は、元のまま残します"; unsweep; return 0; fi
  [ $n = 0 ] || { find "$d/out" -type f -printf '%P\n' | hollow; say "前の回の書き出しの試しが残した一時の物を外しました（$n 個）"; }
  rm -rf "${d:?}"
}
in_ours() { local i; for i in "${ALL[@]}"; do [ -f "$M/$i/placed" ] && [[ "$1" == "Assets/${DIR[$i]}"/* ]] && return 0; done; return 1; } # この処理が置いた一式の中か
put_back() { # $1=記録の場所 $2=段 $3…=この段の着。前からあったファイルが変わった・消えていたら控えから戻す。ほかに増えた物は消さずに書く。控えと同じになれば 0
  local L=$1 v=$2 f n=0 bad=0 k; k="$S/backup.kept/$(date +%s%N)-owner"; shift 2; [ -f "$S/backup.ok" ] || return 0
  listing "$SRC" > "$L/after.txt"; : > "$L/restored.txt"; : > "$L/added.txt"
  while IFS= read -r f; do # 中身が同じで時刻だけ違う物も戻す
    may_differ "$f" "$v" "$@" && continue
    if late "$f"; then mkdir -p "$k/${f%/*}" && cp -p "$B/$f" "$k/$f"; echo "$f" >> "$L/owner.txt"; say "ご本人が直した物なので、控えからは戻しません（始める前の中身は控えに残します）: $f"; continue; fi
    mkdir -p "$SRC/${f%/*}" && cp -p "$B/$f" "$SRC/$f" && cmp -s "$B/$f" "$SRC/$f" && n=$((n + 1)) || bad=1; echo "$f" >> "$L/restored.txt"
  done < <(LC_ALL=C comm -23 "$S/backup.txt" "$L/after.txt" | cut -f1)
  while IFS= read -r f; do
    if may_differ "$f" "$v" "$@"; then continue; elif { in_ours "$f" || temp "$f"; } && ! late "$f" && rm -f "${SRC:?}/$f"; then echo "$f" >> "$S/.gone"; else echo "$f" >> "$L/added.txt"; fi # 検査が済んだ一式の中に、こちらの Unity が増やした物と、書き出しの一時の物は外す（外せなければ「増えた物」に書く。次の回が、それを見て外す）
  done < <(LC_ALL=C comm -13 <(cut -f1 "$S/backup.txt" | LC_ALL=C sort) <(cut -f1 "$L/after.txt" | LC_ALL=C sort)); [ ! -f "$S/.gone" ] || hollow "$B" < "$S/.gone"; rm -f "${S:?}/.gone"
  for f in "$@"; do if late "Assets/Scenes/${DIR[$f]}.unity"; then echo owner; else sha "$SRC/Assets/Scenes/${DIR[$f]}.unity"; fi > "$M/$f/left"; done
  [ $bad = 0 ] || { REAL=broken; say "控えから戻せないファイルがあります（控えは残します）"; return 1; }
  REAL="戻した$n 増えた$(wc -l < "$L/added.txt")"; say "前からあったファイルは、始める前と同じです（控えから戻した物 $n、ほかに増えた物 $(wc -l < "$L/added.txt")）"; rm -rf "${B:?}" "${S:?}/backup.ok" "${S:?}/backup.txt" "${S:?}/stage"
}
set_aside() { # 本人が Unity を使い始めた後は、控えから戻さない（その間に本人が直した物を消してしまう）。控えは残す
  [ -f "$S/backup.ok" ] || return 0
  mkdir -p "$S/backup.kept" && mv "$B" "$S/backup.kept/$(date +%s%N)"; rm -f "${S:?}/backup.ok" "${S:?}/backup.txt" "${S:?}/stage"
  say "ご本人の Unity が開いているので、控えからは戻しません（控えは残します）"
}
untool() { # 道具と、組み立ての段が描く絵の置き場を外す（始める前に、前から無いことを確かめてある）。段の印（stage）が無ければ、この処理が置いた物ではないので触らない
  local v='' i=''; [ -f "$S/stage" ] || return 0; rm -rf "${TOOL:?}" "${TOOL:?}.meta"; read -r v i < "$S/stage"
  if [ "$v" = build ] && [ -n "${DIR[$i]:-}" ]; then rm -rf "${SRC:?}/${DIR[$i]:?}Shots"; fi
}
drop_new() { # $1=keep なら、消さずに控えの隣へ移す。いま見ている着の、この処理が置いた物だけを外す。送った印がある時は外さない。本人の手が入っていた時も、消さずに移す
  local d f; [ -f "$K/placed" ] && ! has "$CUR" sending && ! has "$CUR" result || return 1
  if [ "${1:-}" = keep ] || touched; then
    d="$S/backup.kept/$(date +%s%N)-$CUR"; mkdir -p "$d" || return 1
    for f in "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta"; do [ ! -e "$SRC/$f" ] || mv "$SRC/$f" "$d/" || return 1; done; say "$CUR: 外す物は、消さずに移します: ${d#"$W/"}"
  fi
  rm -rf "${SRC:?}/${AVATAR:?}" "${SRC:?}/${AVATAR:?}.meta" "${SRC:?}/${NEW_SCENE:?}" "${SRC:?}/${NEW_SCENE:?}.meta" "${K:?}/built" "${K:?}/scene.unity" "${K:?}/thumb.png" "${K:?}/left" "${K:?}/placed" "${K:?}/by"
}
recover() { # 前の起動が、本物を開いている途中で止まっていた: 道具を外し、控えから戻す。組み立ての途中だった着は外す
  local i v='' ids=()
  if [ -f "$S/stage" ] || [ -f "$S/backup.ok" ]; then
    if editor_open owner; then say "前の回が途中で止まっていたので、道具を外します"; untool; set_aside
    else
      say "前の回が途中で止まっていたので、片付けます"; [ -f "$S/stage" ] && read -r v i < "$S/stage"; for i in $i; do [ -n "${DIR[$i]:-}" ] && ids+=("$i"); done
      untool; mkdir -p "$S/recovered"; put_back "$S/recovered" "$v" "${ids[@]}" || return 1
    fi
  fi
  editor_open owner && return 0
  for i in "${ALL[@]}"; do pick "$i"; if [ -f "$K/placed" ] && [ ! -f "$K/built" ]; then drop_new; fi; done
  return 0
}

# ---- 本物のプロジェクトを開く段
tidy_log() { # $1→$2。ライセンスの行は、失敗の理由だけを値を伏せて残す。メールと長い値も伏せる
  [ -f "$1" ] || return 0
  sed -E -e '/licens|entitlement|serial number|machine ?(id|binding)|access ?token|session ?id/I{/error|fail|invalid|expired|mismatch|unable|no valid|not (found|active|valid)/I!d;s/[[:alnum:]_.+\/=-]*[0-9][[:alnum:]_.+\/=-]{4,}/<…>/g}' \
    -e 's/[[:alnum:]._%+-]+@[[:alnum:]-]+\.[[:alnum:].-]+/<…>/g' -e 's/[[:alnum:]_+=-]{40,}/<…>/g' "$1" > "$2"; rm -f "${1:?}"
}
place() { # $1=段 $2=着。一式（組み立ての段だけ）と道具を置く。道具が使う名前空間が、その着の物でなければ置かない
  local d=${DIR[$2]:?} kit="$S/kit/hitohako"; grep -qx "using Kit = $d;" "$ONE/HitohakoStage.cs" || return 1
  if [ "$1" = build ]; then echo "$SHA" > "$K/placed"; sha "$ONE/HitohakoStage.cs" > "$K/by"; cp -R "$kit/$d" "$kit/$d.meta" "$SRC/Assets/" || return 1; fi
  mkdir -p "$TOOL/Editor" && cp "$ONE/HitohakoStage.cs" "$ONE/HitohakoAdd.cs" "$ONE/HitohakoAddGuide.cs" "$TOOL/Editor/"
}
stage() { # $1=build | upload | verify $2…=着 → 0 結果が ok / 1 それ以外 / 2 本人の Unity が開いたので、まだ始めていない
  local v=$1 L="$O/$1" batch=() pid t shown=0 n f titles last='' gone=0 off='' first=0 back=''; shift
  [ "$v" = build ] && batch=(--batchmode)
  rm -rf "${L:?}" "${S:?}/out/gate.png" "${S:?}/out/gate.png.sdk.png"; mkdir -p "$L"; [ -x "$EDITOR_BIN" ] || { say "$v: Editor の置き場所が無い"; return 1; }
  editor_open owner && { say "$v: ご本人の Unity が開いているので始めません"; return 2; }
  for f in "$TOOL" "$TOOL.meta"; do [ ! -e "$f" ] || { say "$v: 道具の置き場所に別の物があるので始めません: ${f#"$SRC/"}"; return 1; }; done
  [ "$(df -B1 --output=avail "$W" | tail -n1)" -gt "${HITOHAKO_MIN_FREE:-21474836480}" ] || { say "$v: 空きが 20GB より少ないので始めません"; return 1; }
  say "$v: 始める前の控えを取っています（$*）"; backup; n=$?
  if editor_open owner; then rm -rf "${B:?}" "${S:?}/backup.ok" "${S:?}/backup.txt"; say "$v: 控えを取る間にご本人の Unity が開いたので、始めません"; return 2; fi # まだ何も置いていないので、控えは要らない
  [ $n = 0 ] || { say "$v: 控えを取れないので始めません"; return 1; }
  rm -f "${S:?}/closed"; echo "$v $*" > "$S/stage"; place "$v" "$1" || { say "$v: 道具を置けないので始めません"; untool; put_back "$L" "$v" "$@"; return 1; }
  say "$v: 編集用のプロジェクトを開いています（$*）"; t=$SECONDS
  ( export "${MARK?}" HITOHAKO_OUT="$L" HITOHAKO_STATE="$M" HITOHAKO_SETS="$SETS" HITOHAKO_IDS="$*" HITOHAKO_FOLLOW="$S/kit/hitohako/follow.tsv" HITOHAKO_PLANS="$PLANS"
    exec vrchat-unity-vgl unity --non-interactive open "$SRC" --editor-path "$EDITOR_BIN" --build-target StandaloneWindows64 --wait "${batch[@]}" --args "-logFile $L/editor.raw -executeMethod HitohakoStage.${v^}" ) > "$L/cli.raw" 2>&1 &
  pid=$!
  while :; do
    n=$(wc -l 2>/dev/null < "$L/ui.txt" || echo 0); [ "$n" -gt "$shown" ] && { sed -n "$((shown + 1)),${n}p" "$L/ui.txt" | while IFS= read -r l; do say "$l"; done; shown=$n; }
    [ -f "$L/end" ] && break
    # 同じプロジェクトは、先に開いた方しか使えない（Unity が断る）。だから、道具が動き始めた後は、本人は開けず、保存もできない。道具がまだ動いていない（ui.txt に1行も無い）間に本人の Unity が開いたら、譲る。こちらの Unity が残した手伝いと取り違えないよう、3回続けて見えた時だけ
    if [ "$n" = 0 ] && editor_open owner; then first=$((first + 1)); [ $first -ge 3 ] && break; else first=0; fi
    for f in gate.png gate.png.sdk.png; do [ -s "$L/$f" ] && [ ! -e "$S/out/$f" ] && cp "$L/$f" "$S/out/.gate" && mv -f "$S/out/.gate" "$S/out/$f"; done # 案内の窓と、SDK の窓の写し。待っている間に、担当が受け口で見る
    if kill -0 "$pid" 2>/dev/null || editor_open ours; then gone=0; else gone=$((gone + 1)); fi; [ $gone -ge 3 ] && break
    # 窓の題だけを記録する（中身は見ない）。知らない確認の窓で止まった時に分かるように
    titles=$(xdotool search --onlyvisible --class '^Unity$' getwindowname %@ 2>/dev/null | cut -c1-80 | sort -u | tr '\n' '|'); [ "$titles" != "$last" ] && { last=$titles; echo "hitohako[$ID]: 窓 $titles"; }
    [ "$v" = build ] && [ $((SECONDS - t)) -ge "${HITOHAKO_BUILD_SECONDS:-7200}" ] && { say "$v: 時間がかかりすぎたので止めます"; break; }
    [ "$v" != build ] && [ "$n" = 0 ] && [ $((SECONDS - t)) -ge "${HITOHAKO_BOOT_SECONDS:-3600}" ] && { say "$v: 道具が動き始めないので止めます"; break; } # 道具は、動いたらすぐ1行書く
    [ "$v" != build ] && [ "$n" != 0 ] && [ $(($(date +%s) - $(stat -c %Y "$L/alive" 2>/dev/null || date +%s))) -ge "${HITOHAKO_HANG_SECONDS:-10800}" ] && { say "$v: Unity が固まっているようなので止めます"; break; } # 道具の中の時計は、Unity と一緒に止まる。画面のコマが動いている間、道具は1分ごとに alive を書き直す
    if ! wanted; then # 送信中の着が終わるまでは閉じない。道具は stop を見て、次の着を始めずに終わる
      touch "$L/stop"; off=${off:-$SECONDS}; [ "$v" = upload ] && { [ -n "$(unsure)" ] || [ $((SECONDS - off)) -lt "${HITOHAKO_GRACE:-120}" ]; } || break
    fi
    sleep "$TICK"
  done
  for ((n = 0; n < 60; n++)); do kill -0 "$pid" 2>/dev/null || editor_open ours || break; [ -f "$L/end" ] || break; sleep 1; done
  shut; pkill -f -- "-logFile $L/editor.raw" 2>/dev/null; wait "$pid" 2>/dev/null; untool
  # 3回続けて見えて譲った時は、いま閉じていても（こちらが閉じている間に、保存して閉じた）戻さない
  if [ $first -ge 3 ] || { [ $first -gt 0 ] && editor_open owner; }; then say "$v: ご本人の Unity が先に開いたので、こちらは閉じて待ちます"; set_aside; return 2; fi
  tidy_log "$L/editor.raw" "$L/editor.log"; tidy_log "$L/cli.raw" "$L/cli.txt"
  [ -s "$L/end" ] || { lost "$v" "$1" "Unity が途中で終わった（$((SECONDS - t))秒）" > "$L/end"; touch -r "$S/closed" "$L/end"; } # 時刻は、こちらの Unity が閉じた時（掃除は、これより後にできた物を外さない）
  put_back "$L" "$v" "$@" || { back='。前からあったファイルを、控えから戻せなかった'; echo broken >> "$L/end"; } # 戻せなくても、結果の行は書く（送ったかもしれない事を隠さない）
  n="$(head -n1 "$L/end")"; say "$v の結果（$*）: $n$back"; [ -z "$back" ] && [[ "$n" == ok* ]]
}
do_build() { # いま見ている着を組み立てて検査する。済んでいても、一式か検査の道具（by。表紙もこれが撮る）が前と違えば、外して組み立て直す
  local f r pic="$O/build/shots/00_hyoushi.png"
  if [ -f "$K/built" ]; then
    [ "$(cat "$K/placed" 2>/dev/null)" = "$SHA" ] && [ "$(cat "$K/by" 2>/dev/null)" = "$(sha "$ONE/HitohakoStage.cs")" ] && { say "$CUR: もう組み立てて検査してあります"; return 0; }
    [ "$(made)" = "$(cat "$K/built")" ] && drop_new || { say "$CUR: 前に組み立てた物に手が入っているか、もう送っているので、作り直しません"; return 1; }
  fi
  for f in "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" "${NAME}Shots"; do [ ! -e "$SRC/$f" ] || { say "$CUR: 同じ場所に別の物があるので始めません: $f"; return 1; }; done
  stage build "$CUR"; r=$?; [ $r = 2 ] && { drop_new keep; return 2; } # 本人が先に開いたプロジェクトの中なので、消さずに移す
  if [ $r = 0 ] && ! touched && [ -s "$SRC/$NEW_SCENE" ] && [ -s "$pic" ] && cp -p "$SRC/$NEW_SCENE" "$K/scene.unity" && cp "$pic" "$K/thumb.png"; then made > "$K/built"; return 0; fi
  drop_new; say "$CUR: 組み立てと検査が終わらなかったので、この着だけを外しました"; return 1
}
do_upload() { # 番を出す。前の送信の成否が分からない時は、読むだけ。そろっていなければ、番は出さない
  local i r go=() bad=0 doubt same=''; i="$(stray | xargs)"; [ -z "$i" ] || { say "いまの計画に無い送信の結果が、分からないままです。番は出しません: $i"; return 1; }
  read -ra doubt <<< "$(unsure)"
  if [ ${#doubt[@]} = 0 ]; then
    for i in "${ALL[@]}"; do
      pick "$i"
      if [ "$(action "$i")" = "done" ]; then say "$i: もう送ってあります。もう送りません: $(tr '\t' ' ' < "$N/${PID[$i]}/result")"; continue
      elif [ ! -f "$K/built" ] || [ ! -s "$K/thumb.png" ]; then say "$i: 検査が済んでいないので送れません"; bad=1
      elif [ "$(cat "$K/placed" 2>/dev/null)" != "$SHA" ]; then say "$i: いまの一式で組み立てた物ではないので送れません"; bad=1 # 送る名前（着の一覧）は一式と一緒に変わる。前の一式で組み立てた物を送らない
      elif [ "$(made)" != "$(cat "$K/built")" ]; then say "$i: 検査の後に、場面か形・材質が変わっているので送れません"; bad=1; fi
      go+=("$i")
    done
  fi
  case "$(send_plan "$(yn test ${#doubt[@]} -gt 0)" "$(yn test $bad = 0)" "$(yn test ${#go[@]} -gt 0)")" in
    verify)
      say "前の送信の結果が分からないので、サーバーを読むだけにします（番は出しません）: ${doubt[*]}"
      for i in "${doubt[@]}"; do [ "$(sha "$SRC/Assets/Scenes/${DIR[$i]}.unity")" = "$(cat "$M/$i/left" 2>/dev/null)" ] && same+=" $i "; done
      stage verify "${doubt[@]}"; r=$?
      for i in "${doubt[@]}"; do
        pick "$i"; [[ "$same" == *" $i "* ]] && [ "$(action "$i")" = upload ] && ! late "$NEW_SCENE" && ! cmp -s "$K/scene.unity" "$SRC/$NEW_SCENE" && cp -p "$K/scene.unity" "$SRC/$NEW_SCENE" && say "$i: 送信は成立していないので、場面を検査した時の中身へ戻しました"
      done; return $r ;;
    upload) stage upload "${go[@]}" ;;
    stop) say "そろっていないので、番は出しません"; return 1 ;;
    none) say "送る物はありません" ;;
  esac
}
run_request() { # 残っている依頼を流し、結果をまとめて置く。組み立ては1回に1着（次の着の前に、設定と本人の Unity をもう一度見る）
  local n v ids left='' r=1 tag; read -r n v ids <<< "$(request)"; n=$((10#$n)); v=${v:-build}; PLAN="$n $v${ids:+ $ids}"; tag="$TAG-$n"
  # shellcheck disable=SC2086 # 着の並び
  if ! ids="$(in_order $ids)"; then say "依頼「$PLAN」: 決めた着ではない物があるので、何もしません"; echo "$n" > "$ST/$TAG.last"; return 0; fi
  if [ "$v" = build ]; then echo "$n build $ids" > "$ST/$TAG.now"; left="${ids#* }"; [ "$left" != "$ids" ] || left=; ids="${ids%% *}"; tag="$tag-$ids"; fi
  O="$S/res/$tag"; mkdir -p "$O"
  if recover; then
    sweep; if [ "$v" = upload ]; then state upload "「${TITLE[${ALL[0]}]}」を、新しい非公開のアバターとして足す用意をしています。ご本人の操作が要る時は、ここに書きます"; do_upload; r=$?; cp -R "$N" "$O/send"
    else state build "「${TITLE[$ids]}」を組み立てて検査しています（ほかの場面は変えません）。終わるまで Unity を開かないでください"; pick "$ids"; do_build; r=$?; fi
  fi
  if [ $r = 2 ]; then rm -rf "${O:?}"; O=; return 2; fi # 本人が先に開いた。依頼は残っているので、閉じた後に流す
  cp "$PLANS" "$O/plans.json"; tar -C "$S/res" -cf "$S/out/.result" "$tag" && mv -f "$S/out/.result" "$S/out/$tag.tar"
  if [ -n "$left" ]; then echo "$n build $left" > "$ST/$TAG.now"; else echo "$n" > "$ST/$TAG.last"; rm -f "${ST:?}/$TAG.now"; fi
  rm -rf "${O:?}"; O=
}
give_way() { # 本人の Unity が閉じて、決めた時間がたつまで待つ
  local calm=$SECONDS; state yield "Unity が開いているので、閉じるまで待ちます"; set_aside
  while wanted && in_time && [ $((SECONDS - calm)) -lt "$QUIET" ]; do editor_open owner && calm=$SECONDS; sleep "$TICK"; done
}
leave() { # 外された、または設定が変わった
  local keep=(); shut
  if [ -s "$ONE/run.sh" ] && [ -s "$ONE/id" ] && [ -s "$ONE/kit.txt" ] && [ -s "$ONE/plans.txt" ] && [ -s "$ONE/sets.tsv" ]; then say "設定が変わったので、新しい中身で始め直します"; exec /bin/bash "$ONE/run.sh"; fi
  recover; unsweep; pkill -f "tail -n 4 -F $S/progress.txt" 2>/dev/null
  if [ -e "$S/backup.ok" ]; then keep+=(! -name mark ! -name send ! -name plans.json ! -name backup ! -name backup.ok ! -name backup.txt ! -name stage ! -name closed); elif [ -n "$(unsure)" ]; then keep+=(! -name mark ! -name send ! -name plans.json); fi # 送信の成否が片付くまで、印は消さない。戻せていない控えも消さない
  [ -e "$S/backup.kept" ] && { keep+=(! -name backup.kept); echo "hitohako[$ID]: 戻していない控えを残します: $S/backup.kept"; }
  find "${S:?}" -mindepth 1 -maxdepth 1 "${keep[@]}" -exec rm -rf {} +; rmdir "$S" 2>/dev/null
  echo "hitohako[$ID]: 外されたので、作業用の物を消して終わります（組み立てた着と場面は残します）"; exit 0
}

main() {
  local calm=$SECONDS
  shut; load_plans; recover && sweep # 前の起動の残り
  [ -n "${DISPLAY:-}" ] && ! pgrep -f "tail -n 4 -F $S/progress.txt" >/dev/null && {
    touch "$S/progress.txt"; (for _ in 1 2 3 4 5 6; do xterm -fa 'Noto Sans Mono CJK JP' -fs 11 -geometry 96x4-10-10 -title "ひとはこの検査と送信" -e tail -n 4 -F "$S/progress.txt" && break; sleep 5; done) >/dev/null 2>&1 &
  }
  state wait "始めました。ご本人の Hub が立ち上がるのを待っています"; while wanted && [ $((SECONDS - calm)) -lt "${HITOHAKO_START:-120}" ]; do sleep "$TICK"; done
  while :; do
    case "$(next_action "$(yn wanted)" "$(yn in_time)" "$(yn editor_open owner)" "$(yn kit_ready)" "$(if [ -n "$(request)" ]; then echo yes; else echo no; fi)")" in
      leave) leave ;;
      rest) state rest "決めた時間になったので、もう流しません。外されるのを待ちます" ;;
      yield) give_way; continue ;;
      kit) take_plans && continue; [ -f "$S/kit/.ok-$SHA" ] || { take_kit && continue; }; state kit "一式と計画が届くのを待っています（担当がクラスタの中で置きます。ご本人の操作はいりません）" ;;
      run) run_request || give_way; continue ;; # 先に開いた本人が、もう閉じていても、同じだけ待つ
      idle) state idle "頼まれた分は流し終わりました。次の依頼か、外されるのを待っています" ;;
    esac
    sleep "$TICK"
  done
}
main
