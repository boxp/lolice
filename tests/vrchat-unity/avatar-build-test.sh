#!/bin/bash
# avatar-build.sh を仕様（vault Projects/vrchat-avatar-on-lolice/avatar-build-spec.md の「合否」「例」）どおりか確かめる。
set -u
D="$(cd "$(dirname "$0")" && pwd)/../../argoproj/vrchat-unity/ops"
S="${1:-$D/avatar-build.sh}"
fail=0
ok() { echo "ok   $1"; }
ng() { echo "FAIL $1"; [ -n "${2:-}" ] && printf '%s\n' "$2" | sed 's/^/     | /'; fail=1; }
t() { if eval "$2"; then ok "$1"; else ng "$1" "${3:-}"; fi; }

# shellcheck disable=SC1090
. "$S"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
ART="$TMP/artifact"; mkdir -p "$ART"; printf 'x' > "$ART/avtr.vrca"
EMPTY="$TMP/empty"; mkdir -p "$EMPTY"
GOOD='mode: gui
compile-failed: False
logged-in: False
scene-opened: True path=Assets/Scenes/SampleScene.unity
target-matches: 1
target: active=True descriptor=VRCAvatarDescriptor pipeline=True blueprint-match=True missing-scripts=0
panel-window: open title=VRChat SDK size=500x700
logged-in: False
try-get-builder: True
build: ok
build-seconds: 420
build-artifact: Temp/avtr.vrca 12345678 bytes
build-artifact-copied: yes
logged-in: False
done: 2026-12-02T00:00:00Z'
F="$TMP/r.txt"
j() { printf '%s\n' "$1" > "$F"; judge_result "$F" "${2:-$ART}"; }
ja() { j "$GOOD"$'\n'"$1"; }
sub() { j "$(sed "$1" <<<"$GOOD")"; }

t "ok: すべてそろえば ok" '[ "$(j "$GOOD")" = ok ]' "$(j "$GOOD")"
t "target-matches 2 は一意でない" 'sub "s/^target-matches: 1/target-matches: 2/" | grep -q "^failed: .*target not unique (2)"' "$(sub "s/^target-matches: 1/target-matches: 2/")"
t "target-matches 0 は一意でない" 'sub "s/^target-matches: 1/target-matches: 0/" | grep -q "target not unique (0)"'
t "target-matches 行なしは不合格" 'j "$(grep -v ^target-matches <<<"$GOOD")" | grep -q "^failed: "'
t "blueprint-match=False は不合格" 'sub "s/blueprint-match=True/blueprint-match=False/" | grep -q "target check failed"'
t "descriptor=none は不合格" 'sub "s/descriptor=VRCAvatarDescriptor/descriptor=none/" | grep -q "target check failed"'
t "pipeline=False は不合格" 'sub "s/pipeline=True/pipeline=False/" | grep -q "target check failed"'
t "ログイン要求の失敗は login required" '[ "$(sub "s/^build: ok/build: failed VRC.SDKBase.Editor.BuilderException: You must be logged in to build/")" = "login required" ]' "$(sub "s/^build: ok/build: failed VRC.SDKBase.Editor.BuilderException: You must be logged in to build/")"
t "Sign in の文言も login required" '[ "$(sub "s/^build: ok/build: failed to start System.Exception: Please Sign In first/")" = "login required" ]'
t "検証失敗は failed: build not ok" 'sub "s/^build: ok/build: failed BuilderException: Avatar validation failed/" | grep -q "^failed: .*build not ok"'
t "打ち切りは failed: build not ok" 'sub "s/^build: ok/build: timeout after 3600s/" | grep -q "^failed: .*build not ok"'
t "成果物未確認は不合格" 'sub "s/^build-artifact: .*/build-artifact: missing path=null/" | grep -q "editor did not confirm artifact"'
t "成果物 0 バイトは不合格" 'sub "s/^build-artifact: .*/build-artifact: Temp\/a.vrca 0 bytes/" | grep -q "editor did not confirm artifact"'
t "コピー失敗は不合格" 'sub "s/^build-artifact-copied: yes/build-artifact-copied: no IOException/" | grep -q "^failed: "'
t "置き場に .vrca が無ければ不合格" 'j "$GOOD" "$EMPTY" | grep -q "no .vrca in artifact dir"'
t "logged-in True が混ざれば不合格" 'ja "logged-in: True" | grep -q "not a no-login run"'
t "logged-in 行なしは不合格" 'j "$(grep -v ^logged-in <<<"$GOOD")" | grep -q "logged-in not recorded"'
t "done 行なしは不合格" 'j "$(grep -v ^done <<<"$GOOD")" | grep -q "no done line"'
t "例外行は不合格" 'ja "tick-exception phase=2: System.Exception: x" | grep -q "exception recorded"'
t "パネル未表示は不合格" 'sub "s/^panel-window: .*/panel-window: not open after 180s/" | grep -q "panel window not open"'
t "TryGetBuilder False は不合格" 'sub "s/^try-get-builder: True/try-get-builder: False/" | grep -q "TryGetBuilder not true"'
t "シーンを開けなければ不合格" 'sub "s/^scene-opened: True.*/scene-opened: False/" | grep -q "scene not opened"'
t "結果ファイルが無ければ不合格" 'judge_result "$TMP/none.txt" "$ART" | grep -q "^failed: "'
LOGIN_HOLD="$(grep -vE '^(build|build-artifact|build-artifact-copied|build-seconds|done):' <<<"$GOOD")
build: failed X: You must be logged in
login-required: editor left open for owner login"
t "login-required 行は login required（done 行なしでも）" '[ "$(j "$LOGIN_HOLD")" = "login required" ]' "$(j "$LOGIN_HOLD")"
t "login-required 行だけでも login required" '[ "$(j "login-required: editor left open for owner login")" = "login required" ]'

