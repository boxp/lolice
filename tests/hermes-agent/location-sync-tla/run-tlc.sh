#!/usr/bin/env bash
# BOXP-1198: LocationSync.tla を、実装どおりの版と意図的に壊した版で性質ごとに TLC にかけ、
# 結果 (ok / violated) を expected.tsv と比べる。CI の必須 check ではない (lolice の TLA+ は手元で回す)。
#   TLA2TOOLS_JAR=/path/to/tla2tools.jar [JAVA=/path/to/java] ./run-tlc.sh
# tla2tools.jar は v1.7.4 (sha256 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88)。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
JAVA="${JAVA:-java}"
jar="${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR to tla2tools.jar}"
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  ${jar}" | sha256sum -c --quiet - || { echo "tla2tools.jar sha256 mismatch" >&2; exit 2; }
out="$(mktemp -d)"
trap 'rm -rf "${out}"' EXIT
# 版: 名前 UseRev PreSync FreshResend
variants=(
  "impl             TRUE  TRUE  TRUE"
  "bad-no-rev       FALSE TRUE  TRUE"
  "bad-no-presync   TRUE  FALSE TRUE"
  "bad-stale-resend TRUE  TRUE  FALSE"
)
props=(TypeOK TurnAfterOffReadsNothing OffIsBounded NeverReadable)
actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name userev presync fresh <<<"${v}"
  for p in "${props[@]}"; do
    cfg="${out}/${name}.${p}.cfg"
    cat >"${cfg}" <<CFG
SPECIFICATION Spec
INVARIANT ${p}
CONSTANTS
  Keep = 1
  NetMax = 1
  MaxTime = 4
  MaxRev = 3
  UseRev = ${userev}
  PreSync = ${presync}
  FreshResend = ${fresh}
CFG
    log="${out}/${name}.${p}.out"
    "${JAVA}" -XX:+UseParallelGC -cp "${jar}" tlc2.TLC -workers auto -deadlock -metadir "${out}/meta-${name}-${p}" \
      -config "${cfg}" LocationSync.tla >"${log}" 2>&1 || true
    if grep -q "is violated" "${log}"; then result=violated
    elif grep -q "No error has been found" "${log}"; then result=ok
    else result=error; cat "${log}" >&2; fi
    printf '%s\t%s\t%s\n' "${name}" "${p}" "${result}" | tee -a "${actual}"
  done
done
diff -u expected.tsv "${actual}"
