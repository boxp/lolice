#!/bin/sh
# BOXP-1094 段階 2（設計 B2・B4）: BuildKit で Dockerfile をビルドし OCI に出力できるか。
# VARIANT は Job の env で渡す（b2-buildkit-rootless・b2u-buildkit-rootless・b4-buildkitd）。
# rootless の image では buildctl-daemonless.sh が rootlesskit 経由で buildkitd を起こす。
# 仕様: vault Projects/codex-workspace-least-privilege/spec.md 決まり 11〜17。
set +e
. /probe/lib.sh

env_facts

mkdir -p /tmp/ctx /tmp/out
printf 'FROM docker.io/library/busybox:1.37.0-musl\nRUN echo altbuild-probe > /ok && cat /ok\n' >/tmp/ctx/Dockerfile
run_step build "timeout 600 buildctl-daemonless.sh build --frontend dockerfile.v0 --local context=/tmp/ctx --local dockerfile=/tmp/ctx --output type=oci,dest=/tmp/out/image.tar && test -s /tmp/out/image.tar" "Dockerfile with a RUN step built and exported as OCI"
finish
