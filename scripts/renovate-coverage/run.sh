#!/usr/bin/env bash
# BOXP-852: Renovate の実抽出 (--dry-run=extract) を取り、固定依存の監視漏れを検査する。
# CI (wc-renovate-coverage.yaml) とローカルの両方で repo root から実行する。
#   scripts/renovate-coverage/run.sh [--json]
# 要: node (npx)、bb。GITHUB_COM_TOKEN があれば preset 取得の rate limit を避けられる。
# exit: 0 = 漏れなし、1 = 漏れ・台帳エラー、2 = 抽出できない (fail-closed)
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
  --platform=local --dry-run=extract --report-type=file --report-path="$report" >"$tmp/renovate.log" 2>&1; then
  cat "$tmp/renovate.log" >&2
  echo "renovate extract failed" >&2
  exit 2
fi
grep -E '"level":(40|50|60)|WARN|ERROR|FATAL' "$tmp/renovate.log" >&2 || true

exceptions=".github/renovate-coverage-exceptions.yaml"
bb "$here/check.bb" --root "$root" --report "$report" --exceptions "$exceptions" "$@"
