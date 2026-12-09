# BOXP-1161: lolice のアラートを日次で確認し、必要な障害を INC 起票・対応につなぐ

仕様の正本は Obsidian vault `Projects/lolice-incident-recovery/spec.md` 12 章。ここは実装の見取り図。

## ねらい

即時の経路（自動起票・Alertmanager の通知）はそのままにして、毎日 09:30 JST に監視アラートと障害記録を照らし合わせる。

- 即時の経路が取りこぼした機能停止（`auto_incident="true"`）を起票・合流する（`incident.bb auto-open --source daily`。同じ key の未解消は 1 件のまま）。
- 起票の対象でない warning・critical のうち「24 時間以上続いている」「範囲内に 3 回以上」と、監視の欠測を、**新しく出たか悪くなったときだけ**本人へ知らせる。
- 何も無い日は通知しない。確認が動かない・読めないことは `LoliceAlertReviewMissing` で知らせる（欠測を正常扱いしない）。
- 復旧操作・本番の変更・権限の追加はしない。新しい Pod・Secret・権限も作らない。

## 変更するもの

| 場所 | 内容 |
|---|---|
| `scripts/incident/alert_review.bb`（写し `argoproj/codex-workspace/incident/`） | 確認の本体。`tick`（予定の時刻なら確認）と `run`。Prometheus は Pod 内の Grafana 中継から読む |
| `scripts/incident/incident_watch.bb` | `ALERT_REVIEW_ENABLED=true` のとき、測定のたびに `alert_review.bb tick` を起動する（待たない・重ねない・5 分で止める） |
| `scripts/incident/incident.bb`（写し 2 つ） | `auto-open --source` に `daily` を足す |
| `argoproj/codex-workspace/ai-ops-metrics/server.py` | 状態ファイル → `lolice_alert_review_*`（通知する項目は確認から 23 時間だけ出す） |
| `argoproj/codex-workspace/deployment.yaml`・`kustomization.yaml` | サイドカーと収集側の env、ConfigMap に `alert_review.bb` |
| `argoproj/prometheus-operator/lolice-incident-rules.yaml` | `LoliceAlertReviewAttention`・`LoliceAlertReviewMissing` |
| `argoproj/prometheus-operator/external-secret-alertmanager.yaml` | `component="alert-review"` の専用 route（Hermes へ 1 日 1 通、解除は送らない、メールに乗せない） |
| `tests/incident/lean/AlertReview.lean`・`alert-review-steps.txt`・`alert-review-test.bb` | 判定表と「新規・悪化だけ通知」のモデル、照合の表、仕様の例からのテスト |

## 確かめ方

- Lean: 判定表（機能停止でなければ起票しない、覆われていて発生中でなければ起票しない）と基準の規則（項目なしは通知 0、新規・悪化だけ、同じ項目の 2 回目は通知 0、失敗は基準を変えない）。
- bb テスト: モデルの表 218 行を実装に流す。仕様 12 章の例（予定・追い付き・静音時間・失敗と再試行・起票・合流・再発・平常日・悪化・欠測・訓練）。
- promtool の規則テスト、収集側の unittest、amtool での経路の確認。
- TLA+ は使わない（確認は 1 本ずつ動き、即時の経路との同時の起票は既存の vault ロックと「まとめる」が扱う）。
- 配備後: 状態ファイルの `next_run_at`（次の 09:30 JST）、合成例（`--synthetic` と fixture。`Incidents/Synthetic` だけ）で起票・合流・平常時の無通知。実障害は起こさない。
