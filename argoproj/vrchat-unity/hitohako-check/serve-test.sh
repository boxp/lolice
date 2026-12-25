#!/bin/bash
# serve.py の試験。期待値は vault の kohako-check-spec.md「例」の表から決めた（番号は表の番号）。公式 CLI は偽物に置き換える。
set -u
H="$(cd "$(dirname "$0")" && pwd)"; T=$(mktemp -d); pids=()
trap 'kill "${pids[@]}" 2>/dev/null; wait 2>/dev/null; rm -rf "$T"' EXIT
fail=0
ok() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }

# 偽の unity: 受けた引数を記録し、ログを書き、最後の引数（ok / rc=N / sleep=N / spawn=N）のとおりに振る舞う。
mkdir "$T/bin"
cat > "$T/bin/unity" <<'S'
#!/bin/bash
echo "$*" >> "$FAKE_CALLS"
log=$(sed -nE 's/.*(--log-file|-logFile) ([^ ]+).*/\2/p' <<< "$*")
printf '%s\n' "Unity Editor version" "[Licensing::Module] Serial number assigned to: F4-1234" "MachineBinding abc" "user a.b@example.com" \
  "No valid Unity Editor license found. Please activate your license." "[Licensing] Error: machine binding mismatch D7nTUn9/kg=" \
  "error CS0103: Unexpected token Serialized" "com.unity.burst@1.8.12" > "$log"
echo "[license] Serial number F4-1234"
echo result > "$HITOHAKO_OUT/result.txt"
rc=0
for a in $*; do case "$a" in
  spawn=*) setsid sleep "${a#*=}" & ;; sleep=*) sleep "${a#*=}" ;; rc=*) rc="${a#*=}" ;; esac; done
exit "$rc"
S
chmod +x "$T/bin/unity"
printf '%s' test-key | sha256sum | cut -d' ' -f1 > "$T/key.sha256"
echo '<license/>' > "$T/license.xml"
port=$((20000 + RANDOM % 12000)); N=$((100000 + $$ % 900000)) # N: この試験だけの sleep の長さ（プロセスの見分けに使う）

start() { # $1=名前 $2...=環境変数。URL・W（作業場所）・pid を決め、受付中になるまで待つ
  local n="$1"; shift
  port=$((port + 1)); URL="http://127.0.0.1:$port"; W="$T/$n"; mkdir -p "$W"
  env PATH="$T/bin:$PATH" FAKE_CALLS="$W/calls" CHECK_WORK="$W/work" CHECK_HOME="$W/home" CHECK_PORT=$port CHECK_BIND=127.0.0.1 \
    CHECK_KEY_FILE="$T/key.sha256" CHECK_LICENSE="$T/license.xml" CHECK_TERM="$W/term" CHECK_DISPLAY=off \
    CHECK_TARGETS=127.0.0.1:1 "$@" python3 -I "$H/serve.py" > "$W/log" 2>&1 &
  pid=$!; pids+=("$pid")
  for _ in $(seq 100); do state | grep -q '"idle"' && return; kill -0 "$pid" 2>/dev/null || break; sleep 0.05; done
  [ "$n" = closed ] || { echo "FAIL $n: 受け口が始まらない"; cat "$W/log"; exit 1; }
}
c() { curl -s -m 20 -H "X-Check-Key: ${K-test-key}" "$@"; }
code() { c -o /dev/null -w '%{http_code}' "$@"; }
state() { c "$URL/state"; }
put() { code --path-as-is -H "X-Check-Sha256: $(sha256sum < "${3-$1}" | cut -d' ' -f1)" -T "$1" "$URL/project/${4-p}/$2"; } # tar 場所 [sha256 の元]
run() { code -X POST --data "$1" "$URL/run"; }
until_idle() { for _ in $(seq 200); do state | jq -e '.state=="idle"' >/dev/null && return; sleep 0.05; done; }
ended() { for _ in $(seq 100); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done; wait "$pid"; } # 終了コード 0 なら真
tree() { (cd "$W/work/projects/p" 2>/dev/null && find . -path "./Assets/*" -type f -printf "%P\n" | sort | tr '\n' ' '); }
mkdir -p "$T/two" "$T/one"; echo a > "$T/two/a"; echo b > "$T/two/b"; echo c > "$T/one/c"
tar -C "$T/two" -cf "$T/two.tar" .; tar -C "$T/one" -cf "$T/one.tar" .
python3 - "$T" <<'P'
import io, sys, tarfile
for name, member, kind in (("up", "../x", None), ("abs", "/x", None), ("link", "x", tarfile.SYMTYPE)):
    with tarfile.open(f"{sys.argv[1]}/{name}.tar", "w") as t:
        i = tarfile.TarInfo(member)
        if kind: i.type, i.linkname = kind, "/etc/passwd"
        else: i.size = 1
        t.addfile(i, None if kind else io.BytesIO(b"x"))
