#!/bin/bash
# BOXP-865 段階 1.5（TD-06）: 公式 Unity CLI（unity-cli 1.1.0、イメージに固定）だけを使い、
# 隔離した空プロジェクトを Unity 2022.3.22f1 で Windows 向けに 1 回ビルドする。
#
# - init container `cli-build` から呼ばれる。ops/cli-build-id が none 以外で、まだ結果が無いときだけ動く。
# - Editor は CLI が batch mode で起動する（Unity 規約 2026-11-16 版 §26 の「Unity CLI を通した
#   本人運用のエージェント」。チケットの CD-03/CD-04）。Editor を直接起動する旧 request-id 経路は使わない。
# - CLI へのサインイン・規約への同意・ライセンスの取得はしない（Owner が Hub で取得済みのものを使う）。
#   それらが要ると分かったら、迂回せずにその結果を書いて終わる。
# - 空プロジェクトは /work/.ops/cli-build/<id>/ の中だけに作る（購入素材・既存プロジェクトには触れない）。
# - 結果は /work/.ops/cli-build/<id>/ に残し、要約（4KB 未満）を termination message に書く。
#   pods/log の権限が無くても `kubectl get pod` で読める。ライセンスの中身・アカウント名・トークンは出さない。
# - Pod の起動を止めないよう、失敗しても exit 0 で終わる。
set -uo pipefail

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/cli-build-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
EDITOR_VERSION=2022.3.22f1
# CLI は <版>/Editor/Unity の形のパスでないと Editor と認めないので、HOME の PVC にリンクを置いて登録する。
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
TERM_LOG="${TERM_LOG:-/dev/termination-log}"

# BOXP-884 TD-03（CD-02）: 本体コンテナ（Hub・Editor）が起動する前に、home の重複 Editor の撤去を 1 回だけ試す
# （ops/home-editor-prune.sh。home-editor-prune-id が none なら何もしない）。要約は下の termination message の先頭に出す。
if [ -f "$OPS_DIR/home-editor-prune.sh" ]; then
  /bin/bash "$OPS_DIR/home-editor-prune.sh" >/dev/null 2>&1 || true
fi
# BOXP-920: Owner 立ち会いアップロードの準備（ops/upload-prep.sh）の事後確認だけを、Editor の起動前に 1 回行う
# （結果がある id でまだなら、SampleScene が変わっていれば開始前のコピーから戻す。新しい準備は始めない）。
if [ -f "$OPS_DIR/upload-prep.sh" ]; then
  UPLOAD_PREP_POST_CHECK_ONLY=1 /bin/bash "$OPS_DIR/upload-prep.sh" >/dev/null 2>&1 || true
