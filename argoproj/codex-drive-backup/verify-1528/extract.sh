#!/bin/sh
# BOXP-1528（Obsidian Projects/codex-drive-backup/spec.md §7-7b）: 隔離復元した 13 巻の検査の前半。
# 巻ごとに verify-fsck.sh を通し、使っている inode と量を数える。アプリに読ませる巻だけ、マウントせずに debugfs で取り出す。
# 1 巻が不合格でも残りは続ける。通った巻は $OUT/<巻>.ok を作り、後半（postgres.sh・check.bb）が見る。
# 出すのは状態と数だけ。ファイル名と中身は出さない（Pod のログは Loki の閲覧範囲に届く）。
set -u
DEVS="${VERIFY_DEVS:-/dev/verify}"
OUT="${VERIFY_OUT:-/extract}"
SCRIPTS="${VERIFY_SCRIPTS:-/scripts}"
T="${VERIFY_TMP:-/tmp}"
: "${VERIFY_VOLUMES:?検査する巻の名前（空白区切り）}"
log() { echo "EXTRACT vol=$v $*"; }
# 後ろの postgres は uid 999 で動く。自分の写しと結果を書けるように、取り出し先を開けておく。
chmod 1777 "$OUT" || exit 1

# 権限を落としているので、持ち主は変えられない。その警告だけは無視し、ほかの行が 1 つでもあれば失敗にする。
take() {
  debugfs -R "rdump $1 $OUT/$v" "$dev" > "$T/rdump.log" 2>&1
  ! grep -qv -e '^debugfs [0-9]' -e 'while changing ownership of' "$T/rdump.log"
}
# 全ページを照らす。sqlite3 の CLI はどのイメージにも無いので、python の標準ライブラリを使う。
sqlite_ok() { [ "$(python3 -I -c 'import sqlite3, sys; print(sqlite3.connect(sys.argv[1]).execute("PRAGMA integrity_check").fetchone()[0])' "$1" 2>/dev/null)" = ok ]; }
has() { debugfs -R "stat $1" "$dev" 2>/dev/null | grep -q '^Inode:'; }

# superblock の空きの数は、付けた時のまま古いことがある。ジャーナルに載る block group ごとの数を足すと、控えの時刻の値になる。
usage() {
  dumpe2fs "$dev" 2>/dev/null | awk -v v="$v" '
    /^Inode count:/ { ic = $3 } /^Block count:/ { bc = $3 } /^Block size:/ { bs = $3 }
    $2 == "free" && $3 == "blocks," && $5 == "free" { fb += $1; fi += $4; g++ }
    END { if (!g) exit 1; printf "EXT4 vol=%s inodes=%.0f bytes=%.0f size=%.0f\n", v, ic - fi, (bc - fb) * bs, bc * bs }'
}

for v in $VERIFY_VOLUMES; do
  dev="$DEVS-$v"
  # 置き場は fsck の前に作る。無いと、不合格の時に clickhouse のコンテナが subPath を付けられない。合格の印は .ok だけ。
  rm -rf "${OUT:?}/$v" "$OUT/$v.ok" && mkdir -p "$OUT/$v" || exit 1
  log "step=fsck"
  # 先にジャーナルだけを流して数える。控えの時に「消したのにまだ開いていたファイル」は本番の値に入っているが、e2fsck が片付けてしまう。
  # tune2fs は、設定を書く前にジャーナルを流す（continue は今と同じ値）。debugfs は、流す前の古い bitmap を読んで開けないことがある。
  used=
  tune2fs -e continue "$dev" > /dev/null 2>&1 && used=$(usage)
  FSCK_DEV="$dev" sh "$SCRIPTS/verify-fsck.sh" || { log "code=fsck_failed"; continue; }
  [ -n "$used" ] || { log "code=usage_failed"; continue; }
  echo "$used"
  why=extract_failed
  case "$v" in
    # アプリがデータの全部を読む巻
    langfuse-minio | palserver | palserver-2 | studio-data) take / ;;
    # 壊れていて表から外された部品を、起動の前に控える。控えの時にもう在った物は本番にも在るので、check.bb は増えた分だけを見る。
    langfuse-clickhouse) take / && (cd "$OUT/$v" && find . -path '*/detached/broken*' -prune) > "$OUT/$v.broken" ;;
    # postgres は uid 999 で動く。取り出した物は root の持ち物なので、写せるように読み取りだけ開ける。
    langfuse-postgres) take / && chmod -R a+rX "$OUT/$v" ;;
    grafana)
      take /grafana.db && { ! has /grafana.db-wal || take /grafana.db-wal; } &&
        { ! has /grafana.db-journal || take /grafana.db-journal; } &&
        { why=sqlite_ng; sqlite_ok "$OUT/$v/grafana.db"; } ;;
    dora-metrics) take /ledger.edn ;;
    # ファイルだけの巻は、ここまでの確認で終わり
    *) rmdir "$OUT/$v" ;;
  esac || { log "code=$why"; continue; }
  if [ -d "$OUT/$v" ]; then
    log "code=done entries=$(find "$OUT/$v" -mindepth 1 | wc -l) kib=$(du -sk "$OUT/$v" | cut -f1)"
  else log "code=done"; fi
  : > "$OUT/$v.ok"
done
