#!/bin/bash
# BOXP-884: 実プロジェクトを搬入する前に、VRChat SDK 固有の前提をログイン無しで確かめる（計画の段階 1.5 の未確認分）。
#
# - 本体コンテナ `unity` の supervisord [program:ops] が ConfigMap の run.sh 経由で Pod の起動ごとに 1 回呼ぶ。
#   ops/sdk-probe-id が none 以外で、その id の結果がまだ無いときだけ動く。
# - 確認用プロジェクトは /work/.ops/sdk-probe/<id>/SampleAvatarProject に作る。Owner が作った空プロジェクト
#   （Assets・Packages・ProjectSettings だけ。Library は写さない）を写し、VRChat 公式 VPM リポジトリの
#   公開 zip（com.vrchat.base / com.vrchat.avatars 3.10.1、com.vrchat.core.vpm-resolver 0.1.29。sha256 固定。
#   実プロジェクトに同梱されている版と同じ）と、確認用の Editor スクリプト BoxpSdkProbe.cs だけを足す。
#   購入素材・staging・既存のプロジェクトには触れない。SDK は改変しない。
# - Editor は公式 Unity CLI だけで起動する（Unity 規約 2026-11-16 版 §26(ii)。BOXP-865 CD-04 と同じ経路）。
#   1) unity run（batch mode）: コンパイル、SDK の型、シェーダーコンパイラプラグインの設定、公開サンプルの
#      アバター（SDK 同梱の Robot Avatar）のシーン
#   2) unity open（画面付き）: SDK パネルの表示、公開 API の TryGetBuilder と Build（ビルドだけ）
# - VRChat へのログイン・アップロード・著作権同意、Unity のサインイン・鍵束の解錠はしない。求められたら
#   打ち切りで止まり、その結果を書く。
# - 結果は /work/.ops/sdk-probe/<id>/summary.txt。次に Pod が起動したとき init container `cli-build` が
#   termination message に要約を出す。進み具合は画面の xterm（閲覧専用 noVNC）にも出す。
set -uo pipefail

