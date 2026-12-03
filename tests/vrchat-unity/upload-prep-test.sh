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
export HOME="$TMP/home"   # editor_bin が ~/.vrchat-unity に作るリンクを試験の外に出さない
GOOD='mode: batch
logged-in: False
scene-opened: True path=Assets/Scenes/SampleScene.unity
target-matches: 1
target: active=True descriptor=VRCAvatarDescriptor pipeline=True blueprint-match=True missing-scripts=0 root=True
perf-overall: Poor
perf: PolyCount=Poor
platform-overrides: none
shader-plugin-preloaded: False
shader-plugin-self: dlopen=ok mapped=True
sdk-panel: none
logged-in: False
done: 2026-12-02T00:00:00Z'
F="$TMP/r.txt"
# j <結果> [plugin_log_state] [editor-closed] [scene-unchanged] [probe-package-gone]
j() { printf '%s\n' "$1" > "$F"; judge_checks "$F" "${2-clean}" "${3-yes}" "${4-yes}" "${5-yes}"; }
ja() { j "$GOOD"$'\n'"$1"; }
sub() { j "$(sed "$1" <<<"$GOOD")"; }

# ---- 合否（仕様の表と例）----
t "必須行がそろい clean・閉じた・シーン同じなら checks ok" '[ "$(j "$GOOD")" = "checks ok" ]' "$(j "$GOOD")"
t "結果ファイルが無ければ no result file" '[ "$(judge_checks "$TMP/none.txt" clean yes yes yes)" = "failed: no result file" ]'
t "target-matches 2 は一意でない" 'sub "s/^target-matches: 1/target-matches: 2/" | grep -q "^failed: .*target not unique (2)"'
t "target-matches 行なしは target not unique (none)" 'j "$(grep -v ^target-matches <<<"$GOOD")" | grep -q "target not unique (none)"'
t "blueprint-match=False は不合格" 'sub "s/blueprint-match=True/blueprint-match=False/" | grep -q "target check failed"'
t "descriptor=none は不合格" 'sub "s/descriptor=VRCAvatarDescriptor/descriptor=none/" | grep -q "target check failed"'
t "pipeline=False は不合格" 'sub "s/pipeline=True/pipeline=False/" | grep -q "target check failed"'
t "VeryPoor でも checks ok（ランクは記録だけ）" '[ "$(sub "s/^perf-overall: Poor/perf-overall: VeryPoor/")" = "checks ok" ]'
t "perf-overall が評価名でなければ不合格" 'sub "s/^perf-overall: Poor/perf-overall: error type missing/" | grep -q "perf rank not recorded"'
t "perf-overall の値を理由に出す（xterm で原因が読める）" 'sub "s/^perf-overall: Poor/perf-overall: error System.NullReferenceException: x/" | grep -qF "perf rank not recorded (error System.NullReferenceException: x)"'
t "perf-overall 行なしは (none)" 'j "$(grep -v "^perf-overall" <<<"$GOOD")" | grep -qF "perf rank not recorded (none)"'
t "perf-overall の値は ASCII 以外のバイトを ? にし 80 バイトまで" 'r=$(sub "s/^perf-overall: Poor/perf-overall: error あ$(printf "x%.0s" $(seq 100))/"); grep -qF "perf rank not recorded (error ???x" <<<"$r" && ! grep -qE "x{81}" <<<"$r"'
t "scene-opened False は不合格" 'sub "s/^scene-opened: True.*/scene-opened: False/" | grep -q "scene not opened"'
t "例外行は不合格" 'ja "scene-exception: System.Exception: x" | grep -q "exception recorded"'
t "done 行なしは不合格" 'j "$(grep -v ^done <<<"$GOOD")" | grep -q "no done line"'
t "build 行が混ざれば不合格" 'ja "build: ok" | grep -q "build/upload line recorded"'
t "upload 行が混ざれば不合格" 'ja "upload-start: x" | grep -q "build/upload line recorded"'
t "logged-in が両方 True は不合格" 'sub "s/^logged-in: False/logged-in: True/" | grep -q "login state not confirmed"'
t "logged-in が終了直前だけ True は不合格" 'ja "logged-in: True" | grep -q "login state not confirmed"'
t "logged-in unknown は不合格" 'sub "s/^logged-in: False/logged-in: unknown/" | grep -q "login state not confirmed"'
t "logged-in 1 行だけは不合格" 'j "$(sed "2d" <<<"$GOOD")" | grep -q "login state not confirmed"'
t "logged-in 行なしは不合格" 'j "$(grep -v ^logged-in <<<"$GOOD")" | grep -q "login state not confirmed"'
t "mode gui は不合格" 'sub "s/^mode: batch/mode: gui/" | grep -q "not batch mode"'
t "sdk-panel open は不合格" 'sub "s/^sdk-panel: none/sdk-panel: open/" | grep -q "sdk panel not confirmed closed"'
t "sdk-panel unknown は不合格" 'sub "s/^sdk-panel: none/sdk-panel: unknown x/" | grep -q "sdk panel not confirmed closed"'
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
t "一時パッケージが残れば不合格" 'j "$GOOD" clean yes yes no | grep -q "^failed: .*probe package not removed"'
t "probe-package-gone 空は不合格" 'j "$GOOD" clean yes yes "" | grep -q "probe package not removed"'
# 必須の行を 1 つずつ抜くと、どれも不合格（列挙漏れを防ぐ）
while IFS= read -r line; do
  k="${line%%:*}"
  t "必須行 ${k} を抜くと不合格" '! [ "$(j "$(grep -vF -- "$line" <<<"$GOOD")")" = "checks ok" ]'
