#!/bin/bash
# upload-prep.sh を仕様（vault Projects/vrchat-avatar-on-lolice/upload-prep-spec.md の「合否」「例」「手順 2・11」）どおりか確かめる。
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
selected: True
shader-plugin-self: dlopen=ok mapped=True
build-guard: active prefix=avtr_6b1ce8f3
panel-window: open title=VRChat SDK size=500x700
selected-at-ready: True
logged-in: False
ready: editor left open for owner (no build, no upload)'
F="$TMP/r.txt"
j() { printf '%s\n' "$1" > "$F"; judge_prep "$F" "${2:-yes}" "${3-loaded}"; }
ja() { j "$GOOD"$'\n'"$1" "${2:-yes}"; }
sub() { j "$(sed "$1" <<<"$GOOD")"; }

# ---- 合否 ----
t "ready の行がそろい動作中なら ready for owner" '[ "$(j "$GOOD")" = "ready for owner" ]' "$(j "$GOOD")"
t "Editor 終了なら failed: editor not running" 'j "$GOOD" no | grep -q "^failed: .*editor not running"' "$(j "$GOOD" no)"
t "target-matches 2 は一意でない" 'sub "s/^target-matches: 1/target-matches: 2/" | grep -q "^failed: .*target not unique (2)"'
t "target-matches 行なしは不合格" 'j "$(grep -v ^target-matches <<<"$GOOD")" | grep -q "^failed: "'
t "blueprint-match=False は不合格" 'sub "s/blueprint-match=True/blueprint-match=False/" | grep -q "target check failed"'
t "descriptor=none は不合格" 'sub "s/descriptor=VRCAvatarDescriptor/descriptor=none/" | grep -q "target check failed"'
t "pipeline=False は不合格" 'sub "s/pipeline=True/pipeline=False/" | grep -q "target check failed"'
t "VeryPoor でも ready for owner" '[ "$(sub "s/^perf-overall: Poor/perf-overall: VeryPoor/")" = "ready for owner" ]'
t "Excellent も ready for owner" '[ "$(sub "s/^perf-overall: Poor/perf-overall: Excellent/")" = "ready for owner" ]'
t "perf-overall が評価名でなければ不合格" 'sub "s/^perf-overall: Poor/perf-overall: error System.MissingMethodException: x/" | grep -q "perf rank not recorded"'
t "perf-overall 行なしは不合格" 'j "$(grep -v ^perf-overall <<<"$GOOD")" | grep -q "perf rank not recorded"'
t "パネル未表示は不合格" 'sub "s/^panel-window: .*/panel-window: not open after 180s/" | grep -q "panel window not open"'
t "not-ready 行は不合格" 'ja "not-ready: target not confirmed" | grep -q "not-ready recorded"'
t "ready 行なしは不合格" 'j "$(grep -v ^ready <<<"$GOOD")" | grep -q "^failed: .*no ready line"'
t "build 行が混ざれば不合格" 'ja "build: ok" | grep -q "build/upload line recorded"'
t "upload 行が混ざれば不合格" 'ja "upload-start: x" | grep -q "build/upload line recorded"'
t "例外行は不合格" 'ja "tick-exception phase=0: System.Exception: x" | grep -q "exception recorded"'
t "シーンを開けなければ不合格" 'sub "s/^scene-opened: True.*/scene-opened: False/" | grep -q "scene not opened"'
t "logged-in True でも ready for owner" '[ "$(sub "s/^logged-in: False/logged-in: True/")" = "ready for owner" ]'
t "logged-in 行なしは不合格" 'j "$(grep -v ^logged-in <<<"$GOOD")" | grep -q "logged-in not recorded"'
t "プラグイン判定 load-errors は不合格" 'j "$GOOD" yes load-errors | grep -q "^failed: .*shader plugin not confirmed in this editor (load-errors)"'
# fail-closed: 肯定の証拠が欠ける・知らない値はすべて不合格（BOXP-920 r4）
for st in not-observed log-mentions-only "" bogus; do
  t "プラグイン判定 '${st}' は不合格" 'j "$GOOD" yes "$st" | grep -q "^failed: .*shader plugin not confirmed"' "$(j "$GOOD" yes "$st")"
