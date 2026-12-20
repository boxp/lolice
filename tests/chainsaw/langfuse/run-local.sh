#!/usr/bin/env bash
# Runs the committed rehearsal (entry points, RBAC, tokens, markers) against a real
# kube-apiserver in a private network namespace. No cluster, no inherited config.
# Not covered here: kubelet mounts, Calico, separate Pod networks and cgroup limits.
set -euo pipefail
umask 077
ulimit -c 0
[[ ${TMPDIR:?} = /* ]] || exit 2
suite=$(cd "$(dirname "$0")" && pwd)
bin=$(cd "${ENVTEST_BIN:?}" && pwd)
work=$(mktemp -d "$TMPDIR/run-local.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
env -i MINIO_TEST_BINARY="${MINIO_TEST_BINARY:?}" MINIO_TEST_SDK="${MINIO_TEST_SDK:?}" RESTIC_TEST_BINARY="${RESTIC_TEST_BINARY:?}" \
  HOME="$PWD" TMPDIR="$PWD" KUBECONFIG=/dev/null PATH="$bin:$PATH" suite="$suite" \
  unshare -Urnpf --kill-child bash -eu -o pipefail <<'ISOLATED'
python3 - <<'PY'
import fcntl, socket, struct
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
    assert all(n in ('lo', 'tunl0') for _, n in socket.if_nameindex())
    fcntl.ioctl(s, 0x8914, struct.pack('16sH14x', b'lo', 0x49))
    for i, ip in enumerate(['10.96.0.1', *(f'192.178.1.{n}' for n in range(1, 6))], 1):
        fcntl.ioctl(s, 0x8916, struct.pack('16sH2x4s16x', f'lo:{i}'.encode(), socket.AF_INET, socket.inet_aton(ip)))
PY
openssl req -x509 -newkey rsa:2048 -nodes -keyout key -out crt -days 1 -subj /CN=kubernetes.default.svc \
  -addext subjectAltName=DNS:kubernetes.default.svc,IP:10.96.0.1 2>/dev/null
openssl pkey -in key -pubout -out pub
echo 'test-admin,admin,1,system:masters' >tokens
etcd --data-dir="$PWD/db" >etcd.log 2>&1 &
kube-apiserver --etcd-servers=http://127.0.0.1:2379 --bind-address=10.96.0.1 --advertise-address=192.0.2.1 --secure-port=443 \
  --service-cluster-ip-range=10.96.0.0/16 --tls-cert-file=crt --tls-private-key-file=key --token-auth-file=tokens \
  --authorization-mode=RBAC --service-account-key-file=pub --service-account-signing-key-file=key \
  --service-account-issuer=https://kubernetes.default.svc --cert-dir="$PWD" >server.log 2>&1 &
for _ in {1..60}; do
  kubectl --server=https://10.96.0.1 --certificate-authority=crt --token=test-admin get --raw /readyz >/dev/null 2>&1 && break
  sleep .5
done
node "$suite/run-local.mjs"
ISOLATED
