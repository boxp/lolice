#!/bin/bash
# cli-build.sh の要約に disk 行が付くか（termination-log の親ディレクトリが書けないとき）
set -u
S="${1:-$(dirname "$0")/../../argoproj/vrchat-unity/ops/cli-build.sh}"; T=$(mktemp -d); mkdir -p $T/ops $T/work/.ops/intake/x $T/home $T/dev
echo none > $T/ops/cli-build-id; echo "result: ok" > $T/work/.ops/intake/x/summary.txt
: > $T/dev/termination-log; chmod 555 $T/dev
VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home TERM_LOG=$T/dev/termination-log bash "$S" >/dev/null 2>&1
grep -q '^disk: ' $T/dev/termination-log && grep -q '^result: ok' $T/dev/termination-log && echo PASS || { echo FAIL; cat $T/dev/termination-log; }
chmod 755 $T/dev; rm -rf $T
