# BOXP-853: kohako-hikae の使用状況と異常を Grafana で掘り下げられるようにする

仕様（正本）: Obsidian vault `Projects/kohako-hikae/observability-spec.md`（spec-index: `kohako-hikae-observability`）。

## 背景

- kohako-hikae（BOXP-786 で本番導入）の様子は、Pod の中の `hikae.db` と `agent.log` を手で読むしかなかった。
- Prometheus に hikae 固有の系列は無く、plugin のログは Loki に流れていない（`/opt/data/logs/agent.log` だけ）。

## やること

1. `boxp-ai-ops-observer`（Hermes 内の既存の metadata-only plugin。60 秒ごとに 1 process だけが `metrics.prom` を書く）を拡張する。
   - `hikae.db` を SQLite 読み取り専用（`mode=ro`、待ち 0.2 秒、WAL の形は開かない）で開き、表ごとの行数・会話数・圧縮/添付の合計・未処理の添付・詰め直し待ちだけを数える。
   - 圧縮/添付は上限で古い会話が捨てられると減るので、増えた分だけ足す単調な counter にする（状態は `/opt/data/ai-ops/kohako-hikae-state.json`）。
   - `agent.log` の `kohako_hikae:` の行を水準別に数え、起動の自己点検（ready）を ok/degraded で数える。回転は inode で追う。
   - 台帳の `run.started`/`run.finished` の組から 1 ターンの所要時間 histogram（`ai_ops_hermes_turn_duration_seconds`）を出す。初回は残っている台帳から埋める。
   - 数えられなかった時は件数の系列を出さず `kohako_hikae_store_read_ok{reason}=0`（欠測とゼロを分ける）。
   - sidecar には `hikae.db` を見せない（mount は今までどおり `/opt/data/ai-ops` だけ）。
2. Grafana ダッシュボード `kohako-hikae` を生成スクリプト（`scripts/kohako-hikae-dashboard/generate.bb`）で作り、ConfigMap と Grafana の mount に足す。
   - 概要（導入・鮮度・数えられたか・大きさ・未処理・圧縮/添付・WARNING 以上・自己点検・失敗/中断・所要時間・作り直し/再起動）。
   - 同じ時間軸の時系列（数えられたか・圧縮と添付・ログ・ターンの結果・所要時間・行数・大きさと PVC・memory と再起動・集計の負荷）と、Pod 起動の annotation。
   - 時間を引き継ぐ上部リンク（AI Ops 運用品質・監視の入口・Pod の資源・PVC）。Loki は bootstrap の記録（切替）だけ。
3. テスト: `test_kohako_hikae_metrics.py`（期待値は仕様から。hikae の本物の schema で fixture を作る）、`scripts/kohako-hikae-dashboard/test.sh`（生成の再現・ID/本文に触れない・欠測表示・系列名の一致）を CI に足す。

## 本文・ID を出さない

ラベルは決まった短い語（table・reason・level・state・status・le）だけ。会話 ID・発言 ID・控えの値・秘密の語・ログ本文は出さない。Hermes 本体のログ・Langfuse・会話へのリンクは置かない。

## Lean / TLA+

使わない。数える・差を足す・組にするの入出力で、どの順でも成り立つべき小さな状態機械が無い（直接のテストで確かめる）。複数 process は既存の flock で 1 process に直列化され、新しい並行の規則を足さない。

## 反映後の確認

Argo CD の同期後、Grafana の `/d/kohako-hikae` で実データ（行数・大きさ・圧縮/添付・ログ水準・所要時間）が出ること、欠測表示、リンクの時間引き継ぎを確かめ、BOXP-786 の 1 日後の確認値（hikae.db 約 1.4MB、obs 約 3,100 など）と桁が合うかを比べる。
