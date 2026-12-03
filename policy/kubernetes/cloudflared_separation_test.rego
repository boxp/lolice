package main

# 期待値は vault Projects/lolice-cloudflared-separation/spec.md の「例」の表から取る (BOXP-980)。

cf_image := "docker.io/cloudflare/cloudflared:2026.12.0@sha256:cfe98613e211b393c5dd7dfd7adc4d302a16d87d7601b5f193edf343cc1e0254"

socat_image := "docker.io/alpine/socat:1.8.1.3@sha256:c95c67c1b4860a195bb2ea1351cb8388e1ec1bf4636633ccac7e0d19661ed5fe"

pod(kind, name, init, main) := {
	"kind": kind,
	"metadata": {"name": name},
	"spec": {"template": {"spec": {"initContainers": init, "containers": main}}},
}

separation_denials(obj) := {m | some m in deny with input as obj; contains(m, "cloudflared をアプリと同じ Pod")}

test_cloudflared_only_allowed if {
	count(separation_denials(pod("Deployment", "x-cloudflared", [], [{"name": "cloudflared", "image": cf_image}]))) == 0
}

test_cloudflared_with_socat_forwarder_allowed if {
	count(separation_denials(pod("Deployment", "bastion-cloudflared", [], [
		{"name": "cloudflared", "image": cf_image},
		{"name": "forwarder", "image": socat_image},
	]))) == 0
}

test_app_with_cloudflared_sidecar_denied if {
	count(separation_denials(pod("Deployment", "some-app", [], [
		{"name": "sshd", "image": "docker.io/panubo/sshd:1.5.0"},
		{"name": "cloudflared", "image": cf_image},
	]))) == 1
}

test_short_image_name_sidecar_denied if {
	count(separation_denials(pod("Deployment", "some-app", [], [
		{"name": "app", "image": "nginx:1.27.0"},
		{"name": "tunnel", "image": "cloudflare/cloudflared:2026.12.0@sha256:cfe98613e211b393c5dd7dfd7adc4d302a16d87d7601b5f193edf343cc1e0254"},
	]))) == 1
}

test_cloudflared_init_container_with_app_denied if {
	count(separation_denials(pod("StatefulSet", "some-app", [{"name": "cloudflared", "image": cf_image}], [{"name": "app", "image": "nginx:1.27.0"}]))) == 1
}

test_cronjob_sidecar_denied if {
	count(separation_denials({
		"kind": "CronJob",
		"metadata": {"name": "job"},
		"spec": {"jobTemplate": {"spec": {"template": {"spec": {"containers": [
			{"name": "job", "image": "alpine:3.20"},
			{"name": "cloudflared", "image": cf_image},
		]}}}}},
	})) == 1
}

test_app_without_cloudflared_ignored if {
	count(separation_denials(pod("Deployment", "some-app", [], [{"name": "app", "image": "nginx:1.27.0"}]))) == 0
}

test_hermes_agent_pending_exception_allowed if {
	count(separation_denials(pod("Deployment", "hermes-agent", [], [
		{"name": "hermes-agent", "image": "ghcr.io/boxp/arch/hermes-agent:latest"},
		{"name": "cloudflared", "image": cf_image},
	]))) == 0
}

test_exception_is_kind_specific if {
	count(separation_denials(pod("StatefulSet", "hermes-agent", [], [
		{"name": "hermes-agent", "image": "ghcr.io/boxp/arch/hermes-agent:latest"},
		{"name": "cloudflared", "image": cf_image},
	]))) == 1
}

# 段階1 (BOXP-980): bastion は別 Deployment と並走中のため例外。段階2で sidecar を消し、例外とこのテストを「不可」へ反転する。
test_bastion_stage1_exception_allowed if {
	count(separation_denials(pod("Deployment", "bastion", [], [
		{"name": "sshd", "image": "docker.io/panubo/sshd:1.5.0"},
		{"name": "cloudflared", "image": cf_image},
	]))) == 0
}
