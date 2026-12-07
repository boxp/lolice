#!/usr/bin/env bash
# BOXP-1091: run pack_e2e_test.go against the real Longhorn backupstore code (manual, not CI).
# Needs docker. E2E_CRYPT=1 puts rclone crypt in front of the store (BOXP-1102).
# The backupstore commit is the one longhorn-engine v1.12.2 vendors.
# The docker daemon may not share this filesystem, so everything goes in as a tar.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
commit=e14d5880bb6f6ebb146b5b95a0f0a2b5592ba04a
rclone_url=https://downloads.rclone.org/v1.76.0/rclone-v1.76.0-linux-amd64.zip
rclone_sha=b00f00b3266c3764413afe599d3ec316f6f43b3e0ea8a0bc1d186d2133e46df7
bb_bin="$(command -v bb)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
cp "$here/pack_e2e_test.go" "$repo/argoproj/longhorn-gdrive-test/pack/pack-s3.clj" "$bb_bin" "$tmp/"
tar -C "$tmp" -c . | docker run --rm -i golang:1.26 bash -c "
set -euo pipefail
mkdir -p /w && tar -C /w -x && cd /w
apt-get -qq update >/dev/null && apt-get -qq install -y unzip >/dev/null
curl -sfLo rclone.zip $rclone_url && echo '$rclone_sha  rclone.zip' | sha256sum -c - >/dev/null
unzip -qj rclone.zip '*/rclone' -d /usr/local/bin && install -m755 bb /usr/local/bin/bb
git clone -q https://github.com/longhorn/backupstore bs && cd bs && git checkout -q $commit
cp /w/pack_e2e_test.go ./pack_e2e_test.go
mkdir -p /w/remote /w/work
export RCLONE_CONFIG=/dev/null RCLONE_CONFIG_GD_TYPE=alias RCLONE_CONFIG_GD_REMOTE=/w/remote
if [ "${E2E_CRYPT:-0}" = 1 ]; then
  # BOXP-1102 (spec.md §7.11.3): the adapter writes through rclone crypt, as pack-s3-crypt does.
  export RCLONE_CONFIG_GDC_TYPE=crypt RCLONE_CONFIG_GDC_REMOTE=gd:boxp1102-crypt RCLONE_CONFIG_GDC_FILENAME_ENCRYPTION=standard
  export RCLONE_CONFIG_GDC_DIRECTORY_NAME_ENCRYPTION=true
  export RCLONE_CONFIG_GDC_PASSWORD=\$(printf %s e2e-key | rclone obscure -) RCLONE_CONFIG_GDC_PASSWORD2=\$(printf %s e2e-salt | rclone obscure -)
fi
export PACK_SCRIPT=/w/pack-s3.clj PACK_RCLONE_BIN=/usr/local/bin/rclone PACK_WORK=/w/work PACK_RCLONE_LOG=/w/work/rclone.log
export PACK_REMOTE=gd:boxp1091-pack PACK_SECRET=e2e-secret
[ "${E2E_CRYPT:-0}" = 1 ] && export PACK_REMOTE=gdc:
echo store: PACK_REMOTE=\$PACK_REMOTE
export AWS_ACCESS_KEY_ID=boxp1091 AWS_SECRET_ACCESS_KEY=e2e-secret AWS_ENDPOINTS=http://127.0.0.1:18080
go test -count=1 -run TestPackS3E2E -v -timeout 20m . 2>&1 | grep -v '^time=' | tail -${E2E_TAIL:-120}
left=\$(find /w/remote -type f | wc -l); echo files-left: \$left; test \$left -eq 0
"
