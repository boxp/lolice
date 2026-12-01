#!/bin/bash
# BOXP-884 段階 2（TD-05、CD-01・CD-06）: 搬入済みの実プロジェクトのコピーを現用 Editor 2022.3.22f1 で初めて開き、
# 初回 import・コンパイル・代表アバター prefab・SDK パネル（未ログイン）を確かめる。
# 仕様: vault Projects/vrchat-avatar-on-lolice/project-import-spec.md
#
# - 本体コンテナ `unity` の supervisord [program:ops] が run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   ops/project-import-id が none 以外で、その id の結果がまだ無いときだけ動く。途中で Pod が作り直されたら
#   interrupted を記録して再実行しない。
# - 取り込み前の Longhorn スナップショットは snapshot-pre-import.yaml（段階 A の PR、id は none）。runner が kubectl で
#   readyToUse=true と creationTime を確かめて ops/project-import-snapshot に書き、id と一緒に段階 B の PR にする。
#   開始時にその記録（名前・ボリューム・ready・取得が開始より前・開始＋最悪の所要時間＋復元の余裕が次の trim より前）を確かめ、欠ければ Editor を起動しない。CD-06 により短期の失敗時
#   復元先にだけ使い、期限（次の filesystem-trim）後の戻し先は staging 原本。
# - 変えるのはコピーだけ: manifest.json / packages-lock.json から com.coplaydev.unity-mcp だけを外す（他の依存は維持）。
#   確認用 Editor スクリプトは埋め込みパッケージ Packages/jp.boxp.ops-probe に一時的に置き、最後に消す。
# - Build（段階 3）・VRChat ログイン・アップロード・Unity サインイン・鍵束の解錠はしない。
set -uo pipefail

EDITOR_VERSION=2022.3.22f1
MCP=com.coplaydev.unity-mcp
MIN_HOME_MB=2048   # CD-01
SNAPSHOT_NAME=vrchat-unity-project-pre-import-20261201-1
SNAPSHOT_VOLUME=pvc-32886c16-e1b2-4db1-a6bb-1ded3ff96f23   # PVC vrchat-unity/vrchat-unity-project
# 所要時間の上限（実行時の timeout と同じ値を使う）と、失敗時に Owner 判断で revert するための余裕。
# 開始 + これらの合計が次の trim より前でなければ始めない（CD-06・TD-05: 取り込みと失敗時復元が期限内に収まること）。
BATCH_TIMEOUT=7500
GUI_HOLD="${PROJECT_IMPORT_GUI_HOLD:-600}"
GUI_EXTRA=3000
CLOSE_TIMEOUT=60
RESTORE_MARGIN=3600
import_budget_s() {
  case "$GUI_HOLD" in ""|*[!0-9]*) echo 999999999; return;; esac
  echo $(( BATCH_TIMEOUT + GUI_HOLD + GUI_EXTRA + CLOSE_TIMEOUT + RESTORE_MARGIN )); }

