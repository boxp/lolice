#!/usr/bin/env bash
# BOXP-1255: 全 CP 同時復帰 (停電復帰) の回帰検証。
#
# 本番では kube-proxy が VIP 経由で API を読むので、VIP が無い間は ClusterIP
# (10.96.0.1) の規則が作られない。kube-vip が ClusterIP 経由で API につなぐと
# Lease を取れず VIP も付かない (循環)。この script は kind のノードで ClusterIP
# への通信を落として「kube-proxy の規則が無い」状態を作り、repo の DaemonSet 設定を
# そのまま写した検証用 DaemonSet が Lease を取れるかを見る。
#
#   expect-acquire : repo の設定のまま。Lease を取れること (対策の確認)
#   expect-blocked : KUBERNETES_SERVICE_HOST/PORT の上書きだけを外した対照。
#                    Lease を取れないこと (= 落とし方が効いていて、上の確認に意味がある)
#
# 本番の Lease/VIP には触れない: 名前・Lease・VIP・metrics port はすべて検証用に変える。
set -euo pipefail

mode="${1:-}"
case "$mode" in
  expect-acquire|expect-blocked) ;;
  *) echo "usage: clusterip-independence.sh expect-acquire|expect-blocked" >&2; exit 2 ;;
esac

: "${REPO_ROOT:?REPO_ROOT is required}"
"$REPO_ROOT/tests/workflows/require-isolated-kind.sh"
cluster="${CHAINSAW_KIND_CONTEXT#kind-}"
node="${KUBE_VIP_REGRESS_NODE:-$cluster-control-plane}"
docker inspect "$node" >/dev/null

name="kube-vip-regress-$mode"
lease="plndr-cp-lock-regress-$mode"
rule=(OUTPUT -p tcp -d 10.96.0.1 --dport 443 -m comment --comment "$name" -j DROP)

node_ip="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$node" | head -c 64)"
case "$node_ip" in
  *.*.*.*) ;;
  *) echo "kind node IPv4 address not found: $node_ip" >&2; exit 1 ;;
esac
vip="${node_ip%.*}.250"

cleanup() {
  kubectl -n kube-system delete daemonset "$name" --ignore-not-found --wait=true --timeout=60s >/dev/null 2>&1 || true
  kubectl -n kube-system delete lease "$lease" --ignore-not-found >/dev/null 2>&1 || true
  docker exec "$node" iptables -t raw -D "${rule[@]}" >/dev/null 2>&1 || true
  docker exec "$node" ip addr del "$vip/32" dev eth0 >/dev/null 2>&1 || true
}
trap cleanup EXIT
cleanup

# 1. kube-proxy の規則が無い状態を作る (raw は DNAT より前なので ClusterIP 宛てを落とせる)。
docker exec "$node" iptables -t raw -I "${rule[@]}"
if docker exec "$node" curl -sk -m 5 -o /dev/null https://10.96.0.1:443/healthz; then
  echo "precondition failed: ClusterIP 10.96.0.1 is still reachable from $node" >&2
  exit 1
fi
docker exec "$node" curl -sk -m 5 -o /dev/null "https://$node_ip:6443/healthz" || {
  echo "precondition failed: local kube-apiserver $node_ip:6443 is not reachable" >&2
  exit 1
}

# 2. repo の DaemonSet を写して検証用に名前・Lease・VIP・IF・metrics port だけ変える。
set_env='def setenv($k; $v): map(if .name == $k then {name: $k, value: $v} else . end);'
jq_filter="$set_env"'
  select(.kind == "DaemonSet" and .metadata.name == "kube-vip-ds")
  | .metadata = {name: $name, namespace: "kube-system"}
  | .spec.selector.matchLabels = {app: $name}
  | .spec.template.metadata.labels = {app: $name}
  | .spec.template.spec.containers[0].env |= (
      setenv("vip_interface"; "eth0")
      | setenv("address"; $vip)
      | setenv("vip_leasename"; $lease)
      | setenv("svc_enable"; "false")
      | setenv("prometheus_server"; ":2113")
      | if $mode == "expect-blocked"
        then map(select(.name != "KUBERNETES_SERVICE_HOST" and .name != "KUBERNETES_SERVICE_PORT"))
        else . end)'
kustomize build "$REPO_ROOT/argoproj/kube-vip" \
  | kubectl create --dry-run=client -o json -f - \
  | jq -c '.items // [.] | .[]' \
  | jq --arg name "$name" --arg lease "$lease" --arg vip "$vip" --arg mode "$mode" "$jq_filter" \
  > "${TMPDIR:-/tmp}/$name.json"
test -s "${TMPDIR:-/tmp}/$name.json"
if [ "$mode" = expect-acquire ]; then
  jq -e '.spec.template.spec.containers[0].env | map(select(.name == "KUBERNETES_SERVICE_HOST" and .valueFrom.fieldRef.fieldPath == "status.hostIP")) | length == 1' \
    "${TMPDIR:-/tmp}/$name.json" >/dev/null || {
    echo "repo DaemonSet does not set KUBERNETES_SERVICE_HOST from status.hostIP" >&2
    exit 1
  }
fi
kubectl apply -f "${TMPDIR:-/tmp}/$name.json" >/dev/null

# 3. Lease の holder を見る。
holder=""
# 対照は ClusterIP を落としている時間を短くする (同じノードの hostNetwork Pod も影響を受けるため)。
default_timeout=90; [ "$mode" = expect-blocked ] && default_timeout=30
deadline=$((SECONDS + ${KUBE_VIP_REGRESS_TIMEOUT:-$default_timeout}))
while [ "$SECONDS" -lt "$deadline" ]; do
  holder="$(kubectl -n kube-system get lease "$lease" -o jsonpath='{.spec.holderIdentity}' 2>/dev/null || true)"
  [ -n "$holder" ] && break
  sleep 3
done

pod="$(kubectl -n kube-system get pods -l "app=$name" -o name | head -1)"
echo "--- $mode: holder='${holder}' pod=${pod}"
[ -n "$pod" ] && kubectl -n kube-system logs "$pod" --tail=8 2>/dev/null | cut -c1-200 || true

case "$mode" in
  expect-acquire)
    # DS は hostNetwork: true なので Pod の hostname = ノード名。vip_nodename 未設定時の
    # kube-vip は hostname を holderIdentity に使うため、ノード名との一致で判定できる。
    if [ "$holder" != "$node" ]; then
      echo "FAIL: kube-vip did not acquire $lease without ClusterIP (holder='$holder')" >&2
      exit 1
    fi
    docker exec "$node" ip -4 -br addr show dev eth0 | grep -qF "$vip/32" || {
      echo "FAIL: VIP $vip was not added on $node after acquiring the lease" >&2
      exit 1
    }
    echo "OK: lease acquired by $node and VIP $vip added while ClusterIP was unreachable"
    ;;
  expect-blocked)
    if [ -n "$holder" ]; then
      echo "FAIL: control case acquired the lease; ClusterIP block is not effective" >&2
      exit 1
    fi
    echo "OK: control case could not acquire the lease while ClusterIP was unreachable"
    ;;
esac
