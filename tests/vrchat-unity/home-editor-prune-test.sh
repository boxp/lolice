#!/bin/bash
# home-editor-prune.sh の判定を仕様（vault Projects/vrchat-avatar-on-lolice/home-editor-prune-spec.md の「例」）どおりか確かめる。
# 撤去版 6000.6.11f1（BOXP-884 CD-04）、現用版 2022.3.22f1（/opt/unity）。
set -u
S="${1:-$(cd "$(dirname "$0")" && pwd)/../../argoproj/vrchat-unity/ops/home-editor-prune.sh}"
X=6000.6.11f1   # 撤去版
C=2022.3.22f1   # 現用版
fail=0
setup() {
  T=$(mktemp -d); mkdir -p "$T/ops" "$T/work" "$T/home/.vrchat-unity/editors" "$T/opt/unity/Editor" "$T/home/.config/unity3d/Unity/licenses"
  printf '#!/bin/sh\n' > "$T/opt/unity/Editor/Unity"; chmod +x "$T/opt/unity/Editor/Unity"
  echo lic > "$T/home/.config/unity3d/Unity/licenses/a.xml"
  ln -s "$T/opt/unity" "$T/home/.vrchat-unity/editors/$C"
  echo "${1:-prune-1}" > "$T/ops/home-editor-prune-id"
}
dup() { mkdir -p "$T/home/Unity/Hub/Editor/$1/Editor"; head -c 100000 /dev/zero > "$T/home/Unity/Hub/Editor/$1/Editor/Unity"; }
run() { VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home OPT_UNITY=$T/opt/unity bash "$S" >/dev/null 2>&1; SUM=$(cat "$T"/work/.ops/home-editor-prune/"$(cat "$T/ops/home-editor-prune-id")"/summary.txt 2>/dev/null); }
check() { # name cond
  if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; printf '%s\n' "$SUM" | sed 's/^/     | /'; fail=1; fi
  rm -rf "$T"
}

setup none; dup $X; run
check "id none: 何もしない" '[ -z "$SUM" ] && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

setup; dup $X; run
check "撤去版を消して ok" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && grep -q "version=$X" <<<"$SUM" && grep -q "^removed: $X " <<<"$SUM" && grep -q "^freed: " <<<"$SUM" && grep -qE "^cd01: (met|not-met)" <<<"$SUM" && grep -q "^license: unchanged" <<<"$SUM" && grep -q "^opt-unity: ok" <<<"$SUM" && grep -q "^editor-link: ok" <<<"$SUM" && [ -f "$T/home/.config/unity3d/Unity/licenses/a.xml" ] && [ -x "$T/opt/unity/Editor/Unity" ] && [ "$(readlink "$T/home/.vrchat-unity/editors/$C")" = "$T/opt/unity" ]'

setup; mkdir -p "$T/home/Unity/Hub"; ln -s "$T/opt/unity" "$T/home/Unity/Hub/Editor"; run
check "対象がリンク: refused" 'grep -q "^result: refused: target is symlink" <<<"$SUM" && [ -x "$T/opt/unity/Editor/Unity" ]'

setup; dup $X; dup $C; ln -sfn "$T/home/Unity/Hub/Editor/$C" "$T/home/.vrchat-unity/editors/$C"; run
check "現用版リンクが対象を指す: refused" 'grep -q "^result: refused: editor link points into target" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

setup; dup $X; mkdir -p "$T/home/x"; ln -s "$T/home/Unity/Hub/Editor/$X/Editor" "$T/home/x/e"; run
check "HOME 内の別リンクが対象を指す: refused" 'grep -q "^result: refused: symlink into target" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

setup; dup $X; echo x > "$T/home/Unity/Hub/Editor/$X/Unity_lic.ulf"; run
check "ライセンスらしいファイル: refused" 'grep -q "^result: refused: license-like file in target" <<<"$SUM" && grep -q "^license-like: Unity_lic.ulf 2 not-shipped$" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/Unity_lic.ulf" ]'

setup; dup $X; echo x > "$T/home/Unity/Hub/Editor/$X/UnityEntitlementLicense.xml"; run
check "UnityEntitlementLicense.xml（同梱でない）: refused" 'grep -q "^result: refused: license-like file in target" <<<"$SUM" && grep -q "^license-like: UnityEntitlementLicense.xml 2 not-shipped$" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/UnityEntitlementLicense.xml" ]'

