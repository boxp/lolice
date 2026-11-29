# BOXP-799: Hermes toolset の違いを家・G2 で止めず、構造化警告 → Loki ruler → Alertmanager で知らせる

## 背景
- 2026-11-29 00:34Z、Hermes に toolset `kohako-hikae` が増え、家・G2 の BFF の送信前チェック（BOXP-503）が `toolsets_open` で会話を止めた（#1484 で許可リストを揃えて復旧）。
- Owner 判断: 動的に落とさず警告に止める。警告は既存 Loki 経由で検知して運用アラートにし、家/G2 ごとに重複通知を抑える。Hermes 接続障害と区別し、通知に会話本文・ツール一覧を含めない。セッション別のツール実行ガード（kohako-g2-context）は維持。定期照合は含めない。

## 変更（このリポジトリ）
- `argoproj/loki/helm/values.yaml`: Loki ruler を有効化（ルールは local の `/etc/loki/rules`、`alertmanager_url` は alertmanager-main、評価 1 分）。sidecar の rules watcher は使わず ConfigMap を直接 mount。
- `argoproj/loki/resources/rules-configmap.yaml`: `KohakoHermesToolsetsWarning`。`{namespace=~"kohako-studio|even-g2-lab"}` の `event=hermes_toolsets_warning` 行を 15 分窓で `surface` ごとに数え 1 件以上で warning（component=kohako-toolsets）。
- `argoproj/prometheus-operator/overlays/network-policy-alertmanager.yaml`: loki-0 → alertmanager 9093 を許可。
- `argoproj/prometheus-operator/external-secret-alertmanager.yaml`: `component="kohako-toolsets"` を Hermes へ（group_by alertname,surface、再送 24h、continue でメールにも）。

## 関連 PR
- boxp/arch#15911（家の BFF）、boxp/even-g2-lab#110（G2 の BFF）: 不一致で止めず構造化警告を出す。
- 仕様: vault `Projects/kohako-home/toolset-check-spec.md`。Lean / TLA+ 不要（状態を持たない比較 + 設定）。

## 確認
- 配備前: LogQL を本番 Loki（Grafana 経由・読み取り）で実行し、現在 0 件（平常時に誤発報しない）。同じ形のパイプラインが実 JSON ログで集計値を返すことを確認。
- 配備後: Loki の ruler がルールを読み込み、テスト警告で Alertmanager にアラートが入ること、平常時に発報しないことを確認する。

## 配備後のテスト警告（一時 Job）
- Grafana 経由の Loki push は許可されておらず、codex-workspace に Pod 作成権限もないため、`argoproj/kohako-studio/job-boxp-799-toolsets-warning-test.yaml` で家の BFF と同じ形の警告を 1 行（`surface=home, reason=test`）だけ出す Job を一時的に置く。
- 期待: 15 分窓の間だけ `KohakoHermesToolsetsWarning{surface="home"}` が firing → Alertmanager → Hermes/メールに 1 通、窓を外れると resolved。確認後に次の PR で Job を消す。

## 結果（2026-11-29）
- 04:22Z: ruler がルールを読込（health=ok, inactive, alerts なし = 平常時未発報）。Alertmanager discovered=1, errors=0。
- 04:37Z: 一時 Job（#1492）の警告 1 行が Loki に到達 → 04:39:36Z `KohakoHermesToolsetsWarning{surface="home"}` firing → Alertmanager receivers=[Hermes, Warning] → 04:40:36Z Hermes に 1 通配送（会話本文・ツール一覧なし）。
- Hermes の通知整形が `_` `|` `~` を落として説明内の LogQL が崩れたため、説明文を記号の無い文に変更。一時 Job はこの PR で削除。
