#!/bin/bash
# probe.py の試験。期待値は仕様（Obsidian Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §2）から決めた。
set -u
H="$(cd "$(dirname "$0")" && pwd)"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fail=0; ok() { echo "ok: $1"; }; ng() { echo "FAIL: $1"; fail=1; }
judge() { python3 -I -c 'import sys,json; sys.path.insert(0,sys.argv[1]); import probe; a=json.loads(sys.argv[2]); print(probe.judge(*a))' "$H" "$1"; }
check() { local got; got=$(judge "$2" 2>&1); [ "$got" = "$3" ] && ok "$1" || ng "$1 (got '$got' want '$3')"; }
INTEL='[["Intel(R) Graphics (ADL-N)","integrated"],["llvmpipe (LLVM 15.0.7, 256 bits)","cpu"]]'
check "全部そろえば gpu-ok"            "[\"ok\", $INTEL, \"Mesa Intel(R) Graphics (ADL-N)\"]" gpu-ok
check "EGL が llvmpipe なら partial"   "[\"ok\", $INTEL, \"llvmpipe (LLVM 15.0.7, 256 bits)\"]" gpu-partial
check "Vulkan が cpu だけなら partial" '["ok", [["llvmpipe (LLVM 15.0.7, 256 bits)","cpu"]], "Mesa Intel(R) Graphics (ADL-N)"]' gpu-partial
check "integrated でも Intel 以外は数えない" '["ok", [["Other GPU","integrated"]], "Mesa Intel(R) Graphics (ADL-N)"]' gpu-partial
check "render ノードが開けなければ partial" "[\"perm(gid=110)\", $INTEL, \"Mesa Intel(R) Graphics (ADL-N)\"]" gpu-partial
check "何も無ければ gpu-none"          '["missing", [], "error:no libEGL"]' gpu-none
check "llvmpipe だけなら gpu-none"     '["missing", [["llvmpipe (LLVM 15.0.7, 256 bits)","cpu"]], "llvmpipe (LLVM 15.0.7, 256 bits)"]' gpu-none
# 例外: ライブラリも Xvfb も無い環境でも落ちずに全行を出し、標準出力には何も出さない
out="$T/msg"; so=$(cd "$T" && PROBE_XVFB=/nonexistent python3 -I "$H/probe.py" "$out" 2>/dev/null); rc=$?
[ $rc -eq 0 ] && ok "例外時も rc=0" || ng "例外時 rc=$rc"
[ -z "$so" ] && ok "標準出力は空" || ng "標準出力に出た: $so"
for k in dri: vk-devices: vk-xlib-present: egl-renderer: result:; do grep -q "^$k" "$out" 2>/dev/null && ok "行 $k あり" || ng "行 $k なし"; done
grep -q '^result: gpu-none$' "$out" 2>/dev/null && ok "例外時は gpu-none" || ng "例外時の result: $(grep result "$out" 2>/dev/null)"
[ "$(wc -c < "$out" 2>/dev/null || echo 99999)" -le 4096 ] && ok "4KiB 以内" || ng "4KiB 超"
exit $fail