done
t "プラグイン判定の引数省略は不合格" 'printf "%s\n" "$GOOD" > "$F"; judge_prep "$F" yes | grep -q "^failed: .*shader plugin not confirmed"'
t "selected: False は不合格" 'sub "s/^selected: True/selected: False/" | grep -q "target not selected"'
t "selected-at-ready: False は不合格" 'sub "s/^selected-at-ready: True/selected-at-ready: False/" | grep -q "target not selected"'
t "shader-plugin-self dlopen=failed は不合格" 'sub "s/^shader-plugin-self: .*/shader-plugin-self: dlopen=failed mapped=False err=x/" | grep -q "shader plugin self check failed"'
t "shader-plugin-self mapped=False は不合格" 'sub "s/mapped=True/mapped=False/" | grep -q "shader plugin self check failed"'
# ---- build guard と Editor の持ち主（BOXP-920 r5）----
t "build-guard 行なしは不合格" 'j "$(grep -v ^build-guard <<<"$GOOD")" | grep -q "^failed: .*build guard not active"'
t "build-guard: inactive は不合格" 'sub "s/^build-guard: .*/build-guard: inactive guard file unreadable/" | grep -q "build guard not active"'
t "build-guard の接頭辞が違えば不合格" 'sub "s/^build-guard: .*/build-guard: active prefix=avtr_00000000/" | grep -q "build guard not active"'
t "build-guard: active と blocked が両方なら不合格" 'ja "build-guard: blocked blueprint mismatch" | grep -q "build guard not active"'
# 必須の行を 1 つずつ抜くと、どれも不合格（列挙漏れを防ぐ）
while IFS= read -r line; do
  k="${line%%:*}"
  t "必須行 ${k} を抜くと不合格" '! [ "$(j "$(grep -vF -- "$line" <<<"$GOOD")")" = "ready for owner" ]'
done <<<"$(grep -vE '^(mode|perf):' <<<"$GOOD" | sort -u)"
t "結果ファイルが無ければ不合格" 'judge_prep "$TMP/none.txt" yes | grep -q "^failed: "'

# ---- 待ち ----
W="$TMP/w.txt"; printf '%s\n' "mode: gui" > "$W"
t "待ち: ready なし・動作中は running" '[ "$(prep_wait_state "$W" yes)" = running ]'
t "待ち: ready なし・終了は exited" '[ "$(prep_wait_state "$W" no)" = exited ]'
t "待ち: 結果ファイルなし・動作中は running" '[ "$(prep_wait_state "$TMP/none.txt" yes)" = running ]'
printf '%s\n' "ready: editor left open for owner (no build, no upload)" >> "$W"
t "待ち: ready あり・動作中は ready" '[ "$(prep_wait_state "$W" yes)" = ready ]'
t "待ち: ready あり・終了は exited" '[ "$(prep_wait_state "$W" no)" = exited ]'

