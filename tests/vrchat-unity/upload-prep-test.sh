#!/bin/bash
# upload-prep.sh を仕様（vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md の「合否」「例」「手順」）どおりか確かめる。
# 案 B（BOXP-921）: 読み取りの確認をして必ず Editor を閉じる。引き渡し後に動く部分（パネル・guard・自動復元）は無い。
set -u
D="$(cd "$(dirname "$0")" && pwd)/../../argoproj/vrchat-unity/ops"
S="${1:-$D/upload-prep.sh}"
CS="$D/BoxpUploadPrep.cs"
fail=0
ok() { echo "ok   $1"; }
ng() { echo "FAIL $1"; [ -n "${2:-}" ] && printf '%s\n' "$2" | sed 's/^/     | /'; fail=1; }
t() { if eval "$2"; then ok "$1"; else ng "$1" "${3:-}"; fi; }

if [ ! -f "$S" ]; then ng "upload-prep.sh がある" "$S"; echo "some FAILED"; exit 1; fi
# shellcheck disable=SC1090
VRCHAT_UNITY_OPS_DIR="$D" . "$S"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
GOOD='mode: gui
logged-in: False
scene-opened: True path=Assets/Scenes/SampleScene.unity
target-matches: 1
target: active=True descriptor=VRCAvatarDescriptor pipeline=True blueprint-match=True missing-scripts=0 root=True
perf-overall: Poor
perf: PolyCount=Poor
platform-overrides: none
shader-plugin-preloaded: False
shader-plugin-self: dlopen=ok mapped=True
done: 2026-12-02T00:00:00Z'
F="$TMP/r.txt"
# j <結果> [plugin_log_state] [editor-closed] [scene-unchanged]
j() { printf '%s\n' "$1" > "$F"; judge_checks "$F" "${2-clean}" "${3-yes}" "${4-yes}"; }
ja() { j "$GOOD"$'\n'"$1"; }
sub() { j "$(sed "$1" <<<"$GOOD")"; }

