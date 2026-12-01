#!/bin/bash
# home-editor-prune.sh の判定を仕様（vault Projects/vrchat-avatar-on-lolice/home-editor-prune-spec.md の「例」）どおりか確かめる。
set -u
S="${1:-$(cd "$(dirname "$0")" && pwd)/../../argoproj/vrchat-unity/ops/home-editor-prune.sh}"
fail=0
setup() {
  T=$(mktemp -d); mkdir -p "$T/ops" "$T/work" "$T/home/.vrchat-unity/editors" "$T/opt/unity/Editor" "$T/home/.config/unity3d/Unity/licenses"
  printf '#!/bin/sh\n' > "$T/opt/unity/Editor/Unity"; chmod +x "$T/opt/unity/Editor/Unity"
  echo lic > "$T/home/.config/unity3d/Unity/licenses/a.xml"
  ln -s "$T/opt/unity" "$T/home/.vrchat-unity/editors/2022.3.22f1"
  echo "${1:-prune-1}" > "$T/ops/home-editor-prune-id"
}
dup() { mkdir -p "$T/home/Unity/Hub/Editor/$1/Editor"; head -c 100000 /dev/zero > "$T/home/Unity/Hub/Editor/$1/Editor/Unity"; }
run() { VRCHAT_UNITY_OPS_DIR=$T/ops VRCHAT_UNITY_WORK=$T/work HOME=$T/home OPT_UNITY=$T/opt/unity bash "$S" >/dev/null 2>&1; SUM=$(cat "$T"/work/.ops/home-editor-prune/*/summary.txt 2>/dev/null); }
check() { # name cond
  if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; printf '%s\n' "$SUM" | sed 's/^/     | /'; fail=1; fi
  rm -rf "$T"
}

setup none; dup 2022.3.22f1; run
check "id none: 何もしない" '[ -z "$SUM" ] && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

setup; dup 2022.3.22f1; run
check "重複を消して ok" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/2022.3.22f1" ] && grep -q "^freed: " <<<"$SUM" && grep -qE "^cd01: (met|not-met)" <<<"$SUM" && grep -q "^license: unchanged" <<<"$SUM" && grep -q "^opt-unity: ok" <<<"$SUM" && grep -q "^editor-link: ok" <<<"$SUM" && [ -f "$T/home/.config/unity3d/Unity/licenses/a.xml" ] && [ -x "$T/opt/unity/Editor/Unity" ]'

setup; mkdir -p "$T/home/Unity/Hub"; ln -s "$T/opt/unity" "$T/home/Unity/Hub/Editor"; run
check "対象がリンク: refused" 'grep -q "^result: refused: target is symlink" <<<"$SUM" && [ -x "$T/opt/unity/Editor/Unity" ]'

setup; dup 2022.3.22f1; ln -sfn "$T/home/Unity/Hub/Editor/2022.3.22f1" "$T/home/.vrchat-unity/editors/2022.3.22f1"; run
check "Editor リンクが対象を指す: refused" 'grep -q "^result: refused: editor link points into target" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

setup; dup 2022.3.22f1; mkdir -p "$T/home/x"; ln -s "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor" "$T/home/x/e"; run
check "HOME 内の別リンクが対象を指す: refused" 'grep -q "^result: refused: symlink into target" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

setup; dup 2022.3.22f1; echo x > "$T/home/Unity/Hub/Editor/2022.3.22f1/Unity_lic.ulf"; run
check "ライセンスらしいファイル: refused" 'grep -q "^result: refused: license-like file in target" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Unity_lic.ulf" ]'

setup; dup 2021.3.1f1; run
check "別の版だけ: refused no duplicate" 'grep -q "^result: refused: no duplicate editor" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2021.3.1f1/Editor/Unity" ]'

setup; dup 2022.3.22f1; dup 2021.3.1f1; echo partial > "$T/home/Unity/Hub/Editor/dl.tmp"; run
check "別の版とその他は残す" 'grep -q "^result: ok$" <<<"$SUM" && [ ! -e "$T/home/Unity/Hub/Editor/2022.3.22f1" ] && [ -f "$T/home/Unity/Hub/Editor/2021.3.1f1/Editor/Unity" ] && [ -f "$T/home/Unity/Hub/Editor/dl.tmp" ] && grep -q "^kept: 2021.3.1f1" <<<"$SUM" && grep -q "^kept: dl.tmp" <<<"$SUM"'

setup; dup 2022.3.22f1; rm -rf "$T/opt/unity/Editor"; run
check "現用 Editor が無い: refused" 'grep -q "^result: refused: current editor missing" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

setup; dup 2022.3.22f1; (cd "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor" && exec sleep 20) & bp=$!; sleep 0.3; run; kill $bp 2>/dev/null; wait $bp 2>/dev/null
check "対象を使うプロセスがある: refused" 'grep -q "^result: refused: in use" <<<"$SUM" && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

setup; run
check "対象が無い: refused" 'grep -q "^result: refused: target missing" <<<"$SUM"'

setup; dup 2022.3.22f1; run; rm -rf "$T/home/Unity"; dup 2022.3.22f1; run
check "同じ id は再実行しない" '[ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ] && [ "$(grep -c "^result: " <<<"$SUM")" = 1 ]'

setup "bad id!"; dup 2022.3.22f1; run
check "不正な id: 何もしない" '[ -z "$SUM" ] && [ -f "$T/home/Unity/Hub/Editor/2022.3.22f1/Editor/Unity" ]'

exit $fail
