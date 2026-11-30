#!/bin/sh
# BOXP-861: 上流 hiroppy/mf-dashboard の固定版を取得し、DB パッケージ（migration と合成データ seed）
# だけを使える状態にする。取得物は検証してから展開し、install script は実行しない。
set -eu

: "${MF_UPSTREAM_COMMIT:?}"
: "${MF_UPSTREAM_SHA256:?}"
: "${MF_PNPM_VERSION:?}"
SRC_DIR="${MF_SRC_DIR:-/opt/mf}"
TARBALL="/tmp/mf-dashboard.tar.gz"

if [ -f "$SRC_DIR/.prepared" ] && [ "$(cat "$SRC_DIR/.prepared")" = "$MF_UPSTREAM_COMMIT" ]; then
  echo "prepare: already prepared"
  exit 0
fi

node -e '
const [url, out] = process.argv.slice(1);
const res = await fetch(url);
if (!res.ok) { console.error("prepare: download failed: " + res.status); process.exit(1); }
const fs = await import("node:fs");
fs.writeFileSync(out, Buffer.from(await res.arrayBuffer()));
' "https://codeload.github.com/hiroppy/mf-dashboard/tar.gz/${MF_UPSTREAM_COMMIT}" "$TARBALL"

echo "${MF_UPSTREAM_SHA256}  ${TARBALL}" | sha256sum -c - >/dev/null || {
  echo "prepare: checksum mismatch" >&2
  exit 1
}

rm -rf "${SRC_DIR:?}"/* "$SRC_DIR"/.[!.]* 2>/dev/null || true
tar -xzf "$TARBALL" -C "$SRC_DIR" --strip-components=1
rm -f "$TARBALL"

cd "$SRC_DIR"
# 取り込みに要るのは packages/db（とその依存）と tsx だけ。web / crawler（Playwright）は入れない。
npm exec --yes "pnpm@${MF_PNPM_VERSION}" -- install --frozen-lockfile --ignore-scripts \
  --filter "@mf-dashboard/db..." --filter "mf-dashboard" >/tmp/prepare-install.log 2>&1 || {
  echo "prepare: dependency install failed" >&2
  tail -n 20 /tmp/prepare-install.log >&2
  exit 1
}
echo "$MF_UPSTREAM_COMMIT" > "$SRC_DIR/.prepared"
echo "prepare: ok"
