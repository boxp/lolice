# BOXP-1070: localllm の SYCL 修正 (llama.cpp #33385) を暫定採用し、上流反映後に通常更新へ戻す

家経由の本人承認（BOXP-1063 完了通知への返信）。BOXP-1063 の A/B 実測で効果を確認した B 版を、上流本マージまで通常の localllm に暫定採用する。

## 現状照合（2026-12-06 04:2x UTC）

- 上流 ggml-org/llama.cpp#33385: OPEN・未 merge（head `db96cbd0`、REVIEW_REQUIRED）。master は現行 A (`59b71652` = b12973) から 51 commit 先行だが修正は未取込。→ 公式の通常版に含まれていないので暫定切替が必要。
- 暫定イメージ `ghcr.io/boxp/arch/llama-sycl:pr-16296@sha256:3ac98026…`（OCI index、linux/amd64 `c8f83f47…`）。
  label `org.opencontainers.image.revision=570f6085`（boxp/arch#16296 の merge commit、parents = main `ea8ae81f` + PR head `4560b910`）。#16296 の差分は `LLAMA_REF` を `59b71652`→`db96cbd0`（#33385 head、親は `59b71652`）にする 2 file のみ。BOXP-1063 の B 計測と同一 digest。
- 通常版 `latest` = `sha256:343837b8…`（A）で不変。

## 変更（このPR）

- `argoproj/local-llm/.argocd-source-local-llm.yaml` の llama-sycl ピン 1 行だけを `pr-16296@sha256:3ac98026…` へ。戻し先をコメントで明記。
- Renovate 設定・他の依存・`strata-eval` の pin・`latest` タグ・boxp/arch#16296（merge しない、追加 push しない）は触らない。lolice 側の llama-sycl digest は BOXP-1018 以降手動ピンで Renovate/image-updater の対象外なので、Renovate を止める例外設定は不要。

## 配備手順

1. 開始ゲート: 受付 open・Pod 2/2・HANG 0・MemAvailable ≥ 25GiB・GPU 利用 Pod は llama-server のみ・競合する GPU 試験票なし。
2. 受付 close → inflight 0 → この PR merge → Argo Synced/Healthy・Pod 2/2 restart 0・imageID `3ac98026` 確認 → Pod 内 gemma 短文 → 受付 open。
3. Service 経由で gemma 既定の実推論・`qwen4-35b-a3b` 明示選択の実推論・gemma 常駐へ戻す・`/v1/models`。短い性能サンプル（pp/tg）を BOXP-1063 の B 値と比較。
4. 安定性観察: 配備後 24h 前後で restart/OOM/GPU HANG/MemAvailable/5xx を Grafana(Prometheus/Loki) と node dmesg で確認。

## 切り戻し

受付 close/drain → ピンを `latest@sha256:343837b8…` に戻す PR（#1748 と同形）merge → gemma/Qwen4 実推論確認 → 受付 open。条件: OOM/restart/GPU HANG、日本語の文字化け・空応答・反復、gemma 既定または Qwen4 明示選択の失敗。

## 通常経路への復帰（後続 run）

上流 merge だけでは切り替えない。(1) #33385 の修正が llama.cpp master に入る → (2) boxp/arch の Renovate（llama.cpp git-refs, Dashboard 承認制）由来の `LLAMA_REF` 更新が merge され `latest` が再 build → (3) その `LLAMA_REF` が修正を含むことをソースで、`latest` の digest/label revision を GHCR で確認 → (4) lolice のピンを `latest@<新digest>` に戻し、受付 drain・実推論・性能を確認 → (5) arch#16296 を理由付きで Close。上流待ちの間はチケットの正規 waiting で定期再確認する。

## BOXP-1063 の未達・未実施（合格に読み替えない）

§4.3 厳格基準のうち prefill ×1.8（実測 ×1.72〜1.74）・tg128 ≥ 13（11.6）・iGPU 2GHz（1750MHz）は未達、6 課題の採点は未実施。暫定採用の判断根拠は「同等以上の品質（日本語回帰 18/18・Qwen4 6/6）で長文 TTFT 42% 短縮・CPU フォールバック解消」であり、厳格基準の合格ではない。採用上の追加確認として配備後の実推論・安定性観察を行う。

## Spec / Lean / TLA+

image digest ピン 1 行の設定変更と運用手順のみで、状態規則を持つ実装がないため spec-first の Lean / TLA+ は適用しない。

## 通常版への復帰（2026-12-10, 本人選択B / CD-02）

- 上流 llama.cpp #33385 は 2026-12-07 MERGED（309dc3403, b13071）。
- Renovate の通常経路では llama.cpp git-refs が minimumReleaseAge により承認候補に上がらないため、本人選択Bにより BOXP-1174 で LLAMA_REF を手動更新（boxp/arch#16551 → main 64b7e944）。
- 照合: `docker/llama-sycl/Dockerfile@64b7e944` の `LLAMA_REF=309dc3403…`、GHCR `latest` = `sha-64b7e94` = `sha256:8d7718ae…`、amd64 config label revision = 64b7e944。
- 本 PR で暫定ピン `pr-16296@sha256:3ac98026` を `latest@sha256:8d7718ae` に戻す（1 行）。
- 配備: 開始ゲート → 受付 drain → merge → Argo Synced・imageID 確認 → Pod 内 gemma 確認 → 受付 open → Service 経由 gemma / qwen4 実推論。異常時は drain → 暫定版 `pr-16296@sha256:3ac98026` へ戻す。
- Renovate 設定は変更しない。通常の自動検出・反映は未解決のまま（今回の Done 条件から分離、復帰したとは扱わない）。
- arch#16296 は配備確認後に Close する。
