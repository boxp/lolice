# BOXP-1018: Qwen4-35B-A3B を local-llm Application の経路で実機検証する

## 目的

BOXP-1005（隔離コンテナでの CPU 試験）ではなく、既存の local-llm Application
（llama-server router、`--models-max 1`）の経路で `Qwen4-35B-A3B` を明示選択して実推論し、
GPU 利用の有無・品質・速度・メモリを BOXP-1005 と比較する。既定の `gemma4-26b` と既存サービスは
検証後も利用できる状態を保つ。

## 既存の選択と GPU 調停（調査結果）

- モデル選択: `models-config.yaml` の preset。router は `--models-max 1` のため、要求が別 preset を
  名指すと現在のモデルを unload してから読み込む（ornith-35b / hy-mt3-30b-a3b などと同じ通常経路）。
  既定は `gemma4-26b`。
- GPU 調停: llama-server と SD.Next / ComfyUI の間は `qwen-runtime-controller`（BOXP-484/498）の
  admission gate と scale で排他する。今回の検証はこの調停の範囲内（llama 側が GPU を持つ時間帯）で行う。

## 阻害要因

- 稼働中 image `ghcr.io/boxp/arch/llama-sycl`（llama.cpp `757cad02` 系）は qwen4 アーキテクチャ非対応。
  qwen4 対応は llama.cpp `74e7f446`（#33626、b12969 以降）。
- local-llm の image を更新すると llama-server Pod が再起動し、既定の gemma4-26b も新しいバイナリで
  動くことになる。これは router の通常の入れ替えを超える停止・切替なので、本チケットの範囲では
  実施せず Owner 判断とする。

## この PR の変更（draft、image 判断まで merge しない）

- `qwen4-35b-a3b` preset を追加（選択時のみ読み込み、既定は不変）。
  - 重み: `/models/boxp1018/qwen4-35b-a3b/`（unsloth UD-Q4_K_XL rev `85a51187`、sha256 照合済みのものだけを使う）
  - `load-mode = mmap`（engram 11.5GB を lazy でディスクから読む）、`ctx-size = 32768`、`ubatch-size = 512`
- 現行 image のまま merge すると、qwen4 を名指した要求で gemma が unload された後に読み込みが失敗するため、
  qwen4 対応 image が本番に入るまで merge しない。

## 準備（本番に影響しない）

1. 重みを golyat-4 の model store `/var/lib/local-llm/models/boxp1018/` へ取得・sha256 照合。
2. boxp/arch に評価専用 PR（merge しない）で llama.cpp b12973 の llama-sycl image を build
   （`pr-<番号>` tag のみ push、`latest` 不変）。

## Owner 判断後の手順（選択肢 A: 本番 image 更新を承認された場合）

1. llama-sycl の llama.cpp ref を b12973 以降へ上げる（arch の通常 PR → image-updater で反映）。
2. 反映後、gemma4-26b の短い応答・既存クライアント経路（Service / LAN）を確認。
3. 本 PR を merge → ConfigMap 反映（reloader による再起動を含む）。
4. `model=qwen4-35b-a3b` で BOXP-1005 と同じ 6 課題 × 3 回（temp 0 / seed 1 / max_tokens 700 / reasoning off）
   を実行し、`score.bb` で採点。GPU 利用は llama-server ログ（offload 層数・SYCL0 buffer）と
   GPU メトリクス、メモリは node MemAvailable（12GiB 未満 2 回で中止し gemma を明示ロード）で記録。
5. `model=gemma4-26b` を明示ロードして既定に戻し、gemma の応答と Service 経路を確認。

## 検証

- `kubectl kustomize argoproj/local-llm` が通ること。
- 仕様駆動（Lean / TLA+）は対象外: 設定（preset 1 件）の追加のみで、状態遷移ルールの変更がないため。