fi
prune_summary() {
  local s key
  s=$(ls -t "$WORK"/.ops/home-editor-prune/*/summary.txt 2>/dev/null | head -n1)
  [ -n "$s" ] || return 0
  # 成否・回収量・空きの行を先に出す（kept 等が長くても切れないように）。
  key='^(result|freed|home-avail|cd01|opt-unity|editor-link|license|removed): '
  { head -n1 "$s"; tail -n +2 "$s" | grep -E "$key"; tail -n +2 "$s" | grep -vE "$key"; } | cut -c1-160 | head -c 800
}


# 終わった回の原因を読むための要点（読むだけ。CLI・Editor の起動やビルドはしない）。runner は pods/log と
# PVC を読めないので、残っているログの末尾を termination message に出す。token・password・cookie などを
# 含む行は出さず、メールアドレス・URL・長い英数字列は伏せる。
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-160}" | tail -n "$1"
}
disk_usage() {
  local d
  for d in "$HOME" "$WORK"; do
    echo "disk: $d $(df -B1M --output=size,used,avail "$d" | tail -n1 | awk '{print "size="$1"M used="$2"M avail="$3"M"}')"
    du -x -B1M -d 3 "$d" 2>/dev/null | awk '$1 >= 200' | sort -rn | head -n 10 \
      | sed -E "s#\t$HOME#\t~#; s#\t$WORK#\t/work#" | awk -F'\t' '{print "  du: " $2 " " $1 "M"}' | cut -c1-110
  done
}
if [ -z "$ID" ] || [ "$ID" = "none" ]; then
  # BOXP-865 TD-08: 本体コンテナの ops（ops/owner-build.sh）が前回の Pod で書いた要約を出す（読むだけ）。
  # runner は pods/log と PVC を読めないので、Pod の作り直しのたびに最新の回をここで確かめる。
  # BOXP-884: sdk-probe（ops/sdk-probe.sh）の要約がそれより新しければ、そちらを出す（読むだけ）。
  # 成否を決める行（result・total・memory・library・batch・gui・artifact）を先に出し、残り（各確認項目）は
  # 行単位で 4000 バイトに収まるところまで出す。要約の行は sdk-probe.sh が伏せ字にしたものだけ。
  probe=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/sdk-probe/*/summary.txt 2>/dev/null | head -n1)
  last=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/owner-build/*/summary.txt 2>/dev/null | head -n1)
  # BOXP-884: 搬入（ops/intake.sh）の要約が sdk-probe・owner-build より新しければ、そちらを出す（読むだけ）。
  intake=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/intake/*/summary.txt 2>/dev/null | head -n1)
  # BOXP-884 TD-05: 初回取り込み（ops/project-import.sh）の要約がほかのどれより新しければ、そちらを出す（読むだけ）。
  # 成否を決める行（result・total・memory・library・batch・gui・prefabs・manifest）を先に出し、残りは行単位で切る。
  import=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/project-import/*/summary.txt 2>/dev/null | head -n1)
  # BOXP-915: 現用アバターのビルド（ops/avatar-build.sh）の要約がほかのどれより新しければ、そちらを出す（読むだけ）。
  # 成否を決める行（result・total・gui・scene 等）と結果ファイルの要点（target・build・logged-in 等）を先に出す。
  abuild=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/avatar-build/*/summary.txt 2>/dev/null | head -n1)
  # BOXP-920: 段階 4 の準備（ops/upload-prep.sh）の要約がほかのどれより新しければ、そちらを出す（読むだけ）。
  uprep=$(ls -t "${VRCHAT_UNITY_WORK:-/work}"/.ops/upload-prep/*/summary.txt 2>/dev/null | head -n1)
  newest=$(ls -t $uprep $abuild $import $intake $probe $last 2>/dev/null | head -n1)
  if [ -n "$uprep" ] && [ "$newest" = "$uprep" ]; then
    key='^(result|post-check|post-check-pending|total|gui|scene|shader-plugin|stale-cleanup|memory|home avail|probe-package|  pre-fail|  plugin-log|  gui: (target|target-matches|scene-opened|perf[a-z-]*|selected|panel-window|logged-in|ready|not-ready|[a-z-]*exception[^:]*)): '
    {
      echo "upload-prep[$(basename "$(dirname "$uprep")")]: last summary"
      grep -E "$key" "$uprep" | cut -c1-300
      grep -vE "$key" "$uprep" | cut -c1-200 | awk '{ n += length($0) + 1; if (n > 1500) exit; print }'
    } | head -c 4000 | tee "$TERM_LOG"
  elif [ -n "$abuild" ] && [ "$newest" = "$abuild" ]; then
    key='^(result|total|gui|scene|assets-new-or-changed|memory|disk|home avail|probe-package|  pre-fail|  artifact-dir|  gui: (target|target-matches|scene-opened|panel-window|try-get-builder|build[a-z-]*|logged-in|done|[a-z-]*exception[^:]*)): '
    {
      echo "avatar-build[$(basename "$(dirname "$abuild")")]: last summary"
      grep -E "$key" "$abuild" | cut -c1-300
      grep -vE "$key" "$abuild" | cut -c1-200 | awk '{ n += length($0) + 1; if (n > 1800) exit; print }'
    } | head -c 4000 | tee "$TERM_LOG"
  elif [ -n "$import" ] && [ "$newest" = "$import" ]; then
    key='^(result|total|memory|library|disk|batch|gui|prefabs|manifest|home avail|probe-package): '
    {
      echo "project-import[$(basename "$(dirname "$import")")]: last summary"
      grep -E "$key" "$import" | cut -c1-300
      grep -vE "$key" "$import" | cut -c1-200 | awk '{ n += length($0) + 1; if (n > 2600) exit; print }'
    } | head -c 4000 | tee "$TERM_LOG"
  elif [ -n "$intake" ] && { [ -z "$probe" ] || [ "$intake" -nt "$probe" ]; } && { [ -z "$last" ] || [ "$intake" -nt "$last" ]; }; then
    {
      echo "intake[$(basename "$(dirname "$intake")")]: last summary"
      cut -c1-300 "$intake" | head -n 40
    } | head -c 4000 | tee "$TERM_LOG"
  elif [ -n "$probe" ] && { [ -z "$last" ] || [ "$probe" -nt "$last" ]; }; then
    key='^(result|total|memory|library|batch|gui|artifact): '
    {
      echo "sdk-probe[$(basename "$(dirname "$probe")")]: last summary"
      grep -E "$key" "$probe" | cut -c1-400
      grep -vE "$key" "$probe" | cut -c1-200 | awk '{ n += length($0) + 1; if (n > 3000) exit; print }'
    } | head -c 4000 | tee "$TERM_LOG"
  elif [ -n "$last" ]; then
    od=$(dirname "$last")
    # BOXP-865 TD-08: 1 回目（owner-win64-20261201-1）は要約の失敗理由が画面で切れて読めなかったので、
    # 要約を短くし、出力ディレクトリのファイルと Editor ログのエラー行（伏せ字済み）も出す（読むだけ）。
    # 成否を決める行（result・total・memory・build・artifact）は要約が長くても切れないよう先に全部出し、
    # それ以外の行（進み具合・build-log の要点）だけを行単位で 1000 バイトまでに切る。
    key='^(result|total|memory|build|artifact): '
    {
      echo "owner-build[$(basename "$od")]: last summary"
      grep -E "$key" "$last" | cut -c1-700
      grep -vE "$key" "$last" | grep -vE '^  (editor-tail|build-stderr): ' | cut -c1-200 | awk '{ n += length($0) + 1; if (n > 1000) exit; print }'
      echo "diag: files: $(cd "$od" 2>/dev/null && find . -mindepth 1 -maxdepth 3 -printf '%P:%s ' | head -c 500)"
      if [ -f "$od/build-editor.log" ]; then
        echo "diag: build Editor.log lines=$(wc -l < "$od/build-editor.log")"
        grep -nE 'error|Error|ERROR|Exception|[Ff]ailed|Build Finished|not supported|[Mm]issing|BuildPlayer|Switching|Win64|Aborting|Exiting batchmode' "$od/build-editor.log" \
          | grep -vE 'Licensing|ALLOC_|Peak |Block |^[0-9]+:\s*$' | redact 16 140 | sed 's/^/  ed: /'
      fi
      [ -s "$od/build.err" ] && grep -vE '"type":"progress"' "$od/build.err" | redact 4 150 | sed 's/^/  err: /'
    } | head -c 4000 | tee "$TERM_LOG"
  else
    echo "cli-build: no request; owner-build: no summary yet" | tee "$TERM_LOG"
  fi
  # BOXP-884 TD-02（読むだけ）: home PVC の急増の内訳。df と、200MB 以上のディレクトリの名前と大きさだけを出す
  # （ファイルの中身は読まない。資格情報の置き場は小さいので出ない）。termination message の 4KB に収めるため
  # 内訳を先頭 900 バイトに置き、上の要約は残りに切る。
  # /dev には新しいファイルを作れない（1 回目は "$TERM_LOG.new" が作れず内訳が出なかった）ので、変数で組み立てて上書きする。
  msg=$(
    prune_summary 2>/dev/null
    disk_usage 2>/dev/null | head -c 900
    head -c 2300 "$TERM_LOG"
  )
  printf '%s\n' "$msg" > "$TERM_LOG"
  exit 0
fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then
  echo "cli-build: invalid id" | tee "$TERM_LOG"
  exit 0
fi
diagnose() {
  local out="$1" lic_log
  echo "diag: files: $(cd "$out" 2>/dev/null && find . -mindepth 1 -maxdepth 2 -printf '%P:%s ' | head -c 400)"
  if [ -f "$out/02-create-editor.log" ]; then
    echo "diag: create Editor.log lines=$(wc -l < "$out/02-create-editor.log") bytes=$(stat -c %s "$out/02-create-editor.log")"
    redact 14 < "$out/02-create-editor.log" | sed 's/^/  ed: /'
  else
    echo "diag: create Editor.log: none"
  fi
  if [ -s "$out/02-create.err" ]; then redact 4 < "$out/02-create.err" | sed 's/^/  err: /'; fi
  # 失敗した回の時間帯（summary の start から total 秒）に CLI が書いた記録だけを出す。
  # BOXP-865: 末尾を出すだけでは後の Pod 起動時の記録しか見えず、create 中に CLI が何を待っていたか分からなかった。
  local start total end lines
  start=$(sed -n 's/.*: start \([0-9T:-]*Z\) .*/\1/p' "$out/summary.txt" | head -n1)
  total=$(sed -n 's/^total: \([0-9]*\)s$/\1/p' "$out/summary.txt" | head -n1)
  if [ -n "$start" ] && [ -n "$total" ]; then
    end=$(date -u -d "$start + $((total + 5)) seconds" +%FT%TZ 2>/dev/null)
    lines=$(cat "$HOME"/.config/unityhub/logs/cli-log*.json 2>/dev/null \
      | jq -Rrc --arg s "${start%Z}" --arg e "${end%Z}" \
          'fromjson? | select(type == "object" and (.time // "") >= $s and (.time // "") <= $e)
           | "\(.time[11:19]) p\(.pid) \(.moduleName // "-") \(.level // "-") \(.msg // "")\(if .context then " " + (.context | tostring) else "" end)"' 2>/dev/null)
    echo "diag: cli-log in $start..$end lines=$(printf '%s' "$lines" | grep -c .)"
    # BOXP-865: 先頭 6 行（--version と auth status）と末尾 10 行（打ち切り後に本体コンテナの Hub が
    # 書いた記録）は前回までに読めたので、打ち切りまでの間（editors 登録と projects create）を出す。
    local kill_at
    kill_at=$(date -u -d "$start + $total seconds" +%T 2>/dev/null)
    printf '%s\n' "$lines" | tail -n +7 | awk -v k="${kill_at:-99:99:99}" '$1 < k' | head -n 22 \
      | grep . | redact 22 130 | sed 's/^/  cli: /'
    lic_log=$(ls -t "$HOME"/.config/unity3d/Unity/Unity.Licensing.Client*.log 2>/dev/null | head -n1)
    if [ -n "$lic_log" ]; then
      echo "diag: licensing-client lines in window=$(awk -v s="${start:0:10} ${start:11:8}" -v e="${end:0:10} ${end:11:8}" 'substr($0,1,19) >= s && substr($0,1,19) <= e' "$lic_log" | wc -l)"
    fi
  else
    echo "diag: no start/total in summary"
  fi
}

# BOXP-865 CD-07（3 回目）: runner が pods/log を読めるようになったので、create・build の間、30 秒ごとに
# 進み具合を標準出力（kubectl logs -c cli-build）に出す。2 回目は create が auth broker への問い合わせの後、
# Editor を起動しないまま 30 分止まったので、そのとき動いているプロセス（名前・状態・待ち箇所）、CLI ログの
# 新しい行、Editor.log の大きさ、メモリを見る。出すものは redact を通し、環境変数・ファイルの中身は出さない。
cli_log_lines() { cat "$HOME"/.config/unityhub/logs/cli-log*.json 2>/dev/null | wc -l; }
# CLI ログの seen 行目より後の未読行をすべて出し（行数は切らない）、新しい行数を CLI_SEEN に入れる。
flush_cli_log() {
  local n
  n=$(cli_log_lines)
  if [ "$n" -gt "$CLI_SEEN" ]; then
    cat "$HOME"/.config/unityhub/logs/cli-log*.json 2>/dev/null | sed -n "$((CLI_SEEN + 1)),${n}p" \
      | jq -Rrc 'fromjson? | select(type == "object") | "\(.time[11:19]) p\(.pid) \(.moduleName // "-") \(.level // "-") \(.msg // "")\(if .context then " " + (.context | tostring) else "" end)"' 2>/dev/null \
      | redact 100000 160 | sed 's/^/  cli: /'
  fi
  CLI_SEEN=$n
}
# $2 = create/build を始める直前に記録した CLI ログの行数（ここより後が今回の記録）。
watch_progress() {
  local label="$1" t0=$SECONDS p n
  CLI_SEEN="${2:-0}"
  # 止めるとき（kill）は sleep を残さず、出力の途中なら書き終えてからループを抜け、最後の 30 秒に出た
  # CLI ログも出してから終わる（trap の中では出さない。途中で割り込むと行が欠けるため）。
  local stop=
  trap 'stop=1; kill $! 2>/dev/null' TERM
  while [ -z "$stop" ] && { sleep 30 & wait $!; } && [ -z "$stop" ]; do
    echo "watch[$label] +$((SECONDS - t0))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null) editor-log=$(stat -c %s "$TMPDIR"/unity-hub-cli-create-*/Editor.log "$OUT/03-build-editor.log" 2>/dev/null | tr '\n' ' ')"
    for p in /proc/[0-9]*; do
      [ "${p#/proc/}" = "$$" ] || [ "${p#/proc/}" = "$BASHPID" ] && continue
      n=$(cat "$p/comm" 2>/dev/null) || continue
      case "$n" in bash|sleep|cat|stat|tr|tail|jq|grep|sed|cut|head|timeout) continue ;; esac
      echo "  ps: pid=${p#/proc/} ppid=$(awk '{print $4}' "$p/stat" 2>/dev/null) $n state=$(awk '{print $3}' "$p/stat" 2>/dev/null) wchan=$(cat "$p/wchan" 2>/dev/null) args=$(tr '\0' ' ' < "$p/cmdline" 2>/dev/null | redact 1 150)"
    done
    flush_cli_log
    # CLI 自身の外向き通信（--log-proxy）は宛先ホスト・方式・状態だけ出す。
    if [ -f "$HOME/.config/unityhub/logs/proxy-request.json" ]; then
      echo "  proxy: $(jq -Rrc 'fromjson? | "\(.method // "-") \((.url // "") | sub("^[a-z]+://"; "") | sub("/.*"; "")) \(.status // .statusCode // "-")"' "$HOME/.config/unityhub/logs/proxy-request.json" 2>/dev/null | sort | uniq -c | tr '\n' ';' | cut -c1-400)"
    fi
  done
  flush_cli_log
}

OUT="$WORK/.ops/cli-build/$ID"
SUMMARY="$OUT/summary.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then
  {
    echo "cli-build[$ID]: already done (not rerun)"
    head -c 900 "$SUMMARY"
    # 失敗した回だけ、原因を読むための要点を足す（BOXP-865: 2 回目は create が 30 分で打ち切られた）。
    grep -q '^result: ok' "$SUMMARY" || diagnose "$OUT" 2>/dev/null | head -c 3500
  } | head -c 3990 | tee "$TERM_LOG"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"
say() { echo "$*" | tee -a "$SUMMARY"; }
finish() {
  # --log-proxy の記録（宛先の一覧）は要点を出し終えたら消す（ヘッダ等を HOME に残さない）。
  rm -f "$HOME/.config/unityhub/logs/proxy-request.json"
  say "result: $1"
  say "memory.peak bytes: $(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
  say "total: $((SECONDS))s"
  head -c 3900 "$SUMMARY" > "$TERM_LOG"
  exit 0
}
# CLI の json から成否とエラーの code/message だけを取り出す（アカウント情報は出さない）。
json_errors() {
  jq -r '"success=\(.success) " + ([.errors[]? | "\(.code): \(.message)"] | join(" | "))' "$1" 2>/dev/null \
    | head -c 600 || echo "unparsable json"
}
# Editor のログからライセンスと失敗の要点だけを出す。
editor_log_points() {
  grep -hE 'No valid Unity Editor license|License is not active|Pro License:|Successfully resolved entitlements|Licensing::Module\] Error|error CS|Build Finished|Build succeeded|Build completed|Exiting batchmode|Aborting batchmode|Scripts have compiler errors' "$@" 2>/dev/null \
    | cut -c1-200 | sort | uniq -c | sort -rn | head -n 12
}

# CLI は Editor ログの置き場を XDG_CACHE_HOME(~/.cache)/unity-cli → TMPDIR の順に探し、その親まで
# 「他のアカウントが変更できない」ことを求める。HOME の PVC は fsGroup で group 書き込み可（2775）、Pod の
# /tmp は emptyDir（0777、sticky bit 無し）なのでどちらも拒否される（1 回目 cli-win64-20261201-1 は create で rc=6）。
# イメージの /var/tmp（root 所有 1777）の下に本人専用（0700）のディレクトリを作り TMPDIR にする。
export TMPDIR
TMPDIR="$(mktemp -d /var/tmp/cli-build.XXXXXX)" || { echo "cli-build[$ID]: cannot create private TMPDIR" | tee "$TERM_LOG"; exit 0; }

say "cli-build[$ID]: start $(date -u +%FT%TZ) unity-cli=$(unity --version 2>/dev/null | head -n1) editor=$EDITOR_VERSION"

# 0. Owner が Hub で取得したライセンスがあるか（名前と大きさだけ）。無ければ取得を代行せずに終わる。
lic=$(ls "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf 2>/dev/null | head -n1)
if [ -z "$lic" ]; then
  # 未実施なので結果は残さない（ライセンス取得後に同じ id で動く）。
  say "license: none"
  say "skipped: no Unity license in HOME (Owner signs in to Unity Hub); will run on the next start"
  cp "$SUMMARY" "$TERM_LOG"
  rm -f "$SUMMARY"
  exit 0
fi
say "license: ${lic#"$HOME"/} $(stat -c '%s' "$lic") bytes"
# CLI 自身のサインイン状態（真偽と出どころだけ。CLI へのサインインはしない）。
unity --non-interactive auth status --json > "$OUT/00-auth-status.json" 2>/dev/null
say "cli auth: $(jq -r '"loggedIn=\(.data.loggedIn) source=\(.data.credentialSource)"' "$OUT/00-auth-status.json" 2>/dev/null || echo unknown)"
rm -f "$OUT/00-auth-status.json"

# 1. イメージの Editor を CLI に登録する。
mkdir -p "$(dirname "$EDITOR_LINK")"
ln -sfn /opt/unity "$EDITOR_LINK"
if ! unity --non-interactive editors -i --json 2>/dev/null | jq -e --arg v "$EDITOR_VERSION" '.data.items[]? | select(.version == $v)' >/dev/null; then
  unity --non-interactive editors add "$EDITOR_BIN" --json > "$OUT/01-editors-add.json" 2>&1
  say "editors add: rc=$? $(json_errors "$OUT/01-editors-add.json")"
fi
unity --non-interactive editors -i --json > "$OUT/01-editors.json" 2>&1
say "editors: $(jq -r '[.data.items[]? | "\(.version) modules=\(.modules // [] | length)"] | join(", ")' "$OUT/01-editors.json" 2>/dev/null || echo unknown)"

# 2. 空プロジェクトを CLI で作る（Editor 同梱の 3D テンプレート、Unity Cloud には繋がない）。
PROJECT="$OUT/EmptyProject"
if [ ! -f "$PROJECT/ProjectSettings/ProjectVersion.txt" ]; then
  # 行数は親で数えてから渡す（&の後の展開は子で走り、create の最初の行と競合するため）。
  cli_start=$(cli_log_lines)
  watch_progress create "$cli_start" &
  wp=$!
  t=$SECONDS
  timeout 1800 xvfb-run -a unity --non-interactive --verbose --log-proxy projects create EmptyProject --output-dir "$OUT" \
    --editor-version "$EDITOR_VERSION" --template com.unity.template.3d --no-cloud --json \
    > "$OUT/02-create.json" 2> "$OUT/02-create.err"
  rc=$?
  kill "$wp" 2>/dev/null; wait "$wp" 2>/dev/null
  # CLI は作成時の Editor ログを TMPDIR の一時ディレクトリに置くので、結果と一緒に残す。
  cp "$TMPDIR"/unity-hub-cli-create-*/Editor.log "$OUT/02-create-editor.log" 2>/dev/null || true
  say "create: rc=$rc $((SECONDS - t))s $(json_errors "$OUT/02-create.json")"
  if [ ! -f "$PROJECT/ProjectSettings/ProjectVersion.txt" ]; then
    editor_log_points "$OUT/02-create-editor.log" | sed 's/^/  create-log: /' | tee -a "$SUMMARY"
    redact 3 200 < "$OUT/02-create.err" | sed 's/^/  create-stderr: /' | tee -a "$SUMMARY"
    finish "failed at create"
  fi
fi

# 3. Windows 向けにビルドする（2022.3 は build profile が無いので、CLI の従来のデスクトップ用ビルド）。
BUILD_DIR="$OUT/build-win64"
t=$SECONDS
cli_start=$(cli_log_lines)
watch_progress build "$cli_start" &
wp=$!
timeout 2700 xvfb-run -a unity --non-interactive --verbose --log-proxy build "$PROJECT" --target StandaloneWindows64 \
  --output "$BUILD_DIR/EmptyProject.exe" --editor-path "$EDITOR_BIN" --log-file "$OUT/03-build-editor.log" \
  --no-tail --allow-dirty-build --timeout 2400 --json > "$OUT/03-build.json" 2> "$OUT/03-build.err"
rc=$?
kill "$wp" 2>/dev/null; wait "$wp" 2>/dev/null
say "build: rc=$rc $((SECONDS - t))s $(json_errors "$OUT/03-build.json")"
editor_log_points "$OUT/03-build-editor.log" | sed 's/^/  build-log: /' | tee -a "$SUMMARY"

# 4. 成果物（.exe・_Data・UnityPlayer.dll）の有無・大きさ・sha256。
if [ -f "$BUILD_DIR/EmptyProject.exe" ]; then
  say "artifact: EmptyProject.exe $(stat -c '%s' "$BUILD_DIR/EmptyProject.exe") bytes sha256:$(sha256sum < "$BUILD_DIR/EmptyProject.exe" | cut -c1-16)"
  say "artifact: files=$(find "$BUILD_DIR" -type f | wc -l) total=$(du -sb "$BUILD_DIR" | cut -f1) bytes data-dir=$([ -d "$BUILD_DIR/EmptyProject_Data" ] && echo yes || echo no) UnityPlayer.dll=$([ -f "$BUILD_DIR/UnityPlayer.dll" ] && echo yes || echo no)"
  say "project: Library=$(du -sb "$PROJECT/Library" 2>/dev/null | cut -f1) bytes"
  [ "$rc" = 0 ] && finish "ok" || finish "artifact present but build rc=$rc"
fi
redact 3 200 < "$OUT/03-build.err" | sed 's/^/  build-stderr: /' | tee -a "$SUMMARY"
finish "failed at build (no EmptyProject.exe)"