# ---- シェーダーコンパイラプラグイン ----
PR="$TMP/proc"; mkdir -p "$PR/11" "$PR/12" "$PR/13"
printf 'unity\0open\0--args\0-logFile /o/gui-editor.log\0' > "$PR/11/cmdline"; echo "7f00 r-xp /x/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so" > "$PR/11/maps"
printf '/opt/unity/Editor/Unity\0-logFile\0/o/gui-editor.log\0' > "$PR/12/cmdline"; echo "7f00 r-xp /x/libvrc_shader_compiler_plugin.so" > "$PR/12/maps"
printf '/opt/unity/Editor/Unity\0-logFile\0/other/gui-editor.log\0' > "$PR/13/cmdline"; echo "7f00 r-xp /x/libvrc_shader_compiler_plugin.so" > "$PR/13/maps"
t "plugin: 今回の Editor（-logFile が今回のログ）だけ数え、別プロセスは数えない" '[ "$(editor_plugin_mapped /o/gui-editor.log "$PR")" = 2 ] && [ "$(editor_plugin_mapped /none/gui-editor.log "$PR")" = 0 ]' "$(editor_plugin_mapped /o/gui-editor.log "$PR")"
: > "$PR/12/maps"
t "plugin: maps に無ければ数えない" '[ "$(editor_plugin_mapped /o/gui-editor.log "$PR")" = 1 ]'
t "plugin: mapped=1 errors=0 は loaded" '[ "$(shader_plugin_state 1 0 0 yes)" = loaded ]'
t "plugin: mapped=0 lines=2 errors=0 は log-mentions-only（読み込み済みとは言わない）" '[ "$(shader_plugin_state 0 2 0 yes)" = log-mentions-only ]'
t "plugin: 今回ログが読めなければ log-missing（mapped=1 でも loaded にしない）" '[ "$(shader_plugin_state 1 0 0 no)" = log-missing ] && [ "$(shader_plugin_state 1 0 0)" = log-missing ] && [ "$(shader_plugin_state 1 2 1 no)" = log-missing ]'
printf '/opt/unity/Editor/Unity\0-projectPath\0/work/projects/p\0-logFile\0/home/x/Editor.log\0' > "$PR/14/cmdline" 2>/dev/null || { mkdir -p "$PR/14"; printf '/opt/unity/Editor/Unity\0-projectPath\0/work/projects/p\0-logFile\0/home/x/Editor.log\0' > "$PR/14/cmdline"; }
mkdir -p "$PR/15"; printf 'bash\0-c\0ls /work/projects/p\0' > "$PR/15/cmdline"
t "pids: 今回の -logFile を持つプロセスだけ（CLI と Editor）" '[ "$(our_editor_pids /o/gui-editor.log "$PR" | sort | tr "\n" " ")" = "11 12 " ]' "$(our_editor_pids /o/gui-editor.log "$PR")"
t "pids: 同じプロジェクトを開いている Unity（本人の Editor を含む）を見つける" '[ "$(project_editor_pids /work/projects/p "$PR" | tr "\n" " ")" = "14 " ] && [ -z "$(project_editor_pids /work/projects/q "$PR")" ]' "$(project_editor_pids /work/projects/p "$PR")"
KL="$TMP/killed"; : > "$KL"
kill() { echo "$*" >> "$KL"; [ "$1" = -0 ] && return 1; return 0; }
out=$(stop_our_editor /o/gui-editor.log "$PR")
t "閉じるのは今回の -logFile のプロセスだけ（本人の Editor 14 と別の回の 13 には送らない）" 'grep -qx -- "-TERM 11" "$KL" && grep -qx -- "-TERM 12" "$KL" && ! grep -qE " (13|14)\$" "$KL"' "$(cat "$KL")"
: > "$KL"; out=$(stop_our_editor /nothing/gui-editor.log "$PR")
t "今回の Editor が無ければ何も送らない" '[ ! -s "$KL" ] && printf %s "$out" | grep -q "no editor of this run"' "$out"
unset -f kill
t "sh: プロジェクト単位の unity close を使わない" '! grep -nE "^[^#]*unity[^#]*close" "$S"'
L="$TMP/l.log"
t "plugin log: could not load library は失敗に数える" 'echo "Fallback handler could not load library /x/Plugins/Linux/x86_64/libvrc_shader_compiler_plugin.so" > "$L"; [ "$(plugin_log_counts "$L")" = "1 1" ]' "$(plugin_log_counts "$L" 2>&1)"
t "plugin log: DllNotFoundException は失敗に数える" 'echo "DllNotFoundException: vrc_shader_compiler_plugin assembly:<unknown assembly> type:<unknown type> member:(null)" > "$L"; [ "$(plugin_log_counts "$L")" = "1 1" ]'
t "plugin log: 失敗語なしの行は行数だけ" 'echo "Loaded vrc_shader_compiler plugin" > "$L"; [ "$(plugin_log_counts "$L")" = "1 0" ]'
t "plugin: errors=1 は load-errors（mapped=1 でも）" '[ "$(shader_plugin_state 1 3 1 yes)" = load-errors ]'
t "plugin: 何も見えなければ not-observed" '[ "$(shader_plugin_state 0 0 0 yes)" = not-observed ]'

