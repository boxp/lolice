#!/usr/bin/env bash
# Synthetic credentials only. No inherited Kubernetes config or network.
set -euo pipefail
umask 077
ulimit -c 0
[[ ${TMPDIR:?} = /* ]] || exit 2
suite=$(cd "$(dirname "$0")" && pwd)
bin=$(cd "${ENVTEST_BIN:?}" && pwd)
work=$(mktemp -d "${TMPDIR:?}/api-race.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
env -i MINIO_TEST_BINARY="${MINIO_TEST_BINARY:?}" MINIO_TEST_SDK="${MINIO_TEST_SDK:?}" RESTIC_TEST_BINARY="${RESTIC_TEST_BINARY:?}" HOME="$PWD" TMPDIR="$PWD" KUBECONFIG=/dev/null PATH="$bin:$PATH" suite="$suite" \
  unshare -Urnpf --kill-child bash -eu -o pipefail <<'ISOLATED'
python3 - <<'PY'
import socket,fcntl,struct
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
assert all(n in ('lo','tunl0') for _,n in socket.if_nameindex())
fcntl.ioctl(s,0x8914,struct.pack("16sH14x",b"lo",0x49))
PY
openssl req -x509 -newkey rsa:2048 -nodes -keyout key -out crt -days 1 -subj /CN=kubernetes.default.svc -addext subjectAltName=DNS:kubernetes.default.svc,IP:127.0.0.1 2>/dev/null
openssl pkey -in key -pubout -out pub
printf 'test-admin,admin,1,system:masters\ntest-reader,reader,2\ntest-store,store,3\ntest-publisher,publisher,4\n' > tokens
etcd --data-dir="$PWD/db-$$" >etcd.log 2>&1 &
ep=$!
cleanup() {
  if [[ -n ${kp:-} ]]; then
    kill "$kp" 2>/dev/null || true
    wait "$kp" || true
  fi
  kill "$ep" 2>/dev/null || true
  wait "$ep" || true
}
trap cleanup EXIT
kube-apiserver --etcd-servers=http://127.0.0.1:2379 --bind-address=127.0.0.1 --advertise-address=192.0.2.1 --secure-port=6443 --service-cluster-ip-range=10.96.0.0/16 --tls-cert-file=crt --tls-private-key-file=key --token-auth-file=tokens --authorization-mode=RBAC --service-account-key-file=pub --service-account-signing-key-file=key --service-account-issuer=https://kubernetes.default.svc --cert-dir="$PWD" >server.log 2>&1 &
kp=$!
admin(){ kubectl --server=https://127.0.0.1:6443 --certificate-authority=crt --token=test-admin "$@"; }
for i in {1..40}; do kill -0 "$kp" || { tail server.log; exit 1; }; if admin get --raw /readyz 2>/dev/null; then break; fi; sleep .5; done
admin create namespace langfuse
name=langfuse-events-boxp-1285
admin -n langfuse create configmap "$name" --from-literal=state=ready -o json | jq '.metadata' >pin
admin -n langfuse create role once --verb=patch --resource=configmaps --resource-name="$name"
admin -n langfuse create rolebinding once --user=reader --role=once
reader(){ curl -sS --cacert crt -H 'Authorization: Bearer test-reader' -H 'Content-Type: application/json-patch+json' -o /dev/null -w '%{http_code}' "https://127.0.0.1:6443/api/v1/namespaces/langfuse/configmaps/$1" "${@:2}"; }
test "$(reader "$name")" = 403
test "$(reader other -X PATCH -d '[]')" = 403
echo 'get and other patch denied'
node "$suite/api-race.mjs"
admin -n langfuse get cm "$name" -o json | jq -e '.immutable and .data.state=="spent"'

ns=codex-drive-backup
store=langfuse-store-boxp-1285
admin create namespace "$ns"
admin -n "$ns" create configmap "$store" --from-literal=state=ready -o json | jq '.metadata' >store-pin
admin -n "$ns" create role store --verb=patch --resource=configmaps --resource-name="$store"
admin -n "$ns" create rolebinding store --user=store --role=store
denied(){
  test "$(curl -sS --cacert crt -H "Authorization: Bearer test-$1" -H 'Content-Type: application/json-patch+json' -o /dev/null -w '%{http_code}' "https://127.0.0.1:6443/api/v1/namespaces/$2/configmaps/$3" -X PATCH -d '[]')" = 403
}
denied reader "$ns" "$store"
denied store langfuse "$name"
denied store "$ns" other
touch attempts starts acks
node "$suite/store-race.mjs" &
first=$!
node "$suite/store-race.mjs" &
second=$!
wait "$first"
wait "$second"
check_counts(){
  test ! -e timeouts
  test "$(wc -l < attempts)" = "$1"
  test "$(wc -l < starts)" = 1
  test "$(wc -l < acks)" = 1
}
check_counts 2
admin -n "$ns" get cm "$store" -o json | jq -e '.immutable and .data.state=="spent"'
node "$suite/store-race.mjs"
check_counts 3
admin -n "$ns" delete cm "$store"
admin -n "$ns" create configmap "$store" --from-literal=state=ready
node "$suite/store-race.mjs"
check_counts 4
admin -n "$ns" get cm "$store" -o json | jq -e '.data.state=="ready"'
echo 'two processes, restart and replacement: one storage start'
admin -n "$ns" delete rolebinding store
admin -n langfuse delete rolebinding once
denied store "$ns" "$store"
denied reader langfuse "$name"
admin -n "$ns" delete role store
admin -n langfuse delete role once
admin -n "$ns" delete cm "$store"
admin -n langfuse delete cm "$name"
echo 'both grants revoked and markers removed'

peers=boxp-1285-public-peers
new_peers(){
  admin -n "$ns" create configmap "$peers" --from-literal=ticket=BOXP-1285 -o json | jq '.metadata'
}
new_peers > peers-pin
for entry in publisher:patch reader:get; do
  user=${entry%:*}
  admin -n "$ns" create role "public-$user" --verb="${entry#*:}" --resource=configmaps --resource-name="$peers"
  admin -n "$ns" create rolebinding "public-$user" --user="$user" --role="public-$user"
done
get_status(){
  curl -sS --cacert crt -H "Authorization: Bearer test-$1" -o /dev/null -w '%{http_code}' "https://127.0.0.1:6443/api/v1/namespaces/$ns/configmaps/$2"
}
test "$(get_status reader "$peers")" = 200
test "$(get_status reader other)" = 403
test "$(get_status publisher "$peers")" = 403
denied reader "$ns" "$peers"
denied publisher "$ns" other
denied publisher langfuse "$peers"
node "$suite/public-race.mjs" publish
admin -n "$ns" delete cm "$peers"
new_peers > replacement
node "$suite/public-race.mjs" replaced
cp replacement peers-pin
admin -n "$ns" create serviceaccount default
admin -n langfuse create serviceaccount default
admin -n "$ns" create role public-pods --verb=get --resource=pods \
  --resource-name=boxp-1285-manager --resource-name=boxp-1285-transfer \
  --resource-name=boxp-1285-store --resource-name=boxp-1285-restore
admin -n "$ns" create rolebinding public-pods --user=publisher --role=public-pods
pod_status(){
  curl -sS --cacert crt -H 'Authorization: Bearer test-publisher' -o /dev/null -w '%{http_code}' "https://127.0.0.1:6443/api/v1/namespaces/$1/$2"
}
for resource in pods pods/other pods/boxp-1285-store/log secrets/other; do
  test "$(pod_status "$ns" "$resource")" = 403
done
test "$(pod_status langfuse pods/boxp-1285-manager)" = 403
# The same synthetic principal now handles publication and the fixed permit.
admin -n langfuse create configmap "$name" --from-literal=state=ready -o json | jq '.metadata | {uid,resourceVersion}' >capture-pin
admin -n langfuse create role consume --verb=patch --resource=configmaps --resource-name="$name"
admin -n langfuse create rolebinding consume --user=publisher --role=consume
denied publisher "$ns" "$store"
denied publisher langfuse other
test "$(pod_status langfuse configmaps/$name)" = 403
# Synthetic Pod IPs exist only as aliases of lo inside this private namespace.
python3 - <<'ALIASES'
import fcntl, socket, struct
if not all(n in ('lo','tunl0') for _,n in socket.if_nameindex()):
    raise SystemExit('unexpected network interface')
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    for i in range(1,6):
        addr = socket.inet_aton(f'192.178.1.{i}')
        fcntl.ioctl(sock, 0x8916, struct.pack('16sH2x4s16x', f'lo:{i}'.encode(), socket.AF_INET, addr))
ALIASES
node "$suite/publisher-api.mjs"
python3 - <<'REMOVE'
import fcntl, socket, struct
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    for i in range(5,0,-1):
        fcntl.ioctl(sock, 0x8914, struct.pack('16sH22x', f'lo:{i}'.encode(), 0))
REMOVE
node -e "require('node:assert/strict').deepEqual(Object.keys(require('node:os').networkInterfaces()), ['lo'])"
admin -n langfuse get cm "$name" -o json | jq -e '.immutable and .data.state=="spent"'
admin -n langfuse delete rolebinding consume
denied publisher langfuse "$name"
admin -n langfuse delete role consume
admin -n langfuse delete cm "$name"
test "$(pod_status "$ns" pods/boxp-1285-manager)" = 200
admin -n "$ns" delete rolebinding public-pods
test "$(pod_status "$ns" pods/boxp-1285-manager)" = 403
admin -n "$ns" delete role public-pods
for user in publisher reader; do
  admin -n "$ns" delete rolebinding "public-$user"
  admin -n "$ns" delete role "public-$user"
done
denied publisher "$ns" "$peers"
test "$(get_status reader "$peers")" = 403
admin -n "$ns" delete cm "$peers"
echo 'publication grants revoked and public data removed'
# Render the reviewed two-account grant set only inside this isolated API.
node "$suite/access-fixture.mjs" >access.json
for group in accounts roles bindings; do
  jq --arg group "$group" '{apiVersion:"v1",kind:"List",items:.[$group]}' access.json >"$group.json"
  admin create -f "$group.json"
done
check_access(){
  local subject=$1 namespace=$2 verb=$3 resource=$4 item=$5 expected=$6
  jq -n --arg user "system:serviceaccount:$subject" --arg namespace "$namespace" --arg verb "$verb" \
    --arg resource "$resource" --arg name "$item" \
    '{apiVersion:"authorization.k8s.io/v1",kind:"SubjectAccessReview",spec:{user:$user,
     resourceAttributes:{namespace:$namespace,verb:$verb,resource:$resource,name:$name}}}' |
    admin create -f - -o json | jq -e --arg allowed "$expected" '(.status.allowed|tostring)==$allowed' >/dev/null
}
capture=langfuse:boxp-1285-capture
saver=$ns:boxp-1285-store
check_grants(){
  check_access "$capture" langfuse patch configmaps "$name" "$1"
  check_access "$capture" "$ns" patch configmaps "$peers" "$1"
  check_access "$saver" "$ns" patch configmaps "$store" "$1"
  for role in manager transfer store restore; do
    check_access "$capture" "$ns" get pods "boxp-1285-$role" "$1"
  done
}
check_grants true
check_access "$capture" "$ns" patch configmaps "$store" false
check_access "$saver" langfuse patch configmaps "$name" false
check_access "$capture" "$ns" get pods unrelated false
check_access "$capture" "$ns" list pods '' false
for subject in "$capture" "$saver"; do
  check_access "$subject" "$ns" get secrets unrelated false
done
admin delete -f bindings.json
check_grants false
admin delete -f roles.json
admin delete -f accounts.json
echo 'seven named operations granted then denied, six unrelated operations denied'
ISOLATED
