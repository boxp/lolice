#!/bin/bash
# summarize.sh の試験。期待値は仕様（資格情報を含み得る行を出さない・標準出力に出さない・4KiB 以内・件数）から決めた。
set -u
H="$(cd "$(dirname "$0")" && pwd)"; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fail=0; ok() { echo "ok: $1"; }; ng() { echo "FAIL: $1"; fail=1; }
cat > "$T/Editor.log" <<'L'
COMMAND LINE ARGUMENTS:
-projectpath /work/projects/p -useHub -hubIPC -cloudEnvironment production -hubSessionId 0123456789abcdef0123456789abcdef
Initialize engine version: 2022.3.22f1
OpenGL:
    Renderer:      llvmpipe (LLVM 15.0.7, 256 bits)
Asset Pipeline Refresh (id=abc): Total: 12.345 seconds - Initiated by RefreshV2(NoUpdateAssetOptions)
Domain Reload Profiling: 45678ms
[API] Logged in as SecretPersonName
VRChat authcookie_0123456789abcdef0123456789abcdef saved
Mail me at someone@example.com please
[VRCSDK] Error logging in: "Invalid Username/Email or Password"
NullReferenceException: Object reference not set to an instance of an object
VRC.SDKBase.Editor.VRCSdkControlPanel.OnGUI () (at ./Packages/x.cs:10)
UnityEditor.HostView.InvokeOnGUI (UnityEngine.Rect onGUIPosition) [0x00000] in <00>:0
NullReferenceException: Object reference not set to an instance of an object
VRC.SDKBase.Editor.VRCSdkControlPanel.OnGUI () (at ./Packages/x.cs:10)
UnityEditor.HostView.InvokeOnGUI (UnityEngine.Rect onGUIPosition) [0x00000] in <00>:0
GUI Error: Invalid GUILayout state in VRCSdkControlPanel view. Verify that all layout Begin/End calls match
bearer abcdef
Refresh completed in 0.5 seconds.
-force-vulkan
[Vulkan init] extensions: count=12
Vulkan: physical device lavapipe is a CPU device, skipping
Vulkan: no suitable device, falling back to OpenGLCore
last line here
L
cat > "$T/crash.log" <<'L'
Initialize engine version: 2022.3.22f1
    Renderer:      Mesa Intel(R) Graphics (ADL-N)
    Vendor:        Intel
    Version:       4.6 (Core Profile) Mesa 23.2.1
[VGL] WARNING: something
Start importing Assets/x.png
[API] Logged in as SecretPersonName
Received signal SIGSEGV
Obtained 3 stack frames
#0  0x00007f0000001234 in glXSwapBuffers
#1  0x00007f0000005678 in libvglfaker.so
#2  0x00007f0000009abc in GfxDeviceGLES::PresentFrame
authcookie_0123456789abcdef0123456789abcdef
Application will terminate with return code 1
L
printf "Initialize engine version: 2022.3.22f1\nCleanup mono\n" > "$T/clean.log"
for i in $(seq 1 300); do echo "Exception$i: filler line number $i with VRCSdkControlPanel OnGUI GUILayout"; done >> "$T/big.log"
cat "$T/Editor.log" >> "$T/big.log"
so=$(bash "$H/summarize.sh" "$T/Editor.log" "$T/out"); out=$(cat "$T/out")
[ -z "$so" ] && ok "stdout empty" || ng "stdout not empty"
for s in SecretPersonName someone@example authcookie 0123456789abcdef0123456789abcdef bearer "Invalid Username" hubSessionId /home/unity; do
  grep -qF "$s" "$T/out" && ng "leaked: $s" || ok "not leaked: $s"
done
echo "$out" | grep -q '^count: exception=2 nullref=2 ' && ok "counts" || ng "counts"
echo "$out" | grep -q 'gfx=' && echo "$out" | grep -q 'llvmpipe' && ok "gfx line" || ng "gfx line"
echo "$out" | grep -q '45.7s L7' && ok "domain reload duration top" || ng "duration"
echo "$out" | grep -q '12.3s L6' && ok "refresh duration" || ng "refresh duration"
echo "$out" | grep -q '2x L13-16 VRC.SDKBase.Editor.VRCSdkControlPanel.OnGUI' && ok "exception frames" || ng "exception frames"
echo "$out" | grep -q 'dropped-sensitive-lines: [1-9]' && ok "dropped count" || ng "dropped count"
echo "$out" | grep -q "GUI Error: Invalid GUILayout state" && ok "gui error kept" || ng "gui error kept"
echo "$out" | grep -q 'last line here' && ok "tail" || ng "tail"
echo "$out" | grep -qx "args: force-vulkan=1 force-glcore=0 force-opengl=0 force-gles=0" && ok "args graphics flags" || ng "args graphics flags"
echo "$out" | grep -q "^vulkan (top 8):" && echo "$out" | grep -q "1x L[0-9-]* Vulkan: no suitable device, falling back to OpenGLCore" && ok "vulkan lines" || ng "vulkan lines"
awk "/^vulkan \(top 8\):/{v=1} /^durations/{d=1} v&&!d{print \"x\"}" "$T/out" | grep -q x && ok "vulkan before durations" || ng "vulkan before durations"
bash "$H/summarize.sh" "$T/big.log" "$T/out2" >/dev/null; [ "$(wc -c < "$T/out2")" -le 4000 ] && ok "size<=4000" || ng "size"
bash "$H/summarize.sh" "$T/missing.log" "$T/out3"; grep -qx 'result: no-log' "$T/out3" && ok "no-log" || ng "no-log"
bash "$H/summarize.sh" "$T/crash.log" "$T/oc"; oc=$(cat "$T/oc")
echo "$oc" | grep -qx "crash: signal=1 frames=1 vgl=1 terminate=1 cleanexit=0" && ok "crash counts" || ng "crash counts"
echo "$oc" | grep -q "^  .*Received signal SIGSEGV" && echo "$oc" | grep -q "libvglfaker.so" && echo "$oc" | grep -q "GfxDeviceGLES::PresentFrame" && ok "crash excerpt" || ng "crash excerpt"
echo "$oc" | grep -q "SecretPersonName\|authcookie" && ng "crash leaked" || ok "crash not leaked"
echo "$oc" | grep -q "^renderer:" && echo "$oc" | grep -q "Renderer: *Mesa Intel(R) Graphics (ADL-N)" && ok "renderer" || ng "renderer"
awk "/^crash-excerpt/{c=1} /^vulkan/{if(!c) print \"x\"}" "$T/oc" | grep -q x && ng "crash after vulkan" || ok "crash before vulkan"
bash "$H/summarize.sh" "$T/clean.log" "$T/ocl"
grep -qx "crash: signal=0 frames=0 vgl=0 terminate=0 cleanexit=1" "$T/ocl" && grep -qx "crash-excerpt: none" "$T/ocl" && ok "clean exit" || ng "clean exit"
[ $fail = 0 ] && echo "all ok" || { echo "FAILED"; exit 1; }
