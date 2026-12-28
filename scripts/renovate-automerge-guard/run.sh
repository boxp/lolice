#!/usr/bin/env bash
# BOXP-1475: 停止の承認が要る更新が自動 merge に戻っていないかを、固定版の Renovate 本体の計算で検査する。
# CI (chainsaw.yaml の renovate-automerge-guard) とローカルの両方で repo root から実行する。
# 要: node・npm、bb。RENOVATE_DIR に node_modules/renovate を渡すと install を省く (版が違えば失敗)。
# exit: 0 = 合格、1 = 不合格、2 = 判定できない (fail-closed)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(git -C "$here" rev-parse --show-toplevel)"
policy="$root/.github/renovate-automerge-policy.yaml"
# shellcheck source=/dev/null
. "$root/scripts/renovate-coverage/renovate-version.env"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cannot_judge() { echo "判定できない: $1" >&2; exit 2; }

cd "$root"
if [ -z "${RENOVATE_DIR:-}" ]; then
  npm install --prefix "$tmp/renovate" --no-audit --no-fund --loglevel=error "renovate@${RENOVATE_VERSION}" >&2 || cannot_judge "Renovate を入れられない"
  RENOVATE_DIR="$tmp/renovate/node_modules/renovate"
fi
[ "$(node -p 'require(process.argv[1]).version' "$RENOVATE_DIR/package.json")" = "$RENOVATE_VERSION" ] || cannot_judge "Renovate の版が違う"

LOG_LEVEL="${LOG_LEVEL:-warn}" node "$RENOVATE_DIR/dist/renovate.js" \
  --platform=local --dry-run=extract --report-type=file --report-path="$tmp/report.json" >"$tmp/renovate.log" 2>&1 \
  || { cat "$tmp/renovate.log" >&2; cannot_judge "Renovate の抽出に失敗"; }

strict="$(bb "$here/guard.bb" strict --policy "$policy")" || exit 2
node "$here/effective.mjs" --renovate "$RENOVATE_DIR" --config renovate.json --report "$tmp/report.json" --strict "$strict" \
  >"$tmp/effective.json" || cannot_judge "実効設定を計算できない"
bb "$here/guard.bb" config --root "$root" --policy "$policy" --report "$tmp/report.json" --effective "$tmp/effective.json"