# ---- 待ち方（Editor を閉じるかどうか）----
W="$TMP/w.txt"
printf "%s\n" "build-start: x" > "$W"
t "待ち: 行なし・動作中は running" '[ "$(gui_wait_state "$W" yes)" = running ]'
t "待ち: 行なし・終了は exited" '[ "$(gui_wait_state "$W" no)" = exited ]'
t "待ち: 結果ファイルなし・動作中は running" '[ "$(gui_wait_state "$TMP/none.txt" yes)" = running ]'
printf "%s\n" "login-required: editor left open for owner login" >> "$W"
t "待ち: login-required 行・動作中は login-hold" '[ "$(gui_wait_state "$W" yes)" = login-hold ]'
t "待ち: login-required 行・終了は exited" '[ "$(gui_wait_state "$W" no)" = exited ]'

# ---- 対象名（シーン YAML の \u 形）の行数 ----
SC="$TMP/s.unity"
ESC='\u4E00\u7BB1-\u6625\u6D66-2024-05-30-001-PS-FTTemplate(VRChat)'
printf '%s\n' '  m_Name: Other' "      value: \"$ESC\"" "      value: \"\\u4E00\\u7BB1-\\u6625\\u6D66-2024-05-30-001-PS (VRChat) (1)\"" > "$SC"
t "名前の行: 完全一致 1 行" '[ "$(scene_name_count "$SC")" = 1 ]' "$(scene_name_count "$SC")"
printf '%s\n' "  m_Name: \"$ESC\"" >> "$SC"
t "名前の行: 2 行なら 2" '[ "$(scene_name_count "$SC")" = 2 ]'
printf '%s\n' "      value: \"${ESC} (1)\"" > "$SC"
t "名前の行: 接尾辞つきは数えない" '[ "$(scene_name_count "$SC")" = 0 ]'
t "名前の行: シーンが無ければ 0" '[ "$(scene_name_count "$TMP/none.unity")" = 0 ]'

