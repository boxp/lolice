#!/usr/bin/env bash
# No Kubernetes or external routes. Test addresses exist on the new loopback only.
set -euo pipefail
umask 077
ulimit -c 0
[[ ${TMPDIR:?} = /* ]]
work=$(mktemp -d "$TMPDIR/routes.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
suite=$(cd "$(dirname "$0")" && pwd)
cd "$work"
env -i OUTER_NET="$(readlink /proc/self/ns/net)" PATH="$PATH" HOME="$work" TMPDIR="$work" LD_LIBRARY_PATH="${LD_LIBRARY_PATH:-}" suite="$suite" \
  unshare -Urnpf --kill-child bash -eu -o pipefail <<'ISOLATED'
ip link set lo up
for addr in 142.250.1.1 142.250.1.2 142.250.1.3 10.96.0.1 192.168.10.{102..104}; do
  ip addr add "$addr/32" dev lo
done
for pair in '1 oauth2.googleapis.com' '2 www.googleapis.com'; do
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 \
    -subj "/CN=${pair#* }" -addext "subjectAltName=DNS:${pair#* }" \
    -keyout "${pair%% *}.key" -out "${pair%% *}.crt" 2>/dev/null
done
cat 1.crt 2.crt > trust.pem
NODE_EXTRA_CA_CERTS="$PWD/trust.pem" node "$suite/pinned-tls.mjs"
python3 "$suite/route-matrix.py"
echo "rules removed"
ISOLATED
rm -rf -- "$work"
test ! -e "$work"
trap - EXIT
