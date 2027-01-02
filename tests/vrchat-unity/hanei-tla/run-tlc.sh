#!/usr/bin/env bash
# BOXP-1548: Hanei.tla を、仕様どおりの版と、決まりを1つずつ抜いた版で TLC にかけ、性質ごとの結果 (ok / violated) が expected.tsv と同じかを見る。
# 期待する結果（どの決まりを抜くと、どの性質が破れるか）は、仕様から先に書いた。ok と書いた性質は1回にまとめて、violated と書いた性質は1つずつ流す。
# bad-drop-send で Cleared も破れるのは、送った印を消すと、送った着が「送っていない着」に見えて残るから。bad-late-recover で KeepsEdits が破れないのは、「閉じた時刻」が Pod の落ちた時なので、片付けが遅れても、その間に直した物は戻さないから。
# CI の必須の検査ではない（手元で回す。2コアで3分ほど）。
#   TLA2TOOLS_JAR=/path/to/tla2tools.jar [JAVA=/path/to/java] [JOBS=2] [MAXGIT=2 MAXCRASH=1 MAXEDIT=1 MAXEXTEND=1] ./run-tlc.sh（後の4つは、git の変更・Pod の落ち・本人の直し・期限の延ばしの回数）
# tla2tools.jar は v1.7.4 (sha256 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88)。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
export JAVA="${JAVA:-java}" jar="${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR to tla2tools.jar}"
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  ${jar}" | sha256sum -c --quiet - || { echo "tla2tools.jar sha256 mismatch" >&2; exit 2; }
out="$(mktemp -d)"; export out
trap 'rm -rf "${out}"' EXIT
# 名前 SamePlan Recheck LookAgain ClosedLate Detect RecoverFirst MarkUsed EndsExpired KeepSend SettleLater HandOver PodClose StainLater
variants='spec              FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
spec-same-plan    TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-no-recheck    FALSE FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-no-look-again FALSE TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-closed-early  FALSE TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-stale-backup  FALSE TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-late-recover  FALSE TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-no-used       FALSE TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE
bad-drop-send     TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE
bad-never-ends    FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE  TRUE  TRUE
bad-settle-once   FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE  TRUE
bad-no-handover   TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE  TRUE
bad-late-close    FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE TRUE
bad-forget-stain  FALSE TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  TRUE  FALSE'
one() { # 名前 性質（まとめる時は + でつなぐ） 値…
  local name=$1 props=${2//+/ } kind=INVARIANTS log="${out}/$1.$2.out" cfg="${out}/$1.$2.cfg" result p; [ "$props" = Settles ] && kind=PROPERTIES
  printf 'SPECIFICATION Spec\n%s %s\nCONSTANTS\n  MaxGit = %s\n  MaxCrash = %s\n  MaxEdit = %s\n  MaxExtend = %s\n  SamePlan = %s\n  Recheck = %s\n  LookAgain = %s\n  ClosedLate = %s\n  Detect = %s\n  RecoverFirst = %s\n  MarkUsed = %s\n  EndsExpired = %s\n  KeepSend = %s\n  SettleLater = %s\n  HandOver = %s\n  PodClose = %s\n  StainLater = %s\n' \
    "$kind" "$props" "${MAXGIT:-2}" "${MAXCRASH:-1}" "${MAXEDIT:-1}" "${MAXEXTEND:-1}" "$3" "$4" "$5" "$6" "$7" "$8" "$9" "${10}" "${11}" "${12}" "${13}" "${14}" "${15}" > "$cfg"
  mkdir -p "${out}/tmp-$name-$2" # TLC は標準の部品を一時の置き場へ広げる。同時に流すとぶつかるので分ける
  "${JAVA}" -XX:+UseSerialGC -Xmx2g "-Djava.io.tmpdir=${out}/tmp-$name-$2" -cp "${jar}" tlc2.TLC -workers 1 -deadlock -metadir "${out}/meta-$name-$2" -config "$cfg" Hanei.tla > "$log" 2>&1 || true
  if grep -qE 'is violated|Temporal properties were violated' "$log"; then result=violated; elif grep -q 'No error has been found' "$log"; then result=ok; else result=error; tail -n 20 "$log" >&2; fi
  for p in $props; do printf '%s\t%s\t%s\n' "$name" "$p" "$result"; done; [ -z "${KEEP_LOG:-}" ] || cp "$log" "${KEEP_LOG}/"
}
export -f one
while read -r name flags; do
  awk -F'\t' -v n="$name" -v f="$flags" '$1 == n { if ($3 == "violated" || $2 == "Settles") print n, $2, f; else all = all (all ? "+" : "") $2 } END { print n, all, f }' expected.tsv
done <<< "$variants" | xargs -P "${JOBS:-2}" -L 1 bash -c 'one "$@"' _ | LC_ALL=C sort > "${out}/actual.tsv"
cat "${out}/actual.tsv"; diff -u expected.tsv "${out}/actual.tsv"