done <<<"$(grep -vE '^(perf|logged-in|shader-plugin-preloaded):' <<<"$GOOD" | sort -u)"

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
printf 'unity\0run\0--\0-boxpPrepOut\0/o/batch-result.txt\0' > "$PR/11/cmdline"
printf '/opt/unity/Editor/Unity\0-batchmode\0-boxpPrepOut\0/o/batch-result.txt\0' > "$PR/12/cmdline"
printf '/opt/unity/Editor/Unity\0-boxpPrepOut\0/other/batch-result.txt\0' > "$PR/13/cmdline"
printf '/opt/unity/Editor/Unity\0-projectPath\0/work/projects/p\0-logFile\0/home/x/Editor.log\0' > "$PR/14/cmdline"
t "pids: 今回の -boxpPrepOut を持つプロセスだけ" '[ "$(our_editor_pids /o/batch-result.txt "$PR" | sort | tr "\n" " ")" = "11 12 " ]' "$(our_editor_pids /o/batch-result.txt "$PR")"
t "pids: 同じプロジェクトを開いている Unity（本人の Editor）を見つける" '[ "$(project_editor_pids /work/projects/p "$PR" | tr "\n" " ")" = "14 " ] && [ -z "$(project_editor_pids /work/projects/q "$PR")" ]'
KL="$TMP/killed"; : > "$KL"
kill() { echo "$*" >> "$KL"; [ "$1" = -0 ] && return 1; return 0; }
out=$(stop_our_editor /o/batch-result.txt "$PR")
t "閉じるのは今回の -boxpPrepOut のプロセスだけ（13・14 には送らない）" 'grep -qx -- "-TERM 11" "$KL" && grep -qx -- "-TERM 12" "$KL" && ! grep -qE " (13|14)\$" "$KL"' "$(cat "$KL")"
: > "$KL"; out=$(stop_our_editor /nothing/batch-result.txt "$PR")
t "今回の Editor が無ければ何も送らない" '[ ! -s "$KL" ]' "$out"
unset -f kill
t "editor_closed: 今回の Editor が残れば no、無ければ yes" '[ "$(editor_closed /o/batch-result.txt "$PR")" = no ] && [ "$(editor_closed /nothing/batch-result.txt "$PR")" = yes ]'
# ---- 偽の unity（試験用のモデル）----
# 実 Unity の「1 プロジェクト 1 Editor」を <project>/Temp/UnityLockfile の flock で模す（実 Unity のロックの方式そのものは試験で覆わない）。
# プロジェクトを開けたときだけ -executeMethod を動かし、BoxpUploadPrep.cs の RemoveProbePackage と同じ規則で一時パッケージを消す（Unity の中での片付け）。
FB="$TMP/fakebin"; mkdir -p "$FB"; printf '%s\n' "$GOOD" > "$TMP/good.txt"
cat > "$FB/unity" <<STUB
#!/bin/bash
proj= log= m= out= own=
while [ \$# -gt 0 ]; do
  case "\$1" in run) proj="\$2"; shift;; --log-file) log="\$2"; shift;; -executeMethod) m="\$2"; shift;; -boxpPrepOut) out="\$2"; shift;; -boxpPrepOwner) own="\$2"; shift;; esac
  shift
