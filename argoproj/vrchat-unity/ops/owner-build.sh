#!/bin/bash
# BOXP-865 TD-08（CD-09）: Owner が noVNC の端末で公式 Unity CLI で作った空プロジェクト
# （/work/cli-owner-test.smt83d/EmptyProject）を、公式 Unity CLI（unity-cli 1.1.0、イメージに固定）だけで
# Windows 向けにビルドする。
#
# - 本体コンテナ `unity` の supervisord の [program:ops]（イメージの vrchat-unity-ops）が、ConfigMap の
#   run.sh（ops/run.sh。BOXP-884 から owner-build.sh と sdk-probe.sh を順に呼ぶ）経由で Pod の起動ごとに 1 回呼ぶ。ops/owner-build-id が none 以外で、その id の結果が
#   まだ無いときだけビルドする。
# - init container ではなく本体コンテナで動かす理由: init container では CLI が新しい D-Bus を自動で起動し、
#   その gnome-keyring の解錠ダイアログ（gcr-prompter）を待って 30 分止まった（cli-win64-20261201-3）。本体
#   コンテナはイメージの entrypoint が起動時に keyring を開いた session bus の中で動き、Owner が同じ環境の
#   端末で CLI の projects create を解錠ダイアログ無しで通している。ここでは鍵束の解錠・認証の操作は一切しない。
#   解錠やサインインを求められたら（打ち切りで）止まり、その結果を書いて終わる。
# - Editor は CLI が batch mode で起動する（Unity 規約 2026-11-16 版 §26(ii)、チケットの CD-04）。Editor を
#   直接起動する旧 request-id 経路は使わない。CLI へのサインイン・規約同意・ライセンス取得はしない。
# - 成果物とログは /work/.ops/owner-build/<id>/ に置く。Owner のプロジェクトは CLI のビルドが Library 等を
#   更新する以外は変えない。購入素材・ほかのプロジェクトには触れない。
# - 進み具合は画面（閲覧専用 noVNC で見える xterm）に出し、要約は summary.txt に書く。次に Pod が起動したとき
#   init container `cli-build` が要約を termination message に出す（runner は pods/log を読めないため）。
set -uo pipefail

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/owner-build-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="${OWNER_BUILD_PROJECT:-$WORK/cli-owner-test.smt83d/EmptyProject}"
EDITOR_VERSION=2022.3.22f1
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
START_DELAY="${OWNER_BUILD_START_DELAY:-90}"

if [ -z "$ID" ] || [ "$ID" = "none" ]; then
  echo "owner-build: no request"
  exit 0
fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then
  echo "owner-build: invalid id"
  exit 0
fi

OUT="$WORK/.ops/owner-build/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then
  echo "owner-build[$ID]: already done (not rerun)"
  exit 0
fi
# 同じ id の試行が始まっていたのに結果が無い = ビルド中に Pod が作り直された・止められた。原因を確かめずに
# 同じ試行を繰り返さない（CD-09）ため、中断として結果を書き、再実行しない。もう一度試すときは id を変える。
if [ -d "$OUT" ]; then
  echo "result: interrupted (Pod restarted or stopped before the build finished; not rerun, change owner-build-id to retry) $(date -u +%FT%TZ)" >> "$SUMMARY"
  echo "owner-build[$ID]: previous attempt interrupted; recorded, not rerun"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"
: > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }

# 画面に進み具合を出す（閲覧専用 noVNC で runner が確かめる）。xterm が無ければ出さない。
if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 160x45+40+40 -title "owner-build $ID" -e tail -n 200 -F "$PROGRESS" >/dev/null 2>&1 &
fi

# CLI のログ置き場の検査（親まで他者書き込み不可）を通す本人専用の TMPDIR（cli-build.sh と同じ理由）。
export TMPDIR
TMPDIR="$(mktemp -d /var/tmp/owner-build.XXXXXX)" || { say "result: cannot create private TMPDIR"; exit 0; }

