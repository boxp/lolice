#!/bin/sh
# BOXP-861: 合成データの取り込み。仕様 2 章（vault Projects/mf-dashboard-trial/spec.md）。
#   ingest.sh once [--simulate-failure]   1 回だけ取り込む（検証で kubectl exec から呼ぶ）
#   ingest.sh loop                        起動時に 1 回、その後 MF_INGEST_INTERVAL_SECONDS ごと
#                                         MF_FAILURE_DRILL_SECONDS=N > 0 なら起動ごとに 1 回だけ失敗訓練:
#                                         起動後 N 秒は取り込まない（欠測）→ ok → N 秒 → 失敗模擬 → N 秒 → ok（仕様 2 章 9）
# 上流 seed の出力は pod の標準出力（Loki に集まる）へ出さず、emptyDir 内の控えにだけ書く。
# 取り込みは flock で同時に 1 つだけ（仕様 2 章 8）。
set -eu

SRC_DIR="${MF_SRC_DIR:-/opt/mf}"
DATA_DIR="${MF_DATA_DIR:-/data}"
WORK_DIR="${MF_WORK_DIR:-/work}"
SCRIPTS="$(dirname "$0")"
umask 077

once_locked() {
  mkdir -p "$DATA_DIR/.staging"
  staging="$DATA_DIR/.staging/next.db"
  rm -f "$staging" "$staging-wal" "$staging-shm" "$staging-journal"
  if (cd "$SRC_DIR/packages/db" && DB_PATH="$staging" "$SRC_DIR/node_modules/.bin/tsx" src/seed.ts) \
      >"$WORK_DIR/last-seed.log" 2>&1; then
    node "$SCRIPTS/mf-trial.mjs" finish-ingest "$staging" "$@"
  else
    echo "ingest: upstream seed failed (details in $WORK_DIR/last-seed.log)"
    node "$SCRIPTS/mf-trial.mjs" finish-ingest --none "$@"
  fi
}

once() {
  mkdir -p "$DATA_DIR"
  (
    if ! flock -n 9; then
      echo "ingest: busy (another ingest is running)"
      exit 75
    fi
    once_locked "$@"
  ) 9>"$DATA_DIR/.ingest.lock"
}

pause() {
  sleep "$1" &
  wait $!
}

case "${1:-}" in
  once)
    shift
    once "$@"
    ;;
  loop)
    interval="${MF_INGEST_INTERVAL_SECONDS:-21600}"
    drill="${MF_FAILURE_DRILL_SECONDS:-0}"
    if [ "$drill" -gt 0 ]; then
      echo "ingest: drill missing-window ${drill}s"
      pause "$drill"
    fi
    once || true
    if [ "$drill" -gt 0 ]; then
      pause "$drill"
      once --simulate-failure || true
      pause "$drill"
      once || true
    fi
    while :; do
      pause "$interval"
      once || true
    done
    ;;
  *)
    echo "usage: ingest.sh once [--simulate-failure] | loop" >&2
    exit 2
    ;;
esac
