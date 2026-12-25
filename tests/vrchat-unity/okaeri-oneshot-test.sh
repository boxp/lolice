#!/bin/bash
# oneshot/run.sh（読むだけ、BOXP-1409 CD-09・CD-10）の試験。期待値は vault の okaeri-room-upload-spec.md「今の状態」の表と例から決めた。
set -u
R="$(cd "$(dirname "$0")/../.." && pwd)"; H="$R/argoproj/vrchat-unity/oneshot"
T=$(mktemp -d); trap 'pkill -f "$T/" 2>/dev/null; rm -rf "$T"' EXIT
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; touch "$T/failed"; fi; }
until_() { for _ in $(seq 100); do eval "$1" && return 0; sleep 0.1; done; return 1; }
U=1b2c3d4e-0000-4a4a-8b8b-0123456789ab

# 文の取り出しと伏せ方。「入力 => 期待」。安全を確かめられない時は「!番号」、無しは「-」
( . "$H/run.sh"
while IFS= read -r line; do in=${line%% => *}; want=${line##* => }
  got=$(printf '%b\n' "$in" | pick); rc=$?; case $rc in 0) ;; 1) got="-$got" ;; *) got="!$rc$got" ;; esac
  ok "$line" '[ "$got" = "$want" ]'; [ "$got" = "$want" ] || echo "       実際: $got"
done <<L
before\\ncontentId must be an avatar ID\\ncontentId must be second => contentId must be an avatar ID
Error: "contentId must be an 'avtr_' or \`wrld_\` ID" => contentId must be an 'avtr_' or \`wrld_\` ID"
contentId must be an \\xe2\\x80\\x9cavatarId\\xe2\\x80\\x9d => contentId must be an "avatarId"
contentId must match /^(avtr|wrld)_[0-9a-f]{8}\$/ => contentId must match /^(avtr|wrld)_[0-9a-f]{8}\$/
contentId must be a UUIDv4 string.  Please retry as Taro => contentId must be a UUIDv4 string.
contentId must be an ID, got wrld_$U => contentId must be an ID, got <VALUE>
contentId must be an ID, received: Taro Yamada => contentId must be an ID, received: <VALUE>
contentId must not be wrld_$U here => contentId must not be wrld_<ID> here
contentId must not be $U here => contentId must not be <ID> here
contentId must be an ID (see https://example.com/a?b=c now => contentId must be an ID (see <URL> now
contentId must be owned by boxp@example.com ok => contentId must be owned by <MAIL> ok
contentId must be under 1234567 or 64 => contentId must be under <NUM> or 64
contentId must be aaaaaaaaaaaaaaaaaaaaaaaa1 ok => contentId must be <LONG> ok
contentId must be a valid token abc => !3
contentId must be \\xe3\\x81\\x82 => !4
contentId must be a \\x1b[31mred\\x1b[0m => contentId must be a red
contentId must be a \\x07 bell => !4
contentId must be \\xff\\xfe => !5
contentId must  => !2
contentId must be an ＂avatar id＂ => contentId must be an "avatar id"
contentId must be an ＂avtr＿＊＂⁄＂wrld＿＊＂ => contentId must be an "avtr_*"/"wrld_*"
contentId must be a world​ id․ Retry as Taro => contentId must be a world id.
contentId must be owned by boxp＠example․com => contentId must be owned by <MAIL>
contentId must be at https˸⁄⁄example․com⁄x ok => contentId must be at <URL> ok
contentId must be ＂wrld＿$U＂ => contentId must be "wrld_<ID>"
contentId must be a Ｔｏｋｅｎ abc => !3
contentId must be † or 山田 => !4
contentId must be † id => contentId must be <U+2020> id
contentId must not be auth_abcd-ef here => contentId must not be <ID> here
contentId must be valid. retry later => contentId must be valid.
contentId must be an ID, e.g. avatar or world => contentId must be an ID, e.g. avatar or world
nothing here => -
L
long="contentId must be $(printf 'word %.0s' $(seq 60))"
ok "120字まで" '[ "$(pick <<< "$long" | tr -d "\n" | wc -c)" = 120 ]'
ok "伏せてから切る（切れ目の ID も残らない）" '! pick <<< "contentId must be $(printf "a%.0s" $(seq 90)) wrld_$U" | grep -q 1b2c'
)

# 動き: 1度だけ読み、書かず、Unity も通信も呼ばず、id の変化と撤去に従う
mkdir "$T/bin"; for c in unity vrchat-unity-vgl curl xterm pkill kill; do printf '#!/bin/bash\necho %s >> "%s/calls"\n' $c "$T" > "$T/bin/$c"; done; chmod +x "$T/bin/"*; : > "$T/calls"
start() { C="$T/$1"; L="$C/work/.ops/okaeri-upload/okaeri-20261224-2"; mkdir -p "$C/one" "$L"; cp "$H/run.sh" "$H/id" "$C/one/"; }
go() { find "$C/work" -printf '%p %s %T@\n' | sort > "$C/before"; PATH="$T/bin:$PATH" VRCHAT_UNITY_WORK="$C/work" OKAERI_TICK=0.1 bash "$C/one/run.sh" > "$C/log" 2>&1 & pid=$!; }
start found; printf 'x\ncontentId must be an avatar ID\n' > "$L/gui.log"; go
ok "文を出す" 'until_ "grep -q \"理由の文: contentId must be an avatar ID\" $C/log"'
sleep 0.5; ok "1度だけ出して待つ" '[ "$(grep -c 理由の文 "$C/log")" = 1 ] && kill -0 $pid'
printf 'echo 新しい処理\n' > "$C/one/run.sh.new"; mv "$C/one/run.sh.new" "$C/one/run.sh"; echo next > "$C/one/id"
ok "id が変わったら新しい処理に替わる" 'until_ "grep -q 新しい処理 $C/log"'
find "$C/work" -printf '%p %s %T@\n' | sort > "$C/after"; ok "ファイルを書かない" 'cmp -s "$C/before" "$C/after"'
start none; echo x > "$L/gui.log"; go; ok "文が無い" 'until_ "grep -q 該当の文は無い $C/log"'
rm "$C/one/"*; ok "撤去されたら終わる" 'until_ "! kill -0 $pid 2>/dev/null" && grep -q 外されたので終わります "$C/log"'
start nofile; go; ok "ファイルが無い" 'until_ "grep -q ログが無い $C/log"'; rm "$C/one/"*
start odd; printf 'contentId must be a secret abc\n' > "$L/gui.log"; go; ok "想定外は中身を出さない" 'until_ "grep -q 認証を示す語がある $C/log" && ! grep -q abc "$C/log"'; rm "$C/one/"*
ok "Unity・通信・ほかの処理の停止を呼ばない" '[ ! -s "$T/calls" ]'
ok "ConfigMap に送信の道具が無い" '! grep -rqE "OkaeriUpload|BuildAndUpload" "$H" && ! grep -q OkaeriUpload "$R/argoproj/vrchat-unity/kustomization.yaml"'
[ ! -e "$T/failed" ] && echo "全部合格"
