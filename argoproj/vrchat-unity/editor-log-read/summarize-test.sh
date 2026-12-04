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
[ $fail = 0 ] && echo "all ok" || { echo "FAILED"; exit 1; }
