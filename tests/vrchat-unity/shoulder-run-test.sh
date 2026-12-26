#!/bin/bash
# shoulder/run.sh の試験（BOXP-1436）。期待値は vault の navi-companion-spec.md 7節（検査）と8節（付ける・送る）の表と例から決めた。
# 公式 CLI・VirtualGL・画面は偽物に置き換える。Unity 役のプロセスを残さない場面は、番号を分けて同時に流す。
# 残す場面（本人の Unity・流している途中）は、ほかの場面から見えてしまうので、後で1つずつ流す。
# 使い方: bash tests/vrchat-unity/shoulder-run-test.sh（本番と同じイメージの中でも流せる）
set -u; want=("$@")
H="${SHOULDER_SRC:-$(cd "$(dirname "$0")/../../argoproj/vrchat-unity/shoulder" && pwd)}"; T=$(mktemp -d); V=$(mktemp -d -p /var/tmp) # 本人の物（原本・HOME）の役は V に置く。検査の囲いは /tmp への書き込みを許すため
trap 'kill $(jobs -p) $inside 2>/dev/null; pkill -f "$T/" 2>/dev/null; rm -rf "${T:?}" "${V:?}"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; [ -n "${C:-}" ] && { tail -n 4 "$C/log"; tr '\n' ',' < "$C/calls"; echo; } 2>/dev/null | sed "s/^/       /"; touch "$T/failed"; fi; }
C=; inside=; . "$H/run.sh" || exit 1

# ---- 次にすることの表（上から最初に当てはまる行。- はどちらでも）。32通りを全部流す
table='no - - - - leave
yes no - - - rest
yes yes yes - - yield
yes yes no no - kit
yes yes no yes yes run
yes yes no yes no idle'
want_of() { while read -r a b c d e w; do set -- $1 $2 $3 $4 $5; [[ ($a = - || $a = "$1") && ($b = - || $b = "$2") && ($c = - || $c = "$3") && ($d = - || $d = "$4") && ($e = - || $e = "$5") ]] && { echo "$w"; return; }; done <<< "$table"; }
n=0; for a in yes no; do for b in yes no; do for c in yes no; do for d in yes no; do for e in yes no; do
  w=$(want_of $a $b $c $d $e); g=$(next_action $a $b $c $d $e); [ "$g" = "$w" ] && n=$((n + 1)) || echo "     設定=$a 期限内=$b 本人=$c 一式=$d 依頼=$e → $g（正しくは $w）"
done; done; done; done; done; ok "表の32通り（合った数 $n）" '[ $n = 32 ]'
while read -r a b w; do ok "印の表: 送信済み=$a 送信中=$b → $w" '[ "$(upload_action $a $b)" = $w ]'; done <<< $'yes yes done\nyes no done\nno yes verify\nno no upload'
for p in 1 '2 upload' '3 attach edit' '2 play' '3 edit play' '20 play only=still,head' '4 edit fresh' '5 full' '6 plain nofury'; do ok "依頼として読む: $p" 'good_plan "$p"'; done
for p in '' play '2; rm x' '2 rm' '2  play' '2 play ' '-1 play' '1234 play' '2 only=' '2 only=A/b' '2 play
rm' "2 only=$(printf 'a%.0s' {1..90})"; do ok "依頼として読まない: ${p//$'\n'/⏎}" '! good_plan "$p"'; done

# ---- 偽物
mkdir "$T/bin"; printf '#!/bin/bash\nexit 1\n' > "$T/bin/xterm"; printf '#!/bin/bash\nVGL=1 exec "$@"\n' > "$T/bin/vrchat-unity-vgl"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
# 偽の公式 CLI。振る舞いは $FAKE/edit・$FAKE/play の1語で決める
j=$(grep -oE 'ShoulderUpload\.(Attach|Upload|Verify)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2)
if [ -n "$j" ]; then # 本物のプロジェクトを開く段
  p=$3; m=$(cat "$FAKE/$j" 2>/dev/null || echo ok); K=$SHOULDER_STATE; N="$p/Assets/Scenes/IchihakoKohako.unity"; end() { [ -n "${1:-}" ] && echo "$1" > "$SHOULDER_OUT/end"; exit 0; }
  echo "$j ${VGL:+gpu}${VGL:-plain}" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; env | sort > "$FAKE/env.$j"; echo "$*" > "$FAKE/args.$j"; (cd "$p" && find Assets -type f | sort) > "$FAKE/files.$j"
  dirty() { echo broken > "$p/Assets/a b.png"; rm -f "$p/Assets/csc.rsp"; touch -d 2001-01-01 "$p/Packages/manifest.json"; echo new > "$p/Assets/added.asset"; }
  waits() { touch "$FAKE/waiting.$j"; for _ in $(seq 300); do [ -e "$FAKE/go.$j" ] && return; sleep 0.1; done; }
  save() { echo "copy $(date +%N)" > "$N"; echo meta > "$N.meta"; echo m > "$p/Assets/KohakoNavi.meta"; }
  case "$j $m" in
    "attach ok") save; end ok ;; "attach dirty") dirty; save; end ok ;; "attach fail") dirty; save; end "failed: x" ;; "attach crash") dirty; exit 139 ;; "attach wait") dirty; save; waits; end ok ;;
    "upload ok") echo t > "$K/sending"; dirty; echo "avtr_new private" > "$K/sent"; echo with-id >> "$N"; end "ok avtr_new" ;; "upload early") echo dry >> "$N"; end "failed: 送る前に止まった" ;;
    "upload cut") echo t > "$K/sending"; exit 139 ;; "upload wait") echo t > "$K/sending"; echo "本人の操作待ち: 窓" > "$SHOULDER_OUT/ui.txt"; waits; echo "avtr_new private" > "$K/sent"; end "ok avtr_new" ;;
    "verify absent") mv "$K/sending" "$SHOULDER_OUT/"; end "failed: サーバーに無い" ;; "verify unknown") end "要確認 予約だけが残っている" ;; "verify ok") echo "avtr_new private" > "$K/sent"; end "ok avtr_new" ;;
  esac; exit 1
