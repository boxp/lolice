#!/bin/bash
# project-import.sh を仕様（vault Projects/vrchat-avatar-on-lolice/project-import-spec.md の「例」）どおりか確かめる。
set -u
S="${1:-$(cd "$(dirname "$0")" && pwd)/../../argoproj/vrchat-unity/ops/project-import.sh}"
fail=0
ok() { echo "ok   $1"; }
ng() { echo "FAIL $1"; [ -n "${2:-}" ] && printf '%s\n' "$2" | sed 's/^/     | /'; fail=1; }
t() { if eval "$2"; then ok "$1"; else ng "$1" "${3:-}"; fi; }

# ---- 判定関数（source して呼ぶ）----
# shellcheck disable=SC1090
. "$S"
SO=$(mktemp); echo x > "$SO"
GOOD_BATCH='mode: batch
compile-failed: False
type VRCSdkControlPanel: found
type VRC.Core.APIUser: found
logged-in: False
plugin Linux/x86_64/libvrc_shader_compiler_plugin.so: editor=True os=Linux cpu=x86_64 exists=True
prefab 1: opened=True descriptor=VRCAvatarDescriptor missing-scripts=0 name=a
prefab 2: opened=True descriptor=VRCAvatarDescriptor missing-scripts=0 name=b
done: 2026-12-01T00:00:00Z'
B=$(mktemp)
bf() { printf '%s\n' "$1" > "$B"; batch_failures "$B" "${2:-0}"; }
bfa() { bf "$GOOD_BATCH"$'\n'"$1"; }
t "batch: すべて合格" '[ -z "$(bf "$GOOD_BATCH")" ]' "$(bf "$GOOD_BATCH")"
t "batch: rc=1 は不合格" '[ -n "$(bf "$GOOD_BATCH" 1)" ]'
t "batch: done 行なしは不合格" '[ -n "$(bf "$(grep -v ^done <<<"$GOOD_BATCH")")" ]'
t "batch: compile-failed True は不合格" '[ -n "$(bf "$(sed s/compile-failed:\ False/compile-failed:\ True/ <<<"$GOOD_BATCH")")" ]'
t "batch: compile-failed 行なしは不合格" '[ -n "$(bf "$(grep -v ^compile-failed <<<"$GOOD_BATCH")")" ]'
t "batch: prefab opened=False は不合格" '[ -n "$(bf "$(sed "s/prefab 2: opened=True/prefab 2: opened=False/" <<<"$GOOD_BATCH")")" ]'
t "batch: prefab 行なしは不合格" '[ -n "$(bf "$(grep -v ^prefab <<<"$GOOD_BATCH")")" ]'
t "batch: SDK 型 MISSING は不合格" '[ -n "$(bfa "type VRC.Core.PipelineManager: MISSING")" ]'
t "batch: logged-in True は不合格" '[ -n "$(bfa "logged-in: True")" ]'
t "batch: 例外行は不合格" '[ -n "$(bfa "exception: System.Exception: x")" ]'
t "batch: プラグイン無効は不合格" '[ -n "$(bf "$(sed s/editor=True/editor=False/ <<<"$GOOD_BATCH")")" ]'

GOOD_GUI='mode: gui
logged-in: False
gui-avatar: placed name=Avatar (未保存のシーン)
panel-window: open title=VRChat SDK size=500x700
logged-in: False
done: 2026-12-01T00:00:00Z'
gf() { printf '%s\n' "$1" > "$B"; gui_failures "$B"; }
gfa() { gf "$GOOD_GUI"$'\n'"$1"; }
t "gui: 合格" '[ -z "$(gf "$GOOD_GUI")" ]' "$(gf "$GOOD_GUI")"
t "gui: パネル未表示は不合格" '[ -n "$(gf "$(sed "s/^panel-window: open.*/panel-window: not open after 180s/" <<<"$GOOD_GUI")")" ]'
t "gui: 代表 prefab 未配置（not placed）は不合格" 'grep -q "representative prefab not placed" <<<"$(gf "$(sed "s/^gui-avatar: .*/gui-avatar: not placed/" <<<"$GOOD_GUI")")"'
t "gui: gui-avatar 行なしは不合格" '[ -n "$(gf "$(grep -v ^gui-avatar <<<"$GOOD_GUI")")" ]'
t "gui: logged-in True は不合格" '[ -n "$(gfa "logged-in: True")" ]'
t "gui: build 行があれば不合格（段階 3 はしない）" '[ -n "$(gfa "build: ok")" ]'

