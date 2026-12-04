# kustomization.yaml の remote resource に関する policy (BOXP-266)
#
# github.com を参照する resource (kube-prometheus, image-updater など。argocd base は BOXP-1008 で vendor に取り込み済み) は
# Renovate が ?ref= を更新する。branch 名や HEAD ではなく固定 tag (vX.Y.Z / X.Y.Z) を要求する。
# 固定 tag の後ろには取得の timeout（&timeout=<秒>s、BOXP-913）だけ付けてよい。
package main

deny contains msg if {
	input.kind == "Kustomization"
	some r in input.resources
	regex.match(`^(https?://)?github\.com/`, r)
	not regex.match(`\?ref=v?[0-9]+\.[0-9]+\.[0-9]+(&timeout=[0-9]+s)?$`, r)
	msg := sprintf("remote resource %q は ?ref=<固定 tag> にしてください", [r])
}
