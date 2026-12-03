#!/bin/bash
# BOXP-920（plan.md 段階 4 の事前確認）: Owner 立ち会いの初回アップロードの前に、SampleScene 内の現用アバター 1 体
# （一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)、blueprintId avtr_6b1ce8f3…）を照合し、SDK 公開の計算で PC 版の
# パフォーマンスランク・Per-Platform Override の有無・シェーダーコンパイラプラグインの読み込みを記録して、Editor を必ず閉じる。
# 仕様: vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md（BOXP-921 案 B: 読み取りの確認だけ）
#
# - 本体コンテナ `unity` の supervisord [program:ops] が run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   まず各回が作った一時パッケージの残りを片付けの Editor（batch mode の BoxpUploadPrep.Cleanup）に消させ（同じプロジェクトの Editor が見えれば起動しない）、
#   途中で止まった回（result の無い回）に interrupted を書く（シーンは戻さない）。
# - 一時パッケージを消すのは、そのプロジェクトを開いている Unity の中だけ（確認の Editor は終了直前に自分で消す）。Unity は同じプロジェクトを
#   2 つ目の Editor で開かないので、片付けと本人の Editor は順序によらず重ならない（BOXP-920 CD-05）。シェルは置くときの mv だけで、消さない。
#   その後、ops/upload-prep-id が none 以外で、その id の出力がまだ無いときだけ確認する。
# - Editor は batch mode（unity run -executeMethod）で動かす。画面付きだと Unity がレイアウトを復元して SDK パネルが開き、保存済み
#   ログインが再開され得るため。SDK パネルを開かない。VRChat ログイン（代理を含む）・Build・BuildAndUpload・アップロード・著作権同意・公開設定の変更・
#   シーンの保存・シーンを戻すこと・SDK の改変はしない。Editor を開く所から先は Owner が noVNC で自分で行う。
# - PVC の外へは何も送らない。VRChat の Cookie・認証情報は読まない。
set -uo pipefail

_here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 対象・前提の判定は avatar-build.sh と同じものを使う（source では関数と定数だけ読まれる）。
# shellcheck disable=SC1091
. "$_here/avatar-build.sh"

PREP_TIMEOUT="${UPLOAD_PREP_TIMEOUT:-1800}"
PLUGIN_SO=libvrc_shader_compiler_plugin.so