setup; dup $X; mkdir -p "$T/home/Unity/Hub/Editor/$X/Editor/Data/x" "$T/opt/unity/Editor/Data/x"; echo x > "$T/home/Unity/Hub/Editor/$X/Editor/Data/x/Unity_lic.ulf"; echo x > "$T/opt/unity/Editor/Data/x/Unity_lic.ulf"; run
check "同梱の Unity_lic.ulf（/opt/unity にも同じ相対パス）: 消して ok" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && grep -q "^license-like: Editor/Data/x/Unity_lic.ulf 2 shipped$" <<<"$SUM" && [ -f "$T/opt/unity/Editor/Data/x/Unity_lic.ulf" ]'

setup; dup $X; P=Editor/Data/Resources/PackageManager/Diagnostics; mkdir -p "$T/home/Unity/Hub/Editor/$X/$P" "$T/opt/unity/$P"; echo "{}" > "$T/home/Unity/Hub/Editor/$X/$P/unity_license.json"; echo "{}" > "$T/opt/unity/$P/unity_license.json"; run
check "同梱の unity_license.json: 該当しない・消して ok" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && ! grep -q "^license-like:" <<<"$SUM" && [ -f "$T/opt/unity/$P/unity_license.json" ]'

setup; dup $X; P=Editor/Data/PlaybackEngines/WebGLSupport/BuildTools; mkdir -p "$T/home/Unity/Hub/Editor/$X/$P/uglify-js" "$T/home/Unity/Hub/Editor/$X/$P/websockify"; echo "{}" > "$T/home/Unity/Hub/Editor/$X/$P/uglify-js/unity_license.json"; echo "{}" > "$T/home/Unity/Hub/Editor/$X/$P/websockify/unity_license.json"; run
check "WebGL の第三者 unity_license.json（/opt/unity に無い）: 該当しない・消して ok" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && ! grep -q "^license-like:" <<<"$SUM"'

setup; dup $C; run
check "現用版と同名だけ: refused target version missing" 'grep -q "^result: refused: target version missing" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$C/Editor/Unity" ] && grep -q "^kept: $C" <<<"$SUM"'

setup; dup $X; dup $C; echo partial > "$T/home/Unity/Hub/Editor/dl.tmp"; run
check "撤去版だけ消し他は残す" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && [ -f "$T/home/Unity/Hub/Editor/$C/Editor/Unity" ] && [ -f "$T/home/Unity/Hub/Editor/dl.tmp" ] && grep -q "^kept: $C" <<<"$SUM" && grep -q "^kept: dl.tmp" <<<"$SUM"'

setup; dup $X; rm -rf "$T/opt/unity/Editor"; run
check "現用 Editor が無い: refused" 'grep -q "^result: refused: current editor missing" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

setup; dup $X; (cd "$T/home/Unity/Hub/Editor/$X/Editor" && exec sleep 20) & bp=$!; sleep 0.3; run; kill $bp 2>/dev/null; wait $bp 2>/dev/null
check "対象を使うプロセスがある: refused" 'grep -q "^result: refused: in use" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

setup; run
check "対象が無い: refused" 'grep -q "^result: refused: target missing" <<<"$SUM"'

setup; dup $C; T2=$(mktemp -d); sed "s/^PRUNE_VERSION=.*/PRUNE_VERSION=$C/" "$S" > "$T2/p.sh"; S0=$S; S=$T2/p.sh; run; S=$S0; rm -rf "$T2"
check "撤去版=現用版: refused target is current version" 'grep -q "^result: refused: target is current version" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/$C/Editor/Unity" ]'

setup; dup $X; run; rm -rf "$T/home/Unity"; dup $X; run
check "同じ id は再実行しない" '[ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ] && [ "$(grep -c "^result: " <<<"$SUM")" = 1 ]'

setup prune-20261201-1; mkdir -p "$T/work/.ops/home-editor-prune/prune-20261201-1"; printf 'result: refused: no duplicate editor\n' > "$T/work/.ops/home-editor-prune/prune-20261201-1/summary.txt"; echo prune-20261201-2 > "$T/ops/home-editor-prune-id"; dup $X; run
check "前回 id の refused が残っていても新しい id で動く" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/$X" ] && grep -q "no duplicate editor" "$T/work/.ops/home-editor-prune/prune-20261201-1/summary.txt"'

setup "bad id!"; dup $X; run
check "不正な id: 何もしない" '[ -z "$SUM" ] && [ -f "$T/home/Unity/Hub/Editor/$X/Editor/Unity" ]'

exit $fail
