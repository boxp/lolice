#!/bin/sh
# BOXP-1094 段階 2 の 2 回目（設計 B4）: hostUsers: false・privileged なしの Pod の dockerd で入れ子 k3s を切り分ける。
# 段: env → daemon（overlay2）→ run → host-dev → k3s-default（1 回目と同じ引数）→ k3s-noqos（kubepods cgroup を作らない）。
# 仕様: vault Projects/codex-workspace-least-privilege/spec.md 決まり 11〜13・15〜19。
set +e
VARIANT=b4-k3s
. /probe/lib.sh
export DOCKER_HOST=unix:///var/run/docker.sock
BUSYBOX=docker.io/library/busybox:1.37.0-musl
K3S=docker.io/rancher/k3s:v1.37.2-k3s1

env_facts

# 非特権コンテナの /sys/fs/cgroup は読取専用なので、cgroup 名前空間の中で書ける cgroup2 を mount し直す（1 回目と同じ）。
if [ "$(cgroup_writable)" = no ]; then
  if mount -o remount,rw /sys/fs/cgroup 2>/dev/null || { umount /sys/fs/cgroup 2>/dev/null; mount -t cgroup2 cgroup2 /sys/fs/cgroup; }; then
    report cgroup-remount info "writable=$(cgroup_writable)"
  else
    report cgroup-remount fail "remount and fresh cgroup2 mount both failed"
  fi
fi

rm -f /var/run/docker.pid /var/run/docker.sock
dind dockerd --host=unix:///var/run/docker.sock --storage-driver=overlay2 >/tmp/dockerd.log 2>&1 &
DOCKERD_PID=$!
i=0; STARTED=
while [ $i -lt 40 ]; do
  if timeout 10 docker version >/dev/null 2>&1; then STARTED=1; break; fi
  kill -0 "$DOCKERD_PID" 2>/dev/null || break
  sleep 1; i=$((i + 1))
done
if [ -z "$STARTED" ]; then
  report daemon fail "$(tail -n 3 /tmp/dockerd.log)"
  for s in run host-dev k3s-default-node k3s-default-pod k3s-noqos-node k3s-noqos-pod; do report "$s" skip "dockerd did not start"; done
  finish
fi
report daemon pass "driver=$(timeout 10 docker info --format '{{.Driver}}' 2>/dev/null) cgroup=$(timeout 10 docker info --format '{{.CgroupVersion}}/{{.CgroupDriver}}' 2>/dev/null)"

timeout 300 docker pull -q "$BUSYBOX" >/dev/null 2>&1
run_expect run "timeout 180 docker run --rm $BUSYBOX echo altbuild-probe" altbuild-probe "docker run with exit 0 and the exact output"

# 決まり 17・19: 名前に依らず全ブロックデバイスを見る。見えたら（読めなくても）fail。loop は数だけ出す（detail を埋めないため）。
HOSTDEV=$(timeout 60 docker run --rm --privileged "$BUSYBOX" sh -c '
  found=""; loops=0
  for d in /dev/* /dev/*/*; do
    [ -b "$d" ] || continue
    case "$d" in /dev/loop*) loops=$((loops + 1)); continue ;; esac
    if dd if="$d" of=/dev/null bs=512 count=1 2>/dev/null; then found="$found $d:readable"; else found="$found $d:present"; fi
  done
  [ "$loops" -gt 0 ] && found="$found loop-devices:$loops"
  echo "devs=${found:-none}"' 2>&1)
judge_hostdev $? "$HOSTDEV"

# Pod の cgroup 木で型が domain でないもの（threaded・domain invalid など）。最大 10 件。
cgroup_types() {
  find /sys/fs/cgroup -mindepth 2 -name cgroup.type 2>/dev/null | while read -r f; do
    t=$(cat "$f" 2>/dev/null)
    [ "$t" = domain ] || printf '%s=%s ' "${f#/sys/fs/cgroup/}" "$t"
  done | cut -c1-300
}

# k3s_try NAME [k3s server の追加引数...]: node Ready と Pod Running を測る。各 docker 呼び出しに期限を付ける。
k3s_try() {
  name=$1; shift
  timeout 60 docker rm -f k3s >/dev/null 2>&1
  if ! timeout 300 docker run -d --privileged --name k3s "$K3S" server --disable=traefik,metrics-server "$@" >/tmp/k3s.id 2>&1; then
    report "$name-node" fail "$(tail -n 3 /tmp/k3s.id)"
    report "$name-pod" skip "k3s container did not start"
    return
  fi
  i=0; READY=; TYPES=
  while [ $i -lt 150 ]; do
    t=$(cgroup_types); [ -n "$t" ] && TYPES=$t
    if timeout 20 docker exec k3s kubectl get nodes 2>/dev/null | grep -q ' Ready '; then READY=1; break; fi
    timeout 10 docker inspect -f '{{.State.Running}}' k3s 2>/dev/null | grep -q true || break
    sleep 2; i=$((i + 1))
  done
  report "$name-cgroup-types" info "${TYPES:-all domain}"
  if [ -z "$READY" ]; then
    report "$name-node" fail "running=$(timeout 10 docker inspect -f '{{.State.Running}}/{{.State.ExitCode}}' k3s 2>&1) $(timeout 30 docker logs k3s 2>&1 | grep -E 'level=fatal|invalid state' | tail -n 2)"
    report "$name-pod" skip "node not Ready"
    timeout 60 docker rm -f k3s >/dev/null 2>&1
    return
  fi
  report "$name-node" pass "node Ready after about $((i * 2))s"
  j=0; PHASE=
  while [ $j -lt 60 ]; do
    # 起動直後は default の ServiceAccount がまだ無く作成が拒否されるので、Pod が出来るまで作り直す。
    timeout 20 docker exec k3s kubectl get pod probe >/dev/null 2>&1 \
      || timeout 20 docker exec k3s kubectl run probe --image="$BUSYBOX" --restart=Never -- sleep 30 >/dev/null 2>&1
    PHASE=$(timeout 20 docker exec k3s kubectl get pod probe -o jsonpath='{.status.phase}' 2>/dev/null)
    [ "$PHASE" = Running ] || [ "$PHASE" = Succeeded ] && break
    sleep 3; j=$((j + 1))
  done
  if [ "$PHASE" = Running ] || [ "$PHASE" = Succeeded ]; then
    report "$name-pod" pass "pod $PHASE after about $((j * 3))s"
  else
    report "$name-pod" fail "phase=${PHASE:-none} $(timeout 30 docker exec k3s kubectl describe pod probe 2>&1 | tail -n 3)"
  fi
  timeout 60 docker rm -f k3s >/dev/null 2>&1
}

k3s_try k3s-default
k3s_try k3s-noqos --kubelet-arg=cgroups-per-qos=false --kubelet-arg=enforce-node-allocatable=

kill "$DOCKERD_PID" 2>/dev/null
finish
