# BOXP-1094 段階 2: 結果行の共通部分（仕様 vault Projects/codex-workspace-least-privilege/spec.md 決まり 15）。
# 1 段 1 行: ALTBUILD-PROBE variant=<V> step=<S> result=<pass|fail|skip|info> detail=<1 行>
# 失敗は結果として出すだけで、スクリプトは finish で必ず 0 で終わる。
# shellcheck shell=sh

report() {
  _d=$(printf '%s' "$3" | tr '\n\r\t' '   ' | sed 's/  */ /g; s/^ //; s/ $//' | cut -c1-400)
  printf 'ALTBUILD-PROBE variant=%s step=%s result=%s detail=%s\n' "$VARIANT" "$1" "$2" "$_d"
}

# run_step STEP COMMAND DESCRIPTION: COMMAND を sh で実行し、成功なら pass、失敗なら出力の末尾 3 行を添えて fail。
run_step() {
  _out=$(mktemp)
  if sh -c "$2" >"$_out" 2>&1; then
    report "$1" pass "$3"
    _rc=0
  else
    _rc=$?
    report "$1" fail "rc=$_rc $(tail -n 3 "$_out")"
  fi
  rm -f "$_out"
  return $_rc
}

# cgroupfs には普通のファイルを作れないので、子 cgroup の作成で書込可否を見る。
cgroup_writable() {
  if mkdir /sys/fs/cgroup/altbuild-probe-w 2>/dev/null; then rmdir /sys/fs/cgroup/altbuild-probe-w; echo yes; else echo no; fi
}

env_facts() {
  report env info "uid=$(id -u) uid_map=$(tr -s ' ' <"/proc/self/uid_map" | head -n 1) CapEff=$(awk '/^CapEff/{print $2}' /proc/self/status) kernel=$(uname -r) apparmor_restrict_unprivileged_userns=$(cat /proc/sys/kernel/apparmor_restrict_unprivileged_userns 2>/dev/null || echo unknown) cgroup_rw=$(cgroup_writable) node=${NODE_NAME:-unknown}"
}

finish() {
  report done info end
  exit 0
}
