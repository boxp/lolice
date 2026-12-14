# BOXP-1255: 停電復帰時に kube-vip が leader を選べない問題の根本対策

現行仕様: Obsidian `Projects/kube-vip-control-plane-vip/spec.md`（spec_feature: kube-vip-control-plane-vip）。

## 調査結果（2026-12-14 19:40–19:55 UTC）

- 全 CP（shanghai-1〜3）は 18:33:40 UTC に同時起動（停電復帰）。
- Loki: 18:35–19:02Z、kube-vip 3 Pod すべてが in-cluster config の `https://10.96.0.1:443`（ClusterIP）で Lease 取得に失敗（timeout / dial tcp）。
- 同時刻 kube-proxy は kubeconfig `server: https://192.168.10.99:6443`（VIP）へ `no route to host` で Service/Node を list できず、ClusterIP の iptables 規則を作れていない。
- → **kube-vip → ClusterIP → kube-proxy → VIP → kube-vip** の循環依存。全 CP が同時に起動した時だけ顕在化する。
- 本人が 19:02:47Z に shanghai-1 で `sudo ip addr add 192.168.10.99/32 dev end0`（journal で確認）。19:02:58Z に kube-vip が Lease 取得。
- 現在: VIP は shanghai-1 にだけ 1 件（kube-vip の Service VIP と同じ `deprecated` フラグ付き = kube-vip が再設定済み）。shanghai-2/3 には無い。netplan/systemd/cron/rc.local に永続設定なし。→ 手動分は削除しない（leader の正規 VIP と同一エントリ）。次の leader 移動で kube-vip が外すことを確認する。
- kubelet.conf は各 CP とも自ノード IP。apiserver 証明書の SAN に各ノード IP あり。

## 変更

`argoproj/kube-vip/daemonset.yaml` に以下を追加し、kube-vip を自ノードの kube-apiserver へ直接つなぐ:

```yaml
- name: KUBERNETES_SERVICE_HOST
  valueFrom: {fieldRef: {fieldPath: status.hostIP}}
- name: KUBERNETES_SERVICE_PORT
  value: "6443"
```

Service VIP（svc_enable / plndr-svcs-lock）、VIP アドレス、Lease 設定は変えない。

## 検証

- 回帰テスト `tests/chainsaw/kube-vip/clusterip-independence.sh`（chainsaw の kube-vip suite から実行）: kind ノードで raw/OUTPUT に `10.96.0.1:443` DROP を入れ、
  - 対照（上書きなし = 変更前と同じ接続先）: Lease を取れない
  - repo の設定: Lease を取り VIP を付ける
  ローカル kind（v1.35）で両方確認済み。変更前の manifest では expect-acquire が失敗することも確認。
- Lean・TLA+ は使わない: 接続先の設定 1 箇所の変更で、順序に依存する新しい規則がない（Lease の排他は client-go の leader election）。

## 反映と実機確認

1. merge 後、Argo CD が DaemonSet を rolling update（maxUnavailable=1 → CP は 1 台ずつ）。
2. 各 Pod 更新後に確認: kube-vip ログの接続先が `<nodeIP>:6443`、Lease の renew 継続、VIP が holder の 1 台だけ、`/readyz`、Node Ready、etcd/apiserver の up。
3. leader Pod（shanghai-1）の更新で leader が移る → 新 holder に VIP、shanghai-1 から VIP が消える = 手動措置の解消を確認。
4. 停止・切戻し条件: VIP が 2 台に付く / 30 秒以上どこにも無い / API・quorum・Node 健全性の悪化。
   - 切戻し: revert PR を merge（Argo は 10.96.0.1 経由で API を読むので VIP 無しでも同期可）。
   - 緊急: Lease holder（無ければ 1 台）でだけ `sudo ip addr add 192.168.10.99/32 dev end0`。操作は `sudo kubectl --kubeconfig /etc/kubernetes/admin.conf --server https://<nodeIP>:6443`（VIP 非依存、shanghai-2 で実証済み）。

## 未検証

- 実機の全停電・全 CP 同時再起動は再現しない（チケットの制約）。kind で循環の片側（ClusterIP 不達）を再現した回帰検証のみ。
- kube-proxy の VIP 依存そのもの（worker の kubelet/kube-proxy は VIP が付くまで API に届かない）は残る。VIP が自動で付けば解消する。