done
echo "\$m \$own" >> "$TMP/unity-calls.log"
mkdir -p "\$proj/Temp"; exec 9>"\$proj/Temp/UnityLockfile"
if ! flock -n 9; then echo "It looks like another Unity instance is running with this project open." > "\$log"; exit 1; fi
echo "start \$m" > "\$log"
if [ -n "\${FAKE_HOLD:-}" ]; then touch "\$FAKE_HOLD.held"; for i in \$(seq 200); do [ -e "\$FAKE_HOLD.go" ] && break; sleep 0.05; done; fi
[ "\$m" = BoxpUploadPrep.Batch ] && grep -v '^done:' "$TMP/good.txt" > "\$out"
pkg="\$proj/Packages/jp.boxp.ops-probe"
if [ "\${FAKE_NO_REMOVE:-}" = 1 ]; then r="remove FAILED fake"
elif [ -d "\$pkg" ] && [ "\$(head -n1 "\$pkg/.upload-prep-owner" 2>/dev/null)" = "\$own" ]; then rm -f "\$pkg.meta"; mv -T "\$pkg" "\$own/pkg-removed" && rm -rf "\$own/pkg-removed"; r=removed
elif [ -e "\$pkg" ]; then r=kept-other; else r=absent; fi
echo "probe-cleanup: \$r" >> "\$out"
echo "done: x" >> "\$out"
STUB
chmod +x "$FB/unity"
export PATH="$FB:$PATH" UPLOAD_PREP_START_DELAY=0 CLOSE_TIMEOUT=1
mkpkg() { # $1=その回の out $2=プロジェクト → その回の一時パッケージ（4 つ）と .meta を置く
  mkdir -p "$1" "$2/Packages/jp.boxp.ops-probe/Editor"; echo x > "$2/Packages/jp.boxp.ops-probe/Editor/BoxpUploadPrep.cs"; echo x > "$2/Packages/jp.boxp.ops-probe.meta"
  printf '%s\n' "$1" > "$2/Packages/jp.boxp.ops-probe/.upload-prep-owner"
}