finish() {
  say "result: $1"
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown) (Hub 等を含む本体コンテナ全体) sampled-max=${MEM_MAX:-unknown}"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  exit 0
}
json_errors() {
  jq -r '"success=\(.success) " + ([.errors[]? | "\(.code): \(.message)"] | join(" | "))' "$1" 2>/dev/null \
    | head -c 600 || echo "unparsable json"
}
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
editor_log_points() {
  grep -hE 'No valid Unity Editor license|License is not active|Successfully resolved entitlements|Licensing::Module\] Error|error CS|Build Finished|Build succeeded|Build completed|Build Failed|Exiting batchmode|Aborting batchmode|Scripts have compiler errors|Switching to StandaloneWindows64|Build target .* is not supported' "$@" 2>/dev/null \
    | cut -c1-200 | sort | uniq -c | sort -rn | head -n 12
}

say "owner-build[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ)"
sleep "$START_DELAY"
say "owner-build[$ID]: start $(date -u +%FT%TZ) unity-cli=$(unity --version 2>/dev/null | head -n1) editor=$EDITOR_VERSION project=${PROJECT#"$WORK"/}"

if [ ! -f "$PROJECT/ProjectSettings/ProjectVersion.txt" ]; then
  finish "no project at ${PROJECT#"$WORK"/} (Owner の作成済みプロジェクトが見つからない)"
fi
say "project version: $(head -n1 "$PROJECT/ProjectSettings/ProjectVersion.txt" | cut -c1-80)"
lic=$(ls "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf 2>/dev/null | head -n1)
[ -n "$lic" ] || { say "license: none"; finish "no Unity license in HOME (Owner の Hub サインインが要る)"; }
say "license: ${lic#"$HOME"/} $(stat -c '%s' "$lic") bytes"
say "session bus: $([ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ] && echo present || echo missing)"

# ビルドに入れるシーン。CLI の build（2022.3 では従来のデスクトップ用ビルド）は EditorBuildSettings の
# シーンを使い、そこが空だと batch mode の無題シーン（パス ''）をビルドしようとして
# "'' is an incorrect path for a scene file" で失敗する（owner-win64-20261201-1）。
# 有効なシーンが 1 つも無いときだけ、プロジェクトの Assets にあるシーンを登録する（元のファイルは $OUT に控える）。
EBS="$PROJECT/ProjectSettings/EditorBuildSettings.asset"
scene_files() { (cd "$PROJECT" && find Assets -type f -name '*.unity' 2>/dev/null | LC_ALL=C sort | head -n 20); }
registered_scenes() {
  # m_Scenes の中で enabled: 1 かつ path が空でない項目の数
  awk '/^  m_Scenes:/{s=1; next} s && /^  [^ -]/{s=0} s && /^  - enabled:/{e=($3==1)} s && /^    path: [^ ]/{if(e)n++} END{print n+0}' "$EBS" 2>/dev/null || echo 0
}
ensure_build_scenes() {
  local found n f guid tmp
  found="$(scene_files)"
  n=$(registered_scenes)
  say "scenes: registered-enabled=$n in-assets=$(printf '%s' "$found" | grep -c .) $(printf '%s' "$found" | head -n 3 | tr '\n' ' ')"
  [ "$n" -gt 0 ] && return 0
  [ -n "$found" ] || finish "no scene in project (ビルドするシーンが無い。同じ失敗になるのでビルドしない)"
  [ -f "$EBS" ] || printf '%%YAML 1.1\n%%TAG !u! tag:unity3d.com,2011:\n--- !u!1045 &1\nEditorBuildSettings:\n  m_ObjectHideFlags: 0\n  serializedVersion: 2\n  m_Scenes: []\n  m_configObjectGUIDs: []\n' > "$EBS"
  cp -p "$EBS" "$OUT/EditorBuildSettings.asset.orig"
  tmp="$OUT/scenes.yaml"
  : > "$tmp"
  while IFS= read -r f; do
    guid=$(awk '/^guid:/{print $2; exit}' "$PROJECT/$f.meta" 2>/dev/null)
    printf '  - enabled: 1\n    path: %s\n    guid: %s\n' "$f" "${guid:-00000000000000000000000000000000}" >> "$tmp"
  done <<< "$found"
  # m_Scenes の行（[] でも一覧でも）を、見つけたシーンの一覧に置き換える
  awk -v list="$tmp" '
    /^  m_Scenes:/ { print "  m_Scenes:"; while ((getline l < list) > 0) print l; skip=1; next }
    skip && /^  [^ -]/ { skip=0 }
    skip { next }
    { print }' "$OUT/EditorBuildSettings.asset.orig" > "$EBS"
  say "scenes: registered $(registered_scenes) scene(s) in EditorBuildSettings (元は EditorBuildSettings.asset.orig)"
}
ensure_build_scenes

# CLI は <版>/Editor/Unity の形のパスでないと Editor と認めないので、HOME の PVC 上のリンクで渡す。
mkdir -p "$(dirname "$EDITOR_LINK")"
ln -sfn /opt/unity "$EDITOR_LINK"

# 30 秒ごとに経過・メモリ・Editor ログの大きさ・解錠ダイアログの有無を画面と progress に出す。
watch() {
  local t0=$SECONDS m
  while sleep 30; do
    m=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0)
    echo "$m" >> "$OUT/mem-samples"
    echo "  +$((SECONDS - t0))s mem=$m editor-log=$(stat -c %s "$OUT/build-editor.log" 2>/dev/null || echo 0) prompter=$(pgrep -c gcr-prompter 2>/dev/null) unity-editor-procs=$(pgrep -fc '/opt/unity/Editor/Unity' 2>/dev/null)" >> "$PROGRESS"
  done
}
watch &
wp=$!

