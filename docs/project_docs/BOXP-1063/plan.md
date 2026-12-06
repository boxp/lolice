# BOXP-1063: localllm の SYCL 修正版（llama.cpp #33385）を現行機で A/B 検証する

基準: Obsidian `Projects/local-llm-gemma4-optimization/BOXP-1062-neon-rethink-soft-vs-hardware.md` §4 Phase 1。

## 比較対象（1 変数）

- **A**: 現行配備 `ghcr.io/boxp/arch/llama-sycl:latest@sha256:343837b8…`（llama.cpp `b12973` = `59b71652`）
- **B**: llama.cpp #33385 head `db96cbd0`（親は `b12973` そのもの、1 commit・ggml-sycl 2 file のみ）。上流未マージのため boxp/arch の評価専用 PR（#16296、merge しない）で `pr-16296` tag だけを build。`latest` は動かさない。

## 手順

1. 開始ゲート: BOXP-1058 Done・受付 open・Pod 2/2・gemma 短文正答・HANG 0・MemAvailable ≥ 25GiB・quiet hours 外・GPU 利用 Pod は llama-server のみ。
2. A 計測（現行のまま、Service `llama-server.local-llm.svc:8080` 経由、受付 open、Envoy `upstream_rq_total` 差分で他クライアント混入を確認）:
   短文 pp512/tg128・pp2048、8K/16K 長文 cold×3/hit、BOXP-253 日本語回帰 9 ケース×2、BOXP-1005 6 課題×3、Qwen4 明示選択 + 6 課題×1、gemma 再ロード。同時に MemAvailable / HANG / llama 子プロセス RSS・CPU / iGPU クロックを 3 秒毎に記録。
3. B へ切替: 受付 close → inflight 0 → この PR（digest pin を B へ）merge → Argo sync・再起動 1 回 → gemma 確認 → 受付 open → A と同一 suite。
4. 復元: 受付 close → digest pin を A（`343837b8…`）へ戻す PR merge → 再起動 → gemma 既定・Qwen4 明示選択・`/v1/models` を確認 → 受付 open → Service 経由で実推論確認。
5. 結果・採否案を Obsidian の既存プロジェクトノートへ記録。

## 中止条件

MemAvailable < 15GiB が 2 回連続、OOM / restart / GPU HANG、日本語回帰で文字化け・U+FFFD・空応答・反復、gemma 既定または Qwen4 明示選択の失敗、受付閉鎖の合計が 45 分超過。いずれかで即中止し A へ戻す。

## 範囲外

恒久採用（latest 変更）、SYCL Graph / AOT、機材購入、ドライバ・権限変更、私的データ外送。

## Spec / Lean / TLA+

image digest の一時切替と計測だけで、状態規則を持つ実装変更がないため Lean / TLA+ は使わない。合否は §4.3 の基準と実測で判断する。
