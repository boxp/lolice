#!/bin/bash
# 本人の Unity（unity-editor の Pod）の横で、ひとはこの反映の許可を待つ、常駐の台本（BOXP-1548）。ふだんは何もしない。
# 仕様: Obsidian vault Projects/hitohako-3d/vrchat-standing-reflection-spec.md。2節の2つの表が、下の yousu と tsugi。
# - 許可は、git の kyoka.json 1枚。本人が対象と版を言って承認した時に、道具 scripts/vrchat-unity/hanei/kyoka.bb が作る、1回限りの物。手で書かない。
# - 許可が open の間だけ、回（$H/kai/<番号>/）を作り、始めた時の写し（code/kai.sh）を流す。終わりは、使い終わりの印（$H/used/<番号>）を付けてから片付ける。印のある許可は、git を戻しても、Pod を作り直しても動かない。
# - ops/run.sh の最後から、繰り返し呼ばれる。この ConfigMap は名前が変わらないので、直しても Pod は作り直されない。自分の中身が変わったら終わる（呼び出し元が、新しい物を起こす）。
# - run.sh kataduke … 前の回が途中で切れていたら、その段の片付けだけをして終わる（ほかの一回限りの仕組みより先に呼ぶ）。片付かなければ 1 で終わる。
# - VRChat へ送る操作と、権利の確認は、本人だけがする。ここにも kai.sh にも、代わりに押す物も、ログインに触る物も無い。

yn() { if "$@"; then echo yes; else echo no; fi; }
put_file() { cat > "$1.new" && sync "$1.new" && mv -f "$1.new" "$1"; } # $1=控えの場所 標準入力=中身。書く途中で落ちても（空きが無くなっても・電源が切れても）、書きかけの物が残らないように、書き終えてから置く
kazu() { local n; n="$(cat "$1" 2>/dev/null)"; [[ "$n" =~ ^[0-9]{1,3}$ ]] && echo "$((10#$n))" || echo 0; } # $1=番号の控え。無い・読めない時は 0
yousu() { # 読めて形がよい none 使い終わりの印がある 同じ番号で中身が違う 期限より前 期限が72時間以内（yes/no）→ 許可の様子
  if [ "$1" != yes ]; then echo broken; elif [ "$2" = yes ]; then echo none; elif [ "$3" = yes ]; then echo used; elif [ "$4" = yes ]; then echo broken
  elif [ "$5" != yes ]; then echo expired; elif [ "$6" != yes ]; then echo broken; else echo open; fi
}
tsugi() { # 許可の様子 残っている回（none・same・other） 送信の成否が分からない体がある 依頼 owari を受けた（yes/no）→ 次にする事
  case "$1/$2/$3/$4" in
    open/none/*) echo begin ;; */none/*) echo rest ;;
    broken/*) echo hold ;; expired/same/yes/*) echo hold ;;
    open/same/*/no) echo go ;; *) echo end ;;
  esac
}
kyoka() { jq "${@:2}" -L "$HERE" "import \"kyoka\" as k; $1"; } # $1=許可に当てる式
in_doubt() { # $1=回。その回の計画に、「送信中」の印があって「結果」が無い物があるか
  local p; while IFS= read -r p; do [ -e "$H/send/$p/sending" ] && [ ! -e "$H/send/$p/result" ] && return 0; done < <(jq -r '.plans[].planId' "$H/kai/$1/plans.json" 2>/dev/null); return 1
}
look() { # 許可を読む（中身が前と同じ間は、読み直さない）→ V（様子） ID UNTIL TRY WHY（合わない所）
  local doc a b c changed=no now=$EPOCHSECONDS; doc="$(cat "$LIVE/kyoka.json" 2>/dev/null)"
  if [ "$doc" != "${DOC-まだ読んでいない}" ]; then
    DOC=$doc; ID=; UNTIL=0; TRY=0; CORE=; KIND=; a=; IFS=$'\t' read -r KIND a b c < <(kyoka 'k::yomu' -rs 2>/dev/null <<< "$doc")
    case "$KIND" in yes) ID=$a; UNTIL=$b; TRY=$c; CORE="$(kyoka 'k::kaku' -Sc <<< "$doc")" ;; none) ID=none ;; *) KIND=no; BAD=${a:-読めない} ;; esac
  fi
  if [ "$KIND" = yes ] && [ -f "$H/kai/$ID/kyoka.json" ]; then
    [ "${BEGAN_ID-}" = "$ID" ] || { BEGAN_ID=$ID; BEGAN="$(kyoka 'k::kaku' -Sc < "$H/kai/$ID/kyoka.json")"; }
    [ "$CORE" = "$BEGAN" ] || changed=yes
  fi
  V="$(yousu "$(yn test "$KIND" != no)" "$(yn test "$KIND" = none)" "$(yn test -e "$H/used/$ID")" "$changed" "$(yn test "$now" -lt "$UNTIL")" "$(yn test "$UNTIL" -le $((now + 259200)))")"
  WHY=; [ "$V" != broken ] || { WHY="期限が72時間より先"; [ $changed = no ] || WHY="同じ番号のまま、期限と try のほかが替わっている"; [ "$KIND" != no ] || WHY=$BAD; }
}
decide() { # → D（次にする事） OWN（残っている回。いまの許可と違う番号の物が先）
  local d had=none; look; OWN=
  for d in "$H"/kai/*/kyoka.json; do [ -f "$d" ] || continue; d=${d%/kyoka.json}; OWN=${d##*/}; had=same; [ "$OWN" = "$ID" ] || { had=other; break; }; done
  D="$(tsugi "$V" "$had" "$(if [ "$V" = expired ]; then yn in_doubt "$OWN"; else echo no; fi)" "$(yn test -e "$H/kai/$OWN/owari")")" # 成否が分からない体を見るのは、期限が来た時だけ
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; LIVE=$HERE; W="${VRCHAT_UNITY_WORK:-/work}"; H="$W/.ops/hanei"
REST="${HANEI_REST:-15}"; RETRY="${HANEI_RETRY:-600}"; BORN=$EPOCHSECONDS; SAID=; NEXT=0; SELF="$(cksum < "$LIVE/run.sh")"