# ---- 手順 0: 途中で止まった回の片付け（戻さない）----
run_ops() { # $1=id → upload-prep.sh を一時ディレクトリで実行（START_DELAY 0、偽の unity）
  OPS="$TMP/ops"; mkdir -p "$OPS"; printf '%s\n' "$1" > "$OPS/upload-prep-id"
  VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$TMP/work/projects/p" \
    UPLOAD_PREP_PROC="$TMP/proc-empty" DISPLAY= timeout 30 bash "$S" 2>&1
}
mkdir -p "$TMP/proc-empty"
P="$TMP/work/projects/p"; SC="$P/Assets/Scenes/SampleScene.unity"; mkdir -p "$P/Assets/Scenes"; echo orig > "$SC"
OP="$P/Packages/jp.boxp.ops-probe"
t "none で残りが無ければ no request" 'run_ops none | grep -q "no request"'
: > "$TMP/unity-calls.log"; run_ops none >/dev/null
t "残りが無ければ片付けの Editor を起動しない" '[ ! -s "$TMP/unity-calls.log" ]' "$(cat "$TMP/unity-calls.log")"
O2="$TMP/work/.ops/upload-prep/prep-2"; mkdir -p "$O2"
printf 'scene: sha256=%s\n' "$(sha256sum < "$SC" | cut -c1-64)" > "$O2/scene-sha256"; : > "$O2/summary.txt"
mkpkg "$O2" "$P"
echo saved-by-owner > "$SC"
: > "$TMP/unity-calls.log"; out=$(run_ops none)
t "interrupted を書き、その回の一時パッケージを片付けの Editor（Cleanup）に消させる" 'grep -q "^result: interrupted" "$O2/summary.txt" && [ ! -e "$OP" ] && [ ! -e "$OP.meta" ] && grep -q "^stale-cleanup: probe-package=removed" "$O2/summary.txt" && tail -n1 "$O2/summary.txt" | grep -q "^result: " && grep -qx "BoxpUploadPrep.Cleanup $O2" "$TMP/unity-calls.log"' "$out$(cat "$O2/summary.txt")"
t "interrupted でもシーンは戻さず changed を記録するだけ" '[ "$(cat "$SC")" = saved-by-owner ] && grep -q "^scene-after-interrupt: changed (not restored" "$O2/summary.txt"' "$(cat "$O2/summary.txt")"
out=$(run_ops none)
t "result は 1 行だけ（もう一度起動しても増えない）" '[ "$(grep -c "^result: " "$O2/summary.txt")" = 1 ]'
mkpkg "$O2" "$P"; out=$(run_ops none)
t "result がある回でも、残った一時パッケージは次の起動で消す（result は増えない）" '[ ! -e "$OP" ] && [ ! -e "$OP.meta" ] && [ "$(grep -c "^result: " "$O2/summary.txt")" = 1 ]' "$out"
# 片付けの Editor が消せなければ result を書かず、次の起動でやり直す（シェルは消さない）
O5="$TMP/work/.ops/upload-prep/prep-5"; mkpkg "$O5" "$P"; : > "$O5/summary.txt"
out=$(FAKE_NO_REMOVE=1 run_ops none)
t "片付けの Editor が消せなかった回には result を書かず、シェルも消さない" '[ -e "$OP" ] && [ -e "$OP.meta" ] && ! grep -q "^result: " "$O5/summary.txt" && grep -q "probe-package=kept-not-removed (remove FAILED fake)" "$O5/summary.txt"' "$out$(cat "$O5/summary.txt")"
out=$(run_ops none)
t "次の起動で片付けて result: interrupted を書く" '[ ! -e "$OP" ] && [ "$(grep -c "^result: interrupted" "$O5/summary.txt")" = 1 ]' "$(cat "$O5/summary.txt")"
echo orig > "$SC"
O3="$TMP/work/.ops/upload-prep/prep-3"; mkdir -p "$O3"; printf 'result: checks ok\n' > "$O3/summary.txt"
out=$(run_ops none)
t "result がある回のシーンには触れない（自動復元なし）" '[ "$(cat "$SC")" = orig ] && ! grep -q "^scene-after-interrupt" "$O3/summary.txt"'
O4="$TMP/work/.ops/upload-prep/prep-4"; mkdir -p "$O4"; : > "$O4/summary.txt"
mkpkg "$O4" "$P"; echo x > "$OP/Editor/BoxpAvatarBuild.cs"
: > "$TMP/unity-calls.log"; out=$(run_ops none)
t "別の操作のファイルが混ざる一時パッケージは残し、Editor も起動しない" '[ -f "$OP/Editor/BoxpAvatarBuild.cs" ] && grep -q "^stale-cleanup: probe-package=kept-other" "$O4/summary.txt" && ! grep -q Cleanup "$TMP/unity-calls.log"' "$out$(cat "$O4/summary.txt")"
out=$(run_ops prep-7)
t "新しい準備: 既存の一時パッケージがあれば precondition failed で触れない" '[ -f "$OP/Editor/BoxpAvatarBuild.cs" ] && grep -q "pre-fail: .*probe package already exists" "$TMP/work/.ops/upload-prep/prep-7/summary.txt" && grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-7/summary.txt"' "$out"
rm -rf "$OP" "$OP.meta"
out=$(run_ops prep-7)
t "出力がある id はやり直さない" 'printf %s "$out" | grep -q "already done" && [ "$(grep -c "^result: " "$TMP/work/.ops/upload-prep/prep-7/summary.txt")" = 1 ]' "$out"
# 結果は起動のたびに noVNC の xterm に出す（終わった後・中断した後の再起動でも）
XB="$TMP/xbin"; mkdir -p "$XB"; printf '#!/bin/sh\necho "$*" >> "%s"\n' "$TMP/xterm.log" > "$XB/xterm"; chmod +x "$XB/xterm"
OPSX="$TMP/ops"; printf '%s\n' prep-7 > "$OPSX/upload-prep-id"
PATH="$XB:$PATH" VRCHAT_UNITY_OPS_DIR="$OPSX" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_PROC="$TMP/proc-empty" DISPLAY=:9 timeout 20 bash "$S" >/dev/null 2>&1; sleep 1
t "終わった id の再起動でも xterm に summary.txt を出す" 'grep -q "upload-prep prep-7 .*prep-7/summary.txt" "$TMP/xterm.log"' "$(cat "$TMP/xterm.log" 2>&1)"
PP="$TMP/proc2"; mkdir -p "$PP/21"; printf '/opt/unity/Editor/Unity\0-projectpath\0%s\0' "$P" > "$PP/21/cmdline"
out=$(OPS="$TMP/ops"; printf '%s\n' prep-30 > "$OPS/upload-prep-id"; VRCHAT_UNITY_OPS_DIR="$OPS" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_PROC="$PP" DISPLAY= timeout 20 bash "$S" 2>&1)
t "新しい準備: 同じプロジェクトの Editor があれば precondition failed" 'grep -q "pre-fail: .*editor already open for this project" "$TMP/work/.ops/upload-prep/prep-30/summary.txt"' "$out"