# ---- 事後確認（手順 2・11）と再実行しないこと ----
run_ops() { # $1=id → upload-prep.sh を一時ディレクトリで実行（START_DELAY 0、Editor は起動されない場面だけ）
  OPS="$TMP/ops"; mkdir -p "$OPS"; printf '%s\n' "$1" > "$OPS/upload-prep-id"
  VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$TMP/work/projects/p" \
    UPLOAD_PREP_START_DELAY=0 DISPLAY= bash "$S" 2>&1
}
P="$TMP/work/projects/p"; mkdir -p "$P/Assets/Scenes"; echo orig > "$P/Assets/Scenes/SampleScene.unity"
t "none で未処理が無ければ何もしない" 'run_ops none | grep -q "no request"'
O="$TMP/work/.ops/upload-prep/prep-1"; mkdir -p "$O/scene-orig"; cp "$P/Assets/Scenes/SampleScene.unity" "$O/scene-orig/"
printf 'scene: sha256=%s\n' "$(sha256sum < "$P/Assets/Scenes/SampleScene.unity" | cut -c1-64)" > "$O/scene-sha256"
touch -d '1 hour ago' "$O/marker"
printf 'result: ready for owner\n' > "$O/summary.txt"
echo changed-by-upload > "$P/Assets/Scenes/SampleScene.unity"
out=$(run_ops prep-1)
t "結果ありで post-check なしなら事後確認だけ（シーンを戻す）" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = orig ] && grep -q "^post-check: scene restored" "$O/summary.txt"' "$out$(cat "$O/summary.txt")"
t "事後確認は Assets の新規・変更数を書く" 'grep -qE "^post-check: .* assets-new-or-changed=[0-9]+" "$O/summary.txt"'
echo changed-again > "$P/Assets/Scenes/SampleScene.unity"
out=$(run_ops prep-1)
t "post-check 済みなら何もしない（シーンを戻さない）" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = changed-again ] && [ "$(grep -c "^post-check:" "$O/summary.txt")" = 1 ]' "$out"
echo orig > "$P/Assets/Scenes/SampleScene.unity"
O2="$TMP/work/.ops/upload-prep/prep-2"; mkdir -p "$O2/scene-orig"; cp "$P/Assets/Scenes/SampleScene.unity" "$O2/scene-orig/"
printf 'scene: sha256=%s\n' "$(sha256sum < "$P/Assets/Scenes/SampleScene.unity" | cut -c1-64)" > "$O2/scene-sha256"
touch "$O2/marker"; : > "$O2/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"; echo x > "$P/Packages/jp.boxp.ops-probe.meta"
printf "%s\n" "$O2" > "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"
printf "out=%s\n" "$O2/gui-result.txt" > "$P/BoxpUploadPrep.request"
out=$(run_ops prep-2)
t "結果なしの出力ディレクトリは interrupted と事後確認（シーン変化なし）" 'grep -q "^result: interrupted" "$O2/summary.txt" && grep -q "^post-check: scene unchanged" "$O2/summary.txt"' "$out$(cat "$O2/summary.txt")"

