#!/bin/sh
# BOXP-1078 案H（CD-06）: codex-workspace 本番ホームを restic で暗号化し、ns codex-drive-backup の
# 追記専用中継（rest:）越しに本人の Google Drive へバックアップする読む側（S3 日次と並行の追加経路）。
# 仕様: Obsidian Projects/codex-drive-backup/spec.md §3-4・§3-6。
# この Pod が持つのは PVC 専用鍵（RESTIC_PASSWORD）と中継の利用者パスワード（RESTIC_REST_PASSWORD）だけ。
# Drive 認証・本人保管の鍵は持たず、rclone も使わない。init もしない（準備 Job が本人鍵で行う）。
#
# MODE=backup : 時間帯確認 -> PVC 専用鍵で開けるまで待つ -> backup（23:00 UTC 打ち切り）
#   YIELD_URL があれば yield-watch のストリームで本体の削除開始・競合・不在を受け、RWO の本番 PVC を
#   本体に譲って exit 32（開始前・リポジトリ待ち・送信中。restic へ TERM→YIELD_GRACE_SECS で KILL。§3-6b）
#   RESTIC_URL があれば restic 本体を見張りの ok の後に取得し、RESTIC_SHA256 と一致したときだけ使う
#   （日次 Pod のイメージは本体と同じ curl で、restic を持たない。§3-6b 起動前の決まり。取得中も譲れる）
# MODE=verify : 時間帯確認 -> restic check（2%）-> 照合サブツリーを emptyDir へ restore --verify -> 本番と sha256 照合
#
# ログは 1 行 JSON（op / code と件数・バイト数）だけ。鍵・パスワード・ファイル名は出さない。
set -u

MODE=${MODE:-backup}
DATA=${DATA:-/data}
WINDOW_START_H=${WINDOW_START_H:-5}
WINDOW_END_H=${WINDOW_END_H:-21}
DEADLINE_H=${DEADLINE_H:-23}
WAIT_TRIES=${WAIT_TRIES:-30}
WAIT_SECS=${WAIT_SECS:-60}
YIELD_URL=${YIELD_URL:-}
YIELD_GRACE_SECS=${YIELD_GRACE_SECS:-6}
YIELD_CONNECT_SECS=${YIELD_CONNECT_SECS:-5}
YIELD_STALE_SECS=${YIELD_STALE_SECS:-3}
YIELD_RETRIES=${YIELD_RETRIES:-1}
YIELD_POLL_SECS=${YIELD_POLL_SECS:-1}
RESTIC_URL=${RESTIC_URL:-}
RESTIC_SHA256=${RESTIC_SHA256:-}
FETCH_SECS=${FETCH_SECS:-300}
TARGET_NS=${TARGET_NS:-codex-workspace}
TARGET_PVC=${TARGET_PVC:-codex-workspace-home}
MY_NODE=${MY_NODE:-}
MY_POD=${MY_POD:-}
SUBTREE=${SUBTREE:-Documents/obsidian-headless/BOXP/Projects}
RESTORE_DIR=${RESTORE_DIR:-/restore}
WORK=${TMPDIR:-/tmp}
HOST_TAG=codex-workspace

log() { # op code [extra-json-fields]
  printf '{"ts":"%s","mode":"%s","op":"%s","code":"%s"%s}\n' \
    "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$MODE" "$1" "$2" "${3:+,$3}"
}

restic_() { restic "$@"; }

# 低優先度で動かす（ionice が無い・効かない環境では省く）
LOWPRIO="nice -n 19"
if command -v ionice >/dev/null 2>&1 && ionice -c3 true >/dev/null 2>&1; then
  LOWPRIO="$LOWPRIO ionice -c3"
fi

# ---------------------------------------------------------------- 時間帯（§3-4）
now=${NOW_EPOCH:-$(date -u +%s)}
hour=$(( (now % 86400) / 3600 ))
if [ "$hour" -lt "$WINDOW_START_H" ] || [ "$hour" -ge "$WINDOW_END_H" ]; then
  log start outside_window "\"hour\":$hour"
  exit 10
fi
remain=$(( now - now % 86400 + DEADLINE_H * 3600 - now ))
log start started "\"hour\":$hour,\"remain_s\":$remain"
if [ -z "${RESTIC_REPOSITORY:-}" ]; then
  log repo repo_unavailable '"reason":"no_repository"'; exit 23