P

start main
ok "1 合言葉なしは 403" '[ "$(curl -s -o /dev/null -w "%{http_code}" -T "$T/two.tar" "$URL/project/p/Assets/A")" = 403 ]'
ok "1 違う合言葉は 403" '[ "$(K=wrong put "$T/two.tar" Assets/A)" = 403 ] && [ -z "$(tree)" ]'
ok "2 2 ファイルを置く" '[ "$(put "$T/two.tar" Assets/A)" = 200 ] && [ "$(tree)" = "Assets/A/a Assets/A/b " ]'
ok "2 送り直すと丸ごと入れ替わる" '[ "$(put "$T/one.tar" Assets/A)" = 200 ] && [ "$(tree)" = "Assets/A/c " ]'
for x in up abs link; do
  ok "3 $x の tar は 400 で元のまま" '[ "$(put "$T/$x.tar" Assets/A)" = 400 ] && [ "$(tree)" = "Assets/A/c " ] && [ ! -e "$W/work/projects/p/x" ]'
done
head -c 700 "$T/two.tar" > "$T/cut.tar"
ok "3 途中で切れた tar も 400 で元のまま" '[ "$(put "$T/cut.tar" Assets/A "$T/two.tar")" = 400 ] && [ "$(tree)" = "Assets/A/c " ]'
ok "4 Library へは送れない" '[ "$(put "$T/one.tar" Library)" = 400 ]'
ok "4 外へ出る名前へは送れない" '[ "$(put "$T/one.tar" x/Packages "$T/one.tar" ..)" = 400 ] && [ ! -e "$W/work/x" ]'
ok "2 別の名前のプロジェクトは別" '[ "$(put "$T/two.tar" Files/A "$T/two.tar" q)" = 200 ] && [ -e "$W/work/projects/q/Files/A/a" ] && [ "$(tree)" = "Assets/A/c " ]'
ok "4 外へ出る場所へは送れない" '[ "$(put "$T/one.tar" Assets/../../x)" = 400 ] && [ ! -e "$W/work/x" ]'

ok "5 受け付ける" '[ "$(run "{\"id\":\"r5\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\",\"timeout\":60,\"args\":[\"-executeMethod\",\"A.B\"]},{\"name\":\"b\",\"verb\":\"open\",\"args\":[\"-x\"]},{\"name\":\"c\",\"verb\":\"open-batch\",\"args\":[\"-x\"]}]}")" = 202 ]'
until_idle
ok "5 状態 ok" '[ "$(state | jq -r ".run | .result, .steps[].result" | tr "\n" " ")" = "ok ok ok ok " ]'
P="$W/work/projects/p"; L="$W/work/raw/r5"; ED="$W/home/.vrchat-unity/editors/2022.3.22f1/Editor/Unity"
ok "5 run の引数" 'grep -qxF -- "--non-interactive run $P --editor-path $ED --log-file $L/a.log --no-tail --timeout 60 -- -executeMethod A.B" "$W/calls"'
ok "5 open の引数" 'grep -qxF -- "--non-interactive open $P --editor-path $ED --build-target StandaloneWindows64 --wait --args -logFile $L/b.log -x" "$W/calls"'
ok "5 open-batch の引数" 'grep -qxF -- "--non-interactive open $P --editor-path $ED --build-target StandaloneWindows64 --wait --batchmode --args -logFile $L/c.log -x" "$W/calls"'
ok "10 結果が tar で返る" 'mkdir "$T/got"; c "$URL/out/r5" | tar -x -C "$T/got" && [ "$(cat "$T/got/a/result.txt")" = result ]'
ok "10 ライセンス関係の行は返さない" '! grep -rqE "F4-1234|MachineBinding|example.com|D7nTUn9" "$T/got"'
ok "10 残す行は残る" 'grep -q "^No valid Unity Editor license found" "$T/got/a/editor.log" && grep -q "Unexpected token Serialized" "$T/got/a/editor.log" && grep -qF "com.unity.burst@1.8.12" "$T/got/a/editor.log" && grep -q "binding mismatch <…>" "$T/got/a/editor.log"'
ok "10 結果の外は読めない" '[ "$(code --path-as-is "$URL/out/../raw/r5")" = 400 ] && [ "$(code "$URL/out/none")" = 404 ]'
ok "同じ id は断る" '[ "$(run "{\"id\":\"r5\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\"}]}")" = 409 ]'
ok "知らない操作・空の工程・おかしな名前は 400" '[ "$(run "{\"id\":\"x\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"sh\"}]}")$(run "{\"id\":\"x\",\"project\":\"p\",\"steps\":[]}")$(run "{\"id\":\"../x\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\"}]}")$(run nonsense)" = 400400400400 ]'

