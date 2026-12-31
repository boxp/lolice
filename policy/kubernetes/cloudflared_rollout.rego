# cloudflared の入れ替え中に入口を止めない policy (BOXP-1014)
#
# tunnel token の交換 (reloader による再起動) や image 更新で cloudflared Pod が入れ替わる時、
# 新 Pod がトンネルに接続を登録する前に旧 Pod を止めると入口が止まる。
# /ready は接続を 1 本以上登録した時だけ 200 を返すので readinessProbe に使い、
# 旧 Pod を先に止める strategy を禁止する。
# 仕様: vault Projects/lolice-cloudflared-separation/spec.md「切り替え中も入口を止めない決まり」
# is_cloudflared / cloudflared_sidecar_exceptions は cloudflared_separation.rego、pod_spec は images.rego で定義している。
package main

rollout_target_kinds := {"Deployment", "StatefulSet", "DaemonSet"}

rollout_exempt if sprintf("%s/%s", [input.kind, input.metadata.name]) in cloudflared_sidecar_exceptions

has_cloudflared_container if {
	some c in pod_spec.containers
	is_cloudflared(c.image)
}

has_ready_probe(c) if c.readinessProbe.httpGet.path == "/ready"

deny contains msg if {
	input.kind in rollout_target_kinds
	not rollout_exempt
	some c in pod_spec.containers
	is_cloudflared(c.image)
	not has_ready_probe(c)
	msg := sprintf("%s/%s: cloudflared (container %q) に readinessProbe httpGet /ready が必要です。無いと入れ替え時に新 Pod の接続登録前に旧 Pod が止まります (BOXP-1014)", [input.kind, input.metadata.name, c.name])
}

deny contains msg if {
	input.kind == "Deployment"
	not rollout_exempt
	has_cloudflared_container
	input.spec.strategy.type == "Recreate"
	msg := sprintf("%s/%s: cloudflared の Deployment に strategy Recreate は使えません。旧 Pod が先に止まります (BOXP-1014)", [input.kind, input.metadata.name])
}

deny contains msg if {
	input.kind == "Deployment"
	not rollout_exempt
	has_cloudflared_container
	object.get(input.spec, "replicas", 1) <= 1
	mu := input.spec.strategy.rollingUpdate.maxUnavailable
	not mu in {0, "0%"}
	msg := sprintf("%s/%s: 1 台の cloudflared Deployment の maxUnavailable は 0 か \"0%%\" だけです (現在 %v)。旧 Pod が先に止まります (BOXP-1014)", [input.kind, input.metadata.name, mu])
}

# 決まり 7: tunnel token は 1 本しか有効にならないので、apply 後に新しい値を短い間で Secret へ写す。
# ただし 1 回確認するたびに KMS の復号が課金されるため、ふだんは 10m、token を変える前後だけ 1m にする (BOXP-1538)。
# 変える前に 1m へ戻す手順は同じ仕様の決まり 8。この policy は上限だけを見る。
# remoteRef.key / extract.key が -tunnel-token で終わる ExternalSecret は refreshInterval を 10 分以下の正の時間にする。
# 省略 (ESO 既定 1h)・"0" (更新しない)・読めない値は不可 (fail-closed)。
tunnel_token_refresh_max_ns := 600000000000

reads_tunnel_token if {
	some d in object.get(input.spec, "data", [])
	endswith(d.remoteRef.key, "-tunnel-token")
}

reads_tunnel_token if {
	some d in object.get(input.spec, "dataFrom", [])
	endswith(d.extract.key, "-tunnel-token")
}

tunnel_refresh_ok if {
	ns := time.parse_duration_ns(input.spec.refreshInterval)
	ns > 0
	ns <= tunnel_token_refresh_max_ns
}

deny contains msg if {
	input.kind == "ExternalSecret"
	reads_tunnel_token
	not tunnel_refresh_ok
	msg := sprintf("ExternalSecret/%s: tunnel token を読む ExternalSecret の refreshInterval は 10 分以下の正の時間にしてください (現在 %v)。ふだんは 10m、token を変える前は 1m です。長いと token 交換後に旧 token のまま再接続できず入口が止まります (BOXP-1014, BOXP-1538)", [input.metadata.name, object.get(input.spec, "refreshInterval", "<省略>")])
}