# ---- 合否（仕様の表と例）----
t "必須行がそろい clean・閉じた・シーン同じなら checks ok" '[ "$(j "$GOOD")" = "checks ok" ]' "$(j "$GOOD")"
t "結果ファイルが無ければ no result file" '[ "$(judge_checks "$TMP/none.txt" clean yes yes)" = "failed: no result file" ]'
t "target-matches 2 は一意でない" 'sub "s/^target-matches: 1/target-matches: 2/" | grep -q "^failed: .*target not unique (2)"'
t "target-matches 行なしは target not unique (none)" 'j "$(grep -v ^target-matches <<<"$GOOD")" | grep -q "target not unique (none)"'
t "blueprint-match=False は不合格" 'sub "s/blueprint-match=True/blueprint-match=False/" | grep -q "target check failed"'
t "descriptor=none は不合格" 'sub "s/descriptor=VRCAvatarDescriptor/descriptor=none/" | grep -q "target check failed"'
t "pipeline=False は不合格" 'sub "s/pipeline=True/pipeline=False/" | grep -q "target check failed"'
t "VeryPoor でも checks ok（ランクは記録だけ）" '[ "$(sub "s/^perf-overall: Poor/perf-overall: VeryPoor/")" = "checks ok" ]'
t "perf-overall が評価名でなければ不合格" 'sub "s/^perf-overall: Poor/perf-overall: error type missing/" | grep -q "perf rank not recorded"'
t "scene-opened False は不合格" 'sub "s/^scene-opened: True.*/scene-opened: False/" | grep -q "scene not opened"'
t "例外行は不合格" 'ja "scene-exception: System.Exception: x" | grep -q "exception recorded"'
t "done 行なしは不合格" 'j "$(grep -v ^done <<<"$GOOD")" | grep -q "no done line"'
t "build 行が混ざれば不合格" 'ja "build: ok" | grep -q "build/upload line recorded"'
t "upload 行が混ざれば不合格" 'ja "upload-start: x" | grep -q "build/upload line recorded"'
t "logged-in True でも checks ok（記録だけ）" '[ "$(sub "s/^logged-in: False/logged-in: True/")" = "checks ok" ]'
t "logged-in 行なしでも checks ok" '[ "$(j "$(grep -v ^logged-in <<<"$GOOD")")" = "checks ok" ]'
# Per-Platform Override（BOXP-921 案 B: 有無を記録し、あれば止めて知らせる）
t "platform-overrides present は不合格" 'sub "s/^platform-overrides: none/platform-overrides: present count=1 StandaloneWindows64=other/" | grep -q "platform overrides present or unknown"'
t "platform-overrides unknown は不合格" 'sub "s/^platform-overrides: none/platform-overrides: unknown type missing/" | grep -q "platform overrides present or unknown"'
t "platform-overrides 行なしは不合格" 'j "$(grep -v ^platform-overrides <<<"$GOOD")" | grep -q "platform overrides present or unknown"'
t "platform-overrides none と present が両方なら不合格" 'ja "platform-overrides: present count=1 x=y" | grep -q "platform overrides present or unknown"'
# プラグイン
t "shader-plugin-self dlopen=failed は不合格" 'sub "s/^shader-plugin-self: .*/shader-plugin-self: dlopen=failed mapped=False err=x/" | grep -q "shader plugin self check failed"'
t "shader-plugin-self mapped=False は不合格" 'sub "s/mapped=True/mapped=False/" | grep -q "shader plugin self check failed"'
t "shader-plugin-self 行なしは不合格" 'j "$(grep -v ^shader-plugin-self <<<"$GOOD")" | grep -q "shader plugin self check failed"'
t "shader-plugin-preloaded False でも checks ok（記録だけ）" '[ "$(j "$GOOD")" = "checks ok" ]'
for st in load-errors log-missing "" bogus; do
  t "plugin_log_state '${st}' は不合格" 'j "$GOOD" "$st" | grep -q "^failed: .*shader plugin log"' "$(j "$GOOD" "$st")"
done
t "editor-closed no は不合格" 'j "$GOOD" clean no | grep -q "^failed: .*editor not closed"'
t "editor-closed 空は不合格" 'j "$GOOD" clean "" | grep -q "editor not closed"'
t "シーンが変わっていれば不合格（戻さない）" 'j "$GOOD" clean yes no | grep -q "^failed: .*scene changed (not restored)"'
# 必須の行を 1 つずつ抜くと、どれも不合格（列挙漏れを防ぐ）
while IFS= read -r line; do
  k="${line%%:*}"
  t "必須行 ${k} を抜くと不合格" '! [ "$(j "$(grep -vF -- "$line" <<<"$GOOD")")" = "checks ok" ]'
done <<<"$(grep -vE '^(mode|perf|logged-in|shader-plugin-preloaded):' <<<"$GOOD" | sort -u)"

# ---- プラグインのログ ----
L="$TMP/l.log"
t "plugin log: could not load library は失敗に数える" 'echo "Fallback handler could not load library /x/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so" > "$L"; [ "$(plugin_log_counts "$L")" = "1 1" ]' "$(plugin_log_counts "$L" 2>&1)"
t "plugin log: DllNotFoundException は失敗に数える" 'echo "DllNotFoundException: vrc_shader_compiler_plugin assembly:<unknown assembly>" > "$L"; [ "$(plugin_log_counts "$L")" = "1 1" ]'
t "plugin log: 失敗語なしの行は行数だけ" 'echo "Loaded vrc_shader_compiler plugin" > "$L"; [ "$(plugin_log_counts "$L")" = "1 0" ]'
t "plugin_log_state: 読めて失敗 0 は clean" '[ "$(plugin_log_state yes 0)" = clean ]'
t "plugin_log_state: 失敗 1 は load-errors" '[ "$(plugin_log_state yes 1)" = load-errors ]'
t "plugin_log_state: 読めなければ log-missing" '[ "$(plugin_log_state no 0)" = log-missing ] && [ "$(plugin_log_state "" 0)" = log-missing ]'
t "plugin_log_state: 失敗数が数でなければ load-errors 以外の合格にしない" '[ "$(plugin_log_state yes x)" != clean ]'