run '{"id":"r6","project":"p","steps":[{"name":"a","verb":"run"},{"name":"b","verb":"run","args":["rc=3"]},{"name":"c","verb":"run"}]}' >/dev/null; until_idle
ok "6 失敗したら後ろは動かさない" '[ "$(state | jq -r ".run | .result, .steps[].result" | tr "\n" " ")" = "failed ok failed skipped " ] && [ "$(state | jq .run.steps[1].rc)" = 3 ]'
run '{"id":"r7","project":"p","steps":[{"name":"a","verb":"run","timeout":1,"args":["spawn='$N'5","sleep='$N'6"]}]}' >/dev/null; sleep 0.5
ok "7 前提: 切り離した子が動いている" 'pgrep -fx "sleep ${N}5" >/dev/null'
until_idle
ok "7 時間切れ" '[ "$(state | jq -r .run.steps[0].result)" = timeout ]'
ok "7 子プロセスも消える" '! pgrep -fx "sleep ${N}[56]" >/dev/null'
ok "7 終わったプロセスを溜めない" '! ps -o stat= --ppid "$pid" | grep -q Z'
run '{"id":"r8","project":"p","steps":[{"name":"a","verb":"run","args":["sleep='$N'7"]}]}' >/dev/null; sleep 0.3
ok "進み具合にログの終わりが出る（値は伏せる）" 'state | jq -r ".log[]" | grep -q "binding mismatch <…>"'
ok "8 実行中は 409" '[ "$(put "$T/one.tar" Assets/A)$(run "{\"id\":\"r8b\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\"}]}")" = 409409 ]'
ok "9 cancel" '[ "$(code -X POST "$URL/cancel")" = 200 ]'; until_idle
ok "9 canceled" '[ "$(state | jq -r .run.result)" = canceled ] && ! pgrep -fx "sleep ${N}7" >/dev/null'
ok "9 すぐ次を受け付ける" '[ "$(run "{\"id\":\"r9\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\"}]}")" = 202 ]'; until_idle
ok "12 stop で終わる" '[ "$(code -X POST "$URL/stop")" = 200 ] && ended'
ok "12 結果が残る" 'grep -q "^end: stop" "$W/term" && grep -q "^r6: failed a=ok b=failed(3) c=skipped" "$W/term" && [ "$(wc -c < "$W/term")" -le 4000 ]'
ok "標準出力に合言葉・パス・ログを出さない" '! grep -qE "test-key|/work/|Unity Editor version" "$W/log"'

start idle CHECK_IDLE_SECONDS=1
ok "12 放置で終わる" 'ended && grep -q "^end: idle" "$W/term"'
start life CHECK_MAX_SECONDS=2
run '{"id":"l","project":"p","steps":[{"name":"a","verb":"run","args":["sleep='$N'8"]}]}' >/dev/null
ok "12 全体の時間切れは実行中でも終わる" 'ended && grep -q "^end: time limit" "$W/term" && grep -q "^l: canceled" "$W/term" && ! pgrep -fx "sleep ${N}8" >/dev/null'
start term
run '{"id":"t","project":"p","steps":[{"name":"a","verb":"run","args":["sleep='$N'9"]}]}' >/dev/null; sleep 0.3; kill "$pid"
ok "12 SIGTERM で終わる" 'ended && grep -q "^end: terminated" "$W/term" && ! pgrep -fx "sleep ${N}9" >/dev/null'

start open1; busy=$port
start closed CHECK_TARGETS="127.0.0.1:1 127.0.0.1:$busy" CHECK_OUTBOUND_WAIT=1
ok "11 外へ出られるなら始めない" 'ended && grep -q "^end: outbound open: 127.0.0.1:$busy" "$W/term"'
port2=$((port + 500)); start late CHECK_TARGETS="127.0.0.1:$port2"
python3 -I -m http.server --bind 127.0.0.1 "$port2" >/dev/null 2>&1 & pids+=($!)
for _ in $(seq 100); do (exec 3<> "/dev/tcp/127.0.0.1/$port2") 2>/dev/null && break; sleep 0.05; done
ok "11 途中から外へ出られるなら実行しない" '[ "$(run "{\"id\":\"o\",\"project\":\"p\",\"steps\":[{\"name\":\"a\",\"verb\":\"run\"}]}")$(put "$T/one.tar" Assets/A)" = 503503 ] && [ ! -e "$W/calls" ]'
[ $fail = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
