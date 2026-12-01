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
