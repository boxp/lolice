# cloudflared をアプリと同じ Pod に置かない policy (BOXP-980)
#
# cloudflared の更新 (Renovate の自動 merge を含む) でアプリ Pod が作り直されないよう、
# cloudflared を含む Pod には tunnel 側の転送役 (alpine/socat) 以外のコンテナを置かせない。
# 仕様: vault Projects/lolice-cloudflared-separation/spec.md
# pod_spec / containers は images.rego で定義している。
package main

is_cloudflared(image) if regex.match(`^(docker\.io/)?cloudflare/cloudflared([:@]|$)`, image)

# tunnel の origin が localhost 固定の既存トンネルを変えずに分けるための TCP 転送役
is_tunnel_forwarder(image) if regex.match(`^(docker\.io/)?alpine/socat([:@]|$)`, image)

# 移行待ちの例外 (kind/name)。移行が済んだら消す。
cloudflared_sidecar_exceptions := {
	# BOXP-980: dashboard が loopback 専用で、分けるには認証境界の Owner 判断が要る。
	"Deployment/hermes-agent",
	# BOXP-980 段階1: 別 Deployment bastion-cloudflared と並走中。段階2で sidecar を消して例外も消す。
	"Deployment/bastion",
}

deny contains msg if {
	some cf in containers
	is_cloudflared(cf.image)
	not sprintf("%s/%s", [input.kind, input.metadata.name]) in cloudflared_sidecar_exceptions
	some c in containers
	not is_cloudflared(c.image)
	not is_tunnel_forwarder(c.image)
	msg := sprintf("%s/%s: cloudflared をアプリと同じ Pod に置けません (container %q)。cloudflared は別 Deployment に分けてください (BOXP-980)", [input.kind, input.metadata.name, c.name])
}
