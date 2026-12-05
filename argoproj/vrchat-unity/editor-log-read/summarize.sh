#!/bin/bash
# BOXP-920 TD-05（CD-07）: 本人が Hub から開いた Unity Editor の Editor.log を読み、描画が止まる場所の手がかりだけを
# 要約して終了メッセージ（/dev/termination-log、4KiB 以内）に書く。標準出力には何も出さない（Loki に入れない）。
# 読むのは引数の 1 ファイルだけ。資格情報を含み得る語の行は件数だけ数えて捨て、残りも伏せ字・短縮してから出す。
#   使い方: summarize.sh <Editor.log> [出力先]
set -u
LOG="${1:-/in/Editor.log}"
OUT="${2:-/dev/termination-log}"
MAX=4000
# 資格情報・個人を指し得る語。ここに当たる行は抜粋に出さない（件数だけ）。
SENS='token|password|passwd|cookie|bearer|secret|serial|session|credential|email|username|userid|user_id|usr_|auth|otp|2fa|two.?factor|verification|[^a-z]code[=: ]|log ?in|logged|sign ?in|account|license|entitlement|machinebinding|hubipc|cloudenvironment'
clean() {
  sed -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s#[A-Za-z]+://[^ "]*#<url>#g; s/[A-Za-z0-9_+/=-]{32,}/<long>/g; s#/home/unity#~#g; s/(avtr_[0-9a-f]{8})[0-9a-f-]+/\1…/g' \
    | tr -d '\r' | cut -c1-"${1:-110}"
}
cnt() { grep -cE "$1" "$LOG" 2>/dev/null || true; }
safe_lines() { grep -nE "$1" "$LOG" 2>/dev/null | grep -viE "$SENS"; }
# 一致した行を伏せ字・短縮してまとめ、多い順に「件数 最初の行番号-最後の行番号 本文」で出す。
top() {
  safe_lines "$1" | awk -F: '{n=$1; sub(/^[0-9]+:/, ""); print n "\t" $0}' \
    | { while IFS=$'\t' read -r n l; do printf '%s\t%s\n' "$n" "$(printf '%s' "$l" | clean 100)"; done; } \
    | awk -F'\t' '{k=$2; c[k]++; if(!(k in f)) f[k]=$1; la[k]=$1} END {for (k in c) printf "%d\t%d-%d\t%s\n", c[k], f[k], la[k], k}' \
    | sort -t$'\t' -k1,1nr | head -n "$2" | awk -F'\t' '{print "  " $1 "x L" $2 " " $3}'
}
{
  if [ ! -f "$LOG" ] || [ ! -r "$LOG" ]; then
    echo "result: no-log"
    exit 0
  fi
  now=$(date -u +%s); mt=$(stat -c %Y "$LOG")
  total=$(wc -l < "$LOG")
  echo "file: bytes=$(stat -c %s "$LOG") lines=$total mtime=$(date -u -d "@$mt" +%H:%M:%SZ) age=$((now - mt))s read=$(date -u +%H:%M:%SZ)"
  echo "sessions: $(cnt 'Initialize engine version') dropped-sensitive-lines: $(grep -ciE "$SENS" "$LOG" || true)"
  echo "count: exception=$(cnt 'Exception') nullref=$(cnt 'NullReferenceException') gui=$(cnt 'GUILayout|EndLayoutGroup|GUIClip|GUI Error|OnGUI') window=$(cnt 'EditorWindow|ContainerWindow|HostView|DockArea|Repaint') vrcsdk=$(cnt 'VRCSdkControlPanel|VRC\.|VRCSDK|\[API\]|VRChat') gfx=$(cnt 'llvmpipe|OpenGL|GfxDevice|GLX|Mesa|GL_|Vulkan') refresh=$(cnt 'Asset Pipeline Refresh|Refresh completed|Reloading assemblies|Domain Reload') fatal=$(cnt 'Assertion failed|Crash|SIGSEGV|Stack overflow|out of memory|Fatal|Aborting')"
  # BOXP-920 TD-10: Editor が開ききる前に終わる件。クラッシュ（シグナル・スタック）か自発的な終了かを分ける。4KiB で切られないよう前に置く。
  CRASH='Received signal|Caught fatal signal|SIG(SEGV|ABRT|BUS|ILL|FPE)|Application will terminate|Exiting without the bug reporter|terminate called'
  echo "crash: signal=$(cnt 'Received signal|Caught fatal signal|SIG(SEGV|ABRT|BUS|ILL|FPE)') frames=$(cnt 'Obtained [0-9]+ stack frames') vgl=$(cnt '\[VGL\]') terminate=$(cnt 'Application will terminate|Exiting without the bug reporter|terminate called') cleanexit=$(cnt 'Cleanup mono|Exiting batchmode|Application quit')"
  first=$(grep -nE "$CRASH" "$LOG" 2>/dev/null | head -n 1 | cut -d: -f1)
  if [ -n "$first" ]; then
    echo "crash-excerpt: L$first"
    tail -n +"$first" "$LOG" | head -n 14 | grep -viE "$SENS" | clean 100 | sed 's/^/  /'
  else
    echo "crash-excerpt: none"
  fi
  echo "renderer:"; top '^[[:space:]]*(Renderer|Vendor|Version):' 3
  # BOXP-920 TD-08: 起動引数のうち描画方式の旗だけを数える（引数の行そのものは資格情報を含み得るので出さない）。
  fl() { grep -cE "(^|[[:space:]])-$1([[:space:]]|\$)" "$LOG" 2>/dev/null || true; }
  echo "args: force-vulkan=$(fl force-vulkan) force-glcore=$(fl force-glcore) force-opengl=$(fl force-opengl) force-gles=$(fl 'force-gles[0-9]*')"
  echo "vulkan (top 8):"; top '[Vv]ulkan|VK_|vkCreate|ICD|lavapipe|[Ff]all(ing)? ?back|[Gg]raphics API|GfxDevice|Renderer:' 8
  # メインスレッドを止める処理の所要時間（Asset の更新・Domain Reload）。長い順に 4 件。
  echo "durations (top 4, line:value):"
  grep -noE 'Asset Pipeline Refresh[^:]*: Total: [0-9.]+ seconds|Refresh completed in [0-9.]+ seconds|Domain Reload Profiling: [0-9]+ms|Reloading assemblies[^0-9]*[0-9.]+ ?(ms|seconds)' "$LOG" 2>/dev/null \
    | awk -F: '{l=$1; s=$0; sub(/^[0-9]+:/, "", s); v=s; gsub(/[^0-9.]/, " ", v); split(v, a, " "); x=a[length(a)]+0; if (s ~ /ms/) x=x/1000; printf "%.1f\tL%s %s\n", x, l, s}' \
    | sort -t$'\t' -k1,1nr | head -n 4 | awk -F'\t' '{print "  " $1 "s " $2}' | clean 100
  echo "exceptions (first line + 2 frames, top 5):"
  awk 'BEGIN{IGNORECASE=1} /Exception/ {e=NR; print NR ":" $0; next} e && NR<=e+2 {print NR ":" $0}' "$LOG" 2>/dev/null \
    | grep -viE "$SENS" | sed -E 's/^([0-9]+):/\1\t/' \
    | { while IFS=$'\t' read -r n l; do printf '%s\t%s\n' "$n" "$(printf '%s' "$l" | clean 100)"; done; } \
    | awk -F'\t' '{k=$2; c[k]++; if(!(k in f)) f[k]=$1; la[k]=$1} END {for (k in c) printf "%d\t%d-%d\t%s\n", c[k], f[k], la[k], k}' \
    | sort -t$'\t' -k1,1nr | head -n 5 | awk -F'\t' '{print "  " $1 "x L" $2 " " $3}'
  echo "gui/window (top 5):"; top 'GUILayout|EndLayoutGroup|GUIClip|GUI Error|OnGUI|EditorWindow|ContainerWindow|HostView|DockArea|Repaint' 5
  echo "vrcsdk (top 5):"; top 'VRCSdkControlPanel|VRC\.|VRCSDK|\[API\]|VRChat' 5
  echo "gfx/fatal (top 4):"; top 'llvmpipe|OpenGL|GLX|Mesa|GL_|Assertion failed|Crash|SIGSEGV|Stack overflow|out of memory|Fatal|Aborting' 4
  echo "tail (last 8 non-sensitive):"
  tail -n 400 "$LOG" | grep -vE '^\s*$' | grep -viE "$SENS" | tail -n 8 | clean 100 | sed 's/^/  /'
} 2>/dev/null | head -c "$MAX" > "$OUT"
exit 0