# 判定（BOXP-884 review 対応）。結果ファイルの行だけで決め、足りない条件をすべて 1 行ずつ出す（空 = 合格）。
# batch: 終了コード 0、done 行あり、例外行なし、SDK の型がすべて found、サンプルのシーンが開け、
#        VRC_AvatarDescriptor を持つアクティブなサンプルアバターが 1 体以上。
batch_failures() { # $1=batch-result.txt $2=rc
  local f="$1" rc="$2"
  [ "$rc" = "0" ] || echo "exit code $rc"
  grep -q '^done: ' "$f" 2>/dev/null || echo "no done line"
  grep -qE '^(exception|tick-exception[^:]*|menu-exception): ' "$f" 2>/dev/null && echo "exception recorded"
  grep -qE '^type [^:]+: found$' "$f" 2>/dev/null || echo "no SDK type found"
  grep -qE '^type [^:]+: MISSING' "$f" 2>/dev/null && echo "SDK type missing"
  grep -qE '^sample-scene: opened=True ' "$f" 2>/dev/null || echo "sample scene not opened"
  grep -qE '^sample-avatar [^:]+: descriptor=.* active=True$' "$f" 2>/dev/null || echo "no active sample avatar"
  grep -qE '^plugin Linux/x86_64/[^:]*\.so: editor=True .*exists=True$' "$f" 2>/dev/null || echo "linux shader compiler plugin not enabled for editor or missing"
  login_failures "$f"
}
# 未ログインの検証であること: logged-in 行が 1 行以上あり、すべて False（True・unknown・error は不可）。
login_failures() { # $1=result file
  local f="$1"
  grep -qE '^logged-in: ' "$f" 2>/dev/null || { echo "logged-in not recorded"; return; }
  grep -E '^logged-in: ' "$f" | grep -qvE '^logged-in: False$' && echo "not a no-login run (logged-in: $(grep -E '^logged-in: ' "$f" | grep -vE '^logged-in: False$' | head -n1 | cut -c12-60))"
}
# 前提（batch の前）: /work（PVC）が noexec でない、Linux 用シェーダーコンパイラプラグインの .so がある。
pre_failures() { # $1=mount options of the project path $2=.so path
  local opts="$1" so="$2"
  [ -n "$opts" ] || echo "mount options unknown"
  case ",$opts," in *,noexec,*) echo "project mount is noexec (shader compiler plugin cannot load)";; esac
  [ -s "$so" ] || echo "shader compiler plugin .so missing"
}
# gui: done 行あり、例外行なし、パネルの窓が開いた。
gui_panel_failures() { # $1=gui-result.txt
  local f="$1"
  grep -q '^done: ' "$f" 2>/dev/null || echo "no done line"
  grep -qE '^(exception|tick-exception[^:]*|menu-exception): ' "$f" 2>/dev/null && echo "exception recorded"
  grep -qE '^panel-window: open ' "$f" 2>/dev/null || echo "panel window not open"
  login_failures "$f"
}
# build: TryGetBuilder が True、build: ok、Editor が成果物（.vrca）の実在を確かめ、PVC 上の artifact/ に
#        空でない .vrca が写っている。
build_failures() { # $1=gui-result.txt $2=artifact dir
  local f="$1" a="$2"
  grep -qE '^try-get-builder: True$' "$f" 2>/dev/null || echo "TryGetBuilder not true"
  grep -qE '^build: ok$' "$f" 2>/dev/null || echo "build not ok ($(grep -m1 '^build: ' "$f" 2>/dev/null | cut -c8-80))"
  grep -qE '^build-artifact: [^ ]+ [1-9][0-9]* bytes$' "$f" 2>/dev/null || echo "editor did not confirm artifact"
  grep -qE '^build-artifact-copied: yes$' "$f" 2>/dev/null || echo "artifact not copied"
  [ -n "$(find "$a" -maxdepth 1 -type f -name '*.vrca' -size +0 2>/dev/null | head -n1)" ] || echo "no non-empty .vrca in artifact/"
}
# 判定関数だけを読み込む（テスト用）。
if [ "${BASH_SOURCE[0]}" != "$0" ]; then return 0; fi

OPS_DIR="${VRCHAT_UNITY_OPS_DIR:-/etc/vrchat-unity/ops}"
ID="$(tr -d '[:space:]' < "$OPS_DIR/sdk-probe-id" 2>/dev/null || echo none)"
WORK="${VRCHAT_UNITY_WORK:-/work}"
BASE_PROJECT="${SDK_PROBE_BASE_PROJECT:-$WORK/cli-owner-test.smt83d/EmptyProject}"
EDITOR_VERSION=2022.3.22f1
EDITOR_LINK="$HOME/.vrchat-unity/editors/$EDITOR_VERSION"
EDITOR_BIN="$EDITOR_LINK/Editor/Unity"
START_DELAY="${SDK_PROBE_START_DELAY:-90}"
GUI_HOLD="${SDK_PROBE_GUI_HOLD:-900}"

# 公式 VPM リポジトリ（https://packages.vrchat.com/official → vrchat.github.io/packages）の zip と、その index に
# 載っている zipSHA256。BOXP-884 で staging の同梱版と中身が一致することを確かめた版。
PKGS=(
  "com.vrchat.base|https://github.com/vrchat/packages/releases/download/3.10.1/com.vrchat.base-3.10.1.zip|6a7d690a7acd1806bf6b781849fac635e221e67dc5f58dc047f6dee8865bd826"
  "com.vrchat.avatars|https://github.com/vrchat/packages/releases/download/3.10.1/com.vrchat.avatars-3.10.1.zip|073ed849da55b4f70142a8d1701e4b67197e92ecde283256daa6c997a875bc51"
  "com.vrchat.core.vpm-resolver|https://github.com/vrchat/packages/releases/download/resolvers/com.vrchat.core.vpm-resolver-0.1.29.zip|81d3ab96bfa4f7a8efd6699f51400ae69a1dea56cddbe623d3e28500f075bcb9"
)

