#!/bin/bash
# BOXP-884: staging のプロジェクトをクラスタ内だけで受け取り、中身が同じことを自分で確かめてから
# /work/projects/<name> に置く（受け手）。仕様: vault Projects/vrchat-avatar-on-lolice/intake-spec.md
#
# - 本体コンテナ `unity` の supervisord [program:ops] が run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   ops/intake-id が none 以外で、その id の結果がまだ無いときだけ動く。同じ id は再実行しない。
# - TCP ${INTAKE_PORT:-6090} で接続を 1 本だけ受ける（届くのは一時 NetworkPolicy で codex-workspace の Pod だけ）。
#   中身は送り手 scripts/vrchat-unity/intake-send.sh の非圧縮 tar（BOXP-INTAKE-EXPECTED と <name>/ の 2 つだけ）。
# - ファイル数・総バイト数・sha256 一覧のハッシュ・名前の 4 値が EXPECTED と一致したときだけ配置する。
#   一致しない・余計なものがある・配置先が既にあるときは配置せず mismatch（受け取った物は incoming に残す）。
# - 結果（summary）は同じ接続で送り手へ返す。次の Pod 起動時に init `cli-build` の termination message にも出る。
# - 待ち受けは python3 の標準ライブラリ（イメージに nc・socat が無く、bash は待ち受けできないため）。
set -uo pipefail
export LC_ALL=C

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PORT="${INTAKE_PORT:-6090}"
BIND="${INTAKE_BIND:-0.0.0.0}"
LISTEN_SECONDS="${INTAKE_LISTEN_SECONDS:-7200}"
START_DELAY="${INTAKE_START_DELAY:-0}"

list_of() { (cd "$1" && find . -type f -print0 | sort -z | xargs -0 -r sha256sum); }

# 受け取りが終わったあと（python の待ち受けから呼ばれる）: $2=OUT $3=tar の終了コード
if [ "${1:-}" = "__finish" ]; then
  OUT="$2"; trc="$3"
  SUMMARY="$OUT/summary.txt"; PROGRESS="$OUT/progress.txt"; IN="$OUT/incoming"
  say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }
  done_() { say "result: $1"; say "end: $(date -u +%FT%TZ)"; exit 0; }
  say "received: $(date -u +%FT%TZ) tar-rc=$trc bytes=$(du -sb "$IN" 2>/dev/null | cut -f1)"
  [ "$trc" = "0" ] || done_ "failed (receive: tar rc=$trc; 途中で切れた・壊れた。配置しない)"
  [ -f "$IN/BOXP-INTAKE-EXPECTED" ] || done_ "mismatch (expected missing; 配置しない)"
  cp "$IN/BOXP-INTAKE-EXPECTED" "$OUT/expected.txt"
  val() { grep -m1 "^$1: " "$OUT/expected.txt" | cut -d' ' -f2-; }
  name=$(val name)
  printf '%s' "$name" | grep -Eq '^[A-Za-z0-9._-]{1,128}$' || done_ "mismatch (invalid name in expected)"
  sed 's/^/  expected /' "$OUT/expected.txt" | tee -a "$SUMMARY" >> "$PROGRESS"
  others=$(cd "$IN" && ls -A | grep -vxF -e BOXP-INTAKE-EXPECTED -e "$name" | head -n 5 | tr '\n' ' ')
  [ -z "$others" ] || done_ "mismatch (unexpected member: $others; 配置しない)"
  [ -d "$IN/$name" ] || done_ "mismatch (project dir missing; 配置しない)"
  list_of "$IN/$name" > "$OUT/received.sha256"
  files=$(cd "$IN/$name" && find . -type f | wc -l)
  # %d だと古い mawk（イメージの awk）が 2^31-1 に張り付く（1 回目の実搬入 6.9GB で mismatch）。%.0f は 2^53 まで正確。
  bytes=$(cd "$IN/$name" && find . -type f -printf '%s\n' | awk '{s+=$1} END{printf "%.0f\n", s}')
  lsha=$(sha256sum < "$OUT/received.sha256" | cut -d' ' -f1)
  say "  received name: $name"
  say "  received files: $files"
  say "  received bytes: $bytes"
  say "  received list-sha256: $lsha"
  bad=""
  [ "$files" = "$(val files)" ] || bad="$bad files"
  [ "$bytes" = "$(val bytes)" ] || bad="$bad bytes"
  [ "$lsha" = "$(val list-sha256)" ] || bad="$bad list-sha256"
  [ -z "$bad" ] || done_ "mismatch (differs:$bad; 配置しない)"
  DEST="$WORK/projects/$name"
  [ ! -e "$DEST" ] || done_ "mismatch (destination exists: projects/$name; 上書きしない)"
  mkdir -p "$WORK/projects" && mv "$IN/$name" "$DEST" || done_ "failed (cannot place to projects/$name)"
  rm -f "$IN/BOXP-INTAKE-EXPECTED"; rmdir "$IN" 2>/dev/null
  say "placed: projects/$name"
  done_ "ok (files・bytes・list-sha256・name が一致し、projects/$name に配置)"
