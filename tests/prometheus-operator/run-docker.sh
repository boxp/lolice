#!/usr/bin/env bash
# Grafana を本番と同じ image・設定で Docker 上に起動し、既存 DB を持ったままの再起動を確かめる (BOXP-1274)。
#   datasource : UI で作られた同名データソースがある DB でも起動する (BOXP-623)
#   mute       : onitiku Discord 宛ての通知停止が、起動・再起動の後も効いている (BOXP-699)
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
export REPO_ROOT="$root"
case "${1:-all}" in datasource|mute|all) selection=${1:-all};; *) echo "usage: $0 [datasource|mute|all]" >&2; exit 2;; esac
work=$(mktemp -d "${TMPDIR:-/tmp}/grafana-docker.XXXXXXXX")
export GRAFANA_NETWORK="grafana-test-$(basename "$work")"
export GRAFANA_CONTAINER="$GRAFANA_NETWORK-grafana" FIXTURE_CONTAINER="$GRAFANA_NETWORK-fixture"
cleanup() {
  docker rm -f "$GRAFANA_CONTAINER" "$FIXTURE_CONTAINER" >/dev/null 2>&1 || true
  if [ -n "${GRAFANA_DATA:-}" ]; then docker volume rm "$GRAFANA_DATA" >/dev/null || true; fi
  docker network rm "$GRAFANA_NETWORK" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT
chmod 755 "$work"
docker network create "$GRAFANA_NETWORK" >/dev/null
run_check() {
  export GRAFANA_TEST_KIND="$1" GRAFANA_DATA="$GRAFANA_NETWORK-$1-data"
  docker volume create "$GRAFANA_DATA" >/dev/null
  local script phase
  local -a phases
  if [ "$1" = datasource ]; then
    export GRAFANA_DS_TEST_WORKDIR="$work/$1"
    script="$root/tests/prometheus-operator/grafana-datasource-upgrade.sh"
    phases=(static prepare upgrade restart)
  else
    export ONITIKU_MUTE_TEST_WORKDIR="$work/$1"
    script="$root/tests/prometheus-operator/onitiku-discord-mute/onitiku-discord-mute.sh"
    phases=(static prepare control upgrade muted restart)
  fi
  for phase in "${phases[@]}"; do
    echo "== $1: $phase =="
    bash "$script" "$phase" || { echo "NG: $1 の $phase が失敗" >&2; bash "$script" diagnose; return 1; }
  done
  docker rm -f "$GRAFANA_CONTAINER" "$FIXTURE_CONTAINER" >/dev/null 2>&1 || true
  docker volume rm "$GRAFANA_DATA" >/dev/null
  unset GRAFANA_DATA
}
if [ "$selection" = all ] || [ "$selection" = datasource ]; then run_check datasource; fi
if [ "$selection" = all ] || [ "$selection" = mute ]; then run_check mute; fi