BUILD_DIR="$OUT/build-win64"
t=$SECONDS
timeout 2700 unity --non-interactive --verbose build "$PROJECT" --target StandaloneWindows64 \
  --output "$BUILD_DIR/EmptyProject.exe" --editor-path "$EDITOR_BIN" --log-file "$OUT/build-editor.log" \
  --no-tail --allow-dirty-build --timeout 2400 --json > "$OUT/build.json" 2> "$OUT/build.err"
rc=$?
kill "$wp" 2>/dev/null; wait "$wp" 2>/dev/null
MEM_MAX=$(sort -n "$OUT/mem-samples" 2>/dev/null | tail -n1)
say "build: rc=$rc $((SECONDS - t))s $(json_errors "$OUT/build.json")"
editor_log_points "$OUT/build-editor.log" | sed 's/^/  build-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"

if [ -f "$BUILD_DIR/EmptyProject.exe" ]; then
  say "artifact: EmptyProject.exe $(stat -c '%s' "$BUILD_DIR/EmptyProject.exe") bytes sha256:$(sha256sum < "$BUILD_DIR/EmptyProject.exe" | cut -c1-16) pe=$(head -c2 "$BUILD_DIR/EmptyProject.exe")"
  say "artifact: files=$(find "$BUILD_DIR" -type f | wc -l) total=$(du -sb "$BUILD_DIR" | cut -f1) bytes data-dir=$([ -d "$BUILD_DIR/EmptyProject_Data" ] && echo yes || echo no) UnityPlayer.dll=$([ -f "$BUILD_DIR/UnityPlayer.dll" ] && echo yes || echo no)"
  [ "$rc" = 0 ] && finish "ok" || finish "artifact present but build rc=$rc"
fi
redact 4 < "$OUT/build.err" | sed 's/^/  build-stderr: /' | tee -a "$SUMMARY" >> "$PROGRESS"
redact 8 < "$OUT/build-editor.log" | sed 's/^/  editor-tail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
finish "failed (no EmptyProject.exe)"