fi
# 鍵の Secret は optional（§3-6b 起動前の決まり）。無ければ見張りにも中継にも触れずに終わる。
if [ -z "${RESTIC_PASSWORD:-}" ] || { [ -n "${RESTIC_REST_USERNAME:-}" ] && [ -z "${RESTIC_REST_PASSWORD:-}" ]; }; then
  log repo repo_unavailable '"reason":"no_credentials"'; exit 23
fi

# ---------------------------------------------------------------- verify（§3-6）
if [ "$MODE" = verify ]; then
  if ! restic_ check --read-data-subset=2% >/dev/null 2>&1; then
    log check verify_failed; exit 40
  fi
  log check ok
  rm -rf "$RESTORE_DIR/data"
  if ! restic_ restore latest --host "$HOST_TAG" --include "/data/$SUBTREE" \
        --target "$RESTORE_DIR" --verify >/dev/null 2>&1; then
    log restore verify_failed; exit 40
  fi
  base="$RESTORE_DIR/data/$SUBTREE"
  list="$WORK/restored.list"
  if [ -d "$base" ]; then (cd "$base" && find . -type f) > "$list"; else : > "$list"; fi
  restored=0; compared=0; matched=0; changed=0; mismatch=0
  while IFS= read -r rel; do
    restored=$((restored + 1))
    live="$DATA/$SUBTREE/${rel#./}"
    got="$base/${rel#./}"
    [ -f "$live" ] || { changed=$((changed + 1)); continue; }
    if [ "$(stat -c '%s %Y' "$live")" != "$(stat -c '%s %Y' "$got")" ]; then
      changed=$((changed + 1)); continue
    fi
    compared=$((compared + 1))
    a=$(sha256sum < "$live" | cut -d' ' -f1)
    b=$(sha256sum < "$got" | cut -d' ' -f1)
    if [ "$a" = "$b" ]; then matched=$((matched + 1)); else mismatch=$((mismatch + 1)); fi
  done < "$list"
  counts="\"restored\":$restored,\"compared\":$compared,\"matched\":$matched,\"changed\":$changed,\"mismatch\":$mismatch"
  if [ "$restored" -lt 1 ] || [ "$compared" -lt 1 ] || [ "$mismatch" -ne 0 ]; then
    log compare verify_failed "$counts"; exit 40
  fi
  log compare done "$counts"
  exit 0
fi

# ---------------------------------------------------------------- 本体に譲る（§3-6b、方式 B1）
# RWO の本番 PVC を掴んだまま本体の作り直しを妨げないため、ns codex-drive-backup の yield-watch が
# Kubernetes API の期限付き List（毎秒、鮮度があるときだけ ok・heartbeat）で見ている本体の削除開始・競合 Pod・不在を、1 行ずつのストリームで受ける。
# この Pod 自身は API に触れない（SA トークンなし）。YIELD_URL が空（run-1・verify-1）なら見張らない。
yielded="$WORK/yielded"   # 中身は譲る理由（a-z と _ だけ）
ywok="$WORK/yw.ok"        # 最初の ok を受けた印
curf="$WORK/current.pid"  # いま止める対象（待ちのループまたは restic）
ywpid=''
rm -f "$yielded" "$ywok" "$curf"

