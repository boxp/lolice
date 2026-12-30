#!/usr/bin/env bash
# loki の StatefulSet がスケール・削除で PVC を消さない設定になっているかを values で確かめる (BOXP-1521)。
# loki chart の singleBinary.persistence は既定が whenScaled: Delete / whenDeleted: Delete で、
# 値を消すと既定へ戻る。chart は static-manifest-check の render 対象外なので、ここで values を直接見る。
# 決まりは policy/kubernetes/statefulset_pvc_retention.rego と同じ (両方 Retain)。chart の既定へ戻らないよう、明示を求める。
# 使い方: bash tests/loki/pvc-retention-test.sh [values.yaml]
set -euo pipefail

values="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/argoproj/loki/helm/values.yaml}"
fail=0
for field in whenScaled whenDeleted; do
  got="$(yq -r ".singleBinary.persistence.${field} // \"(未指定=chart 既定の Delete)\"" "$values")"
  if [ "$got" != "Retain" ]; then
    echo "NG: singleBinary.persistence.${field} は Retain が必要です (現在 ${got}): $values" >&2
    fail=1
  fi
done
[ "$fail" -eq 0 ] || exit 1
echo "ok: loki singleBinary.persistence は whenScaled / whenDeleted とも Retain"
