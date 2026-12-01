#!/bin/bash
# BOXP-884: ops/sdk-probe.sh の合否判定（batch_failures / gui_panel_failures / build_failures）の試験。
# 期待値は計画（docs/project_docs/BOXP-884/plan.md の出口）とレビュー指摘から決めたもので、実装の出力を写したものではない。
#   - batch は「終了コード 0・done・例外なし・SDK の型すべて found・サンプルのシーンとアクティブなアバター」のときだけ進む
#   - gui は「done・例外なし・パネルの窓が開いた」ときだけ panel 合格
#   - ok は「TryGetBuilder True・build: ok・Editor が成果物を確認・artifact/ に空でない .vrca」のときだけ
set -u
here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=/dev/null
. "$here/../../argoproj/vrchat-unity/ops/sdk-probe.sh"
set +e
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
fail=0
check() { # name expected(pass|fail) actual-output
  local got=pass; [ -n "$3" ] && got=fail
  if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1 (want $2, got: ${3:-<none>})"; fail=1; fi
}

BATCH_OK='mode: batch
type VRCSdkControlPanel: found
type VRC.SDK3A.Editor.IVRCSdkAvatarBuilderApi: found
type VRC.SDK3.Avatars.Components.VRCAvatarDescriptor: found
logged-in: False
sample-scene: opened=True roots=3
sample-avatar Robot: descriptor=VRCAvatarDescriptor pipeline-manager=True active=True
done: 2026-12-01T00:00:00Z'
printf '%s\n' "$BATCH_OK" > "$tmp/b-ok";                     check "batch all good" pass "$(batch_failures "$tmp/b-ok" 0)"
check "batch rc=1 with done (finding 1)" fail "$(batch_failures "$tmp/b-ok" 1)"
{ printf '%s\n' "$BATCH_OK" | sed '/^done/d'; echo 'exception: NullReferenceException'; echo 'done: x'; } > "$tmp/b-exc"
check "batch exception then done (finding 1)" fail "$(batch_failures "$tmp/b-exc" 0)"
printf '%s\n' "$BATCH_OK" | sed 's/^sample-scene: .*/sample-scene: MISSING Packages\/x.unity/; /^sample-avatar/d' > "$tmp/b-noscene"
check "batch sample scene missing" fail "$(batch_failures "$tmp/b-noscene" 0)"
printf '%s\n' "$BATCH_OK" | sed 's/^sample-avatar .*/sample-avatar: none found/' > "$tmp/b-noav"
check "batch no sample avatar" fail "$(batch_failures "$tmp/b-noav" 0)"
printf '%s\n' "$BATCH_OK" | sed 's/^type VRCSdkControlPanel: found/type VRCSdkControlPanel: MISSING/' > "$tmp/b-type"
check "batch SDK type missing" fail "$(batch_failures "$tmp/b-type" 0)"
check "batch no result file" fail "$(batch_failures "$tmp/none" 0)"

GUI_OK='mode: gui
menu-show-control-panel: True
panel-window: open title=VRChat SDK size=500x700
logged-in: False
try-get-builder: True
build-target-avatar: Robot
build: ok
build-artifact: custom.vrca 123456 bytes
build-artifact-copied: yes
build-seconds: 40
done: 2026-12-01T00:00:00Z'
printf '%s\n' "$GUI_OK" > "$tmp/g-ok"; mkdir -p "$tmp/art"; head -c 100 /dev/urandom > "$tmp/art/custom.vrca"
check "gui panel ok" pass "$(gui_panel_failures "$tmp/g-ok")"
check "build ok with artifact" pass "$(build_failures "$tmp/g-ok" "$tmp/art")"
printf '%s\n' "$GUI_OK" | sed 's/^panel-window: .*/panel-window: not open after 180s/' > "$tmp/g-nopanel"
check "panel not open but build ok (finding 2)" fail "$(gui_panel_failures "$tmp/g-nopanel")"
check "build ok but artifact dir empty (finding 2)" fail "$(build_failures "$tmp/g-ok" "$tmp/empty")"
mkdir -p "$tmp/zero"; : > "$tmp/zero/custom.vrca"
check "build ok but artifact zero bytes (finding 2)" fail "$(build_failures "$tmp/g-ok" "$tmp/zero")"
printf '%s\n' "$GUI_OK" | sed 's/^build-artifact: .*/build-artifact: missing path=null/; /^build-artifact-copied/d' > "$tmp/g-miss"
check "build ok but editor saw no artifact (finding 2)" fail "$(build_failures "$tmp/g-miss" "$tmp/art")"
printf '%s\n' "$GUI_OK" | sed 's/^try-get-builder: .*/try-get-builder: False/; /^build/d' > "$tmp/g-nob"
check "TryGetBuilder false" fail "$(build_failures "$tmp/g-nob" "$tmp/art")"
{ printf '%s\n' "$GUI_OK" | sed '/^done/d'; echo 'tick-exception phase=2: InvalidCastException'; echo 'done: x'; } > "$tmp/g-exc"
check "gui tick exception" fail "$(gui_panel_failures "$tmp/g-exc")"
printf '%s\n' "$GUI_OK" | sed '/^done/d' > "$tmp/g-nodone"
check "gui no done" fail "$(gui_panel_failures "$tmp/g-nodone")"
exit $fail