# ---- 判定（結果ファイルの行だけで決める。足りない条件を 1 行ずつ出す。空 = 合格）----
login_failures() { # $1=result file
  local f="$1"
  grep -qE '^logged-in: ' "$f" 2>/dev/null || { echo "logged-in not recorded"; return; }
  grep -E '^logged-in: ' "$f" | grep -qvE '^logged-in: False$' && echo "not a no-login run"
}
common_failures() { # $1=result file
  grep -q '^done: ' "$1" 2>/dev/null || echo "no done line"
  grep -qE '^(exception|tick-exception[^:]*|menu-exception|prefab-exception[^:]*): ' "$1" 2>/dev/null && echo "exception recorded"
  login_failures "$1"
}
batch_failures() { # $1=batch-result.txt $2=rc
  local f="$1"
  [ "$2" = "0" ] || echo "exit code $2"
  common_failures "$f"
  grep -qE '^compile-failed: False$' "$f" 2>/dev/null || echo "compile failed or not recorded"
  grep -qE '^type [^:]+: found$' "$f" 2>/dev/null || echo "no SDK type found"
  grep -qE '^type [^:]+: MISSING' "$f" 2>/dev/null && echo "SDK type missing"
  grep -qE '^plugin Linux/x86_64/[^:]*\.so: editor=True .*exists=True$' "$f" 2>/dev/null || echo "linux shader compiler plugin not enabled for editor or missing"
  grep -qE '^prefab [0-9]+: opened=True descriptor=[A-Za-z_]+ ' "$f" 2>/dev/null || echo "no representative prefab opened with avatar descriptor"
  grep -qE '^prefab [0-9]+: opened=False' "$f" 2>/dev/null && echo "representative prefab failed to open"
  grep -qE '^prefab [0-9]+: opened=True descriptor=none' "$f" 2>/dev/null && echo "representative prefab without avatar descriptor"
}
gui_failures() { # $1=gui-result.txt
  local f="$1"
  common_failures "$f"
  grep -qE '^gui-avatar: placed ' "$f" 2>/dev/null || echo "representative prefab not placed in gui"
  grep -qE '^panel-window: open ' "$f" 2>/dev/null || echo "panel window not open"
  grep -qE '^build' "$f" 2>/dev/null && echo "build attempted (段階 3 はしない)"
}
pre_failures() { # $1=home avail MB $2=license yes/no $3=ProjectVersion 1 行目 $4=mount opts $5=.so $6=代表 prefab 数
  [ "${1:-0}" -ge "$MIN_HOME_MB" ] 2>/dev/null || echo "home avail ${1:-unknown}M < ${MIN_HOME_MB}M (CD-01)"
  [ "$2" = yes ] || echo "no Unity license in HOME"
  [ "$3" = "m_EditorVersion: $EDITOR_VERSION" ] || echo "editor version mismatch ($(printf %s "$3" | cut -c1-60))"
  [ -n "$4" ] || echo "mount options unknown"
  case ",$4," in *,noexec,*) echo "project mount is noexec";; esac
  [ -s "$5" ] || echo "shader compiler plugin .so missing"
  [ "${6:-0}" -gt 0 ] 2>/dev/null || echo "no representative prefab"
}
# 空き容量: df -B1 のバイト数を MiB で切り捨てる（df -BM は切り上げるので 2047.5 MiB を 2048M と誤認する。CD-01）。
avail_mb_of_bytes() { # $1=bytes（空・数字以外は空を返す）
  case "$1" in ''|*[!0-9]*) return 0;; esac
  echo $(( $1 / 1048576 ))
}
# 取り込み前スナップショットの記録（runner が kubectl get snapshots.longhorn.io の status.readyToUse・status.creationTime を
# 読んで ops/project-import-snapshot に書いた 1 行）を確かめる。Pod は API に触れない（SA token なし）。
snapshot_failures() { # $1=記録の行 $2=取り込み開始の epoch 秒
  local line="$1" start="$2" kv name="" vol="" ready="" created="" c trim
  case "$line" in ''|none) echo "pre-import snapshot not confirmed (project-import-snapshot is ${line:-empty})"; return;; esac
  for kv in $line; do
    case "$kv" in name=*) name=${kv#name=};; volume=*) vol=${kv#volume=};; ready=*) ready=${kv#ready=};; created=*) created=${kv#created=};; esac
  done
  [ "$name" = "$SNAPSHOT_NAME" ] || echo "snapshot name mismatch (${name:-none})"
  [ "$vol" = "$SNAPSHOT_VOLUME" ] || echo "snapshot volume mismatch (${vol:-none})"
  [ "$ready" = true ] || echo "snapshot not ready (ready=${ready:-unknown})"
  if ! printf %s "$created" | grep -Eq '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$' || ! c=$(date -u -d "$created" +%s 2>/dev/null); then
    echo "snapshot creation time unknown (${created:-none})"; return
  fi
  [ "$c" -lt "$start" ] 2>/dev/null || echo "snapshot not before import start (created=$created)"
  # 次の filesystem-trim（毎日 02:00 UTC）で removed にされる。created より後の最初の 02:00 UTC が期限（CD-05/CD-06）。
  trim=$(date -u -d "$(date -u -d "@$c" +%F) 02:00:00Z" +%s)
  [ "$trim" -gt "$c" ] || trim=$((trim + 86400))
  local need; need=$(import_budget_s)
  if ! [ "$start" -lt "$trim" ] 2>/dev/null; then
    echo "import start after next filesystem-trim $(date -u -d "@$trim" +%FT%TZ) (snapshot no longer a restore point)"
  elif ! [ $((start + need)) -lt "$trim" ]; then
    echo "not enough time before next filesystem-trim $(date -u -d "@$trim" +%FT%TZ): need ${need}s (import worst case + restore margin), left $((trim - start))s"
  fi
}
result_of() { # $1=missing scripts の合計（batch・gui 合格後）
  if [ "${1:-0}" = 0 ]; then echo ok; else echo "ok-with-warnings (missing scripts $1)"; fi
}
# manifest.json / packages-lock.json から unity-mcp だけを外す。元は $2/*.orig。残りが変わったら戻して失敗。
strip_mcp() { # $1=Packages dir $2=保存先
  local p="$1" o="$2" f before after
  mkdir -p "$o" || return 1
  for f in manifest.json packages-lock.json; do
    [ -f "$p/$f" ] || continue
    cp -p "$p/$f" "$o/$f.orig" || return 1
    jq -e --arg m "$MCP" '.dependencies | has($m)' "$p/$f" >/dev/null 2>&1 || continue
    jq --arg m "$MCP" 'del(.dependencies[$m])' "$p/$f" > "$o/$f.new" || return 1
    before=$(jq -cS --arg m "$MCP" 'del(.dependencies[$m])' "$o/$f.orig")
    after=$(jq -cS . "$o/$f.new")
    if [ "$before" != "$after" ] || jq -e --arg m "$MCP" '.dependencies | has($m)' "$o/$f.new" >/dev/null; then
      cp -p "$o/$f.orig" "$p/$f"; return 1
    fi
    cat "$o/$f.new" > "$p/$f" || { cp -p "$o/$f.orig" "$p/$f"; return 1; }
    rm -f "${o:?}/${f:?}.new"
    echo "$f"
  done
  return 0
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/project-import-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="${PROJECT_IMPORT_PROJECT:-$WORK/projects/vrchat_9-Migrated-Migrated}"
START_DELAY="${PROJECT_IMPORT_START_DELAY:-300}"
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
PROBE_PKG="$PROJECT/Packages/jp.boxp.ops-probe"

if [ -z "$ID" ] || [ "$ID" = "none" ]; then echo "project-import: no request"; exit 0; fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then echo "project-import: invalid id"; exit 0; fi

OUT="$WORK/.ops/project-import/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then echo "project-import[$ID]: already done (not rerun)"; exit 0; fi
if [ -d "$OUT" ]; then
  echo "result: interrupted (Pod restarted or stopped before the import finished; not rerun, change project-import-id to retry) $(date -u +%FT%TZ)" >> "$SUMMARY"
  echo "project-import[$ID]: previous attempt interrupted; recorded, not rerun"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"; : > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }
if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 110x22-10-10 -title "project-import $ID" -e tail -n 200 -F "$PROGRESS" >/dev/null 2>&1 &
fi
export TMPDIR
TMPDIR="$(mktemp -d /var/tmp/project-import.XXXXXX 2>/dev/null || mktemp -d)"

cleanup_probe() {
  if [ -d "$PROBE_PKG" ]; then rm -rf "${PROBE_PKG:?}" "${PROBE_PKG:?}.meta" && say "probe-package: removed"; fi
  rm -f "${PROJECT:?}/BoxpImportProbeGui.request"
}
finish() {
  cleanup_probe
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
  say "library: $(du -sb "$PROJECT/Library" 2>/dev/null | cut -f1 || echo 0) bytes"
  say "disk: home avail=$(avail_mb_of_bytes "$(df -B1 --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -dc 0-9)")M work avail=$(df -BM --output=avail "$WORK" 2>/dev/null | tail -n1 | tr -d ' ')"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  say "result: $1"
  exit 0
}
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding|authcookie|twofactor' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
probe_lines() { [ -f "$1" ] && sed "s/^/  $2: /" "$1" | cut -c1-240 | tee -a "$SUMMARY" >> "$PROGRESS"; }

say "project-import[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ)"
sleep "$START_DELAY"
start_epoch="${PROJECT_IMPORT_NOW:-$(date -u +%s)}"
say "project-import[$ID]: start $(date -u -d "@$start_epoch" +%FT%TZ) editor=$EDITOR_VERSION project=${PROJECT#"$WORK"/}"

avail_mb="${PROJECT_IMPORT_HOME_AVAIL_MB:-$(avail_mb_of_bytes "$(df -B1 --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -dc 0-9)")}"
snap=$(head -n1 "$OPS_DIR/project-import-snapshot" 2>/dev/null | tr -d "\r")
lic=no
for f in "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf; do [ -s "$f" ] && lic=yes; done
ver=$(head -n1 "$PROJECT/ProjectSettings/ProjectVersion.txt" 2>/dev/null | tr -d '\r')
so="$PROJECT/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so"
mnt_opts=$(findmnt -no OPTIONS --target "$PROJECT" 2>/dev/null | head -n1)
[ -n "$mnt_opts" ] || mnt_opts=$(awk -v w="$WORK" '$2==w{print $4}' /proc/mounts | tail -n1)
( cd "$PROJECT" 2>/dev/null && grep -rlZ --include='*.prefab' 'blueprintId: avtr_' Assets 2>/dev/null | tr '\0' '\n' | sort ) > "$OUT/prefabs.txt"
np=$(grep -c . "$OUT/prefabs.txt")
say "home avail: ${avail_mb}M license: $lic version: $(printf %s "$ver" | cut -c1-60) mount: $(printf %s "$mnt_opts" | cut -c1-80)"
say "prefabs: $np (Assets 配下で blueprintId: avtr_ を含む .prefab)"
say "snapshot: $(printf %s "${snap:-none}" | cut -c1-200)"
prf=$(pre_failures "$avail_mb" "$lic" "$ver" "$mnt_opts" "$so" "$np"; snapshot_failures "$snap" "$start_epoch")
if [ -n "$prf" ]; then
  printf '%s\n' "$prf" | sed 's/^/  pre-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "precondition failed (Editor は起動しない。コピーも変えていない)"
fi

if ! changed=$(strip_mcp "$PROJECT/Packages" "$OUT/manifest-orig"); then
  finish "manifest edit failed (元に戻した。Editor は起動しない)"
fi
say "manifest: removed $MCP from: $(printf %s "$changed" | tr '\n' ' ')(他の依存は維持、元は .ops/project-import/$ID/manifest-orig)"

mkdir -p "$PROBE_PKG/Editor"
cat > "$PROBE_PKG/package.json" <<'J'
{ "name": "jp.boxp.ops-probe", "version": "0.0.1", "displayName": "boxp ops probe (temporary)", "unity": "2022.3" }
J
cat > "$PROBE_PKG/Editor/jp.boxp.ops-probe.Editor.asmdef" <<'J'
{ "name": "jp.boxp.ops-probe.Editor", "includePlatforms": ["Editor"], "autoReferenced": false }
J
cp "$OPS_DIR/BoxpImportProbe.cs" "$PROBE_PKG/Editor/BoxpImportProbe.cs" || finish "probe script missing"

mkdir -p "$(dirname "$EDITOR_LINK")"
[ -e "$EDITOR_LINK" ] || ln -sfn /opt/unity "$EDITOR_LINK"
watch() {
  local t0=$SECONDS
  while sleep 60; do
    echo "  +$((SECONDS - t0))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) library=$(du -sm "$PROJECT/Library" 2>/dev/null | cut -f1)M" >> "$PROGRESS"
  done
}
watch & wp=$!
trap 'kill "$wp" 2>/dev/null' EXIT

# 1) batch: 初回 import・コンパイル・SDK の型・プラグイン・代表 prefab
t=$SECONDS
timeout "$BATCH_TIMEOUT" unity --non-interactive run "$PROJECT" --editor-path "$EDITOR_BIN" \
  --log-file "$OUT/batch-editor.log" --no-tail --timeout 7200 -- \
  -buildTarget Win64 -executeMethod BoxpImportProbe.Batch -boxpProbeOut "$OUT/batch-result.txt" -boxpPrefabList "$OUT/prefabs.txt" \
  > "$OUT/batch.out" 2> "$OUT/batch.err"
rc=$?
say "batch: rc=$rc $((SECONDS - t))s"
probe_lines "$OUT/batch-result.txt" batch
say "  batch-log: error CS lines=$(grep -c 'error CS' "$OUT/batch-editor.log" 2>/dev/null || echo 0) warning CS lines=$(grep -c 'warning CS' "$OUT/batch-editor.log" 2>/dev/null || echo 0)"
grep -hE 'error CS|Scripts have compiler errors|vrc_shader_compiler_plugin|Failed to load|DllNotFoundException|Exiting batchmode|Aborting batchmode|Failed to resolve packages|An error occurred while resolving packages' "$OUT/batch-editor.log" 2>/dev/null \
  | redact 20 200 | sort | uniq -c | sort -rn | head -n 20 | sed 's/^/  batch-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"
bf=$(batch_failures "$OUT/batch-result.txt" "$rc")
if [ -n "$bf" ]; then
  printf '%s\n' "$bf" | sed 's/^/  batch-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  redact 4 < "$OUT/batch.err" 2>/dev/null | sed 's/^/  batch-stderr: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "batch failed (初回 import・コンパイル・SDK・代表 prefab のどれかが通らない。画面付きの確認はしない)"
fi

# 2) 画面付き: 代表 prefab 1 体を未保存の空シーンに置き、SDK パネル（未ログイン）を確かめる。Build はしない。
printf 'out=%s\nprefab=%s\nhold=%s\n' "$OUT/gui-result.txt" "$(head -n1 "$OUT/prefabs.txt")" "$GUI_HOLD" > "$PROJECT/BoxpImportProbeGui.request"
t=$SECONDS
timeout $((GUI_HOLD + GUI_EXTRA)) unity --non-interactive open "$PROJECT" --editor-path "$EDITOR_BIN" \
  --build-target StandaloneWindows64 --wait --args "-logFile $OUT/gui-editor.log" \
  > "$OUT/gui.out" 2> "$OUT/gui.err"
rc=$?
if pgrep -f "Editor/Unity .*$(basename "$PROJECT")" >/dev/null 2>&1; then
  unity --non-interactive close "$PROJECT" --force --timeout "$CLOSE_TIMEOUT" >/dev/null 2>&1 || true
  say "gui: editor was still running; closed"
fi
say "gui: rc=$rc $((SECONDS - t))s"
probe_lines "$OUT/gui-result.txt" gui
gf=$(gui_failures "$OUT/gui-result.txt")
if [ -n "$gf" ]; then
  printf '%s\n' "$gf" | sed 's/^/  gui-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  grep -E 'error|Exception' "$OUT/gui-editor.log" 2>/dev/null | redact 10 | sed 's/^/  gui-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "gui failed (SDK パネルが開かない、または未ログインで確かめられない)"
fi
missing=$(sed -n 's/^prefab [0-9]*: opened=True .*missing-scripts=\([0-9]*\).*/\1/p' "$OUT/batch-result.txt" | awk '{s+=$1} END{print s+0}')
finish "$(result_of "$missing")"
