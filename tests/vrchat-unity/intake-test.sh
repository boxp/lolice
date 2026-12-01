#!/bin/bash
# BOXP-884: 搬入（ops/intake.sh と scripts/vrchat-unity/intake-send.sh）の試験。
# 期待値は vault Projects/vrchat-avatar-on-lolice/intake-spec.md の「例」の表から決めたもので、実装の出力を写したものではない。
# 受け手を 127.0.0.1 の空きポートで動かし、送り手で小さなディレクトリを送る。
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../.."
RECV="$root/argoproj/vrchat-unity/ops/intake.sh"
SEND="$root/scripts/vrchat-unity/intake-send.sh"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
fail=0
port=$((20000 + RANDOM % 20000))

expect() { # name want-result-prefix summary
  local got
  got=$(grep -m1 '^result: ' "$3" 2>/dev/null | cut -c9-)
  case "$got" in
    "$2"*) echo "ok   $1 ($got)" ;;
    *) echo "FAIL $1 (want '$2', got '${got:-<none>}')"; fail=1 ;;
  esac
}
check() { # name condition...
  local n="$1"; shift
  if "$@"; then echo "ok   $n"; else echo "FAIL $n"; fail=1; fi
}

# 受け手を起動（バックグラウンド）。$1=case 名 $2=id
start_recv() {
  local c="$1" id="$2"
  mkdir -p "$tmp/$c/ops" "$tmp/$c/work"
  echo "$id" > "$tmp/$c/ops/intake-id"
  port=$((port + 1))
  VRCHAT_UNITY_OPS_DIR="$tmp/$c/ops" VRCHAT_UNITY_WORK="$tmp/$c/work" INTAKE_PORT=$port INTAKE_BIND=127.0.0.1 \
    INTAKE_LISTEN_SECONDS="${LISTEN:-20}" INTAKE_START_DELAY=0 DISPLAY= \
    /bin/bash "$RECV" > "$tmp/$c/recv.out" 2>&1 &
  rp=$!
  for _ in $(seq 1 50); do
    grep -q 'listening' "$tmp/$c/work/.ops/intake/$id/progress.txt" 2>/dev/null && break
    sleep 0.1
  done
}
raw_send() { # $1=tar の -C $2...=メンバー。受け手の返事を出す
  local d="$1"; shift
  tar -C "$d" -cf - "$@" | python3 -c '
import socket,sys
s=socket.create_connection(("127.0.0.1",int(sys.argv[1])))
s.sendall(sys.stdin.buffer.read()); s.shutdown(socket.SHUT_WR)
while True:
    b=s.recv(65536)
    if not b: break
    sys.stdout.buffer.write(b)' $port
}
mkproj() { # $1=親 $2=名前
  mkdir -p "$1/$2/Assets/Sub" "$1/$2/Packages"
  printf 'a\n' > "$1/$2/Assets/a.txt"
  head -c 70000 /dev/urandom > "$1/$2/Assets/Sub/b.bin"
  printf '{"dependencies":{}}\n' > "$1/$2/Packages/manifest.json"
}

# 1) 正しく送る → ok、配置先に 3 ファイル、中身が同じ
mkproj "$tmp/src" Proj
start_recv c1 t1
INTAKE_PORT=$port bash "$SEND" send "$tmp/src/Proj" 127.0.0.1 > "$tmp/c1/send.out" 2>&1
wait $rp
S1="$tmp/c1/work/.ops/intake/t1/summary.txt"
expect "matching transfer" "ok" "$S1"
check "3 files placed" [ "$(find "$tmp/c1/work/projects/Proj" -type f | wc -l)" = 3 ]
check "content identical" diff -r "$tmp/src/Proj" "$tmp/c1/work/projects/Proj"
check "received list kept" [ -s "$tmp/c1/work/.ops/intake/t1/received.sha256" ]

# 2) 同じ id でもう一度起動 → 何もしない（結果は ok のまま、接続を待たない）
VRCHAT_UNITY_OPS_DIR="$tmp/c1/ops" VRCHAT_UNITY_WORK="$tmp/c1/work" INTAKE_PORT=$port INTAKE_BIND=127.0.0.1 \
  INTAKE_LISTEN_SECONDS=20 INTAKE_START_DELAY=0 DISPLAY= timeout 10 /bin/bash "$RECV" > "$tmp/c1/recv2.out" 2>&1
check "same id not rerun" grep -q 'already done' "$tmp/c1/recv2.out"
check "result count stays 1" [ "$(grep -c '^result: ' "$S1")" = 1 ]

# 3) 中身が違う（EXPECTED は元の値）→ mismatch、配置しない
mkproj "$tmp/src3" Proj
start_recv c3 t3
bash "$SEND" expected "$tmp/src3/Proj" > "$tmp/src3/BOXP-INTAKE-EXPECTED"
printf "changed\n" > "$tmp/src3/Proj/Assets/a.txt"
raw_send "$tmp/src3" BOXP-INTAKE-EXPECTED Proj > "$tmp/c3/send.out" 2>&1
wait $rp
expect "tampered content" "mismatch" "$tmp/c3/work/.ops/intake/t3/summary.txt"
check "tampered not placed" [ ! -e "$tmp/c3/work/projects/Proj" ]

