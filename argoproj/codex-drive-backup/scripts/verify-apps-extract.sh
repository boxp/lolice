#!/bin/sh
# BOXP-1522（Obsidian Projects/codex-drive-backup/spec.md §7-7）: 隔離復元した 4 巻の検査の前半。
# 巻ごとに verify-fsck.sh を通し、マウントせずに debugfs（読取専用で開く）で、アプリに読ませる分だけを取り出す。
# grok-videos は etcd-files.sh と同じ一覧を出すだけで、取り出さない。
# 1 巻が不合格でも残りは続ける。合格した巻は $OUT/<巻>.ok を作り、後半（verify-apps-check.sh）が見る。
# 出すのは状態と数だけ。ファイル名と中身は出さない（Pod ログは Loki の閲覧範囲に届く）。
set -u
DEVS="${VERIFY_DEVS:-/dev/verify}"
OUT="${VERIFY_OUT:-/extract}"
SCRIPTS="${VERIFY_SCRIPTS:-/scripts}"
T="${VERIFY_TMP:-/tmp}"
log() { echo "EXTRACT vol=$v $*"; }

# 所有者を変えられない警告（権限を落としているため）だけは無視する。ほかのエラーが 1 行でもあれば失敗。
rdump() {
  mkdir -p "$2" || return 1
  debugfs -R "rdump $1 $2" "$dev" > "$T/rdump.log" 2>&1
  ! grep -qv -e '^debugfs [0-9]' -e 'while changing ownership of' "$T/rdump.log"
}
ls_p() { debugfs -R "ls -p $1" "$dev" 2>/dev/null; }   # /inode/mode/uid/gid/name/size/
size_of() { ls_p "$1" | awk -F/ 'substr($3, 1, 2) == "10" { n += $7 } END { printf "%.0f", n }'; }
num() { sed -n "s/^[[:space:]]*\"$1\": \([0-9]*\),*\$/\1/p" "$T/meta.json" | head -n 1; }

# block ごとに meta.json の値と実際のファイルの大きさを出し、いちばん新しい 2 時間分と WAL だけを取り出す。
prometheus() {
  newest=; newest_min=0; blocks=0; bytes=0
  for b in $(ls_p /prometheus-db | awk -F/ 'substr($3, 1, 2) == "04" && length($6) == 26 && $6 !~ /[^0-9A-Z]/ { print $6 }'); do
    rm -f "$T/meta.json"
    debugfs -R "dump /prometheus-db/$b/meta.json $T/meta.json" "$dev" >/dev/null 2>&1
    min=$(num minTime); max=$(num maxTime)
    index=$(ls_p "/prometheus-db/$b" | awk -F/ '$6 == "index" { print $7 }')
    chunks=$(size_of "/prometheus-db/$b/chunks")
    if [ -z "$min" ] || [ -z "$max" ] || [ "${index:-0}" -eq 0 ] || [ "$chunks" -eq 0 ]; then
      log "code=bad_block block=$b"; return 1
    fi
    n=$(($(size_of "/prometheus-db/$b") + chunks))
    echo "PROM-BLOCK ulid=$b min=$min max=$max samples=$(num numSamples) series=$(num numSeries) chunks=$(num numChunks) bytes=$n"
    blocks=$((blocks + 1)); bytes=$((bytes + n))
    if [ $((max - min)) -le 7200000 ] && [ "$min" -gt "$newest_min" ]; then newest=$b; newest_min=$min; newest_max=$max; fi
  done
  echo "PROM-BLOCKS blocks=$blocks bytes=$bytes newest=$newest"
  [ -n "$newest" ] || { log "code=no_block"; return 1; }
  echo "$newest_max" > "$OUT/prometheus.block-max"
  rdump "/prometheus-db/$newest" "$OUT/prometheus" && rdump /prometheus-db/wal "$OUT/prometheus" &&
    rdump /prometheus-db/chunks_head "$OUT/prometheus"
}

for v in alertmanager grok-videos loki prometheus; do
  dev="$DEVS-$v"
  rm -rf "${OUT:?}/$v" "$OUT/$v.ok"
  log "step=fsck"
  FSCK_DEV="$dev" sh "$SCRIPTS/verify-fsck.sh" || { log "code=fsck_failed"; continue; }
  case "$v" in
    alertmanager) rdump /alertmanager-db "$OUT/$v" ;;
    grok-videos) LIST_MODE=debugfs LIST_SIDE=restore LIST_DEV="$dev" sh "$SCRIPTS/etcd-files.sh" ;;
    loki) rdump / "$OUT/$v" ;;
    prometheus) prometheus ;;
  esac || { log "code=extract_failed"; continue; }
  if [ -d "$OUT/$v" ]; then log "code=done entries=$(find "$OUT/$v" -mindepth 1 | wc -l) kib=$(du -sk "$OUT/$v" | cut -f1)"; else log "code=done"; fi
  : > "$OUT/$v.ok"
done