# 生きているか（終わって回収待ちのゾンビは死んでいる扱い。kill -0 はゾンビにも成功するため）
alive() { [ -r "/proc/$1/stat" ] && [ "$(cut -d\) -f2 "/proc/$1/stat" 2>/dev/null | cut -c2)" != Z ]; }
# pid とその子孫を KILL（BusyBox timeout・nice・ionice は exec するので restic 本体に届く。GNU timeout でも残さない）
signal_tree() { # SIG pid: 子孫を先に集めてから送る（親が先に消えると子が孤児になり辿れないため）
  for c in $(pgrep -P "$2" 2>/dev/null); do signal_tree "$1" "$c"; done
  kill "-$1" "$2" 2>/dev/null
}
kill_tree() { signal_tree KILL "$1"; }
# 対象と子孫（待ちループの sleep など）に TERM を送り、YIELD_GRACE_SECS 待っても残れば KILL
# （restic は TERM でロックを外して終わる）
stop_pid() {
  [ -n "$1" ] || return 0
  alive "$1" || return 0
  signal_tree TERM "$1"
  i=0
  while alive "$1" && [ "$i" -lt "$YIELD_GRACE_SECS" ]; do sleep 1; i=$((i + 1)); done
  alive "$1" && kill_tree "$1"
  return 0
}
# 譲ると決める（最初の理由だけ残す）→ その時の対象を止める
yield_now() {
  [ -f "$yielded" ] || printf '%s' "$1" > "$yielded"
  stop_pid "$(cat "$curf" 2>/dev/null)"
}
# 見張り: ストリームを開き YIELD_POLL_SECS ごとに読む。yield 行で止める。切れた・YIELD_STALE_SECS 行が来ない
# ときは張り直し、ok/heartbeat を 1 行も受けられない接続か行が止まった接続が YIELD_RETRIES 回（既定 1＝すぐ）続いたら
# 見張り不能として止める（ok だけ返して黙る見張りに掴み続けさせない）。
yw_loop() {
  url="$YIELD_URL?ns=$TARGET_NS&pvc=$TARGET_PVC&node=$MY_NODE&self=$MY_POD"
  s="$WORK/yw.stream"; fails=0
  while :; do
    : > "$s"
    wget -q -O "$s" "$url" >/dev/null 2>&1 &
    g=$!; got=0; stale=0; size=0; last=$(date +%s)
    while :; do
      if grep -q '^yield:' "$s" 2>/dev/null; then
        r=$(grep -m 1 '^yield:' "$s" | cut -d: -f2 | tr -cd 'a-z_'); kill_tree "$g"; wait "$g" 2>/dev/null
        yield_now "${r:-unknown}"; return 0
      fi
      n=$(wc -c < "$s" 2>/dev/null || echo 0)
      if [ "$n" -ne "$size" ]; then
        size=$n; last=$(date +%s)
        if grep -q -e '^ok$' -e '^heartbeat$' "$s" 2>/dev/null; then got=1; : > "$ywok"; fi
        # 数え直すのは heartbeat まで届いた（見張りが動き続けている）ときだけ
        if grep -q '^heartbeat$' "$s" 2>/dev/null; then fails=0; fi
      fi
      alive "$g" || break
      if [ $(( $(date +%s) - last )) -ge "$YIELD_STALE_SECS" ]; then stale=1; kill_tree "$g"; break; fi
      sleep "$YIELD_POLL_SECS"
    done
    wait "$g" 2>/dev/null
    if grep -q '^yield:' "$s" 2>/dev/null; then
      r=$(grep -m 1 '^yield:' "$s" | cut -d: -f2 | tr -cd 'a-z_'); yield_now "${r:-unknown}"; return 0
    fi
    # ok/heartbeat を 1 行も受けられなかった接続と、途中で行が止まった（STALE）接続を数える
    if [ "$got" = 0 ] || [ "$stale" = 1 ]; then fails=$((fails + 1)); fi
    if [ "$fails" -ge "$YIELD_RETRIES" ]; then yield_now watcher_unreachable; return 0; fi
    sleep 1
  done
}
yw_stop() {
  if [ -n "$ywpid" ]; then kill_tree "$ywpid"; wait "$ywpid" 2>/dev/null; fi
  ywpid=''
}
yreason() { tr -cd 'a-z_' < "$yielded" 2>/dev/null; }
# Job 自身への TERM（drain・削除）: 対象を止め（TERM→上限で KILL）、譲った扱いで exit 32
on_term() {
  [ -f "$yielded" ] || printf '%s' job_terminated > "$yielded"
  stop_pid "$(cat "$curf" 2>/dev/null)"
  yw_stop
  log "${phase_op:-yield}" yielded "\"reason\":\"$(yreason)\",\"phase\":\"${phase:-start}\""
  exit 32
}
phase=start; phase_op=yield
if [ -n "$YIELD_URL" ]; then
  trap on_term TERM INT
  ( yw_loop ) >/dev/null 2>&1 &
  ywpid=$!
  # 最初の ok（または yield）を YIELD_CONNECT_SECS まで待つ。来なければ restic を呼ばずに止める。
  i=0
  while [ ! -f "$ywok" ] && [ ! -f "$yielded" ] && [ "$i" -lt "$YIELD_CONNECT_SECS" ]; do sleep 1; i=$((i + 1)); done
  if [ -f "$yielded" ] || [ ! -f "$ywok" ]; then
    [ -f "$yielded" ] || printf '%s' watcher_unreachable > "$yielded"
    yw_stop
    log yield yielded "\"reason\":\"$(yreason)\",\"phase\":\"start\""; exit 32
  fi
  log watch ok
fi

