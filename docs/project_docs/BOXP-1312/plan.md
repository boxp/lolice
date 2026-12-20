# BOXP-1312: Runner と Hermes から Cloudflare Workers AI の当日 neurons を読取専用で確認する

## 方針（本人方針 CD-01 に従う）

- Cloudflare 専用の MCP は作らない。収集側で Workers AI の使用量を既存 Prometheus に同期し、Grafana で見せる。
- Runner・Hermes には Cloudflare の鍵を渡さない。両者は既存の Grafana 読取経路（Runner: `$GRAFANA_URL` の Prometheus proxy、Hermes: 既存 Grafana MCP）で同じ指標を読む。

## 変更

1. arch `terraform/cloudflare/b0xp.io/workers-ai-usage`: 専用トークン（Account Analytics Read のみ・このアカウントのみ）と SSM `/lolice/workers-ai-usage/cloudflare-api-token`（value_wo）。
2. lolice `argoproj/prometheus-operator/workers-ai-usage`: exporter（5 分ごとに GraphQL Analytics API を読む。データセットと neurons の欄はスキーマ照会で特定）、ExternalSecret、Service、ServiceMonitor、NetworkPolicy（DNS と外部 443 のみ）。
3. Grafana ダッシュボード `/d/workers-ai-usage/`（当日値・取得時刻・経過・成否・失敗の種類・推移、欠測は 0 と区別）。

## 定義

- 対象日は UTC の暦日、範囲は `[00:00Z, 取得時刻)`。値は分析値で課金値ではない（公式明記、適応サンプリングあり）。反映遅延は公式記載なし。
- 一度も取れていないとき・日付が変わって未取得のときは値を出さない。

## 検証

- 仕様（vault `Projects/workers-ai-usage/spec.md` §4）の例から書いたテスト `tests/workflows/test_workers_ai_usage_metrics.py`。
- Lean・TLA+ は使わない（一つの関数で書ける決まり、1 Pod・順次実行で並行性なし）。
- 反映後: Runner と Hermes の両方から実値を取得、両環境に Cloudflare の鍵が無いこと、トークン権限が Account Analytics Read だけであることを確認。

## 順序

arch を merge → apply でトークンと SSM ができる → lolice を merge → Argo CD 同期 → 実値の確認。
