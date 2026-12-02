#!/bin/bash
# BOXP-915（plan.md 段階 3）: 取り込み済みの実プロジェクトのコピーで、SampleScene 内の名前が完全一致する
# 現用アバター 1 体（一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)、blueprintId avtr_6b1ce8f3…）だけを、
# VRChat SDK 公式の公開 API IVRCSdkAvatarBuilderApi.Build(GameObject)（ビルドだけ）で Windows 向けにビルドする。
# 仕様: vault Projects/vrchat-avatar-on-lolice/avatar-build-spec.md
#
# - 本体コンテナ `unity` の supervisord [program:ops] が run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   ops/avatar-build-id が none 以外で、その id の結果がまだ無いときだけ動く。途中で Pod が作り直されたら
#   interrupted を記録して再実行しない。
# - VRChat ログイン（代理を含む）・BuildAndUpload・アップロード・著作権同意・SDK の改変・シーンの保存はしない。
#   ログインを求められたら回避せず `login required` を書いて止まる。そのとき Editor は閉じずに残す
#   （Owner が noVNC の SDK パネルでログインする直前の状態）。
# - 成果物は /work/.ops/avatar-build/<id>/artifact/（PVC 内）にだけ置く。PVC の外へは送らない。
# - SampleScene.unity は開始前に sha256 とコピーを取り、変わっていたらコピーから戻す。
set -uo pipefail

EDITOR_VERSION=2022.3.22f1
MIN_HOME_MB=2048
SCENE_REL=Assets/Scenes/SampleScene.unity
TARGET_NAME='一箱-春浦-2024-05-30-001-PS-FTTemplate(VRChat)'
# シーンの YAML では名前が \uXXXX の形で書かれている（BOXP-914 で確認）。
TARGET_NAME_ESC='\u4E00\u7BB1-\u6625\u6D66-2024-05-30-001-PS-FTTemplate(VRChat)'
TARGET_BLUEPRINT_PREFIX=avtr_6b1ce8f3
GUI_HOLD="${AVATAR_BUILD_GUI_HOLD:-300}"
# Editor 起動・シーン読み込み（〜900）＋パネル 180＋描画 20＋ビルド 3600＋hold＋余裕
GUI_TIMEOUT=$((GUI_HOLD + 5400))
CLOSE_TIMEOUT=60