if [ -z "$ID" ] || [ "$ID" = "none" ]; then
  echo "sdk-probe: no request"
  exit 0
fi
if ! printf '%s' "$ID" | grep -Eq '^[A-Za-z0-9._-]{1,64}$'; then
  echo "sdk-probe: invalid id"
  exit 0
fi

OUT="$WORK/.ops/sdk-probe/$ID"
SUMMARY="$OUT/summary.txt"
PROGRESS="$OUT/progress.txt"
PROJECT="$OUT/SampleAvatarProject"
if [ -f "$SUMMARY" ] && grep -q '^result: ' "$SUMMARY"; then
  echo "sdk-probe[$ID]: already done (not rerun)"
  exit 0
fi
# 同じ id の試行が始まっていたのに結果が無い = 途中で Pod が作り直された。同じ試行を繰り返さない。
if [ -d "$OUT" ]; then
  echo "result: interrupted (Pod restarted or stopped before the probe finished; not rerun, change sdk-probe-id to retry) $(date -u +%FT%TZ)" >> "$SUMMARY"
  echo "sdk-probe[$ID]: previous attempt interrupted; recorded, not rerun"
  exit 0
fi
mkdir -p "$OUT"
: > "$SUMMARY"
: > "$PROGRESS"
say() { echo "$*" | tee -a "$SUMMARY" >> "$PROGRESS"; }

# 進み具合を画面の右下に出す（SDK パネルを隠さないように小さく）。
if [ -n "${DISPLAY:-}" ] && command -v xterm >/dev/null 2>&1; then
  xterm -geometry 110x22-10-10 -title "sdk-probe $ID" -e tail -n 200 -F "$PROGRESS" >/dev/null 2>&1 &
fi

export TMPDIR
TMPDIR="$(mktemp -d /var/tmp/sdk-probe.XXXXXX)" || { say "result: cannot create private TMPDIR"; exit 0; }

finish() {
  say "result: $1"
  say "memory: container peak bytes=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null || echo unknown) (Hub 等を含む本体コンテナ全体)"
  say "library: $(du -sb "$PROJECT/Library" 2>/dev/null | cut -f1 || echo 0) bytes"
  say "total: $((SECONDS))s end=$(date -u +%FT%TZ)"
  exit 0
}
redact() {
  grep -viE 'token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|entitlementgroup|machinebinding|authcookie|twofactor' \
    | sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g' \
    | cut -c1-"${2:-200}" | tail -n "$1"
}
log_points() {
  grep -hE 'error CS|Scripts have compiler errors|vrc_shader_compiler_plugin|[Ss]hader [Cc]ompiler [Pp]lugin|Failed to load|DllNotFoundException|noexec|Exiting batchmode|Aborting batchmode|No valid Unity Editor license|Successfully resolved entitlements|\[BoxpSdkProbe\]' "$@" 2>/dev/null \
    | cut -c1-200 | sort | uniq -c | sort -rn | head -n 30
}
probe_lines() { [ -f "$1" ] && sed "s/^/  $2: /" "$1" | cut -c1-240 | tee -a "$SUMMARY" >> "$PROGRESS"; }

say "sdk-probe[$ID]: queued $(date -u +%FT%TZ); start after ${START_DELAY}s (Hub の起動を待つ)"
sleep "$START_DELAY"
say "sdk-probe[$ID]: start $(date -u +%FT%TZ) unity-cli=$(unity --version 2>/dev/null | head -n1) editor=$EDITOR_VERSION"