# ---- 前提 ----
SO="$TMP/p.so"; echo x > "$SO"; SCN="$TMP/scene.unity"; echo x > "$SCN"
V="m_EditorVersion: 2022.3.22f1"
t "pre: すべて満たす" '[ -z "$(pre_failures 17000 yes "$V" rw,relatime "$SO" "$SCN" 1)" ]' "$(pre_failures 17000 yes "$V" rw,relatime "$SO" "$SCN" 1)"
t "pre: home 空き 2047M は不可" 'pre_failures 2047 yes "$V" rw "$SO" "$SCN" 1 | grep -q "home avail"'
t "pre: ライセンス無しは不可" '[ -n "$(pre_failures 17000 no "$V" rw "$SO" "$SCN" 1)" ]'
t "pre: 版違いは不可" 'pre_failures 17000 yes "m_EditorVersion: 6000.6.11f1" rw "$SO" "$SCN" 1 | grep -q "editor version"'
t "pre: noexec は不可" '[ -n "$(pre_failures 17000 yes "$V" rw,noexec "$SO" "$SCN" 1)" ]'
t "pre: .so 無しは不可" '[ -n "$(pre_failures 17000 yes "$V" rw /nonexistent "$SCN" 1)" ]'
t "pre: シーン無しは不可" 'pre_failures 17000 yes "$V" rw "$SO" /nonexistent 1 | grep -q "scene missing"'
t "pre: 対象名 0 行は不可" 'pre_failures 17000 yes "$V" rw "$SO" "$SCN" 0 | grep -q "target name lines 0"'
t "pre: 対象名 2 行は不可" 'pre_failures 17000 yes "$V" rw "$SO" "$SCN" 2 | grep -q "target name lines 2"'
t "avail: 2047.5 MiB は 2047（切り捨て）" '[ "$(avail_mb_of_bytes 2147483136)" = 2047 ]'

# ---- アップロード・ログインを呼ばない（Editor スクリプトとシェル）----
CS="$D/BoxpAvatarBuild.cs"
t "cs: BuildAndUpload を呼ばない" '[ -f "$CS" ] && ! grep -nE "BuildAndUpload|\"Upload|UploadAvatar|Login\(|SignIn|CopyrightAgreement" "$CS"'
t "cs: ログイン要求時は Editor を終了しない（Tick を外し Exit を呼ばない）" 'b=$(sed -n "/static void HoldEditorForOwner/,/^    }/p" "$CS"); printf %s "$b" | grep -q "update -= Tick" && printf %s "$b" | grep -q "login-required" && ! printf %s "$b" | grep -q "Exit("'
t "cs: SaveScene しない" '[ -f "$CS" ] && ! grep -nE "SaveScene|SaveOpenScenes|SaveCurrentModifiedScenes|MarkSceneDirty" "$CS"'
t "cs: 公開 API の Build(GameObject) だけを呼ぶ" '[ -f "$CS" ] && grep -q "GetMethod(\"Build\", new\[\] { typeof(GameObject) })" "$CS"'
t "cs: Build は未ログイン（IsLoggedIn が False と確認できた）ときだけ呼ぶ" 'b=$(sed -n "/static void StartBuild/,/^    }/p" "$CS"); g=$(printf %s "$b" | grep -n "!NotLoggedIn(" | head -n1 | cut -d: -f1); i=$(printf %s "$b" | grep -n "build.Invoke(" | head -n1 | cut -d: -f1); [ -n "$g" ] && [ -n "$i" ] && [ "$g" -lt "$i" ] && printf %s "$b" | grep -q "skipped (not a confirmed no-login state"'
t "cs: NotLoggedIn は bool の false だけを未ログインとみなす（unknown・error・True は不可）" 'b=$(sed -n "/static bool NotLoggedIn/,/^    }/p" "$CS"); printf %s "$b" | grep -q "is bool" && printf %s "$b" | grep -q "!(bool)"'
SK="$(sed "s/^build: ok/build: skipped (not a confirmed no-login state: logged-in=True)/; s/^logged-in: False/logged-in: True/" <<<"$GOOD")"
t "ログイン済みで Build を呼ばなかった結果は login required ではなく failed" 'r=$(j "$SK"); [ "${r#failed: }" != "$r" ] && printf %s "$r" | grep -q "not a no-login run" && printf %s "$r" | grep -q "build not ok"' "$(j "$SK")"
t "sh: 成果物を PVC 外へ送らない（curl/scp/rsync/nc なし）" '! grep -nE "^[^#]*\b(curl|wget|scp|rsync|nc|ssh)\b" "$S"'

[ "$fail" = 0 ] && echo "all ok" || { echo "some FAILED"; exit 1; }
