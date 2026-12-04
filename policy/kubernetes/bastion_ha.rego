# 踏み台 (bastion) と専用 cloudflared を複数ノードに分ける policy (BOXP-1026)
#
# 1 ノードの退避で Ansible の入口が全部消えないよう、両 Deployment を 2 Pod 以上・
# 必ず別ノード・新 Pod Ready 後に旧 Pod を消す更新にし、sshd のホスト鍵を 2 Pod で同じ Secret から読む。
# 仕様: vault Projects/lolice-bastion-ha/spec.md
package main

bastion_ha_targets := {"bastion", "bastion-cloudflared"}

bastion_ha_target if {
	input.kind == "Deployment"
	input.metadata.namespace == "bastion"
	input.metadata.name in bastion_ha_targets
}

# 自分の Pod ラベルを全部含む selector で、hostname ごとに必須の anti-affinity があるか
bastion_required_hostname_anti_affinity if {
	some term in input.spec.template.spec.affinity.podAntiAffinity.requiredDuringSchedulingIgnoredDuringExecution
	term.topologyKey == "kubernetes.io/hostname"
	labels := input.spec.template.metadata.labels
	count(term.labelSelector.matchLabels) > 0
	every k, v in term.labelSelector.matchLabels {
		labels[k] == v
	}
}

deny contains msg if {
	bastion_ha_target
	object.get(input.spec, "replicas", 1) < 2
	msg := sprintf("Deployment/%s: replicas は 2 以上にしてください (BOXP-1026)", [input.metadata.name])
}

deny contains msg if {
	bastion_ha_target
	not bastion_required_hostname_anti_affinity
	msg := sprintf("Deployment/%s: 同じ Deployment の Pod を別ノードに置く必須の podAntiAffinity (kubernetes.io/hostname) がありません (BOXP-1026)", [input.metadata.name])
}

deny contains msg if {
	bastion_ha_target
	ru := object.get(input.spec, ["strategy", "rollingUpdate"], {})
	not bastion_rollout_one_by_one(ru)
	msg := sprintf("Deployment/%s: 更新は maxSurge 1 / maxUnavailable 0 にしてください (新 Pod が Ready になるまで旧 Pod を消さない。退避と重なっても 1 Pod 残す) (BOXP-1026)", [input.metadata.name])
}

bastion_rollout_one_by_one(ru) if {
	object.get(ru, "maxSurge", null) == 1
	object.get(ru, "maxUnavailable", null) == 0
}

# sshd のホスト鍵は 2 Pod で同じ Secret から読む (Pod ごとの自動生成にしない)
bastion_host_keys_from_secret if {
	some c in input.spec.template.spec.containers
	c.name == "sshd"
	some m in c.volumeMounts
	m.mountPath == "/etc/ssh/keys"
	some v in input.spec.template.spec.volumes
	v.name == m.name
	srcs := {s.secret.name | some s in v.projected.sources; s.secret}
	srcs == {"bastion-host-key-rsa", "bastion-host-key-ecdsa", "bastion-host-key-ed25519"}
}

deny contains msg if {
	bastion_ha_target
	input.metadata.name == "bastion"
	not bastion_host_keys_from_secret
	msg := "Deployment/bastion: sshd のホスト鍵 (/etc/ssh/keys) を共有の Secret から載せてください。Pod ごとに鍵が違うと接続先次第で known_hosts が一致しません (BOXP-1026)"
}
