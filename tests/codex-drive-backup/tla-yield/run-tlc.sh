#!/usr/bin/env bash
# BOXP-1078: YieldWatch.tla を、実装どおりの版と決まりを 1 つずつ外した版で性質ごとに TLC にかけ、
# 結果（ok / violated）を expected.tsv と比べる。CI の必須 check ではない（仕様を変えた時に手元で回す）。
#
# 使い方:
#   JAVA=/path/to/java TLA2TOOLS_JAR=/path/to/tla2tools.jar ./run-tlc.sh
#   ./run-tlc.sh --fetch DIR      # tla2tools.jar v1.7.4 を DIR に取得 (sha256 を確認)
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"

JAR_URL="https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
JAR_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
if [[ "${1:-}" == "--fetch" ]]; then
  dir="${2:?usage: run-tlc.sh --fetch DIR}"
  mkdir -p "${dir}"
  curl -fsSL -o "${dir}/tla2tools.jar" "${JAR_URL}"
  echo "${JAR_SHA256}  ${dir}/tla2tools.jar" | sha256sum -c -
  exit 0
fi

JAVA="${JAVA:-java}"
: "${TLA2TOOLS_JAR:?set TLA2TOOLS_JAR (or run ./run-tlc.sh --fetch DIR)}"
echo "${JAR_SHA256}  ${TLA2TOOLS_JAR}" | sha256sum -c --quiet - || { echo "tla2tools.jar sha256 mismatch" >&2; exit 2; }

out="${TLC_OUT:-$(mktemp -d)}"
mkdir -p "${out}/tmp"
# 版: 名前 ResetOnOk NoStale HbWithoutFresh
variants=(
  "impl             FALSE FALSE FALSE"
  "reset-on-ok      TRUE  FALSE FALSE"
  "no-stale         FALSE TRUE  FALSE"
  "hb-without-fresh FALSE FALSE TRUE"
)
props=(StopsAfterTerminate NoBlindHold)
actual="${out}/actual.tsv"
: >"${actual}"
for v in "${variants[@]}"; do
  read -r name reset nostale hbnf <<<"${v}"
  for p in "${props[@]}"; do
    cfg="${out}/${name}.${p}.cfg"
    {
      echo "SPECIFICATION Spec"
      echo "CONSTANTS"
      echo "  Retries = 2"
      echo "  MaxBreaks = 3"
      echo "  ResetOnOk = ${reset}"
      echo "  NoStale = ${nostale}"
      echo "  HbWithoutFresh = ${hbnf}"
      echo "INVARIANT TypeOK"
      if [ "${p}" = StopsAfterTerminate ]; then echo "PROPERTY ${p}"; else echo "INVARIANT ${p}"; fi
      echo "CHECK_DEADLOCK FALSE"
    } >"${cfg}"
    log="${out}/${name}.${p}.out"
    "${JAVA}" -XX:+UseParallelGC -Djava.io.tmpdir="${out}/tmp" -cp "${TLA2TOOLS_JAR}" tlc2.TLC \
      -workers auto -metadir "${out}/meta/${name}.${p}" -config "${cfg}" YieldWatch.tla >"${log}" 2>&1 || true
    states="$(sed -n 's/^\([0-9]*\) states generated.*/\1/p' "${log}" | tail -n 1)"
    if grep -q 'Model checking completed. No error has been found.' "${log}"; then
      result=ok; detail="states=${states}"
    elif grep -Eq "(Invariant ${p} is violated|Temporal properties were violated)" "${log}"; then
      result=violated; detail="steps=$(grep -c '^State [0-9]*:' "${log}")"
    else
      result=error; detail="see ${log}"
    fi
    printf '%s\t%s\t%s\t%s\n' "${name}" "${p}" "${result}" "${detail}" | tee -a "${actual}"
  done
done
if diff <(cut -f1-3 expected.tsv) <(cut -f1-3 "${actual}"); then
  echo "all results match expected.tsv (logs: ${out})"
else
  echo "results differ from expected.tsv (logs: ${out})" >&2
  exit 1
fi
