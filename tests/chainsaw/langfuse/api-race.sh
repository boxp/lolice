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
env -i HOME="$PWD" TMPDIR="$PWD" KUBECONFIG=/dev/null PATH="$bin:$PATH" suite="$suite" \
  unshare -Urnpf --kill-child bash -eu -o pipefail <<'ISOLATED'
python3 - <<'PY'
import socket,fcntl,struct
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
assert all(n in ('lo','tunl0') for _,n in socket.if_nameindex())
fcntl.ioctl(s,0x8914,struct.pack("16sH14x",b"lo",0x49))
PY
openssl req -x509 -newkey rsa:2048 -nodes -keyout key -out crt -days 1 -subj /CN=kubernetes.default.svc -addext subjectAltName=DNS:kubernetes.default.svc,IP:127.0.0.1 2>/dev/null
openssl pkey -in key -pubout -out pub
printf 'test-admin,admin,1,system:masters\ntest-reader,reader,2\n' > tokens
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
ISOLATED
