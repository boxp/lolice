#!/bin/bash
# BOXP-1014: ARK のログに出るパスワードを Loki へ送る前に伏せる Alloy の stage を
# 本物の Alloy で動かして確かめる。期待値は Obsidian の現行仕様
# Projects/ark-log-redaction/spec.md の例の表から取っている（実装の出力から写していない）。
#
# 使い方: tests/grafana-alloy/test_ark_password_redaction.sh
# 前提: docker が使えること。ALLOY_IMAGE で image を差し替えられる。
set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
ALLOY_IMAGE="${ALLOY_IMAGE:-docker.io/grafana/alloy:v1.7.0}"
CONFIGMAP="$REPO_DIR/argoproj/grafana-alloy/configmap.yaml"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/alloy-ark-test.XXXXXX")"
CONTAINER=""
cleanup() {
  if [ -n "$CONTAINER" ]; then docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; fi
  rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); echo "PASS: $1"; }
fail() { FAIL=$((FAIL + 1)); echo "FAIL: $1"; }

sed -n '/^  config.alloy: |$/,$ { /^  config.alloy: |$/d; s/^    //; p; }' "$CONFIGMAP" >"$WORK/config.alloy"
BLOCK="$(sed -n '/\/\/ BEGIN BOXP-1014 ark-password-redaction/,/\/\/ END BOXP-1014 ark-password-redaction/p' "$WORK/config.alloy")"
if [ -z "$BLOCK" ]; then
  fail "config.alloy に 'BEGIN BOXP-1014 ark-password-redaction' の stage がある"
  echo "RESULT: $PASS passed, $FAIL failed"
  exit 1
fi
# 本番の loki.process "pods" の中で stage.cri の後にあること
PODS_PROCESS="$(sed -n '/^loki.process "pods" {/,/^}/p' "$WORK/config.alloy")"
if printf '%s\n' "$PODS_PROCESS" | grep -q 'BEGIN BOXP-1014 ark-password-redaction'; then
  pass "伏字の stage は本番の loki.process \"pods\" の中にある"
else
  fail "伏字の stage は本番の loki.process \"pods\" の中にある"
fi
if printf '%s\n' "$PODS_PROCESS" | awk '/stage.cri/{c=NR} /BEGIN BOXP-1014 ark-password-redaction/{b=NR} END{exit !(c && b && c < b)}'; then
  pass "伏字の stage は stage.cri の後にある"
else
  fail "伏字の stage は stage.cri の後にある"
fi

mkdir -p "$WORK/fixtures"
# 仕様の例の表（入力）
cat >"$WORK/fixtures/ark.log" <<'FIX'
Admin Password: s3cretValue
Server Password: 
[2026.11.15-11.35.35:662][  8]Commandline:  Ragnarok_WP?SessionName=onitiku-server?RCONPort=27020?ServerAdminPassword=s3cretValue?ServerPassword=joinPw -WinLiveMaxPlayers=10
2026-11-15 11:18:40,170 WARN: SERVER_PASSWORD is not set
RCON_PASSWORD = abc def
rcon password: abc def
FIX
cat >"$WORK/fixtures/bot.log" <<'FIX'
bot RCON Password: botSecret1
FIX
cat >"$WORK/fixtures/other.log" <<'FIX'
other Admin Password: s3cretValue
FIX

{
  cat <<'H'
loki.source.file "t" {
  targets = [
    {"__path__" = "/work/fixtures/ark.log", "namespace" = "ark-survival-ascended", "container" = "ark-server"},
    {"__path__" = "/work/fixtures/bot.log", "namespace" = "ark-discord-bot", "container" = "bot"},
    {"__path__" = "/work/fixtures/other.log", "namespace" = "other", "container" = "app"},
  ]
  forward_to = [loki.process.t.receiver]
  tail_from_end = false
}
loki.process "t" {
  forward_to = [loki.echo.out.receiver]
H
  printf '%s\n' "$BLOCK"
  cat <<'H'
}
loki.echo "out" {}
H
} >"$WORK/harness.alloy"

CONTAINER="$(docker create "$ALLOY_IMAGE" run /work/harness.alloy --storage.path=/tmp/alloy)"
docker cp "$WORK/." "$CONTAINER:/work" >/dev/null
docker start "$CONTAINER" >/dev/null
sleep 8
docker logs "$CONTAINER" >"$WORK/out.log" 2>&1 || true

if grep -q 'level=error' "$WORK/out.log"; then
  fail "Alloy が設定を読み込める"
  grep 'level=error' "$WORK/out.log" | head -5
fi

# loki.echo は entry="..." の後に labels=... を出す
entries() { grep "component_id=loki.echo.out" "$WORK/out.log" | sed -n 's/.* entry="\(.*\)" labels=.*/\1/p'; }
check() {
  if entries | grep -qxF -- "$2"; then pass "$1"; else fail "$1 (expected: $2)"; fi
}
check "Admin Password: の値を行末まで伏せる" 'Admin Password: <redacted>'
check "値が空なら変えない" 'Server Password: '
check "Commandline の ?...Password= を全て伏せ、区切りで止める" \
  '[2026.11.15-11.35.35:662][  8]Commandline:  Ragnarok_WP?SessionName=onitiku-server?RCONPort=27020?ServerAdminPassword=<redacted>?ServerPassword=<redacted> -WinLiveMaxPlayers=10'
check "直後が : / = でない行は変えない" '2026-11-15 11:18:40,170 WARN: SERVER_PASSWORD is not set'
check "= の形は空白で止まる" 'RCON_PASSWORD = <redacted> def'
check ": の形は小文字でも行末まで伏せる" 'rcon password: <redacted>'
check "ark-discord-bot の行も伏せる" 'bot RCON Password: <redacted>'
check "他 namespace の行は変えない" 'other Admin Password: s3cretValue'
N="$(entries | grep -c . || true)"
if [ "$N" = "8" ]; then pass "全8行が出力された"; else fail "全8行が出力された ($N 行)"; fi
LEAK="$(entries | grep -v '^other ' | grep -c 's3cretValue\|joinPw\|botSecret1' || true)"
if [ "$LEAK" = "0" ]; then pass "対象 namespace の出力に値が残らない"; else fail "対象 namespace の出力に値が残らない ($LEAK 行)"; fi

echo "RESULT: $PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