t "pre: すべて満たす" '[ -z "$(pre_failures 17542 yes "m_EditorVersion: 2022.3.22f1" rw,relatime "$SO" 6)" ]'
t "pre: home 空き 1500M は CD-01 で不可" 'pre_failures 1500 yes "m_EditorVersion: 2022.3.22f1" rw "$SO" 6 | grep -q "home avail 1500M < 2048M (CD-01)"'
t "pre: ライセンス無し" '[ -n "$(pre_failures 17542 no "m_EditorVersion: 2022.3.22f1" rw "$SO" 6)" ]'
t "pre: 版違い" 'pre_failures 17542 yes "m_EditorVersion: 6000.6.11f1" rw "$SO" 6 | grep -q "editor version"'
t "pre: noexec" '[ -n "$(pre_failures 17542 yes "m_EditorVersion: 2022.3.22f1" rw,noexec "$SO" 6)" ]'
t "pre: .so 無し" '[ -n "$(pre_failures 17542 yes "m_EditorVersion: 2022.3.22f1" rw /nonexistent 6)" ]'
t "pre: 代表 prefab 0 個" 'pre_failures 17542 yes "m_EditorVersion: 2022.3.22f1" rw "$SO" 0 | grep -q "no representative prefab"'

# ---- 空き容量（df -B1 のバイトを MiB で切り捨て）----
t "avail: 2047.5 MiB は 2047（切り上げない）" '[ "$(avail_mb_of_bytes 2147483136)" = 2047 ]' "$(avail_mb_of_bytes 2147483136)"
t "avail: 2048 MiB ちょうどは 2048" '[ "$(avail_mb_of_bytes 2147483648)" = 2048 ]'
t "avail: 2047.5 MiB は CD-01 で不可" 'pre_failures "$(avail_mb_of_bytes 2147483136)" yes "m_EditorVersion: 2022.3.22f1" rw "$SO" 6 | grep -q "CD-01"'
t "avail: 読めなければ空で不可" '[ -z "$(avail_mb_of_bytes "")" ] && pre_failures "" yes "m_EditorVersion: 2022.3.22f1" rw "$SO" 6 | grep -q "CD-01"'

# ---- 取り込み前スナップショットの記録（runner が kubectl で確かめて書いた 1 行）----
SN=vrchat-unity-project-pre-import-20261201-1; SV=pvc-32886c16-e1b2-4db1-a6bb-1ded3ff96f23
GOOD_SNAP="name=$SN volume=$SV ready=true created=2026-12-01T18:00:00Z"
e() { date -u -d "$1" +%s; }
sf() { snapshot_failures "$1" "$(e "$2")"; }
t "snap: ready・開始前・trim 前は合格" '[ -z "$(sf "$GOOD_SNAP" 2026-12-01T18:10:00Z)" ]' "$(sf "$GOOD_SNAP" 2026-12-01T18:10:00Z)"
t "snap: none は不可" 'sf none 2026-12-01T18:10:00Z | grep -q "pre-import snapshot not confirmed"'
t "snap: 空は不可" 'sf "" 2026-12-01T18:10:00Z | grep -q "pre-import snapshot not confirmed"'
t "snap: ready=false は不可" 'sf "${GOOD_SNAP/ready=true/ready=false}" 2026-12-01T18:10:00Z | grep -q "snapshot not ready"'
t "snap: 名前違いは不可" '[ -n "$(sf "${GOOD_SNAP/$SN/other}" 2026-12-01T18:10:00Z)" ]'
t "snap: ボリューム違いは不可" '[ -n "$(sf "${GOOD_SNAP/$SV/pvc-x}" 2026-12-01T18:10:00Z)" ]'
t "snap: 取得が開始より後は不可" 'sf "$GOOD_SNAP" 2026-12-01T17:59:00Z | grep -q "snapshot not before import start"'
t "snap: 取得時刻が読めなければ不可" '[ -n "$(sf "${GOOD_SNAP/2026-12-01T18:00:00Z/x}" 2026-12-01T18:10:00Z)" ]'
t "snap: 次の trim（02:00 UTC）後の開始は不可" 'sf "$GOOD_SNAP" 2026-12-02T02:05:00Z | grep -q "trim"'
t "snap: 01:00Z 取得なら同日 02:00Z が期限（02:30Z は trim 後、01:30Z は残り不足）" 'sf "${GOOD_SNAP/2026-12-01T18:00:00Z/2026-12-02T01:00:00Z}" 2026-12-02T02:30:00Z | grep -q "import start after next filesystem-trim 2026-12-02T02:00:00Z" && sf "${GOOD_SNAP/2026-12-01T18:00:00Z/2026-12-02T01:00:00Z}" 2026-12-02T01:30:00Z | grep -q "not enough time before next filesystem-trim 2026-12-02T02:00:00Z"'
# 期限内に取り込みと失敗時復元が収まること（最悪 batch 7500 + gui 600+3000 + close 60 + 復元余裕 3600 = 14760s）
t "snap: 必要時間は 14760 秒" '[ "$(import_budget_s)" = 14760 ]' "$(import_budget_s)"
t "snap: trim の 5 分前の開始は不可（残り時間不足）" 'sf "$GOOD_SNAP" 2026-12-02T01:55:00Z | grep -q "not enough time before next filesystem-trim"'
t "snap: 開始 21:54:00Z（残り 14760s ちょうど）は不可" 'sf "$GOOD_SNAP" 2026-12-01T21:54:00Z | grep -q "not enough time"'
t "snap: 開始 21:53:59Z（残り 14761s）は合格" '[ -z "$(sf "$GOOD_SNAP" 2026-12-01T21:53:59Z)" ]' "$(sf "$GOOD_SNAP" 2026-12-01T21:53:59Z)"
t "snap: GUI_HOLD が数字でなければ不可" '(GUI_HOLD=abc; sf "$GOOD_SNAP" 2026-12-01T18:10:00Z | grep -q "not enough time")'

