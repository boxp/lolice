#!/bin/bash
# BOXP-920（plan.md 段階 4 の準備）: Owner 立ち会いの初回アップロードの前に、SampleScene 内の現用アバター 1 体
# （一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)、blueprintId avtr_6b1ce8f3…）を照合し、SDK 公開の計算で PC 版の
# パフォーマンスランクを記録し、シェーダーコンパイラプラグインの読み込みを確かめ、対象を選んで VRChat SDK パネルを
# 開いた Editor を Owner のために残す。仕様: vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md
#
# - 本体コンテナ `unity` の supervisord [program:ops] が run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   まず事後確認の済んでいない回（旧 id を含む）を新しい順に片付け・事後確認する（シーンが変わっていたら開始前のコピーから戻す）。
#   その後、ops/upload-prep-id が none 以外で、その id の出力がまだ無いときだけ準備する。
# - VRChat ログイン（代理を含む）・Build・BuildAndUpload・アップロード・著作権同意・公開設定の変更・シーンの保存・
#   SDK の改変はしない。それらは Owner が noVNC で自分で行う。
# - PVC の外へは何も送らない。VRChat の Cookie・認証情報は読まない。
set -uo pipefail

_here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 対象・前提の判定は avatar-build.sh と同じものを使う（source では関数と定数だけ読まれる）。
# shellcheck disable=SC1091
. "$_here/avatar-build.sh"

PREP_TIMEOUT="${UPLOAD_PREP_GUI_TIMEOUT:-1800}"
PLUGIN_SO=libvrc_shader_compiler_plugin.so

