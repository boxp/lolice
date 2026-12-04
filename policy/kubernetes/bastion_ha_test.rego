package main

# 期待値は vault Projects/lolice-bastion-ha/spec.md の「決まり」と「例」から取る (BOXP-1026)。

ha_denials(obj) := {m | some m in deny with input as obj; contains(m, "BOXP-1026")}

anti_affinity(labels) := {"podAntiAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": [{
	"topologyKey": "kubernetes.io/hostname",
	"labelSelector": {"matchLabels": labels},
}]}}

host_keys_volume := {"name": "host-keys", "projected": {"sources": [
	{"secret": {"name": "bastion-host-key-rsa"}},
	{"secret": {"name": "bastion-host-key-ecdsa"}},
	{"secret": {"name": "bastion-host-key-ed25519"}},
]}}

sshd_with_keys := {"name": "sshd", "image": "docker.io/panubo/sshd:1.5.0", "volumeMounts": [{"name": "host-keys", "mountPath": "/etc/ssh/keys"}]}

deploy(name, app, replicas, strategy, affinity, containers, volumes) := {
	"kind": "Deployment",
	"metadata": {"name": name, "namespace": "bastion"},
	"spec": {
		"replicas": replicas,
		"strategy": strategy,
		"template": {
			"metadata": {"labels": {"app": app}},
			"spec": {"affinity": affinity, "containers": containers, "volumes": volumes},
		},
	},
}

one_by_one := {"type": "RollingUpdate", "rollingUpdate": {"maxSurge": 1, "maxUnavailable": 0}}

good_bastion := deploy("bastion", "bastion", 2, one_by_one, anti_affinity({"app": "bastion"}), [sshd_with_keys], [host_keys_volume])

good_cloudflared := deploy("bastion-cloudflared", "cloudflared", 2, one_by_one, anti_affinity({"app": "cloudflared"}), [{"name": "cloudflared", "image": "x:1"}], [])

test_good_bastion_allowed if count(ha_denials(good_bastion)) == 0

test_good_cloudflared_allowed if count(ha_denials(good_cloudflared)) == 0

test_single_replica_denied if {
	count(ha_denials(json.patch(good_bastion, [{"op": "replace", "path": "/spec/replicas", "value": 1}]))) == 1
}

test_missing_replicas_denied if {
	count(ha_denials(json.patch(good_cloudflared, [{"op": "remove", "path": "/spec/replicas"}]))) == 1
}

test_preferred_only_anti_affinity_denied if {
	obj := json.patch(good_cloudflared, [{"op": "replace", "path": "/spec/template/spec/affinity", "value": {"podAntiAffinity": {"preferredDuringSchedulingIgnoredDuringExecution": [{"weight": 100, "podAffinityTerm": {"topologyKey": "kubernetes.io/hostname", "labelSelector": {"matchLabels": {"app": "cloudflared"}}}}]}}}])
	count(ha_denials(obj)) == 1
}

test_anti_affinity_on_other_labels_denied if {
	count(ha_denials(json.patch(good_bastion, [{"op": "replace", "path": "/spec/template/spec/affinity", "value": anti_affinity({"app": "cloudflared"})}]))) == 1
}

test_anti_affinity_on_zone_denied if {
	obj := json.patch(good_bastion, [{"op": "replace", "path": "/spec/template/spec/affinity/podAntiAffinity/requiredDuringSchedulingIgnoredDuringExecution/0/topologyKey", "value": "topology.kubernetes.io/zone"}])
	count(ha_denials(obj)) == 1
}

test_default_surge_rollout_denied if {
	count(ha_denials(json.patch(good_cloudflared, [{"op": "remove", "path": "/spec/strategy"}]))) == 1
}

test_per_pod_generated_host_keys_denied if {
	obj := json.patch(good_bastion, [
		{"op": "replace", "path": "/spec/template/spec/containers/0/volumeMounts", "value": []},
		{"op": "replace", "path": "/spec/template/spec/volumes", "value": []},
	])
	count(ha_denials(obj)) == 1
}

test_partial_host_keys_denied if {
	obj := json.patch(good_bastion, [{"op": "remove", "path": "/spec/template/spec/volumes/0/projected/sources/2"}])
	count(ha_denials(obj)) == 1
}

test_other_namespace_ignored if {
	count(ha_denials(json.patch(good_bastion, [
		{"op": "replace", "path": "/metadata/namespace", "value": "other"},
		{"op": "replace", "path": "/spec/replicas", "value": 1},
	]))) == 0
}

# maxSurge 0 / maxUnavailable 1 は、Deployment の旧 Pod 削除と PDB 経由の退避が重なると 0 Pod になり得るので拒否
test_delete_before_ready_rollout_denied if {
	obj := json.patch(good_bastion, [{"op": "replace", "path": "/spec/strategy/rollingUpdate", "value": {"maxSurge": 0, "maxUnavailable": 1}}])
	count(ha_denials(obj)) == 1
}