# ---- 判定（結果ファイルの行だけで決める）----
scene_name_count() { # $1=scene file → 名前が完全一致する m_Name / value 行の数
  [ -f "$1" ] || { echo 0; return; }
  grep -cxE "[[:space:]]*(m_Name|value): \"?$(printf %s "$TARGET_NAME_ESC" | sed 's/[][\\.*^$()+?{}|]/\\&/g')\"?" "$1" 2>/dev/null || true
}
pre_failures() { # $1=home avail MB $2=license yes/no $3=ProjectVersion 1 行目 $4=mount opts $5=.so $6=scene $7=対象名の行数
  [ "${1:-0}" -ge "$MIN_HOME_MB" ] 2>/dev/null || echo "home avail ${1:-unknown}M < ${MIN_HOME_MB}M"
  [ "$2" = yes ] || echo "no Unity license in HOME"
  [ "$3" = "m_EditorVersion: $EDITOR_VERSION" ] || echo "editor version mismatch ($(printf %s "$3" | cut -c1-60))"
  [ -n "$4" ] || echo "mount options unknown"
  case ",$4," in *,noexec,*) echo "project mount is noexec";; esac
  [ -s "$5" ] || echo "shader compiler plugin .so missing"
  [ -f "$6" ] || echo "scene missing ($SCENE_REL)"
  [ "${7:-0}" = 1 ] || echo "target name lines ${7:-0} in scene (exactly 1 required)"
}
avail_mb_of_bytes() { case "$1" in ''|*[!0-9]*) return 0;; esac; echo $(( $1 / 1048576 )); }
judge_result() { # $1=gui-result.txt $2=artifact dir → ok | login required | failed: ...
  local f="$1" a="$2" r=() m b
  if [ ! -f "$f" ]; then echo "failed: no result file"; return; fi
  if grep -q '^login-required: ' "$f"; then echo "login required"; return; fi
  b=$(grep -m1 '^build: ' "$f" | cut -c8-)
  case "$b" in failed*) if printf %s "$b" | grep -qiE 'log(ged)? ?in|sign ?in|authenticat'; then echo "login required"; return; fi;; esac
  grep -q '^done: ' "$f" || r+=("no done line")
  grep -qE '^(exception|tick-exception[^:]*|menu-exception|scene-exception): ' "$f" && r+=("exception recorded")
  if ! grep -qE '^logged-in: ' "$f"; then r+=("logged-in not recorded")
  elif grep -E '^logged-in: ' "$f" | grep -qvE '^logged-in: False$'; then r+=("not a no-login run"); fi
  grep -qE '^scene-opened: True' "$f" || r+=("scene not opened")
  m=$(sed -n 's/^target-matches: \([0-9]*\)$/\1/p' "$f" | head -n1)
  [ "$m" = 1 ] || r+=("target not unique (${m:-none})")
  grep -qE '^target: active=[A-Za-z]+ descriptor=[A-Za-z_]+ pipeline=True blueprint-match=True ' "$f" \
    && ! grep -qE '^target: .*descriptor=none ' "$f" || r+=("target check failed")
  grep -qE '^panel-window: open ' "$f" || r+=("panel window not open")
  grep -qE '^try-get-builder: True$' "$f" || r+=("TryGetBuilder not true")
  [ "$b" = ok ] || r+=("build not ok ($(printf %s "${b:-none}" | cut -c1-80))")
  grep -qE '^build-artifact: .+ [1-9][0-9]* bytes$' "$f" || r+=("editor did not confirm artifact")
  grep -qE '^build-artifact-copied: yes$' "$f" || r+=("artifact not copied")
  find "$a" -maxdepth 1 -type f -name '*.vrca' -size +0 2>/dev/null | grep -q . || r+=("no .vrca in artifact dir")
  if [ ${#r[@]} -eq 0 ]; then echo ok; else local IFS=';'; echo "failed: ${r[*]}"; fi
}
gui_wait_state() { # $1=gui-result.txt $2=Editor が動いているか yes/no → running | exited | login-hold
  [ "$2" = yes ] || { echo exited; return; }
  if [ -f "$1" ] && grep -q '^login-required: ' "$1"; then echo login-hold; else echo running; fi
}
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/avatar-build-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="${AVATAR_BUILD_PROJECT:-$WORK/projects/vrchat_9-Migrated-Migrated}"
START_DELAY="${AVATAR_BUILD_START_DELAY:-300}"
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
PROBE_PKG="$PROJECT/Packages/jp.boxp.ops-probe"
REQUEST="$PROJECT/BoxpAvatarBuild.request"

if [ -z "$ID" ] || [ "$ID" = "none" ]; then echo "avatar-build: no request"; exit 0; fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then echo "avatar-build: invalid id"; exit 0; fi

OUT="$WORK/.ops/avatar-build/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then echo "avatar-build[$ID]: already done (not rerun)"; exit 0; fi
if [ -d "$OUT" ]; then
  echo "result: interrupted (Pod restarted or stopped before the build finished; not rerun, change avatar-build-id to retry) $(date -u +%FT%TZ)" >> "$SUMMARY"
  echo "avatar-build[$ID]: previous attempt interrupted; recorded, not rerun"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"; : > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }
if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 110x22-10-10 -title "avatar-build $ID" -e tail -n 200 -F "$PROGRESS" >/dev/null 2>&1 &
fi
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding|authcookie|twofactor' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
probe_lines() { [ -f "$1" ] && sed "s/^/  $2: /" "$1" | cut -c1-240 | tee -a "$SUMMARY" >> "$PROGRESS"; }

SCENE="$PROJECT/$SCENE_REL"
scene_restore() {
  [ -f "$OUT/scene-orig/SampleScene.unity" ] || return 0
  local now; now=$(sha256sum < "$SCENE" 2>/dev/null | cut -c1-64)
  if [ "$now" = "$scene_sha" ]; then say "scene: unchanged sha256=${scene_sha:0:12}"; return 0; fi
  cp -p "$OUT/scene-orig/SampleScene.unity" "$SCENE" && say "scene: changed (restored from copy, sha256=${scene_sha:0:12})" \
    || say "scene: changed (restore FAILED)"
}
finish() {
  if [ -d "$PROBE_PKG" ]; then rm -rf "${PROBE_PKG:?}" "${PROBE_PKG:?}.meta" && say "probe-package: removed"; fi
  rm -f "$REQUEST"
  [ -n "${scene_sha:-}" ] && scene_restore
  if [ -f "$OUT/marker" ]; then
    say "assets-new-or-changed: $(cd "$PROJECT" && find Assets -type f -newer "$OUT/marker" 2>/dev/null | grep -c .) files (ビルド中に Assets 配下で作られた・更新されたもの)"
  fi
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
  say "disk: home avail=$(avail_mb_of_bytes "$(df -B1 --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -dc 0-9)")M work avail=$(df -BM --output=avail "$WORK" 2>/dev/null | tail -n1 | tr -d ' ')"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  say "result: $1"
  exit 0
}

say "avatar-build[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ)"
sleep "$START_DELAY"
say "avatar-build[$ID]: start $(date -u +%FT%TZ) editor=$EDITOR_VERSION project=${PROJECT#"$WORK"/} scene=$SCENE_REL target-blueprint=${TARGET_BLUEPRINT_PREFIX}…"

avail_mb="$(avail_mb_of_bytes "$(df -B1 --output=avail "$HOME" 2>/dev/null | tail -n1 | tr -dc 0-9)")"
lic=no
for f in "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf; do [ -s "$f" ] && lic=yes; done
ver=$(head -n1 "$PROJECT/ProjectSettings/ProjectVersion.txt" 2>/dev/null | tr -d '\r')
so="$PROJECT/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so"
mnt_opts=$(findmnt -no OPTIONS --target "$PROJECT" 2>/dev/null | head -n1)
[ -n "$mnt_opts" ] || mnt_opts=$(awk -v w="$WORK" '$2==w{print $4}' /proc/mounts | tail -n1)
names=$(scene_name_count "$SCENE")
say "home avail: ${avail_mb}M license: $lic version: $(printf %s "$ver" | cut -c1-60) mount: $(printf %s "$mnt_opts" | cut -c1-80) target-name-lines: $names"
prf=$(pre_failures "$avail_mb" "$lic" "$ver" "$mnt_opts" "$so" "$SCENE" "$names")
if [ -n "$prf" ]; then
  printf '%s\n' "$prf" | sed 's/^/  pre-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "precondition failed (Editor は起動しない。コピーも変えていない)"
fi

mkdir -p "$OUT/scene-orig" "$OUT/artifact"
cp -p "$SCENE" "$OUT/scene-orig/SampleScene.unity" || finish "scene copy failed (Editor は起動しない)"
scene_sha=$(sha256sum < "$SCENE" | cut -c1-64)
touch "$OUT/marker"
say "scene: sha256=${scene_sha:0:12} (開始前。保存しない・変わったら戻す)"

mkdir -p "$PROBE_PKG/Editor"
cat > "$PROBE_PKG/package.json" <<'J'
{ "name": "jp.boxp.ops-probe", "version": "0.0.1", "displayName": "boxp ops probe (temporary)", "unity": "2022.3" }
J
cat > "$PROBE_PKG/Editor/jp.boxp.ops-probe.Editor.asmdef" <<'J'
{ "name": "jp.boxp.ops-probe.Editor", "includePlatforms": ["Editor"], "autoReferenced": false }
J
cp "$OPS_DIR/BoxpAvatarBuild.cs" "$PROBE_PKG/Editor/BoxpAvatarBuild.cs" || finish "build script missing"
printf 'out=%s\nscene=%s\nname=%s\nblueprint=%s\nartifacts=%s\nhold=%s\n' \
  "$OUT/gui-result.txt" "$SCENE_REL" "$TARGET_NAME" "$TARGET_BLUEPRINT_PREFIX" "$OUT/artifact" "$GUI_HOLD" > "$REQUEST"

mkdir -p "$(dirname "$EDITOR_LINK")"
[ -e "$EDITOR_LINK" ] || ln -sfn /opt/unity "$EDITOR_LINK"
watch() {
  local t0=$SECONDS
  while sleep 60; do
    echo "  +$((SECONDS - t0))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) result-lines=$(wc -l < "$OUT/gui-result.txt" 2>/dev/null || echo 0)" >> "$PROGRESS"
  done
}
watch & wp=$!
trap 'kill "$wp" 2>/dev/null' EXIT

t=$SECONDS
# 打ち切りは自前で数える（ログイン要求のときは Editor を閉じずに残すため、timeout で包まない）。
unity --non-interactive open "$PROJECT" --editor-path "$EDITOR_BIN" \
  --build-target StandaloneWindows64 --wait --args "-logFile $OUT/gui-editor.log" \
  > "$OUT/gui.out" 2> "$OUT/gui.err" &
up=$!
while :; do
  if kill -0 "$up" 2>/dev/null; then alive=yes; else alive=no; fi
  state=$(gui_wait_state "$OUT/gui-result.txt" "$alive")
  [ "$state" = running ] || break
  if [ $((SECONDS - t)) -ge "$GUI_TIMEOUT" ]; then state=timeout; say "gui: timeout after ${GUI_TIMEOUT}s"; break; fi
  sleep 10
done
rc=none
if [ "$state" = exited ]; then wait "$up"; rc=$?; fi
if [ "$state" = login-hold ]; then
  disown "$up" 2>/dev/null || true
  say "gui: login required; editor left open for owner (not closed). Owner が noVNC の VRChat SDK パネルでログインする"
elif pgrep -f "Editor/Unity .*$(basename "$PROJECT")" >/dev/null 2>&1; then
  unity --non-interactive close "$PROJECT" --force --timeout "$CLOSE_TIMEOUT" >/dev/null 2>&1 || true
  say "gui: editor was still running; closed"
fi
say "gui: rc=$rc $((SECONDS - t))s"
probe_lines "$OUT/gui-result.txt" gui
say "  artifact-dir: $(cd "$OUT/artifact" 2>/dev/null && find . -maxdepth 1 -type f -printf '%P %s bytes; ' | cut -c1-200)"
res=$(judge_result "$OUT/gui-result.txt" "$OUT/artifact")
if [ "$res" != ok ]; then
  grep -E 'error|Error|Exception|[Ll]og ?in|[Ss]ign ?in|Validation|Build' "$OUT/gui-editor.log" 2>/dev/null | grep -v BoxpAvatarBuild \
    | redact 12 | sed 's/^/  gui-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
fi
case "$res" in
  ok) finish "ok (Windows 向けビルド成功・未ログイン・成果物は PVC 内 .ops/avatar-build/$ID/artifact)";;
  "login required") finish "login required (SDK がビルドにログインを求めた。回避しない。Editor は閉じずに SDK パネルを開いたまま残した。Owner が noVNC で VRChat SDK にログインする操作が要る)";;
  *) finish "$res";;
esac