# ---- 今回の Editor だけ ----
PR="$TMP/proc"; mkdir -p "$PR/11" "$PR/12" "$PR/13" "$PR/14"
printf 'unity\0open\0--args\0-logFile /o/gui-editor.log\0' > "$PR/11/cmdline"
printf '/opt/unity/Editor/Unity\0-logFile\0/o/gui-editor.log\0' > "$PR/12/cmdline"
printf '/opt/unity/Editor/Unity\0-logFile\0/other/gui-editor.log\0' > "$PR/13/cmdline"
printf '/opt/unity/Editor/Unity\0-projectPath\0/work/projects/p\0-logFile\0/home/x/Editor.log\0' > "$PR/14/cmdline"
t "pids: 今回の -logFile を持つプロセスだけ" '[ "$(our_editor_pids /o/gui-editor.log "$PR" | sort | tr "\n" " ")" = "11 12 " ]' "$(our_editor_pids /o/gui-editor.log "$PR")"
t "pids: 同じプロジェクトを開いている Unity（本人の Editor）を見つける" '[ "$(project_editor_pids /work/projects/p "$PR" | tr "\n" " ")" = "14 " ] && [ -z "$(project_editor_pids /work/projects/q "$PR")" ]'
KL="$TMP/killed"; : > "$KL"
kill() { echo "$*" >> "$KL"; [ "$1" = -0 ] && return 1; return 0; }
out=$(stop_our_editor /o/gui-editor.log "$PR")
t "閉じるのは今回の -logFile のプロセスだけ（13・14 には送らない）" 'grep -qx -- "-TERM 11" "$KL" && grep -qx -- "-TERM 12" "$KL" && ! grep -qE " (13|14)\$" "$KL"' "$(cat "$KL")"
: > "$KL"; out=$(stop_our_editor /nothing/gui-editor.log "$PR")
t "今回の Editor が無ければ何も送らない" '[ ! -s "$KL" ]' "$out"
unset -f kill
t "editor_closed: 今回の Editor が残れば no、無ければ yes" '[ "$(editor_closed /o/gui-editor.log "$PR")" = no ] && [ "$(editor_closed /nothing/gui-editor.log "$PR")" = yes ]'

