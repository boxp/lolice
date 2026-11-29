# BOXP-803: Grafana の読み取りキーが会話の文脈に入る経路を止める

## 分かった経路

- codex-workspace Pod の `workspace`・`codex-cron-scheduler`・`task-board-runner` に、`GRAFANA_SERVICE_ACCOUNT_TOKEN` が Secret から環境変数として入っていた（BOXP-10 で Codex の Grafana MCP 用に追加）。
- この 3 つはエージェント（Claude Code / Codex）が動くコンテナで、エージェントとその Bash 子プロセスが環境をそのまま受け継ぐ。「MCP にだけ設定」になっていなかった。
- BOXP-786 の run では、Grafana の読み方を探して `env` を grep し、伏せ字の `sed` が合わずに値がツール結果に出た（コマンド文字列だけで確認。出力・値は読んでいない）。
- Hermes 側は経路ではない：キーは `grafana-mcp` サイドカーだけにあり、本体の環境に無く、プロセス名前空間も共有しない。

## 変えること

1. `grafana-auth-proxy`（Envoy、`127.0.0.1:13000`）を Pod に足す。キーを持つのはここ。来た要求の `Authorization` を本物に置き換えて Grafana へ送る。admin と access log は持たない。
2. エージェントの 3 コンテナから Secret 参照を外す。`GRAFANA_URL` を proxy に向け、`GRAFANA_SERVICE_ACCOUNT_TOKEN` は秘密でない固定値にする（runner の AI Ops alert 読み・cron の curl など既存の利用側を変えずに動かすため）。
3. `grafana-mcp`（`127.0.0.1:13001`、Hermes と同じ版・引数）を Pod に足す。キーは持たず proxy 経由。Codex の MCP 設定（home の `config.toml`）は反映後にこの URL に向ける。
4. `task-board-langfuse-exporter` は変えない（エージェントは動かず、記録を外へ出す前の伏せ字にキーを使う）。

## しないこと

キーの失効・更新、過去の記録の削除、伏せ字や通知の変更、読める範囲（権限・NetworkPolicy）の変更、Hermes 側の変更。

## 試験

`tests/codex-workspace/test_grafana_auth_proxy.py`（期待値は vault の仕様 `Projects/codex-workspace-grafana-credential/spec.md` の決まりと例から）。

- manifest: Secret を参照するコンテナが 2 つだけ／エージェントのコンテナは proxy の URL と固定値／proxy は loopback・admin なし・access log なし／名前空間を共有しない／Hermes は `grafana-mcp` だけ。
- 動作（配備する digest を、合成キーと模擬 Grafana で、network なしのコンテナで）：ヘッダなし・固定値・別の値のどれでも Grafana に届くのは本物 1 個／POST の本文と query はそのまま／200・401・500・503 のどれでも呼び出し側に見えるものとログにキーが無い／MCP の応答とエラーにもキーが無い（proxy 経由と、Hermes のようにキーを直接持つ場合の両方）。
- Lean は使わない：状態や順序の決まりが無く、設定とヘッダの置き換え 1 つだけ。

## 反映と確認

- merge すると codex-workspace Pod が作り直される（動いている run は中断される）。
- 反映後：エージェントのコンテナで変数が固定値であること（長さだけ見る）、proxy 経由の読み取り、runner の AI Ops alert 読み、MCP（`tools/call list_datasources`）、Hermes の Grafana MCP が変わらず読めること。
- 戻し方：この PR を revert する（Secret・NetworkPolicy は触っていない）。