t "interrupted: 依頼ファイルと BoxpUploadPrep.cs 入りの一時パッケージを除去する" '[ ! -e "$P/BoxpUploadPrep.request" ] && [ ! -e "$P/Packages/jp.boxp.ops-probe" ] && grep -q "^stale-cleanup: request=removed probe-package=removed" "$O2/summary.txt"' "$out$(cat "$O2/summary.txt")"
O4="$TMP/work/.ops/upload-prep/prep-4"; mkdir -p "$O4"; : > "$O4/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs"
out=$(run_ops prep-4)
echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"
O6="$TMP/work/.ops/upload-prep/prep-6"; mkdir -p "$O6"; : > "$O6/summary.txt"
out=$(run_ops prep-6)
t "interrupted: BoxpUploadPrep.cs と別の操作のファイルが混在する一時パッケージは残す" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs" ] && grep -q "^stale-cleanup: .*probe-package=kept-other" "$O6/summary.txt"' "$out$(cat "$O6/summary.txt")"
rm -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"
t "interrupted: 別の操作の一時パッケージは残す" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs" ] && grep -q "^stale-cleanup: request=absent probe-package=kept-other" "$O4/summary.txt"' "$out$(cat "$O4/summary.txt")"
# 新しい id の準備で、別の操作の一時パッケージが既にあれば前提で止め、触れない（前提の他の項目もここでは欠けるが、パッケージは残ること）。
out=$(run_ops prep-7)
t "新しい準備: 既存の一時パッケージは消さず precondition failed" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpAvatarBuild.cs" ] && grep -q "pre-fail: .*probe package or request already exists" "$TMP/work/.ops/upload-prep/prep-7/summary.txt" && grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-7/summary.txt"' "$out"
rm -rf "$P/Packages/jp.boxp.ops-probe"

# ---- 同じプロジェクトの Editor が既にあれば前提で止める（BOXP-920 r5）----
PP="$TMP/proc2"; mkdir -p "$PP/21"; printf '/opt/unity/Editor/Unity\0-projectpath\0%s\0' "$P" > "$PP/21/cmdline"
out=$(OPS="$TMP/ops"; printf '%s\n' prep-30 > "$OPS/upload-prep-id"; VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_START_DELAY=0 UPLOAD_PREP_PROC="$PP" DISPLAY= timeout 20 bash "$S" 2>&1)
t "新しい準備: 同じプロジェクトを開いている Editor があれば precondition failed" 'grep -q "pre-fail: .*editor already open for this project" "$TMP/work/.ops/upload-prep/prep-30/summary.txt" && grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-30/summary.txt"' "$out"
# ready の後に残した一時パッケージ（5 つのファイル）は、次の起動で持ち主を確かめて消す
O31="$TMP/work/.ops/upload-prep/prep-31"; mkdir -p "$O31"; printf 'result: ready for owner\n' > "$O31/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; for f in Editor/BoxpUploadPrep.cs Editor/jp.boxp.ops-probe.Editor.asmdef package.json upload-guard Editor/BoxpUploadPrep.cs.meta; do echo x > "$P/Packages/jp.boxp.ops-probe/$f"; done
printf "%s\n" "$O31" > "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"
out=$(run_ops none)
t "ready の後に残した一時パッケージ（upload-guard 入り）を次の起動で消す" '[ ! -e "$P/Packages/jp.boxp.ops-probe" ] && grep -q "probe-package=removed" "$O31/summary.txt"' "$out$(cat "$O31/summary.txt")"
rm -rf "$P/Packages/jp.boxp.ops-probe"

# ---- 旧 id の事後確認を新しい準備より先に（手順 0）----
echo orig > "$P/Assets/Scenes/SampleScene.unity"
O8="$TMP/work/.ops/upload-prep/prep-8"; mkdir -p "$O8/scene-orig"; cp "$P/Assets/Scenes/SampleScene.unity" "$O8/scene-orig/"
printf 'scene: sha256=%s\n' "$(sha256sum < "$P/Assets/Scenes/SampleScene.unity" | cut -c1-64)" > "$O8/scene-sha256"
touch "$O8/marker"; printf 'result: ready for owner\n' > "$O8/summary.txt"
echo changed-by-upload > "$P/Assets/Scenes/SampleScene.unity"
out=$(run_ops prep-5)
t "id を変えても旧 id の事後確認を先に行いシーンを戻す" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = orig ] && grep -q "^post-check: scene restored" "$O8/summary.txt"' "$out$(cat "$O8/summary.txt")"
O9="$TMP/work/.ops/upload-prep/prep-9"; mkdir -p "$O9"; printf 'result: ready for owner\n' > "$O9/summary.txt"
out=$(run_ops none)
t "id=none でも旧 id の事後確認を行う" 'grep -q "^post-check: " "$O9/summary.txt" && printf %s "$out" | grep -q "no request"' "$out$(cat "$O9/summary.txt")"
O10="$TMP/work/.ops/upload-prep/prep-10"; mkdir -p "$O10"; printf 'result: ready for owner\n' > "$O10/summary.txt"
out=$(OPS="$TMP/ops"; printf '%s\n' prep-11 > "$OPS/upload-prep-id"; VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_START_DELAY=0 UPLOAD_PREP_POST_CHECK_ONLY=1 DISPLAY= timeout 20 bash "$S" 2>&1)
t "post-check only でも旧 id の事後確認を行う" 'grep -q "^post-check: " "$O10/summary.txt" && [ ! -d "$TMP/work/.ops/upload-prep/prep-11" ]' "$out"