# ---- 手順 0: 途中で止まった回の片付け（戻さない）----
run_ops() { # $1=id → upload-prep.sh を一時ディレクトリで実行（START_DELAY 0、Editor は起動されない場面だけ）
  OPS="$TMP/ops"; mkdir -p "$OPS"; printf '%s\n' "$1" > "$OPS/upload-prep-id"
  VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$TMP/work/projects/p" \
    UPLOAD_PREP_START_DELAY=0 UPLOAD_PREP_PROC="$TMP/proc-empty" DISPLAY= timeout 20 bash "$S" 2>&1
}
mkdir -p "$TMP/proc-empty"
P="$TMP/work/projects/p"; SC="$P/Assets/Scenes/SampleScene.unity"; mkdir -p "$P/Assets/Scenes"; echo orig > "$SC"
t "none で残りが無ければ no request" 'run_ops none | grep -q "no request"'
O2="$TMP/work/.ops/upload-prep/prep-2"; mkdir -p "$O2"
printf 'scene: sha256=%s\n' "$(sha256sum < "$SC" | cut -c1-64)" > "$O2/scene-sha256"; : > "$O2/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"; echo x > "$P/Packages/jp.boxp.ops-probe.meta"
printf "%s\n" "$O2" > "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"
printf "out=%s\n" "$O2/gui-result.txt" > "$P/BoxpUploadPrep.request"
echo saved-by-owner > "$SC"
out=$(run_ops none)
t "interrupted を書き、その回の依頼ファイルと一時パッケージを消す" 'grep -q "^result: interrupted" "$O2/summary.txt" && [ ! -e "$P/BoxpUploadPrep.request" ] && [ ! -e "$P/Packages/jp.boxp.ops-probe" ] && grep -q "^stale-cleanup: request=removed probe-package=removed" "$O2/summary.txt"' "$out$(cat "$O2/summary.txt")"
t "interrupted でもシーンは戻さず changed を記録するだけ" '[ "$(cat "$SC")" = saved-by-owner ] && grep -q "^scene-after-interrupt: changed (not restored" "$O2/summary.txt"' "$(cat "$O2/summary.txt")"
out=$(run_ops none)
t "result がある回は二度と片付けない" '[ "$(grep -c "^result: " "$O2/summary.txt")" = 1 ]'
echo orig > "$SC"
O3="$TMP/work/.ops/upload-prep/prep-3"; mkdir -p "$O3"; printf 'result: checks ok\n' > "$O3/summary.txt"
out=$(run_ops none)
t "result がある回のシーンには触れない（自動復元なし）" '[ "$(cat "$SC")" = orig ] && ! grep -q "^scene-after-interrupt" "$O3/summary.txt"'
O4="$TMP/work/.ops/upload-prep/prep-4"; mkdir -p "$O4"; : > "$O4/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs"
printf "%s\n" "$O4" > "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"
printf "out=%s\n" "$TMP/work/.ops/upload-prep/someone-else/gui-result.txt" > "$P/BoxpUploadPrep.request"
out=$(run_ops none)
t "別の操作のファイルが混ざる一時パッケージ・別の回の依頼ファイルは残す" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs" ] && [ -f "$P/BoxpUploadPrep.request" ] && grep -q "^stale-cleanup: request=kept-other probe-package=kept-other" "$O4/summary.txt"' "$out$(cat "$O4/summary.txt")"
out=$(run_ops prep-7)
t "新しい準備: 既存の一時パッケージ・依頼ファイルがあれば precondition failed で触れない" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs" ] && [ -f "$P/BoxpUploadPrep.request" ] && grep -q "pre-fail: .*probe package or request already exists" "$TMP/work/.ops/upload-prep/prep-7/summary.txt" && grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-7/summary.txt"' "$out"
rm -rf "$P/Packages/jp.boxp.ops-probe" "$P/BoxpUploadPrep.request"
out=$(run_ops prep-7)
t "出力がある id はやり直さない" 'printf %s "$out" | grep -q "already done" && [ "$(grep -c "^result: " "$TMP/work/.ops/upload-prep/prep-7/summary.txt")" = 1 ]' "$out"
PP="$TMP/proc2"; mkdir -p "$PP/21"; printf '/opt/unity/Editor/Unity\0-projectpath\0%s\0' "$P" > "$PP/21/cmdline"
out=$(OPS="$TMP/ops"; printf '%s\n' prep-30 > "$OPS/upload-prep-id"; VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_START_DELAY=0 UPLOAD_PREP_PROC="$PP" DISPLAY= timeout 20 bash "$S" 2>&1)
t "新しい準備: 同じプロジェクトの Editor があれば precondition failed" 'grep -q "pre-fail: .*editor already open for this project" "$TMP/work/.ops/upload-prep/prep-30/summary.txt"' "$out"