lic=$(ls "$HOME"/.config/unity3d/Unity/licenses/*.xml "$HOME"/.local/share/unity3d/Unity/Unity_lic.ulf 2>/dev/null | head -n1)
[ -n "$lic" ] || finish "no Unity license in HOME (Owner の Hub サインインが要る)"
say "session bus: $([ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ] && echo present || echo missing)"

[ -f "$BASE_PROJECT/ProjectSettings/ProjectVersion.txt" ] || finish "no base project at ${BASE_PROJECT#"$WORK"/}"
mkdir -p "$PROJECT"
for d in Assets Packages ProjectSettings; do
  cp -a "$BASE_PROJECT/$d" "$PROJECT/" || finish "copy base project failed ($d)"
done
say "base: ${BASE_PROJECT#"$WORK"/} ($(head -n1 "$PROJECT/ProjectSettings/ProjectVersion.txt" | cut -c1-60))"

mkdir -p "$OUT/dl"
for p in "${PKGS[@]}"; do
  IFS='|' read -r name url sum <<< "$p"
  z="$OUT/dl/$name.zip"
  curl -fsSL --retry 3 --max-time 600 -A "vrchat-unity-sdk-probe/1.0" -o "$z" "$url" || finish "download failed: $name"
  got=$(sha256sum < "$z" | cut -d' ' -f1)
  [ "$got" = "$sum" ] || finish "sha256 mismatch: $name (got ${got:0:16})"
  rm -rf "${PROJECT:?}/Packages/$name"
  mkdir -p "$PROJECT/Packages/$name"
  unzip -q "$z" -d "$PROJECT/Packages/$name" || finish "unzip failed: $name"
  say "package: $name $(jq -r .version "$PROJECT/Packages/$name/package.json" 2>/dev/null) files=$(find "$PROJECT/Packages/$name" -type f | wc -l) sha256 ok"
done
cat > "$PROJECT/Packages/vpm-manifest.json" <<'EOF'
{
  "dependencies": {
    "com.vrchat.base": { "version": "3.10.1" },
    "com.vrchat.avatars": { "version": "3.10.1" },
    "com.vrchat.core.vpm-resolver": { "version": "0.1.29" }
  },
  "locked": {
    "com.vrchat.base": { "version": "3.10.1", "dependencies": {} },
    "com.vrchat.avatars": { "version": "3.10.1", "dependencies": { "com.vrchat.base": "3.10.1" } },
    "com.vrchat.core.vpm-resolver": { "version": "0.1.29", "dependencies": {} }
  }
}
EOF
mkdir -p "$PROJECT/Assets/Editor"
cp "$OPS_DIR/BoxpSdkProbe.cs" "$PROJECT/Assets/Editor/BoxpSdkProbe.cs" || finish "probe script missing"
so="$PROJECT/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so"
say "shader-plugin .so: $([ -f "$so" ] && echo "present $(stat -c '%s bytes mode %a' "$so")" || echo missing)"
# シェーダーコンパイラプラグインは PVC 上の .so を読むので、確認用プロジェクトの置き場所が noexec でないこと
# と .so の実在を合否に入れる（記録だけで先へ進まない）。
mnt_opts=$(findmnt -no OPTIONS --target "$PROJECT" 2>/dev/null | head -n1)
[ -n "$mnt_opts" ] || mnt_opts=$(awk -v w="$WORK" '$2==w{print $4}' /proc/mounts | tail -n1)
say "mount $(findmnt -no TARGET --target "$PROJECT" 2>/dev/null | head -n1): $(printf %s "$mnt_opts" | cut -c1-160)"
prf=$(pre_failures "$mnt_opts" "$so")
if [ -n "$prf" ]; then
  printf '%s\n' "$prf" | sed 's/^/  pre-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "precondition failed (noexec またはシェーダープラグイン欠落。Editor は起動しない)"
fi

mkdir -p "$(dirname "$EDITOR_LINK")"
ln -sfn /opt/unity "$EDITOR_LINK"

watch() {
  local t0=$SECONDS
  while sleep 30; do
    echo "  +$((SECONDS - t0))s mem=$(cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0) prompter=$(pgrep -c gcr-prompter 2>/dev/null) editors=$(pgrep -fc 'Editor/Unity ' 2>/dev/null)" >> "$PROGRESS"
  done
}
watch &
wp=$!
trap 'kill "$wp" 2>/dev/null' EXIT

# 1) batch mode: 初回 import とコンパイル、SDK の型、プラグイン、サンプルのシーン
t=$SECONDS
timeout 3600 unity --non-interactive run "$PROJECT" --editor-path "$EDITOR_BIN" \
  --log-file "$OUT/batch-editor.log" --no-tail --timeout 3300 -- \
  -buildTarget Win64 -executeMethod BoxpSdkProbe.Batch -boxpProbeOut "$OUT/batch-result.txt" \
  > "$OUT/batch.out" 2> "$OUT/batch.err"
rc=$?
say "batch: rc=$rc $((SECONDS - t))s"
probe_lines "$OUT/batch-result.txt" batch
log_points "$OUT/batch-editor.log" | sed 's/^/  batch-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"
bf=$(batch_failures "$OUT/batch-result.txt" "$rc")
if [ -n "$bf" ]; then
  printf '%s\n' "$bf" | sed 's/^/  batch-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  redact 4 < "$OUT/batch.err" | sed 's/^/  batch-stderr: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  grep -E 'error|Error|Exception' "$OUT/batch-editor.log" 2>/dev/null | redact 10 | sed 's/^/  batch-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "batch probe failed (初回 import・コンパイル・SDK の型・サンプルのどれかが通らない。画面付きの確認はしない)"
fi

# 2) 画面付き: SDK パネルと、公開 API でのビルド（ログイン無し）
printf 'out=%s\nartifacts=%s\nhold=%s\n' "$OUT/gui-result.txt" "$OUT/artifact" "$GUI_HOLD" > "$PROJECT/BoxpSdkProbeGui.request"
t=$SECONDS
timeout $((GUI_HOLD + 3000)) unity --non-interactive open "$PROJECT" --editor-path "$EDITOR_BIN" \
  --build-target StandaloneWindows64 --wait \
  --args "-logFile $OUT/gui-editor.log" \
  > "$OUT/gui.out" 2> "$OUT/gui.err"
rc=$?
# Editor は ~/.vrchat-unity/editors/<版>/Editor/Unity（/opt/unity へのリンク）で起動されるので、パスの末尾と id で探す。
if pgrep -f "Editor/Unity .*$ID" >/dev/null 2>&1; then
  unity --non-interactive close "$PROJECT" --force --timeout 60 >/dev/null 2>&1 || true
  say "gui: editor was still running; closed"
fi
say "gui: rc=$rc $((SECONDS - t))s"
probe_lines "$OUT/gui-result.txt" gui
log_points "$OUT/gui-editor.log" | grep -v BoxpSdkProbe | sed 's/^/  gui-log: /' | tee -a "$SUMMARY" >> "$PROGRESS"
if [ -d "$OUT/artifact" ]; then
  say "artifact: $(cd "$OUT/artifact" && find . -type f -printf '%P %s bytes\n' | head -n 3 | tr '\n' ' ')"
fi
pf=$(gui_panel_failures "$OUT/gui-result.txt")
if [ -n "$pf" ]; then
  printf '%s\n' "$pf" | sed 's/^/  gui-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  redact 4 < "$OUT/gui.err" | sed 's/^/  gui-stderr: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  grep -E 'error|Error|Exception' "$OUT/gui-editor.log" 2>/dev/null | redact 10 | sed 's/^/  gui-errors: /' | tee -a "$SUMMARY" >> "$PROGRESS"
  finish "failed (SDK パネルが開かない、または画面付きの確認が終わらない)"
fi
# パネルは開いた。ビルドはログイン無しで通る/通らないのどちらも記録する結果（計画の出口）。成果物が実在するときだけ ok。
xf=$(build_failures "$OUT/gui-result.txt" "$OUT/artifact")
if [ -z "$xf" ]; then
  finish "ok (panel + build without login, artifact verified)"
fi
printf '%s\n' "$xf" | sed 's/^/  build-fail: /' | tee -a "$SUMMARY" >> "$PROGRESS"
finish "panel-only (パネルは開いたが、ログイン無しのビルドで成果物を確かめられなかった)"
