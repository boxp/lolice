#!/usr/bin/env bash
# BOXP-958: Tailscale proxy image (proxyConfig.image.tag) が operator chart の版を超えていないかを確かめる。
# Tailscale の互換性仕様では operator は自分より新しい proxy を支援しない
# (https://tailscale.com/docs/kubernetes-operator/reference/compatibility)。
# proxy は Renovate の一般ルールで非 major が自動 merge され、operator chart は手動 merge のため、
# proxy の更新 PR が operator を追い越す時はこの検査で CI を落とし、自動 merge を止める。
# operator chart の更新が先に main に入れば、proxy の更新 PR は rebase 後に通る。
#
# 使い方: scripts/tailscale-proxy-version-check.sh [values.yaml] [application.yaml]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VALUES="${1:-$REPO_ROOT/argoproj/tailscale-operator/helm/values.yaml}"
APP="${2:-$REPO_ROOT/argoproj/tailscale-operator/application.yaml}"

# renovate コメント直後の tag 行
proxy="$(awk '/# renovate: datasource=docker depName=tailscale\/tailscale/ {getline; if ($1 == "tag:") { v = $2; gsub(/["\047]/, "", v); print v }; exit}' "$VALUES")"
# tailscale helmcharts を repoURL に持つ source の targetRevision
operator="$(awk '
  /^ *- / { in_ts = 0 }
  /repoURL: https:\/\/pkgs\.tailscale\.com\/helmcharts/ { in_ts = 1 }
  in_ts && /targetRevision:/ { v = $2; gsub(/["\047]/, "", v); print v; exit }
' "$APP")"

semver='^v?([0-9]+)\.([0-9]+)\.([0-9]+)$'
if [[ ! "$proxy" =~ $semver ]]; then
  echo "NG: proxy image tag を vX.Y.Z として読めません: '${proxy}' ($VALUES)" >&2; exit 1
fi
p=("${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}" "${BASH_REMATCH[3]}")
if [[ ! "$operator" =~ $semver ]]; then
  echo "NG: operator chart targetRevision を X.Y.Z として読めません: '${operator}' ($APP)" >&2; exit 1
fi
o=("${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}" "${BASH_REMATCH[3]}")

for i in 0 1 2; do
  if (( 10#${p[i]} < 10#${o[i]} )); then break; fi
  if (( 10#${p[i]} > 10#${o[i]} )); then
    echo "NG: proxy ${proxy} が operator chart ${operator} より新しい。Tailscale は operator より新しい proxy を支援しないため、operator chart の更新を先に merge する" >&2
    exit 1
  fi
done
echo "OK: proxy ${proxy} <= operator chart ${operator}"