# 4) EXPECTED が無い → mismatch (expected missing)
mkproj "$tmp/src4" Proj
start_recv c4 t4
raw_send "$tmp/src4" Proj > /dev/null 2>&1
wait $rp
expect "expected missing" "mismatch (expected missing" "$tmp/c4/work/.ops/intake/t4/summary.txt"
check "no-expected not placed" [ ! -e "$tmp/c4/work/projects/Proj" ]

# 5) 誰も接続しない → no-sender
LISTEN=2 start_recv c5 t5
wait $rp
expect "no sender" "no-sender" "$tmp/c5/work/.ops/intake/t5/summary.txt"

# 6) 結果の無いまま始まっていた id → interrupted、再実行しない
mkdir -p "$tmp/c6/ops" "$tmp/c6/work/.ops/intake/t6"
echo t6 > "$tmp/c6/ops/intake-id"
VRCHAT_UNITY_OPS_DIR="$tmp/c6/ops" VRCHAT_UNITY_WORK="$tmp/c6/work" INTAKE_PORT=$((port + 7)) INTAKE_BIND=127.0.0.1 \
  INTAKE_LISTEN_SECONDS=20 INTAKE_START_DELAY=0 DISPLAY= timeout 10 /bin/bash "$RECV" > /dev/null 2>&1
expect "interrupted" "interrupted" "$tmp/c6/work/.ops/intake/t6/summary.txt"

# 7) 配置先が既にある → mismatch (destination exists)、上書きしない
mkproj "$tmp/src7" Proj
mkdir -p "$tmp/c7/work/projects/Proj"; echo keep > "$tmp/c7/work/projects/Proj/old.txt"
start_recv c7 t7
INTAKE_PORT=$port bash "$SEND" send "$tmp/src7/Proj" 127.0.0.1 > "$tmp/c7/send.out" 2>&1
wait $rp
expect "destination exists" "mismatch (destination exists" "$tmp/c7/work/.ops/intake/t7/summary.txt"
check "existing kept" [ "$(cat "$tmp/c7/work/projects/Proj/old.txt")" = keep ]
check "nothing else written" [ "$(find "$tmp/c7/work/projects/Proj" -type f | wc -l)" = 1 ]

# 8) id が none → 何もしない
mkdir -p "$tmp/c8/ops" "$tmp/c8/work"; echo none > "$tmp/c8/ops/intake-id"
VRCHAT_UNITY_OPS_DIR="$tmp/c8/ops" VRCHAT_UNITY_WORK="$tmp/c8/work" timeout 10 /bin/bash "$RECV" > "$tmp/c8/out" 2>&1
check "none does nothing" [ ! -e "$tmp/c8/work/.ops/intake" ]

# 9) tar に余計なもの → mismatch
mkproj "$tmp/src9" Proj
start_recv c9 t9
bash "$SEND" expected "$tmp/src9/Proj" > "$tmp/src9/BOXP-INTAKE-EXPECTED"
echo x > "$tmp/src9/extra.txt"
raw_send "$tmp/src9" BOXP-INTAKE-EXPECTED Proj extra.txt > "$tmp/c9/send.out" 2>&1
wait $rp
expect "unexpected member" "mismatch" "$tmp/c9/work/.ops/intake/t9/summary.txt"
check "extra not placed" [ ! -e "$tmp/c9/work/projects/Proj" ]

# 10) 総バイト数が 2^31 を超える（1 回目の実搬入は 6.9GB で受け手の合計が 2147483647 に張り付き mismatch になった）
#     → ok、受け手の bytes は送り手と同じ 2147483658
mkdir -p "$tmp/src10/Big"; truncate -s 2147483648 "$tmp/src10/Big/zero.bin"; printf '0123456789' > "$tmp/src10/Big/s.txt"
start_recv c10 t10
INTAKE_PORT=$port bash "$SEND" send "$tmp/src10/Big" 127.0.0.1 > "$tmp/c10/send.out" 2>&1
wait $rp
expect "over 2^31 bytes" "ok" "$tmp/c10/work/.ops/intake/t10/summary.txt"
check "receiver bytes exact" grep -q '^  received bytes: 2147483658$' "$tmp/c10/work/.ops/intake/t10/summary.txt"
check "sender bytes exact" grep -q '^bytes: 2147483658$' "$tmp/c10/send.out"
rm -rf "$tmp/src10" "$tmp/c10/work/projects"

# 送り手は受け手の結果を受け取って表示し、ok 以外なら終了コード 1
check "sender prints ok" grep -q '^result: ok' "$tmp/c1/send.out"
check "receiver replies mismatch" grep -q "^result: mismatch" "$tmp/c3/send.out"

[ "$fail" = 0 ] && echo "all ok" || { echo "some failed"; exit 1; }
