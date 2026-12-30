package main

# 期待値は statefulset_pvc_retention.rego 冒頭の決まり (BOXP-1521) から取る。

pvc_sts(spec_extra) := {
	"kind": "StatefulSet",
	"metadata": {"name": "db"},
	"spec": object.union({"volumeClaimTemplates": [{"metadata": {"name": "data"}}]}, spec_extra),
}

pvc_retention_denials(obj) := {m | some m in deny with input as obj; contains(m, "BOXP-1521")}

test_both_retain_allowed if {
	count(pvc_retention_denials(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Retain", "whenDeleted": "Retain"}}))) == 0
}

# 省略時の Kubernetes の既定は Retain
test_policy_omitted_allowed if {
	count(pvc_retention_denials(pvc_sts({}))) == 0
}

test_one_field_omitted_allowed if {
	count(pvc_retention_denials(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Retain"}}))) == 0
}

# 2026-12-30 の loki と同じ設定
test_both_delete_denied_per_field if {
	count(pvc_retention_denials(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Delete", "whenDeleted": "Delete"}}))) == 2
}

test_when_scaled_delete_denied if {
	count(pvc_retention_denials(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Delete", "whenDeleted": "Retain"}}))) == 1
}

# 変更前の langfuse と同じ設定
test_when_deleted_delete_denied if {
	count(pvc_retention_denials(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Retain", "whenDeleted": "Delete"}}))) == 1
}

# volumeClaimTemplates が無ければ消える PVC も無い
test_no_volume_claim_templates_ignored if {
	obj := {"kind": "StatefulSet", "metadata": {"name": "x"}, "spec": {"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Delete", "whenDeleted": "Delete"}}}
	count(pvc_retention_denials(obj)) == 0
}

test_other_kind_ignored if {
	obj := object.union(pvc_sts({"persistentVolumeClaimRetentionPolicy": {"whenScaled": "Delete"}}), {"kind": "Deployment"})
	count(pvc_retention_denials(obj)) == 0
}
