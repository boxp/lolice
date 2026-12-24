# BOXP-1403: VRChat の接触の信号（OSC・UDP）を本人の WARP だけから家の BFF へ

仕様の正本は Obsidian の `Projects/kohako-home/vrchat-room-spec.md`。全体の計画は boxp/arch の `docs/project_docs/BOXP-1403/plan.md`。

- `service-vrchat-osc.yaml`: 固定 ClusterIP `10.104.181.161`、UDP 9001。LoadBalancer・NodePort にしない。
- `deployment-vrchat-osc-tunnel.yaml`: この用途だけの cloudflared（QUIC）。private route の UDP は http2 では運べないため、既存の tunnel とは分ける。
- `networkpolicy.yaml`: BFF の UDP 9001 は専用 tunnel の Pod からだけ。tunnel の Pod は DNS・Cloudflare・BFF の 9001 にだけ出られる。
- `deployment-bff.yaml`: `KOHAKO_VRCHAT_OSC_PORT=9001`。BFF が口を開くのは、本人が家の `?vrchat=1` で始めている間だけ。

## 順番

boxp/arch の PR の merge・apply（tunnel token を SSM へ置く）が先。後ならこの PR の tunnel の Pod は起動できない（BFF と家の会話には影響しない）。merge で BFF が 1 回入れ替わる（単一 replica の Recreate。約 20〜35 秒）。

## 戻し方

通り道だけ止めるなら `kohako-vrchat-osc-tunnel` の replicas を 0 に。全部戻すならこの PR を revert。保存データは無い。
