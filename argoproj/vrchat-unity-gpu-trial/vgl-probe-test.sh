#!/bin/bash
# vgl_probe.py の試験。期待値は仕様（Obsidian Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §5.2）から決めた。
set -u
H="$(cd "$(dirname "$0")" && pwd)"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fail=0; ok() { echo "ok: $1"; }; ng() { echo "FAIL: $1"; fail=1; }
judge() { python3 -I -c 'import sys; sys.path.insert(0,sys.argv[1]); import vgl_probe; print(vgl_probe.judge(sys.argv[2]))' "$H" "$1"; }
check() { local got; got=$(judge "$2" 2>&1); [ "$got" = "$3" ] && ok "$1" || ng "$1 (got '$got' want '$3')"; }
check "Intel の名前なら vgl-ok"        "Mesa Intel(R) Graphics (ADL-N)" vgl-ok
check "llvmpipe なら vgl-none"         "llvmpipe (LLVM 15.0.7, 256 bits)" vgl-none
check "Intel でも llvmpipe 混じりは none" "Intel llvmpipe" vgl-none
check "error 行は vgl-none"            "error:timeout" vgl-none
check "空は vgl-none"                  "" vgl-none
check "Intel 以外は vgl-none"          "AMD Radeon" vgl-none
# glxinfo -B の出力から行を取り出す
pick() { python3 -I -c 'import sys; sys.path.insert(0,sys.argv[1]); import vgl_probe; print(vgl_probe.pick(sys.argv[2], sys.argv[3]))' "$H" "$1" "$2"; }
OUT=$'name of display: :99\nOpenGL vendor string: Intel\nOpenGL renderer string: Mesa Intel(R) Graphics (ADL-N)\nOpenGL core profile version string: 4.6 (Core Profile) Mesa 23.2.1\n'
[ "$(pick "$OUT" 'OpenGL renderer string')" = "Mesa Intel(R) Graphics (ADL-N)" ] && ok "renderer を取り出す" || ng "renderer 取り出し"
[ "$(pick "$OUT" 'OpenGL core profile version string')" = "4.6 (Core Profile) Mesa 23.2.1" ] && ok "version を取り出す" || ng "version 取り出し"
[ "$(pick "nothing" 'OpenGL renderer string')" = "error:no-line" ] && ok "行が無ければ error:no-line" || ng "行なし"
# 例外: Xvfb も glxinfo も無い環境でも落ちずに全行を出し、標準出力には何も出さない
out="$T/msg"; so=$(cd "$T" && VGL_PROBE_XVFB=/nonexistent VGL_PROBE_BIN=/nonexistent python3 -I "$H/vgl_probe.py" "$out" 2>/dev/null); rc=$?
[ $rc -eq 0 ] && ok "例外時も rc=0" || ng "例外時 rc=$rc"
[ -z "$so" ] && ok "標準出力は空" || ng "標準出力に出た: $so"
for k in plain-glx-renderer: vgl-glx-renderer: vgl-glx-version: result:; do grep -q "^$k" "$out" 2>/dev/null && ok "行 $k あり" || ng "行 $k なし"; done
grep -q '^vgl-glx-renderer: error:' "$out" 2>/dev/null && ok "失敗行は error:" || ng "失敗行: $(grep vgl-glx-renderer "$out" 2>/dev/null)"
grep -q '^result: vgl-none$' "$out" 2>/dev/null && ok "例外時は vgl-none" || ng "例外時の result: $(grep result "$out" 2>/dev/null)"
[ "$(wc -c < "$out" 2>/dev/null || echo 99999)" -le 4096 ] && ok "4KiB 以内" || ng "4KiB 超"
# EGL デバイス指定（仕様 §5.2 の訂正）: render ノードではなく同じ GPU の primary ノードを渡す
dev() { python3 -I -c 'import sys; sys.path.insert(0,sys.argv[1]); import vgl_probe; print(vgl_probe.egl_device(sys.argv[2], sys.argv[3]))' "$H" "$1" "$2"; }
S="$T/sys"; D="$T/dev"; mkdir -p "$S/renderD128/device/drm/card0" "$S/renderD128/device/drm/renderD128" "$D"; : > "$D/card0"
[ "$(dev "$S" "$D")" = "$D/card0" ] && ok "card0 があればそれを指定" || ng "card0 指定 (got $(dev "$S" "$D"))"
rm "$D/card0"; [ "$(dev "$S" "$D")" = "egl" ] && ok "コンテナに card が無ければ egl" || ng "card なし (got $(dev "$S" "$D"))"
[ "$(dev "$T/nosys" "$D")" = "egl" ] && ok "sysfs が読めなければ egl" || ng "sysfs なし"
[ "$(dev "$S" "$D")" != "/dev/dri/renderD128" ] && ok "render ノードは渡さない" || ng "render ノードを渡した"
grep -q '^vgl-device: ' "$out" 2>/dev/null && ok "行 vgl-device: あり" || ng "行 vgl-device: なし"
exit $fail
