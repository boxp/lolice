#!/bin/bash
# cli-build.sh の要約に disk 行が付くか（termination-log の親ディレクトリが書けないとき）
set -u
S="${1:-$(dirname "$0")/../../argoproj/vrchat-unity/ops/cli-build.sh}"; T=$(mktemp -d); mkdir -p $T/ops $T/work/.ops/intake/x $T/home $T/dev
echo none > $T/ops/cli-build-id; echo "result: ok" > $T/work/.ops/intake/x/summary.txt
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
grep -q '^disk: ' $T/dev/termination-log && grep -q '^result: ok' $T/dev/termination-log && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T

# BOXP-884 TD-03: home-editor-prune の要約が termination message の先頭に出るか
T=$(mktemp -d); mkdir -p $T/ops $T/work $T/home/Unity/Hub/Editor/2022.3.22f1/Editor $T/opt/unity/Editor $T/dev
printf '#!/bin/sh\n' > $T/opt/unity/Editor/Unity; chmod +x $T/opt/unity/Editor/Unity
: > $T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity
echo none > $T/ops/cli-build-id; echo prune-t > $T/ops/home-editor-prune-id
cp "$(dirname "$S")/home-editor-prune.sh" $T/ops/
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home OPT_UNITY=$T/opt/unity TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
head -n1 $T/dev/termination-log | grep -q '^home-editor-prune\[prune-t\]' && grep -q '^result: ok' $T/dev/termination-log \
  && [ ! -e $T/home/Unity/Hub/Editor/2022.3.22f1 ] && [ "$(wc -c < $T/dev/termination-log)" -lt 4096 ] && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T

# BOXP-884 TD-05: project-import の要約が intake・sdk-probe より新しければ、その result 行が termination message に出るか
S="${1:-$(dirname "$0")/../../argoproj/vrchat-unity/ops/cli-build.sh}"
T=$(mktemp -d); mkdir -p $T/ops $T/work/.ops/intake/x $T/work/.ops/project-import/import-t $T/home $T/dev
echo none > $T/ops/cli-build-id; echo "result: ok" > $T/work/.ops/intake/x/summary.txt; touch -d '1 hour ago' $T/work/.ops/intake/x/summary.txt
printf 'project-import[import-t]: start\n  batch: compile-failed: False\nbatch: rc=0 1200s\nresult: ok-with-warnings (missing scripts 2)\n' > $T/work/.ops/project-import/import-t/summary.txt
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
grep -q '^project-import\[import-t\]: last summary' $T/dev/termination-log && grep -q '^result: ok-with-warnings (missing scripts 2)$' $T/dev/termination-log \
  && grep -q '^batch: rc=0 1200s$' $T/dev/termination-log && ! grep -q '^intake\[' $T/dev/termination-log && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T

# BOXP-915: avatar-build の要約が project-import より新しければ、その result・build 行が termination message に出るか
S="${1:-$(dirname "$0")/../../argoproj/vrchat-unity/ops/cli-build.sh}"
T=$(mktemp -d); mkdir -p $T/ops $T/work/.ops/project-import/import-t $T/work/.ops/avatar-build/ab-t $T/home $T/dev
echo none > $T/ops/cli-build-id
echo "result: ok" > $T/work/.ops/project-import/import-t/summary.txt; touch -d '1 hour ago' $T/work/.ops/project-import/import-t/summary.txt
{ echo 'avatar-build[ab-t]: start'; for i in $(seq 1 60); do echo "  +${i}0s progress line padding padding padding padding"; done
  printf '  gui: target-matches: 1\n  gui: build: ok\n  gui: build-artifact: <project>/Temp/a.vrca 123 bytes\n  gui: logged-in: False\ngui: rc=0 900s\ntotal: 1200s end=x\nresult: ok (Windows 向けビルド成功)\n'; } > $T/work/.ops/avatar-build/ab-t/summary.txt
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
grep -q '^avatar-build\[ab-t\]: last summary' $T/dev/termination-log && grep -q '^result: ok (Windows' $T/dev/termination-log \
  && grep -q '^  gui: build-artifact: <project>/Temp/a.vrca 123 bytes$' $T/dev/termination-log && grep -q '^  gui: build: ok$' $T/dev/termination-log \
  && ! grep -q '^project-import\[' $T/dev/termination-log && [ "$(wc -c < $T/dev/termination-log)" -lt 4096 ] && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T

# BOXP-920（BOXP-921 案 B）: upload-prep の要約が最新なら、その要点（result・platform-overrides・perf・editor-closed）が出て、
# init はシーンに触れない（自動復元なし）
S="${1:-$(dirname "$0")/../../argoproj/vrchat-unity/ops/cli-build.sh}"
OD="$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/ops" && pwd)"
T=$(mktemp -d); mkdir -p $T/ops $T/work/.ops/avatar-build/ab-t $T/work/.ops/upload-prep/prep-t $T/work/projects/vrchat_9-Migrated-Migrated/Assets/Scenes $T/home $T/dev
echo none > $T/ops/cli-build-id; echo prep-t > $T/ops/upload-prep-id
cp "$OD/upload-prep.sh" "$OD/avatar-build.sh" $T/ops/ 2>/dev/null
SC=$T/work/projects/vrchat_9-Migrated-Migrated/Assets/Scenes/SampleScene.unity
echo orig > $SC
echo "scene: sha256=$(sha256sum < $SC | cut -c1-64)" > $T/work/.ops/upload-prep/prep-t/scene-sha256
echo "result: ok" > $T/work/.ops/avatar-build/ab-t/summary.txt; touch -d '1 hour ago' $T/work/.ops/avatar-build/ab-t/summary.txt
printf '  check: perf-overall: VeryPoor\n  check: platform-overrides: none\neditor-closed: yes\nshader-plugin: clean self=dlopen=ok mapped=True\nresult: checks ok (Editor は閉じた)\n' > $T/work/.ops/upload-prep/prep-t/summary.txt
echo changed > $SC
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
grep -q '^upload-prep\[prep-t\]: last summary' $T/dev/termination-log && grep -q '^result: checks ok' $T/dev/termination-log \
  && grep -q '^  check: perf-overall: VeryPoor' $T/dev/termination-log && grep -q '^  check: platform-overrides: none' $T/dev/termination-log \
  && grep -q '^editor-closed: yes' $T/dev/termination-log && [ "$(cat $SC)" = changed ] && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T
