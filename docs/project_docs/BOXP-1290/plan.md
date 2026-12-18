# BOXP-1290: NemoChonk Nano 95B-A7B Preview の有限実機試験

チケット: BOXP-1290。型は BOXP-665（lolice#1359 → #1360）と同じ。本人承認: Conditions CD-01（家経由「いつも通り localllm を占有して検証しましょう」。実測中は受付を止め、処理中の要求を終えてから常駐 model を一時停止してよい。終了・異常時とも元の model と受付を戻し応答を確認する）。

## 目的

Mistral の NemoChonk Nano 95B-A7B Preview（Mistral 5 Nano Preview、hybrid GDP/DSA + 512 expert MoE、MTP 付き）の GGUF を golyat-4（Arc 140T iGPU、RAM 93.8 GiB）で実際にロード・推論し、日本語応答・速度・メモリ・制約を測る。恒久採用、preset 追加、既定の切替、Hermes / TaskRunner の変更は含まない。

## artifact

- 原 model: `mistralai/NemoChonk-Nano-95B-A7B-Preview` rev `734979ee6f2e51b194a223139ce58b00f7a6dde2`、Mistral 5 Ecosystem Open-Weight License（MIT 改変。§3(a) 社内の一時的な試験・評価、第三者に提供しない範囲。LAN 内の個人試用のみで外部公開しない）、gate なし
- GGUF: `ggml-org/NemoChonk-Nano-95B-A7B-Preview-GGUF` rev `5b23cecc099385045e5a93341377e3996b42a536`（`.src_sha` = 原 rev 734979ee）
  - `NemoChonk-Nano-95B-A7B-Preview-MXFP4.gguf` 59,897,383,776 B、sha256 `52fdf74c8b99e85edf99ba063331668c2001119cc6b1c3d505ac723499928115`（主。原 MXFP4 expert のまま）
  - `NemoChonk-Nano-95B-A7B-Preview-IQ2_M.gguf` 37,037,981,248 B、sha256 `b5975acc173f6369ba9d2297e2716c54dc2081b31069f719de8e86eba7459a37`（副。MXFP4 がメモリで載らない時、または比較用）
  - mmproj（画像入力）は取得しない
  - 置き場所: node の `/var/lib/local-llm/models/boxp1290-nemochonk/`（`dl.sh` で取得と sha256 照合）
- 評価 image: boxp/arch#16985 の `pr-16985` = `sha256:efe2f28957995a1153f146fa50a9e8a93612643e22495c0f3af3ab581615ca62`（llama.cpp master `3ea58b12` = #35052 MTP の merge、#35028 NemoChonk 対応 `80ca635e` を含む）。現行 `latest`（b13071 = 309dc3403）は `nemochonk` arch を読めない。#16985 は merge せず close し、`latest` は動かさない。

## このリポジトリで行う変更（試験の間だけ）

- `argoproj/local-llm/deployment.yaml`: replicas 0（Argo は `/spec/replicas` を ignore。実 scale は runtime file queue）
- `argoproj/strata-eval/manifests/deployment.yaml`: replicas 1、評価 image、`sleep infinity`、`/s` = `/var/lib/local-llm/models/boxp1290-nemochonk`（読み取り専用）、`/w` = `/var/lib/local-llm/models/boxp1290`（測定記録と試験スクリプト）、memory limit 82GiB。Service なし、token mount なし、秘密なし（既存のまま）。

試験の終了時（成功・失敗・長期中断のどれでも）に別の復帰 PR でこの差分を戻す。`models-config.yaml` は変更しない。

## 手順

0. node 上の `/var/lib/local-llm/models/boxp1290{,-nemochonk}` は boxp（uid/gid 1000）所有・775 で作成済み。merge 前に `stat` で存在を確認し、無ければ merge しない。GGUF の sha256 照合と評価 image の node への事前 pull を済ませる。
1. 受付 close（`closed:BOXP-1290-<ts>`）→ upstream active/pending 0 → scale 0 → GPU とメモリの解放を確認 → この PR を merge。
2. 段: smoke（MXFP4、`-ngl 99`、ctx 32768、reasoning_effort low）→ 15 要求（BOXP-660/665 と同じ fixture・bench）→ 合成設定の日本語会話 4 往復 → MTP（`--spec-type draft-mtp`）の速度比較。MXFP4 が載らなければ IQ2_M。
3. 上限: 1 段の llama 枠 30 分、node 側全体 45 分。ready の上限 900 秒。
4. 中止条件: MemAvailable < 12GiB が 2 連続、GPU HANG/reset の増加、ready せず。失敗しても同じ操作を盲目的に再試行しない。
5. 終了: 復帰 PR → strata pod 消滅 → scale 1 → 受付を閉じたまま gemma4-26b 実推論 → 受付 open → LAN 経路で確認。

## Spec / Lean / TLA+

- 期間限定の評価用設定変更（replicas・image・mount）だけで、新しい振る舞いや状態規則を足さないため spec 先行・Lean / TLA+ は使わない。排他は既存の受付 gate と runtime file queue（BOXP-349）に従う。

## 境界

既存 model の削除、driver / kernel の変更、node reboot、権限追加、恒久的な既定変更、外部公開はしない。sd-switch（画像/動画の GPU 切替）は gate の compare-and-set で排他され、llama=1・gate open の時しか動かない。