# ---- 判定（結果ファイルの行だけで決める）----
only_lines() { # $1=ファイル $2=対象行の正規表現 $3=期待する行 $4=最少の行数（既定 1）→ 対象行がその数以上あり、すべて期待する行なら成功
  local f="$1" re="$2" want="$3" l n=0
  while IFS= read -r l; do
    [ "$l" = "$want" ] || return 1
    n=$((n + 1))
  done < <(grep -E "$re" "$f")
  [ "$n" -ge "${4:-1}" ]
}
# fail-closed: 肯定の証拠がすべてそろうときだけ checks ok。欠けた・読めない・知らない値はすべて failed。
judge_checks() { # $1=batch-result.txt $2=plugin_log_state $3=今回の Editor が閉じたか yes/no $4=シーンが開始前と同じか yes/no $5=一時パッケージが無くなったか yes/no → checks ok | failed: ...
  local f="$1" r=() m
  if [ ! -f "$f" ]; then echo "failed: no result file"; return; fi
  grep -qE '^[a-z-]*exception[^:]*: ' "$f" && r+=("exception recorded")
  only_lines "$f" '^mode: ' 'mode: batch' || r+=("not batch mode")
  only_lines "$f" '^logged-in: ' 'logged-in: False' 2 || r+=("login state not confirmed as logged out")
  only_lines "$f" '^sdk-panel: ' 'sdk-panel: none' || r+=("sdk panel not confirmed closed")
  grep -qE '^scene-opened: True' "$f" || r+=("scene not opened")
  m=$(sed -n 's/^target-matches: \([0-9]*\)$/\1/p' "$f" | head -n1)
  [ "$m" = 1 ] || r+=("target not unique (${m:-none})")
  grep -qE '^target: active=[A-Za-z]+ descriptor=[A-Za-z_]+ pipeline=True blueprint-match=True ' "$f" \
    && ! grep -qE '^target: .*descriptor=none ' "$f" || r+=("target check failed")
  if ! grep -qE '^perf-overall: (Excellent|Good|Medium|Poor|VeryPoor)$' "$f"; then
    m=$(sed -n 's/^perf-overall: //p' "$f" | head -n1 | LC_ALL=C tr -d "\n" | LC_ALL=C tr -c '\040-\176' '?' | LC_ALL=C cut -c1-80)
    r+=("perf rank not recorded (${m:-none})")
  fi
  only_lines "$f" '^platform-overrides: ' 'platform-overrides: none' || r+=("platform overrides present or unknown (止めて本人に知らせる)")
  only_lines "$f" '^shader-plugin-self: ' 'shader-plugin-self: dlopen=ok mapped=True' || r+=("shader plugin self check failed")
  [ "${2:-}" = clean ] || r+=("shader plugin log ${2:-none}")
  grep -qE '^done: ' "$f" || r+=("no done line")
  grep -qiE '^(build|upload)[a-z-]*: ' "$f" && r+=("build/upload line recorded")
  [ "${3:-}" = yes ] || r+=("editor not closed")
  [ "${4:-}" = yes ] || r+=("scene changed (not restored)")
  [ "${5:-}" = yes ] || r+=("probe package not removed")
  if [ ${#r[@]} -eq 0 ]; then echo "checks ok"; else local IFS=';'; echo "failed: ${r[*]}"; fi
}
plugin_log_state() { # $1=今回の Editor ログが読めたか yes/no $2=そのうちプラグイン名を含む失敗らしい行数 → clean | load-errors | log-missing
  if [ "${1:-}" != yes ]; then echo log-missing
  elif [ "${2:-x}" = 0 ]; then echo clean
  else echo load-errors; fi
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
our_editor_pids() { # $1=今回の結果ファイルのパス $2=/proc → コマンドラインに「-boxpPrepOut $1」を含むプロセスの PID（今回起動したものだけ）
  local res="$1" pr="${2:-/proc}" d c
  for d in "$pr"/[0-9]*; do
    [ -r "$d/cmdline" ] || continue
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case " $c " in *" -boxpPrepOut $res "*) basename "$d" ;; esac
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
editor_closed() { # $1=今回の結果ファイルのパス $2=/proc → yes（今回の Editor が残っていない）| no
  if [ -z "$(our_editor_pids "$1" "${2:-/proc}")" ]; then echo yes; else echo no; fi
}
stop_our_editor() { # $1=今回の結果ファイルのパス $2=/proc → 今回の Editor だけに SIGTERM、CLOSE_TIMEOUT 秒後も残れば SIGKILL（ほかの Editor には送らない）
  local pids p i left=""
  pids=$(our_editor_pids "$1" "${2:-/proc}" | tr '\n' ' ')
  if [ -z "${pids// /}" ]; then echo "editor: no editor of this run left (others untouched)"; return 0; fi
  for p in $pids; do kill -TERM "$p" 2>/dev/null; done
  for ((i = 0; i < ${CLOSE_TIMEOUT:-60}; i++)); do
    left=""; for p in $pids; do kill -0 "$p" 2>/dev/null && left="$left $p"; done
    [ -z "$left" ] && break
    sleep 1
  done
  for p in $left; do kill -KILL "$p" 2>/dev/null; done
  echo "editor: editor of this run was still running; closed pids=${pids% }${left:+ killed=${left# }}"
}
probe_pkg_is_ours() { # $1=一時パッケージ $2=その回の出力ディレクトリ → 持ち主がその回で、中身が upload-prep の作る 4 つだけなら成功
  local pkg="$1" o="$2" other
  [ -f "$pkg/Editor/BoxpUploadPrep.cs" ] && [ -f "$pkg/.upload-prep-owner" ] || return 1
  [ "$(head -n1 "$pkg/.upload-prep-owner")" = "$o" ] || return 1
  other=$(cd "$pkg" && find . \( -type f -o -type l \) ! -name '*.meta' ! -path ./.upload-prep-owner \
    ! -path ./package.json ! -path ./Editor/jp.boxp.ops-probe.Editor.asmdef ! -path ./Editor/BoxpUploadPrep.cs | head -n1)
  [ -z "$other" ]
}
editor_bin() { # 確認・片付けの Editor（Hub と同じ 2022.3.22f1。/opt/unity を ~/.vrchat-unity/editors/<版> から指す）
  local link="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
  mkdir -p "$(dirname "$link")"
  [ -e "$link" ] || ln -sfn /opt/unity "$link"
  echo "$link/Editor/Unity"
}
# 一時パッケージを消すのは、そのプロジェクトを開いている Unity の中だけ（BOXP-920 CD-05）。Unity は同じプロジェクトを 2 つ目の Editor で開かないので、
# 片付けと本人の Editor は順序によらず重ならない。シェルは消さない（project_editor_pids は無駄な起動を避ける見送りだけ）。
stale_cleanup() { # $1=その回の出力ディレクトリ $2=プロジェクト $3=/proc → その回が作った一時パッケージだけ、片付けの Editor（BoxpUploadPrep.Cleanup）に消させる（何度呼んでもよい）
  local o="${1%/}" pk=absent pkg="$2/Packages/jp.boxp.ops-probe" res why
  if probe_pkg_is_ours "$pkg" "$o"; then
    if [ -n "$(project_editor_pids "$2" "${3:-/proc}")" ]; then pk=kept-editor-open
    else
      res="$o/cleanup-result.txt"
      rm -f "$res"
      timeout $(( ${UPLOAD_PREP_CLEANUP_TIMEOUT:-900} + 60 )) unity --non-interactive run "$2" --editor-path "$(editor_bin)" \
        --log-file "$o/cleanup-editor.log" --no-tail --timeout "${UPLOAD_PREP_CLEANUP_TIMEOUT:-900}" -- \
        -buildTarget Win64 -executeMethod BoxpUploadPrep.Cleanup -boxpPrepOwner "$o" -boxpPrepOut "$res" \
        > "$o/cleanup.out" 2> "$o/cleanup.err"
      stop_our_editor "$res" "${3:-/proc}" > /dev/null
      if [ "$(pkg_gone "$pkg")" = yes ]; then pk=removed
      else
        why=$(sed -n 's/^probe-cleanup: //p' "$res" 2>/dev/null | head -n1 | cut -c1-120)
        pk="kept-not-removed (${why:-editor did not run})"
      fi
    fi
  elif [ -e "$pkg" ]; then pk=kept-other; fi
  echo "stale-cleanup: probe-package=$pk"
}
pkg_gone() { # $1=一時パッケージ → yes（本体も .meta も無い）| no
  if [ -e "$1" ] || [ -L "$1" ] || [ -e "$1.meta" ]; then echo no; else echo yes; fi
}
scene_compare() { # $1=開始前の sha256 $2=シーン → unchanged | changed | unknown
  local now
  [ -n "$1" ] || { echo unknown; return; }
  now=$(sha256sum < "$2" 2>/dev/null | cut -c1-64)
  if [ -z "$now" ]; then echo unknown; elif [ "$now" = "$1" ]; then echo unchanged; else echo changed; fi
}
settle_runs() { # $1=.ops/upload-prep $2=シーン $3=プロジェクト $4=/proc → 各回の一時パッケージの残りを片付けの Editor に消させ、result の無い回には片付けの後に interrupted を書く（シーンは戻さない）
  local d s want c waited=0
  for d in "$1"/*/; do
    [ -d "$d" ] || continue
    d="${d%/}"; s="$d/summary.txt"
    # 片付けの Editor を起動するときだけ、Pod の起動で 1 回 Hub の起動を待つ。
    if [ "$waited" = 0 ] && probe_pkg_is_ours "$3/Packages/jp.boxp.ops-probe" "$d" && [ -z "$(project_editor_pids "$3" "${4:-/proc}")" ]; then
      sleep "${UPLOAD_PREP_START_DELAY:-300}"; waited=1
    fi
    c=$(stale_cleanup "$d" "$3" "${4:-/proc}")
    if grep -q '^result: ' "$s" 2>/dev/null; then
      case "$c" in *=removed|*=kept-not-removed*|*=kept-editor-open) echo "$c" >> "$s" ;; esac
      continue
    fi
    echo "upload-prep[$(basename "$d")]: interrupted; $c"
    echo "$c" >> "$s"
    case "$c" in *=kept-not-removed*|*=kept-editor-open) continue ;; esac
    want=$(sed -n 's/^scene: sha256=\([0-9a-f]\{64\}\).*/\1/p' "$d/scene-sha256" 2>/dev/null | head -n1)
    [ -n "$want" ] && echo "scene-after-interrupt: $(scene_compare "$want" "$2") (not restored; 本人に知らせる) sha256=${want:0:12}" >> "$s"
    echo "result: interrupted (Pod restarted or stopped before the checks finished; not rerun, change upload-prep-id to retry) $(date -u +%FT%TZ)" >> "$s"
  done
}
show_xterm() { # $1=題 $2=ファイル → noVNC の画面に出す（起動のたびに。ops は Pod 起動直後に動くので X が出るまで少し待つ）
  local i
  [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1 || return 0
  ( for ((i = 0; i < 12; i++)); do xterm -geometry 110x24-10-10 -title "$1" -e tail -n 200 -F "$2" && break; sleep 5; done ) >/dev/null 2>&1 &
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/upload-prep-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="${UPLOAD_PREP_PROJECT:-$WORK/projects/vrchat_9-Migrated-Migrated}"
START_DELAY="${UPLOAD_PREP_START_DELAY:-300}"
PROBE_PKG="$PROJECT/Packages/jp.boxp.ops-probe"
SCENE="$PROJECT/$SCENE_REL"
PROC_ROOT="${UPLOAD_PREP_PROC:-/proc}"

# 手順 0: id に関係なく、残りの片付けを先に済ませる（シーンは戻さない）。
settle_runs "$WORK/.ops/upload-prep" "$SCENE" "$PROJECT" "$PROC_ROOT"
if [ -z "$ID" ] || [ "$ID" = "none" ]; then echo "upload-prep: no request"; exit 0; fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then echo "upload-prep: invalid id"; exit 0; fi

OUT="$WORK/.ops/upload-prep/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
LOG="$OUT/batch-editor.log"
RESULT="$OUT/batch-result.txt"
if [ -d "$OUT" ]; then
  echo "upload-prep[$ID]: already done (not rerun; change upload-prep-id to retry)"
  show_xterm "upload-prep $ID" "$SUMMARY"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"; : > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }
show_xterm "upload-prep $ID" "$PROGRESS"
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding|authcookie|twofactor' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
made_pkg=0
cleanup_ours() { # この実行が置いた一時パッケージがまだ残っていれば、片付けの Editor に消させる（シェルは消さない。前提で止まったときは何もしない）
  [ "$made_pkg" = 1 ] || return 0
  [ "$(pkg_gone "$PROBE_PKG")" = yes ] || say "$(stale_cleanup "$OUT" "$PROJECT" "$PROC_ROOT")"
  made_pkg=0
}
finish() {
  cleanup_ours
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  say "result: $1"
  exit 0
}

say "upload-prep[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ。result が出るまで Editor を開かないこと)"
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
if [ -e "$PROBE_PKG" ] || [ -e "$PROBE_PKG.meta" ]; then
  prf="${prf:+$prf
}probe package already exists (not ours; left as is)"
fi
if [ -n "$(project_editor_pids "$PROJECT" "$PROC_ROOT")" ]; then
  prf="${prf:+$prf
}editor already open for this project (not ours; left as is)"
fi
if [ -n "$prf" ]; then
  printf '%s\n' "$prf" | sed 's/^/  pre-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "precondition failed (Editor は起動しない)"
fi

scene_sha=$(sha256sum < "$SCENE" | cut -c1-64)
echo "scene: sha256=$scene_sha" > "$OUT/scene-sha256"
say "scene: sha256=${scene_sha:0:12} (開始前。保存しない。変わっていても戻さず知らせる)"

# 一時パッケージは出力ディレクトリの中で組み立ててから mv で置く（途中で Pod が止まっても Packages に作りかけを残さない）。
STAGE="$OUT/pkg-staging"
rm -rf "${STAGE:?}"; mkdir -p "$STAGE/Editor" || finish "staging failed (Editor は起動しない)"
printf '%s\n' "$OUT" > "$STAGE/.upload-prep-owner"
cat > "$STAGE/package.json" <<'J'
{ "name": "jp.boxp.ops-probe", "version": "0.0.1", "displayName": "boxp ops probe (temporary)", "unity": "2022.3" }
J
cat > "$STAGE/Editor/jp.boxp.ops-probe.Editor.asmdef" <<'J'
{ "name": "jp.boxp.ops-probe.Editor", "includePlatforms": ["Editor"], "autoReferenced": false }
J
cp "$OPS_DIR/BoxpUploadPrep.cs" "$STAGE/Editor/BoxpUploadPrep.cs" || finish "prep script missing (Editor は起動しない)"
mv -T "$STAGE" "$PROBE_PKG" || finish "probe package placement failed (Editor は起動しない)"
made_pkg=1
# 対象名に日本語が入るので、値は引数でなくファイルで渡す（<out> の中だけ。プロジェクトには置かない）。
printf 'scene=%s\nname=%s\nblueprint=%s\nplugin=%s\n' \
  "$SCENE_REL" "$TARGET_NAME" "$TARGET_BLUEPRINT_PREFIX" "$so" > "$OUT/params.txt" || finish "params write failed (Editor は起動しない)"

EDITOR_BIN="$(editor_bin)"

t=$SECONDS
unity --non-interactive run "$PROJECT" --editor-path "$EDITOR_BIN" \
  --log-file "$LOG" --no-tail --timeout "$PREP_TIMEOUT" -- \
  -buildTarget Win64 -executeMethod BoxpUploadPrep.Batch -boxpPrepOwner "$OUT" -boxpPrepOut "$RESULT" -boxpPrepParams "$OUT/params.txt" \
  > "$OUT/batch.out" 2> "$OUT/batch.err" &
up=$!
state=exited
while kill -0 "$up" 2>/dev/null; do
  if [ $((SECONDS - t)) -ge "$PREP_TIMEOUT" ]; then state=timeout; say "editor: timeout after ${PREP_TIMEOUT}s"; break; fi
  echo "  +$((SECONDS - t))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) result-lines=$(cat "$RESULT" 2>/dev/null | wc -l)" >> "$PROGRESS"
  sleep 10
done
say "editor: state=$state $((SECONDS - t))s"
# 今回起動した Editor（今回の -boxpPrepOut を持つプロセス）だけを閉じる。本人が開いた Editor には触れない。
say "$(stop_our_editor "$RESULT" "$PROC_ROOT")"
[ "$state" = timeout ] && kill "$up" 2>/dev/null
closed=$(editor_closed "$RESULT" "$PROC_ROOT")
say "editor-closed: $closed"
cleanup_ours
gone=$(pkg_gone "$PROBE_PKG")
say "probe-package-gone: $gone"
[ -f "$RESULT" ] && sed 's/^/  check: /' "$RESULT" | cut -c1-240 | tee -a "$SUMMARY" >> "$PROGRESS"

sst=$(scene_compare "$scene_sha" "$SCENE")
if [ "$sst" = unchanged ]; then say "scene: unchanged sha256=${scene_sha:0:12}"; same=yes
else say "scene: $sst (not restored; 本人に知らせる) sha256-before=${scene_sha:0:12}"; same=no; fi

# シェーダーコンパイラプラグインのログ: 今回の Editor ログだけで判定する。段階 3 のログは記録だけ。
logok=no; [ -r "$LOG" ] && [ -s "$LOG" ] && logok=yes
read -r runlines runerr <<<"$(plugin_log_counts "$LOG")"
pls=$(plugin_log_state "$logok" "$runerr")
blog=$(ls -t "$WORK"/.ops/avatar-build/*/gui-editor.log 2>/dev/null | head -n1)
read -r blines berr <<<"$(plugin_log_counts "${blog:-/nonexistent}")"
self=$(sed -n 's/^shader-plugin-self: //p' "$RESULT" 2>/dev/null | head -n1)
say "shader-plugin: $pls self=${self:-none} log-lines=$runlines this-run-errors=$runerr (avatar-build log: lines=$blines errors=$berr, 判定に入れない)"
[ "$runerr" != 0 ] && grep -iF vrc_shader_compiler "$LOG" 2>/dev/null | grep -iE "$PLUGIN_FAIL_RE" \
  | redact 6 | sed 's/^/  plugin-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"

res=$(judge_checks "$RESULT" "$pls" "$closed" "$same" "$gone")
if [ "$res" != "checks ok" ]; then
  grep -E 'error|Error|Exception' "$LOG" 2>/dev/null | grep -v BoxpUploadPrep \
    | redact 12 | sed 's/^/  editor-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "$res (アップロードへ進まず本人に知らせる)"
fi
finish "checks ok (Editor は閉じた。ログイン・Build・アップロード・同意・保存はしていない。Editor を開く所から先は本人の手順)"