fi
j=$(grep -oE 'NaviCheck\.(Edit|Play)' <<< "$*" | tr 'A-Z' 'a-z' | cut -d. -f2); p=$4; [ "$3" = open ] && p=$4 || p=$3
echo "$j ${VGL:+gpu}${VGL:-plain} plan=$NAVI_PLAN" | sed 's/gpu1/gpu/' >> "$FAKE/calls"; env | sort > "$FAKE/env.$j"; ls -A "$HOME" "$HOME/.config/unity3d/Unity/licenses" > "$FAKE/home.$j" 2>&1
log=$(grep -oE -- '-logFile [^ ]+' <<< "$*" | cut -d' ' -f2); echo "import ok" > "$log"; echo "[Licensing] serial number XX-1234" >> "$log"
for n in 443 "$INSIDE" "${https_proxy##*:}"; do (exec 3<>"/dev/tcp/127.0.0.1/$n") 2>&1 | grep -m1 -oE "Permission denied|refused" || echo ok; done > "$FAKE/net.$j" # 子の子から、外の番号・内側の番号・中継先へつなぐ
try() { if ("$@") >/dev/null 2>&1; then echo -n "$t:できた "; else echo -n "$t:だめ "; fi; }; add() { echo x >> "$1"; }; both() { mkdir "$p/x1" "$p/x2" && touch "$p/x1/f" && mv "$p/x1/f" "$p/x2/g" && ln "$p/x2/g" "$p/x1/h" && rm -r "$p/x1" "$p/x2"; }
{ t=原本を見る try ls "$ORIG"; t=原本を読む try cat "$ORIG/Assets/a b.png"; t=原本に書く try add "$ORIG/Assets/a b.png"; t=原本に作る try touch "$ORIG/Assets/new"; t=原本から消す try rm "$ORIG/Assets/csc.rsp"; t=クッキーを読む try cat "$OWNER/.config/VRChat/cookie"; t=本人の所に作る try touch "$OWNER/new"; t=ほかの控えを読む try ls "$ORIG/../../.ops/shoulder/state"; t=写しで作る・移す・消す try both; t=一時の場所に書く try touch "$TMPDIR/x"; } > "$FAKE/fs.$j"
ls "$p/Library" >/dev/null 2>&1 && echo kept >> "$FAKE/library" || echo new >> "$FAKE/library"; mkdir -p "$p/Library"
(cd "$p" && find . -type f | sort) > "$FAKE/files.$j"; cp "$p/ProjectSettings/ProjectSettings.asset" "$FAKE/settings.asset"; cp "$p/Packages/manifest.json" "$FAKE/manifest.json"
end() { echo "合格 $j" > "$NAVI_OUT/check.txt"; echo x > "$NAVI_OUT/$j.png"; [ "$j" = edit ] && echo thumb > "$NAVI_OUT/thumb.png"; [ "$j" = edit ] && touch "$p/Assets/NaviCheck/work.unity"; echo "終わり $1" >> "$NAVI_OUT/check.txt"; exit "$1"; }
case "$(cat "$FAKE/$j")" in
  ok) end 0 ;; bad) end 2 ;; crash) exit 139 ;; crash-gpu) [ -n "${VGL:-}" ] && exit 139; end 0 ;;
  cs) echo "Assets/NaviCheck/Editor/NaviCheck.cs(1,1): error CS1002: ; expected" >> "$log"; exit 1 ;;
  wait) touch "$FAKE/waiting"; for _ in $(seq 200); do [ -e "$FAKE/go" ] && break; sleep 0.1; done; end 0 ;;
  hold) exec -a /x/Editor/Unity sleep 300 ;;
  hub) exec -a /x/Editor/Unity python3 -I -c 'import socket, sys, time; s = socket.socket(socket.AF_UNIX); s.connect(sys.argv[1]); time.sleep(300)' "$HUB" ;;
