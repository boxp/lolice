#!/bin/bash
# BOXP-865 段階 1.5: 決まった操作だけを動かす口（イメージの vrchat-unity-ops から呼ばれる）。
#
# request-id（この ConfigMap の値）が "none" 以外で、まだ結果が無いときだけ、次を 1 回行う。
#   1. Unity のライセンス（Owner が Unity Hub でサインインして取得）が HOME にあるまで待つ
#   2. /work/smoke-avatar に空プロジェクトを作り、VRChat SDK 3.10.1（公式配布 zip、sha256 固定）を入れる
#   3. Windows 向けで import とコンパイルを済ませる（batchmode）
#   4. 画面付き（Xvfb）で SDK パネルを開き、公開サンプル Robot Avatar を Build する（アップロードはしない）
# 結果は /work/.ops/smoke/<request-id>/ に残し、要約だけを標準出力（Pod のログ）へ出す。
# 試験をやり直すときは git で request-id を変える（ConfigMap の hash が変わり Pod が作り直される）。
set -uo pipefail

OPS_DIR=/etc/vrchat-unity/ops
REQUEST_ID="$(tr -d '[:space:]' < "$OPS_DIR/request-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
PROJECT="$WORK/smoke-avatar"
OUT="$WORK/.ops/smoke/$REQUEST_ID"
UNITY="${UNITY_EDITOR:-/opt/unity/Editor/Unity}"
SDK_VERSION=3.10.1
BASE_SHA256=6a7d690a7acd1806bf6b781849fac635e221e67dc5f58dc047f6dee8865bd826
AVATARS_SHA256=073ed849da55b4f70142a8d1701e4b67197e92ecde283256daa6c997a875bc51
LIC_DIR="$HOME/.local/share/unity3d/Unity"

log() { echo "vrchat-unity-ops[$REQUEST_ID]: $*"; }

if [ -z "$REQUEST_ID" ] || [ "$REQUEST_ID" = "none" ]; then
  log "no request"
  exit 0
fi
if ! printf '%s' "$REQUEST_ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then
  log "invalid request-id"
  exit 1
fi
if [ -f "$OUT/result.json" ]; then
  log "already done: $(cat "$OUT/result.json")"
  exit 0
fi
mkdir -p "$OUT"

log "work mount: $(findmnt -no OPTIONS --target "$WORK" 2>/dev/null || echo unknown)"

# 1. ライセンス待ち（Owner の Unity Hub サインインが要る）。
announced=0
until ls "$LIC_DIR"/licenses/*.xml >/dev/null 2>&1 || [ -f "$LIC_DIR/Unity_lic.ulf" ]; do
  if [ "$announced" = 0 ]; then
    log "waiting for a Unity license (Owner signs in to Unity Hub via noVNC)"
    announced=1
  fi
  sleep 60
done
log "license found"

phase_start=$SECONDS
fail() {
  log "FAILED: $1"
  [ -f "$OUT/result.json" ] || printf '{"ok":false,"message":"%s","phase":"%s"}\n' "$1" "$2" > "$OUT/result.json"
  for f in "$OUT"/*.log; do
    [ -f "$f" ] || continue
    log "--- errors in $(basename "$f") ---"
    grep -E 'error CS|Exception|Error:|\[boxp-smoke\]|Failed to load' "$f" | head -n 40
    log "--- tail of $(basename "$f") ---"
    tail -n 40 "$f"
  done
  exit 1
}

# 2. 空プロジェクトと SDK。
if [ ! -f "$PROJECT/ProjectSettings/ProjectVersion.txt" ]; then
  log "creating project"
  "$UNITY" -batchmode -nographics -quit -createProject "$PROJECT" -logFile "$OUT/01-create.log" \
    || fail "createProject exited $?" create
fi
fetch_pkg() {
  local name=$1 sha=$2 dest="$PROJECT/Packages/$1"
  if [ -f "$dest/package.json" ] && grep -q "\"version\": \"$SDK_VERSION\"" "$dest/package.json"; then
    return 0
  fi
  local zip="$OUT/$name.zip"
  curl -fsSL -o "$zip" "https://github.com/vrchat/packages/releases/download/$SDK_VERSION/$name-$SDK_VERSION.zip" || return 1
  echo "$sha  $zip" | sha256sum -c --quiet - || return 1
  rm -rf "$dest" && mkdir -p "$dest" && unzip -q "$zip" -d "$dest" && rm -f "$zip"
}
fetch_pkg com.vrchat.base "$BASE_SHA256" || fail "fetch com.vrchat.base" sdk
fetch_pkg com.vrchat.avatars "$AVATARS_SHA256" || fail "fetch com.vrchat.avatars" sdk
mkdir -p "$PROJECT/Assets/Editor/BoxpSmoke"
cp "$OPS_DIR/SmokeBuild.cs" "$PROJECT/Assets/Editor/BoxpSmoke/SmokeBuild.cs"
log "project ready ($((SECONDS - phase_start))s)"

# 3. import とコンパイル（Windows 向け）。SDK の初回処理による domain reload をここで済ませる。
phase_start=$SECONDS
timeout 3600 "$UNITY" -batchmode -quit -buildTarget Win64 -projectPath "$PROJECT" -logFile "$OUT/02-import.log"
rc=$?
grep -c 'error CS' "$OUT/02-import.log" | xargs -I{} echo "vrchat-unity-ops[$REQUEST_ID]: compile errors={}"
[ "$rc" = 0 ] || fail "import exited $rc" import
log "import done ($((SECONDS - phase_start))s)"

# 4. 画面付きで SDK パネルを開いて Build（アップロードはしない）。
phase_start=$SECONDS
BOXP_SMOKE_RESULT="$OUT/result.json" BOXP_SMOKE_TIMEOUT_SEC=3000 \
  timeout 3600 "$UNITY" -buildTarget Win64 -projectPath "$PROJECT" \
    -executeMethod Boxp.VrchatUnity.SmokeBuild.Run -logFile "$OUT/03-build.log"
rc=$?
log "build phase exited $rc ($((SECONDS - phase_start))s)"
if grep -qiE 'vrc_shader_compiler|ShaderCompilerPlugin' "$OUT/03-build.log"; then
  log "shader compiler plugin lines:"
  grep -iE 'vrc_shader_compiler|ShaderCompilerPlugin' "$OUT/03-build.log" | head -n 5
fi
peak="$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown)"
log "container memory.peak bytes: $peak"
du -sh "$PROJECT/Library" 2>/dev/null | sed "s/^/vrchat-unity-ops[$REQUEST_ID]: Library size /"
if [ ! -f "$OUT/result.json" ]; then
  fail "no result written (exit $rc)" build
fi
log "result: $(cat "$OUT/result.json")"
grep -q '"ok":true' "$OUT/result.json" || fail "build reported failure" build
log "smoke build succeeded"
