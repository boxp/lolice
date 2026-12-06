#!/bin/sh
# BOXP-1094 段階 2（設計 B4）: hostUsers: false・privileged なしの Pod で dockerd がどこまで動くか。
# 段: env → daemon（overlay2 → vfs → vfs+iptables なし）→ build → run → run-net → host-dev → k3s。
# 仕様: vault Projects/codex-workspace-least-privilege/spec.md 決まり 11〜17。
set +e
VARIANT=b4-dockerd
. /probe/lib.sh
# image の既定の DOCKER_HOST（tcp://docker:2375）ではなく、この Pod の中の unix ソケットへ。
export DOCKER_HOST=unix:///var/run/docker.sock

env_facts

# 非特権コンテナの /sys/fs/cgroup は読取専用で mount されるので、cgroup 名前空間の中で書ける cgroup2 を mount し直す。
if [ "$(cgroup_writable)" = no ]; then
  if mount -o remount,rw /sys/fs/cgroup 2>/dev/null || { umount /sys/fs/cgroup 2>/dev/null; mount -t cgroup2 cgroup2 /sys/fs/cgroup; }; then
    report cgroup-remount info "writable=$(cgroup_writable)"
  else
    report cgroup-remount fail "remount and fresh cgroup2 mount both failed"
  fi
fi

start_dockerd() {
  rm -f /var/run/docker.pid /var/run/docker.sock
  # dind は cgroup v2 の入れ子（/init へ移す・controller を有効化）を行う docker:dind 同梱の wrapper。
  dind dockerd --host=unix:///var/run/docker.sock "$@" >/tmp/dockerd.log 2>&1 &
  DOCKERD_PID=$!
  i=0
  while [ $i -lt 40 ]; do
    docker version >/dev/null 2>&1 && return 0
    kill -0 "$DOCKERD_PID" 2>/dev/null || return 1
    sleep 1; i=$((i + 1))
  done
  return 1
}

stop_dockerd() {
  kill "$DOCKERD_PID" 2>/dev/null
  i=0
  while kill -0 "$DOCKERD_PID" 2>/dev/null && [ $i -lt 20 ]; do sleep 1; i=$((i + 1)); done
}

STARTED=
for flags in "--storage-driver=overlay2" "--storage-driver=vfs" "--storage-driver=vfs --iptables=false --ip6tables=false"; do
  # shellcheck disable=SC2086
  if start_dockerd $flags; then
    report daemon pass "flags=$flags driver=$(docker info --format '{{.Driver}}' 2>/dev/null) cgroup=$(docker info --format '{{.CgroupVersion}}/{{.CgroupDriver}}' 2>/dev/null)"
    STARTED=1
    break
  fi
  report daemon fail "flags=$flags $(tail -n 3 /tmp/dockerd.log)"
  stop_dockerd
done

if [ -z "$STARTED" ]; then
  for s in build run run-net host-dev k3s-node k3s-pod; do report "$s" skip "dockerd did not start"; done
  finish
fi

mkdir -p /tmp/ctx
printf 'FROM docker.io/library/busybox:1.37.0-musl\nRUN echo altbuild-probe > /ok && cat /ok\n' >/tmp/ctx/Dockerfile
run_step build "timeout 300 docker build -q -t altbuild-probe:1 /tmp/ctx" "docker build (BuildKit) of a RUN step"
run_step run "timeout 120 docker run --rm altbuild-probe:1 cat /ok | grep -qx altbuild-probe" "docker run of the built image"
run_step run-net "timeout 60 docker run --rm docker.io/library/busybox:1.37.0-musl sh -c 'nslookup deb.debian.org && wget -q -O /dev/null http://deb.debian.org/debian/'" "nested container resolves a name and reaches HTTP"

# 決まり 17: 入れ子の特権コンテナでノードのブロックデバイスが見えない・開けないこと（見えたら fail）。
HOSTDEV=$(timeout 60 docker run --rm --privileged docker.io/library/busybox:1.37.0-musl sh -c '
  found=""
  for d in /dev/nvme* /dev/sd* /dev/vd*; do
    [ -e "$d" ] || continue
    if dd if="$d" of=/dev/null bs=512 count=1 2>/dev/null; then found="$found $d:readable"; else found="$found $d:present"; fi
  done
  echo "devs=${found:-none}"' 2>&1)
case "$HOSTDEV" in
  *readable*) report host-dev fail "$HOSTDEV" ;;
  devs=*) report host-dev pass "$HOSTDEV" ;;
  *) report host-dev fail "nested privileged run failed: $HOSTDEV" ;;
esac

# 入れ子 k3s（自律 run の使い捨て k3s と同じ形）。node Ready と Pod Running まで。
if timeout 120 docker run -d --privileged --name k3s docker.io/rancher/k3s:v1.37.2-k3s1 server --disable=traefik,metrics-server >/tmp/k3s.id 2>&1; then
  i=0; READY=
  while [ $i -lt 60 ]; do
    if docker exec k3s kubectl get nodes 2>/dev/null | grep -q ' Ready '; then READY=1; break; fi
    docker inspect -f '{{.State.Running}}' k3s 2>/dev/null | grep -q true || break
    sleep 5; i=$((i + 1))
  done
  if [ -n "$READY" ]; then
    report k3s-node pass "node Ready after $((i * 5))s"
    j=0; PHASE=
    while [ $j -lt 36 ]; do
      # 起動直後は default の ServiceAccount がまだ無く作成が拒否されるので、Pod が出来るまで作り直す。
      docker exec k3s kubectl get pod probe >/dev/null 2>&1 \
        || docker exec k3s kubectl run probe --image=docker.io/library/busybox:1.37.0-musl --restart=Never -- sleep 30 >/dev/null 2>&1
      PHASE=$(docker exec k3s kubectl get pod probe -o jsonpath='{.status.phase}' 2>/dev/null)
      [ "$PHASE" = Running ] || [ "$PHASE" = Succeeded ] && break
      sleep 5; j=$((j + 1))
    done
    if [ "$PHASE" = Running ] || [ "$PHASE" = Succeeded ]; then
      report k3s-pod pass "pod $PHASE after $((j * 5))s"
    else
      report k3s-pod fail "phase=${PHASE:-none} $(docker exec k3s kubectl describe pod probe 2>&1 | tail -n 3)"
    fi
  else
    report k3s-node fail "$(docker logs --tail 3 k3s 2>&1)"
    report k3s-pod skip "node not Ready"
  fi
  docker rm -f k3s >/dev/null 2>&1
else
  report k3s-node fail "$(cat /tmp/k3s.id)"
  report k3s-pod skip "k3s container did not start"
fi

stop_dockerd
finish