# ---- その回が作ったものだけ消す（手順 2）----
printf "out=%s\n" "$TMP/work/.ops/upload-prep/someone-else/gui-result.txt" > "$P/BoxpUploadPrep.request"
out=$(run_ops prep-12)
t "既存の依頼ファイルで precondition failed" 'grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-12/summary.txt"' "$out"
out=$(run_ops none)
t "precondition failed の回の事後確認で、他の回の依頼ファイルは消さない" '[ -f "$P/BoxpUploadPrep.request" ] && grep -q "^stale-cleanup: request=kept-other" "$TMP/work/.ops/upload-prep/prep-12/summary.txt"' "$out$(cat "$TMP/work/.ops/upload-prep/prep-12/summary.txt")"
rm -f "$P/BoxpUploadPrep.request"
O13="$TMP/work/.ops/upload-prep/prep-13"; mkdir -p "$O13"; : > "$O13/summary.txt"
mkdir -p "$P/Packages/jp.boxp.ops-probe/Editor"; echo x > "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"
printf "%s\n" "$TMP/work/.ops/upload-prep/someone-else" > "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"
out=$(run_ops none)
t "持ち主ファイルが別の回の一時パッケージは残す" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs" ] && grep -q "probe-package=kept-other" "$O13/summary.txt"' "$out$(cat "$O13/summary.txt")"
rm -f "$P/Packages/jp.boxp.ops-probe/.upload-prep-owner"; O17="$TMP/work/.ops/upload-prep/prep-17"; mkdir -p "$O17"; : > "$O17/summary.txt"
out=$(run_ops none)
t "持ち主ファイルの無い一時パッケージは残す" '[ -f "$P/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs" ] && grep -q "probe-package=kept-other" "$O17/summary.txt"' "$out$(cat "$O17/summary.txt")"
rm -rf "$P/Packages/jp.boxp.ops-probe"
t "sh: 一時パッケージは staging で組み立て mv で置く（Packages へ直接書かない）" '! grep -nE "^[^#]*(mkdir -p|cat >|cp [^|]*) *\"\\\$PROBE_PKG" "$S" && grep -qE "^[^#]*mv [^|]*\"\\\$STAGE\" \"\\\$PROBE_PKG\"" "$S" && grep -qF "STAGE=\"\$OUT/pkg-staging\"" "$S"' "$(grep -n PROBE_PKG "$S")"
t "sh: 依頼ファイルは一時ファイルから mv で置く" '! grep -nE "^[^#]*> *\"\\\$REQUEST\"" "$S" && grep -qE "^[^#]*mv [^|]*request.tmp\"? \"\\\$REQUEST\"" "$S"' "$(grep -n REQUEST "$S")"