t "result: 合格・missing 0 は ok" '[ "$(result_of 0)" = "ok" ]'
t "result: missing 3 は ok-with-warnings" '[ "$(result_of 3)" = "ok-with-warnings (missing scripts 3)" ]'

M=$(mktemp -d)
cat > "$M/manifest.json" <<'J'
{"dependencies":{"com.coplaydev.unity-mcp":"https://github.com/CoplayDev/unity-mcp.git?path=/MCPForUnity#main","com.unity.ugui":"1.0.0","jp.pokemori.vrm-converter-for-vrchat":"41.1.0"},"scopedRegistries":[{"name":"OpenUPM","url":"https://package.openupm.com","scopes":["com.vrmc","jp.pokemori"]}]}
J
cat > "$M/packages-lock.json" <<'J'
{"dependencies":{"com.coplaydev.unity-mcp":{"version":"x","source":"git","hash":"6b1c"},"com.unity.ugui":{"version":"1.0.0"}}}
J
strip_mcp "$M" "$M/orig" >/dev/null 2>&1; r=$?
t "manifest: unity-mcp だけ消える" '[ $r = 0 ] && ! grep -q unity-mcp "$M/manifest.json" && [ "$(jq -r ".dependencies[\"com.unity.ugui\"]" "$M/manifest.json")" = 1.0.0 ] && [ "$(jq -r ".dependencies[\"jp.pokemori.vrm-converter-for-vrchat\"]" "$M/manifest.json")" = 41.1.0 ] && [ "$(jq -r ".scopedRegistries[0].url" "$M/manifest.json")" = https://package.openupm.com ] && ! grep -q unity-mcp "$M/packages-lock.json" && grep -q ugui "$M/packages-lock.json"' "$(cat "$M/manifest.json")"
t "manifest: 元が *.orig で残る" 'grep -q unity-mcp "$M/orig/manifest.json.orig" && grep -q unity-mcp "$M/orig/packages-lock.json.orig"'
echo '{"dependencies":{"com.unity.ugui":"1.0.0"}}' > "$M/manifest.json"
strip_mcp "$M" "$M/orig2" >/dev/null 2>&1; r=$?
t "manifest: unity-mcp が無ければ何もせず成功" '[ $r = 0 ] && [ "$(jq -c . "$M/manifest.json")" = "{\"dependencies\":{\"com.unity.ugui\":\"1.0.0\"}}" ]'