# ---- 外したもの（BOXP-921 案 B）と呼ばないもの ----
t "sh: シーンを戻さない（scene-orig のコピーも取らない）" '! grep -nE "^[^#]*(scene-orig|scene_restore|post_check|(cp|mv)( -[a-zA-Z]+)* [^|]*\"\\\$(SCENE|2)\" *(\||&|;|$))" "$S"' "$(grep -nE "scene-orig|restore|SCENE" "$S")"
t "sh: Editor を残す・事後確認だけのモードが無い" '! grep -nE "^[^#]*(disown|ready for owner|POST_CHECK_ONLY|post-check-pending)" "$S"'
t "sh: プロジェクト単位の unity close を使わない" '! grep -nE "^[^#]*unity[^#]*close" "$S"'
t "sh: 一時パッケージは staging で組み立て mv で置く" 'grep -qE "^[^#]*mv [^|]*\"\\\$STAGE\" \"\\\$PROBE_PKG\"" "$S" && ! grep -nE "^[^#]*(mkdir -p|cat >) *\"\\\$PROBE_PKG" "$S"'
t "sh: 依頼ファイルは一時ファイルから mv で置き、log= を含む" 'grep -qE "^[^#]*mv [^|]*request.tmp\"? \"\\\$REQUEST\"" "$S" && grep -q "log=%s" "$S"'
t "sh: upload-guard を置かない" '! grep -n "upload-guard" "$S"'
t "sh: PVC 外へ送らない" '! grep -nE "^[^#]*\b(curl|wget|scp|rsync|nc|ssh)\b" "$S"'
t "sh: VRChat の Cookie・認証情報を読まない" '! grep -nE "^[^#]*(Cookie|authcookie|twoFactor|EditorPrefs)" "$S" | grep -v "grep -viE"'
t "cs がある" '[ -f "$CS" ]'
t "cs: SDK パネルを開かない（ExecuteMenuItem・ShowControlPanel なし）" '! grep -nE "ExecuteMenuItem|Show Control Panel|VRCSdkControlPanel|GetWindow" "$CS"'
t "cs: build guard・Builder 選択・見張りが無い" '! grep -nE "IVRCSDKPreprocessAvatarCallback|SelectAvatar|_selectedAvatar|EditorApplication\.update" "$CS"'
t "cs: Build/BuildAndUpload/Upload を呼ばない" '! grep -nE "BuildAndUpload|GetMethod\(\"Build|\.Upload[A-Za-z]*\(|TryGetBuilder" "$CS"'
t "cs: ログイン・同意を操作しない" '! grep -nE "Login\(|SignIn|CopyrightAgreement|APIUser\.Log|AuthTokenCookie|InitAccount" "$CS"'
t "cs: シーンを保存しない" '! grep -nE "SaveScene|SaveOpenScenes|SaveCurrentModifiedScenes|MarkSceneDirty|SaveAssets" "$CS"'
t "cs: 書き換えない（SetPlatformOverrides・ClearPlatformOverrides・名前・公開設定）" '! grep -nE "SetPlatformOverrides|ClearPlatformOverrides|releaseStatus|\.description *=[^=]|\.name *=[^=]|SetValue\(" "$CS"'
t "cs: Per-Platform Override を SDK 公開の GetPlatformOverrides で読む" 'grep -q "VRC.SDK3A.Editor.PerPlatformOverrides" "$CS" && grep -q "\"GetPlatformOverrides\"" "$CS" && grep -q "\"platform-overrides\"" "$CS"'
t "cs: プラグインを自プロセスで dlopen し maps を確かめる（関数は呼ばない）" 'grep -q "dlopen" "$CS" && grep -q "/proc/self/maps" "$CS" && grep -q "shader-plugin-self" "$CS" && ! grep -nE "dlsym" "$CS"'
t "cs: 自分の -logFile が依頼の log= と一致するときだけ動く" 'grep -q "GetCommandLineArgs" "$CS" && grep -q "\"-logFile\"" "$CS" && grep -qE "k == \"log\"" "$CS"'
t "cs: done を書いて必ず Exit する（Exit は 1 か所）" 'grep -q "\"done\"" "$CS" && [ "$(grep -c "EditorApplication.Exit(" "$CS")" = 1 ]'

[ "$fail" = 0 ] && echo "all ok" || { echo "some FAILED"; exit 1; }
