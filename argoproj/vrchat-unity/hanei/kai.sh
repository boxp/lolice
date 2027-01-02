#!/bin/bash
# 1回分の反映を流す台本（BOXP-1548）。常駐の run.sh が、許可が open の間だけ、始めた時の写し（$S/code/）から起こす。許可の着を本人の編集用プロジェクトで組み立てて検査し、対応する既存の非公開の体を、同じ ID のまま更新する。
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md（許可・控え・組み立て）と、vrchat-update-spec.md 8節（送り方と片付け。vrchat-upload-spec.md 3〜6節と11節）。作りは、一回限りの hitohako/run.sh（BOXP-1529、#2315）から。
# - 段は build（組み立てて検査する。まだの着を、1着ずつ Unity を開いて順に。許可に together: true がある時だけ、1回で順に開き、だめだった着だけ1着ずつもう1回）・update（更新する）・verify（サーバーを読むだけ）。どれも本物のプロジェクトを開くので、本人の Unity が開いていない時だけ始める。
# - 始める前に控えを取り、終わったら、前からあったファイルを控えと同じにする。控えは回の間で使い回し、変わった分だけ写す。増えてよいのは、許可の着の Assets/<場所> と場面だけ。前からある版も、この回で先に組み立てた着も「前からあったファイル」に入る。
#   更新の段で控えと違ってよいのは、送った着の場面だけ（更新先の ID が入る）。
# - 送信を始めるのは本人（公式 SDK の画面の Build & Publish）。権利の確認の窓も本人。この処理も道具も、どちらも押さない。新しいアバターは作らない。
# - 1つの計画で送るのは1回だけ。「送信中」の印（$H/send/<計画>/sending）があって「結果」が無い計画が1つでもあれば、サーバーを読むだけで、どの着も送らない。この印は、回が替わっても消さない。
# - ログインには触らない。認証情報は読まない。
# - 一式（公開しない素材）と計画（更新先の ID が入る）は git に置かず、受け口（uke/）が $S/in に置く。許可の sha256 と違う物は使わない。
# - 標準出力（Loki）には決めた行と、送る道具が書いた行だけを出す。Unity は公式 CLI だけで動かす（BOXP-865 CD-04）。
# - kai.sh kataduke … 途中で切れた段の片付けだけ。kai.sh owari … 回を終える（片付けて、送らなかった着を外す）。どちらも、片付かなければ 1 で終わる。
# - 消す行の変数は、空なら止まる形（${名前:?}）で書く。

next_action() { # 本人のUnityが開いている 一式と計画がある 依頼が残っている（yes/no）→ 次にすること
  if [ "$1" = yes ]; then echo yield; elif [ "$2" != yes ]; then echo kit; elif [ "$3" = yes ]; then echo run; else echo idle; fi
}
update_action() { # その計画の 結果の印 送信中の印（yes/no）→ その計画の扱い
  if [ "$1" = yes ]; then echo "done"; elif [ "$2" = yes ]; then echo verify; else echo update; fi
}
send_plan() { # 成否が分からない計画がある 残りが全部そろっている 残りがある（yes/no）→ 更新の段ですること
  if [ "$1" = yes ]; then echo verify; elif [ "$3" != yes ]; then echo none; elif [ "$2" = yes ]; then echo update; else echo stop; fi
}
good_plan() { local re='^[0-9]{1,3}( (update|owari|build( [a-z][a-z0-9]{0,15}){0,12}))?$'; [[ "$1" =~ $re ]]; } # 依頼に使える言葉（relay.py と同じ）
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S=${HERE%/*}; ME=${S##*/}; LIVE="${HANEI_LIVE:-$HERE}"; W="${VRCHAT_UNITY_WORK:-/work}"; H="$W/.ops/hanei"
# shellcheck source=argoproj/vrchat-unity/hanei/run.sh
. "$HERE/run.sh" # yn・decide（許可の様子と、次にする事）を使う
SRC="$W/projects/vrchat_9-Migrated-Migrated"; TOOL="$SRC/Assets/HitohakoUpdate"; EDITOR_BIN="$HOME/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
M="$S/mark"; N="$H/send"; B="$S/backup"; KEPT="$H/backup.kept"; SETS="$S/sets.tsv"; PLANS="$S/plans.json" # この回で組み立てた着の控えは mark/<着>/。送った印（HitohakoUpdate.cs が書く）と、戻していない控えは、回が替わっても残す
TICK="${HANEI_TICK:-5}"; QUIET="${HANEI_QUIET:-120}"; MARK="HANEI_MARK=$ME"; STATE=; PLAN=; REAL=unknown; seen=; pseen=; FULL=; AGAIN=0; O=; TAG=; ONCE=; BROKE=; OUTED=' '; ALL=(); declare -A DIR TITLE PID
IFS=$'\t' read -r SHA PSHA TOGETHER < <(jq -r '[.kit.sha256, .plans.sha256, (.together == true | tostring)] | join("\t")' "$S/kyoka.json"); MYTRY="$(kazu "$S/try")" # まとめて開くのは、許可に書いた時だけ（次の着の絵から、前の着が使っていない質感が抜ける。仕様の4節の7）。MYTRY は、読めなければ 0。run.sh が、いまの台本に替えて起こし直す
[ -n "$SHA" ] && [ -n "$PSHA" ] && kyoka 'k::ichiran' -r < "$S/kyoka.json" > "$SETS" && [ -s "$SETS" ] && mkdir -p "$S/in" "$S/out" "$M" || { echo "hanei[$ME]: 回の許可を読めません"; exit 1; }
while IFS=$'\t' read -r i d t _; do ALL+=("$i"); DIR[$i]=$d; TITLE[$i]=$t; mkdir -p "$M/$i"; done < "$SETS"

