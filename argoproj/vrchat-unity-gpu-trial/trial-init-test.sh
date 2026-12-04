#!/bin/bash
# BOXP-920 CD-10（gpu-trial-spec.md §6.3）: trial-init.sh の判定を、偽の curl と一時ディレクトリで確かめる。
# 期待値は仕様 §6.3 の書式（trial-project: created|kept|failed:<理由>、package: <名前> sha256 ok|mismatch|download failed）。
set -u
here=$(cd "$(dirname "$0")" && pwd)
fail=0
ok() { echo "ok   $1"; }
ng() { echo "FAIL $1"; fail=1; }
t=$(mktemp -d); trap 'rm -rf "$t"' EXIT

# 偽の zip（中身は package.json だけ）と偽の curl（URL の末尾名で $FIX から写す。無ければ失敗）。
mkdir -p "$t/fix" "$t/bin"
for n in a b; do
  d=$(mktemp -d); printf '{"name":"com.x.%s","version":"1.0.0"}\n' "$n" > "$d/package.json"
  (cd "$d" && python3 -I -m zipfile -c "$t/fix/$n.zip" package.json); rm -rf "$d"
done
cat > "$t/bin/curl" <<'C'
#!/bin/bash
out=""; url=""
while [ $# -gt 0 ]; do case "$1" in -o) out=$2; shift 2;; -A|--retry|--max-time) shift 2;; -*) shift;; *) url=$1; shift;; esac; done
src="$FIX/${url##*/}"
[ -f "$src" ] || exit 22
cp "$src" "$out"
C
chmod +x "$t/bin/curl"
sa=$(sha256sum < "$t/fix/a.zip" | cut -d' ' -f1); sb=$(sha256sum < "$t/fix/b.zip" | cut -d' ' -f1)

run() { # $1=case dir, $2=pkgs
  mkdir -p "$1/work" "$1/home"
  FIX="$t/fix" PATH="$t/bin:$PATH" TRIAL_WORK="$1/work" TRIAL_HOME="$1/home" TRIAL_TERM="$1/term" \
    TRIAL_OPT_UNITY="$1/opt-unity" TRIAL_PKGS="$2" bash "$here/trial-init.sh" > "$1/out" 2>&1
  echo $? > "$1/rc"
}
has() { grep -qx -- "$2" "$1/term"; }

# 1. 初回: 2 つとも一致 → created、パッケージが Packages/<名前> に展開、ProjectVersion は 2022.3.22f1。
c="$t/c1"; run "$c" "com.x.a|https://h/a.zip|$sa
com.x.b|https://h/b.zip|$sb"
[ "$(cat "$c/rc")" = 0 ] && ok "c1 rc=0" || ng "c1 rc=$(cat "$c/rc")"
has "$c" "trial-project: created" && ok "c1 created" || ng "c1 created: $(cat "$c/term" 2>/dev/null)"
has "$c" "package: com.x.a sha256 ok" && has "$c" "package: com.x.b sha256 ok" && ok "c1 package ok lines" || ng "c1 package lines"
[ -f "$c/work/TrialProject/Packages/com.x.a/package.json" ] && ok "c1 unzipped" || ng "c1 unzipped"
grep -qx 'm_EditorVersion: 2022.3.22f1' "$c/work/TrialProject/ProjectSettings/ProjectVersion.txt" 2>/dev/null && ok "c1 version" || ng "c1 version"
jq -e '.dependencies["com.unity.ugui"] and .dependencies["com.unity.modules.ui"]' "$c/work/TrialProject/Packages/manifest.json" >/dev/null 2>&1 && ok "c1 manifest" || ng "c1 manifest"
# Unity 2022.3 の 3D テンプレートと同じ組み込みモジュール 31 個（仕様 §6.3）。SDK は imageconversion・unitywebrequesttexture などを直接使う。
missing=""
for m in ai androidjni animation assetbundle audio cloth director imageconversion imgui jsonserialize particlesystem physics physics2d screencapture terrain terrainphysics tilemap ui uielements umbra unityanalytics unitywebrequest unitywebrequestassetbundle unitywebrequestaudio unitywebrequesttexture unitywebrequestwww vehicles video vr wind xr; do
  jq -e --arg k "com.unity.modules.$m" '.dependencies[$k] == "1.0.0"' "$c/work/TrialProject/Packages/manifest.json" >/dev/null 2>&1 || missing="$missing $m"
done
[ -z "$missing" ] && ok "c1 manifest all builtin modules" || ng "c1 manifest missing:$missing"
jq -e '.locked' "$c/work/TrialProject/Packages/vpm-manifest.json" >/dev/null 2>&1 && ok "c1 vpm-manifest" || ng "c1 vpm-manifest"
[ ! -e "$c/work/.trial-staging" ] && ok "c1 staging removed" || ng "c1 staging left"
[ "$(readlink "$c/home/Unity/Hub/Editor/2022.3.22f1")" = "$c/opt-unity" ] && ok "c1 editor link" || ng "c1 editor link"
has "$c" "editor-link: ok" && ok "c1 editor-link line" || ng "c1 editor-link line"
grep -Eq '^[0-9a-f]{32}$' "$c/home/.vrchat-unity/machine-id" && grep -q '^machine-id: created sha256:' "$c/term" && ok "c1 machine-id created" || ng "c1 machine-id"
mid1=$(cat "$c/home/.vrchat-unity/machine-id")

# 2. 2 回目（同じ場所）: 何も作り直さない → kept、machine-id も kept で同じ値。
echo marker > "$c/work/TrialProject/Assets/marker"
run "$c" "com.x.a|https://h/a.zip|$sa"
has "$c" "trial-project: kept" && ok "c2 kept" || ng "c2 kept: $(cat "$c/term")"
[ -f "$c/work/TrialProject/Assets/marker" ] && ok "c2 untouched" || ng "c2 touched"
grep -q '^machine-id: kept sha256:' "$c/term" && [ "$(cat "$c/home/.vrchat-unity/machine-id")" = "$mid1" ] && ok "c2 machine-id kept" || ng "c2 machine-id"
! grep -q '^package:' "$c/term" && ok "c2 no download" || ng "c2 downloaded"

# 3. sha256 不一致 → mismatch・failed、プロジェクトは置かない。
c="$t/c3"; run "$c" "com.x.a|https://h/a.zip|$sa
com.x.b|https://h/b.zip|0000000000000000000000000000000000000000000000000000000000000000"
[ "$(cat "$c/rc")" = 0 ] && ok "c3 rc=0" || ng "c3 rc"
has "$c" "package: com.x.b sha256 mismatch" && ok "c3 mismatch line" || ng "c3 mismatch line: $(cat "$c/term")"
grep -q '^trial-project: failed:' "$c/term" && ok "c3 failed" || ng "c3 failed"
[ ! -e "$c/work/TrialProject" ] && [ ! -e "$c/work/.trial-staging" ] && ok "c3 nothing placed" || ng "c3 placed"

# 4. 取得失敗 → download failed・failed、プロジェクトは置かない。次の起動で一致すれば created。
c="$t/c4"; run "$c" "com.x.a|https://h/missing.zip|$sa"
has "$c" "package: com.x.a download failed" && ok "c4 download failed line" || ng "c4 line: $(cat "$c/term")"
grep -q '^trial-project: failed:' "$c/term" && [ ! -e "$c/work/TrialProject" ] && ok "c4 failed nothing placed" || ng "c4"
run "$c" "com.x.a|https://h/a.zip|$sa"
has "$c" "trial-project: created" && ok "c4 retry created" || ng "c4 retry"

# 5. 前回の作りかけ（staging）が残っていても消してから作る。
c="$t/c5"; mkdir -p "$c/work/.trial-staging/junk"; run "$c" "com.x.a|https://h/a.zip|$sa"
has "$c" "trial-project: created" && [ ! -e "$c/work/TrialProject/junk" ] && [ ! -e "$c/work/.trial-staging" ] && ok "c5 stale staging" || ng "c5"

# 6. 終了メッセージは 4KiB 以内。
[ "$(wc -c < "$t/c1/term")" -le 4096 ] && ok "term size" || ng "term size"

# 7. 既定の取得対象は sdk-probe と同じ 3 つ・同じ sha256。
for s in 6a7d690a7acd1806bf6b781849fac635e221e67dc5f58dc047f6dee8865bd826 073ed849da55b4f70142a8d1701e4b67197e92ecde283256daa6c997a875bc51 81d3ab96bfa4f7a8efd6699f51400ae69a1dea56cddbe623d3e28500f075bcb9; do
  grep -q "$s" "$here/trial-init.sh" && grep -q "$s" "$here/../vrchat-unity/ops/sdk-probe.sh" && ok "pkg sha ${s:0:8}" || ng "pkg sha ${s:0:8}"
done
exit $fail