# 同じプロジェクトの Editor が開いている間は一時パッケージを片付けない（BOXP-920 CD-04・CD-05）
PPO="$TMP/proc-open"; mkdir -p "$PPO/31"; O6="$TMP/work/.ops/upload-prep/prep-6"
run_open() { # $1=開いているプロジェクト $2=id
  printf '/opt/unity/Editor/Unity\0-projectpath\0%s\0' "$1" > "$PPO/31/cmdline"; printf '%s\n' "$2" > "$TMP/ops/upload-prep-id"
  VRCHAT_UNITY_OPS_DIR="$TMP/ops" VRCHAT_UNITY_WORK="$TMP/work" UPLOAD_PREP_PROJECT="$P" UPLOAD_PREP_PROC="$PPO" DISPLAY= timeout 30 bash "$S" 2>&1
}
mkpkg "$O6" "$P"; : > "$O6/summary.txt"; : > "$TMP/unity-calls.log"; out=$(run_open "$P" none)
t "編集中が見えれば: 片付けの Editor を起動せず、パッケージと .meta を残し、result を書かない" '[ -f "$OP/Editor/BoxpUploadPrep.cs" ] && [ -e "$OP.meta" ] && grep -q "probe-package=kept-editor-open" "$O6/summary.txt" && ! grep -q "^result: " "$O6/summary.txt" && [ ! -s "$TMP/unity-calls.log" ]' "$out$(cat "$O6/summary.txt")"
mkpkg "$O6" "$P"; out=$(run_open "$P" prep-40)
t "編集中: 新しい id でも片付けず precondition failed" '[ -f "$OP/Editor/BoxpUploadPrep.cs" ] && [ -e "$OP.meta" ] && grep -q "^result: precondition failed" "$TMP/work/.ops/upload-prep/prep-40/summary.txt"' "$out"
out=$(run_ops none)
t "編集が終わった後の起動で片付けて result: interrupted を 1 行書く" '[ ! -e "$OP" ] && [ ! -e "$OP.meta" ] && [ "$(grep -c "^result: interrupted" "$O6/summary.txt")" = 1 ]' "$out$(cat "$O6/summary.txt")"
mkpkg "$O6" "$P"; out=$(run_open "$P" none)
t "編集中: result のある回の残りも消さない（result は増えない）" '[ -f "$OP/Editor/BoxpUploadPrep.cs" ] && [ -e "$OP.meta" ] && [ "$(grep -c "^result: " "$O6/summary.txt")" = 1 ]' "$out"
out=$(run_open "$TMP/work/projects/other" none)
t "別のプロジェクトの Editor だけなら片付ける" '[ ! -e "$OP" ] && [ ! -e "$OP.meta" ]' "$out"

