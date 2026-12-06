# BOXP-1058: 日本語調整版 Qwen4 MXFP4 を localllm と Strata で比較する

## 対象
- HF `soyaakinohara/Qwen4-35B-A3B-Uncensored-ja-fixed-MXFP4-GGUF` rev `2f5b36ccd9a25adb785059b2128309831f3fb795`
- 本体 `Qwen4-35B-A3B-Uncensored-ja-fixed-MXFP4-GGUF.gguf` 33,025,704,448 bytes、sha256 `9eecff9fb72e34b2a8980a7ca1ed6bc319de6d4a6b035b55ac392b9c64e3de58`（文字のみ。mmproj は取得しない）
- LICENSE: 非商用利用のみ許可（学習データに CC-BY-NC-4.0 を含む）。家での非商用の隔離評価に限る

## localllm（本 PR）
1. golyat-4 `/var/lib/local-llm/models/boxp1058/` へ本体のみ取得し sha256 照合
2. 本 PR で選択専用 preset `qwen4-35b-a3b-ja-mxfp4` を追加（設定は既存 `qwen4-35b-a3b` と同じ。既定 gemma4-26b・image・権限・公開範囲は不変）
3. 受付 close → 処理中 0 を確認 → merge（Reloader による再起動 1 回）→ gemma 実推論確認
4. 同じ課題（BOXP-1005/1018 の 6 課題＋日本語自然さ・簡体字混入・推敲・無害なツール呼び出し形式）を新 Qwen4 / 通常 Qwen4 / gemma で実行し、速度・メモリ・GPU HANG を記録
5. gemma 再ロード → 受付 open → Service 経由で health・実推論・受付復帰を確認
- 中止基準: MemAvailable < 12GiB が 2 回、または GPU HANG/reset 増加で評価モデルを unload

## Strata
- v0.2.26 以降の feed に Intel SYCL 向け q4_lite engine 0.1.74 が追加された。MXFP4 GGUF を受けるかを先に照合し、安全な経路があれば同じモデルで実推論、無ければ版・根拠・再試験条件を記録

## 仕様先行・Lean/TLA+
- 設定（preset 追加）と検証のみで、状態遷移を持つ新しい振る舞いは無いため対象外
