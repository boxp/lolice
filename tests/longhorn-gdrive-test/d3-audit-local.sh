#!/usr/bin/env bash
# BOXP-1102 (spec.md §7.11.3): run the audit script of d3.clj against a local rclone crypt
# folder (manual, not CI; needs docker and bb). Ciphertext only -> full ok; one plaintext
# file mixed in -> detected; only empty folders left -> empty ok; the keys are never printed.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
img=docker.io/rclone/rclone:1.76.0@sha256:7cbeec24a44f206067597c0368be4de90ae19a64d5113c7d1938bd737a81e466
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
(cd "$repo" && bb -e "(load-file \"argoproj/longhorn-gdrive-test/pack/d3.clj\") (spit \"$tmp/audit.sh\" d3/audit-script)")
tar -C "$tmp" -c audit.sh | docker run --rm -i --entrypoint sh -e CRYPT_PASSWORD=pw-local-1 -e CRYPT_SALT=salt-local-2 -e D3_RAW=/raw "$img" -c '
set -eu
mkdir -p /w && tar -C /w -x
export RCLONE_CONFIG=/dev/null
expect() { out=$(sh /w/audit.sh "$1"); echo "$out" | grep D3-AUDIT; echo "$out" | grep -q "$2" || { echo "FAIL: $3"; exit 1; }; }
expect empty "\"raw_files\":0,.*\"err\":\"\"" "no folder is empty"
mkdir -p /src/packs /src/idx /src/meta/backupstore/volumes/ab/cd/boxp1102-d3-src
head -c 5000000 /dev/urandom > /src/packs/0001.pack
printf "{\"blocks\":[[\"backupstore/volumes/ab/x.blk\",0,10]]}" > /src/idx/0000000001.json
printf "{\"Name\":\"boxp1102-d3-src\",\"CreatedTime\":\"2026\",\"Blocks\":[{\"BlockChecksum\":\"aa\"}]}" > /src/meta/backupstore/volumes/ab/cd/boxp1102-d3-src/volume.cfg
ob() { printf %s "$1" | rclone obscure -; }
export RCLONE_CONFIG_C_TYPE=crypt RCLONE_CONFIG_C_REMOTE=/raw RCLONE_CONFIG_C_FILENAME_ENCRYPTION=standard \
  RCLONE_CONFIG_C_DIRECTORY_NAME_ENCRYPTION=true RCLONE_CONFIG_C_PASSWORD=$(ob pw-local-1) RCLONE_CONFIG_C_PASSWORD2=$(ob salt-local-2)
rclone copy /src c:
expect full "\"raw_files\":3,\"plain_names\":0,\"magic_ok\":3,\"raw_marker_hits\":0,\"plain_marker_hits\":[1-9][0-9]*,\"dec_files\":3,\"dec_packs\":1,\"dec_idx\":1,\"dec_meta\":1,\"wrong_files\":0" "ciphertext only"
mkdir -p /raw/meta && cp /src/meta/backupstore/volumes/ab/cd/boxp1102-d3-src/volume.cfg /raw/meta/volume.cfg
expect full "\"raw_files\":4,\"plain_names\":1,\"magic_ok\":3,\"raw_marker_hits\":[1-9]" "plaintext detected"
rm -rf /raw/meta
CRYPT_PASSWORD=other-key expect full "\"dec_files\":0" "a wrong key decrypts nothing"
find /raw -type f -delete
expect empty "\"raw_files\":0,.*\"err\":\"\"" "only empty folders left"
if sh /w/audit.sh empty 2>&1 | grep -q -e pw-local-1 -e salt-local-2; then echo "FAIL: key printed"; exit 1; fi
echo d3-audit-local: ok
'
