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

# 決まり 7: tunnel token を読む ExternalSecret の refreshInterval (BOXP-1014、上限は BOXP-1538 で 10 分)。
# 期待値は vault Projects/lolice-cloudflared-separation/spec.md「新しい tunnel token を Pod に届ける決まり」の表から取る。

tunnel_es(key, spec_extra) := {
	"kind": "ExternalSecret",
	"metadata": {"name": "x-tunnel-es"},
	"spec": object.union(spec_extra, {"data": [{"secretKey": "tunnel-token", "remoteRef": {"key": key}}]}),
}

test_tunnel_es_10m_allowed if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "10m"}))) == 0
}

test_tunnel_es_10m0s_allowed if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "10m0s"}))) == 0
}

# token を変える前後は 1m に戻す (決まり 8)。
test_tunnel_es_1m_allowed if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "1m"}))) == 0
}

test_tunnel_es_30s_allowed if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "30s"}))) == 0
}

test_tunnel_es_1h_denied if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "1h"}))) == 1
}

test_tunnel_es_10m1s_denied if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "10m1s"}))) == 1
}

test_tunnel_es_missing_denied if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {}))) == 1
}

test_tunnel_es_zero_denied if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "0"}))) == 1
}

test_tunnel_es_unparsable_denied if {
	count(rollout_denials(tunnel_es("x-tunnel-token", {"refreshInterval": "soon"}))) == 1
}

tunnel_es_datafrom(interval) := {
	"kind": "ExternalSecret",
	"metadata": {"name": "x-tunnel-es"},
	"spec": {"refreshInterval": interval, "dataFrom": [{"extract": {"key": "x-tunnel-token"}}]},
}

test_tunnel_es_datafrom_10m_allowed if {
	count(rollout_denials(tunnel_es_datafrom("10m"))) == 0
}

test_tunnel_es_datafrom_1h_denied if {
	count(rollout_denials(tunnel_es_datafrom("1h"))) == 1
}

test_non_tunnel_es_1h_out_of_scope if {
	count(rollout_denials(tunnel_es("grafana-api-key", {"refreshInterval": "1h"}))) == 0
}