# ---- 競合の順序（CD-05: 片付けと同じプロジェクトの Editor 起動が重ならない）----
# 本人の Editor = Temp/UnityLockfile を flock で持ち続けるプロセス（偽の unity と同じモデル）。
cat > "$TMP/owner.sh" <<'OW'
# $1=プロジェクト $2=印の接頭辞 → ロックを取って $2.held を作り、$2.stop が出るまで持ち続ける（別プロセスで起動し、呼び出し側のパイプを持たない）
mkdir -p "$1/Temp"; exec 9>"$1/Temp/UnityLockfile"; flock 9; touch "$2.held"
for i in $(seq 400); do [ -e "$2.stop" ] && break; sleep 0.05; done
OW
owner_open() { rm -f "$TMP/owner.stop" "$TMP/owner.held"; bash "$TMP/owner.sh" "$P" "$TMP/owner" >/dev/null 2>&1 </dev/null & for i in $(seq 100); do [ -e "$TMP/owner.held" ] && break; sleep 0.05; done; }
owner_close() { touch "$TMP/owner.stop"; for i in $(seq 100); do flock -n "$P/Temp/UnityLockfile" true && break; sleep 0.05; done; }
# 順序 A: シェルが「同じプロジェクトの Editor は無い」と見た直後に、本人が同じプロジェクトを開く
eval "orig_$(declare -f project_editor_pids)"
project_editor_pids() { owner_open >/dev/null 2>&1; }   # 検査の時点では何も見えず、検査の直後に本人が開く
mkpkg "$O6" "$P"; out=$(stale_cleanup "$O6" "$P" "$TMP/proc-empty")
eval "$(declare -f orig_project_editor_pids | sed '1s/^orig_//')"
t "順序 A: 検査の直後に本人が開いても、片付けは本人の Editor が開いている間に何も消さない" '[ -f "$OP/Editor/BoxpUploadPrep.cs" ] && [ -f "$OP/.upload-prep-owner" ] && [ -e "$OP.meta" ] && [ "$out" = "stale-cleanup: probe-package=kept-not-removed (editor did not run)" ]' "$out"
owner_close
out=$(stale_cleanup "$O6" "$P" "$TMP/proc-empty")
t "順序 A の後: 本人が閉じた後の片付けで消える" '[ ! -e "$OP" ] && [ ! -e "$OP.meta" ] && [ "$out" = "stale-cleanup: probe-package=removed" ]' "$out"
# 順序 B: 片付けの Editor がプロジェクトを開いている間に、本人が同じプロジェクトを開こうとする
mkpkg "$O6" "$P"; rm -f "$TMP/hold.held" "$TMP/hold.go"
( FAKE_HOLD="$TMP/hold" stale_cleanup "$O6" "$P" "$TMP/proc-empty" > "$TMP/b.out" ) & BG=$!
for i in $(seq 200); do [ -e "$TMP/hold.held" ] && break; sleep 0.05; done
held=no; [ -e "$TMP/hold.held" ] && held=yes
owner_try=opened; mkdir -p "$P/Temp"; flock -n "$P/Temp/UnityLockfile" true || owner_try=refused
present_during=no; [ -f "$OP/Editor/BoxpUploadPrep.cs" ] && present_during=yes
touch "$TMP/hold.go"; wait "$BG"
t "順序 B: 片付けの Editor が開いている間、本人の Editor は同じプロジェクトを開けない" '[ "$held" = yes ] && [ "$owner_try" = refused ] && [ "$present_during" = yes ]' "held=$held owner=$owner_try present=$present_during"
t "順序 B の後: 片付けが終わればパッケージは消えている" '[ ! -e "$OP" ] && [ ! -e "$OP.meta" ] && grep -qx "stale-cleanup: probe-package=removed" "$TMP/b.out"' "$(cat "$TMP/b.out")"
t "sh: シェルは一時パッケージを rm・mv しない（置くときの mv だけ）" '! grep -nE "^[^#]*\b(rm|mv)\b[^#]*(pkg\b|pkg\.meta|pkg\"|PROBE_PKG|ops-probe|pkg-removed)" "$S" | grep -vE "mv -T \"\\\$STAGE\" \"\\\$PROBE_PKG\""' "$(grep -nE "^[^#]*\b(rm|mv)\b" "$S")"
t "sh: 片付けは batch mode の BoxpUploadPrep.Cleanup に持ち主を渡して行う" 'grep -q -- "-executeMethod BoxpUploadPrep.Cleanup -boxpPrepOwner" "$S"'

# ---- 通し（unity は偽物。前提をそろえ、最後の合否まで動かす）----
E="$TMP/e2e"; EB="$E/bin"; EP="$E/work/projects/p"; mkdir -p "$EB" "$E/home/.config/unity3d/Unity/licenses" "$EP/Assets/Scenes" "$EP/ProjectSettings" "$EP/Packages"
echo x > "$E/home/.config/unity3d/Unity/licenses/l.xml"
echo "m_EditorVersion: $EDITOR_VERSION" > "$EP/ProjectSettings/ProjectVersion.txt"
printf '  m_Name: "%s"\n' "$TARGET_NAME_ESC" > "$EP/Assets/Scenes/SampleScene.unity"
ES="$EP/Packages/com.vrchat.base/Editor/VRCSDK/ShaderCompilerPlugin/Plugins/Linux/x86_64"; mkdir -p "$ES"; echo x > "$ES/$PLUGIN_SO"
printf '#!/bin/sh\nexit 0\n' > "$EB/sleep"
printf '#!/bin/sh\nprintf "Avail\\n99999999999\\n"\n' > "$EB/df"
printf '#!/bin/sh\necho rw\n' > "$EB/findmnt"
chmod +x "$EB"/*
e2e() { # $1=id（環境変数 FAKE_NO_REMOVE は偽の unity へ）
  mkdir -p "$E/ops"; cp "$CS" "$E/ops/"; printf '%s\n' "$1" > "$E/ops/upload-prep-id"
  PATH="$EB:$PATH" HOME="$E/home" VRCHAT_UNITY_OPS_DIR="$E/ops" VRCHAT_UNITY_WORK="$E/work" UPLOAD_PREP_PROJECT="$EP" \
    UPLOAD_PREP_PROC="$TMP/proc-empty" DISPLAY= timeout 60 bash "$S" 2>&1
}
: > "$TMP/unity-calls.log"; out=$(e2e ok-1); SUM="$E/work/.ops/upload-prep/ok-1/summary.txt"
t "通し: 確認の Editor が自分で消し、checks ok、一時パッケージは無い（片付けの Editor は起動しない）" 'grep -q "^result: checks ok" "$SUM" && grep -qx "probe-package-gone: yes" "$SUM" && [ ! -e "$EP/Packages/jp.boxp.ops-probe" ] && grep -q "check: probe-cleanup: removed" "$SUM" && ! grep -q Cleanup "$TMP/unity-calls.log"' "$out$(cat "$SUM" 2>&1)"
out=$(FAKE_NO_REMOVE=1 e2e ng-1); SUM="$E/work/.ops/upload-prep/ng-1/summary.txt"
t "通し: 確認の Editor も片付けの Editor も消せなければ checks ok にしない（シェルは消さない）" '[ -e "$EP/Packages/jp.boxp.ops-probe" ] && ! grep -q "^result: checks ok" "$SUM" && grep -q "^result: failed: .*probe package not removed" "$SUM" && grep -qx "probe-package-gone: no" "$SUM" && grep -q "kept-not-removed" "$SUM"' "$out$(cat "$SUM" 2>&1)"
out=$(e2e none)
t "通し: 残った一時パッケージは次の起動の片付けの Editor が消し、result は failed のまま 1 行" '[ ! -e "$EP/Packages/jp.boxp.ops-probe" ] && [ "$(grep -c "^result: " "$SUM")" = 1 ] && grep -q "^result: failed" "$SUM"' "$out$(cat "$SUM" 2>&1)"
# 確認の Editor が開く前に本人が同じプロジェクトを開いていた（置いた後に開いた）: 確認の Editor は開けず不合格、パッケージは残る
bash "$TMP/owner.sh" "$EP" "$TMP/eo" >/dev/null 2>&1 </dev/null & EO=$!
for i in $(seq 100); do [ -e "$TMP/eo.held" ] && break; sleep 0.05; done
out=$(e2e ng-2); SUM="$E/work/.ops/upload-prep/ng-2/summary.txt"
t "通し: 本人の Editor が先に開いていれば確認も片付けも動かず、パッケージは残り checks ok にしない" '[ -e "$EP/Packages/jp.boxp.ops-probe" ] && grep -q "^result: failed" "$SUM" && grep -qx "probe-package-gone: no" "$SUM" && grep -q "kept-not-removed (editor did not run)" "$SUM"' "$out$(cat "$SUM" 2>&1)"
touch "$TMP/eo.stop"; wait "$EO" 2>/dev/null
out=$(e2e none)
t "通し: 本人が閉じた後の起動で消え、result は failed のまま 1 行" '[ ! -e "$EP/Packages/jp.boxp.ops-probe" ] && [ "$(grep -c "^result: " "$SUM")" = 1 ]' "$out$(cat "$SUM" 2>&1)"

# ---- 外したもの（BOXP-921 案 B）と呼ばないもの ----
t "sh: シーンを戻さない（scene-orig のコピーも取らない）" '! grep -nE "^[^#]*(scene-orig|scene_restore|post_check|(cp|mv)( -[a-zA-Z]+)* [^|]*\"\\\$(SCENE|2)\" *(\||&|;|$))" "$S"' "$(grep -nE "scene-orig|restore|SCENE" "$S")"
t "sh: Editor を残す・事後確認だけのモードが無い" '! grep -nE "^[^#]*(disown|ready for owner|POST_CHECK_ONLY|post-check-pending)" "$S"'
t "sh: プロジェクト単位の unity close を使わない" '! grep -nE "^[^#]*unity[^#]*close" "$S"'
t "sh: 一時パッケージは staging で組み立て mv で置く" 'grep -qE "^[^#]*mv [^|]*\"\\\$STAGE\" \"\\\$PROBE_PKG\"" "$S" && ! grep -nE "^[^#]*(mkdir -p|cat >) *\"\\\$PROBE_PKG" "$S"'
t "sh: 依頼ファイルを置かない・画面付きの起動（unity open）を使わない" '! grep -nE "BoxpUploadPrep\.request|unity --non-interactive open" "$S"'
t "sh: batch mode（unity run -executeMethod BoxpUploadPrep.Batch）で動かす" 'grep -q "unity --non-interactive run" "$S" && grep -q -- "-executeMethod BoxpUploadPrep.Batch" "$S"'
t "sh: upload-guard を置かない" '! grep -n "upload-guard" "$S"'
t "sh: PVC 外へ送らない" '! grep -nE "^[^#]*\b(curl|wget|scp|rsync|nc|ssh)\b" "$S"'
t "sh: VRChat の Cookie・認証情報を読まない" '! grep -nE "^[^#]*(Cookie|authcookie|twoFactor|EditorPrefs)" "$S" | grep -v "grep -viE"'
t "cs がある" '[ -f "$CS" ]'
t "cs: 評価の前に SDK 公開の AvatarPerformanceStats.Initialize だけを呼び perf-init を記録する（ConfigureSettings・SetOnlineMode・RemoteConfig は呼ばない）" 'grep -q "\"Initialize\"" "$CS" && grep -q "W(\"perf-init\"" "$CS" && ! grep -nE "ConfigureSettings|SetOnlineMode|RemoteConfig" "$CS"'
t "cs: SDK パネルを開かない（ExecuteMenuItem・ShowControlPanel なし）" '! grep -nE "ExecuteMenuItem|Show Control Panel|GetWindow|CreateWindow|ShowUtility" "$CS"'
t "cs: build guard・Builder 選択・見張りが無い" '! grep -nE "IVRCSDKPreprocessAvatarCallback|SelectAvatar|_selectedAvatar|EditorApplication\.update" "$CS"'
t "cs: Build/BuildAndUpload/Upload を呼ばない" '! grep -nE "BuildAndUpload|GetMethod\(\"Build|\.Upload[A-Za-z]*\(|TryGetBuilder" "$CS"'
t "cs: ログイン・同意を操作しない" '! grep -nE "Login\(|SignIn|CopyrightAgreement|APIUser\.Log|AuthTokenCookie|InitAccount" "$CS"'
t "cs: シーンを保存しない" '! grep -nE "SaveScene|SaveOpenScenes|SaveCurrentModifiedScenes|MarkSceneDirty|SaveAssets" "$CS"'
t "cs: 書き換えない（SetPlatformOverrides・ClearPlatformOverrides・名前・公開設定）" '! grep -nE "SetPlatformOverrides|ClearPlatformOverrides|releaseStatus|\.description *=[^=]|\.name *=[^=]|SetValue\(" "$CS"'
t "cs: Per-Platform Override を SDK 公開の GetPlatformOverrides で読む" 'grep -q "VRC.SDK3A.Editor.PerPlatformOverrides" "$CS" && grep -q "\"GetPlatformOverrides\"" "$CS" && grep -q "\"platform-overrides\"" "$CS"'
t "cs: プラグインを自プロセスで dlopen し maps を確かめる（関数は呼ばない）" 'grep -q "dlopen" "$CS" && grep -q "/proc/self/maps" "$CS" && grep -q "shader-plugin-self" "$CS" && ! grep -nE "dlsym" "$CS"'
t "cs: 起動時に自動で動く処理が無い（-executeMethod の Batch だけ）" '! grep -nE "InitializeOnLoad|DidReloadScripts|delayCall|InitializeOnEnterPlayMode" "$CS" && grep -q "public static void Batch()" "$CS"'
t "cs: batch mode・SDK パネル無し・ログイン状態（2 回）を記録する" 'grep -q "Application.isBatchMode" "$CS" && grep -q "W(\"sdk-panel\"" "$CS" && [ "$(grep -c "W(\"logged-in\"" "$CS")" = 2 ]'
t "cs: done を書いて必ず Exit する（Exit は 1 か所）" 'grep -q "\"done\"" "$CS" && [ "$(grep -c "EditorApplication.Exit(" "$CS")" = 1 ]'
t "cs: 片付け Cleanup は -executeMethod でだけ動き、持ち主が -boxpPrepOwner と一致するときだけ Directory.Move してから消す" 'grep -q "public static void Cleanup()" "$CS" && grep -q "\"-boxpPrepOwner\"" "$CS" && grep -q "\.upload-prep-owner" "$CS" && grep -q "Directory.Move(" "$CS" && grep -q "W(\"probe-cleanup\"" "$CS"'
t "cs: Batch も終了直前に同じ片付け（RemoveProbePackage）を呼ぶ（2 か所: Batch と Cleanup）" '[ "$(grep -c "RemoveProbePackage(Arg(\"-boxpPrepOwner\"))" "$CS")" = 2 ]'
t "sh: 確認の Editor にも持ち主を渡す" 'grep -q -- "-executeMethod BoxpUploadPrep.Batch .*-boxpPrepOwner" "$S"'

[ "$fail" = 0 ] && echo "all ok" || { echo "some FAILED"; exit 1; }
