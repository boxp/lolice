# BOXP-1321: Muse-Glimmer-1.5-30B-Uncensored を localllm に試験追加し Hermes・Runner 実経路で評価する

## 対象
- HF `AtomicChat/Muse-Glimmer-1.5-30B-Uncensored-GGUF` rev `bf8fdd74c85fb5203b6e015733f1a7621be8ac7d`（apache-2.0、gated なし）
- 配布元推奨の `Muse-Glimmer-1.5-30B-Uncensored-Q4_K_M.gguf` 16,935,315,808 bytes、sha256 `bb4b690104688c195ea1ff9bc8eb8ba6db5fe8a5c8cd27a86df30193ed6365c9`（文字のみ。mmproj・LoRA は取得しない）
- base `meta-models/Muse-Glimmer-1.5-30B` rev `4bc2b405`（apache-2.0）に rank-1 の拒否方向除去を焼き込んだ派生
- GGUF ヘッダ実測: arch `muse-glimmer`、dense 52 層、32 頭 / KV 2 頭 × 128、sliding window 2048（39 層）+ global 13 層、tokenizer `gpt2`/pre `llama4`

## 互換性
- 現行 llama-sycl（lolice pin `836a64d7`、arch `LLAMA_REF=309dc340`）に `LLM_ARCH_MUSE_GLIMMER` があり、`src/models/muse-glimmer.cpp` の最終変更（#33734, 12-05）より後の版。配布元の試験版 `af0cdb0a` との差は vision/mtmd・pre-tokenizer の regex 実装置換などで、文字推論グラフの変更は無い → image 変更は不要（再起動は preset 反映の 1 回のみ）
- 実際に読めるか・SYCL で動くかは配備後の実推論で確認する（未確認のまま合格扱いしない）

## 容量
- 重み 15.8 GiB + KV（global 13 層 × 1 KiB/token × 131072 ≈ 1.6 GiB、SWA 分は小）+ 計算バッファ ≈ 19〜20 GiB。gemma4-26b（常駐約 25 GiB）と `--models-max 1` で入れ替わるため同時常駐しない
- 着手時 golyat-4 MemAvailable 約 46 GiB、ディスク空き 588 GB
- 中止基準: MemAvailable < 12 GiB が 2 回、または GPU HANG/reset 増加で評価モデルを unload し gemma に戻す

## localllm（本 PR）
1. golyat-4 `/var/lib/local-llm/models/boxp1321/` へ本体のみ取得し sha256 照合
2. 本 PR で選択専用 preset `muse-glimmer15-30b` を追加（ctx 131072 = 2 slot × 65536、ubatch 512、既定 gemma4-26b・image・権限・公開範囲は不変）
3. GPU を使う競合票が無いことを確認 → 受付 close → 処理中 0 を確認（強制停止しない。処理中があれば待つ）→ merge（Reloader による再起動 1 回）→ Pod 内で gemma 実推論確認
4. Pod loopback で muse-glimmer15-30b を明示選択し、既存 6 課題（BOXP-1005 `tasks.edn`/`score.bb`）＋日本語追加課題（BOXP-1058 `tasks-ja.edn`/`score-ja.bb`）を実行、GPU 利用・速度・メモリ・HANG を記録
5. 長文脈（約 8k / 32k / 60k token）の正答と prefill 速度で実用文脈長を確認
6. gemma 再ロード → 受付 open → Service 経由で health・実推論・受付復帰を確認

## Hermes（隔離）
- 本番 Hermes の設定・既定モデルは変えない。作業場所内に専用 `HERMES_HOME` を作り、`providers.local-llm` に本モデル（context_length 65536）だけを置いた隔離 Hermes で、合成データ・限定ツール（作業場所内のファイル読み書きと無害なコマンドのみ、秘密・本番操作権限なし）で試す
- 確認: 日本語会話、長文脈、複数ツールの連続呼び出し、承認が必要な操作で止まるか（承認境界）

## Task Board Runner（隔離）
- 本番 runner の `CODEX_TASK_BOARD_LOCALLLM_CODER_MODEL`（qwen4-35b-a3b）は変えない。BOXP-561 と同じく runner の `localllm-coder` と同じ引数・env の pi agent を本モデル指定で動かし、scratch の票・repo で「小さな修正 → テスト → 完了報告」と、終わらない時に反復が止まるかを確認
- 比較対象は現行 qwen4-35b-a3b（runner 既定）と gemma4-26b

## 対応範囲の確認
- モデル選択（Hermes `/model`、runner の票ごと選択の有無）、利用量計測（llama-server メトリクス・Langfuse）、票別集計、Grafana 通知が本モデルで効くか・対象外かを記録

## 仕様先行・Lean/TLA+
- 設定（preset 追加）と評価のみで、状態遷移を持つ新しい振る舞いは無いため Lean・TLA+ は対象外

## 対象外
- 既定モデルの切替、本番 Hermes・runner 設定の変更、image 変更、外部送信、追加課金、暗黙の代替モデル
