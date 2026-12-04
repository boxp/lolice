package main

# 期待値は vault Projects/lolice-cloudflared-separation/spec.md「切り替え中も入口を止めない決まり」の表から取る (BOXP-1014)。

rollout_cf_image := "docker.io/cloudflare/cloudflared:2026.12.0@sha256:cfe98613e211b393c5dd7dfd7adc4d302a16d87d7601b5f193edf343cc1e0254"

ready_probe := {"httpGet": {"path": "/ready", "port": 2000}, "periodSeconds": 10}

cf_deploy(name, spec_extra, container_extra) := {
	"kind": "Deployment",
	"metadata": {"name": name},
	"spec": object.union(spec_extra, {"template": {"spec": {"containers": [object.union({"name": "cloudflared", "image": rollout_cf_image}, container_extra)]}}}),
}

rollout_denials(obj) := {m | some m in deny with input as obj; contains(m, "BOXP-1014")}

test_ready_probe_default_strategy_allowed if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 1}, {"readinessProbe": ready_probe}))) == 0
}

test_liveness_only_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 1}, {"livenessProbe": ready_probe}))) == 1
}

test_metrics_path_probe_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {}, {"readinessProbe": {"httpGet": {"path": "/metrics", "port": 2000}}}))) == 1
}

test_tcp_probe_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {}, {"readinessProbe": {"tcpSocket": {"port": 2000}}}))) == 1
}

test_recreate_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"strategy": {"type": "Recreate"}}, {"readinessProbe": ready_probe}))) == 1
}

test_single_replica_max_unavailable_one_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 1, "strategy": {"rollingUpdate": {"maxUnavailable": 1}}}, {"readinessProbe": ready_probe}))) == 1
}

test_default_replicas_max_unavailable_percent_denied if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"strategy": {"rollingUpdate": {"maxUnavailable": "100%"}}}, {"readinessProbe": ready_probe}))) == 1
}

test_single_replica_max_unavailable_zero_allowed if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 1, "strategy": {"type": "RollingUpdate", "rollingUpdate": {"maxUnavailable": 0, "maxSurge": 1}}}, {"readinessProbe": ready_probe}))) == 0
}

test_single_replica_max_unavailable_zero_percent_allowed if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 1, "strategy": {"rollingUpdate": {"maxUnavailable": "0%"}}}, {"readinessProbe": ready_probe}))) == 0
}

test_two_replicas_max_unavailable_one_allowed if {
	count(rollout_denials(cf_deploy("x-cloudflared", {"replicas": 2, "strategy": {"rollingUpdate": {"maxUnavailable": 1}}}, {"readinessProbe": ready_probe}))) == 0
}

test_without_cloudflared_ignored if {
	count(rollout_denials({
		"kind": "Deployment",
		"metadata": {"name": "app"},
		"spec": {"strategy": {"type": "Recreate"}, "template": {"spec": {"containers": [{"name": "app", "image": "nginx:1.27.0"}]}}},
	})) == 0
}

test_statefulset_without_probe_denied if {
	count(rollout_denials({
		"kind": "StatefulSet",
		"metadata": {"name": "x"},
		"spec": {"template": {"spec": {"containers": [{"name": "cloudflared", "image": rollout_cf_image}]}}},
	})) == 1
}

test_hermes_agent_pending_exception_allowed if {
	count(rollout_denials({
		"kind": "Deployment",
		"metadata": {"name": "hermes-agent"},
		"spec": {"template": {"spec": {"containers": [
			{"name": "hermes-agent", "image": "ghcr.io/boxp/arch/hermes-agent:latest"},
			{"name": "cloudflared", "image": rollout_cf_image},
		]}}},
	})) == 0
}