# ---- コピーを確かめてから戻す（手順 11）----
echo orig > "$P/Assets/Scenes/SampleScene.unity"
O15="$TMP/work/.ops/upload-prep/prep-15"; mkdir -p "$O15/scene-orig"; echo corrupt > "$O15/scene-orig/SampleScene.unity"
printf 'scene: sha256=%s\n' "$(sha256sum < "$P/Assets/Scenes/SampleScene.unity" | cut -c1-64)" > "$O15/scene-sha256"
touch "$O15/marker"; printf 'result: ready for owner\n' > "$O15/summary.txt"
echo changed-by-upload > "$P/Assets/Scenes/SampleScene.unity"
out=$(run_ops prep-16)
t "コピーが不一致ならシーンに触れず post-check-pending（post-check は書かない）" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = changed-by-upload ] && grep -q "^post-check-pending: scene restore FAILED (backup sha256 mismatch)" "$O15/summary.txt" && ! grep -q "^post-check: " "$O15/summary.txt"' "$out$(cat "$O15/summary.txt")"
t "未処理が残れば新しい準備を始めない" '[ ! -d "$TMP/work/.ops/upload-prep/prep-16" ] && printf %s "$out" | grep -q "earlier post-check pending"' "$out"
echo orig > "$O15/scene-orig/SampleScene.unity"
out=$(run_ops none)
t "コピーを直して再起動すれば戻り post-check が付く" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = orig ] && grep -q "^post-check: scene restored" "$O15/summary.txt"' "$out$(cat "$O15/summary.txt")"
t "戻した後に一時ファイルを残さない" '[ -z "$(ls -A "$P/Assets/Scenes" | grep -v "^SampleScene.unity$")" ]' "$(ls -A "$P/Assets/Scenes")"

# ---- fail-closed の事後確認（BOXP-920 r4）----
echo orig > "$P/Assets/Scenes/SampleScene.unity"
O18="$TMP/work/.ops/upload-prep/prep-18"; mkdir -p "$O18"
printf 'scene: sha256=%s\n' "$(sha256sum < "$P/Assets/Scenes/SampleScene.unity" | cut -c1-64)" > "$O18/scene-sha256"
touch "$O18/marker"; printf 'result: ready for owner\n' > "$O18/summary.txt"
echo changed-by-upload > "$P/Assets/Scenes/SampleScene.unity"
out=$(run_ops prep-19)
t "開始前の sha256 あり・シーン変化・コピーなしは post-check-pending（処理済みにしない）" '! grep -q "^post-check: " "$O18/summary.txt" && grep -q "^post-check-pending: scene restore FAILED (backup missing)" "$O18/summary.txt" && [ ! -d "$TMP/work/.ops/upload-prep/prep-19" ]' "$out$(cat "$O18/summary.txt")"
mkdir -p "$O18/scene-orig"; echo orig > "$O18/scene-orig/SampleScene.unity"
out=$(run_ops none)
t "コピーを置いて再起動すれば戻り post-check が付く（backup missing の後）" '[ "$(cat "$P/Assets/Scenes/SampleScene.unity")" = orig ] && grep -q "^post-check: scene restored" "$O18/summary.txt"' "$out$(cat "$O18/summary.txt")"
O20="$TMP/work/.ops/upload-prep/prep-20"; mkdir -p "$O20"; printf 'result: precondition failed\n' > "$O20/summary.txt"
out=$(run_ops none)
t "開始前の sha256 なし・印も Editor の出力もなしは editor not started で処理済み" 'grep -q "^post-check: scene no scene copy (editor not started)" "$O20/summary.txt"' "$out$(cat "$O20/summary.txt")"
O21="$TMP/work/.ops/upload-prep/prep-21"; mkdir -p "$O21"; printf 'result: ready for owner\n' > "$O21/summary.txt"; echo log > "$O21/gui-editor.log"
out=$(run_ops none)
t "開始前の sha256 なし・Editor の出力ありは post-check-pending" '! grep -q "^post-check: " "$O21/summary.txt" && grep -q "^post-check-pending: scene state unknown" "$O21/summary.txt"' "$out$(cat "$O21/summary.txt")"
rm -rf "$O21"

