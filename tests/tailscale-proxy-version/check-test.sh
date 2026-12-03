#!/usr/bin/env bash
# BOXP-958: Tailscale proxy image (proxyConfig.image.tag) が operator chart の版を超えないことの検査。
# 期待値は Tailscale の互換性仕様（operator は自分より新しい proxy を支援しない、同じ版を推奨）から決めた。
#   https://tailscale.com/docs/kubernetes-operator/reference/compatibility
# 例: proxy v1.104.2 / operator 1.104.7 → 合格、v1.106.3 / 1.104.7 → 不合格、latest → 不合格（版を比べられない）。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CHECK="$ROOT/scripts/tailscale-proxy-version-check.sh"
fail=0; pass=0
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

write() { # proxy_tag operator_rev
  cat > "$TMP/values.yaml" <<V
proxyConfig:
  defaultProxyClass: default-proxy
  image:
    # renovate: datasource=docker depName=tailscale/tailscale
    tag: $1
V
  cat > "$TMP/application.yaml" <<A
spec:
  sources:
    - repoURL: https://github.com/boxp/lolice
      targetRevision: main
      ref: lolice
    - repoURL: https://pkgs.tailscale.com/helmcharts
      targetRevision: $2
      chart: tailscale-operator
    - path: argoproj/tailscale-operator
      repoURL: https://github.com/boxp/lolice
      targetRevision: main
A
}

case_() { # name proxy operator want(0|1)
  write "$2" "$3"
  "$CHECK" "$TMP/values.yaml" "$TMP/application.yaml" >"$TMP/out" 2>&1; rc=$?
  [ "$rc" -ne 0 ] && rc=1
  if [ "$rc" = "$4" ]; then pass=$((pass+1)); else fail=$((fail+1)); echo "FAIL: $1 (proxy=$2 operator=$3 want=$4 got=$rc)"; cat "$TMP/out"; fi
}

case_ "older patch"            v1.104.2  1.104.7  0
case_ "same version"           v1.104.7  1.104.7  0
case_ "older minor"            v1.102.9  1.104.0  0
case_ "newer minor"            v1.106.3  1.104.7  1
case_ "newer patch numeric"    v1.104.10 1.104.9  1
case_ "newer major"            v2.0.0    1.200.0  1
case_ "operator caught up"     v1.106.3  1.106.3  0
case_ "proxy latest"           latest    1.104.7  1
case_ "operator not semver"    v1.104.2  main     1
case_ "operator quoted"        v1.104.2  '"1.104.7"'  0
case_ "operator single quoted" v1.104.2  "'1.104.7'"  0

# 実ファイル（repo の現状）も合格すること
if "$CHECK" >/dev/null 2>&1; then pass=$((pass+1)); else fail=$((fail+1)); echo "FAIL: repository files"; "$CHECK"; fi

echo "pass=$pass fail=$fail"
[ "$fail" -eq 0 ]
