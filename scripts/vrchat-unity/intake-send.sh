#!/bin/bash
# BOXP-884: staging のプロジェクトを vrchat-unity の受け口（ops/intake.sh）へクラスタ内だけで送る（runner 側）。
# 仕様: vault Projects/vrchat-avatar-on-lolice/intake-spec.md
#
#   intake-send.sh expected <dir>          EXPECTED（name・files・bytes・list-sha256）だけを出す
#   intake-send.sh send <dir> <pod-ip>     EXPECTED と <dir> を 1 つの tar で送り、受け手の結果行を表示する
#                                          （受け手は 1 接続だけ受ける。疎通確認の接続もそれを使い切るので、送る前に繋がない）
#                                          （result: ok 以外なら終了コード 1）
# 原本（<dir>）は読むだけ。圧縮しない（素材はほとんど圧縮済みで、クラスタ内の転送なので）。
set -euo pipefail
export LC_ALL=C

expected() { # $1=dir
  local d="$1" name list
  name=$(basename "$d")
  printf '%s' "$name" | grep -Eq '^[A-Za-z0-9._-]{1,128}$' || { echo "invalid name: $name" >&2; return 1; }
  list=$(cd "$d" && find . -type f -print0 | sort -z | xargs -0 -r sha256sum)
  echo "name: $name"
  echo "files: $(cd "$d" && find . -type f | wc -l)"
  # %d だと古い mawk が 2^31-1 に張り付くので %.0f（2^53 まで正確）。
  echo "bytes: $(cd "$d" && find . -type f -printf '%s\n' | awk '{s+=$1} END{printf "%.0f\n", s}')"
  echo "list-sha256: $(printf '%s\n' "$list" | sha256sum | cut -d' ' -f1)"
}

case "${1:-}" in
  expected)
    expected "${2:?dir}"
    ;;
  send)
    d=$(cd "${2:?dir}" && pwd)
    host="${3:?pod-ip}"
    port="${INTAKE_PORT:-6090}"
    t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
    expected "$d" > "$t/BOXP-INTAKE-EXPECTED"
    cat "$t/BOXP-INTAKE-EXPECTED" >&2
    echo "sending $(date -u +%FT%TZ) to $host:$port" >&2
    tar -cf - -C "$t" BOXP-INTAKE-EXPECTED -C "$(dirname "$d")" "$(basename "$d")" \
      | python3 -I -c '
import socket, sys
s = socket.create_connection((sys.argv[1], int(sys.argv[2])), timeout=600)
src = sys.stdin.buffer
while True:
    b = src.read(1 << 20)
    if not b:
        break
    s.sendall(b)
s.shutdown(socket.SHUT_WR)
s.settimeout(3600)  # 受け手の照合（全ファイルの sha256）を待つ
while True:
    b = s.recv(65536)
    if not b:
        break
    sys.stdout.buffer.write(b)
    sys.stdout.flush()
' "$host" "$port" | tee "$t/reply"
    echo "sent-end $(date -u +%FT%TZ)" >&2
    grep -q '^result: ok' "$t/reply"
    ;;
  *)
    echo "usage: $0 expected <dir> | send <dir> <pod-ip>" >&2
    exit 2
    ;;
esac