# ---- 通しの実行（unity は失敗するスタブ）----
setup() {
  T=$(mktemp -d); mkdir -p "$T/ops" "$T/work/projects/P/ProjectSettings" "$T/work/projects/P/Assets/A" "$T/home/.config/unity3d/Unity/licenses" "$T/bin"
  P="$T/work/projects/P"
  echo "m_EditorVersion: ${2:-2022.3.22f1}" > "$P/ProjectSettings/ProjectVersion.txt"
  mkdir -p "$P/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64"
  echo so > "$P/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so"
  printf 'x\n  blueprintId: avtr_1\n' > "$P/Assets/A/a.prefab"
  cp "$M/../$(basename "$M")/manifest.json" "$P/Packages/manifest.json" 2>/dev/null
  echo '{"dependencies":{"com.coplaydev.unity-mcp":"g","com.unity.ugui":"1.0.0"}}' > "$P/Packages/manifest.json"
  echo '{"dependencies":{"com.coplaydev.unity-mcp":{"version":"g"}}}' > "$P/Packages/packages-lock.json"
  echo lic > "$T/home/.config/unity3d/Unity/licenses/a.xml"
  printf '#!/bin/sh\nexit 1\n' > "$T/bin/unity"; chmod +x "$T/bin/unity"
  echo "${1:-import-1}" > "$T/ops/project-import-id"
  echo "${3:-$GOOD_SNAP}" > "$T/ops/project-import-snapshot"
  echo "// probe" > "$T/ops/BoxpImportProbe.cs"
}
run() { PATH="$T/bin:$PATH" VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home PROJECT_IMPORT_PROJECT=$P PROJECT_IMPORT_START_DELAY=0 PROJECT_IMPORT_HOME_AVAIL_MB=${AV:-17542} PROJECT_IMPORT_NOW=${NOW:-$(e 2026-12-01T18:10:00Z)} DISPLAY= bash "$S" >/dev/null 2>&1; SUM=$(cat "$T/work/.ops/project-import/$(cat "$T/ops/project-import-id")/summary.txt" 2>/dev/null); }

setup none; run
t "run: id none は何もしない" '[ ! -d "$T/work/.ops/project-import" ] && grep -q unity-mcp "$P/Packages/manifest.json"'; rm -rf "$T"
setup; AV=1500 run
t "run: home 1500M は precondition failed で manifest 不変" 'grep -q "^result: precondition failed" <<<"$SUM" && grep -q "CD-01" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json"' "$SUM"; rm -rf "$T"
setup import-1 2022.3.22f1 none; run
t "run: スナップショット記録 none は precondition failed で manifest 不変・確認用パッケージなし" 'grep -q "^result: precondition failed" <<<"$SUM" && grep -q "pre-import snapshot not confirmed" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json" && [ ! -e "$P/Packages/jp.boxp.ops-probe" ]' "$SUM"; rm -rf "$T"
setup; rm -f "$T/ops/project-import-snapshot"; run
t "run: スナップショット記録ファイル無しは precondition failed" 'grep -q "^result: precondition failed" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json"' "$SUM"; rm -rf "$T"
setup; NOW=$(e 2026-12-02T02:05:00Z) run
t "run: trim 後の開始は precondition failed" 'grep -q "^result: precondition failed" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json"' "$SUM"; rm -rf "$T"
setup; NOW=$(e 2026-12-02T00:30:00Z) run
t "run: trim まで 1.5h の開始は precondition failed で manifest 不変" 'grep -q "^result: precondition failed" <<<"$SUM" && grep -q "not enough time" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json"' "$SUM"; rm -rf "$T"
setup import-1 6000.6.11f1; run
t "run: 版違いは precondition failed" 'grep -q "^result: precondition failed" <<<"$SUM"' "$SUM"; rm -rf "$T"
setup; run
t "run: batch 失敗で gui せず、確認用パッケージを消し、unity-mcp は外れたまま" 'grep -q "^result: batch failed" <<<"$SUM" && ! grep -q "^gui: " <<<"$SUM" && [ ! -e "$P/Packages/jp.boxp.ops-probe" ] && ! grep -q unity-mcp "$P/Packages/manifest.json" && grep -q "^manifest: removed com.coplaydev.unity-mcp" <<<"$SUM" && grep -q "^prefabs: 1" <<<"$SUM" && grep -q "^total: " <<<"$SUM"' "$SUM"
run
t "run: 同じ id は再実行しない" '[ "$(grep -c "^result: " <<<"$SUM")" = 1 ]' "$SUM"; rm -rf "$T"
setup; mkdir -p "$T/work/.ops/project-import/import-1"; run
t "run: 出力だけ残っていれば interrupted" 'grep -q "^result: interrupted" <<<"$SUM" && grep -q unity-mcp "$P/Packages/manifest.json"' "$SUM"; rm -rf "$T"

rm -rf "$M" "$B" "$SO"
exit $fail
