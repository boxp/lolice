# BOXP-1083: codex-workspace の Pi で通常版 Qwen4 を選べるようにする

## 目的
本番 localllm (llama-server router) で応答確認済みの通常版 `qwen4-35b-a3b`（BOXP-1018 で preset 追加済み）を、
codex-workspace の標準 Pi モデル設定 (`codex-workspace-pi-config` の `models.json`) に選択肢として追加する。

## 変更
- `argoproj/codex-workspace/configmap.yaml` の `llama.cpp` provider `models` 末尾に `qwen4-35b-a3b` を追加
  - `contextWindow: 32768`（local-llm preset の `ctx-size = 32768` に合わせる）
  - `maxTokens: 4096`、`reasoning: false`（router は `--reasoning off`）、`input: ["text"]`

## 変更しないもの
- 既定モデル: Pi の既定は `~/.pi/agent/settings.json` の `defaultModel`（現在 `gemma4-26b-vision`）で、本変更の対象外。既存モデルの順序も維持（末尾追加）
- task-board-runner の env (`CODEX_TASK_BOARD_LOCALLLM_*`)
- 日本語調整版 `qwen4-35b-a3b-ja-mxfp4`（追加しない）
- local-llm の推論サーバー構成・preset

## 確認
1. CI・レビュー通過後に merge、Argo CD で codex-workspace Synced を確認
2. Pod 内 `/etc/pi-agent-config/models.json` に反映（ConfigMap の volume 更新）
3. `pi --list-models` 相当で一覧に `qwen4-35b-a3b` が出ること、既定が Gemma のままであること
4. `pi --model qwen4-35b-a3b -p` で短い応答が返ること（`--models-max 1` によりモデル切替が起きるため短文 1 回に留め、Gemma の再ロードを確認）

## 仕様駆動の適用
設定のみの変更で状態遷移や規則を持たないため Lean / TLA+ / 新規テストは不適用。JSON 妥当性と kustomize build で確認する。
