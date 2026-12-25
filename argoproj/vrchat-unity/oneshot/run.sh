#!/bin/bash
# BOXP-1409 CD-09・CD-10: 1回目の Unity のログから「contentId must」の最初の1文だけを読み、伏せて1行出す。読むだけ。
# 送信の道具は外した。Unity の起動・通信・ファイルの書き込みはしない。
# 仕様: Obsidian vault Projects/kohako-vrchat-companion/okaeri-room-upload-spec.md「今の状態」。
# ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
set -uo pipefail
export LC_ALL=C

# 記号に似せた別の文字を普通の記号に直し、最初の1文で切る。直せない記号は <U+番号>、直せない字があれば 4、壊れた文字コードは 5
plain() {
  perl -e '
    $_ = <STDIN>; utf8::decode($_) or exit 5;
    tr{\x{FF01}-\x{FF5E}}{!-~};
    tr{\x{2044}\x{2215}\x{29F8}\x{2024}\x{037E}\x{02F8}\x{A789}\x{2236}\x{201A}\x{01C3}\x{227A}\x{2039}\x{227B}\x{203A}\x{2217}\x{204E}\x{2223}\x{01C0}\x{2216}\x{29F5}\x{02C6}}
      {///.;:::,!<<>>**||\\\\^};
    s/[\x{2018}\x{2019}\x{2032}\x{02B9}\x{02BC}]/\x27/g; s/[\x{201C}\x{201D}\x{2033}\x{02BA}]/"/g; s/[\x{2010}-\x{2015}\x{2212}]/-/g; s/\x{2026}/.../g;
    s/\e\[[0-9;]*m//g; s/\p{Cf}//g; s/[\s\p{Z}]+/ /g; s/ $//;
    s/(?<!e\.g)(?<!i\.e)([.!?]) .*/$1/;
    s/([^ -~])/my $c = $1; $c =~ m{[\p{P}\p{S}]} ? sprintf("<U+%04X>", ord $c) : exit 4/ge;
    print'
}
pick() { # 標準入力の最初の該当行から、伏せた1文を120字まで出す。無ければ 1、安全を確かめられなければ 2〜5（中身は出さない）
  local s
  s=$(grep -a -m1 -o 'contentId must.*') || return 1
  s=$(plain <<< "$s") || return $?
  s=$(sed -E \
    -e 's#[A-Za-z][A-Za-z0-9+.-]*://[^ ]+#<URL>#g' \
    -e 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<MAIL>/g' \
    -e 's/\b(usr|wrld|avtr|file|prnt|grp|not)_[A-Za-z0-9-]+/\1_<ID>/g' \
    -e 's/\bauth_[A-Za-z0-9-]+/<ID>/g' \
    -e 's/([A-Za-z]+_)?[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}/<ID>/g' \
    -e 's/\b(got|received)\b([: ]+).*/\1\2<VALUE>/I' \
    -e 's/[A-Za-z0-9_-]*[0-9][A-Za-z0-9_-]*/\n&\n/g' <<< "$s" |
    sed -E -e '/^[A-Za-z0-9_-]{20,}$/{/[0-9]/s/.*/<LONG>/}' -e 's/[0-9]{5,}/<NUM>/g' | tr -d '\n')
  [[ "$s" =~ ^contentId\ must\ +[^\ ] ]] || return 2
  [[ "$s" =~ [^\ -~] ]] && return 4
  grep -qiE 'token|cookie|password|secret|bearer|credential|api[ _-]?key|authorization' <<< "$s" && return 3
  echo "${s:0:120}"
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

ONE="$(cd "$(dirname "$0")" && pwd)"
LOG="${VRCHAT_UNITY_WORK:-/work}/.ops/okaeri-upload/okaeri-20261224-2/gui.log"
read_id() { tr -d '[:space:]' 2>/dev/null < "$ONE/id"; }
ID="$(read_id 2>/dev/null)"
[[ "$ID" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || { echo "okaeri: no request"; exit 0; }
say() { echo "okaeri[$ID]: $*"; }

say "読むだけの処理です。送信の道具は入っていません"
if [ -f "$LOG" ] && [ -r "$LOG" ]; then
  text=$(pick < "$LOG"); case $? in
    0) say "1回目の理由の文: $text" ;;
    1) say "1回目のログに該当の文は無い" ;;
    2) say "1回目の理由の文は、続きが空" ;;
    3) say "1回目の理由の文には認証を示す語があるので、中身は出しません" ;;
    4) say "1回目の理由の文には ASCII 以外の字か制御文字があるので、中身は出しません" ;;
    5) say "1回目の理由の文は文字コードが壊れているので、中身は出しません" ;;
    *) say "1回目の理由の文を読む途中で失敗したので、中身は出しません" ;;
  esac
else say "1回目のログが無い（読めない）"; fi

while [ "$(read_id 2>/dev/null)" = "$ID" ]; do sleep "${OKAERI_TICK:-5}"; done # id が変わるか撤去されるまで待つ
if [ -f "$ONE/run.sh" ] && [ -n "$(read_id 2>/dev/null)" ]; then exec /bin/bash "$ONE/run.sh"; fi
say "一回限りの処理が外されたので終わります"
