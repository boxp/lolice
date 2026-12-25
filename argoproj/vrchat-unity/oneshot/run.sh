#!/bin/bash
# BOXP-1409 CD-09: 1回目の Unity のログから「contentId must」の最初の1文だけを読み、伏せて1行出す。読むだけ。
# 送信の道具は外した。Unity の起動・通信・ファイルの書き込みはしない。
# 仕様: Obsidian vault Projects/kohako-vrchat-companion/okaeri-room-upload-spec.md「今の状態」。
# ops/run.sh の最後から呼ばれる。この ConfigMap は名前が変わらないので、直しても消しても Pod は作り直されない。
set -uo pipefail
export LC_ALL=C

pick() { # 標準入力の最初の該当行から、伏せた1文を120字まで出す。無ければ 1、想定外なら 2（中身は出さない）
  local s
  s=$(grep -a -m1 -o 'contentId must.*') || return 1
  s=$(sed -E \
    -e "s/\xe2\x80[\x98\x99]/'/g; s/\xe2\x80[\x9c\x9d]/\"/g; s/\r\$//" \
    -e 's/([.!?]) +[A-Z].*/\1/' \
    -e 's#[A-Za-z][A-Za-z0-9+.-]*://[^ ]+#<URL>#g' \
    -e 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<MAIL>/g' \
    -e 's/([A-Za-z]+_)?[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}/<ID>/g' \
    -e 's/\b(usr|wrld|avtr|file|prnt|grp|not|auth)_[A-Za-z0-9-]+/<ID>/g' \
    -e 's/\b(got|received)\b([: ]+).*/\1\2<VALUE>/I' \
    -e 's/[A-Za-z0-9_-]*[0-9][A-Za-z0-9_-]*/\n&\n/g' <<< "$s" |
    sed -E -e '/^[A-Za-z0-9_-]{20,}$/{/[0-9]/s/.*/<LONG>/}' -e 's/[0-9]{5,}/<NUM>/g' | tr -d '\n')
  [[ "$s" =~ ^contentId\ must\ +[^\ ] ]] || return 2
  [[ "$s" =~ [^\ -~] ]] && return 2
  grep -qiE 'token|cookie|password|secret|bearer|credential|api[ _-]?key|authorization' <<< "$s" && return 2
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
    *) say "1回目の理由の文は形が想定外なので、中身は出しません" ;;
  esac
else say "1回目のログが無い（読めない）"; fi

while [ "$(read_id 2>/dev/null)" = "$ID" ]; do sleep "${OKAERI_TICK:-5}"; done # id が変わるか撤去されるまで待つ
if [ -f "$ONE/run.sh" ] && [ -n "$(read_id 2>/dev/null)" ]; then exec /bin/bash "$ONE/run.sh"; fi
say "一回限りの処理が外されたので終わります"