esac
S
chmod +x "$T/bin/"*
python3 -I -c 'import socket, time; s = socket.create_server(("127.0.0.1", 0)); print(s.getsockname()[1], flush=True); time.sleep(900)' > "$T/inside" & inside=$!; disown
for _ in $(seq 50); do [ -s "$T/inside" ] && break; sleep 0.1; done; export INSIDE="$(cat "$T/inside")"
mkdir -p "$T/k/navi/KohakoNavi" "$T/k/navi/NaviCheck/Editor"; touch "$T/k/navi/KohakoNavi/k.fbx" "$T/k/navi/NaviCheck/Editor/NaviCheck.cs"; echo trimmed > "$T/k/navi/NaviCheck/target.unity"
sum() { sha256sum < "$1" | cut -c1-64; }
new() { # $1=名前 $2=編集時の振る舞い $3=再生中の振る舞い $4=付ける段 $5=送る段
  C="$T/$1"; A="$V/$1/home"; O="$V/$1/work/projects/vrchat_9-Migrated-Migrated"; S="$V/$1/work/.ops/shoulder"; mkdir -p "$C/one" "$A/.config/unity3d/Unity/licenses" "$A/.config/VRChat" "$A/.vrchat-unity/editors/2022.3.22f1/Editor" "$O/Assets/Scenes" "$O/Assets/other" "$O/ProjectSettings/Packages/com.vrchat.base" "$O/Library/PackageCache" "$S/in"
  printf '#!/bin/sh\n' > "$A/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"; chmod +x "$A/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
  echo lic > "$A/.config/unity3d/Unity/licenses/UnityEntitlementLicense.xml"; echo cookie > "$A/.config/VRChat/cookie"
  echo scene-1 > "$O/Assets/Scenes/SampleScene.unity"; echo png > "$O/Assets/a b.png"; echo meta > "$O/Assets/a b.png.meta"; echo rsp > "$O/Assets/csc.rsp"; echo no > "$O/Assets/other/x.cs"
  local d; for d in com.vrchat.base com.vrchat.avatars com.vrcfury.vrcfury com.vrchat.core.vpm-resolver jp.boxp.ops-probe; do mkdir -p "$O/Packages/$d"; echo "{}" > "$O/Packages/$d/package.json"; done
  for d in com.unity.burst@1.8.12 com.unity.mathematics@1.2.6 com.unity.ads@4.4.2 com.unity.test-framework@1.1.33 com.unity.ext.nunit@1.0.6; do mkdir -p "$O/Library/PackageCache/$d/.Runtime"; echo "{\"name\":\"${d%@*}\"}" > "$O/Library/PackageCache/$d/package.json"; echo lib > "$O/Library/PackageCache/$d/.Runtime/x.so"; done; echo big > "$O/Library/ArtifactDB"
  echo '{"dependencies":{"com.unity.ads":"4.4.2","com.unity.burst":"1.8.12","com.unity.ugui":"1.0.0","com.unity.modules.audio":"1.0.0"}}' > "$O/Packages/manifest.json"
  echo '{"dependencies":{"com.unity.ads":{"version":"4.4.2","source":"registry","dependencies":{}},"com.unity.burst":{"version":"1.8.12","source":"registry","dependencies":{"com.unity.mathematics":"1.2.1"}},"com.unity.mathematics":{"version":"1.2.6","source":"registry","dependencies":{}},"com.unity.test-framework":{"version":"1.1.33","source":"registry","dependencies":{"com.unity.ext.nunit":"1.0.6"}},"com.unity.ext.nunit":{"version":"1.0.6","source":"registry","dependencies":{}},"com.unity.ugui":{"version":"1.0.0","source":"builtin","dependencies":{}},"com.vrchat.base":{"version":"file:com.vrchat.base","source":"embedded","dependencies":{"com.unity.burst":"1.8.12"}}}}' > "$O/Packages/packages-lock.json"
  printf 'PlayerSettings:\n  cloudProjectId: abc-123\n  projectName: my\n  organizationId: me\n  m_ActiveColorSpace: 1\n' > "$O/ProjectSettings/ProjectSettings.asset"; printf 'EditorSettings:\n  m_EnterPlayModeOptionsEnabled: 1\n' > "$O/ProjectSettings/EditorSettings.asset"; echo 'm_EditorVersion: 2022.3.22f1' > "$O/ProjectSettings/ProjectVersion.txt"; echo '{}' > "$O/ProjectSettings/Packages/com.vrchat.base/settings.json"
  cp -r "$T/k" "$C/k"; { printf '%s\tAssets/a b.png\n' "$(sum "$O/Assets/a b.png")"; printf '%s\tAssets/csc.rsp\n' "$(sum "$O/Assets/csc.rsp")"; } > "$C/k/navi/files.txt"; sum "$O/Assets/Scenes/SampleScene.unity" > "$C/k/navi/scene.sha256"; kit "$C/kit.tgz"
  cp "$H/run.sh" "$H/fence.py" "$H/ShoulderUpload.cs" "$C/one/"; echo "$1" > "$C/one/id"; echo "$(sum "$C/kit.tgz") $(stat -c %s "$C/kit.tgz")" > "$C/one/kit.txt"
  echo "$2" > "$C/edit"; echo "$3" > "$C/play"; echo "${4:-ok}" > "$C/attach"; echo "${5:-ok}" > "$C/upload"; echo ok > "$C/verify"; : > "$C/calls"; : > "$C/log"; before=$(census)
}
kit() { tar -C "$C/k" -czf "$1" navi; }
census() { (cd "$O" && find . -type f ! -path './Assets/KohakoNavi*' ! -name 'IchihakoKohako.unity*'  -printf '%P %s %T@ %C@\n' | sort); }
go() { env PATH="$T/bin:$PATH" HOME="$A" VRCHAT_UNITY_WORK="${O%/projects/*}" OWNER="$A" NAVI_TMP="$C/tmp/navi" NAVI_HUB="$C/hub.sock" HUB="$C/hub.sock" NAVI_START="${START:-0}" NAVI_TICK=0.2 NAVI_STALL_SECONDS="${STALL:-600}" NAVI_QUIET="${QUIET:-2}" NAVI_MAX_SECONDS=600 NAVI_MIN_FREE=0 FAKE="$C" ORIG="$O" DISPLAY= DBUS_SESSION_BUS_ADDRESS=unix:x GNOME_KEYRING_CONTROL=/x SSH_AUTH_SOCK=/x bash "$C/one/run.sh" >> "$C/log" 2>&1 & pid=$!; }
put() { cp "$1" "$S/in/.p" && mv "$S/in/.p" "$S/in/$2"; }
plan() { echo "$1" > "$C/p"; put "$C/p" plan; }
until_() { for _ in $(seq 200); do eval "$1" && return 0; sleep 0.1; done; return 1; }
state() { [ "$(jq -r .state "$S/out/status.json" 2>/dev/null)" = "$1" ]; }
calls() { grep -E '^(edit|play) ' "$C/calls" | cut -d' ' -f"${1:-1}" | tr '\n' ' '; } # 写しの検査
real() { grep -vE '^(edit|play) ' "$C/calls" | cut -d' ' -f1 | tr '\n' ' '; } # 本物を開いた段
plain() { (cd "$O" && find . -type f ! -path './Assets/KohakoNavi*' ! -name 'IchihakoKohako.unity*' ! -name added.asset -printf '%P %s %T@\n' | sort; cat "$O/Assets/a b.png" "$O/Assets/csc.rsp"); } # 中身と更新の時刻
res() { tar xOf "$(ls "$S/out"/*-"$1".tar)" --wildcards "*/$2"; }
done_n() { until_ "ls $S/out/*-$1.tar >/dev/null 2>&1" && until_ "state idle"; }
ship() { put "$C/kit.tgz" kit.tgz; }
open_owner() { (exec -a /opt/unity/Editor/Unity sleep 300) & owner=$!; }
off() { rm -rf "${C:?}/one"; until_ '! kill -0 $pid 2>/dev/null'; }
gone() { [ ! -e "$S" ] && [ ! -e "$C/tmp/navi" ] && ! grep -lsxzF "SHOULDER_MARK=${C##*/}" /proc/[0-9]*/environ >/dev/null; }

