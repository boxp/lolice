#!/usr/bin/env bash
# BOXP-852: 週次 lookup 検査。Renovate の実 lookup (--dry-run=lookup) を取り、
# lookup 失敗 (例外台帳の lookup-exceptions に無いもの) で失敗し、更新停滞を報告する。
# CI (週次 schedule・手動実行) とローカルの両方で repo root から実行する。
#   scripts/renovate-coverage/lookup.sh [--json]
# 要: node (npx)、bb、GITHUB_COM_TOKEN (github datasource の lookup に使う読み取り専用 token)。
# exit: 0 = lookup 失敗なし、1 = lookup 失敗・台帳エラー、2 = lookup できない (fail-closed)
# 仕様: Obsidian Projects/renovate-coverage-audit/coverage-gate-spec.md 9 章
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(git -C "$here" rev-parse --show-toplevel)"
# shellcheck source=/dev/null
. "$here/renovate-version.env"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
report="$tmp/report.json"

cd "$root"
if ! LOG_LEVEL="${LOG_LEVEL:-warn}" npx --yes "renovate@${RENOVATE_VERSION}" \
  --platform=local --dry-run=lookup --report-type=file --report-path="$report" >"$tmp/renovate.log" 2>&1; then
  cat "$tmp/renovate.log" >&2
  echo "renovate lookup failed" >&2
  exit 2
fi
grep -E '"level":(40|50|60)|WARN|ERROR|FATAL' "$tmp/renovate.log" >&2 || true

exceptions=".github/renovate-coverage-exceptions.yaml"
status=0
bb "$here/lookup.bb" --report "$report" --exceptions "$exceptions" "$@" >"$tmp/out" || status=$?
cat "$tmp/out"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ] && [ "$status" -ne 2 ] && [ "$#" -eq 0 ]; then
  cat "$tmp/out" >>"$GITHUB_STEP_SUMMARY"
fi
exit "$status"