# ---- 判定（結果ファイルの行だけで決める）----
only_lines() { # $1=ファイル $2=対象行の正規表現 $3..=必ずある行 → 対象行がすべて必須行のどれかで、必須行がすべてあれば成功
  local f="$1" re="$2" l; shift 2
  for l in "$@"; do grep -qxF -- "$l" "$f" || return 1; done
  while IFS= read -r l; do
    printf '%s\n' "$@" | grep -qxF -- "$l" || return 1
  done < <(grep -E "$re" "$f")
}
# fail-closed: 必須の肯定の証拠がすべてそろうときだけ ready。欠けた・読めない・知らない値はすべて failed。
judge_prep() { # $1=gui-result.txt $2=Editor が動いているか yes/no $3=今回の Editor のプラグイン判定（shader_plugin_state）→ ready for owner | failed: ...
  local f="$1" r=() m ps="${3:-}"
  if [ ! -f "$f" ]; then echo "failed: no result file"; return; fi
  grep -qE '^(exception|tick-exception[^:]*|menu-exception|scene-exception|select-exception): ' "$f" && r+=("exception recorded")
  grep -qE '^scene-opened: True' "$f" || r+=("scene not opened")
  m=$(sed -n 's/^target-matches: \([0-9]*\)$/\1/p' "$f" | head -n1)
  [ "$m" = 1 ] || r+=("target not unique (${m:-none})")
  grep -qE '^target: active=[A-Za-z]+ descriptor=[A-Za-z_]+ pipeline=True blueprint-match=True ' "$f" \
    && ! grep -qE '^target: .*descriptor=none ' "$f" || r+=("target check failed")
  grep -qE '^perf-overall: (Excellent|Good|Medium|Poor|VeryPoor)$' "$f" || r+=("perf rank not recorded")
  # 選択・自己確認の行は、あるものがすべて期待値で、かつ両方そろうこと（1 つでも違う値があれば不合格）
  only_lines "$f" '^selected(-at-ready)?: ' 'selected: True' 'selected-at-ready: True' || r+=("target not selected")
  only_lines "$f" '^shader-plugin-self: ' 'shader-plugin-self: dlopen=ok mapped=True' || r+=("shader plugin self check failed")
  only_lines "$f" '^build-guard: ' "build-guard: active prefix=${TARGET_BLUEPRINT_PREFIX:-?}" || r+=("build guard not active")
  grep -qE '^panel-window: open ' "$f" || r+=("panel window not open")
  grep -qE '^logged-in: ' "$f" || r+=("logged-in not recorded")
  grep -qE '^not-ready: ' "$f" && r+=("not-ready recorded")
  grep -qE '^ready: ' "$f" || r+=("no ready line")
  grep -iE '^(build|upload)[a-z-]*: ' "$f" | grep -qv '^build-guard: ' && r+=("build/upload line recorded")
  [ "$2" = yes ] || r+=("editor not running")
  [ "$ps" = loaded ] || r+=("shader plugin not confirmed in this editor (${ps:-none})")
  if [ ${#r[@]} -eq 0 ]; then echo "ready for owner"; else local IFS=';'; echo "failed: ${r[*]}"; fi
}
prep_wait_state() { # $1=gui-result.txt $2=Editor が動いているか yes/no → ready | running | exited
  [ "$2" = yes ] || { echo exited; return; }
  if [ -f "$1" ] && grep -q '^ready: ' "$1"; then echo ready; else echo running; fi
}
shader_plugin_state() { # $1=今回の Editor の maps に載っている数（editor_plugin_mapped） $2=ログでプラグイン名を含む行数 $3=そのうち失敗らしい行数 $4=今回ログが読めたか yes/no
  if [ "${4:-}" != yes ]; then echo log-missing
  elif [ "${3:-0}" -gt 0 ] 2>/dev/null; then echo load-errors
  elif [ "${1:-0}" -gt 0 ] 2>/dev/null; then echo loaded
  elif [ "${2:-0}" -gt 0 ] 2>/dev/null; then echo log-mentions-only
  else echo not-observed; fi
}
our_editor_pids() { # $1=今回の Editor ログのパス $2=/proc（試験用に差し替え可）→ コマンドラインに「-logFile $1」を含むプロセスの PID（今回起動したものだけ）
  local log="$1" pr="${2:-/proc}" d c
  for d in "$pr"/[0-9]*; do
    [ -r "$d/cmdline" ] || continue
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case " $c " in *" -logFile $log "*) basename "$d" ;; esac
  done
}
project_editor_pids() { # $1=プロジェクト $2=/proc → 実行ファイル名が Unity で、コマンドラインにプロジェクトのパスを含むプロセスの PID（誰が開いたかは問わない）
  local proj="${1%/}" pr="${2:-/proc}" d c a
  for d in "$pr"/[0-9]*; do
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | head -n1)
    [ "$(basename -- "${a:-x}")" = Unity ] || continue
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case " $c " in *" $proj "*|*" $proj/ "*) basename "$d" ;; esac
  done
}
editor_plugin_mapped() { # $1=今回の Editor ログのパス $2=/proc → 今回の Editor（our_editor_pids）のうち maps にプラグインが載るプロセスの数
  local pr="${2:-/proc}" p n=0
  for p in $(our_editor_pids "$1" "$pr"); do grep -qF "$PLUGIN_SO" "$pr/$p/maps" 2>/dev/null && n=$((n + 1)); done
  echo "$n"
}
stop_our_editor() { # $1=今回の Editor ログのパス $2=/proc → 今回の Editor だけに SIGTERM、CLOSE_TIMEOUT 秒後も残れば SIGKILL（ほかの Editor には送らない）
  local pids p i left
  pids=$(our_editor_pids "$1" "${2:-/proc}" | tr '\n' ' ')
  if [ -z "${pids// /}" ]; then echo "gui: no editor of this run to close (others left as is)"; return 0; fi
  for p in $pids; do kill -TERM "$p" 2>/dev/null; done
  for ((i = 0; i < ${CLOSE_TIMEOUT:-60}; i++)); do
    left=""; for p in $pids; do kill -0 "$p" 2>/dev/null && left="$left $p"; done
    [ -z "$left" ] && break
    sleep 1
  done
  for p in $left; do kill -KILL "$p" 2>/dev/null; done
  echo "gui: editor of this run closed (not ready) pids=${pids% }${left:+ killed=${left# }}"
}
PLUGIN_FAIL_RE="fail|error|unable|cannot|could not|couldn't|not found|exception"
plugin_log_counts() { # $1=Editor ログ → "<プラグイン名を含む行数> <そのうち失敗らしい行数>"（Unity の could not load library・DllNotFoundException も失敗）
  local l=0 e=0
  if [ -f "$1" ]; then
    l=$(grep -ciF vrc_shader_compiler "$1")
    e=$(grep -iF vrc_shader_compiler "$1" | grep -ciE "$PLUGIN_FAIL_RE")
  fi
  echo "$l $e"
}
post_check() { # $1=出力ディレクトリ $2=シーン $3=プロジェクト → post-check: 行（処理済み）か post-check-pending: 行（未処理、rc=1）。コピーを確かめてから戻す
  local o="$1" scene="$2" proj="$3" want now st n bk tmp
  want=$(sed -n 's/^scene: sha256=\([0-9a-f]\{64\}\).*/\1/p' "$o/scene-sha256" 2>/dev/null | head -n1)
  bk="$o/scene-orig/SampleScene.unity"
  # fail-closed: 処理済みにするのは「sha が開始前と一致」か「Editor を起動していない証拠」があるときだけ。
  st="state unknown"
  if [ -z "$want" ]; then
    if [ ! -e "$o/marker" ] && [ ! -e "$o/gui-result.txt" ] && [ ! -e "$o/gui-editor.log" ] && [ ! -e "$o/gui.out" ]; then
      st="no scene copy (editor not started)"
    else st="state unknown (no start sha256 but editor may have run)"; fi
  else
    now=$(sha256sum < "$scene" 2>/dev/null | cut -c1-64)
    if [ "$now" = "$want" ]; then st=unchanged
    elif [ ! -f "$bk" ]; then st="restore FAILED (backup missing)"
    elif [ "$(sha256sum < "$bk" | cut -c1-64)" != "$want" ]; then st="restore FAILED (backup sha256 mismatch)"
    else
      tmp="$scene.boxp-restore.tmp"
      if cp -p "$bk" "$tmp" && [ "$(sha256sum < "$tmp" | cut -c1-64)" = "$want" ] && mv -f "$tmp" "$scene"; then st=restored
      else rm -f "$tmp"; st="restore FAILED (copy failed)"; fi
    fi
  fi
  n=0
  [ -f "$o/marker" ] && n=$(cd "$proj" 2>/dev/null && find Assets -type f -newer "$o/marker" 2>/dev/null | grep -c .)
  case "$st" in
    unchanged|restored|"no scene copy (editor not started)") ;;
    *)
      echo "post-check-pending: scene $st sha256=${want:0:12} assets-new-or-changed=$n $(date -u +%FT%TZ) (シーンに触れていない。次の Pod 起動で再び確かめる)"
      return 1 ;;
  esac
  echo "post-check: scene $st sha256=${want:0:12} assets-new-or-changed=$n $(date -u +%FT%TZ)"
}
probe_pkg_is_ours() { # $1=一時パッケージ $2=その回の出力ディレクトリ → 持ち主がその回で、中身が upload-prep の作る 4 つだけなら成功
  local pkg="$1" o="$2" other
  [ -f "$pkg/Editor/BoxpUploadPrep.cs" ] && [ -f "$pkg/.upload-prep-owner" ] || return 1
  [ "$(head -n1 "$pkg/.upload-prep-owner")" = "$o" ] || return 1
  other=$(cd "$pkg" && find . \( -type f -o -type l \) ! -name '*.meta' ! -path ./.upload-prep-owner \
    ! -path ./package.json ! -path ./upload-guard ! -path ./Editor/jp.boxp.ops-probe.Editor.asmdef ! -path ./Editor/BoxpUploadPrep.cs | head -n1)
  [ -z "$other" ]
}
stale_cleanup() { # $1=その回の出力ディレクトリ $2=プロジェクト → stale-cleanup の 1 行（その回が作った依頼ファイルと一時パッケージだけ消す）
  local o="${1%/}" proj="$2" rq=absent pk=absent pkg="$2/Packages/jp.boxp.ops-probe" req="$2/BoxpUploadPrep.request"
  if [ -e "$req" ]; then
    if grep -qxF "out=$o/gui-result.txt" "$req" 2>/dev/null; then
      if rm -f "$req"; then rq=removed; else rq="remove FAILED"; fi
    else rq=kept-other; fi
  fi
  if probe_pkg_is_ours "$pkg" "$o"; then
    if rm -rf "${pkg:?}" "${pkg:?}.meta"; then pk=removed; else pk="remove FAILED"; fi
  elif [ -e "$pkg" ]; then pk=kept-other; fi
  echo "stale-cleanup: request=$rq probe-package=$pk"
}
settle_one() { # $1=出力ディレクトリ $2=シーン $3=プロジェクト → post-check が無ければ片付けと事後確認（戻せなければ rc=1）
  local o="${1%/}" s="${1%/}/summary.txt" rc=0
  [ -f "$s" ] && grep -q '^post-check: ' "$s" && return 0
  grep -q '^result: ' "$s" 2>/dev/null \
    || echo "result: interrupted (Pod restarted or stopped before the preparation finished; not rerun, change upload-prep-id to retry) $(date -u +%FT%TZ)" >> "$s"
  stale_cleanup "$o" "$3" | tee -a "$s"
  post_check "$o" "$2" "$3" > "$o/.post-check.line" || rc=1
  tee -a "$s" < "$o/.post-check.line"; rm -f "$o/.post-check.line"
  return $rc
}
settle_pending() { # $1=.ops/upload-prep $2=シーン $3=プロジェクト → 未処理の回を新しい順にすべて事後確認。1 つでも戻せなければ rc=1
  local d rc=0
  # shellcheck disable=SC2045 # id は [A-Za-z0-9._-] だけなので ls の新しい順で足りる
  for d in $(ls -dt "$1"/*/ 2>/dev/null); do
    [ -d "$d" ] || continue
    echo "upload-prep[$(basename "$d")]: settle"
    settle_one "$d" "$2" "$3" || rc=1
  done
  return $rc
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/upload-prep-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="${UPLOAD_PREP_PROJECT:-$WORK/projects/vrchat_9-Migrated-Migrated}"
START_DELAY="${UPLOAD_PREP_START_DELAY:-300}"
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
PROBE_PKG="$PROJECT/Packages/jp.boxp.ops-probe"
REQUEST="$PROJECT/BoxpUploadPrep.request"
SCENE="$PROJECT/$SCENE_REL"
PROC_ROOT="${UPLOAD_PREP_PROC:-/proc}"

# 手順 0: id に関係なく、未処理の回（旧 id を含む）の片付けと事後確認を先に済ませる。
pending_ok=1
settle_pending "$WORK/.ops/upload-prep" "$SCENE" "$PROJECT" || pending_ok=0
if [ -z "$ID" ] || [ "$ID" = "none" ]; then echo "upload-prep: no request"; exit 0; fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then echo "upload-prep: invalid id"; exit 0; fi

OUT="$WORK/.ops/upload-prep/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
if [ -d "$OUT" ]; then echo "upload-prep[$ID]: already done (not rerun; change upload-prep-id to retry)"; exit 0; fi
if [ "$pending_ok" != 1 ]; then echo "upload-prep: earlier post-check pending; not starting (シーンが開始前の状態か分からない。post-check-pending の回のコピーを確かめること)"; exit 0; fi
# init `cli-build`（Editor の起動前）からは事後確認だけを呼ぶ（新しい準備は本体コンテナの ops だけが始める）。
if [ "${UPLOAD_PREP_POST_CHECK_ONLY:-0}" = 1 ]; then echo "upload-prep[$ID]: post-check only (no result yet; preparation starts in the unity container)"; exit 0; fi
mkdir -p "$OUT"
: > "$SUMMARY"; : > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }
if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 110x24-10-10 -title "upload-prep $ID" -e tail -n 200 -F "$PROGRESS" >/dev/null 2>&1 &
fi
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding|authcookie|twofactor' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
probe_lines() { [ -f "$1" ] && sed "s/^/  $2: /" "$1" | cut -c1-240 | tee -a "$SUMMARY" >> "$PROGRESS"; }
made_pkg=0; made_req=0
cleanup_pkg() { # この実行が作ったものだけ消す（前提で止まったときは何も消さない）
  if [ "$made_pkg" = 1 ] && [ -d "$PROBE_PKG" ]; then rm -rf "${PROBE_PKG:?}" "${PROBE_PKG:?}.meta" && say "probe-package: removed"; fi
  if [ "$made_req" = 1 ]; then rm -f "$REQUEST"; fi
}
finish() {
  cleanup_pkg
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  say "result: $1"
  exit 0
}

say "upload-prep[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ)"
sleep "$START_DELAY"
say "upload-prep[$ID]: start $(date -u +%FT%TZ) editor=$EDITOR_VERSION project=${PROJECT#"$WORK"/} scene=$SCENE_REL target-blueprint=${TARGET_BLUEPRINT_PREFIX}…"

avail_mb="$(avail_mb_of_bytes "$(df -B1 --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -dc 0-9)")"
lic=no
for f in "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf; do [ -s "$f" ] && lic=yes; done
ver=$(head -n1 "$PROJECT/ProjectSettings/ProjectVersion.txt" 2>/dev/null | tr -d '\r')
so="$PROJECT/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64/$PLUGIN_SO"
mnt_opts=$(findmnt -no OPTIONS --target "$PROJECT" 2>/dev/null | head -n1)
[ -n "$mnt_opts" ] || mnt_opts=$(awk -v w="$WORK" '$2==w{print $4}' /proc/mounts | tail -n1)
names=$(scene_name_count "$SCENE")
say "home avail: ${avail_mb}M license: $lic version: $(printf %s "$ver" | cut -c1-60) mount: $(printf %s "$mnt_opts" | cut -c1-80) target-name-lines: $names"
prf=$(pre_failures "$avail_mb" "$lic" "$ver" "$mnt_opts" "$so" "$SCENE" "$names")
if [ -e "$PROBE_PKG" ] || [ -e "$PROBE_PKG.meta" ] || [ -e "$REQUEST" ]; then
  prf="${prf:+$prf
}probe package or request already exists (not ours; left as is)"
fi
if [ -n "$(project_editor_pids "$PROJECT" "$PROC_ROOT")" ]; then
  prf="${prf:+$prf
}editor already open for this project (not ours; left as is)"
fi
if [ -n "$prf" ]; then
  printf '%s\n' "$prf" | sed 's/^/  pre-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "precondition failed (Editor は起動しない。コピーも変えていない)"
fi

mkdir -p "$OUT/scene-orig"
cp -p "$SCENE" "$OUT/scene-orig/SampleScene.unity" || finish "scene copy failed (Editor は起動しない)"
scene_sha=$(sha256sum < "$SCENE" | cut -c1-64)
echo "scene: sha256=$scene_sha" > "$OUT/scene-sha256"
touch "$OUT/marker"
say "scene: sha256=${scene_sha:0:12} (開始前。保存しない。次の Pod 起動時に変わっていればコピーから戻す)"

# 一時パッケージは出力ディレクトリの中で組み立ててから mv で置く（途中で Pod が止まっても Packages に作りかけを残さない）。
STAGE="$OUT/pkg-staging"
rm -rf "${STAGE:?}"; mkdir -p "$STAGE/Editor" || finish "staging failed (Editor は起動しない)"
printf '%s\n' "$OUT" > "$STAGE/.upload-prep-owner"
printf 'blueprint=%s\nprogress=%s\n' "$TARGET_BLUEPRINT_PREFIX" "$PROGRESS" > "$STAGE/upload-guard"
cat > "$STAGE/package.json" <<'J'
{ "name": "jp.boxp.ops-probe", "version": "0.0.1", "displayName": "boxp ops probe (temporary)", "unity": "2022.3" }
J
cat > "$STAGE/Editor/jp.boxp.ops-probe.Editor.asmdef" <<'J'
{ "name": "jp.boxp.ops-probe.Editor", "includePlatforms": ["Editor"], "autoReferenced": false }
J
cp "$OPS_DIR/BoxpUploadPrep.cs" "$STAGE/Editor/BoxpUploadPrep.cs" || finish "prep script missing (Editor は起動しない)"
mv -T "$STAGE" "$PROBE_PKG" || finish "probe package placement failed (Editor は起動しない)"
made_pkg=1
printf 'out=%s\nprogress=%s\nscene=%s\nname=%s\nblueprint=%s\nplugin=%s\n' \
  "$OUT/gui-result.txt" "$PROGRESS" "$SCENE_REL" "$TARGET_NAME" "$TARGET_BLUEPRINT_PREFIX" "$so" > "$OUT/request.tmp" \
  && mv -f "$OUT/request.tmp" "$REQUEST" || finish "request write failed (Editor は起動しない)"
made_req=1

mkdir -p "$(dirname "$EDITOR_LINK")"
[ -e "$EDITOR_LINK" ] || ln -sfn /opt/unity "$EDITOR_LINK"

t=$SECONDS
unity --non-interactive open "$PROJECT" --editor-path "$EDITOR_BIN" \
  --build-target StandaloneWindows64 --wait --args "-logFile $OUT/gui-editor.log" \
  > "$OUT/gui.out" 2> "$OUT/gui.err" &
up=$!
while :; do
  if kill -0 "$up" 2>/dev/null; then alive=yes; else alive=no; fi
  state=$(prep_wait_state "$OUT/gui-result.txt" "$alive")
  [ "$state" = running ] || break
  if [ $((SECONDS - t)) -ge "$PREP_TIMEOUT" ]; then state=timeout; say "gui: timeout after ${PREP_TIMEOUT}s"; break; fi
  echo "  +$((SECONDS - t))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) result-lines=$(wc -l < "$OUT/gui-result.txt" 2>/dev/null || echo 0)" >> "$PROGRESS"
  sleep 10
done
say "gui: state=$state $((SECONDS - t))s"
probe_lines "$OUT/gui-result.txt" gui

# シェーダーコンパイラプラグイン: 今回の Editor のプロセスに載っているか、今回のログに読み込みの失敗が無いか（読むだけ。ほかのプロセスは数えない）。
mapped=$(editor_plugin_mapped "$OUT/gui-editor.log" "$PROC_ROOT")
blog=$(ls -t "$WORK"/.ops/avatar-build/*/gui-editor.log 2>/dev/null | head -n1)
loglines=0; logerr=0; runerr=0; runlines=0
for lf in $blog "$OUT/gui-editor.log"; do
  [ -f "$lf" ] || continue
  read -r l e <<<"$(plugin_log_counts "$lf")"
  loglines=$((loglines + l)); logerr=$((logerr + e))
  [ "$lf" = "$OUT/gui-editor.log" ] && { runerr=$e; runlines=$l; }
done
logok=no; [ -r "$OUT/gui-editor.log" ] && [ -s "$OUT/gui-editor.log" ] && logok=yes
pstate=$(shader_plugin_state "$mapped" "$runlines" "$runerr" "$logok")
say "shader-plugin: $pstate mapped=$mapped log-lines=$loglines log-errors=$logerr this-run-errors=$runerr (logs: ${blog:+avatar-build $(basename "$(dirname "$blog")")}, this run)"
[ "$logerr" -gt 0 ] && grep -iF vrc_shader_compiler $blog "$OUT/gui-editor.log" 2>/dev/null | grep -iE "$PLUGIN_FAIL_RE" \
  | redact 6 | sed 's/^/  plugin-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"

alive=no; [ "$state" = ready ] && [ -n "$(our_editor_pids "$OUT/gui-editor.log" "$PROC_ROOT")" ] && alive=yes
res=$(judge_prep "$OUT/gui-result.txt" "$alive" "$pstate")
[ "$pstate" = loaded ] || say "shader-plugin: 今回の Editor での読み込みを確かめられない（$pstate）ため、アップロードへ進まない（Editor を閉じる。Owner はこの回では操作しないこと）"
if [ "$res" = "ready for owner" ]; then
  disown "$up" 2>/dev/null || true
  made_pkg=0 # 一時パッケージは残す（Editor を開いている間 build guard を効かせる）。次の Pod 起動の settle で持ち主を確かめて消す。
  say "probe-package: kept while the editor is open (build guard; removed at next Pod start)"
  say "gui: editor left open for owner (SDK パネルを開き対象を選択済み。ログイン・照合・アップロード・同意は Owner が noVNC で行う)"
  finish "ready for owner (Editor は開いたまま。ログイン・Build・アップロード・同意はしていない)"
fi
# 今回起動した Editor（今回の -logFile を持つプロセス）だけを閉じる。本人が開いた Editor には触れない。
say "$(stop_our_editor "$OUT/gui-editor.log" "$PROC_ROOT")"
grep -E 'error|Error|Exception|Performance' "$OUT/gui-editor.log" 2>/dev/null | grep -v BoxpUploadPrep \
  | redact 12 | sed 's/^/  gui-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
finish "$res"