# ---- init cli-build からの事後確認だけのモード ----
out=$(OPS="$TMP/ops"; printf '%s\n' prep-3 > "$OPS/upload-prep-id"; VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_START_DELAY=0 UPLOAD_PREP_POST_CHECK_ONLY=1 DISPLAY= timeout 20 bash "$S" 2>&1)
t "post-check only: 結果の無い新しい id では準備を始めない（出力ディレクトリを作らない）" '[ ! -d "$TMP/work/.ops/upload-prep/prep-3" ]' "$out"

# ---- 呼ばないもの（Editor スクリプトとシェル）----
t "cs がある" '[ -f "$CS" ]'
t "cs: Build/BuildAndUpload/Upload を呼ばない" '[ -f "$CS" ] && ! grep -nE "BuildAndUpload|GetMethod\(\"Build|\.Upload[A-Za-z]*\(|TryGetBuilder" "$CS"'
t "cs: ログイン・同意を操作しない" '[ -f "$CS" ] && ! grep -nE "Login\(|SignIn|CopyrightAgreement|APIUser\.Log|AuthTokenCookie" "$CS"'
t "cs: シーンを保存しない" '[ -f "$CS" ] && ! grep -nE "SaveScene|SaveOpenScenes|SaveCurrentModifiedScenes|MarkSceneDirty|SaveAssets" "$CS"'
t "cs: 名前・説明・公開設定を書き換えない" '[ -f "$CS" ] && ! grep -nE "releaseStatus|\.description *=[^=]|\.name *=[^=]|SetValue\(pm" "$CS"'
t "cs: 引き渡し直前に選択を確かめて selected-at-ready を書く" 'sed -n "/static void Ready/,/^    }/p" "$CS" | grep -q "selected-at-ready"'
t "cs: プラグインを自プロセスで dlopen し maps を確かめる（関数は呼ばない）" 'grep -q "dlopen" "$CS" && grep -q "/proc/self/maps" "$CS" && grep -q "shader-plugin-self" "$CS" && ! grep -nE "dlsym" "$CS"'
t "cs: ready のときは Exit を呼ばない（Exit は NotReady だけ）" 'b=$(sed -n "/static void Ready/,/^    }/p" "$CS"); [ -n "$b" ] && ! printf %s "$b" | grep -q "Exit(" && sed -n "/static void NotReady/,/^    }/p" "$CS" | grep -q "Exit("'
t "cs: build guard は SDK のビルド前フックを実装し、blueprintId の接頭辞が合うときだけ true" 'grep -qE "class BoxpUploadGuard *: *VRC\.SDKBase\.Editor\.BuildPipeline\.IVRCSDKPreprocessAvatarCallback" "$CS" && b=$(sed -n "/class BoxpUploadGuard/,/^}/p" "$CS") && printf %s "$b" | grep -q "OnPreprocessAvatar" && printf %s "$b" | grep -q "StartsWith(" && printf %s "$b" | grep -q "return false"'
t "cs: build guard の確認を build-guard 行に書く" 'grep -q "\"build-guard\"" "$CS"'
t "cs: ログイン後に Builder の選択を SDK 公開の SelectAvatar で対象にし builder-selected を書く" 'grep -q "\"SelectAvatar\"" "$CS" && grep -q "\"builder-selected\"" "$CS" && grep -q "_selectedAvatar" "$CS"'
t "sh: ready のときは一時パッケージを残す（build guard のため）" 'grep -qE "made_pkg=0" "$S" && grep -q "kept while the editor is open" "$S"'
t "sh: 一時パッケージに upload-guard を置く" 'grep -qE "\\\$STAGE/upload-guard" "$S"'
t "sh: PVC 外へ送らない（curl/scp/rsync/nc なし）" '! grep -nE "^[^#]*\b(curl|wget|scp|rsync|nc|ssh)\b" "$S"'
t "sh: VRChat の Cookie・認証情報を読まない（伏せ字の除外パターン以外）" '! grep -nE "^[^#]*(Cookie|authcookie|twoFactor|EditorPrefs)" "$S" | grep -v "grep -viE"'

[ "$fail" = 0 ] && echo "all ok" || { echo "some FAILED"; exit 1; }
