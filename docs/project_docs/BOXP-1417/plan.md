# BOXP-1417: DORA の週次レビューを lolice 本番へ広げる

仕様の正本: Obsidian `Projects/lolice-dora-metrics/delivery-spec.md` 8 章。

- `delivery_metrics.bb production`（新）: 本番の収集器の値と、独立した原資料（Argo CD controller のログ、lolice の git、障害記録、workflow の一覧）を読み、前週比・遅い変更・照合の食い違いを `production.edn` に書く。読むだけで、本番・台帳・障害記録は変えない。
- `delivery_metrics.bb review`（既存）: `production.edn` から本番の節・Kubernetes 外の節・改善の効果を、今の週次の記録に足す。所見の知らせ方（notify / known / tracked・ack）は今の仕組みのまま。
- 権限・通信経路・定期 job は足さない。`codex-cron-scheduler` に今ある Grafana の読み取り proxy・kubectl の読み取り・gh / git だけを使う。
- 障害記録は変更失敗に足さず、結び付きの食い違いとして並べる。
- Lean / TLA+: 使わない（記録の並び → 値の入出力の関数で、並行する書き手がない）。
- 戻し方: この PR を revert する。週次の手順は `production` が失敗しても `review` を続ける。
