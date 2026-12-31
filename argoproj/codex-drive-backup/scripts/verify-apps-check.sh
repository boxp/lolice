#!/bin/sh
# BOXP-1522（Obsidian Projects/codex-drive-backup/spec.md §7-7）: 隔離復元した 4 巻の検査の後半。
# 前半が取り出した中身で起動した alertmanager・loki・prometheus（同じ Pod の sidecar、127.0.0.1 だけ）に数を聞く。
# 本番の同じ時刻の数との比較は担当がする。ここで不合格にするのは、起動しない・答えない・0 件の時だけ。
# 出すのは時刻と数だけ。ログ本文・ラベルは出さない。
set -u
OUT="${VERIFY_OUT:-/extract}"
AM="${AM_URL:-http://127.0.0.1:9093}"
LOKI="${LOKI_URL:-http://127.0.0.1:3100}"
PROM="${PROM_URL:-http://127.0.0.1:9090}"
WAIT="${READY_SECONDS:-900}"
: "${SNAPSHOT_EPOCH:?控えを取った時刻（UNIX 秒）}" "${LOKI_FROM_EPOCH:?丸 1 時間の数え始め（UNIX 秒）}" "${LOKI_PAST_EPOCHS:?過去ログから抜き取る時刻（UNIX 秒、空白区切り）}"
failed=0
log() { echo "CHECK vol=$v $*"; }
ng() { log "code=$*"; failed=1; }
iso() { date -u -d "@$1" +%Y-%m-%dT%H:%M:%SZ; }
get() { wget -q -T 300 -O - "$1" 2>/dev/null; }
ready() { n=0; until get "$1" >/dev/null; do n=$((n + 1)); [ "$n" -lt "$WAIT" ] || return 1; sleep 1; done; }
# 1 つの値だけを返す問い合わせの答え（"value":[時刻,"数"]）から数を取る。無ければ空。
value() { get "$1" | sed -n 's/.*"value":\[[0-9.]*,"\([0-9]*\)"\].*/\1/p'; }
begin() { v=$1; [ -e "$OUT/$v.ok" ] || { ng not_extracted; return 1; }; }

begin grok-videos && log "code=done"

if begin alertmanager; then
  if ready "$AM/-/ready"; then
    nflog=$(wc -c < "$OUT/alertmanager/alertmanager-db/nflog" | tr -d ' ')
    silences=$(get "$AM/metrics" | awk '/^alertmanager_silences\{/ { n += $2 } END { printf "%d", n }')
    if [ "${nflog:-0}" -gt 0 ]; then log "code=done nflog_bytes=$nflog silences=$silences"; else ng "empty_nflog"; fi
  else ng not_ready; fi
fi

# $1 までの 1 時間の行数を出す。0 行なら zero に足す。
loki_hour() {
  c=$(value "$LOKI/loki/api/v1/query?query=$q&time=$1")
  echo "LOKI-HOUR t=$(iso "$1") lines=${c:-0}"
  [ "${c:-0}" -gt 0 ] || zero=$((zero + 1))
}
if begin loki; then
  if ready "$LOKI/ready"; then
    # sum(count_over_time({namespace=~".+"}[1h]))
    q='sum(count_over_time(%7Bnamespace%3D~%22.%2B%22%7D%5B1h%5D))'
    t=$LOKI_FROM_EPOCH; hours=0; past=0; zero=0
    while [ "$t" -le $((SNAPSHOT_EPOCH - 300)) ]; do loki_hour "$t"; hours=$((hours + 1)); t=$((t + 3600)); done
    for t in $LOKI_PAST_EPOCHS; do loki_hour "$t"; past=$((past + 1)); done
    if [ "$hours" -gt 0 ] && [ "$zero" -eq 0 ]; then log "code=done hours=$hours past=$past"; else ng "empty_hours hours=$hours past=$past zero=$zero"; fi
  else ng not_ready; fi
fi

if begin prometheus; then
  if ready "$PROM/-/ready"; then
    max=$(cat "$OUT/prometheus.block-max")
    bt="$(((max - 1) / 1000)).$(printf %03d $(((max - 1) % 1000)))"   # block の最後の 1 ms 前。範囲は (t-2h, t] なので、ちょうど block の中だけになる
    ht=$(((SNAPSHOT_EPOCH - 120) / 600 * 600))
    b=$(value "$PROM/api/v1/query?query=sum(count_over_time(up%5B2h%5D))&time=$bt")
    h=$(value "$PROM/api/v1/query?query=sum(count_over_time(up%5B10m%5D))&time=$ht")
    echo "PROM-UP part=block t=$bt samples=${b:-0}"
    echo "PROM-UP part=wal t=$ht samples=${h:-0}"
    if [ "${b:-0}" -gt 0 ] && [ "${h:-0}" -gt 0 ]; then log "code=done"; else ng empty_result; fi
  else ng not_ready; fi
fi

v=all
if [ "$failed" -eq 0 ]; then log "code=done"; else log "code=failed"; fi
exit "$failed"