fi

ID="$(tr -d '[:space:]' < "$OPS_DIR/intake-id" 2>/dev/null || echo none)"
if [ -z "$ID" ] || [ "$ID" = "none" ]; then
  echo "intake: no request"
  exit 0
fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then
  echo "intake: invalid id"
  exit 0
fi
OUT="$WORK/.ops/intake/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then
  echo "intake[$ID]: already done (not rerun)"
  exit 0
fi
if [ -d "$OUT" ]; then
  echo "result: interrupted (Pod restarted or stopped before the intake finished; not rerun, change intake-id to retry) $(date -u +%FT%TZ)" >> "$SUMMARY"
  echo "intake[$ID]: previous attempt interrupted; recorded, not rerun"
  exit 0
fi
mkdir -p "$OUT/incoming"
: > "$SUMMARY"
: > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }

if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 110x14-10+10 -title "intake $ID" -e tail -n 100 -F "$PROGRESS" >/dev/null 2>&1 &
fi

sleep "$START_DELAY"
say "intake[$ID]: listening $(date -u +%FT%TZ) port=$PORT for ${LISTEN_SECONDS}s (1 接続だけ)"
python3 -I - "$BIND" "$PORT" "$LISTEN_SECONDS" "$OUT" "$0" <<'PY'
import socket, subprocess, sys
bind, port, wait, out, me = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), sys.argv[4], sys.argv[5]
srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind((bind, port))
srv.listen(1)
srv.settimeout(wait)
try:
    conn, peer = srv.accept()
except socket.timeout:
    sys.exit(3)
finally:
    srv.close()  # 2 本目は受けない
with open(out + "/progress.txt", "a") as p:
    p.write("connected from %s\n" % peer[0])
conn.settimeout(1800)
tar = subprocess.Popen(["tar", "-x", "-f", "-", "-C", out + "/incoming", "--no-same-owner"], stdin=subprocess.PIPE)
try:
    while True:
        b = conn.recv(1 << 20)
        if not b:
            break
        tar.stdin.write(b)
    tar.stdin.close()
    rc = tar.wait()
except Exception:
    tar.kill()
    tar.wait()
    rc = 99
subprocess.run(["/bin/bash", me, "__finish", out, str(rc)])
try:
    with open(out + "/summary.txt", "rb") as f:
        conn.sendall(f.read())
    conn.shutdown(socket.SHUT_WR)
except Exception:
    pass
conn.close()
PY
prc=$?
if [ "$prc" = "3" ]; then
  say "result: no-sender (${LISTEN_SECONDS}s 待っても接続が無かった)"
elif ! grep -q '^result: ' "$SUMMARY"; then
  say "result: failed (listener rc=$prc)"
fi
exit 0
