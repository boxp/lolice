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

## Owner 判断（2026-12-04、CD-02）

選択 2 を承認: 本番 llama-server の image を Qwen4 対応版へ**恒久更新**する。受付を止めて処理中の依頼が
終わってから予定の再起動 1 回で反映し、復帰を確認する。既定は gemma4-26b のまま。異常時は既知の正常版
（`latest@sha256:f74b5341…`、b11669 系）へ切り戻して復帰確認。評価専用 boxp/arch#16110 は merge しない。

## 変更

- boxp/arch（通常 PR）: `docker/llama-sycl` と build workflow の `LLAMA_REF` を
  `757cad02…` → `59b71652…`（llama.cpp release `b12973`、qwen4 対応 `74e7f446` を含む）へ。
  merge 後の main build で `latest` / `sha-<short>` が push される。
- この PR（lolice）: 1 コミットで以下 2 点を入れ、Argo の 1 回の sync / 1 回の Pod 再起動で反映する。
  - `.argocd-source-local-llm.yaml` の llama-sycl digest を arch main build の digest へ pin: `sha256:343837b8…`（arch main `b79b6060` / tag `sha-b79b606`、run 47296446069）
    （local-llm は image-updater の対象外で、BOXP-253 と同じ手動 pin 方式）。
  - `qwen4-35b-a3b` preset を追加（選択時のみ読み込み、既定は不変）。
  - CD-01（「qwen4 対応 image が本番に入るまで preset を merge しない」）との関係: preset は digest pin と同じコミットでしか入らず、旧 image の Pod に preset だけが載る状態は生じないため、CD-01 の趣旨（旧バイナリに読めない preset を出さない）を満たす。CD-02 の「再起動 1 回」を守るため分割しない。
    - 重み: `/models/boxp1018/qwen4-35b-a3b/`（unsloth UD-Q4_K_XL rev `85a51187`、sha256 照合済みのものだけを使う）
    - `load-mode = mmap`（engram 11.5GB を lazy でディスクから読む）、`ctx-size = 32768`、`ubatch-size = 512`

## 反映手順

1. 重みの取得完了と sha256 照合、arch PR の CI（SYCL build 成功）と review 通過を確認し、arch PR を merge。
   main build の digest を取得し、この PR に pin して CI / review を通す。
2. 既存 admission gate（`rtapi.sh gate closed:<token>`）で受付を閉じ、Envoy の active/pending が 0 に
   なるまで待つ（処理中の依頼の完了を待つ。強制停止しない）。drain できなければ実施しない。
3. この PR を merge → Argo sync → Recreate で Pod 再起動 1 回。新 Pod の image digest を readback。
4. gate closed のまま、Pod 内 loopback で `gemma4-26b` の短文推論（新バイナリでの既定動作確認）と、約 8k token の長文入力 1 回（上流 llama.cpp#33185 の Flash Attention 長文異常終了が本番機で出ないことの確認）。
5. `model=qwen4-35b-a3b` を明示選択し、BOXP-1005 と同じ 6 課題 × 3 回（temp 0 / seed 1 / max_tokens 700 /
   reasoning off）を実行して `score.bb` で採点。GPU 利用はロードログ（offload 層数・SYCL0 buffer）、
   メモリは node MemAvailable を 3 秒ごとに記録（12GiB 未満 2 回か GPU HANG 増で qwen4 を unload）。
6. `model=gemma4-26b` を明示ロードして短文推論 → gate open → Service / LAN 経路の health と推論を確認。
7. 4 で gemma が失敗する等の回帰時: 旧 digest へ戻し、同じコミットで `qwen4-35b-a3b` preset も外す PR を merge（再起動 1 回、旧バイナリで読めない preset を選択肢に残さない）し、gemma 推論と open を確認。

## 検証

- `kubectl kustomize argoproj/local-llm` が通ること。
- 仕様駆動（Lean / TLA+）は対象外: image digest pin と preset 1 件の設定変更のみで、状態遷移ルールの変更がないため。
  受付停止→drain→再起動→復帰の順序は既存の admission gate 手順（BOXP-349/746 で実施済み）をそのまま使う。