pick() { CUR=$1; NAME=${DIR[$1]:?}; AVATAR="Assets/$NAME"; NEW_SCENE="Assets/Scenes/$NAME.unity"; K="$M/$1"; } # この後の処理が見る着
in_order() { # $*=着（無ければ全部）→ 重なりを除いて、一覧の順に。一覧に無い着があれば 1
  local i out=(); for i in "$@"; do [ -n "${DIR[$i]:-}" ] || return 1; done
  for i in "${ALL[@]}"; do { [ $# = 0 ] || [[ " $* " == *" $i "* ]]; } && out+=("$i"); done; echo "${out[*]}"
}
marked() { local i out=(); for i in "${ALL[@]}"; do [ -e "$M/$i/$1" ] && out+=("$i"); done; echo "${out[*]}"; } # その控えがある着
has() { [ -n "${PID[$1]:-}" ] && [ -e "$N/${PID[$1]}/$2" ]; } # その着の計画に、その印があるか
verdict() { has "$1" result && cut -f1 "$N/${PID[$1]}/result"; } # ok（更新できた）か unchanged（前のまま）
sent() { has "$1" sending && [ "$(verdict "$1")" != unchanged ]; } # 送った着か、送ったか分からない着
action() { update_action "$(yn has "$1" result)" "$(yn has "$1" sending)"; }
unsure() { local i out=(); for i in "${ALL[@]}"; do [ "$(action "$i")" = verify ] && out+=("$i"); done; echo "${out[*]}"; } # 送信の成否が分からない着
lost() { # $1=段 $2=何があったか。道具が結びの文を書けずに終わった時（Unity ごと落ちた・こちらで止めた）の、結びの文。成否が分からない着があれば、道具が書く文（HitohakoLine.Cut）と同じ形で、どれかを書く
  local i who=; [ "$1" = build ] || for i in $(unsure); do who+="${who:+、}${TITLE[$i]}"; done
  echo "${who:+要確認 }$2${who:+。送信の成否が分からない体がある: $who。印は残した。もう一度送らない}"
}
stray() { local d; for d in "$N"/*/; do d=${d%/}; [ -e "$d/sending" ] && [ ! -e "$d/result" ] && [[ " ${PID[*]} " != *" ${d##*/} "* ]] && echo "${d##*/}"; done; } # いまの計画に無い、成否が分からないままの計画（台帳の道具は作らせないが、あれば何もしない）
results() { local i out=(); for i in "${ALL[@]}"; do has "$i" result && out+=("$i=$(verdict "$i")"); done; echo "${out[*]}"; }

say() { echo "hanei[$ME]: $*"; echo "$(date +%H:%M) $*" >> "$S/progress.txt"; }
sha() { sha256sum 2>/dev/null < "$1" | cut -c1-64; }
status() { # いまの様子を、受け口が見せる status.json に書く
  local done=() i; shopt -s nullglob; done=("$S"/out/*.tar); shopt -u nullglob
  jq -n --arg state "${STATE%% *}" --arg detail "${STATE#* }" --arg request "$PLAN" --arg at "$(date -u +%FT%TZ)" --arg id "$ME" --arg original "$REAL" --arg built "$(marked built)" --arg updated "$(results)" --arg unsure "$(unsure)" \
    --argjson adopted "$(for i in $(marked built); do printf '%s\t%s\n' "$i" "$(cat "$M/$i/from")"; done | jq -Rn '[inputs | split("\t") | {key: .[0], value: .[1]}] | from_entries')" '$ARGS.named + {results: $ARGS.positional}' \
    --args "${done[@]##*/}" > "$S/out/.status" && mv -f "$S/out/.status" "$S/out/status.json"
}
state() { [ "$STATE" = "$1 $2" ] && return 0; STATE="$1 $2"; say "$2"; status; } # $1=いまの状態 $2=知らせる文。変わった時だけ
wanted() { decide; [ "$D" = go ] && [ "$ID" = "$ME" ]; } # 許可が生きていて、この回の物か
kit_ready() { [ -f "$S/kit/.ok" ] && [ ${#PID[@]} -gt 0 ]; } # 一式と計画の両方
request() { # 残っている依頼。組み立ての途中なら、その残りが先。最初の1回は、頼まれなくても流す（組み立ての段）
  local p; [ -s "$S/now" ] && { cat "$S/now"; return; }
  p="$(cat "$S/in/plan" 2>/dev/null)"; good_plan "$p" || p=1
  [ "$((10#${p%% *}))" -gt "$(kazu "$S/last")" ] && echo "$p"
}
fin() { put_file "$S/last" <<< "$1"; rm -f "${S:?}/now" "${S:?}/together-$1"; } # その番号の依頼は、流し終わった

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
shut() { # こちらの Unity を全部止めて、その時刻を残す（印は、次に Unity を起こす時に消す）。この後に書かれた物は、本人の物とみなす。段が前の Pod と一緒に落ちていた時は、この Pod が始まった時刻にする（落ちた Unity は、その後には何も書けない。起き上がってからここまでの間に本人が直した物を、取り違えない）
  local pod="${HANEI_POD:-}"; stop_ours; [ ! -e "$S/closed" ] || return 0
  [ -n "$pod" ] || { pod="$(ps -o etimes= -p 1 2>/dev/null | tr -dc 0-9)"; [ -z "$pod" ] || pod=$((EPOCHSECONDS - pod)); }
  if [ -n "$pod" ] && [ -e "$S/stage" ] && [ "$(stat -c %Y "$S/stage")" -lt "$pod" ]; then touch -d "@$pod" "$S/closed"; else : > "$S/closed"; fi
}
late() { [ -e "$S/closed" ] && [ "$SRC/$1" -nt "$S/closed" ]; } # こちらの Unity が閉じた後に書かれたファイルか
theirs() { late "$1" || LC_ALL=C grep -qaxF -- "$1" "$S/after.diff" 2>/dev/null; } # 本人が直した・動かした・持って来た物か（閉じた後に書かれたか、最初に見た一覧から変わっている）
touched() { # いま見ている着に、こちらの Unity が閉じた後（置いただけで、まだ起こしていなければ、置いた後）で手が入ったか。一式と同じ中身の物は、置いている途中で切れた時にこちらが置いた物なので、数えない
  local ref="$S/closed" f; [ "$K/placed" -nt "$ref" ] && ref="$K/placed"
  while IFS= read -r f; do cmp -s "$SRC/$f" "$S/kit/hitohako/${f#Assets/}" || return 0; done < <(cd "$SRC" && find "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" -type f -newer "$ref" 2>/dev/null); return 1
}

good_plans() { # $1=計画のファイル。着の一覧と1つずつ対応し、置き場所・名前・印の場所が同じで、計画どうしが重ならない
  jq -e --rawfile sets "$SETS" --arg state "$N" '($sets | split("\n") | map(select(. != "") | split("\t"))) as $s | .plans as $p | ($p | length) == ($s | length) and
    all(range($s | length); . as $i | $s[$i] as $w | $p[$i] | .folder == "Assets/" + $w[1] and .scene == "Assets/Scenes/" + $w[1] + ".unity" and .checker == $w[1] + ".HitohakoChecker" and .names[-1] == $w[2] and .name == .names[0] and .state == $state
      and (.id | test("^avtr_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")) and (.planId | test("^[a-z0-9][a-z0-9-]{0,63}$"))) and
    all((["id"], ["planId"], ["series"]); . as $k | ($p | map(getpath($k)) | unique | length) == ($p | length))' "$1" > /dev/null 2>&1
}
load_plans() { # 照合の済んだ計画を読む
  local i=0 p; PID=(); [ "$(sha "$PLANS")" = "$PSHA" ] && good_plans "$PLANS" || return 1
  while IFS= read -r p; do PID[${ALL[$i]}]=$p; i=$((i + 1)); done < <(jq -r '.plans[].planId' "$PLANS")
  for i in $(unsure); do p="$N/${PID[$i]}/mark"; [ ! -d "$p" ] || [ -f "$M/$i/placed" ] || { rm -rf "${M:?}/${i:?}" && mv -T "$p" "$M/$i"; }; done; return 0 # 前の回が渡した控え
}
hand_over() { local i p; for i in $(unsure); do p="$N/${PID[$i]:?}/mark"; [ ! -f "$M/$i/placed" ] || { rm -rf "${p:?}" && mv -T "$M/$i" "$p"; } || return 1; done; } # 送信の成否が分からないまま終わる着の控えを、送った印の隣へ移す。同じ計画の次の回が、確かめた後で、場面を戻して外せるように
# 届いた物は、中身が許可と違えば、送り直されるまでもう見ない（seen・pseen）。写せない・開けない時（空きが無い など）は、書きかけを外し、間をあけて、同じ物でやり直す
full() { rm -f "${S:?}/.plans"; [ -f "$S/kit/.ok" ] || rm -rf "${S:?}/kit"; FULL="届いた$1を開けないので、1分おきにやり直します（空きを見てください）"; AGAIN=$((SECONDS + ${HANEI_AGAIN:-60})); return 1; }
take_plans() { # 許可の sha256 の計画が届いていれば、自分の写しを照合して使う
  local now; now="$(stat -c '%i %s %Y' "$S/in/plans.json" 2>/dev/null)" || return 1
  [ "$now" != "$pseen" ] || return 1
  cp "$S/in/plans.json" "$S/.plans" || { full 計画; return 1; }
  if [ "$(sha "$S/.plans")" != "$PSHA" ]; then pseen=$now; say "届いた計画の中身が違うので使いません"; rm -f "${S:?}/.plans"; return 1; fi
  if ! good_plans "$S/.plans"; then pseen=$now; say "届いた計画が、着の一覧と合わないので使いません"; rm -f "${S:?}/.plans"; return 1; fi
  sync "$S/.plans" && mv -f "$S/.plans" "$PLANS" && rm -f "${S:?}/in/plans.json" && load_plans && say "計画を受け取りました（${#PID[@]}体）" || full 計画
}
take_kit() { # 許可の sha256 の一式が届いていれば開く。自分の写しを照合して、その写しを開く
  local now; now="$(stat -c '%i %s %Y' "$S/in/kit.tgz" 2>/dev/null)" || return 1
  [ "$now" != "$seen" ] || return 1
  rm -rf "${S:?}/kit"; mkdir -p "$S/kit" && cp "$S/in/kit.tgz" "$S/kit/kit.tgz" || { full 一式; return 1; }
  if [ "$(sha "$S/kit/kit.tgz")" != "$SHA" ]; then seen=$now; say "届いた一式の中身が違うので使いません"; rm -rf "${S:?}/kit"; return 1; fi
  tar xzf "$S/kit/kit.tgz" -C "$S/kit" --no-same-owner && find "$S/kit" -type f -exec sync {} + && touch "$S/kit/.ok" && rm -f "${S:?}/in/kit.tgz" "${S:?}/kit/kit.tgz" && say "一式を受け取りました" || full 一式
}

# ---- 控えと片付け
listing() { (cd "$1" && find Assets Packages ProjectSettings -type f -printf '%H/%P\t%s\t%T@\n' 2>/dev/null | LC_ALL=C sort); }
now_seen() { (cd "$SRC" && find Assets Packages ProjectSettings -type f -printf '%H/%P\t%s\t%T@\t%C@\t%i\n' 2>/dev/null | LC_ALL=C sort); } # 本物の一覧に、状態の時刻と、ファイルの番号も足した物。どれも前と同じなら、中身も同じとみなす
made() { (cd "${1:-$SRC}" && { printf '%s\n' "$NEW_SCENE" "$NEW_SCENE.meta" "$AVATAR.meta"; find "$AVATAR" -type f; } | LC_ALL=C sort | tr '\n' '\0' | xargs -0 sha256sum) 2>/dev/null | sha256sum | cut -c1-64; } # $1=見る場所（無ければ本物）。組み立てた着の中身の控え
drop_backup() { rm -f "${S:?}/backup.ok" "${S:?}/backup.seen"; rm -rf "${B:?}" "${S:?}/backup.txt" "${S:?}/stage" "${S:?}/after.first" "${S:?}/after.diff"; } # 控えを捨てる（次は、まるごと取る）
same_backup() { [ -s "$S/backup.seen" ] && listing "$B" > "$S/backup.txt" && [ -s "$S/backup.txt" ] && cmp -s "$S/backup.txt" <(listing "$SRC"); } # 控えの一覧が、本物の一覧と同じか
renew() { # 前の段の控えを、いまの本物に合わせる。前に写した時と少しでも違う物・増えた物だけを写し、無くなった物は外す
  local new="$S/backup.new"; [ -s "$S/backup.seen" ] && [ -d "$B" ] && now_seen > "$new" || return 1
  LC_ALL=C comm -13 "$S/backup.seen" "$new" | cut -f1 | tr '\n' '\0' | (cd "$SRC" && xargs -0 -r cp -a --parents -t "$B") || return 1
  LC_ALL=C comm -23 <(cut -f1 "$S/backup.seen" | LC_ALL=C sort) <(cut -f1 "$new" | LC_ALL=C sort) | tr '\n' '\0' | (cd "$B" && xargs -0 -r rm -f) || return 1
  mv -f "$new" "$S/backup.seen" && same_backup
}
backup() { # いまの中身の控えを取る → 0 本物と同じ控えがある / 1 取れない / 2 取っている間に、本物が変わった
  rm -f "${S:?}/backup.ok"
  if ! renew; then
    drop_backup; mkdir -p "$B" && now_seen > "$S/backup.seen" && cp -a "$SRC/Assets" "$SRC/Packages" "$SRC/ProjectSettings" "$B/" && same_backup || { now_seen | cmp -s - "$S/backup.seen" && return 1; return 2; }
  fi
  touch "$S/backup.ok"
}
may_differ() { # $1=場所 $2=段 $3…=この段の着。控えと違っていてもよい物。組み立ての段はその着の全部、更新の段は、送った（か、送ったか分からない）着の場面だけ
  local f=$1 v=$2 i; shift 2
  for i in "$@"; do
    case "$f" in
      "Assets/Scenes/${DIR[$i]}.unity" | "Assets/Scenes/${DIR[$i]}.unity.meta") [ "$v" = build ] || sent "$i"; return ;;
      "Assets/${DIR[$i]}"/* | "Assets/${DIR[$i]}.meta") [ "$v" = build ]; return ;;
    esac
  done
  return 1
}
GEN=Packages/nadena.dev.ndmf/__Generated
temp() { [[ "$1" = "$GEN.meta" || "$1" = "$GEN"/* || "$1" =~ ^Assets/prefab-id-v1_avtr_[0-9a-f-]+_[0-9]+\.prefab(\.meta)?$ ]]; } # 書き出しの間だけ、NDMF と SDK が作る物。ふだんは自分で消す。書き出しが失敗した時だけ残る
hollow() { # 外した物（標準入力）が入っていた __Generated の中の入れ物のうち、空になって札も無い物を、下から外す。$1=始める前の控え（その中にある入れ物は、前からあった物なので残す。前の段の分には控えが無いが、__Generated は NDMF が次の書き出しで丸ごと消す場所なので、空の入れ物は残さなくてよい）
  local f d; while IFS= read -r f; do d=${f%/*}; while [[ "$d" = "$GEN" || "$d" = "$GEN"/* ]]; do echo "$d"; d=${d%/*}; done; done | LC_ALL=C sort -ru | while IFS= read -r d; do [ -e "$SRC/$d.meta" ] || { [ -n "${1:-}" ] && [ -d "$1/$d" ]; } || rmdir "${SRC:?}/${d:?}" 2>/dev/null; done; return 0
}
unsweep() { # 掃除で横へ移した物を、元へ戻す（途中で止まった前の掃除の分も）。同じ場所に新しい物ができていたら、そちらを残し、移した物は控えに置く
  local f t d="$S/.sweep"
  while IFS= read -r -d '' f; do mkdir -p "$SRC/${f%/*}" && mv -n "$d/out/$f" "$SRC/$f"; done < <(find "$d/out" -type f -printf '%P\0' 2>/dev/null)
  if [ -n "$(find "$d/out" -type f -print -quit 2>/dev/null)" ]; then t="$KEPT/$(date +%s%N)-temp"; mkdir -p "${t%/*}" && mv "$d/out" "$t" || return 1; say "同じ場所に新しい物ができていて戻せない物は、控えに残します: ${t#"$W/"}"; fi
  rm -rf "${d:?}"
}
sweep() { # この回の前の段の失敗で残した一時の物を外す。その段の結果に「増えた物」と書いてあり、こちらの Unity が終わるより前の物で、いまもその時のまま（大きさと時刻が同じ）の物だけ。先に横へ移し、その間に本人が開いていたら、元へ戻す
  local t f n=0 d="$S/.sweep"; [ ! -e "$d/out" ] || say "前の掃除が途中で止まっていたので、横へ移した物を元へ戻します"
  unsweep || return 0; editor_open owner && return 0
  for t in "$S"/out/*.tar; do
    [ -f "$t" ] && rm -rf "${d:?}/in" && mkdir -p "$d/in" || continue
    tar -xf "$t" -C "$d/in" --strip-components=2 --wildcards '*/added.txt' '*/after.txt' '*/end' 2>/dev/null; [ -s "$d/in/added.txt" ] && [ -s "$d/in/after.txt" ] && [ -e "$d/in/end" ] || continue
    while IFS= read -r f; do
      temp "$f" && [ -f "$SRC/$f" ] && [ ! "$SRC/$f" -nt "$d/in/end" ] && grep -qxF -- "$f$(find "$SRC/$f" -printf '\t%s\t%T@')" "$d/in/after.txt" && mkdir -p "$d/out/${f%/*}" && mv "$SRC/$f" "$d/out/$f" && n=$((n + 1))
    done < "$d/in/added.txt"
  done
  if [ $n != 0 ] && editor_open owner; then say "ご本人の Unity が開いたので、前の段が残した一時の物は、元のまま残します"; unsweep; return 0; fi
  [ $n = 0 ] || { find "$d/out" -type f -printf '%P\n' | hollow; say "前の段の書き出しの試しが残した一時の物を外しました（$n 個）"; }
  rm -rf "${d:?}"
}
back() { mkdir -p "$SRC/${2%/*}" && cp -p "$1" "$S/.back" && sync "$S/.back" && cmp -s "$1" "$S/.back" && mv -fT "$S/.back" "$SRC/$2"; } # $1=控え $2=戻す場所。横に写し終えて、同じ事を確かめてから、置き換える。本物の場所に書きかけを残すと（途中で落ちた・空きが尽きた）、次に見た時に「本人が直した物」と取り違える
in_ours() { local i; for i in "${ALL[@]}"; do [ -f "$M/$i/placed" ] && [[ "$1" == "Assets/${DIR[$i]}"/* ]] && return 0; done; return 1; } # この回が置いた一式の中か
look_after() { # $1=一覧の場所。本物のいまの一覧と、最初に見た時（こちらの Unity が残した形。after.first）から変わった・消えた・増えた物の一覧（after.diff）を作る
  listing "$SRC" > "$1" && { [ -s "$S/after.first" ] || put_file "$S/after.first" < "$1"; } && LC_ALL=C comm -3 "$S/after.first" "$1" | LC_ALL=C sed 's/^\t//' | cut -f1 > "$S/after.diff"
}
put_back() { # $1=記録の場所 $2=段 $3…=この段の着。前からあったファイルを、こちらの Unity が変えた・消していたら控えから戻す。ほかに増えた物は消さずに書く。控えと同じになれば 0
  local L=$1 v=$2 i f n=0 bad=0 k; k="$KEPT/$(date +%s%N)-owner"; shift 2; [ -f "$S/backup.ok" ] || return 0
  look_after "$L/after.txt" && : > "$L/restored.txt" && : > "$L/added.txt" || { REAL=broken; say "いまのファイルの一覧を作れないので、控えから戻せません（控えは残します）"; return 1; } # 一覧が欠けたまま比べると、変わった物を見落として、控えを捨ててしまう
  while IFS= read -r f; do # 中身が同じで時刻だけ違う物も戻す
    may_differ "$f" "$v" "$@" && continue
    if theirs "$f"; then mkdir -p "$k/${f%/*}" && cp -p "$B/$f" "$k/$f" || { rm -f "${k:?}/$f"; bad=1; continue; }; echo "$f" >> "$L/owner.txt"; say "ご本人が直した物なので、控えからは戻しません（始める前の中身は控えに残します）: $f"; continue; fi
    back "$B/$f" "$f" && n=$((n + 1)) || bad=1; echo "$f" >> "$L/restored.txt"
  done < <(LC_ALL=C comm -23 <(LC_ALL=C comm -23 "$S/backup.txt" "$L/after.txt") "$S/after.first" | cut -f1) # 最初に見た時に、始める前のままだった物は、ここに入らない（その後の違いは、本人が直した・動かした・消した物なので、触らず、控えにも残さない）
  while IFS= read -r f; do
    if may_differ "$f" "$v" "$@"; then continue; elif { in_ours "$f" || temp "$f"; } && ! theirs "$f" && rm -f "${SRC:?}/${f:?}"; then echo "$f" >> "$S/.gone"; else echo "$f" >> "$L/added.txt"; fi # 検査が済んだ一式の中に、こちらの Unity が増やした物と、書き出しの一時の物は外す（外せなければ「増えた物」に書く。次の段が、それを見て外す）
  done < <(LC_ALL=C comm -13 <(cut -f1 "$S/backup.txt" | LC_ALL=C sort) <(cut -f1 "$L/after.txt" | LC_ALL=C sort)); [ ! -f "$S/.gone" ] || hollow "$B" < "$S/.gone"; rm -f "${S:?}/.gone"
  for i in "$@"; do # こちらが残した場面の中身を覚える。読むだけの段の前に、もう本人が直していた場面は、こちらが残した物とはみなさない
    f="Assets/Scenes/${DIR[$i]}.unity"; case "$v" in update) ;; verify) [ "$(sha "$B/$f")" = "$(cat "$M/$i/left" 2>/dev/null)" ] || continue ;; *) continue ;; esac
    if cmp -s "$B/$f" "$SRC/$f" || ! theirs "$f"; then sha "$SRC/$f"; else echo owner; fi | put_file "$M/$i/left"
  done
  [ $bad = 0 ] || { REAL=broken; say "控えから戻せないファイルがあります（控えは残します）"; return 1; }
  REAL="戻した$n 増えた$(wc -l < "$L/added.txt")"; say "前からあったファイルは、始める前と同じです（控えから戻した物 $n、ほかに増えた物 $(wc -l < "$L/added.txt")）"
  rm -f "${S:?}/backup.ok"; rm -f "${S:?}/backup.txt" "${S:?}/stage" "${S:?}/after.first" "${S:?}/after.diff" # この順で消す。backup.ok が無ければ「戻し終わった」。控え（backup/）は、次の段で使い回す
}
thin() { # 横へ移した控え（*.all）から、いまの本物と同じ物（場所・大きさ・更新の時刻）を外す。本物にあるので要らない。まるごと（7GB）残していくと、たまった時に空きが尽きて、次から始められない。途中で落ちたら、次の片付けで続きをする
  local t; for t in "$KEPT"/*.all; do
    [ -d "$t" ] && listing "$SRC" > "$S/.now" || continue
    LC_ALL=C comm -12 <(listing "$t") "$S/.now" | cut -f1 | tr '\n' '\0' | (cd "$t" && xargs -0 -r rm -f) || continue; find "$t" -depth -type d -empty -delete; [ ! -d "$t" ] || mv -T "$t" "${t%.all}"
  done; rm -f "${S:?}/.now"; rmdir "${KEPT:?}" 2>/dev/null; return 0
}
area() { (cd "$SRC" && find "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" -type f -printf '%p\t%s\t%T@\n' 2>/dev/null | LC_ALL=C sort); } # いま見ている着の、いまの形
stain() { # 控えから戻さないまま、本人の Unity に譲る前に: こちらの Unity が汚したままの着の、いまの形を覚える（stained）。控えの中では検査した時のままなのに、本物では違う着だけ（段の前から本人の手が入っていた着は、控えの中でも違う）。この形のままなら、本人の手は入っていない
  local i; [ -f "$S/backup.ok" ] && [ -f "$S/stage" ] || return 0
  for i in "${ALL[@]}"; do pick "$i"; [ ! -f "$K/built" ] || touched || [ "$(made)" = "$(cat "$K/built")" ] || [ "$(made "$B")" != "$(cat "$K/built")" ] || area | put_file "$K/stained"; done
}
set_aside() { # 本人が Unity を使い始めた後は、控えから戻さない（その間に本人が直した物を消してしまう）。戻し終わっていない控えは残し、そうでない控えは捨てる
  local t; [ -f "$S/backup.ok" ] || { drop_backup; return 0; }
  t="$KEPT/$(date +%s%N)"; mkdir -p "$KEPT" && mv "$B" "$t.all" || { say "控えを横へ移せないので、そのまま置いておきます"; return 0; }
  drop_backup; thin
  say "ご本人の Unity が開いているので、控えからは戻しません（始める前と違う物は、始める前の中身を控えに残します: $(find "$t" -type f 2>/dev/null | wc -l)個）"
}
kept_size() { if [ -e "$KEPT" ]; then du -sh "$KEPT" | cut -f1; else echo なし; fi; } # 戻していない控えの大きさ
untool() { # 道具と、組み立ての段が描く絵の置き場を外す（始める前に、前から無いことを確かめてある）。段の印（stage）が無ければ、この処理が置いた物ではないので触らない
  local v='' i ids=''; [ -f "$S/stage" ] || return 0; rm -rf "${TOOL:?}" "${TOOL:?}.meta"; read -r v ids < "$S/stage"
  [ "$v" != build ] || for i in $ids; do [ -z "${DIR[$i]:-}" ] || rm -rf "${SRC:?}/${DIR[$i]:?}Shots"; done
}
drop_new() { # $1=keep なら、消さずに控えの隣へ移す。いま見ている着の、この回が置いた物だけを外す。送った（か、送ったか分からない）着は外さない。本人の手が入っていた時も、消さずに移す
  local d f; [ -f "$K/placed" ] && ! sent "$CUR" || return 1
  rm -f "${K:?}/built" # 先に「組み立て途中」に戻す。外す途中で落ちても、次に recover が残りを外す
  if [ "${1:-}" = keep ] || touched; then
    d="$KEPT/$(date +%s%N)-$CUR"; mkdir -p "$d" || return 1
    for f in "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta"; do [ ! -e "$SRC/$f" ] || mv "$SRC/$f" "$d/" || return 1; done; say "$CUR: 外す物は、消さずに移します: ${d#"$W/"}"
  fi
  rm -rf "${SRC:?}/${AVATAR:?}" "${SRC:?}/${AVATAR:?}.meta" "${SRC:?}/${NEW_SCENE:?}" "${SRC:?}/${NEW_SCENE:?}.meta" && rm -f "${K:?}/scene.unity" "${K:?}/thumb.png" "${K:?}/left" "${K:?}/stained" "${K:?}/by" "${K:?}/from" "${K:?}/placed"
}
unsettled() { # いま見ている着の送信は成立しなかった（前のまま）のに、場面が、送る時にこちらが残した中身のままか。本人の手が入っていれば、そうではない
  [ "$(verdict "$CUR")" = unchanged ] && [ -s "$K/scene.unity" ] && [ -s "$K/left" ] && ! cmp -s "$K/scene.unity" "$SRC/$NEW_SCENE" && [ "$(sha "$SRC/$NEW_SCENE")" = "$(cat "$K/left")" ]
}
settle() { ! unsettled || editor_open owner || { back "$K/scene.unity" "$NEW_SCENE" && say "$CUR: 送信は成立していないので、新しい場面を検査した時の中身へ戻しました"; }; } # そうなら戻す。これで、送らなかった着と同じに外せる
recover() { # 前の段が、本物を開いている途中で止まっていた: 道具を外し、控えから戻す。組み立ての途中だった着は外し、「前のまま」の着の場面は戻す → 1 戻せない物がある
  local i v='' ids='' mine=(); untool; thin # 道具は、計画が読めなくても外す
  [ ! -f "$PLANS" ] || [ ${#PID[@]} -gt 0 ] || { say "計画を読めないので、片付けられません（どの着を送ったかが分からない）"; return 1; }
  [ ! -f "$S/backup.ok" ] || [ -d "$B" ] || rm -f "${S:?}/backup.ok" # 控えを横へ移した所で止まっていた
  if [ -f "$S/stage" ] || [ -f "$S/backup.ok" ]; then
    if editor_open owner; then say "前の段が途中で止まっていたので、道具を外しました"; stain; set_aside
    else
      say "前の段が途中で止まっていたので、片付けます"; [ ! -f "$S/stage" ] || read -r v ids < "$S/stage"; for i in $ids; do [ -z "${DIR[$i]:-}" ] || mine+=("$i"); done
      [ ! -f "$S/backup.ok" ] || cmp -s "$S/backup.txt" <(listing "$B") || { REAL=broken; say "控えが欠けているので、そこからは戻しません（控えは残します）"; return 1; } # 電源が切れると、書いたばかりの物が欠けて残る事がある。欠けた物を本物へ戻さない
      mkdir -p "$S/recovered"; put_back "$S/recovered" "$v" "${mine[@]}" || return 1; drop_backup # 途中で切れた後は、使い回さない
    fi
  fi
  editor_open owner && return 0
  for i in "${ALL[@]}"; do
    pick "$i"; if [ -f "$K/placed" ] && [ ! -f "$K/built" ]; then drop_new
    elif [ -f "$K/stained" ] && ! sent "$i"; then # 汚れたままの着。覚えた形のままなら、消さずに移して外す。本人の手が入っていれば残す
      if [ "$(area)" = "$(cat "$K/stained")" ]; then drop_new keep && say "$i: 段が途中で止まり、戻さないままになっていたので、外しました（送る時は、組み立て直す）"; else rm -f "${K:?}/stained"; fi
    else settle; fi
  done
  return 0
}
half_done() { # 片付いていない段があるか
  local i; if [ -e "$S/stage" ] || [ -e "$S/backup.ok" ] || [ "$(marked placed)" != "$(marked built)" ]; then return 0; fi
  for i in $(marked stained); do sent "$i" || return 0; done; return 1
}

# ---- 本物のプロジェクトを開く段
tidy_log() { # $1→$2。ライセンスの行は、失敗の理由だけを値を伏せて残す。メールと長い値も伏せる
  [ -f "$1" ] || return 0
  sed -E -e '/licens|entitlement|serial number|machine ?(id|binding)|access ?token|session ?id/I{/error|fail|invalid|expired|mismatch|unable|no valid|not (found|active|valid)/I!d;s/[[:alnum:]_.+\/=-]*[0-9][[:alnum:]_.+\/=-]{4,}/<…>/g}' \
    -e 's/[[:alnum:]._%+-]+@[[:alnum:]-]+\.[[:alnum:].-]+/<…>/g' -e 's/[[:alnum:]_+=-]{40,}/<…>/g' "$1" > "$2"; rm -f "${1:?}"
}
tools() { cat "$HERE/HitohakoStage.cs" "$HERE/HitohakoRetsu.cs" | sha256sum | cut -c1-64; } # 検査の道具の版
place() { # $1=段 $2…=着。一式（組み立ての段だけ）と道具を置く。着ごとの道具は、名前空間の行と、入れ物の名前だけを替えた写し。更新と読むだけの段は、どの着の写しでも同じなので1つだけ
  local v=$1 i d f kit="$S/kit/hitohako"; shift; mkdir -p "$TOOL/Editor" || return 1
  for i in "$@"; do
    d=${DIR[$i]:?}; f="$TOOL/Editor/HitohakoStage_$d.cs"
    if [ "$v" = build ]; then echo "$SHA" > "$M/$i/placed"; tools > "$M/$i/by"; cp -R "$kit/$d" "$kit/$d.meta" "$SRC/Assets/" && touch "$M/$i/placed" || return 1; elif [ "$i" != "$1" ]; then continue; fi
    sed -e "s/^using Kit = .*/using Kit = $d;/" -e "s/^public static class HitohakoStage\$/&_$d/" "$HERE/HitohakoStage.cs" > "$f" && grep -qx "using Kit = $d;" "$f" && grep -qx "public static class HitohakoStage_$d" "$f" || return 1
  done
  cp "$HERE/HitohakoRetsu.cs" "$HERE/HitohakoUpdate.cs" "$HERE/HitohakoLine.cs" "$TOOL/Editor/"
}
look_again() { # $1=段 $2…=着。置いた後、開く直前の見直し → 0 開いてよい / 2 本人が先 / 4 許可が変わった
  local v=$1 i t=$'\t' re; re="^Assets/HitohakoUpdate(/|\\.meta$t)"; shift; [ "$v" != build ] || for i in "$@"; do re+="|^Assets/${DIR[$i]}(/|\\.meta$t)"; done
  now_seen | LC_ALL=C grep -avE "$re" | cmp -s - "$S/backup.seen" || { say "$v: 控えの後に変わった物があるので、開かずに、置いた物を外してやり直します"; return 2; }
  editor_open owner && { say "$v: 控えの後にご本人の Unity が開いたので、始めません"; return 2; }
  wanted || { say "$v: 許可が変わったので、開きません"; return 4; }
}
unplace() { # $1=段 $2…=着。まだ Unity を起こしていないので、置いた物を外すだけ（控えからは戻さない）。本人の Unity が開いていたら、一式は消さずに移す
  local v=$1 i keep=''; shift; untool; editor_open owner && keep=keep; [ "$v" != build ] || for i in "$@"; do pick "$i"; drop_new $keep; done; drop_backup
}
publish() { # $*=この段の着。まとめて開いている間に、結果の出た着の分を先に置く
  local i; [ $# -gt 1 ] || return 0
  for i in "$@"; do [ -s "$O/build/$i/end" ] && [[ "$OUTED" != *" $i "* ]] || continue; tar -C "$S/res" -cf "$S/out/.result" "$TAG/build/$i" && mv -f "$S/out/.result" "$S/out/$TAG-$i.tar" && OUTED+="$i " && say "${TITLE[$i]}: $(head -n1 "$O/build/$i/end")" && status; done
}
stage() { # $1=build | update | verify $2…=着 → 0 最後まで流れて、前からあったファイルも戻った / 1 そうならなかった / 2 本人の Unity が先なので、まだ始めていない / 3 始められない / 4 許可が変わったので、まだ始めていない
  local v=$1 L="$O/$1" batch=() pid t shown=0 n f r titles last='' gone=0 off='' first=0; shift; OUTED=' '; BROKE=
  [ "$v" = build ] && batch=(--batchmode)
  rm -rf "${L:?}" "${S:?}/out/gate.png" "${S:?}/out/gate.png.sdk.png"; mkdir -p "$L"; [ -x "$EDITOR_BIN" ] || { say "$v: Editor の置き場所が無い"; return 3; }
  editor_open owner && { say "$v: ご本人の Unity が開いているので始めません"; return 2; }
  for f in "$TOOL" "$TOOL.meta"; do [ ! -e "$f" ] || { say "$v: 道具の置き場所に別の物があるので始めません: ${f#"$SRC/"}"; return 3; }; done
  [ "$(df -B1 --output=avail "$W" | tail -n1)" -gt "${HANEI_MIN_FREE:-21474836480}" ] || { say "$v: 空きが 20GB より少ないので始めません（戻していない控え: $(kept_size)）"; return 3; }
  say "$v: 始める前の控えを取っています（$*）"; backup; n=$?
  if editor_open owner; then drop_backup; say "$v: 控えを取る間にご本人の Unity が開いたので、始めません"; return 2; fi # まだ何も置いていないので、控えは要らない
  case $n in 0) ;; 2) drop_backup; say "$v: 控えを取る間に変わった物があるので、始めません"; return 2 ;; *) drop_backup; say "$v: 控えを取れないので始めません"; return 3 ;; esac
  put_file "$S/stage" <<< "$v $*" && place "$v" "$@" || { say "$v: 道具を置けないので始めません"; unplace "$v" "$@"; return 3; } # 段の印が先。印が無ければ、untool は道具を外さない
  look_again "$v" "$@"; n=$?; [ $n = 0 ] || { unplace "$v" "$@"; return $n; }
  [ -z "$ONCE" ] || : > "$ONCE"; rm -f "${S:?}/closed" "${S:?}/after.first" "${S:?}/after.diff" # 「閉じた時刻」は、起こす時まで消さない
  say "$v: 編集用のプロジェクトを開いています（$*）"; t=$SECONDS
  ( export "${MARK?}" HITOHAKO_OUT="$L" HITOHAKO_STATE="$M" HITOHAKO_SETS="$SETS" HITOHAKO_IDS="$*" HITOHAKO_FOLLOW="$S/kit/hitohako/follow.tsv" HITOHAKO_PLANS="$PLANS"
    exec vrchat-unity-vgl unity --non-interactive open "$SRC" --editor-path "$EDITOR_BIN" --build-target StandaloneWindows64 --wait "${batch[@]}" --args "-logFile $L/editor.raw -executeMethod HitohakoRetsu.${v^}" ) > "$L/cli.raw" 2>&1 &
  pid=$!
  while :; do
    n=$(wc -l 2>/dev/null < "$L/ui.txt" || echo 0); [ "$n" -gt "$shown" ] && { sed -n "$((shown + 1)),${n}p" "$L/ui.txt" | while IFS= read -r l; do say "$l"; done; shown=$n; }
    [ -f "$L/end" ] && break
    [ "$v" != build ] || publish "$@"
    # 同じプロジェクトは、先に開いた方しか使えない（Unity が断る）。だから、道具が動き始めた後は、本人は開けず、保存もできない。道具がまだ動いていない（ui.txt に1行も無い）間に本人の Unity が開いたら、譲る。こちらの Unity が残した手伝いと取り違えないよう、3回続けて見えた時だけ
    if [ "$n" = 0 ] && editor_open owner; then first=$((first + 1)); [ $first -ge 3 ] && break; else first=0; fi
    for f in gate.png gate.png.sdk.png; do [ -s "$L/$f" ] && [ ! -e "$S/out/$f" ] && cp "$L/$f" "$S/out/.gate" && mv -f "$S/out/.gate" "$S/out/$f"; done # 案内の窓と、SDK の窓の写し。待っている間に、担当が受け口で見る
    if kill -0 "$pid" 2>/dev/null || editor_open ours; then gone=0; else gone=$((gone + 1)); fi; [ $gone -ge 3 ] && break
    # 窓の題だけを記録する（中身は見ない）。知らない確認の窓で止まった時に分かるように
    titles=$(xdotool search --onlyvisible --class '^Unity$' getwindowname %@ 2>/dev/null | cut -c1-80 | sort -u | tr '\n' '|'); [ "$titles" != "$last" ] && { last=$titles; echo "hanei[$ME]: 窓 $titles"; }
    [ "$v" = build ] && [ $((SECONDS - t)) -ge "${HANEI_BUILD_SECONDS:-7200}" ] && { say "$v: 時間がかかりすぎたので止めます"; break; }
    [ "$v" != build ] && [ "$n" = 0 ] && [ $((SECONDS - t)) -ge "${HANEI_BOOT_SECONDS:-3600}" ] && { say "$v: 道具が動き始めないので止めます"; break; } # 道具は、動いたらすぐ1行書く
    # 道具は、Unity が動いている間は、1分ごとに alive を書き直す（本人を待っている間も）。3時間書き直されなければ、Unity が固まっている。送信中の印は残すので、次は読むだけになる
    [ "$v" != build ] && [ "$n" != 0 ] && [ $(($(date +%s) - $(stat -c %Y "$L/alive" 2>/dev/null || date +%s))) -ge "${HANEI_HANG_SECONDS:-10800}" ] && { say "$v: Unity が固まっているようなので止めます"; break; }
    if ! wanted; then # 送信中の着が終わるまでは閉じない。道具は stop を見て、次の着を始めずに終わる
      touch "$L/stop"; off=${off:-$SECONDS}; [ "$v" = update ] && { [ -n "$(unsure)" ] || [ $((SECONDS - off)) -lt "${HANEI_GRACE:-120}" ]; } || break
    fi
    sleep "$TICK"
  done
  for ((n = 0; n < 60; n++)); do kill -0 "$pid" 2>/dev/null || editor_open ours || break; [ -f "$L/end" ] || break; sleep 1; done
  shut; pkill -f -- "-logFile $L/editor.raw" 2>/dev/null; wait "$pid" 2>/dev/null; untool
  # 3回続けて見えて譲った時は、いま閉じていても（こちらが閉じている間に、保存して閉じた）戻さない
  if [ $first -ge 3 ] || { [ $first -gt 0 ] && editor_open owner; }; then say "$v: ご本人の Unity が先に開いたので、こちらは閉じて待ちます"; stain; set_aside; return 2; fi
  tidy_log "$L/editor.raw" "$L/editor.log"; tidy_log "$L/cli.raw" "$L/cli.txt"; [ "$v" != build ] || publish "$@"
  r=0; [ -s "$L/end" ] || { r=1; lost "$v" "Unity が途中で終わった（$((SECONDS - t))秒）" > "$L/end"; }
  put_back "$L" "$v" "$@" || { r=1; BROKE=1; echo broken >> "$L/end"; } # 戻せなくても、結果の行は書く（送ったかもしれない体を隠さない）
  say "$v の結果（$*）: $(head -n1 "$L/end")${BROKE:+。前からあったファイルを、控えから戻せなかった}"; return $r
}
ready() { # いま見ている着を、これから組み立ててよいか。済んでいても、検査の道具（by。表紙もこれが撮る）が前と違えば、外して組み立て直す
  local f
  if [ -f "$K/built" ]; then
    [ "$(cat "$K/by" 2>/dev/null)" = "$(tools)" ] && { say "$CUR: もう組み立てて検査してあります"; return 1; }
    ! has "$CUR" sending && [ "$(made)" = "$(cat "$K/built")" ] && drop_new || { say "$CUR: 前に組み立てた物に手が入っているか、もう送っているので、作り直しません"; return 1; }
  fi
  for f in "$AVATAR" "$AVATAR.meta" "$NEW_SCENE" "$NEW_SCENE.meta" "${NAME}Shots"; do [ ! -e "$SRC/$f" ] || { say "$CUR: 同じ場所に別の物があるので始めません: $f"; return 1; }; done
}
adopt() { # $1=結果のファイルの名前。いま見ている着が合格していれば、「検査が済んだ着」にする
  local v d="$O/build/$CUR" pic="$O/build/$CUR/shots/00_hyoushi.png"
  [[ "$(head -n1 "$d/end" 2>/dev/null)" == ok* ]] && ! touched && [ -s "$SRC/$NEW_SCENE" ] && [ -s "$pic" ] && cp -p "$SRC/$NEW_SCENE" "$K/scene.unity" && cp "$pic" "$K/thumb.png" && sync "$K/scene.unity" "$K/thumb.png" && echo "$1" > "$K/from" && v="$(made)" && put_file "$K/built" <<< "$v" # 数え終わってから印を置く
}
pack() { # $1=名前 $2…=tar に渡す物。結果をまとめて、受け口が見せる場所へ置く → 1 置けなかった（中身は残っている）
  tar -C "$S/res" "${@:2}" -cf "$S/out/.result" "$TAG" && sync "$S/out/.result" && mv -f "$S/out/.result" "$S/out/$1.tar" && rm -rf "${O:?}"
}
surely() { # $*=結果をまとめる命令。できない間（空きが無い など）は、その依頼を流し終わった事にせず、間をあけてやり直す。許可が終わればやめる（送った結果は、回の終わりに渡す）
  until "$@"; do rm -f "${S:?}/out/.result"; wanted || return 1; state "${STATE%% *}" "結果をまとめられないので、1分おきにやり直します（空きを見てください）"; sleep "${HANEI_AGAIN:-60}"; done
}
pack_send() { # 計画と、計画ごとの送った印と結果も入れて、まとめる
  local i; mkdir -p "$O/send" || return 1; [ ! -f "$PLANS" ] || cp "$PLANS" "$O/plans.json" || return 1
  for i in "${PID[@]}"; do [ ! -d "$N/$i" ] || cp -R "$N/$i" "$O/send/" || return 1; done; pack "$TAG"
}
do_build() { # $1=依頼の番号 $2…=残りの着。1回に、まとめて1回か、1着だけを流す（次の前に、許可と本人の Unity をもう一度見る）
  local n=$1 i r name todo=() left=() out=() alone=1; shift
  for i in "$@"; do pick "$i"; ready && todo+=("$i"); done; [ ${#todo[@]} -gt 0 ] || { fin "$n"; return 0; }
  put_file "$S/now" <<< "$n build ${todo[*]}"
  if [ ${#todo[@]} -gt 1 ] && [ "$TOGETHER" = true ] && [ ! -e "$S/together-$n" ]; then alone=; TAG=$n; ONCE="$S/together-$n" # まとめて開くのは、許可に書いた時の、1つの依頼に1回だけ
  else left=("${todo[@]:1}"); todo=("${todo[0]}"); TAG="$n-${todo[0]}-hitori"; fi
  O="$S/res/$TAG"; rm -rf "${O:?}"; mkdir -p "$O"
  state build "$(for i in "${todo[@]}"; do printf '「%s」' "${TITLE[$i]}"; done)を組み立てて検査しています（ほかの場面は変えません）。終わるまで Unity を開かないでください"
  stage build "${todo[@]}"; r=$?; [ $r != 2 ] || [ -z "$ONCE" ] || rm -f "${ONCE:?}"; ONCE= # 始まっていなければ、まとめて開いた1回には数えない
  case $r in 2 | 4) for i in "${todo[@]}"; do pick "$i"; drop_new keep; done; rm -rf "${O:?}"; return $r ;; esac # 本人が先に開いたプロジェクトの中なので、消さずに移す
  for i in "${todo[@]}"; do
    pick "$i"; name=$TAG; [ -n "$alone" ] || name+="-$i"; if [ $r = 0 ] && adopt "$name.tar"; then continue; fi
    [ $r = 3 ] || { drop_new; say "$i: 組み立てと検査が終わらなかったので、この着だけを外しました"; }; [ -n "$alone" ] || left+=("$i")
  done
  for i in $OUTED; do out+=("--exclude=$TAG/build/$i"); done; surely pack "$TAG" "${out[@]}"
  if [ $r = 3 ] || [ -n "$BROKE" ] || [ ${#left[@]} = 0 ]; then fin "$n"; else put_file "$S/now" <<< "$n build ${left[*]}"; fi # 始められない・戻せない時は、残りの着も同じなので止める
  return 0
}
do_update() { # 結果がまだ無い着を、全部まとめて。1着でもそろっていなければ、どの着も送らない
  local i r go=() bad=0 doubt; i="$(stray | xargs)"; [ -z "$i" ] || { say "いまの計画に無い送信の結果が、分からないままです。どの着も送りません: $i"; return 1; }
  read -ra doubt <<< "$(unsure)"
  if [ ${#doubt[@]} = 0 ]; then
    for i in "${ALL[@]}"; do
      pick "$i"
      if [ "$(action "$i")" = "done" ]; then say "$i: この計画の分は済んでいます。もう送りません: $(tr '\t' ' ' < "$N/${PID[$i]}/result")"; continue
      elif [ ! -f "$K/built" ] || [ ! -s "$K/thumb.png" ]; then say "$i: 検査が済んでいないので送れません"; bad=1
      elif [ "$(made)" != "$(cat "$K/built")" ]; then say "$i: 検査の後に、場面か形・材質が変わっているので送れません"; bad=1; fi
      go+=("$i")
    done
  fi
  case "$(send_plan "$(yn test ${#doubt[@]} -gt 0)" "$(yn test $bad = 0)" "$(yn test ${#go[@]} -gt 0)")" in
    verify)
      say "前の送信の結果が分からない着があるので、サーバーを読むだけにします（どの着も送りません）: ${doubt[*]}"
      stage verify "${doubt[@]}"; r=$?; for i in "${doubt[@]}"; do pick "$i"; settle; done; return $r ;;
    update) stage update "${go[@]}" ;;
    stop) say "そろっていない着があるので、どの着も送りません"; return 1 ;;
    none) say "送る着はありません" ;;
  esac
}
run_request() { # $1=依頼 → 2 本人の Unity が先 / 4 許可が変わった（どちらも、依頼は残っている）
  local n v ids r; read -r n v ids <<< "$1"; n=$((10#$n)); v=${v:-build}; PLAN="$n $v${ids:+ $ids}"
  # shellcheck disable=SC2086 # 着の並び
  if ! ids="$(in_order $ids)"; then say "依頼「$PLAN」: 決めた着ではない物があるので、何もしません"; fin "$n"; return 0; fi
  if [ "$v" = owari ]; then
    if [ -n "$(unsure)" ]; then say "依頼「$PLAN」: 送信の成否が分からない体があるので、まだ終われません: $(unsure)"; else : > "$S/owari"; fi; fin "$n"; return 0
  fi
  recover || { fin "$n"; return 0; }; sweep
  # shellcheck disable=SC2086 # 着の並び
  if [ "$v" = build ]; then do_build "$n" $ids; return; fi
  TAG=$n; O="$S/res/$TAG"; rm -rf "${O:?}"; mkdir -p "$O"; state update "いまの${#ALL[@]}体を更新する用意をしています。ご本人の操作が要る時は、ここに書きます"
  do_update; r=$?; case $r in 2 | 4) rm -rf "${O:?}"; return $r ;; esac
  surely pack_send; fin "$n"
}
give_way() { # 本人の Unity が閉じて、決めた時間がたつまで待つ
  local calm=$SECONDS; state yield "Unity が開いているので、閉じるまで待ちます"; stain; set_aside
  while wanted && [ $((SECONDS - calm)) -lt "$QUIET" ]; do editor_open owner && calm=$SECONDS; sleep "$TICK"; done
}
owari() { # 回を終える → 1 まだ片付いていない（時間をおいて、もう一度呼ばれる）
  local i mada=''; state owari "この回を終えます。前からあったファイルを始める前と同じにして、送らなかった着を外します"
  recover || { state owari "戻せない物か、読めない物があるので、まだ片付きません（記録を見てください）"; return 1; }; sweep
  for i in "${ALL[@]}"; do # 送らなかった着（前のままだった着も）を外す。送った着・送ったか分からない着・本人の手が入った着は残す
    pick "$i"; if unsettled; then mada=1; continue; fi; [ -f "$K/built" ] && [ ! -f "$K/stained" ] && ! sent "$i" || continue # 汚れたままの着は、本人の Unity が閉じた後に recover が外す
    [ "$(made)" = "$(cat "$K/built")" ] || { say "$i: 検査した後に中身が変わっている（ご本人の手が入った）ので、残します"; continue; }
    if editor_open owner; then mada=1; else drop_new && say "$i: 送らなかったので外しました" || mada=1; fi
  done
  ! half_done && [ -z "$mada" ] || { state owari "ご本人の Unity が開いているか、戻せない物があるので、まだ片付きません"; return 1; }
  drop_backup; pkill -f "tail -n 4 -F $S/progress.txt" 2>/dev/null
  [ ! -e "$KEPT" ] || say "戻していない控えがあります: ${KEPT#"$W/"}（$(kept_size)）"
  TAG=owari; O="$S/res/$TAG"; rm -rf "${O:?}"; pack_send && hand_over || { state owari "結果をまとめられないので、まだ終われません（空きを見てください）"; return 1; } # 台帳を締めるための結果は、どう終わっても、ここで渡す
  state owari "片付けました（送った着と場面は残します）" # 受け口は、この文の頭で、終わった事を知る
}

main() {
  local r
  if [ -n "${DISPLAY:-}" ] && ! pgrep -f "tail -n 4 -F $S/progress.txt" >/dev/null; then
    touch "$S/progress.txt"; (for _ in 1 2 3 4 5 6; do xterm -fa 'Noto Sans Mono CJK JP' -fs 11 -geometry 96x4-10-10 -title "ひとはこの検査と更新" -e tail -n 4 -F "$S/progress.txt" && break; sleep 5; done) >/dev/null 2>&1 &
  fi
  recover && sweep
  while [ $((EPOCHSECONDS - ${HANEI_BORN:-0})) -lt "${HANEI_START:-120}" ]; do state wait "Pod が立ち上がったばかりなので、ご本人の Hub が立ち上がるのを待っています"; wanted || exit 0; sleep "$TICK"; done
  while :; do
    r="$(request)"; wanted && [ "$TRY" -le "$MYTRY" ] || exit 0 # 依頼を先に読む（依頼より後に入った許可を、見落とさない）
    case "$(next_action "$(yn editor_open owner)" "$(yn kit_ready)" "$(yn test -n "$r")")" in
      yield) give_way; continue ;;
      kit) [ $SECONDS -lt "$AGAIN" ] || { FULL=; take_plans && continue; [ -f "$S/kit/.ok" ] || { take_kit && continue; }; }; state kit "${FULL:-一式と計画が届くのを待っています（担当がクラスタの中で置きます。ご本人の操作はいりません）}" ;;
      run) run_request "$r"; [ $? != 2 ] || give_way; [ "$(request)" != "$r" ] || sleep "$TICK"; continue ;; # 先に開いた本人が、もう閉じていても、同じだけ待つ。流し終わった番号を書けない時（空きが無い など）も、間をあけて繰り返す
      idle) state idle "頼まれた分は流し終わりました。次の依頼を待っています" ;;
    esac
    sleep "$TICK"
  done
}
shut; load_plans; [ -e "$S/backup.ok" ] || drop_backup # 前の起動の残り。戻し終わっている控えは、使い回さない
case "${1:-}" in kataduke) recover && ! half_done; exit ;; owari) owari; exit ;; *) main ;; esac
