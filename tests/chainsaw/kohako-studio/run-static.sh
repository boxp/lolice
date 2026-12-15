#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
export REPO_ROOT="$root"
exec "$root/tests/chainsaw/kohako-studio/render-check.sh"