# ---------------------------------------------------------------- restic 本体の取得（§3-6b 起動前の決まり）
# 見張りが動いている間に取る（取得中に譲るときは wget を止める）。固定 sha256 と一致しなければ使わない。
if [ -n "$RESTIC_URL" ]; then
  phase=fetch; phase_op=fetch
  rdir="$WORK/bin"; rbin="$rdir/restic"
  mkdir -p "$rdir"; rm -f "$rbin"
  timeout "$FETCH_SECS" wget -q -O "$rbin" "$RESTIC_URL" >/dev/null 2>&1 &
  fpid=$!
  echo "$fpid" > "$curf"
  [ -f "$yielded" ] && stop_pid "$fpid"
  wait "$fpid"
  frc=$?
  while kill -0 "$fpid" 2>/dev/null; do wait "$fpid"; frc=$?; done
  if [ -f "$yielded" ]; then
    rm -f "$rbin"; yw_stop; log yield yielded "\"reason\":\"$(yreason)\",\"phase\":\"fetch\""; exit 32
  fi
  got=$(sha256sum < "$rbin" 2>/dev/null | cut -d' ' -f1)
  if [ "$frc" -ne 0 ] || [ -z "$RESTIC_SHA256" ] || [ "$got" != "$RESTIC_SHA256" ]; then
    rm -f "$rbin"; yw_stop; log fetch restic_unverified "\"rc\":$frc"; exit 25
  fi
  chmod 0755 "$rbin"
  PATH="$rdir:$PATH"; export PATH
  log fetch ok
fi

# ---------------------------------------------------------------- リポジトリ待ち（§3-4）
# 準備 Job（本人鍵で init・PVC 専用鍵を追加）が済むまで待つ。自分では init しない。待つ間も見張る。
phase=repo_wait
( i=1
  while :; do
    if restic_ cat config >/dev/null 2>&1; then log repo ready "\"tries\":$i"; exit 0; fi
    if [ "$i" -ge "$WAIT_TRIES" ]; then log repo repo_unavailable "\"tries\":$i"; exit 23; fi
    i=$((i + 1))
    sleep "$WAIT_SECS" >/dev/null 2>&1
  done ) &
rpid=$!
echo "$rpid" > "$curf"
[ -f "$yielded" ] && stop_pid "$rpid"
wait "$rpid"
rrc=$?
# trap で wait が途中で返った場合も、対象が終わるまで待つ
while kill -0 "$rpid" 2>/dev/null; do wait "$rpid"; rrc=$?; done
if [ -f "$yielded" ]; then
  yw_stop; log yield yielded "\"reason\":\"$(yreason)\",\"phase\":\"repo_wait\""; exit 32
fi
if [ "$rrc" -ne 0 ]; then yw_stop; exit 23; fi

# ---------------------------------------------------------------- backup
phase=backup; phase_op=backup
out="$WORK/backup.jsonl"
t0=$(date -u +%s)
# shellcheck disable=SC2086
timeout "$remain" $LOWPRIO restic backup --json \
  --host "$HOST_TAG" --tag boxp1078 --one-file-system --exclude-caches \
  --exclude "$DATA/.cache" "$DATA" > "$out" 2>/dev/null &
bpid=$!
echo "$bpid" > "$curf"
# 送信を始める前後に見張りが譲りを決めていたら、すぐ止める。
[ -f "$yielded" ] && stop_pid "$bpid"
wait "$bpid"
rc=$?
while kill -0 "$bpid" 2>/dev/null; do wait "$bpid"; rc=$?; done
yw_stop
elapsed=$(( $(date -u +%s) - t0 ))
errors=$(grep -c '"message_type":"error"' "$out" 2>/dev/null)
# 件数だけ取り出す（ファイル名は出さない。日次 Pod の curl イメージには JSON 整形の道具が無いので grep で拾う）
sline=$(grep '"message_type":"summary"' "$out" 2>/dev/null | tail -n 1)
summary=''
for k in files_new files_changed files_unmodified data_added total_files_processed total_bytes_processed; do
  v=$(printf '%s' "$sline" | grep -o "\"$k\":[0-9][0-9]*" | head -n 1)
  [ -n "$v" ] && summary="${summary:+$summary,}$v"
done
fields="\"rc\":$rc,\"elapsed_s\":$elapsed,\"errors\":${errors:-0}${summary:+,$summary}"
rm -f "$out"

if [ -f "$yielded" ]; then
  log backup yielded "$fields,\"reason\":\"$(yreason)\""; exit 32
fi
case "$rc" in
  0) log backup done "$fields"; exit 0 ;;
  3) log backup done "$fields"; log backup partial "\"errors\":${errors:-0}"; exit 0 ;;
esac
if [ "$elapsed" -ge "$remain" ]; then
  log backup deadline "$fields"; exit 30
fi
log backup backup_failed "$fields"; exit 31
