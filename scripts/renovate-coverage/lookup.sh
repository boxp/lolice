#!/usr/bin/env bash
# BOXP-852: 週次 lookup 検査。Renovate の実 lookup (--dry-run=lookup) を取り、
# lookup 失敗 (例外台帳の lookup-exceptions に無いもの) で失敗し、更新停滞を報告する。
# CI (週次 schedule・手動実行) とローカルの両方で repo root から実行する。
#   scripts/renovate-coverage/lookup.sh [--json]
# 要: node (npx)、bb、GITHUB_COM_TOKEN (github datasource の lookup に使う読み取り専用 token)。
# Galaxy (galaxy.ansible.com) の 503 だけで中断したときは、Galaxy への通信を止めて 1 回だけ取り直し、
# 残りの依存の結果を部分集計として出す (必ず exit 1。BOXP-1495)。他の障害は取り直さない。
# exit: 0 = lookup 失敗なし、1 = lookup 失敗・台帳エラー・部分集計、2 = lookup できない (fail-closed)
# 仕様: Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 9 章
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(git -C "$here" rev-parse --show-toplevel)"
# shellcheck source=/dev/null
. "$here/renovate-version.env"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
report="$tmp/report.json"

renovate_lookup() { # $1 = report の出力先
  if ! LOG_LEVEL="${LOG_LEVEL:-warn}" npx --yes "renovate@${RENOVATE_VERSION}" \
    --platform=local --dry-run=lookup --report-type=file --report-path="$1" >"$tmp/renovate.log" 2>&1; then
    cat "$tmp/renovate.log" >&2
    echo "renovate lookup failed" >&2
    exit 2
  fi
  grep -E '"level":(40|50|60)|WARN|ERROR|FATAL' "$tmp/renovate.log" >&2 || true
}

cd "$root"
renovate_lookup "$report"

outage=()
if [ -z "${RENOVATE_HOST_RULES:-}" ] &&
  host_rules="$(bb "$here/lookup.bb" --retry-host-rules --report "$report" 2>/dev/null)"; then
  echo "galaxy.ansible.com returned HTTP 503; retrying once without it (partial result, still a failure)" >&2
  outage=(--outage-report "$report")
  report="$tmp/report-partial.json"
  export RENOVATE_HOST_RULES="$host_rules"
  renovate_lookup "$report"
fi

exceptions=".github/renovate-coverage-exceptions.yaml"
status=0
bb "$here/lookup.bb" --report "$report" --exceptions "$exceptions" ${outage[@]+"${outage[@]}"} "$@" >"$tmp/out" || status=$?
cat "$tmp/out"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ] && [ "$status" -ne 2 ] && [ "$#" -eq 0 ]; then
  cat "$tmp/out" >>"$GITHUB_STEP_SUMMARY"
fi
exit "$status"