# ---- 例: 一式の照合、1回ずつ、写しの中身、空の HOME、片付け
s_normal() {
new normal ok ok; go; ok "一式を待つ" 'until_ "state kit" && [ ! -s "$C/calls" ]'
echo broken > "$C/x"; put "$C/x" kit.tgz; ok "sha256 が違う一式は使わない" 'until_ "grep -q 使いません $C/log" && sleep 0.5 && [ ! -s "$C/calls" ] && [ ! -e "$S/project" ]'
put "$C/kit.tgz" kit.tgz; ok "正しい一式で、編集時→再生中を1回ずつ" 'until_ "state idle" && [ "$(calls)" = "edit play " ] && [ "$(calls 2)" = "gpu gpu " ]'
r=$(ls "$S/out"/*-1.tar); ok "結果は1つにまとまる" '[ "$(tar tf "$r" | grep -cE "(edit|play)/(check.txt|edit.png|play.png|editor.log)$")" = 6 ] && [ "$(jq -r ".results[0]" "$S/out/status.json")" = "$(basename "$r")" ]'
ok "結果のログにライセンスの行が無い" '! tar xOf "$r" --wildcards "*/editor.log" | grep -qi licens && tar xOf "$r" --wildcards "*/editor.log" | grep -q "import ok"'
f="$C/files.edit"; ok "写すのは、決めたファイルと部品だけ" 'grep -qx "./Assets/a b.png" $f && grep -qx "./Assets/a b.png.meta" $f && grep -qx ./Assets/csc.rsp $f && ! grep -q other/x.cs $f && ! grep -q SampleScene $f && grep -qx ./Assets/KohakoNavi/k.fbx $f && grep -qx ./Assets/NaviCheck/target.unity $f && grep -qx ./Assets/NaviCheck/delivered.unity $f && ! grep -q ShoulderUpload $f && ! grep -q full.unity $f'
ok "部品は写しの中にそろい、道具（VPM・運用の試験）は入れない" 'grep -qx ./Packages/com.vrchat.avatars/package.json $f && ! grep -qE "vpm-resolver|jp\.boxp" $f'
ok "公式の部品は、使う物だけを決まった版の tgz で渡す" '[ "$(jq -c .dependencies "$C/manifest.json")" = "{\"com.unity.ugui\":\"1.0.0\",\"com.unity.modules.audio\":\"1.0.0\",\"com.unity.burst\":\"file:../Files/com.unity.burst-1.8.12.tgz\",\"com.unity.ext.nunit\":\"file:../Files/com.unity.ext.nunit-1.0.6.tgz\",\"com.unity.mathematics\":\"file:../Files/com.unity.mathematics-1.2.6.tgz\",\"com.unity.test-framework\":\"file:../Files/com.unity.test-framework-1.1.33.tgz\"}" ] && [ "$(grep -c "^./Files/" $f)" = 4 ] && [ "$(tar tzf "$S/project/Files/com.unity.burst-1.8.12.tgz" | grep -vc "/$")" = 2 ] && tar tzf "$S/project/Files/com.unity.burst-1.8.12.tgz" | grep -qx package/.Runtime/x.so && tar xOzf "$S/project/Files/com.unity.burst-1.8.12.tgz" package/package.json | grep -q burst'
ok "写しの設定に、クラウドの番号・組織名が無い" '! grep -qE "abc-123|: me$|: my$" "$C/settings.asset" && grep -q "m_ActiveColorSpace: 1" "$C/settings.asset"'
e="$C/env.edit"; ok "本人の設定フォルダーは見えない。ライセンスは写し" 'grep -qx "HOME=$C/tmp/navi/home" $e && ! grep -q VRChat "$C/home.edit" && grep -q UnityEntitlementLicense.xml "$C/home.edit" && [ ! -L "$C/tmp/navi/home/.config/unity3d/Unity/licenses/UnityEntitlementLicense.xml" ]'
ok "本人の鍵束へつながらない。中継先は、この Pod の中を指す" '! grep -qE "^(DBUS_SESSION_BUS_ADDRESS|GNOME_KEYRING_CONTROL|SSH_AUTH_SOCK)=" $e && [ "$(grep -icE "^https?_proxy=http://127\.0\.0\.1:[0-9]+$" $e)" = 4 ]'
ok "公式 CLI に、本人の Hub につながない・認証の係を残さないよう頼む" 'grep -qx UNITY_NO_EDITOR_IDENTITY_SERVER=1 $e && grep -qx UNITY_NO_AUTH_BROKER=1 $e'
ok "検査の Unity とその子は、外の番号（443）へつなげない。内側へはつながる。中継先は、すぐに断られる" '[ "$(tr "\n" , < "$C/net.edit")" = "Permission denied,ok,refused," ] && [ "$(tr "\n" , < "$C/net.play")" = "Permission denied,ok,refused," ]'
fs="原本を見る:だめ 原本を読む:だめ 原本に書く:だめ 原本に作る:だめ 原本から消す:だめ クッキーを読む:だめ 本人の所に作る:だめ ほかの控えを読む:だめ 写しで作る・移す・消す:できた 一時の場所に書く:できた "
ok "原本と本人の設定フォルダーは、検査の Unity とその子からは読めず、書けない。写しの中は全部できる" '[ "$(cat "$C/fs.edit")" = "$fs" ] && [ "$(cat "$C/fs.play")" = "$fs" ]'
ok "囲いは、ほかのプロセスには効かない" '! (exec 3<>/dev/tcp/127.0.0.1/443) 2>&1 | grep -q "Permission denied" && ls "$O" "$A" >/dev/null'
ok "原本は、前と同じ" '[ "$(census)" = "$before" ] && [ "$(jq -r .original "$S/out/status.json")" = same ] && [ "$(jq -r .scene "$S/out/status.json")" = same ]'
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、済んだ依頼は流し直さない" 'until_ "[ \$(grep -c 流し終わりました $C/log) -ge 2 ]" && sleep 0.5 && [ "$(calls)" = "edit play " ]'
for p in '2; rm x' '1 play' '2 build'; do plan "$p"; done; sleep 0.6; ok "決めた言葉でない依頼・前と同じ番号では何もしない" '[ "$(calls)" = "edit play " ]'
plan '2 play only=head'; ok "2 play は、再生中の検査だけ。指定は台本へ渡る" 'until_ "[ -e $S/out/$(basename "${r%-1.tar}")-2.tar ]" && [ "$(calls)" = "edit play play " ] && [ "$(tail -n1 "$C/calls")" = "play gpu plan=2 play only=head" ] && [ "$(tail -n1 "$C/library")" = kept ]'
off; ok "外すと、写し・一式・結果・設定フォルダーが残らない" 'gone'; ok "原本は、始める前と同じ" '[ "$(census)" = "$before" ]'
}

# ---- 例: 本人が先
s_owner() {
new owner hold ok; open_owner; put "$C/kit.tgz" kit.tgz; go; ok "本人の Unity が開いている間は始めない" 'until_ "state yield" && sleep 0.5 && [ ! -s "$C/calls" ]'
kill $owner; ok "閉じて決めた時間がたつと始める" 'sleep 0.5; [ ! -s "$C/calls" ] && until_ "[ \"\$(calls)\" = \"edit \" ]"'
until_ 'pgrep -f "^/x/Editor/Unity" >/dev/null'; echo ok > "$C/edit"; echo hold > "$C/play"; open_owner
ok "流している間に本人が開いたら、こちらだけが止まる" 'until_ "state yield" && until_ "! pgrep -f ^/x/Editor/Unity >/dev/null" && kill -0 $owner'
kill $owner; ok "閉じると、止めた段から流し直す" 'until_ "[ \"\$(calls)\" = \"edit edit play \" ]"'
until_ 'pgrep -f "^/x/Editor/Unity" >/dev/null'; echo ok > "$C/play"; open_owner; until_ 'state yield'; kill $owner
ok "編集時の検査が済んでいれば、再生中の検査から" 'until_ "state idle" && [ "$(calls)" = "edit edit play play " ]'
open_owner; until_ 'state yield'; ok "依頼が無い時に閉じたら、待機に戻る" 'kill $owner; until_ "state idle" && [ "$(calls)" = "edit edit play play " ]'
open_owner; off; ok "外す時、本人の Unity は動いたまま" 'gone && kill -0 $owner && [ "$(census)" = "$before" ]'; kill $owner
}

# ---- 例: 落ちた時
s_gpu() {
new gpu crash-gpu crash-gpu; put "$C/kit.tgz" kit.tgz; go; ok "GPU で落ちたら GPU なしで流し直し、その後も GPU を使わない" 'until_ "state idle" && [ "$(grep -v attach "$C/calls" | cut -d" " -f1,2 | tr "\n" ,)" = "edit gpu,edit plain,play plain," ] && [ "$(tail -n1 "$C/library")" = kept ]'; off
}
s_crash() {
new crash crash ok; put "$C/kit.tgz" kit.tgz; go; ok "それでも落ちたら、控えを消して1回だけ。だめなら再生へ進まず待つ" 'until_ "state idle" && [ "$(calls 2)" = "gpu plain plain " ] && [ "$(calls)" = "edit edit edit " ] && [ "$(tr "\n" " " < "$C/library")" = "new kept new " ] && [ -e "$S"/out/*-1.tar ]'
echo ok > "$C/edit"; plan '2 play'; ok "編集時の検査が済んでいなければ、2 play でも編集時から" 'until_ "[ \"\$(calls)\" = \"edit edit edit edit play \" ]"'; off
}
s_cs() {
new cs cs ok; put "$C/kit.tgz" kit.tgz; go; ok "台本の書き間違いなら流し直さない" 'until_ "state idle" && [ "$(calls)" = "edit " ]'; off
}
s_playcrash() {
new playcrash ok crash; put "$C/kit.tgz" kit.tgz; go; ok "再生中は、控えを消してのやり直しはしない" 'until_ "state idle" && [ "$(calls)" = "edit play play " ]'; off
}
s_bad() {
new bad bad ok; put "$C/kit.tgz" kit.tgz; go; ok "検査の不合格は落ちたのとは違う。再生へ進む" 'until_ "state idle" && [ "$(calls)" = "edit play " ]'; off
}
s_stall() { # 混んだ機械でも、始まる前に「固まった」とならない長さにする。振る舞いを変えるのは、偽物が hold を読み終えた後
local STALL=8; new stall hold ok; put "$C/kit.tgz" kit.tgz; go; until_ 'pgrep -f "^/x/Editor/Unity" >/dev/null'; echo ok > "$C/edit"; ok "記録が進まなければ、固まったとみなして止め、落ちた時と同じに扱う" 'until_ "state idle" && [ "$(calls 2)" = "gpu plain plain " ] && [ "$(calls)" = "edit edit play " ] && grep -q "途中で落ちました（gpu）" "$C/log"'; off
}

# ---- 例: 場面が変わっていた・原本が変わった・期限・一式の差し替え・設定が無い
s_scene() {
new scene ok ok; echo scene-2 > "$O/Assets/Scenes/SampleScene.unity"; put "$C/kit.tgz" kit.tgz; go; ok "いまの場面が違えば、いまの場面の写しを使い、知らせる" 'until_ "state idle" && grep -qx ./Assets/NaviCheck/full.unity "$C/files.edit" && ! grep -q target.unity "$C/files.edit" && [ "$(jq -r .scene "$S/out/status.json")" = changed ]'; off
}
s_touch() {
new touch wait ok; put "$C/kit.tgz" kit.tgz; go; until_ '[ -e "$C/waiting" ]'; echo changed >> "$O/Assets/a b.png"; touch "$C/go"; ok "流している間に原本が変わったら、戻さずに知らせる" 'until_ "state idle" && [ "$(jq -r .original "$S/out/status.json")" = changed ] && grep -q changed "$O/Assets/a b.png" && tar xOf "$S"/out/*-1.tar --wildcards "*/original.txt" | grep -q "a b.png"'; off
}
s_late() {
new late hold ok; put "$C/kit.tgz" kit.tgz; go; until_ 'pgrep -f "^/x/Editor/Unity" >/dev/null'; echo 1 > "$S/state/late/first" # 期限まで待つ代わりに、始めた時刻を昔にする
ok "期限で止まり、新しい依頼も受けない" 'until_ "state rest" && ! pgrep -f "^/x/Editor/Unity" >/dev/null && plan "2 edit" && sleep 0.5 && [ "$(calls)" = "edit " ]'
kill $pid; wait $pid 2>/dev/null; go; ok "Pod が作り直されても、期限は延びない" 'sleep 1; state rest && [ "$(calls)" = "edit " ]'; off; ok "期限の後も片付く" gone
}
s_swap() {
new swap ok ok; put "$C/kit.tgz" kit.tgz; go; until_ 'state idle'; echo v2 > "$C/k/navi/KohakoNavi/v2"; kit "$C/kit2.tgz"; echo "$(sum "$C/kit2.tgz") $(stat -c %s "$C/kit2.tgz")" > "$C/one/kit.txt"
ok "決めた sha256 が変わったら、新しい一式を待つ" 'until_ "state kit" && [ "$(calls)" = "edit play " ]'; put "$C/kit2.tgz" kit.tgz; ok "新しい一式で最初から。取り込みの控えは使い回す" 'until_ "state idle" && [ "$(calls)" = "edit play edit play " ] && grep -q KohakoNavi/v2 "$C/files.edit" && [ "$(tail -n1 "$C/library")" = kept ]'; off
}
s_running() {
new running hold ok; put "$C/kit.tgz" kit.tgz; go; until_ 'pgrep -f "^/x/Editor/Unity" >/dev/null'; ok "流している間に外されたら、止めて片付ける" 'off && gone && [ "$(census)" = "$before" ]'
}
s_open() {
new open ok ok; echo "raise SystemExit(3)" > "$C/one/fence.py"; put "$C/kit.tgz" kit.tgz; go; ok "囲いを作れなければ、検査の Unity を起こさずに知らせる" 'until_ "state idle" && [ -z "$(calls)" ] && grep -q "囲いを作れない" "$C/log"'; off
}
s_start() {
local START=10; new start ok ok; put "$C/kit.tgz" kit.tgz; go; ok "起動してすぐは、一式があっても流さない（本人の Hub が先）" 'until_ "state wait" && sleep 1.5 && [ ! -s "$C/calls" ] && until_ "state idle" && [ "$(calls)" = "edit play " ]'; off
}
s_hub() {
new hub hub ok; python3 -I -c 'import socket, sys, time; s = socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); s.listen(); k = [s.accept() for _ in range(2)]; time.sleep(300)' "$C/hub.sock" & hub=$!
until_ '[ -S "$C/hub.sock" ]'; python3 -I -c 'import socket, sys, time; s = socket.socket(socket.AF_UNIX); s.connect(sys.argv[1]); time.sleep(300)' "$C/hub.sock" & other=$!; until_ 'grep -q " 03 .*$C/hub.sock" /proc/net/unix' # 前からつながっている物は、数に入れない
put "$C/kit.tgz" kit.tgz; go; ok "こちらの Unity が本人の Hub につながったら、止めて知らせ、流し直さない" 'until_ "state idle" && [ "$(calls)" = "edit " ] && grep -q "Hub につながった" "$C/log" && ! pgrep -f "^/x/Editor/Unity" >/dev/null'
ok "Hub 役と、前からつながっていた物は動いたまま" 'kill -0 $hub && kill -0 $other'; off; kill $hub $other
}
s_none() {
new none ok ok; rm "${C:?}/one/id"; go; ok "設定が無ければ何もしない" 'until_ "! kill -0 $pid 2>/dev/null" && [ ! -s "$C/calls" ]'
}

# ---- 8節: 付ける
s_attach() {
new attach ok ok dirty; was=$(plain); ship; go; ok "付ける→編集時→再生中の順に1回ずつ" 'until_ "state idle" && [ "$(cut -d" " -f1,2 "$C/calls" | tr "\n" ,)" = "attach plain,edit gpu,play gpu," ]'
ok "道具と部品を置いてから開き、画面なし・本人の設定で流す" 'grep -qx Assets/ShoulderUpload/Editor/ShoulderUpload.cs "$C/files.attach" && grep -qx Assets/KohakoNavi/k.fbx "$C/files.attach" && grep -q -- --batchmode "$C/args.attach" && grep -qx "HOME=$A" "$C/env.attach"'
ok "前からあったファイルは、変わった・消えた・時刻だけ変わった物も、控えから戻る" '[ "$(plain)" = "$was" ] && [ "$(res 1 attach/restored.txt | sort | tr "\n" ,)" = "Assets/a b.png,Assets/csc.rsp,Packages/manifest.json," ]'
ok "ほかに増えた物は、消さずに知らせる" '[ -e "$O/Assets/added.asset" ] && [ "$(res 1 attach/added.txt)" = Assets/added.asset ]'
ok "複製の場面と部品は残り、道具と控えは残らない" '[ -s "$O/Assets/Scenes/IchihakoKohako.unity" ] && [ -e "$O/Assets/KohakoNavi/k.fbx" ] && [ ! -e "$O/Assets/ShoulderUpload" ] && [ ! -e "$S/backup" ]'
plan '2 attach edit'; ok "もう付いていれば、付け直さない" 'done_n 2 && [ "$(real)" = "attach " ] && [ "$(calls)" = "edit play edit " ]'
off; ok "外しても、付けた物は残る" 'gone && [ -s "$O/Assets/Scenes/IchihakoKohako.unity" ] && [ -e "$O/Assets/KohakoNavi/k.fbx" ]'
}
s_attachbad() {
local m; for m in fail crash; do new "attach$m" ok ok $m; was=$(plain); ship; go; ok "付ける段が$m: 検査へ進まず、作った物は残さず、元に戻る" 'until_ "state idle" && [ "$(cut -d" " -f1 "$C/calls")" = attach ] && [ ! -e "$O/Assets/KohakoNavi" ] && [ ! -e "$O/Assets/Scenes/IchihakoKohako.unity" ] && [ ! -e "$O/Assets/ShoulderUpload" ] && [ "$(plain)" = "$was" ]'; off; done
}
s_attachthere() {
new there ok ok; mkdir "$O/Assets/KohakoNavi"; echo mine > "$O/Assets/KohakoNavi/k.fbx"; ship; go; ok "同じ場所に前から物があれば、触らずに止まる" 'until_ "state idle" && [ ! -s "$C/calls" ] && [ "$(cat "$O/Assets/KohakoNavi/k.fbx")" = mine ]'; off; ok "外しても、その物は残る" '[ "$(cat "$O/Assets/KohakoNavi/k.fbx")" = mine ]'
}
s_edited() {
new edited ok ok; ship; go; until_ 'state idle'; echo mine >> "$O/Assets/Scenes/IchihakoKohako.unity"; echo v2 > "$C/k/navi/KohakoNavi/v2"; kit "$C/kit2.tgz"; echo "$(sum "$C/kit2.tgz") $(stat -c %s "$C/kit2.tgz")" > "$C/one/kit.txt"; until_ 'state kit'; put "$C/kit2.tgz" kit.tgz
ok "本人が手を入れた複製は、一式が替わっても付け直さない" 'until_ "state idle" && [ "$(real)" = "attach " ] && grep -q mine "$O/Assets/Scenes/IchihakoKohako.unity"'; off
}
s_cut() {
new cut ok ok wait; was=$(plain); ship; go; until_ '[ -e "$C/waiting.attach" ]'; kill -9 $pid; wait $pid 2>/dev/null; echo ok > "$C/attach"; ok "（途中で切れた時は、道具と壊れたファイルが残っている）" '[ -e "$O/Assets/ShoulderUpload" ] && [ "$(plain 2>/dev/null)" != "$was" ]'
go; ok "付ける途中で Pod が落ちたら、次の起動で元に戻してから、最初から付ける" 'until_ "state idle" && [ "$(real)" = "attach attach " ] && [ "$(calls)" = "edit play " ] && [ "$(plain)" = "$was" ] && [ ! -e "$O/Assets/ShoulderUpload" ]'; off
}
s_cutowner() {
new cutowner ok ok wait; ship; go; until_ '[ -e "$C/waiting.attach" ]'; kill -9 $pid; wait $pid 2>/dev/null; pkill -f "$T/bin/unity"; echo owner > "$O/Assets/a b.png"; open_owner; go
ok "本人が先に開いていたら、本人の変更を消さない。控えは残す" 'until_ "state yield" && [ "$(cat "$O/Assets/a b.png")" = owner ] && [ ! -e "$O/Assets/ShoulderUpload" ] && [ -e "$S/backup.kept/Assets/a b.png" ] && [ "$(real)" = "attach " ]'; kill $owner; off
}
# ---- 8節: 送る
s_early() {
new early ok crash; plan '1 upload'; ship; go; ok "確かめる段の前に頼まれても、送らない" 'done_n 1 && [ ! -s "$C/calls" ] && grep -q "済んでいないので送りません" "$C/log"'
plan 2; done_n 2; plan '3 upload'; ok "確かめる段が最後まで流れていなければ、送らない" 'done_n 3 && [ "$(real)" = "attach " ]'; off
}
s_upload() {
new upload ok ok ok ok; was=$(plain); ship; go; until_ 'state idle'; plan '2 upload play'; ok "ほかの依頼に混ざった upload では、送らない" 'done_n 2 && [ "$(real)" = "attach " ]'
plan '3 upload'; ok "頼むと、画面あり・本人の設定で1回だけ送る" 'done_n 3 && [ "$(real)" = "attach upload " ] && [ "$(grep ^upload "$C/calls")" = "upload gpu" ] && ! grep -q -- --batchmode "$C/args.upload" && grep -qx "HOME=$A" "$C/env.upload" && [ "$(res 3 upload/end)" = "ok avtr_new" ]'
ok "送った後も、前からあったファイルは同じ。新しい場面の変更は残る" '[ "$(plain)" = "$was" ] && grep -q with-id "$O/Assets/Scenes/IchihakoKohako.unity" && [ ! -e "$O/Assets/ShoulderUpload" ]'
plan '4 upload'; ok "2回目は送らない" 'done_n 4 && [ "$(real)" = "attach upload " ] && grep -q "もう送りません" "$C/log"'
kill $pid; wait $pid 2>/dev/null; echo upload2 > "$C/one/id"; go; until_ "[ -d $S/state/upload2 ]"; until_ 'state idle'; plan '7 upload'; ok "番号を変えて始め直しても、送らない" 'done_n 7 && [ "$(real)" = "attach upload " ]'; off
}
s_changed() {
new changed ok ok; ship; go; until_ 'state idle'; echo x >> "$O/Assets/Scenes/IchihakoKohako.unity"; plan '2 upload'; ok "確かめた後に場面が変わっていたら、送らない" 'done_n 2 && [ "$(real)" = "attach " ]'; off
}
s_retry() {
new retry ok ok ok early; ship; go; until_ 'state idle'; plan '2 upload'; done_n 2; echo ok > "$C/upload"; plan '3 upload'; ok "予約の前に止まったなら、頼み直せば送れる" 'done_n 3 && [ "$(real)" = "attach upload upload " ]'; ok "その時、書き出しで変わった場面は、確かめた時の中身へ戻してから送る" 'N="$O/Assets/Scenes/IchihakoKohako.unity"; grep -q "中身へ戻しました" "$C/log" && ! grep -q dry "$N" && grep -q with-id "$N"'; off
}
s_retrynew() { # 本番で起きた順: 前の番号で止まり、番号を変えて始め直すと、残っている同じ依頼がもう一度流れる
new retrynew ok ok ok early; ship; go; until_ 'state idle'; plan '2 upload'; done_n 2; echo ok > "$C/upload"; echo retry2 > "$C/one/id"; ok "番号を変えて始め直しても、戻してから1回だけ送る" 'until_ "[ -e $S/mark/sent ]" && until_ "state idle" && [ "$(real)" = "attach upload upload " ] && [ "$(calls)" = "edit play " ] && ! grep -q dry "$O/Assets/Scenes/IchihakoKohako.unity"'; off
}
s_retryedited() {
new retryedited ok ok ok early; ship; go; until_ 'state idle'; plan '2 upload'; done_n 2; echo mine >> "$O/Assets/Scenes/IchihakoKohako.unity"; echo ok > "$C/upload"; plan '3 upload'; ok "止まった後に本人が場面に手を入れていたら、戻さず、送らない" 'done_n 3 && [ "$(real)" = "attach upload " ] && grep -q mine "$O/Assets/Scenes/IchihakoKohako.unity"'; off
}
s_lost() {
new lost ok ok ok cut; ship; go; until_ 'state idle'; plan '2 upload'; done_n 2; echo unknown > "$C/verify"; plan '3 upload'; ok "送る途中で切れたら、次はサーバーを読むだけ" 'done_n 3 && [ "$(real)" = "attach upload verify " ] && [ -e "$S/mark/sending" ]'
echo absent > "$C/verify"; plan '4 upload'; done_n 4; echo ok > "$C/upload"; plan '5 upload'; ok "無いと分かった後だけ、頼み直せば送れる" 'done_n 5 && [ "$(real)" = "attach upload verify verify upload " ]'; off
}
s_lostoff() {
new lostoff ok ok ok cut; ship; go; until_ 'state idle'; plan '2 upload'; done_n 2; off; ok "成否が片付かないまま外されたら、印だけは残す" '[ -e "$S/mark/sending" ] && [ "$(ls "$S")" = mark ]'
}
s_waiting() {
new waiting ok ok ok wait; ship; go; until_ 'state idle'; plan '2 upload'; until_ '[ -e "$C/waiting.upload" ]'; ok "本人の操作が要る時は、記録に出す" 'until_ "grep -q 本人の操作待ち $C/log"'
mv "$C/one" "$C/away"; sleep 1.5; ok "OK 待ちの間に外されても、終わるまで閉じない" 'kill -0 $pid && [ ! -e "$S/mark/sent" ]'; touch "$C/go.upload"; ok "終わってから片付ける" 'until_ "! kill -0 $pid 2>/dev/null" && gone && [ "$(real)" = "attach upload " ]'
}
s_uploadowner() {
new upowner ok ok; ship; go; until_ 'state idle'; open_owner; until_ 'state yield'; plan '2 upload'; ok "本人の Unity が開いている間は、頼まれても送らない" 'sleep 1.5; [ "$(real)" = "attach " ]'; kill $owner; ok "閉じたら送る" 'done_n 2 && [ "$(real)" = "attach upload " ]'; off
}

# ---- 流す
par=(s_attach s_attachbad s_attachthere s_edited s_cut s_early s_upload s_changed s_retry s_retrynew s_retryedited s_lost s_lostoff s_waiting s_normal s_gpu s_crash s_cs s_playcrash s_bad s_scene s_touch s_swap s_open s_start s_none); seq=(s_cutowner s_uploadowner s_owner s_late s_running s_stall s_hub)
case "${want[*]}" in "") ;; par) seq=() ;; seq) par=() ;; *) par=(); seq=("${want[@]}") ;; esac # par・seq で半分ずつ（別々のコンテナなら同時に流せる）。名前を渡すと、その場面だけを流す
for f in "${par[@]}"; do $f > "$T/$f.out" 2>&1 & done; wait
for f in "${par[@]}"; do cat "$T/$f.out"; done; for f in "${seq[@]}"; do $f; done
[ ! -e "$T/failed" ] && echo "all ok" || { echo FAILED; exit 1; }