say() { [ "$SAID" = "$*" ] || echo "hanei: $*"; SAID="$*"; } # 同じ事は、続けて書かない
kai() { HANEI_LIVE="$LIVE" HANEI_BORN="$BORN" /bin/bash "$H/kai/$1/code/kai.sh" "${@:2}"; } # $1=回 $2=する事（無ければ流す）
copy_code() { # $1=回。いまの台本の写しを取る。置き場が途中で付け替わっても1つの版でそろうように、付け替わる先の本当の場所から写す
  local d="$H/kai/$1" src; src="$(readlink -f "$LIVE/kai.sh")"; src=${src%/*}
  rm -rf "${d:?}/.code"; mkdir -p "$d/.code" && cp -L "$src"/* "$d/.code/" && sync "$d/.code/"* && rm -rf "${d:?}/code" && mv "$d/.code" "$d/code"
}
half() { # $1=回。途中で切れた段の残り（道具・控え・組み立て途中の着）があるか
  local d="$H/kai/$1" m; if [ -e "$d/stage" ] || [ -e "$d/backup.ok" ]; then return 0; fi
  for m in "$d"/mark/*/placed; do [ -e "$m" ] && [ ! -e "${m%/placed}/built" ] && return 0; done; return 1
}
strip() { find "$H/kai/${1:?}" -mindepth 1 -maxdepth 1 ! -name out -exec rm -rf {} +; } # $1=回。終わった回の置き場から、結果（out）のほかを外す
mikaishi() { # 始まらないまま期限が来た事を、口の様子に書く。台帳の「結果待ち」を結果なしで消してよいのは、これが出た時だけ（様子が空なだけでは、まだ始まっていないだけかもしれない）
  local d="$H/kai/$ID/out"; [ ! -d "$d" ] || [ -s "$d/status.json" ] || jq -n --arg id "$ID" '{$id, state: "expired", detail: "始まらないまま、期限が過ぎました"}' | put_file "$d/status.json"
}
tidy() { # $1=回。残りがあれば、その段の片付けだけをする。片付かなければ、時間をおいてやり直す
  half "$1" && [ "$EPOCHSECONDS" -ge "$NEXT" ] || return 0
  if kai "$1" kataduke; then NEXT=0; else NEXT=$((EPOCHSECONDS + RETRY)); fi
}
begin() {
  local d="$H/kai/$ID"; mkdir -p "$d/in" "$d/out" && rm -f "${d:?}/out/status.json" && copy_code "$ID" && [ "$(cat "$d/code/kyoka.json")" = "$DOC" ] || { say "回 $ID: 始める用意ができないので、やり直します"; return; }
  put_file "$d/try" <<< "$TRY" && put_file "$d/kyoka.json" < "$d/code/kyoka.json" && say "回 $ID を始めます（期限 $(date -u -d "@$UNTIL" +%FT%TZ)）" # この名前が付いた所から「始めた回」
}
go() {
  local d="$H/kai/$ID" r
  if [ "$TRY" -gt "$(kazu "$d/try")" ]; then copy_code "$ID" && put_file "$d/try" <<< "$TRY" && rm -f "${d:?}/tomari" || return; say "回 $ID: try が $TRY になったので、いまの台本に替えて続けます"; fi
  if [ -e "$d/tomari" ]; then say "回 $ID: 台本が途中で止まりました。元に戻す所だけをして、try を上げた許可が入るまで待ちます"; tidy "$ID"; return; fi
  kai "$ID"; r=$?; case $r in 0 | 130 | 137 | 143) return ;; esac # 外から止められた時は、続きから流し直す
  : > "$d/tomari"; echo "hanei: 回 $ID: 台本の終わり方 $r"; NEXT=0
}
end() {
  local d="$H/kai/$OWN"; mkdir -p "$H/used" && { [ -e "$H/used/$OWN" ] || date -u +%FT%TZ > "$H/used/$OWN"; } || { say "回 $OWN: 使い終わりの印を付けられないので、やり直します"; return; }
  [ "$EPOCHSECONDS" -ge "$NEXT" ] || return 0
  if kai "$OWN" owari && [ -s "$d/out/owari.tar" ]; then NEXT=0; rm -f "${d:?}/kyoka.json"; strip "$OWN"; say "回 $OWN を終えました（結果は3日残します）"; return; fi # owari.tar は、片付けた最後に必ず置かれる（台本の写しが欠けていて、何もせずに終わったのを、終わったとみなさない）。kyoka.json が無くなった所で「終わった回」。途中で切れた分は、rest が外す
  NEXT=$((EPOCHSECONDS + RETRY)); say "回 $OWN: 片付けが終わりません。控えと印を残し、時間をおいて、その時の台本でやり直します。終わるまで、次の許可では始めません"; copy_code "$OWN"
}
hold() {
  if [ "$V" = broken ]; then say "許可の中身が決まりに合いません（$WHY）。回 $OWN は、直るまで待ちます"; else say "回 $OWN: 期限が来ましたが、送信の成否が分からない体があるので、何も始めずに待ちます（期限を延ばすと、サーバーを読むだけから続きます）"; fi
  tidy "$OWN"
}
rest() {
  local d; case "$V" in
    none) say "許可なし。何もしません" ;; used) say "使い終わった許可（$ID）なので、何もしません" ;; expired) say "期限の過ぎた許可（$ID）なので、何もしません"; mikaishi ;;
    *) say "許可の中身が決まりに合いません（$WHY）。何もしません"; return ;;
  esac
  for d in "$H"/kai/*/; do # 終わった回と、始まらなかった回の置き場は、3日たったら外す。受け口が先に作った物かもしれないので（許可の設定が後から届く）、すぐには外さない
    d=${d%/}; [ -d "$d" ] && [ ! -e "$d/kyoka.json" ] || continue
    if [ -n "$(find "$d" -maxdepth 0 -mmin +4320)" ]; then rm -rf "${d:?}"; elif [ -e "$H/used/${d##*/}" ]; then strip "${d##*/}"; fi
  done
}

if [ "${1:-}" = kataduke ]; then
  r=0; for d in "$H"/kai/*/kyoka.json; do [ -f "$d" ] || continue; d=${d%/kyoka.json}; kai "${d##*/}" kataduke || r=1; done; exit $r
fi
while :; do
  decide; case "$D" in begin | go | end | hold | rest) "$D" ;; esac
  [ "$(cksum 2>/dev/null < "$LIVE/run.sh")" = "$SELF" ] || { echo "hanei: 台本が新しくなったので、起動し直します"; exit 0; }
  sleep "$REST"
done
