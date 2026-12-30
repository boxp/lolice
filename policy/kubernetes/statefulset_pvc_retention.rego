# StatefulSet を縮小・削除しても PVC を消さない policy (BOXP-1521)
#
# persistentVolumeClaimRetentionPolicy が Delete の StatefulSet は、0 へのスケール (whenScaled) や
# StatefulSet 自体の削除 (whenDeleted) で volumeClaimTemplates の PVC を消す。StorageClass の reclaimPolicy が
# Delete なので Longhorn volume も一緒に消える。2026-12-30 に loki を保守のため 0 へスケールして
# 最大 90 日分のログを失った (BOXP-1288)。
# 決まり: volumeClaimTemplates を持つ StatefulSet は whenScaled・whenDeleted とも Retain にする
# (省略時の Kubernetes の既定は Retain なので、省略も可)。PVC を消す時は手順を踏んで手で消す。
# 手順: docs/statefulset-maintenance.md
# helm chart から作る StatefulSet (loki) は render 対象外なので tests/loki/pvc-retention-test.sh で values を見る。
package main

pvc_retention_fields := {"whenScaled", "whenDeleted"}

deny contains msg if {
	input.kind == "StatefulSet"
	count(object.get(input.spec, "volumeClaimTemplates", [])) > 0
	some field in pvc_retention_fields
	value := object.get(input.spec, ["persistentVolumeClaimRetentionPolicy", field], "Retain")
	value != "Retain"
	msg := sprintf("StatefulSet/%s: persistentVolumeClaimRetentionPolicy.%s は Retain にしてください (現在 %v)。Delete はスケールや削除で PVC とデータを消します (BOXP-1521、docs/statefulset-maintenance.md)", [input.metadata.name, field, value])
}
